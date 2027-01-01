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
	"syscall"
	"time"

	"github.com/jackc/pgx/v5"
)

type splitMaster struct {
	id, library, path, format string
	number                    int
	duration                  int64
	metadata                  object
	storage                   *os.Root
	file                      *os.File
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

func (s *server) musicSplit(action string) actorHandler {
	return func(w http.ResponseWriter, r *http.Request, u user) error {
		ctx := r.Context()
		requested := r.PathValue("track")
		var m splitMaster
		var manager, remote, trashed bool
		var size, mtime int64
		// Resolve the group before locking so undo always locks the master first.
		query := `SELECT t.id,t.library_id,t.relative_path,t.size_bytes,t.mtime_ns,t.metadata,
			coalesce((t.metadata->>'track_number')::int,0),coalesce((t.metadata->>'duration_ms')::bigint,0),
			t.trashed,` + canManageMusic + `,EXISTS(SELECT FROM drive_music_libraries d WHERE d.library_id=l.id)
			FROM tracks target JOIN tracks t ON t.library_id=target.library_id
			AND t.id=CASE WHEN $5 THEN coalesce(target.metadata->>'split_source_id',target.id) ELSE target.id END
			JOIN libraries l ON l.id=t.library_id WHERE ` + allowedLibrary + `
			AND ($3='' OR l.id=$3) AND target.id=$4`
		var db queryable = s.db
		var tx pgx.Tx
		var err error
		if action != "split/analyze" {
			tx, err = s.db.Begin(ctx)
			if err != nil {
				return err
			}
			defer tx.Rollback(ctx)
			db = tx
			query += " FOR UPDATE OF t"
		}
		err = db.QueryRow(ctx, query, append(catalogArgs(r, u), requested, action == "unsplit")...).Scan(
			&m.id, &m.library, &m.path, &size, &mtime, &m.metadata, &m.number, &m.duration, &trashed, &manager, &remote)
		if errors.Is(err, pgx.ErrNoRows) {
			return failure(404, "track_not_found")
		}
		if err != nil {
			return err
		}
		if !manager {
			return failure(403, "library_access_required")
		}
		if remote {
			return failure(409, "remote_storage_read_only")
		}
		if trashed || m.metadata["status"] != "available" {
			return failure(409, "managed_copy_unavailable")
		}
		storage, release, mode, err := s.musicStorageRootWith(ctx, db, m.library)
		if err != nil {
			return err
		}
		defer release()
		if mode != "copy" {
			return failure(409, "managed_copy_required")
		}
		m.storage = storage
		if err = checkSplitFile(storage, m.path, size, mtime); err != nil {
			return err
		}
		children := stringList(m.metadata["split_children"])
		if action == "unsplit" {
			if len(children) == 0 || (requested != m.id && !slices.Contains(children, requested)) {
				return failure(409, "track_not_split")
			}
			if err = m.undo(ctx, tx, children); err != nil {
				return err
			}
			writeJSON(w, 200, object{"mother_track_id": m.id, "removed": len(children)})
			return nil
		}
		if action == "split" && (len(children) > 0 || stringField(m.metadata, "split_source_id") != "") {
			return failure(409, "track_already_split")
		}
		m.format = strings.TrimPrefix(strings.ToLower(filepath.Ext(m.path)), ".")
		if audioTagWriters[m.format] == nil && m.format != "wav" && m.format != "ogg" && m.format != "opus" {
			return failure(409, "split_format_unsupported")
		}
		m.file, err = storage.Open(m.path)
		if err != nil {
			return failure(409, "managed_copy_unavailable")
		}
		defer m.file.Close()
		if action == "split/analyze" {
			return m.analyze(w, r, db)
		}
		return m.split(w, r, tx, u)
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

func (m splitMaster) split(w http.ResponseWriter, r *http.Request, tx pgx.Tx, u user) error {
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
		return err
	}
	if (input.Numbering != "sequential" && input.Numbering != "subtrack") || len(input.Segments) < 2 || len(input.Segments) > 12 {
		return failure(422, "invalid_split")
	}
	var segments []splitSegment
	var previous int64
	for _, v := range input.Segments {
		fields := object{"title": v.Title, "version": v.Version}
		if v.Start == nil || *v.Start < previous || v.End > m.duration || v.End < 5000 || *v.Start > v.End-5000 || validateMusicOverrides(fields) != nil {
			return failure(422, "invalid_split_segment")
		}
		in, inOK := splitFadeMS(v.FadeIn)
		out, outOK := splitFadeMS(v.FadeOut)
		if !inOK || !outOK || in+out > v.End-*v.Start {
			return failure(422, "invalid_split_fade")
		}
		segments = append(segments, splitSegment{
			Title: stringField(fields, "title"), Version: stringField(fields, "version"),
			StartMS: *v.Start, EndMS: v.End, FadeInMS: in, FadeOutMS: out,
		})
		previous = v.End
	}
	if input.Numbering == "sequential" {
		if m.number < 1 || m.number+len(segments)-1 > 99999 {
			return failure(422, "invalid_split_number")
		}
		taken, err := m.occupied(ctx, tx, len(segments)-1)
		if err != nil {
			return err
		}
		if taken {
			return failure(409, "split_track_number_occupied")
		}
	}
	m.numberSegments(segments, input.Numbering)
	items, err := m.create(ctx, tx, u, segments)
	if err != nil {
		return err
	}
	writeJSON(w, 200, object{"mother_track_id": m.id, "items": items})
	return nil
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

func (m splitMaster) analyze(w http.ResponseWriter, r *http.Request, db queryable) error {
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

// Publish only a completely tagged file, without overwriting an existing path.
func (m splitMaster) render(ctx context.Context, segment splitSegment, path string, metadata object, source nativeAudioInfo) (os.FileInfo, error) {
	base := filepath.Join(filepath.Dir(path), newID(".split-"))
	raw, err := m.storage.OpenFile(base, os.O_RDWR|os.O_CREATE|os.O_EXCL, 0600)
	if err != nil {
		return nil, err
	}
	defer m.storage.Remove(base)
	defer raw.Close()
	tags := writebackTags(metadata, m.format, nil)
	output, err := segment.outputArgs(m.format, source, tags)
	if err != nil {
		return nil, err
	}
	args := []string{"-nostdin", "-v", "error", "-xerror", "-y", "-protocol_whitelist", "file,pipe",
		"-ss", fmt.Sprintf("%dms", segment.StartMS), "-i", "/dev/fd/3", "-t", fmt.Sprintf("%dms", segment.EndMS-segment.StartMS),
		"-map", "0:a:0", "-map_metadata", "-1", "-map_chapters", "-1"}
	cmd := exec.CommandContext(ctx, "ffmpeg", append(args, output...)...)
	cmd.ExtraFiles = []*os.File{m.file, raw}
	if err = cmd.Run(); err != nil {
		return nil, failure(409, "split_encode_failed")
	}
	temp, name := raw, base
	if writer := audioTagWriters[m.format]; writer != nil {
		name = base + ".tags"
		temp, err = m.storage.OpenFile(name, os.O_RDWR|os.O_CREATE|os.O_EXCL, 0600)
		if err != nil {
			return nil, err
		}
		defer m.storage.Remove(name)
		defer temp.Close()
		if _, err = writer(raw, temp, tags, nil); err != nil {
			return nil, failure(409, "split_tags_failed")
		}
	} else if m.format == "wav" {
		if err = tagSplitWAV(raw, tags); err != nil {
			return nil, failure(409, "split_tags_failed")
		}
	}
	if err = temp.Sync(); err != nil {
		return nil, err
	}
	info, err := temp.Stat()
	if err != nil {
		return nil, err
	}
	audio, err := probeAudioNative(temp, info.Size(), m.format)
	if err != nil || audio.SampleRate != source.SampleRate || audio.Channels != source.Channels || audio.Codec != source.Codec {
		return nil, failure(409, "split_verification_failed")
	}
	// A truncated input can still make ffmpeg exit successfully.
	duration := int64(audio.Duration*1000 + .5)
	want := segment.EndMS - segment.StartMS
	if m.format == "flac" || m.format == "wav" || (source.Codec == "alac" && segment.hasFade()) {
		if source.Codec == "alac" {
			audio.BitDepth = splitStreamValue(ctx, temp, "bits_per_raw_sample")
		}
		if duration != want || audio.BitDepth != source.BitDepth {
			return nil, failure(409, "split_verification_failed")
		}
	} else if segment.hasFade() {
		// Allow for encoder delay and padding at both ends of a lossy stream.
		padding := int64(3 * 1152 * 1000 / audio.SampleRate)
		if duration < want-padding || duration > want+padding {
			return nil, failure(409, "split_verification_failed")
		}
	}
	metadata["duration_ms"] = duration
	metadata["size_bytes"], metadata["bitrate_kbps"] = info.Size(), audio.BitRate/1000
	if err = m.storage.Link(name, path); err != nil {
		return nil, err
	}
	return info, nil
}

func (m splitMaster) create(ctx context.Context, tx pgx.Tx, u user, segments []splitSegment) ([]json.RawMessage, error) {
	ctx, cancel := context.WithTimeout(ctx, 5*time.Minute)
	defer cancel()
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
	var published, ids []string
	defer func() {
		for _, path := range published {
			_ = m.storage.Remove(path)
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
		path := filepath.Join(filepath.Dir(m.path), name)
		meta["relative_path"] = name
		info, err := m.render(ctx, segment, path, meta, source)
		if err != nil {
			return nil, err
		}
		published = append(published, path)
		terms := []string{segment.Title, stringField(meta, "album")}
		for field := range metadataArrays {
			terms = append(terms, stringList(meta[field])...)
		}
		if _, err = tx.Exec(ctx, `INSERT INTO tracks(id,library_id,relative_path,size_bytes,mtime_ns,sort_key,search_text,metadata,cover_path)
			SELECT $1,library_id,$2,$3,$4,$5,$6,$7,cover_path FROM tracks WHERE id=$8`,
			id, path, info.Size(), info.ModTime().UnixNano(), browseSortKey(segment.Title), normalize(strings.Join(terms, " ")), meta, m.id); err != nil {
			return nil, err
		}
		if _, err = tx.Exec(ctx, `INSERT INTO track_artists(track_id,artist_id,role)
			SELECT $1,artist_id,role FROM track_artists WHERE track_id=$2`, id, m.id); err != nil {
			return nil, err
		}
		ids = append(ids, id)
	}
	if _, err = tx.Exec(ctx, `UPDATE tracks SET metadata=jsonb_set(metadata,'{split_children}',to_jsonb($2::text[])) WHERE id=$1`, m.id, ids); err != nil {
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
