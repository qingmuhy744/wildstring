package main

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"slices"
	"strings"

	"github.com/jackc/pgx/v5"
)

type tagWriteOptions struct {
	Scope    string   `json:"scope"`
	TrackIDs []string `json:"track_ids,omitempty"`
	AlbumID  string   `json:"album_id,omitempty"`
	Cover    bool     `json:"include_cover"`
	Lyrics   bool     `json:"include_lyrics"`
	Token    string   `json:"preview_token,omitempty"`
}

type tagWriteItem struct {
	ID     string   `json:"id"`
	Title  string   `json:"title"`
	Path   string   `json:"path"`
	Status string   `json:"status"`
	Fields []string `json:"fields"`
	Code   string   `json:"code,omitempty"`
	stamp  [32]byte
}

type tagWriteReport struct {
	Counts map[string]int `json:"counts"`
	Items  []tagWriteItem `json:"items"`
	Token  string         `json:"preview_token,omitempty"`
}

func (s *server) previewTagWriteback(w http.ResponseWriter, r *http.Request, u user) error {
	lib := selectedLibrary(r)
	if err := musicManager(r.Context(), s.db, u, lib); err != nil {
		return err
	}
	var opts tagWriteOptions
	if err := readJSON(w, r, &opts); err != nil {
		return err
	}
	plan, err := s.tagWritePlan(r.Context(), lib, opts)
	if err != nil {
		return err
	}
	writeJSON(w, 200, plan)
	return nil
}

func writebackTags(m object, format string, lyrics []byte) map[string][]string {
	tags := map[string][]string{}
	add := func(key, value string) {
		if value != "" {
			tags[key] = []string{value}
		}
	}
	add("title", stringField(m, "title"))
	add("album", stringField(m, "album"))
	add("date", stringField(m, "release_date"))
	// An absent key leaves the file alone. An empty list removes the tag.
	for field, key := range map[string]string{"version": "subtitle", "part_number": "partnumber"} {
		if value, ok := m[field]; ok {
			tags[key] = []string{}
			if value != nil {
				add(key, fmt.Sprint(value))
			}
		}
	}
	for field, key := range map[string]string{"artists": "artists", "album_artists": "albumartists", "composers": "composer", "lyricists": "lyricist", "genres": "genre", "arrangers": "arranger"} {
		if key == "arranger" && (format == "mp4" || format == "m4a") {
			continue
		}
		if values := stringList(m[field]); len(values) > 0 {
			tags[key] = values
		}
	}
	for key, list := range map[string]string{"artist": "artists", "album_artist": "albumartists"} {
		credit := stringField(m, key+"_credit")
		if credit == "" {
			credit = strings.Join(tags[list], " / ")
		}
		add(key, credit)
	}
	for _, key := range []string{"track", "disc"} {
		if n := m[key+"_number"]; n != nil {
			value := fmt.Sprint(n)
			if total := m[key+"_total"]; total != nil {
				value += "/" + fmt.Sprint(total)
			}
			add(key, value)
		}
	}
	if compilation, ok := m["compilation"].(bool); ok {
		if compilation {
			add("compilation", "1")
		} else {
			add("compilation", "0")
		}
	}
	if len(lyrics) > 0 {
		add("lyrics", musicLyricsText(lyricValue(lyrics)))
	}
	return tags
}

var errUnsupportedTagLayout = errors.New("unsupported audio tag layout")

type audioTagWriter func(*os.File, io.Writer, map[string][]string, []byte) ([]string, error)

var audioTagWriters = map[string]audioTagWriter{"flac": writeFLACTags, "mp3": writeID3Tags, "m4a": writeMP4Tags, "mp4": writeMP4Tags}

// Read only one cover at a time, including during a whole-library preview.
func (s *server) tagWriteCover(storage *os.Root, path string) ([]byte, error) {
	if path == "" {
		return nil, nil
	}
	if strings.HasPrefix(path, "provider-covers/") {
		storage = s.media
	}
	f, err := storage.Open(path)
	if err != nil {
		return nil, err
	}
	defer f.Close()
	data, err := io.ReadAll(io.LimitReader(f, (8<<20)+1))
	if err != nil || !validMusicCover(data) {
		return nil, errors.New("invalid music cover")
	}
	return data, nil
}

