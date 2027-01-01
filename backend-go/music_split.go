package main

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"maps"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"slices"
	"strconv"
	"strings"
	"sync"
	"syscall"
	"time"

	"github.com/jackc/pgx/v5"
)

const (
	maxSplitConcurrency = 2
	splitWaitTimeout    = 5 * time.Second
)

type splitLimiter struct {
	mu           sync.Mutex
	slots        chan struct{}
	limit        int
	wait         time.Duration
	beforeRender func()
}

func (l *splitLimiter) acquire(ctx context.Context) (func(), error) {
	l.mu.Lock()
	limit := l.limit
	if limit <= 0 {
		limit = maxSplitConcurrency
	}
	if l.slots == nil {
		l.slots = make(chan struct{}, limit)
	}
	slots := l.slots
	wait := l.wait
	if wait <= 0 {
		wait = splitWaitTimeout
	}
	l.mu.Unlock()
	timer := time.NewTimer(wait)
	defer timer.Stop()
	select {
	case slots <- struct{}{}:
		return func() { <-slots }, nil
	case <-ctx.Done():
		return nil, ctx.Err()
	case <-timer.C:
		return nil, failure(429, "split_busy")
	}
}

func (l *splitLimiter) hook() func() {
	l.mu.Lock()
	defer l.mu.Unlock()
	return l.beforeRender
}

type splitMaster struct {
	id, library, path, format string
	number                    int
	size, mtime, duration     int64
	metadata                  object
	storage                   *os.Root
	file                      *os.File
}

type stagedSplitSegment struct {
	id, finalPath, stagedPath string
	info                      os.FileInfo
	meta                      object
}

func checkSplitFile(storage *os.Root, path string, size, mtime int64) error {
	if strings.HasPrefix(path, "gdrive/") {
		return failure(409, "remote_storage_read_only")
	}
	info, err := storage.Lstat(path)
	stamp := tagWriteSource{Size: size, Mtime: mtime}
	if err != nil || !stamp.matches(info) {
		return failure(409, "managed_copy_unavailable")
	}
	if stat, ok := info.Sys().(*syscall.Stat_t); ok && stat.Nlink != 1 {
		return failure(409, "managed_copy_required")
	}
	return nil
}

func (s *server) loadSplitMaster(ctx context.Context, db queryable, r *http.Request, u user, requested string, undo, lock bool) (splitMaster, error) {
	var m splitMaster
	var manager, remote, trashed bool
	// Resolve the group before locking so undo always locks the master first.
	query := `SELECT t.id,t.library_id,t.relative_path,t.size_bytes,t.mtime_ns,t.metadata,
		coalesce((t.metadata->>'track_number')::int,0),coalesce((t.metadata->>'duration_ms')::bigint,0),
		t.trashed,` + canManageMusic + `,EXISTS(SELECT FROM drive_music_libraries d WHERE d.library_id=l.id)
		FROM tracks target JOIN tracks t ON t.library_id=target.library_id
		AND t.id=CASE WHEN $5 THEN coalesce(target.metadata->>'split_source_id',target.id) ELSE target.id END
		JOIN libraries l ON l.id=t.library_id WHERE ` + allowedLibrary + `
		AND ($3='' OR l.id=$3) AND target.id=$4`
	if lock {
		query += " FOR UPDATE OF t"
	}
	err := db.QueryRow(ctx, query, append(catalogArgs(r, u), requested, undo)...).Scan(
		&m.id, &m.library, &m.path, &m.size, &m.mtime, &m.metadata, &m.number, &m.duration, &trashed, &manager, &remote)
	if errors.Is(err, pgx.ErrNoRows) {
		return m, failure(404, "track_not_found")
	}
	if err != nil {
		return m, err
	}
	if !manager {
		return m, failure(403, "library_access_required")
	}
	if remote {
		return m, failure(409, "remote_storage_read_only")
	}
	if trashed || m.metadata["status"] != "available" {
		return m, failure(409, "managed_copy_unavailable")
	}
	return m, nil
}

