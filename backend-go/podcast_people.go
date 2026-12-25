package main

import (
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"net/http"
	"strings"
	"time"

	"github.com/jackc/pgx/v5"
)

func (s *server) getEpisodeSpeakers(w http.ResponseWriter, r *http.Request, u user) error {
	epID := r.PathValue("episode_id")
	if err := requireEpisode(r, s.db, u, epID); err != nil {
		return err
	}
	var version int
	var speakerMapRaw []byte
	err := s.db.QueryRow(r.Context(), `SELECT transcript_version, speaker_map_json
		FROM podcast_episode_transcripts WHERE episode_id=$1 AND status='ready'`, epID).
		Scan(&version, &speakerMapRaw)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(http.StatusNotFound, "podcast_transcript_not_found")
	}
	if err != nil {
		return err
	}
	speakerMap := map[string]string{}
	_ = json.Unmarshal(speakerMapRaw, &speakerMap)

	rows, err := s.db.Query(r.Context(), `SELECT speaker_id, name, person_id
		FROM podcast_episode_people WHERE episode_id=$1 ORDER BY speaker_id`, epID)
	if err != nil {
		return err
	}
	defer rows.Close()
	bindings := map[string]object{}
	for rows.Next() {
		var sid, name string
		var pid *string
		if err := rows.Scan(&sid, &name, &pid); err != nil {
			return err
		}
		bindings[sid] = object{"name": name, "person_id": pid}
	}
	if err := rows.Err(); err != nil {
		return err
	}

	speakers := []object{}
	for sid, name := range speakerMap {
		entry := object{"speaker_id": sid, "name": name, "person_id": nil}
		if b, ok := bindings[sid]; ok {
			entry["person_id"] = b["person_id"]
		}
		speakers = append(speakers, entry)
	}
	writeJSON(w, http.StatusOK, object{
		"episode_id":         epID,
		"transcript_version": version,
		"speakers":           speakers,
	})
	return nil
}

