package main

import (
	"errors"
	"github.com/jackc/pgx/v5"
	"math"
	"net/http"
	"slices"
	"sort"
	"strconv"
	"strings"
)

func shiftLyricLine(line *lyricLine, delta int) error {
	for _, field := range []**int{&line.TimeMS, &line.EndMS} {
		if *field != nil {
			value := **field + delta
			if value < 0 {
				return failure(422, "lyrics_negative_time")
			}
			*field = &value
		}
	}
	for i := range line.Words {
		word := &line.Words[i]
		word.Start += int64(delta)
		word.End += int64(delta)
		if word.Start < 0 {
			return failure(422, "lyrics_negative_time")
		}
	}
	return nil
}

// Look up the closest timed original line. An exact tie belongs to the earlier line.
func nearestLyricLine(n int, at int64, start func(int) int64) int {
	pos := sort.Search(n, func(i int) bool { return start(i) >= at })
	if pos > 0 && (pos == n || at-start(pos-1) <= start(pos)-at) {
		pos--
	}
	if pos == n || math.Abs(float64(start(pos)-at)) > 250 {
		return -1
	}
	return pos
}

func addLyricLayer(target *string, original, text string) {
	text = strings.TrimSpace(text)
	if text == "" || text == strings.TrimSpace(original) {
		return
	}
	if *target == "" {
		*target = text
	} else if !slices.Contains(strings.Split(*target, "\n"), text) {
		*target += "\n" + text
	}
}

func moveLyricLayers(before, after []lyricLine, layers map[string][]lyricLine) error {
	if len(layers) == 0 {
		return nil
	}
	var timed []int
	for i, row := range before {
		if row.TimeMS != nil && after[i].TimeMS != nil {
			timed = append(timed, i)
		}
	}
	start := func(i int) int64 { return int64(*before[timed[i]].TimeMS) }
	sort.SliceStable(timed, func(i, j int) bool { return start(i) < start(j) })
	for field, layer := range layers {
		for i, line := range layer {
			if line.TimeMS == nil {
				continue
			}
			pos := nearestLyricLine(len(timed), int64(*line.TimeMS), start)
			if pos < 0 {
				continue
			}
			idx := timed[pos]
			if err := shiftLyricLine(&layer[i], *after[idx].TimeMS-*before[idx].TimeMS); err != nil {
				return err
			}
			switch field {
			case "translation":
				addLyricLayer(&after[idx].Translation, after[idx].Text, line.Text)
			case "romanization":
				addLyricLayer(&after[idx].Romanization, after[idx].Text, line.Text)
			}
		}
	}
	return nil
}

type alignmentChoice struct {
	Strategy string `json:"strategy"`
	Offset   *int   `json:"offset_ms"`
}
type lyricPreview struct {
	Revision *revisionReference
	Value    object
	Text     string
	Bundle   lyricsValue
}