func (s *server) musicSplit(action string) actorHandler {
	return func(w http.ResponseWriter, r *http.Request, u user) error {
		ctx := r.Context()
		requested := r.PathValue("track")
		if action == "unsplit" {
			tx, err := s.db.Begin(ctx)
			if err != nil {
				return err
			}
			defer tx.Rollback(ctx)
			m, err := s.loadSplitMaster(ctx, tx, r, u, requested, true, true)
			if err != nil {
				return err
			}
			storage, release, mode, err := s.musicStorageRootWith(ctx, tx, m.library)
			if err != nil {
				return err
			}
			defer release()
			if mode != "copy" {
				return failure(409, "managed_copy_required")
			}
			m.storage = storage
			if err = checkSplitFile(storage, m.path, m.size, m.mtime); err != nil {
				return err
			}
			children := stringList(m.metadata["split_children"])
			if len(children) == 0 || (requested != m.id && !slices.Contains(children, requested)) {
				return failure(409, "track_not_split")
			}
			if err = m.undo(ctx, tx, children); err != nil {
				return err
			}
			writeJSON(w, 200, object{"mother_track_id": m.id, "removed": len(children)})
			return nil
		}

		// Phase 1: pre-check without holding a transaction or row lock.
		m, err := s.loadSplitMaster(ctx, s.db, r, u, requested, false, false)
		if err != nil {
			return err
		}
		storage, release, mode, err := s.musicStorageRootWith(ctx, s.db, m.library)
		if err != nil {
			return err
		}
		defer release()
		if mode != "copy" {
			return failure(409, "managed_copy_required")
		}
		m.storage = storage
		if err = checkSplitFile(storage, m.path, m.size, m.mtime); err != nil {
			return err
		}
		children := stringList(m.metadata["split_children"])
		if action == "split" && (len(children) > 0 || stringField(m.metadata, "split_source_id") != "") {
			return failure(409, "track_already_split")
		}
		m.format = strings.TrimPrefix(strings.ToLower(filepath.Ext(m.path)), ".")
		if audioTagWriters[m.format] == nil && m.format != "wav" && m.format != "ogg" && m.format != "opus" {
			return failure(409, "split_format_unsupported")
		}
		if action == "split/analyze" {
			m.file, err = storage.Open(m.path)
			if err != nil {
				return failure(409, "managed_copy_unavailable")
			}
			defer m.file.Close()
			return m.analyze(w, r, s.db, &s.split)
		}
		numbering, segments, err := m.parseSplitRequest(w, r, s.db)
		if err != nil {
			return err
		}

		// Phase 2: decode and encode outside any DB transaction, bounded by the limiter.
		var staged []stagedSplitSegment
		cleanupStaged := func() {
			for _, seg := range staged {
				_ = m.storage.Remove(seg.stagedPath)
			}
		}
		defer cleanupStaged()
		err = func() error {
			encodeCtx, cancel := context.WithTimeout(ctx, 5*time.Minute)
			defer cancel()
			m.file, err = storage.Open(m.path)
			if err != nil {
				return failure(409, "managed_copy_unavailable")
			}
			defer m.file.Close()
			releaseSlot, err := s.split.acquire(encodeCtx)
			if err != nil {
				return err
			}
			defer releaseSlot()
			if hook := s.split.hook(); hook != nil {
				hook()
			}
			staged, err = m.stageSegments(encodeCtx, segments)
			return err
		}()
		if err != nil {
			return err
		}

		// Phase 3: short commit transaction that re-verifies state, hard-links staged files, and inserts rows.
		tx, err := s.db.Begin(ctx)
		if err != nil {
			return err
		}
		defer tx.Rollback(ctx)
		current, err := s.loadSplitMaster(ctx, tx, r, u, requested, false, true)
		if err != nil {
			return err
		}
		txStorage, txRelease, txMode, err := s.musicStorageRootWith(ctx, tx, current.library)
		if err != nil {
			return err
		}
		defer txRelease()
		if txMode != "copy" {
			return failure(409, "managed_copy_required")
		}
		if current.library != m.library || current.path != m.path || current.size != m.size || current.mtime != m.mtime || current.number != m.number {
			return failure(409, "managed_copy_unavailable")
		}
		if err = checkSplitFile(txStorage, current.path, current.size, current.mtime); err != nil {
			return err
		}
		if len(stringList(current.metadata["split_children"])) > 0 || stringField(current.metadata, "split_source_id") != "" {
			return failure(409, "track_already_split")
		}
		if numbering == "sequential" {
			taken, err := current.occupied(ctx, tx, len(segments)-1)
			if err != nil {
				return err
			}
			if taken {
				return failure(409, "split_track_number_occupied")
			}
		}
		items, err := current.commitStaged(ctx, tx, txStorage, u, staged)
		if err != nil {
			return err
		}
		writeJSON(w, 200, object{"mother_track_id": current.id, "items": items})
		return nil
	}
}

