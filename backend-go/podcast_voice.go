package main

import (
	"context"
	"math"
	"sort"
	"strconv"
	"strings"

	"github.com/jackc/pgx/v5"
)

const automaticVoiceThreshold = 0.80

func segmentCluster(seg object) string {
	if value, ok := seg["cluster_id"].(string); ok && strings.TrimSpace(value) != "" {
		return strings.TrimSpace(value)
	}
	name, _ := seg["speaker"].(string)
	if chunk, ok := seg["chunk"].(float64); ok {
		return strconv.Itoa(int(chunk)) + ":" + name
	}
	return name
}

func voiceVector(entry object) []float64 {
	values, _ := entry["embedding"].([]any)
	vector := make([]float64, len(values))
	var norm float64
	for i, value := range values {
		n, ok := value.(float64)
		if !ok {
			return nil
		}
		vector[i] = n
		norm += n * n
	}
	if norm == 0 || math.IsInf(norm, 0) {
		return nil
	}
	norm = math.Sqrt(norm)
	for i := range vector {
		vector[i] /= norm
	}
	return vector
}
func voiceSimilarity(a, b []float64) float64 {
	if len(a) != len(b) {
		return -1
	}
	var score float64
	for i, x := range a {
		score += x * b[i]
	}
	return score
}

// Resolve per-chunk labels before consulting the trusted, show-specific samples.
func (body workerResult) localSpeakers(segments []object, mode string) map[string]string {
	names := map[string]string{}
	if mode == "pingshu" {
		for _, seg := range segments {
			names[segmentCluster(seg)] = "说书人"
		}
		return names
	}
	type cluster struct {
		key    string
		weight float64
		vector []float64
	}
	var unmatched, groups []cluster
	for key, entry := range body.Clusters {
		v := voiceVector(entry)
		scores := map[string]float64{}
		for _, seed := range body.Seeds {
			name, _ := seed["name"].(string)
			name = strings.TrimSpace(name)
			if name != "" && seed["embedding_model"] == entry["embedding_model"] {
				scores[name] = max(scores[name], voiceSimilarity(v, voiceVector(seed)))
			}
		}
		best, second := 0.0, 0.0
		label := ""
		for name, score := range scores {
			if score > best {
				second, best, label = best, score, name
			} else if score > second {
				second = score
			}
		}
		if best >= 0.60 && best-second >= 0.15 {
			names[key] = label
			continue
		}
		duration, _ := entry["duration"].(float64)
		unmatched = append(unmatched, cluster{key, max(.5, duration), v})
	}
	sort.Slice(unmatched, func(i, j int) bool {
		if unmatched[i].weight == unmatched[j].weight {
			return unmatched[i].key < unmatched[j].key
		}
		return unmatched[i].weight > unmatched[j].weight
	})
	next := 0
	newLabel := func() string { next++; return "说话人 " + strconv.Itoa(next) }
	for _, item := range unmatched {
		idx, best := -1, 0.0
		for i, g := range groups {
			if score := voiceSimilarity(g.vector, item.vector); score > best {
				idx, best = i, score
			}
		}
		if best < .68 {
			label := newLabel()
			names[item.key] = label
			groups = append(groups, cluster{label, item.weight, item.vector})
			continue
		}
		g := &groups[idx]
		names[item.key] = g.key
		norm := 0.0
		for i, v := range g.vector {
			x := g.weight*v + item.weight*item.vector[i]
			g.vector[i] = x
			norm += x * x
		}
		norm = math.Sqrt(norm)
		for i := range g.vector {
			g.vector[i] /= norm
		}
		g.weight += item.weight
	}
	for _, seg := range segments {
		key := segmentCluster(seg)
		if names[key] == "" {
			names[key] = newLabel()
		}
	}
	return names
}

type voiceSample struct {
	ID, Name, Episode, Show, Title, Model string
	Vector                                []float64
}
type voiceRegistry struct {
	People  []object
	Samples []voiceSample
}