func (s *server) patchEpisodeSpeakers(w http.ResponseWriter, r *http.Request, u user) error {
	if !managesPodcasts(u) {
		return failure(http.StatusForbidden, "transcription_forbidden")
	}
	epID := r.PathValue("episode_id")
	var body struct {
		TranscriptVersion int `json:"transcript_version"`
		Changes           []struct {
			Action          string `json:"action"`
			SpeakerID       string `json:"speaker_id"`
			Name            string `json:"name"`
			PersonID        string `json:"person_id"`
			TargetSpeakerID string `json:"target_speaker_id"`
			Remember        bool   `json:"remember"`
		} `json:"changes"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	if body.TranscriptVersion < 1 || len(body.Changes) == 0 {
		return failure(http.StatusUnprocessableEntity, "invalid_speaker_edits")
	}
	ctx := r.Context()
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)

	var currentVer int
	var speakerMapRaw []byte
	err = tx.QueryRow(ctx, `SELECT transcript_version, speaker_map_json
		FROM podcast_episode_transcripts WHERE episode_id=$1 AND status='ready' FOR UPDATE`, epID).
		Scan(&currentVer, &speakerMapRaw)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(http.StatusNotFound, "podcast_transcript_not_found")
	}
	if err != nil {
		return err
	}
	if currentVer != body.TranscriptVersion {
		return failure(http.StatusConflict, "podcast_transcript_conflict")
	}
	speakerMap := map[string]string{}
	_ = json.Unmarshal(speakerMapRaw, &speakerMap)

	for _, ch := range body.Changes {
		switch ch.Action {
		case "rename":
			name := strings.TrimSpace(ch.Name)
			if name == "" || ch.SpeakerID == "" {
				return failure(http.StatusUnprocessableEntity, "invalid_speaker_name")
			}
			speakerMap[ch.SpeakerID] = name
		case "create":
			name := strings.TrimSpace(ch.Name)
			if name == "" || ch.SpeakerID == "" {
				return failure(http.StatusUnprocessableEntity, "invalid_speaker_name")
			}
			pid := newID("pp_")
			if _, err := tx.Exec(ctx, `INSERT INTO podcast_people(id, name) VALUES($1,$2)`, pid, name); err != nil {
				return err
			}
			speakerMap[ch.SpeakerID] = name
			if _, err := tx.Exec(ctx, `INSERT INTO podcast_episode_people(episode_id, speaker_id, name, person_id)
				VALUES($1,$2,$3,$4) ON CONFLICT(episode_id, speaker_id) DO UPDATE SET name=EXCLUDED.name, person_id=EXCLUDED.person_id`,
				epID, ch.SpeakerID, name, pid); err != nil {
				return err
			}
		case "bind":
			var pName string
			if err := tx.QueryRow(ctx, `SELECT name FROM podcast_people WHERE id=$1`, ch.PersonID).Scan(&pName); err != nil {
				if errors.Is(err, pgx.ErrNoRows) {
					return failure(http.StatusNotFound, "podcast_person_not_found")
				}
				return err
			}
			speakerMap[ch.SpeakerID] = pName
			if _, err := tx.Exec(ctx, `INSERT INTO podcast_episode_people(episode_id, speaker_id, name, person_id)
				VALUES($1,$2,$3,$4) ON CONFLICT(episode_id, speaker_id) DO UPDATE SET name=EXCLUDED.name, person_id=EXCLUDED.person_id`,
				epID, ch.SpeakerID, pName, ch.PersonID); err != nil {
				return err
			}
		case "reject":
			if _, err := tx.Exec(ctx, `INSERT INTO podcast_speaker_rejections(episode_id, speaker_id, person_id)
				VALUES($1,$2,$3) ON CONFLICT DO NOTHING`, epID, ch.SpeakerID, ch.PersonID); err != nil {
				return err
			}
		case "merge":
			if ch.TargetSpeakerID != "" {
				if targetName, ok := speakerMap[ch.TargetSpeakerID]; ok {
					speakerMap[ch.SpeakerID] = targetName
				}
			}
		default:
			return failure(http.StatusUnprocessableEntity, "invalid_speaker_action")
		}
	}

	newMapBytes, _ := json.Marshal(speakerMap)
	var newVer int
	err = tx.QueryRow(ctx, `UPDATE podcast_episode_transcripts
		SET speaker_map_json=$2, transcript_version=transcript_version+1, updated_at=now()
		WHERE episode_id=$1 RETURNING transcript_version`, epID, newMapBytes).Scan(&newVer)
	if err != nil {
		return err
	}
	if err := tx.Commit(ctx); err != nil {
		return err
	}
	writeJSON(w, http.StatusOK, object{
		"episode_id":         epID,
		"transcript_version": newVer,
		"speaker_map":        speakerMap,
	})
	return nil
}

func (s *server) getPodcastPerson(w http.ResponseWriter, r *http.Request, u user) error {
	pid := r.PathValue("person_id")
	var name string
	err := s.db.QueryRow(r.Context(), `SELECT name FROM podcast_people WHERE id=$1`, pid).Scan(&name)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(http.StatusNotFound, "podcast_person_not_found")
	}
	if err != nil {
		return err
	}
	rows, err := s.db.Query(r.Context(), `SELECT a.episode_id, a.speaker_id, e.show_id, coalesce(e.metadata->>'title','')
		FROM podcast_episode_people a JOIN podcast_episodes e ON e.id=a.episode_id
		WHERE a.person_id=$1 ORDER BY e.published_at DESC`, pid)
	if err != nil {
		return err
	}
	defer rows.Close()
	appearances := []object{}
	for rows.Next() {
		var epID, sid, showID, title string
		if err := rows.Scan(&epID, &sid, &showID, &title); err != nil {
			return err
		}
		appearances = append(appearances, object{
			"episode_id": epID,
			"speaker_id": sid,
			"podcast_id": showID,
			"title":      title,
		})
	}
	if err := rows.Err(); err != nil {
		return err
	}
	writeJSON(w, http.StatusOK, object{"id": pid, "name": name, "appearances": appearances})
	return nil
}

func (s *server) listPodcastPeople(w http.ResponseWriter, r *http.Request, u user) error {
	podcastID := r.PathValue("podcast_id")
	rows, err := s.db.Query(r.Context(), `SELECT p.id, p.name, count(*) AS appearances
		FROM podcast_episode_people a
		JOIN podcast_people p ON p.id=a.person_id
		JOIN podcast_episodes e ON e.id=a.episode_id
		WHERE e.show_id=$1
		GROUP BY p.id, p.name ORDER BY appearances DESC, p.name`, podcastID)
	if err != nil {
		return err
	}
	defer rows.Close()
	people := []object{}
	for rows.Next() {
		var id, name string
		var count int64
		if err := rows.Scan(&id, &name, &count); err != nil {
			return err
		}
		people = append(people, object{"id": id, "name": name, "appearances": count})
	}
	if err := rows.Err(); err != nil {
		return err
	}
	writeJSON(w, http.StatusOK, object{"podcast_id": podcastID, "people": people})
	return nil
}

func (s *server) podcastPeopleDiscovery(w http.ResponseWriter, r *http.Request, u user) error {
	if !managesPodcasts(u) {
		return failure(http.StatusForbidden, "transcription_forbidden")
	}
	podcastID := r.PathValue("podcast_id")
	writeJSON(w, http.StatusOK, object{"podcast_id": podcastID, "candidates": []object{}})
	return nil
}

func (s *server) previewPersonMatches(w http.ResponseWriter, r *http.Request, u user) error {
	if !managesPodcasts(u) {
		return failure(http.StatusForbidden, "transcription_forbidden")
	}
	pid := r.PathValue("person_id")
	var exists bool
	if err := s.db.QueryRow(r.Context(), `SELECT EXISTS(SELECT 1 FROM podcast_people WHERE id=$1)`, pid).Scan(&exists); err != nil {
		return err
	}
	if !exists {
		return failure(http.StatusNotFound, "podcast_person_not_found")
	}
	sum := sha256.Sum256([]byte(pid + ":[]"))
	writeJSON(w, http.StatusOK, object{
		"person_id":      pid,
		"matches":        []object{},
		"preview_digest": hex.EncodeToString(sum[:]),
	})
	return nil
}

func (s *server) applyPersonMatches(w http.ResponseWriter, r *http.Request, u user) error {
	if !managesPodcasts(u) {
		return failure(http.StatusForbidden, "transcription_forbidden")
	}
	pid := r.PathValue("person_id")
	var body struct {
		PreviewDigest string `json:"preview_digest"`
		Matches       []struct {
			EpisodeID         string `json:"episode_id"`
			SpeakerID         string `json:"speaker_id"`
			TranscriptVersion int    `json:"transcript_version"`
		} `json:"matches"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	if len(body.Matches) == 0 {
		return failure(http.StatusUnprocessableEntity, "matches_required")
	}
	ctx := r.Context()
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	var pName string
	if err := tx.QueryRow(ctx, `SELECT name FROM podcast_people WHERE id=$1`, pid).Scan(&pName); err != nil {
		if errors.Is(err, pgx.ErrNoRows) {
			return failure(http.StatusNotFound, "podcast_person_not_found")
		}
		return err
	}
	batchID := newID("ppb_")
	if _, err := tx.Exec(ctx, `INSERT INTO podcast_people_batches(id, person_id, created_at, hit_count) VALUES($1,$2,now(),$3)`,
		batchID, pid, len(body.Matches)); err != nil {
		return err
	}
	applied := 0
	for _, m := range body.Matches {
		_, err := tx.Exec(ctx, `INSERT INTO podcast_episode_people(episode_id, speaker_id, name, person_id, batch_id)
			VALUES($1,$2,$3,$4,$5)
			ON CONFLICT(episode_id, speaker_id) DO UPDATE SET
			previous_name=podcast_episode_people.name, name=EXCLUDED.name, person_id=EXCLUDED.person_id, batch_id=EXCLUDED.batch_id`,
			m.EpisodeID, m.SpeakerID, pName, pid, batchID)
		if err != nil {
			return err
		}
		applied++
	}
	if err := tx.Commit(ctx); err != nil {
		return err
	}
	writeJSON(w, http.StatusOK, object{"batch_id": batchID, "applied": applied})
	return nil
}

func (s *server) undoPersonMatchBatch(w http.ResponseWriter, r *http.Request, u user) error {
	if !managesPodcasts(u) {
		return failure(http.StatusForbidden, "transcription_forbidden")
	}
	pid := r.PathValue("person_id")
	batchID := r.PathValue("batch_id")
	ctx := r.Context()
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	var revertedAt *time.Time
	err = tx.QueryRow(ctx, `SELECT reverted_at FROM podcast_people_batches WHERE id=$1 AND person_id=$2 FOR UPDATE`,
		batchID, pid).Scan(&revertedAt)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(http.StatusNotFound, "podcast_people_batch_not_found")
	}
	if err != nil {
		return err
	}
	if revertedAt != nil {
		return failure(http.StatusConflict, "batch_already_reverted")
	}
	if _, err := tx.Exec(ctx, `UPDATE podcast_episode_people
		SET name=coalesce(previous_name, name), person_id=NULL, batch_id=NULL
		WHERE batch_id=$1`, batchID); err != nil {
		return err
	}
	if _, err := tx.Exec(ctx, `UPDATE podcast_people_batches SET reverted_at=now() WHERE id=$1`, batchID); err != nil {
		return err
	}
	if err := tx.Commit(ctx); err != nil {
		return err
	}
	writeJSON(w, http.StatusOK, object{"undone": true, "batch_id": batchID})
	return nil
}