// Only omission defaults to zero. Explicit null, fractions and quoted numbers are invalid.
func splitFadeMS(raw json.RawMessage) (int64, bool) {
	if raw == nil {
		return 0, true
	}
	ms, err := strconv.ParseInt(string(raw), 10, 64)
	return ms, err == nil && ms >= 0 && ms <= 15000
}

func (m splitMaster) parseSplitRequest(w http.ResponseWriter, r *http.Request, db queryable) (string, []splitSegment, error) {
	ctx := r.Context()
	var input struct {
		Numbering string `json:"numbering"`
		Segments  []struct {
			Title   string          `json:"title"`
			Version string          `json:"version"`
			Start   *int64          `json:"start_ms"`
			End     int64           `json:"end_ms"`
			FadeIn  json.RawMessage `json:"fade_in_ms"`
			FadeOut json.RawMessage `json:"fade_out_ms"`
		} `json:"segments"`
	}
	if err := readJSON(w, r, &input); err != nil {
		return "", nil, err
	}
	if (input.Numbering != "sequential" && input.Numbering != "subtrack") || len(input.Segments) < 2 || len(input.Segments) > 12 {
		return "", nil, failure(422, "invalid_split")
	}
	var segments []splitSegment
	var previous int64
	for _, v := range input.Segments {
		fields := object{"title": v.Title, "version": v.Version}
		if v.Start == nil || *v.Start < previous || v.End > m.duration || v.End < 5000 || *v.Start > v.End-5000 || validateMusicOverrides(fields) != nil {
			return "", nil, failure(422, "invalid_split_segment")
		}
		in, inOK := splitFadeMS(v.FadeIn)
		out, outOK := splitFadeMS(v.FadeOut)
		if !inOK || !outOK || in+out > v.End-*v.Start {
			return "", nil, failure(422, "invalid_split_fade")
		}
		segments = append(segments, splitSegment{
			Title: stringField(fields, "title"), Version: stringField(fields, "version"),
			StartMS: *v.Start, EndMS: v.End, FadeInMS: in, FadeOutMS: out,
		})
		previous = v.End
	}
	if input.Numbering == "sequential" {
		if m.number < 1 || m.number+len(segments)-1 > 99999 {
			return "", nil, failure(422, "invalid_split_number")
		}
		taken, err := m.occupied(ctx, db, len(segments)-1)
		if err != nil {
			return "", nil, err
		}
		if taken {
			return "", nil, failure(409, "split_track_number_occupied")
		}
	}
	m.numberSegments(segments, input.Numbering)
	return input.Numbering, segments, nil
}

func (m splitMaster) occupied(ctx context.Context, db queryable, following int) (bool, error) {
	var taken bool
	err := db.QueryRow(ctx, `SELECT EXISTS(SELECT FROM tracks t JOIN tracks a ON a.id=$1
		WHERE t.library_id=a.library_id AND NOT t.trashed AND t.metadata->>'album_id'=a.metadata->>'album_id'
		AND coalesce((t.metadata->>'disc_number')::int,1)=coalesce((a.metadata->>'disc_number')::int,1)
		AND (t.metadata->>'track_number')::int>$2 AND ($3::int=0 OR (t.metadata->>'track_number')::int<=$2+$3))`, m.id, m.number, following).Scan(&taken)
	return taken, err
}