// Cross-show lookup can expand only inside a library the editor can maintain.
const voiceShowScope = `(e.show_id=$1 OR ($2 AND EXISTS(
	SELECT FROM podcast_library_shows source JOIN podcast_library_shows target USING(library_id) JOIN podcast_library_members g USING(library_id)
	WHERE g.user_id=$3 AND g.role IN ('manager','editor') AND source.show_id=$1 AND target.show_id=e.show_id)))`

func podcastVoices(ctx context.Context, db bookAudioQuery, show, actor string, cross bool) (voiceRegistry, error) {
	registry := voiceRegistry{People: []object{}}
	rows, err := db.Query(ctx, `SELECT a.person_id,a.name,a.episode_id,e.show_id,coalesce(e.metadata->>'title',''),coalesce(a.sample_model,''),a.sample_json
 FROM podcast_episode_people a JOIN podcast_episodes e ON e.id=a.episode_id JOIN podcast_episode_transcripts t ON t.episode_id=e.id
 WHERE a.person_id IS NOT NULL AND `+voiceShowScope+` AND t.speaker_map_json->>a.speaker_id=a.name
 ORDER BY a.name,a.person_id,a.episode_id,a.speaker_id`, show, cross, actor)
	if err != nil {
		return registry, err
	}
	defer rows.Close()
	seen := map[string]bool{}
	for rows.Next() {
		var v voiceSample
		if err = rows.Scan(&v.ID, &v.Name, &v.Episode, &v.Show, &v.Title, &v.Model, &v.Vector); err != nil {
			return registry, err
		}
		if !seen[v.ID] {
			registry.People = append(registry.People, object{"id": v.ID, "name": v.Name})
			seen[v.ID] = true
		}
		if len(v.Vector) > 0 {
			registry.Samples = append(registry.Samples, v)
		}
	}
	return registry, rows.Err()
}

type voiceCandidate struct {
	ID      string  `json:"person_id"`
	Name    string  `json:"name"`
	Score   float64 `json:"score"`
	Source  string  `json:"source"`
	Title   string  `json:"episode_title"`
	Episode string  `json:"episode_id"`
	Show    string  `json:"podcast_id"`
}
type voiceGroup struct {
	Key         string           `json:"speaker_id"`
	Name        string           `json:"name"`
	Duration    float64          `json:"duration"`
	Clip        object           `json:"clip"`
	Segments    []object         `json:"segments"`
	Person      *string          `json:"person_id"`
	Auto        *float64         `json:"auto_score"`
	Remembered  bool             `json:"remembered"`
	CanRemember bool             `json:"can_remember"`
	HasVoice    bool             `json:"has_voice"`
	Reason      string           `json:"reason"`
	Candidates  []voiceCandidate `json:"candidates"`
	vector      []float64
	longest     float64
	override    bool
}
type episodeVoices struct {
	ID, Show, Model string
	Version, Dim    int
	Reviewed        bool
	Aliases         map[string]string
	Segments        []object
	Clusters        map[string]object
	Groups          []*voiceGroup
	ByKey           map[string]*voiceGroup
	Registry        voiceRegistry
}

