package main

import (
	"context"
	"net/http"
	"sort"

	"github.com/jackc/pgx/v5"
)

type voiceHit struct {
	Episode string `json:"episode_id"`
	Key     string `json:"speaker_id"`
	Version int    `json:"transcript_version"`
}
type voiceScope struct {
	Episode string `json:"episode_id"`
	Cross   bool   `json:"cross_podcast"`
}
type voiceAnchor struct {
	vector   []float64
	episodes map[string]bool
	point    object
}

// Use one fixed exemplar per recurring voice; matches never train a new sample.
func inspectVoices(ctx context.Context, db mediaQuery, actor, show, person string, scope voiceScope) (object, map[voiceHit]bool, error) {
	if person != "" {
		if err := db.QueryRow(ctx, `SELECT show_id FROM podcast_episodes WHERE id=$1
			AND EXISTS(SELECT FROM podcast_episode_people WHERE episode_id=$1 AND person_id=$2)`, scope.Episode, person).Scan(&show); err != nil {
			if err == pgx.ErrNoRows {
				return nil, nil, failure(404, "podcast_person_not_found")
			}
			return nil, nil, err
		}
	}
	registry, err := podcastVoices(ctx, db, show, actor, scope.Cross)
	if err != nil {
		return nil, nil, err
	}
	rows, err := db.Query(ctx, `SELECT e.id,coalesce(e.metadata->>'title',''),e.show_id,p.title FROM podcast_episodes e JOIN podcast_shows p ON p.id=e.show_id
 JOIN podcast_episode_transcripts t ON t.episode_id=e.id WHERE `+voiceShowScope+` AND e.id<>$4 AND t.status='ready'
 AND t.embedding_model IS NOT NULL AND t.review_scope IN ('none','unreviewed') AND t.cluster_embeddings_json<>'{}' ORDER BY e.published_at DESC,e.id`, show, scope.Cross, actor, scope.Episode)
	if err != nil {
		return nil, nil, err
	}
	type episode struct{ ID, Title, Show, ShowTitle string }
	episodes, err := pgx.CollectRows(rows, pgx.RowToStructByPos[episode])
	if err != nil {
		return nil, nil, err
	}
	valid := map[voiceHit]bool{}
	matches, pending, recurring := []object{}, []object{}, []object{}
	type model struct {
		name string
		dim  int
	}
	anchors := map[model][]voiceAnchor{}
	for _, ep := range episodes {
		t, err := episodeVoiceData(ctx, db, ep.ID, actor, false, false, &registry)
		if err != nil {
			return nil, nil, err
		}
		unknown := map[string]*voiceGroup{}
		for _, g := range t.Groups {
			if len(g.Candidates) == 0 {
				if person == "" && (g.Reason == "low_similarity" || g.Reason == "no_samples" || g.Reason == "incompatible_model") {
					if old := unknown[g.Name]; old == nil || old.Duration < g.Duration {
						unknown[g.Name] = g
					}
				}
				continue
			}
			best := g.Candidates[0]
			point := object{"episode_id": ep.ID, "episode_title": ep.Title, "speaker_id": g.Key, "name": g.Name, "clip": g.Clip, "score": best.Score}
			if person == "" {
				point["candidate"], point["ambiguous"] = best.Name, g.Reason == "ambiguous"
				pending = append(pending, point)
			} else if g.Reason == "confirm" && best.ID == person {
				point["podcast_id"], point["podcast_title"], point["transcript_version"], point["source_episode_id"] = ep.Show, ep.ShowTitle, t.Version, best.Episode
				matches = append(matches, point)
				valid[voiceHit{ep.ID, g.Key, t.Version}] = true
			}
		}
		key := model{t.Model, t.Dim}
		pool := anchors[key]
		for _, g := range t.Groups {
			if unknown[g.Name] != g {
				continue
			}
			best, least := -1, 0
			similarity := 0.0
			for i, a := range pool {
				if score := voiceSimilarity(a.vector, g.vector); score > similarity {
					best, similarity = i, score
				}
				if len(a.episodes) < len(pool[least].episodes) {
					least = i
				}
			}
			if best >= 0 && similarity >= automaticVoiceThreshold {
				pool[best].episodes[ep.ID] = true
				continue
			}
			if len(pool) >= 64 {
				pool = append(pool[:least], pool[least+1:]...)
			}
			pool = append(pool, voiceAnchor{g.vector, map[string]bool{ep.ID: true}, object{"episode_id": ep.ID, "episode_title": ep.Title, "speaker_id": g.Key, "name": g.Name, "clip": g.Clip}})
		}
		anchors[key] = pool
	}
	if person != "" {
		return object{"matches": matches, "preview_digest": alignmentDigest([]any{person, scope, matches})}, valid, nil
	}
	for _, pool := range anchors {
		for _, a := range pool {
			if n := len(a.episodes); n >= 3 {
				a.point["episodes"] = n
				recurring = append(recurring, a.point)
			}
		}
	}
	sort.Slice(recurring, func(i, j int) bool { return recurring[i]["episodes"].(int) > recurring[j]["episodes"].(int) })
	return object{"pending": pending, "recurring": recurring}, nil, nil
}
func (s *server) podcastPeopleDiscovery(w http.ResponseWriter, r *http.Request, u user) error {
	if err := s.podcastRole(r, u, r.PathValue("podcast_id"), false); err != nil {
		return err
	}
	result, _, err := inspectVoices(r.Context(), s.db, u.ID, r.PathValue("podcast_id"), "", voiceScope{})
	if err != nil {
		return err
	}
	w.Header().Set("Cache-Control", "no-store")
	writeJSON(w, 200, result)
	return nil
}
func (s *server) previewPersonMatches(w http.ResponseWriter, r *http.Request, u user) error {
	var body voiceScope
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	if err := requirePodcastEpisodeEditor(r.Context(), s.db, u, body.Episode); err != nil {
		return err
	}
	result, _, err := inspectVoices(r.Context(), s.db, u.ID, "", r.PathValue("person_id"), body)
	if err != nil {
		return err
	}
	writeJSON(w, 200, result)
	return nil
}
func (s *server) applyPersonMatches(w http.ResponseWriter, r *http.Request, u user) error {
	var body struct {
		voiceScope
		Digest string     `json:"preview_digest"`
		Hits   []voiceHit `json:"matches"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	if len(body.Hits) == 0 {
		return failure(422, "matches_required")
	}
	ctx := r.Context()
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	if err := requirePodcastEpisodeEditor(ctx, tx, u, body.Episode); err != nil {
		return err
	}
	person := r.PathValue("person_id")
	preview, valid, err := inspectVoices(ctx, tx, u.ID, "", person, body.voiceScope)
	if err != nil {
		return err
	}
	conflict := failure(409, "podcast_transcript_conflict")
	if preview["preview_digest"] != body.Digest {
		return conflict
	}
	grouped := map[string][]voiceHit{}
	episodes := []string{}
	for _, hit := range body.Hits {
		if !valid[hit] {
			return conflict
		}
		delete(valid, hit)
		if grouped[hit.Episode] == nil {
			episodes = append(episodes, hit.Episode)
		}
		grouped[hit.Episode] = append(grouped[hit.Episode], hit)
	}
	batch := newID("ppb_")
	var name string
	if err = tx.QueryRow(ctx, `SELECT name FROM podcast_people WHERE id=$1`, person).Scan(&name); err != nil {
		return err
	}
	if _, err = tx.Exec(ctx, `INSERT INTO podcast_people_batches(id,person_id,hit_count) VALUES($1,$2,$3)`, batch, person, len(body.Hits)); err != nil {
		return err
	}
	for _, episode := range episodes {
		t, err := loadEpisodeVoices(ctx, tx, episode, u.ID, body.Cross, true)
		if err != nil {
			return err
		}
		for _, hit := range grouped[episode] {
			g := t.ByKey[hit.Key]
			if t.Version != hit.Version || g == nil || g.Reason != "confirm" || g.Candidates[0].ID != person {
				return conflict
			}
			if err = t.assign(ctx, tx, hit.Key, name, person, false, batch, nil); err != nil {
				return err
			}
		}
		if _, err = t.save(ctx, tx, true); err != nil {
			return err
		}
	}
	if err = tx.Commit(ctx); err != nil {
		return err
	}
	writeJSON(w, 200, object{"batch_id": batch, "applied": len(body.Hits), "episode_ids": episodes})
	return nil
}
func (s *server) undoPersonMatchBatch(w http.ResponseWriter, r *http.Request, u user) error {
	ctx := r.Context()
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	var count int
	batch := r.PathValue("batch_id")
	err = tx.QueryRow(ctx, `UPDATE podcast_people_batches SET reverted_at=now() WHERE id=$1 AND person_id=$2 AND reverted_at IS NULL RETURNING hit_count`, batch, r.PathValue("person_id")).Scan(&count)
	if err == pgx.ErrNoRows {
		return failure(409, "podcast_transcript_conflict")
	}
	if err != nil {
		return err
	}
	rows, err := tx.Query(ctx, `DELETE FROM podcast_episode_people WHERE batch_id=$1 RETURNING episode_id,speaker_id,name,previous_name`, batch)
	if err != nil {
		return err
	}
	type previous struct {
		Episode, Key, Name string
		Before             *string
	}
	items, err := pgx.CollectRows(rows, pgx.RowToStructByPos[previous])
	if err != nil {
		return err
	}
	grouped := map[string][]previous{}
	for _, item := range items {
		grouped[item.Episode] = append(grouped[item.Episode], item)
	}
	restored := 0
	changed := []string{}
	for ep, items := range grouped {
		if err := requirePodcastEpisodeEditor(ctx, tx, u, ep); err != nil {
			return err
		}
		t, err := loadEpisodeVoices(ctx, tx, ep, u.ID, false, true)
		if err != nil {
			return err
		}
		initial := restored
		for _, item := range items {
			if t.Aliases[item.Key] == item.Name {
				if item.Before == nil {
					delete(t.Aliases, item.Key)
				} else {
					t.Aliases[item.Key] = *item.Before
				}
				restored++
			}
		}
		if restored > initial {
			if _, err = t.save(ctx, tx, true); err != nil {
				return err
			}
			changed = append(changed, ep)
		}
	}
	if err = tx.Commit(ctx); err != nil {
		return err
	}
	writeJSON(w, 200, object{"restored": restored, "skipped": count - restored, "episode_ids": changed})
	return nil
}