func (m splitMaster) numberSegments(segments []splitSegment, numbering string) {
	for i := range segments {
		segments[i].TrackNumber = m.number
		if numbering == "sequential" {
			segments[i].TrackNumber += i
		} else {
			segments[i].PartNumber = new(i + 1)
		}
	}
}

func (m splitMaster) analyze(w http.ResponseWriter, r *http.Request, db queryable, limiter *splitLimiter) error {
	var input struct {
		Expected *int `json:"expected_parts"`
	}
	if r.ContentLength != 0 {
		if err := readJSON(w, r, &input); err != nil {
			return err
		}
	}
	expected := 0
	if input.Expected != nil {
		expected = *input.Expected
		if expected < 2 || expected > 8 {
			return failure(422, "invalid_expected_parts")
		}
	}
	ctx := r.Context()
	releaseSlot, err := limiter.acquire(ctx)
	if err != nil {
		return err
	}
	defer releaseSlot()
	title := stringField(m.metadata, "title")
	out, err := analyzeSplit(ctx, m.file, title, stringField(m.metadata, "version"), expected)
	if err != nil {
		return failure(409, "split_analysis_failed")
	}
	// Codec padding and resampling can extend the decoded tail past the catalog duration.
	if out.DurationMS > m.duration {
		last := &out.Segments[len(out.Segments)-1]
		last.EndMS = min(last.EndMS, m.duration)
		out.DurationMS = m.duration
	}
	out.TrackID, out.Title, out.NumberingDefault = m.id, title, "subtrack"
	taken, err := m.occupied(ctx, db, 0)
	if err != nil {
		return err
	}
	if m.number > 0 && m.number+len(out.Segments)-1 <= 99999 && !taken {
		out.NumberingDefault = "sequential"
	}
	m.numberSegments(out.Segments, out.NumberingDefault)
	writeJSON(w, 200, out)
	return nil
}

// Stage a completely tagged and verified dot-prefixed file for atomic linking in Phase 3.
func (m splitMaster) renderStaged(ctx context.Context, segment splitSegment, path string, metadata object, source nativeAudioInfo) (string, os.FileInfo, error) {
	base := filepath.Join(filepath.Dir(path), newID(".split-"))
	raw, err := m.storage.OpenFile(base, os.O_RDWR|os.O_CREATE|os.O_EXCL, 0600)
	if err != nil {
		return "", nil, err
	}
	keepBase := false
	defer func() {
		_ = raw.Close()
		if !keepBase {
			_ = m.storage.Remove(base)
		}
	}()
	tags := writebackTags(metadata, m.format, nil)
	output, err := segment.outputArgs(m.format, source, tags)
	if err != nil {
		return "", nil, err
	}
	args := []string{"-nostdin", "-v", "error", "-xerror", "-y", "-protocol_whitelist", "file,pipe",
		"-ss", fmt.Sprintf("%dms", segment.StartMS), "-i", "/dev/fd/3", "-t", fmt.Sprintf("%dms", segment.EndMS-segment.StartMS),
		"-map", "0:a:0", "-map_metadata", "-1", "-map_chapters", "-1"}
	cmd := exec.CommandContext(ctx, "ffmpeg", append(args, output...)...)
	cmd.ExtraFiles = []*os.File{m.file, raw}
	if err = cmd.Run(); err != nil {
		return "", nil, failure(409, "split_encode_failed")
	}
	temp, name := raw, base
	keepTagged := false
	if writer := audioTagWriters[m.format]; writer != nil {
		name = base + ".tags"
		temp, err = m.storage.OpenFile(name, os.O_RDWR|os.O_CREATE|os.O_EXCL, 0600)
		if err != nil {
			return "", nil, err
		}
		defer func() {
			_ = temp.Close()
			if !keepTagged {
				_ = m.storage.Remove(name)
			}
		}()
		if _, err = writer(raw, temp, tags, nil); err != nil {
			return "", nil, failure(409, "split_tags_failed")
		}
	} else if m.format == "wav" {
		if err = tagSplitWAV(raw, tags); err != nil {
			return "", nil, failure(409, "split_tags_failed")
		}
	}
	if err = temp.Sync(); err != nil {
		return "", nil, err
	}
	info, err := temp.Stat()
	if err != nil {
		return "", nil, err
	}
	audio, err := probeAudioNative(temp, info.Size(), m.format)
	if err != nil || audio.SampleRate != source.SampleRate || audio.Channels != source.Channels || audio.Codec != source.Codec {
		return "", nil, failure(409, "split_verification_failed")
	}
	// A truncated input can still make ffmpeg exit successfully.
	duration := int64(audio.Duration*1000 + .5)
	want := segment.EndMS - segment.StartMS
	if m.format == "flac" || m.format == "wav" || (source.Codec == "alac" && segment.hasFade()) {
		if source.Codec == "alac" {
			audio.BitDepth = splitStreamValue(ctx, temp, "bits_per_raw_sample")
		}
		if duration != want || audio.BitDepth != source.BitDepth {
			return "", nil, failure(409, "split_verification_failed")
		}
	} else if segment.hasFade() {
		// Allow for encoder delay and padding at both ends of a lossy stream.
		padding := int64(3 * 1152 * 1000 / audio.SampleRate)
		if duration < want-padding || duration > want+padding {
			return "", nil, failure(409, "split_verification_failed")
		}
	}
	metadata["duration_ms"] = duration
	metadata["size_bytes"], metadata["bitrate_kbps"] = info.Size(), audio.BitRate/1000
	if name == base {
		keepBase = true
	} else {
		keepTagged = true
	}
	return name, info, nil
}