func (s *server) reviewAlignment(r *http.Request, u user, db queryable, t trackRecord, doc object, choice alignmentChoice) (lyricPreview, error) {
	var preview lyricPreview
	var payload alignmentPayload
	var result alignmentResult
	var err error
	id := r.PathValue("job")
	if id == "manual" {
		payload, err = alignmentInput(doc, t, nil)
	} else {
		var status string
		err = db.QueryRow(r.Context(), `SELECT status,extra_options_json,coalesce(result_json,'{}'::jsonb) FROM compute_jobs WHERE id=$1 AND track_id=$2 AND requested_by_user_id=$3`, id, r.PathValue("track"), u.ID).Scan(&status, &payload, &result)
		if errors.Is(err, pgx.ErrNoRows) {
			return preview, failure(404, "job_not_found")
		}
		if err == nil && status != "completed" {
			return preview, failure(409, "lyrics_alignment_not_ready")
		}
	}
	if err != nil {
		return preview, err
	}
	snap := payload.Snapshot
	if snap.alignmentBase != lyricsBase(doc) {
		return preview, failure(409, "lyrics_version_conflict")
	}
	if snap.Revision != nil {
		payload, err := approvedRevision(r.Context(), db, u, snap.Revision, doc, t)
		if err != nil {
			return preview, err
		}
		if payload.Snapshot.Digest != snap.Digest {
			return preview, failure(409, "lyrics_version_conflict")
		}
		preview.Revision = snap.Revision
	}
	if choice.Offset != nil && (*choice.Offset < -86400000 || *choice.Offset > 86400000) {
		return preview, failure(422, "invalid_alignment_offset")
	}
	if choice.Strategy != "align" && choice.Strategy != "shift" || choice.Strategy == "align" && (id == "manual" || choice.Offset != nil) {
		return preview, failure(422, "invalid_alignment_strategy")
	}
	bundle := snap.Effective
	rows := slices.Clone(bundle.Lines)
	if len(rows) != len(snap.Lines) {
		return preview, failure(409, "lyrics_version_conflict")
	}
	diagnostics := map[string]alignmentDiagnostic{}
	deltas := []float64{}
	previous, k := 0, 0
	for i, line := range snap.Lines {
		row := &rows[i]
		if line.Sung && id != "manual" {
			if k >= len(result.Diagnostics) || k >= len(result.Bundle.Lines) {
				return preview, failure(409, "lyrics_alignment_not_ready")
			}
			aligned, d := result.Bundle.Lines[k], result.Diagnostics[k]
			k++
			diagnostics[line.ID] = d
			if line.Time != nil && d.Low != nil && !*d.Low {
				deltas = append(deltas, float64(*aligned.TimeMS-*line.Time))
			}
			if choice.Strategy == "align" {
				row.TimeMS, row.EndMS, row.Words = aligned.TimeMS, aligned.EndMS, aligned.Words
			}
		} else if choice.Strategy == "align" && row.TimeMS == nil {
			ms := previous
			row.TimeMS = &ms
		}
		if row.TimeMS != nil {
			previous = *row.TimeMS
		}
	}
	var suggestion *int
	var absolute, corrected any
	if len(deltas) > 0 {
		median := func(v []float64) float64 { slices.Sort(v); return (v[len(v)/2] + v[(len(v)-1)/2]) / 2 }
		shift := int(math.RoundToEven(median(deltas)))
		suggestion = &shift
		errors := make([]float64, len(deltas))
		for i, d := range deltas {
			errors[i] = math.Abs(d)
			deltas[i] = math.Abs(d - float64(shift))
		}
		absolute, corrected = median(errors), median(deltas)
	}
	if choice.Strategy == "shift" {
		if choice.Offset == nil {
			choice.Offset = suggestion
		}
		if bundle.Kind != "synced" || choice.Offset == nil {
			return preview, failure(422, "lyrics_offset_required")
		}
		for i := range rows {
			if err = shiftLyricLine(&rows[i], *choice.Offset); err != nil {
				return preview, err
			}
		}
		for _, layer := range bundle.Layers {
			for i := range layer {
				if err = shiftLyricLine(&layer[i], *choice.Offset); err != nil {
					return preview, err
				}
			}
		}
	} else if err = moveLyricLayers(bundle.Lines, rows, bundle.Layers); err != nil {
		return preview, err
	}
	original := doc["effective"].(lyricsValue).Lines
	diff, removed := []object{}, []object{}
	for i, line := range snap.Lines {
		row := rows[i]
		if row.TimeMS == nil {
			return preview, failure(422, "invalid_lyrics_result")
		}
		d := diagnostics[line.ID]
		var oldText, oldTime any
		if i < len(original) {
			oldText, oldTime = original[i].Text, original[i].TimeMS
		}
		end := *row.TimeMS + 2500
		if row.EndMS != nil {
			end = *row.EndMS
		}
		words := row.Words
		if words == nil {
			words = []normalizedLyricWord{}
		}
		diff = append(diff, object{"line_id": line.ID, "text": row.Text, "sung": line.Sung, "before_text": oldText, "time_ms": oldTime, "new_time_ms": row.TimeMS, "end_ms": row.EndMS, "words": words, "confidence": d.Confidence, "low_confidence": d.Low != nil && *d.Low, "listen_start_ms": max(0, *row.TimeMS-800), "listen_end_ms": min(snap.Duration, int64(end+500))})
	}
	for i := len(rows); i < len(original); i++ {
		removed = append(removed, object{"text": original[i].Text, "time_ms": original[i].TimeMS})
	}
	sort.SliceStable(rows, func(i, j int) bool { return *rows[i].TimeMS < *rows[j].TimeMS })
	bundle.Kind, bundle.Lines = "synced", rows
	text := strings.Join(append(snap.Headers, musicLyricsText(bundle)), "\n")
	if len(text) > 512*1024 {
		return preview, failure(422, "invalid_lyrics_result")
	}
	digest := alignmentDigest(object{"strategy": choice.Strategy, "offset_ms": choice.Offset, "text": text, "bundle": bundle})
	preview.Value = object{"version": snap.Version, "file_version": snap.File, "source_digest": snap.Source, "draft_digest": snap.Digest, "strategy": choice.Strategy, "offset_ms": choice.Offset, "suggested_offset_ms": suggestion, "preview_digest": digest, "lines": diff, "removed_lines": removed, "median_absolute_error_ms": absolute, "corrected_error_ms": corrected}
	preview.Text, preview.Bundle = text, bundle
	return preview, nil
}
func (s *server) getLyricsAlignment(w http.ResponseWriter, r *http.Request, u user) error {
	t, doc, err := s.alignmentState(r, u, s.db)
	if err != nil {
		return err
	}
	q := r.URL.Query()
	choice := alignmentChoice{Strategy: q.Get("strategy")}
	if choice.Strategy == "" {
		choice.Strategy = "align"
	}
	if q.Has("offset_ms") {
		n, e := strconv.Atoi(q.Get("offset_ms"))
		if e != nil {
			return failure(422, "invalid_alignment_offset")
		}
		choice.Offset = &n
	}
	preview, err := s.reviewAlignment(r, u, s.db, t, doc, choice)
	if err != nil {
		return err
	}
	writeJSON(w, 200, preview.Value)
	return nil
}
func (s *server) applyLyricsAlignment(w http.ResponseWriter, r *http.Request, u user) error {
	var body struct {
		alignmentBase
		alignmentChoice
		Digest string `json:"preview_digest"`
		Key    string `json:"idempotency_key"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	if body.Key == "" || len(body.Key) > 128 || len(body.Digest) != 64 {
		return failure(422, "invalid_alignment_apply")
	}
	ctx := r.Context()
	tx, err := s.beginEvents(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	id, job := r.PathValue("track"), r.PathValue("job")
	digest := alignmentDigest([]any{id, job, u.ID, body})
	var version int
	if err = tx.QueryRow(ctx, `SELECT lyrics_version FROM tracks WHERE id=$1 FOR UPDATE`, id).Scan(&version); err != nil {
		return err
	}
	t, doc, err := s.alignmentState(r, u, tx)
	if err != nil {
		return err
	}
	err = tx.QueryRow(ctx, `SELECT applied_version FROM lyric_alignment_applications WHERE request_digest=$1`, digest).Scan(&version)
	if err == nil {
		writeJSON(w, 200, object{"applied_version": version})
		return nil
	}
	if !errors.Is(err, pgx.ErrNoRows) {
		return err
	}
	if body.alignmentBase != lyricsBase(doc) {
		return failure(409, "lyrics_version_conflict")
	}
	preview, err := s.reviewAlignment(r, u, tx, t, doc, body.alignmentChoice)
	if err != nil {
		return err
	}
	if body.Digest != preview.Value["preview_digest"] {
		return failure(409, "lyrics_preview_changed")
	}
	version = body.Version + 1
	revert, err := s.saveReviewedLyrics(r, tx, u, t, doc, preview, "alignment", job)
	if err != nil {
		return err
	}
	if rev := preview.Revision; rev != nil {
		var title string
		err = tx.QueryRow(ctx, `UPDATE go_agent_drafts SET status='applied',revert_values=$2,idempotency_key='alignment:'||id,updated_at=now(),
 result=jsonb_build_object('application_mode','manual','realigned',true,'track_id',$3::text,'version',$4::int,'patch_count',jsonb_array_length(payload->'patches'))
 WHERE id=$1 RETURNING title`, rev.ID, revert, id, version).Scan(&title)
		if err != nil {
			return err
		}
		if _, err = tx.Exec(ctx, `INSERT INTO go_agent_draft_audit(user_id,draft_id,action,object_id) VALUES($1,$2,'apply',$3)`, u.ID, rev.ID, id); err != nil {
			return err
		}
		if err = agentSettleDraftNotification(ctx, tx, u.ID, rev.ID); err != nil {
			return err
		}
		if err = agentNotify(ctx, tx, u.ID, "draft.applied", "草案已应用", title, &rev.ID, true); err != nil {
			return err
		}
	}
	if _, err = tx.Exec(ctx, `INSERT INTO lyric_alignment_applications(request_digest,track_id,job_id,applied_version) VALUES($1,$2,nullif($3,'manual'),$4)`, digest, id, job, version); err != nil {
		return err
	}
	if err = tx.Commit(ctx); err != nil {
		return err
	}
	s.refreshMusicPortable(ctx, id)
	writeJSON(w, 200, object{"applied_version": version})
	return nil
}
