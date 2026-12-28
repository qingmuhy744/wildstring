package main

import (
	"context"
	"errors"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"strings"

	"github.com/jackc/pgx/v5"
)

const canManageMusic = `(EXISTS(SELECT FROM user_library_access a WHERE a.library_id=l.id AND a.user_id=$1 AND a.role='manager'))`
const canEditMusic = `(EXISTS(SELECT FROM user_library_access a WHERE a.library_id=l.id AND a.user_id=$1 AND a.role IN ('editor','manager')))`

func (s *server) queueMusic(w http.ResponseWriter, r *http.Request, u user, library string, source *os.Root, name, format, artist, album string, conflict, needsReview bool) error {
	ctx := r.Context()
	f, err := source.Open(name)
	if err != nil {
		return err
	}
	defer f.Close()
	stat, err := f.Stat()
	if err != nil {
		return err
	}
	_, probe, _, err := probeAudioWithFallback(ctx, f, stat.Size(), format, f.Name())
	if err != nil {
		return failure(422, "metadata_invalid")
	}
	tags := readMusicAudioTags(f, format, probe.Format.Tags)
	title := tags.first("title")
	if title == "" {
		title = strings.TrimSuffix(filepath.Base(name), filepath.Ext(name))
	}
	if artist == "" {
		artist = tags.first("artist")
	}
	if album == "" {
		album = tags.first("album")
	}
	id, err := agentID()
	if err != nil {
		return err
	}
	dir := filepath.Join("submissions", id)
	if err = s.media.MkdirAll(dir, 0700); err != nil {
		return err
	}
	v := mediaSubmission{ID: id, Kind: "music", LibraryID: library, SubmitterID: u.ID, Title: title, FileName: filepath.Base(name), Path: filepath.Join(dir, filepath.Base(name)), ContentType: mediaTypes[format].media, Author: artist, Description: album, Data: object{"name": name, "review_required": needsReview}, Status: "pending"}
	if conflict {
		v.Status = "conflict"
	}
	committed := false
	defer func() {
		if !committed {
			_ = s.media.Remove(v.Path)
			_ = s.media.Remove(dir)
		}
	}()
	out, err := s.media.OpenFile(v.Path, os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0600)
	if err != nil {
		return err
	}
	_, copyErr := io.Copy(out, io.NewSectionReader(f, 0, stat.Size()))
	if err = errors.Join(copyErr, out.Close()); err != nil {
		return err
	}
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	if _, err = s.enqueueSubmission(ctx, tx, v); err != nil {
		return err
	}
	if err = tx.Commit(ctx); err != nil {
		return err
	}
	committed = true
	writeJSON(w, 202, object{"submission_id": id, "status": v.Status})
	return nil
}

func (s *server) publishMusic(ctx context.Context, tx pgx.Tx, v mediaSubmission) (string, error) {
	source, err := s.media.OpenRoot(filepath.Dir(v.Path))
	if err != nil {
		return "", failure(409, "preview_unavailable")
	}
	defer source.Close()
	storage, release, _, err := s.musicStorageRoot(ctx, v.LibraryID)
	if err != nil {
		return "", err
	}
	defer release()
	dir := filepath.Join("imported", importID(v.LibraryID))
	if err = storage.MkdirAll(dir, 0700); err != nil {
		return "", err
	}
	name := stringField(v.Data, "name")
	if v.Data["resolved"] == true {
		name = v.ID + "-" + v.FileName
	}
	format := strings.ToLower(strings.TrimPrefix(filepath.Ext(v.FileName), "."))
	opts := importOverrides{addOnly: true, artist: v.Author, album: v.Description, identityName: name, sourceName: name, review: object{"title": v.Title}}
	err = importTrack(ctx, tx, source, storage.Name(), filepath.Join(storage.Name(), dir), v.LibraryID, "web-upload", v.FileName, format, opts)
	if errors.Is(err, errTrackUploadConflict) {
		return "", failure(409, "track_upload_conflict")
	}
	return importID(v.LibraryID, "web-upload", name), err
}

// Edits, including assistant drafts, depend on the track's actual library.
func findEditableTrack(ctx context.Context, db queryable, args []any, id string) (trackRecord, error) {
	t, err := findTrack(ctx, db, args, id)
	if err != nil {
		return t, err
	}

	var allowed bool
	if err = db.QueryRow(ctx, `SELECT EXISTS(SELECT FROM user_library_access WHERE user_id=$1 AND library_id=$2 AND role IN ('editor','manager'))`, args[0], t.LibraryID).Scan(&allowed); err != nil {
		return t, err
	}
	if !allowed {
		return t, failure(403, "metadata_write_required")
	}
	return t, nil
}

func musicManager(ctx context.Context, db queryable, u user, library string) error {
	if library == "" {
		return failure(422, "library_required")
	}
	var allowed bool
	err := db.QueryRow(ctx, `SELECT `+canManageMusic+` FROM libraries l WHERE l.id=$3 AND `+allowedLibrary, u.ID, u.Profile, library).Scan(&allowed)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(404, "library_not_found")
	}
	if err != nil {
		return err
	}
	if !allowed {
		return failure(403, "library_access_required")
	}
	return nil
}

func (s *server) requireMusicEditor(r *http.Request, u user, id string) error {
	if id == "" {
		return failure(422, "library_required")
	}
	a, err := s.space(r.Context(), u, "music", id)
	if err != nil {
		return err
	}
	if !a.canEdit() {
		return failure(403, "metadata_write_required")
	}
	return nil
}
