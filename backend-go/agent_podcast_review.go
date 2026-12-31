package main

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"net/http"
	"strings"
	"unicode/utf8"

	"github.com/jackc/pgx/v5"
)

type podcastSpeakerAlias struct {
	Cluster string `json:"cluster_id"`
	Speaker string `json:"speaker"`
}

type podcastReview struct {
	Episode string                         `json:"episode_id"`
	Version int                            `json:"transcript_version"`
	Scope   string                         `json:"review_scope"`
	Aliases []podcastSpeakerAlias          `json:"speaker_aliases"`
	Patches []podcastTranscriptReviewPatch `json:"patches"`
}

type podcastReviewState struct {
	Show, Title, Scope    string
	Version, SpeakerCount int
	Polished              bool
	Aliases               map[string]string
	Segments              []object
}

func loadPodcastReview(ctx context.Context, db pgx.Tx, episode string) (podcastReviewState, error) {
	var state podcastReviewState
	query := `SELECT left(p.title,200),left(coalesce(e.metadata->>'title',''),200),t.review_scope,t.transcript_version,t.speaker_count,
	t.polished_segments_json IS NOT NULL AND t.polished_segments_json NOT IN ('null','[]'),t.speaker_map_json,
	coalesce(nullif(nullif(t.polished_segments_json,'null'),'[]'),t.raw_segments_json)
	FROM podcast_episode_transcripts t JOIN podcast_episodes e ON e.id=t.episode_id JOIN podcast_shows p ON p.id=e.show_id
	WHERE t.episode_id=$1 AND t.status='ready' FOR UPDATE OF t`
	err := db.QueryRow(ctx, query, episode).Scan(&state.Show, &state.Title, &state.Scope, &state.Version, &state.SpeakerCount, &state.Polished, &state.Aliases, &state.Segments)
	if errors.Is(err, pgx.ErrNoRows) {
		return state, failure(404, "podcast_transcript_not_found")
	}
	return state, err
}

func reviewedSpeaker(seg object, aliases map[string]string) string {
	if name, _ := seg["speaker_override"].(string); name != "" {
		return name
	}
	if name := aliases[segmentCluster(seg)]; name != "" {
		return name
	}
	name, _ := seg["speaker"].(string)
	return name
}

// Read and review project the same names. Only draft previews clip long text.
// Worker-only metadata (including embeddings) never leaves this projection.
func podcastReviewSegment(index int, seg object, aliases map[string]string) object {
	key := segmentCluster(seg)
	alias := aliases[key]
	if alias == "" {
		alias, _ = seg["speaker"].(string)
	}
	override, _ := seg["speaker_override"].(string)
	speaker, _ := truncateReviewText(reviewedSpeaker(seg, aliases), 80)
	alias, _ = truncateReviewText(alias, 80)
	original, _ := seg["text"].(string)

	var cluster any
	if key != "" && utf8.RuneCountInString(key) <= 128 {
		cluster = key
	}
	return object{"index": index, "start": seg["start"], "end": seg["end"], "speaker": speaker, "speaker_alias": alias, "speaker_overridden": override != "", "cluster_id": cluster, "text": original, "text_truncated": false}
}

func (change podcastReview) preview(state podcastReviewState) (object, error) {
	invalid := failure(422, "agent_invalid_input")
	if change.Version < 1 || (change.Scope != "complete" && change.Scope != "partial") || len(change.Patches) > 100 || len(change.Aliases) > 32 || (change.Scope == "partial" && len(change.Patches)+len(change.Aliases) == 0) {
		return nil, invalid
	}
	if change.Version != state.Version {
		return nil, failure(409, "podcast_transcript_conflict")
	}
	clusters := map[string]string{}
	for _, seg := range state.Segments {
		key := segmentCluster(seg)
		name, _ := seg["speaker"].(string)
		if state.Aliases[key] != "" {
			name = state.Aliases[key]
		}
		clusters[key] = name
	}
	oldAliases, oldPatches := []object{}, []object{}
	proposed := map[string]string{}
	for _, item := range change.Aliases {
		old, ok := clusters[item.Cluster]
		if !ok || item.Cluster == "" || utf8.RuneCountInString(item.Cluster) > 128 || proposed[item.Cluster] != "" || strings.TrimSpace(item.Speaker) == "" || utf8.RuneCountInString(item.Speaker) > 80 || old == item.Speaker {
			return nil, invalid
		}
		name, _ := truncateReviewText(old, 80)
		oldAliases = append(oldAliases, object{"cluster_id": item.Cluster, "speaker": name})
		proposed[item.Cluster] = item.Speaker
	}
	seen := map[int]bool{}
	total := 0
	for _, patch := range change.Patches {
		if patch.Index == nil || *patch.Index < 0 || *patch.Index >= len(state.Segments) || seen[*patch.Index] {
			return nil, invalid
		}
		index := *patch.Index
		seen[index] = true
		seg := state.Segments[index]
		old, _ := seg["text"].(string)
		previous := podcastReviewSegment(index, seg, state.Aliases)
		previous["text"], previous["text_truncated"] = truncateReviewText(old, 2000)
		key := segmentCluster(seg)
		override, _ := seg["speaker_override"].(string)
		speaker := reviewedSpeaker(seg, state.Aliases)
		next := speaker
		if override == "" && proposed[key] != "" {
			next = proposed[key]
		}
		if patch.Text != nil {
			n := utf8.RuneCountInString(*patch.Text)
			total += n
			if previous["text_truncated"] == true || strings.TrimSpace(*patch.Text) == "" || n > 2000 || total > 20000 {
				return nil, invalid
			}
		}
		if patch.Speaker != nil && (strings.TrimSpace(*patch.Speaker) == "" || utf8.RuneCountInString(*patch.Speaker) > 80) {
			return nil, invalid
		}
		if (patch.Text == nil || *patch.Text == old) && (patch.Speaker == nil || *patch.Speaker == next) {
			return nil, invalid
		}
		oldPatches = append(oldPatches, previous)
	}
	return object{"episode_title": state.Title, "podcast_title": state.Show, "segment_count": len(state.Segments), "speaker_aliases": oldAliases, "patches": oldPatches}, nil
}