type tagWriteSource struct {
	Size, Mtime int64
	Version     int
	Metadata    object
	Cover       string
	Lyrics      json.RawMessage
}

const tagWriteColumns = `t.id,t.relative_path,t.size_bytes,t.mtime_ns,coalesce(m.version,1),t.metadata,
    coalesce(m.overrides ? 'version',false),coalesce(m.overrides ? 'part_number',false),
    CASE WHEN $2 THEN coalesce(t.cover_path,'') ELSE '' END, CASE WHEN $3 THEN t.lyrics END
    FROM tracks t LEFT JOIN music_metadata m ON m.track_id=t.id
    WHERE t.library_id=$1 AND NOT t.trashed AND t.metadata->>'status'='available'`

func (a *tagWriteSource) scan(row pgx.Row, item *tagWriteItem) error {
	var versionOverride, partOverride bool
	if err := row.Scan(&item.ID, &item.Path, &a.Size, &a.Mtime, &a.Version, &a.Metadata, &versionOverride, &partOverride, &a.Cover, &a.Lyrics); err != nil {
		return err
	}
	// Missing or unreadable source tags are not requests to delete them.
	if !versionOverride && a.Metadata["version"] == nil {
		delete(a.Metadata, "version")
	}
	if !partOverride && a.Metadata["part_number"] == nil {
		delete(a.Metadata, "part_number")
	}
	return nil
}

func (a *tagWriteSource) stamp(cover []byte) [32]byte {
	data, _ := json.Marshal(a)
	imageHash := sha256.Sum256(cover)
	return sha256.Sum256(append(data, imageHash[:]...))
}

func (a *tagWriteSource) matches(info os.FileInfo) bool {
	return info != nil && info.Mode().IsRegular() && info.Size() == a.Size && info.ModTime().UnixNano() == a.Mtime
}

func (s *server) tagWritePlan(ctx context.Context, lib string, opts tagWriteOptions) (*tagWriteReport, error) {
	if !slices.Contains([]string{"library", "album", "tracks"}, opts.Scope) || (opts.Scope == "album") != (opts.AlbumID != "") || len(opts.AlbumID) > 128 || !validScanTrackIDs(opts.Scope, opts.TrackIDs) {
		return nil, failure(422, "invalid_writeback_scope")
	}
	if opts.Scope == "tracks" {
		opts.TrackIDs = uniqueProviderIDs(opts.TrackIDs)
	}
	var remote bool
	if err := s.db.QueryRow(ctx, "SELECT EXISTS (SELECT FROM drive_music_libraries WHERE library_id=$1)", lib).Scan(&remote); err != nil {
		return nil, err
	}
	if remote {
		return nil, failure(409, "remote_storage_read_only")
	}
	storage, release, mode, err := s.musicStorageRoot(ctx, lib)
	if err != nil {
		return nil, err
	}
	defer release()
	if mode != "copy" {
		return nil, failure(409, "managed_copy_required")
	}
	rows, err := s.db.Query(ctx, `SELECT `+tagWriteColumns+`
    AND ($4='' OR t.metadata->>'album_id'=$4) AND ($5::text[] IS NULL OR t.id=ANY($5)) ORDER BY t.id`, lib, opts.Cover, opts.Lyrics, opts.AlbumID, opts.TrackIDs)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	plan := &tagWriteReport{Counts: map[string]int{"total": 0, "changed": 0, "unchanged": 0, "unsupported": 0, "conflicts": 0, "errors": 0}, Items: []tagWriteItem{}}
	token := opts.Token
	opts.Token = ""
	digest := sha256.New()
	encoder := json.NewEncoder(digest)
	_ = encoder.Encode(lib)
	_ = encoder.Encode(opts)
	for rows.Next() {
		var a tagWriteSource
		var item tagWriteItem
		if err := a.scan(rows, &item); err != nil {
			return nil, err
		}
		if strings.HasPrefix(item.Path, "gdrive/") {
			return nil, failure(409, "remote_storage_read_only")
		}
		item.Title = stringField(a.Metadata, "title")
		info, _ := storage.Lstat(item.Path)
		format := strings.TrimPrefix(strings.ToLower(filepath.Ext(item.Path)), ".")
		writer := audioTagWriters[format]
		var cover []byte
		switch {
		case writer == nil:
			item.Status, item.Code = "unsupported", "tag_unsupported"
		case !a.matches(info):
			item.Status, item.Code = "conflict", "file_changed"
		default:
			cover, err = s.tagWriteCover(storage, a.Cover)
			if err == nil {
				var src *os.File
				src, err = storage.Open(item.Path)
				if err == nil {
					item.Fields, err = writer(src, nil, writebackTags(a.Metadata, format, a.Lyrics), cover)
					src.Close()
				}
			}
			switch {
			case errors.Is(err, errUnsupportedTagLayout):
				item.Status, item.Code = "unsupported", "tag_unsupported"
			case err != nil:
				item.Status, item.Code = "failed", "tag_read_failed"
			case len(item.Fields) == 0:
				item.Status = "unchanged"
			default:
				item.Status = "changed"
				slices.Sort(item.Fields)
			}
		}
		if item.Fields == nil {
			item.Fields = []string{}
		}
		item.stamp = a.stamp(cover)
		_ = encoder.Encode(item)
		digest.Write(item.stamp[:])
		plan.add(item)
	}
	if err = rows.Err(); err != nil {
		return nil, err
	}
	plan.Token = hex.EncodeToString(digest.Sum(nil))
	if token != "" && token != plan.Token {
		return nil, failure(409, "tag_preview_changed")
	}
	if opts.Scope == "tracks" && len(opts.TrackIDs) != len(plan.Items) {
		return nil, failure(404, "track_not_found")
	}
	if opts.Scope == "album" && len(plan.Items) == 0 {
		return nil, failure(404, "album_not_found")
	}
	return plan, nil
}