func (m splitMaster) stageSegments(ctx context.Context, segments []splitSegment) ([]stagedSplitSegment, error) {
	stat, err := m.file.Stat()
	if err != nil {
		return nil, err
	}
	source, _, _, err := probeAudioWithFallback(ctx, m.file, stat.Size(), m.format)
	if err != nil || (m.format == "wav" && !strings.HasPrefix(source.Codec, "pcm_")) {
		return nil, failure(409, "split_format_unsupported")
	}
	if slices.ContainsFunc(segments, splitSegment.hasFade) {
		if source.Codec == "alac" {
			source.BitDepth = splitStreamValue(ctx, m.file, "bits_per_raw_sample")
			if source.BitDepth == 0 {
				return nil, failure(409, "split_format_unsupported")
			}
		} else if splitLossyEncoders[source.Codec] != "" {
			source.BitRate = splitStreamValue(ctx, m.file, "bit_rate")
			if source.BitRate <= 0 {
				source.BitRate = 192000
			}
		}
	}
	staged := make([]stagedSplitSegment, 0, len(segments))
	cleanup := true
	defer func() {
		if cleanup {
			for _, seg := range staged {
				_ = m.storage.Remove(seg.stagedPath)
			}
		}
	}()
	for _, segment := range segments {
		id := newID("split-")
		meta := maps.Clone(m.metadata)
		meta["split_source_id"], meta["title"], meta["title_source"] = m.id, segment.Title, "tag"
		meta["version"], meta["part_number"] = nil, nil
		if segment.Version != "" {
			meta["version"] = segment.Version
		}
		if segment.TrackNumber > 0 {
			meta["track_number"] = segment.TrackNumber
		}
		if segment.PartNumber != nil {
			meta["part_number"] = *segment.PartNumber
		}
		meta["added_at"] = time.Now().UTC()
		name := musicPathComponent(segment.Title, "track") + " [" + id + "]." + m.format
		finalPath := filepath.Join(filepath.Dir(m.path), name)
		meta["relative_path"] = name
		stagedPath, info, err := m.renderStaged(ctx, segment, finalPath, meta, source)
		if err != nil {
			return nil, err
		}
		staged = append(staged, stagedSplitSegment{id: id, finalPath: finalPath, stagedPath: stagedPath, info: info, meta: meta})
	}
	cleanup = false
	return staged, nil
}