func (s *server) createPodcastReview(r *http.Request, u user, raw json.RawMessage, tool bool) (any, error) {
	if err := s.agentRequireScope(r, u, "library:read"); err != nil {
		return nil, err
	}
	if err := s.agentRequireScope(r, u, "library:manage"); err != nil {
		return nil, err
	}
	var body struct {
		Kind     string          `json:"kind"`
		Title    string          `json:"title"`
		Payload  podcastReview   `json:"payload"`
		Evidence []agentEvidence `json:"evidence"`
		Key      string          `json:"idempotency_key"`
		Summary  *bool           `json:"summary"`
	}
	if err := decodeScopedArgs(raw, &body); err != nil {
		return nil, err
	}
	change := body.Payload
	body.Title = strings.TrimSpace(body.Title)
	if body.Title == "" || utf8.RuneCountInString(body.Title) > 200 || len(body.Key) > 128 || len(body.Evidence) == 0 || strings.TrimSpace(change.Episode) == "" || utf8.RuneCountInString(change.Episode) > 128 {
		return nil, failure(422, "agent_invalid_input")
	}
	if err := requirePodcastEpisodeEditor(r.Context(), s.db, u, change.Episode); err != nil {
		return nil, err
	}
	if err := validateDraftEvidence(body.Evidence); err != nil {
		return nil, err
	}
	if change.Aliases == nil {
		change.Aliases = []podcastSpeakerAlias{}
	}
	if change.Patches == nil {
		change.Patches = []podcastTranscriptReviewPatch{}
	}
	ctx := r.Context()
	id := newID("review_")
	if body.Key != "" {
		id = importID(reviewKindPodcastTranscript, u.ID, body.Key)
	}
	tx, err := s.beginEvents(ctx)
	if err != nil {
		return nil, err
	}
	defer tx.Rollback(ctx)
	var same bool
	err = tx.QueryRow(ctx, `SELECT title=$3 AND payload=$4 AND evidence=$5 FROM go_agent_drafts WHERE id=$1 AND user_id=$2`, id, u.ID, body.Title, change, body.Evidence).Scan(&same)
	if errors.Is(err, pgx.ErrNoRows) {
		state, err := loadPodcastReview(ctx, tx, change.Episode)
		if err != nil {
			return nil, err
		}
		before, err := change.preview(state)
		if err != nil {
			return nil, err
		}
		data, err := json.Marshal([]any{before, change})
		if err != nil {
			return nil, err
		}
		hash := sha256.Sum256(data)
		if _, err = tx.Exec(ctx, `INSERT INTO go_agent_drafts(id,user_id,kind,title,payload,evidence,before_values,preview_digest) VALUES($1,$2,$3,$4,$5,$6,$7,$8)`, id, u.ID, body.Kind, body.Title, change, body.Evidence, before, hex.EncodeToString(hash[:])); err != nil {
			return nil, err
		}
		if err = agentNotify(ctx, tx, u.ID, "draft.pending", "草案待确认", body.Title, &id, false); err != nil {
			return nil, err
		}
	} else if err != nil {
		return nil, err
	} else if !same {
		return nil, failure(409, "agent_idempotency_conflict")
	}
	if err := tx.Commit(ctx); err != nil {
		return nil, err
	}
	data, err := s.agentDraft(ctx, u, id)
	if err != nil || !tool {
		return data, err
	}
	result, err := s.agentMaybeAutoApply(r, u, id, body.Kind, data)
	if err != nil || (body.Summary != nil && !*body.Summary) {
		return result, err
	}
	var summary object
	if err = json.Unmarshal(result.(json.RawMessage), &summary); err != nil {
		return nil, err
	}
	delete(summary, "payload")
	delete(summary, "before")
	delete(summary, "evidence")
	return summary, nil
}