func (p *tagWriteReport) add(item tagWriteItem) {
	key := item.Status
	switch key {
	case "failed":
		key = "errors"
	case "conflict":
		key = "conflicts"
	}
	p.Counts[key]++
	p.Counts["total"]++
	p.Items = append(p.Items, item)
}

func (s *server) runTagWriteback(ctx context.Context, id, lib, userID string, opts tagWriteOptions) error {
	plan, err := s.tagWritePlan(ctx, lib, opts)
	if err != nil {
		var problem apiError
		if !errors.As(err, &problem) {
			return err
		}
		return s.finishMusicJob(ctx, id, "tag_writeback", "failed", object{"code": problem.code})
	}
	storage, release, mode, err := s.musicStorageRoot(ctx, lib)
	if err != nil {
		return err
	}
	defer release()
	if mode != "copy" {
		return failure(409, "managed_copy_required")
	}

	counts := plan.Counts
	counts["written"] = 0
	delete(counts, "changed")
	plan.Token = ""
	progress := jobProgress(func() {
		if _, err := s.db.Exec(ctx, "UPDATE music_jobs SET result=$2 WHERE id=$1 AND status='running'", id, object{"counts": counts}); err == nil {
			s.publishMusicJob(ctx, id)
		}
	})
	for i := range plan.Items {
		item := &plan.Items[i]
		if item.Status != "changed" {
			continue
		}
		if err := ctx.Err(); err != nil {
			return err
		}
		item.Code = s.writeTrackTags(ctx, storage, lib, userID, opts, *item)
		switch item.Code {
		case "":
			item.Status = "written"
			counts["written"]++
		case "file_changed", "tag_preview_changed":
			item.Status = "conflict"
			counts["conflicts"]++
		default:
			item.Status = "failed"
			counts["errors"]++
		}
		progress()
	}
	if counts["written"] > 0 {
		s.invalidateCatalogCache()
	}
	status := "completed"
	if counts["conflicts"]+counts["errors"] > 0 {
		status = "completed_with_errors"
	}
	return s.finishMusicJob(ctx, id, "tag_writeback", status, object{"counts": counts, "items": plan.Items})
}