func (m splitMaster) commitStaged(ctx context.Context, tx pgx.Tx, storage *os.Root, u user, staged []stagedSplitSegment) ([]json.RawMessage, error) {
	var published, ids []string
	defer func() {
		for _, path := range published {
			_ = storage.Remove(path)
		}
	}()
	for _, seg := range staged {
		if err := storage.Link(seg.stagedPath, seg.finalPath); err != nil {
			return nil, err
		}
		published = append(published, seg.finalPath)
		terms := []string{stringField(seg.meta, "title"), stringField(seg.meta, "album")}
		for field := range metadataArrays {
			terms = append(terms, stringList(seg.meta[field])...)
		}
		if _, err := tx.Exec(ctx, `INSERT INTO tracks(id,library_id,relative_path,size_bytes,mtime_ns,sort_key,search_text,metadata,cover_path)
			SELECT $1,library_id,$2,$3,$4,$5,$6,$7,cover_path FROM tracks WHERE id=$8`,
			seg.id, seg.finalPath, seg.info.Size(), seg.info.ModTime().UnixNano(), browseSortKey(stringField(seg.meta, "title")), normalize(strings.Join(terms, " ")), seg.meta, m.id); err != nil {
			return nil, err
		}
		if _, err := tx.Exec(ctx, `INSERT INTO track_artists(track_id,artist_id,role)
			SELECT $1,artist_id,role FROM track_artists WHERE track_id=$2`, seg.id, m.id); err != nil {
			return nil, err
		}
		ids = append(ids, seg.id)
	}
	if _, err := tx.Exec(ctx, `UPDATE tracks SET metadata=jsonb_set(metadata,'{split_children}',to_jsonb($2::text[])) WHERE id=$1`, m.id, ids); err != nil {
		return nil, err
	}
	rows, err := tx.Query(ctx, `WITH visible AS (`+visibleTracks+`) SELECT `+trackJSON+`
		FROM visible WHERE id=ANY($4) ORDER BY array_position($4::text[],id)`, u.ID, u.Profile, m.library, ids)
	if err != nil {
		return nil, err
	}
	items, err := collectJSON(rows)
	if err != nil {
		return nil, err
	}
	if err = tx.Commit(ctx); err != nil {
		return nil, err
	}
	published = nil
	return items, nil
}

func (m splitMaster) undo(ctx context.Context, tx pgx.Tx, ids []string) error {
	// Move children aside until commit. Rollback restores the original names.
	staged := map[string]string{}
	committed := false
	defer func() {
		for tmp, path := range staged {
			if committed {
				_ = m.storage.Remove(tmp)
			} else {
				_ = m.storage.Rename(tmp, path)
			}
		}
	}()
	for _, id := range ids {
		var path string
		var size, mtime int64
		err := tx.QueryRow(ctx, `SELECT relative_path,size_bytes,mtime_ns FROM tracks t
			WHERE id=$1 AND library_id=$2 AND metadata->>'split_source_id'=$3 AND NOT trashed
			AND metadata->>'status'='available' AND NOT EXISTS(SELECT FROM music_source_files f WHERE f.track_id=t.id)
			FOR UPDATE`, id, m.library, m.id).Scan(&path, &size, &mtime)
		if errors.Is(err, pgx.ErrNoRows) {
			return failure(409, "split_group_changed")
		}
		if err != nil {
			return err
		}
		if err = checkSplitFile(m.storage, path, size, mtime); err != nil {
			return err
		}
		temp := filepath.Join(filepath.Dir(path), newID(".unsplit-"))
		if err = m.storage.Rename(path, temp); err != nil {
			return err
		}
		staged[temp] = path
	}
	if _, err := tx.Exec(ctx, `DELETE FROM tracks WHERE library_id=$1 AND id=ANY($2)`, m.library, ids); err != nil {
		return err
	}
	if _, err := tx.Exec(ctx, `UPDATE tracks SET metadata=metadata-'split_children' WHERE id=$1`, m.id); err != nil {
		return err
	}
	if err := tx.Commit(ctx); err != nil {
		return err
	}
	committed = true
	return nil
}