// Store only overwritten fields in the private undo record. The original
// speech recognition result and the timeline are never edited.
type podcastReviewSnapshot struct {
	Kind     string             `json:"kind"`
	Episode  string             `json:"episode_id"`
	Version  int                `json:"applied_version"`
	Scope    string             `json:"review_scope"`
	Speakers int                `json:"speaker_count"`
	Polished bool               `json:"polished"`
	Aliases  map[string]*string `json:"aliases"`
	Patches  map[int]object     `json:"patches"`
}

func (change podcastReview) apply(ctx context.Context, tx pgx.Tx) ([]byte, error) {
	state, err := loadPodcastReview(ctx, tx, change.Episode)
	if err != nil {
		return nil, err
	}
	if change.Version != state.Version {
		return nil, failure(409, "podcast_transcript_conflict")
	}
	snap := podcastReviewSnapshot{Kind: reviewKindPodcastTranscript, Episode: change.Episode, Version: state.Version + 1, Scope: state.Scope, Speakers: state.SpeakerCount, Polished: state.Polished, Aliases: map[string]*string{}, Patches: map[int]object{}}
	for _, alias := range change.Aliases {
		if old, ok := state.Aliases[alias.Cluster]; ok {
			snap.Aliases[alias.Cluster] = &old
		} else {
			snap.Aliases[alias.Cluster] = nil
		}
		state.Aliases[alias.Cluster] = alias.Speaker
	}
	for _, patch := range change.Patches {
		index := *patch.Index
		seg := state.Segments[index]
		if state.Polished {
			snap.Patches[index] = object{"text": seg["text"], "speaker_override": seg["speaker_override"]}
		}
		if patch.Text != nil {
			seg["text"] = *patch.Text
		}
		if patch.Speaker != nil {
			seg["speaker_override"] = *patch.Speaker
		}
	}
	names := map[string]bool{}
	for _, seg := range state.Segments {
		names[reviewedSpeaker(seg, state.Aliases)] = true
	}
	if !state.Polished && len(change.Patches) == 0 {
		state.Segments = nil
	}
	if _, err = tx.Exec(ctx, `UPDATE podcast_episode_transcripts SET polished_segments_json=$2,speaker_map_json=$3,speaker_count=$4,review_scope=$5,transcript_version=transcript_version+1,updated_at=now() WHERE episode_id=$1`, change.Episode, state.Segments, state.Aliases, len(names), change.Scope); err != nil {
		return nil, err
	}
	return json.Marshal(snap)
}

func restorePodcastReview(ctx context.Context, tx *eventTx, u user, row agentRevertRow) error {
	if err := agentPodcastReviewManager(u); err != nil {
		return err
	}
	var snap podcastReviewSnapshot
	if err := json.Unmarshal(row.Raw, &snap); err != nil {
		return err
	}
	if err := requirePodcastEpisodeEditor(ctx, tx, u, snap.Episode); err != nil {
		return err
	}
	state, err := loadPodcastReview(ctx, tx, snap.Episode)
	if err != nil {
		return err
	}
	if state.Version != snap.Version {
		return agentRevertConflict{ObjectID: snap.Episode, Reason: "version_conflict", Expected: snap.Version, Current: &state.Version}
	}
	for key, name := range snap.Aliases {
		if name == nil {
			delete(state.Aliases, key)
		} else {
			state.Aliases[key] = *name
		}
	}
	for index, patch := range snap.Patches {
		for key, value := range patch {
			if value == nil {
				delete(state.Segments[index], key)
			} else {
				state.Segments[index][key] = value
			}
		}
	}
	if !snap.Polished {
		state.Segments = nil
	}
	if _, err = tx.Exec(ctx, `UPDATE podcast_episode_transcripts SET polished_segments_json=$2,speaker_map_json=$3,speaker_count=$4,review_scope=$5,transcript_version=transcript_version+1,updated_at=now() WHERE episode_id=$1`, snap.Episode, state.Segments, state.Aliases, snap.Speakers, snap.Scope); err != nil {
		return err
	}
	return finishDraftRevert(ctx, tx, u, row, snap.Episode)
}