func loadEpisodeVoices(ctx context.Context, db mediaQuery, episode, actor string, cross, lock bool) (episodeVoices, error) {
	return episodeVoiceData(ctx, db, episode, actor, cross, lock, nil)
}
func episodeVoiceData(ctx context.Context, db mediaQuery, episode, actor string, cross, lock bool, registry *voiceRegistry) (episodeVoices, error) {
	t := episodeVoices{ID: episode, ByKey: map[string]*voiceGroup{}, Groups: []*voiceGroup{}}
	query := `SELECT e.show_id,t.transcript_version,t.review_scope NOT IN ('none','unreviewed'),t.speaker_map_json,
 coalesce(t.embedding_model,''),coalesce(t.embedding_dim,0),t.cluster_embeddings_json,coalesce(nullif(t.polished_segments_json,'null'::jsonb),t.raw_segments_json)
 FROM podcast_episode_transcripts t JOIN podcast_episodes e ON e.id=t.episode_id WHERE t.episode_id=$1 AND t.status='ready'`
	if lock {
		query += " FOR UPDATE OF t"
	}
	err := db.QueryRow(ctx, query, episode).Scan(&t.Show, &t.Version, &t.Reviewed, &t.Aliases, &t.Model, &t.Dim, &t.Clusters, &t.Segments)
	if err == pgx.ErrNoRows {
		return t, failure(404, "podcast_transcript_not_found")
	}
	if err != nil {
		return t, err
	}
	if registry != nil {
		t.Registry = *registry
	} else if t.Registry, err = podcastVoices(ctx, db, t.Show, actor, cross); err != nil {
		return t, err
	}
	for i, seg := range t.Segments {
		key := segmentCluster(seg)
		g := t.ByKey[key]
		if g == nil {
			name := t.Aliases[key]
			if name == "" {
				name, _ = seg["speaker"].(string)
			}
			g = &voiceGroup{Key: key, Name: name, Candidates: []voiceCandidate{}}
			t.ByKey[key] = g
			t.Groups = append(t.Groups, g)
		}
		start, _ := seg["start"].(float64)
		end, _ := seg["end"].(float64)
		g.Duration += end - start
		if end-start > g.longest {
			g.longest = end - start
			g.Clip = object{"start": start, "end": min(end, start+12)}
		}
		if name, _ := seg["speaker_override"].(string); name != "" {
			g.override = true
		}
		text, _ := seg["text"].(string)
		excerpt, _ := truncateReviewText(text, 100)
		g.Segments = append(g.Segments, object{"index": i, "start": start, "end": end, "text": excerpt, "override": seg["speaker_override"]})
	}
	rows, err := db.Query(ctx, `SELECT speaker_id,name,person_id,sample_json IS NOT NULL,auto_score FROM podcast_episode_people WHERE episode_id=$1`, episode)
	if err != nil {
		return t, err
	}
	defer rows.Close()
	for rows.Next() {
		var key, name string
		var person *string
		var remembered bool
		var auto *float64
		if err = rows.Scan(&key, &name, &person, &remembered, &auto); err != nil {
			return t, err
		}
		if g := t.ByKey[key]; g != nil && g.Name == name {
			g.Person, g.Remembered, g.Reason = person, remembered, "confirmed"
			if !t.Reviewed {
				g.Auto = auto
			}
		}
	}
	if err = rows.Err(); err != nil {
		return t, err
	}
	var denied map[string]map[string]bool
	if err = db.QueryRow(ctx, `SELECT coalesce(jsonb_object_agg(speaker_id,ids),'{}') FROM
 (SELECT speaker_id,jsonb_object_agg(person_id,true) AS ids FROM podcast_speaker_rejections WHERE episode_id=$1 GROUP BY speaker_id) d`, episode).Scan(&denied); err != nil {
		return t, err
	}
	for _, g := range t.Groups {
		entry := t.Clusters[g.Key]
		g.vector = voiceVector(entry)
		g.HasVoice = t.Model != "" && len(g.vector) > 0 && len(g.vector) == t.Dim && (entry["embedding_model"] == nil || entry["embedding_model"] == t.Model)
		effective := g.Duration
		if dur, ok := entry["duration"].(float64); ok && g.HasVoice {
			effective = min(effective, dur)
		}
		g.Duration = math.Round(g.Duration*1000) / 1000
		g.CanRemember = g.HasVoice && !g.override && effective >= 3
		switch {
		case g.override:
			g.Reason = "line_override"
		case effective < 3:
			g.Reason = "short_speech"
		case g.Reason == "confirmed":
		case t.Reviewed:
			g.Reason = "reviewed"
		case !g.HasVoice:
			g.Reason = "missing_voice"
		default:
			g.match(t.Model, t.Registry.Samples, denied[g.Key])
		}
	}
	return t, nil
}
func (g *voiceGroup) match(model string, samples []voiceSample, denied map[string]bool) {
	if len(samples) == 0 {
		g.Reason = "no_samples"
		return
	}
	best := map[string]voiceCandidate{}
	g.Reason = "incompatible_model"
	for _, sample := range samples {
		if sample.Model != model || len(g.vector) != len(sample.Vector) {
			continue
		}
		g.Reason = "rejected"
		if denied[sample.ID] {
			continue
		}
		score := math.Round(voiceSimilarity(g.vector, sample.Vector)*1e5) / 1e5
		if prev, ok := best[sample.ID]; !ok || score > prev.Score {
			best[sample.ID] = voiceCandidate{sample.ID, sample.Name, score, "confirmed_sample", sample.Title, sample.Episode, sample.Show}
		}
	}
	if len(best) == 0 {
		return
	}
	ranked := make([]voiceCandidate, 0, len(best))
	for _, v := range best {
		ranked = append(ranked, v)
	}
	sort.Slice(ranked, func(i, j int) bool {
		if ranked[i].Score == ranked[j].Score {
			return ranked[i].ID < ranked[j].ID
		}
		return ranked[i].Score > ranked[j].Score
	})
	if ranked[0].Score < .65 {
		g.Reason = "low_similarity"
		return
	}
	g.Candidates = ranked[:min(len(ranked), 2)]
	g.Reason = "confirm"
	if len(ranked) > 1 && math.Round((ranked[0].Score-ranked[1].Score)*1e5) < 5000 {
		g.Reason = "ambiguous"
	}
}
func (t *episodeVoices) assign(ctx context.Context, tx pgx.Tx, key, name, person string, remember bool, batch string, score *float64) error {
	var sample []float64
	var model, previous *string
	if remember {
		if g := t.ByKey[key]; g != nil && g.CanRemember {
			sample = g.vector
			model = &t.Model
		} else {
			return failure(422, "podcast_voice_unavailable")
		}
	}
	if score != nil || batch != "" {
		previous = nullIfEmpty(t.Aliases[key])
	}
	_, err := tx.Exec(ctx, `INSERT INTO podcast_episode_people(episode_id,speaker_id,name,person_id,sample_model,sample_json,batch_id,previous_name,auto_score)
 VALUES($1,$2,$3,$4,$5,$6,$7,$8,$9) ON CONFLICT(episode_id,speaker_id) DO UPDATE SET name=excluded.name,person_id=excluded.person_id,sample_model=excluded.sample_model,
 sample_json=excluded.sample_json,batch_id=excluded.batch_id,previous_name=excluded.previous_name,auto_score=excluded.auto_score`, t.ID, key, name, nullIfEmpty(person), model, sample, nullIfEmpty(batch), previous, score)
	if err != nil {
		return err
	}
	t.Aliases[key] = name
	if person != "" {
		_, err = tx.Exec(ctx, "DELETE FROM podcast_speaker_rejections WHERE episode_id=$1 AND speaker_id=$2 AND person_id=$3", t.ID, key, person)
	}
	return err
}
func (t *episodeVoices) save(ctx context.Context, tx pgx.Tx, increment bool) (int, error) {
	names := map[string]bool{}
	for _, seg := range t.Segments {
		name, _ := seg["speaker_override"].(string)
		if name == "" {
			name = t.Aliases[segmentCluster(seg)]
		}
		names[name] = true
	}
	_, err := tx.Exec(ctx, `UPDATE podcast_episode_transcripts SET speaker_map_json=$2,speaker_count=$3,transcript_version=transcript_version+$4::boolean::int,updated_at=now() WHERE episode_id=$1`, t.ID, t.Aliases, len(names), increment)
	return len(names), err
}