// Lock only the current track. The temporary inode is never exposed at the
// managed path until the audio probe, tag round trip and DB updates succeed.
func (s *server) writeTrackTags(ctx context.Context, storage *os.Root, lib, userID string, opts tagWriteOptions, item tagWriteItem) string {
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return "tag_write_failed"
	}
	defer tx.Rollback(ctx)
	var a tagWriteSource
	var current tagWriteItem
	err = a.scan(tx.QueryRow(ctx, `SELECT `+tagWriteColumns+`
    AND t.id=$4 AND EXISTS (SELECT FROM user_library_access g JOIN users u ON u.id=g.user_id
    JOIN libraries l ON l.id=g.library_id LEFT JOIN music_library_storage st ON st.library_id=l.id
    WHERE g.library_id=t.library_id AND g.user_id=$5 AND u.enabled AND l.enabled AND g.role='manager'
    AND coalesce(st.mode,'copy')='copy' AND NOT EXISTS (SELECT FROM drive_music_libraries d WHERE d.library_id=l.id))
    FOR UPDATE OF t`, lib, opts.Cover, opts.Lyrics, item.ID, userID), &current)
	if errors.Is(err, pgx.ErrNoRows) || (err == nil && current.Path != item.Path) {
		return "tag_preview_changed"
	}
	if err != nil {
		return "tag_write_failed"
	}
	cover, err := s.tagWriteCover(storage, a.Cover)
	if err != nil {
		return "tag_read_failed"
	}
	if a.stamp(cover) != item.stamp {
		return "tag_preview_changed"
	}
	src, err := storage.Open(item.Path)
	if err != nil {
		return "file_changed"
	}
	defer src.Close()
	info, err := src.Stat()
	if err != nil || !a.matches(info) {
		return "file_changed"
	}

	format := strings.TrimPrefix(strings.ToLower(filepath.Ext(item.Path)), ".")
	writer := audioTagWriters[format]
	tags := writebackTags(a.Metadata, format, a.Lyrics)
	path := filepath.Join(filepath.Dir(item.Path), newID(".write-tags-"))
	temp, err := storage.OpenFile(path, os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0600)
	if err != nil {
		return "tag_write_failed"
	}
	defer storage.Remove(path)
	_, err = writer(src, temp, tags, cover)
	if err == nil {
		err = temp.Chmod(info.Mode().Perm())
	}
	if err == nil {
		err = temp.Sync()
	}
	if err = errors.Join(err, temp.Close()); err != nil {
		return "tag_write_failed"
	}

	check, err := storage.Open(path)
	if err != nil {
		return "tag_verify_failed"
	}
	defer check.Close()
	replacement, err := check.Stat()
	if err != nil {
		return "tag_verify_failed"
	}
	if changes, err := writer(check, nil, tags, cover); err != nil || len(changes) != 0 {
		return "tag_verify_failed"
	}
	_, probe, _, err := probeAudioWithFallback(ctx, check, replacement.Size(), format)
	if err != nil {
		return "tag_verify_failed"
	}
	read := readMusicAudioTags(check, format, probe.Format.Tags)
	_, observed, _, err := loadMetadataEdit(ctx, tx, item.ID)
	if err != nil {
		return "tag_write_failed"
	}
	read.observe(observed, stringField(a.Metadata, "relative_path"), item.Path)
	observed["size_bytes"] = replacement.Size()
	if _, err = tx.Exec(ctx, `INSERT INTO music_metadata(track_id,observed) VALUES($1,$2)
    ON CONFLICT(track_id) DO UPDATE SET observed=excluded.observed`, item.ID, observed); err != nil {
		return "tag_write_failed"
	}
	if slices.Contains(item.Fields, "lyrics") {
		lyrics, err := readSidecarWithTags(storage, item.Path, read.probe)
		if err != nil {
			return "tag_verify_failed"
		}
		if _, err = tx.Exec(ctx, `UPDATE music_lyric_overrides SET observed=$2 WHERE track_id=$1`, item.ID, coalesceLyrics(lyrics)); err != nil {
			return "tag_write_failed"
		}
	}
	if _, err = tx.Exec(ctx, `UPDATE tracks SET size_bytes=$2,mtime_ns=$3,metadata=jsonb_set(metadata,'{size_bytes}',to_jsonb($2::bigint)) WHERE id=$1`, item.ID, replacement.Size(), replacement.ModTime().UnixNano()); err != nil {
		return "tag_write_failed"
	}
	latest, err := storage.Lstat(item.Path)
	if err != nil || !a.matches(latest) || !os.SameFile(latest, info) {
		return "file_changed"
	}
	if ctx.Err() != nil || storage.Rename(path, item.Path) != nil {
		return "tag_write_failed"
	}
	if err = tx.Commit(ctx); err != nil {
		return "tag_write_failed"
	}
	return ""
}
