package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"io"
	"io/fs"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"sort"
	"strings"
	"time"

	"github.com/jackc/pgx/v5"
)

func (s *server) uploadMusicAlbumCover(w http.ResponseWriter, r *http.Request, u user) error {
	r.Body = http.MaxBytesReader(w, r.Body, 9<<20)
	if err := r.ParseMultipartForm(1 << 20); err != nil {
		return failure(422, "invalid_cover")
	}
	defer r.MultipartForm.RemoveAll()
	f, _, err := r.FormFile("file")
	if err != nil {
		return failure(422, "invalid_cover")
	}
	defer f.Close()
	data, err := io.ReadAll(io.LimitReader(f, (8<<20)+1))
	if err != nil {
		return err
	}
	if len(data) > 8<<20 {
		return failure(413, "cover_too_large")
	}
	if !validMusicCover(data) {
		return failure(422, "invalid_cover")
	}
	ctx, cancel := context.WithTimeout(r.Context(), 20*time.Second)
	defer cancel()
	cmd := exec.CommandContext(ctx, "ffmpeg", "-v", "error", "-i", "pipe:0", "-frames:v", "1", "-c:v", "mjpeg", "-f", "image2pipe", "pipe:1")
	cmd.Stdin = bytes.NewReader(data)
	encoded, err := cmd.Output()
	if err != nil || !validMusicCover(encoded) {
		return failure(422, "invalid_cover")
	}
	saveSidecar := r.FormValue("save_sidecar")
	if saveSidecar != "" && saveSidecar != "true" && saveSidecar != "false" {
		return failure(422, "invalid_request")
	}
	return s.changeMusicAlbumCover(w, r, u, encoded, r.FormValue("expected_membership"), saveSidecar != "false", nil)
}
func (s *server) removeMusicAlbumCover(w http.ResponseWriter, r *http.Request, u user) error {
	return s.changeMusicAlbumCover(w, r, u, nil, r.URL.Query().Get("expected_membership"), false, nil)
}
func (s *server) changeMusicAlbumCover(w http.ResponseWriter, r *http.Request, u user, data []byte, expected string, saveSidecar bool, restore *coverRestore) error {
	ctx := r.Context()
	tx, err := s.db.BeginTx(ctx, pgx.TxOptions{IsoLevel: pgx.Serializable})
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	album := r.PathValue("album")
	rows, err := loadMusicBatch(ctx, tx, u, selectedLibrary(r), album, "")
	if err != nil {
		return err
	}
	if len(rows) == 0 {
		return failure(404, "album_not_found")
	}
	if expected != "" && expected != musicMembership(rows) {
		return failure(409, "album_membership_changed")
	}
	if restore != nil {
		if albumCoverVersion(rows) != restore.version {
			return failure(409, "cover_version_conflict")
		}
		// Historical snapshots include only tracks whose custom artwork changed.
		targets := rows[:0]
		for _, row := range rows {
			if _, ok := restore.files[row.id]; ok {
				targets = append(targets, row)
			}
		}
		if len(targets) == 0 || len(targets) != len(restore.files) {
			return failure(409, "album_membership_changed")
		}
		rows = targets
	}
	before := coverSnapshot(rows)
	storage, release, _, err := s.musicStorageRoot(ctx, rows[0].track.LibraryID)
	if err != nil {
		return err
	}
	defer release()
	ids := []string{}
	for _, row := range rows {
		ids = append(ids, row.id)
	}
	sort.Strings(ids)
	locked, err := tx.Query(ctx, "SELECT id FROM tracks WHERE id=ANY($1) ORDER BY id FOR UPDATE", ids)
	if err != nil {
		return err
	}
	for locked.Next() {
	}
	err = locked.Err()
	locked.Close()
	if err != nil {
		return err
	}
	if err = s.media.MkdirAll("provider-covers", 0700); err != nil {
		return err
	}
	var coverPath string
	var created []string
	var createdSidecars []string
	committed := false
	defer func() {
		if !committed {
			for _, name := range created {
				_ = s.media.Remove(name)
			}
			for _, name := range createdSidecars {
				_ = storage.Remove(name)
			}
		}
	}()
	if data != nil {
		id, err := agentID()
		if err != nil {
			return err
		}
		coverPath = "provider-covers/" + id + ".jpg"
		if err = s.media.WriteFile(coverPath, data, 0600); err != nil {
			return err
		}
		created = append(created, coverPath)
		if saveSidecar {
			folders := map[string]bool{}
			for _, row := range rows {
				folders[filepath.Dir(row.path)] = true
			}
			for folder := range folders {
				name := filepath.Join(folder, "cover.jpg")
				existing, e := storage.ReadFile(name)
				if e == nil {
					if !bytes.Equal(existing, data) {
						return failure(409, "sidecar_content_conflict")
					}
					continue
				}
				if !errors.Is(e, fs.ErrNotExist) {
					return e
				}
				f, e := storage.OpenFile(name, os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0600)
				if e != nil {
					return e
				}
				_, writeErr := f.Write(data)
				syncErr := f.Sync()
				closeErr := f.Close()
				if e = errors.Join(writeErr, syncErr, closeErr); e != nil {
					_ = storage.Remove(name)
					return e
				}
				createdSidecars = append(createdSidecars, name)
			}
		}
	}
	source, ref := "manual", ""
	after := make([]albumCoverChoice, 0, len(rows))
	covers := make(map[string]*string, len(rows))
	for _, row := range rows {
		var filename, coverID *string
		if restore != nil {
			source, ref = "restore", restore.ref
			filename = restore.files[row.id]
		} else if data != nil {
			filename = &coverPath
		}
		after = append(after, albumCoverChoice{TrackID: row.id, Filename: filename})
		if filename != nil {
			_, err = tx.Exec(ctx, `INSERT INTO music_cover_overrides(track_id,original_path,original_source,original_has_cover) VALUES($1,$2,$3,$4) ON CONFLICT(track_id) DO NOTHING`, row.id, row.track.CoverPath, stringField(row.metadata, "cover_source"), row.track.CoverPath != nil)
			if err != nil {
				return err
			}
			err = tx.QueryRow(ctx, `UPDATE tracks SET cover_path=$2,metadata=metadata||'{"cover_source":"user","has_cover":true}'::jsonb
				WHERE id=$1 RETURNING music_cover_id(library_id,cover_path)`, row.id, *filename).Scan(&coverID)
		} else {
			var oldPath, oldSource *string
			var had bool
			err = tx.QueryRow(ctx, "DELETE FROM music_cover_overrides WHERE track_id=$1 RETURNING original_path,original_source,original_has_cover", row.id).Scan(&oldPath, &oldSource, &had)
			if errors.Is(err, pgx.ErrNoRows) {
				if row.track.CoverPath == nil || !strings.EqualFold(stringField(row.metadata, "cover_source"), "online") {
					continue
				}
				err = nil
				had = false
				oldPath = nil
				oldSource = nil
			}
			if err == nil {
				err = tx.QueryRow(ctx, `UPDATE tracks SET cover_path=$2,metadata=jsonb_set(jsonb_set(metadata,'{has_cover}',to_jsonb($3::boolean)),'{cover_source}',coalesce(to_jsonb($4::text),'null'::jsonb))
					WHERE id=$1 RETURNING music_cover_id(library_id,cover_path)`, row.id, oldPath, had, oldSource).Scan(&coverID)
			}
		}
		if err != nil {
			return err
		}
		covers[row.id] = coverID
		version, obs, over, err := loadMetadataEdit(ctx, tx, row.id)
		if err != nil {
			return err
		}
		_, err = tx.Exec(ctx, `INSERT INTO music_metadata(track_id,version,observed,overrides) VALUES($1,$2,$3,$4) ON CONFLICT(track_id) DO UPDATE SET version=excluded.version`, row.id, version+1, obs, over)
		if err != nil {
			return err
		}
	}
	if alignmentDigest(before) != alignmentDigest(after) {
		note, _ := json.Marshal(object{"source": source, "source_ref": ref, "changed_fields": []string{"cover"}})
		if _, err = insertAlbumHistory(ctx, tx, album, rows[0].track.LibraryID, u.ID, "cover", object{"tracks": before}, object{"tracks": after}, nil, nil, string(note)); err != nil {
			return err
		}
	}
	if err = tx.Commit(ctx); err != nil {
		return err
	}
	committed = true
	s.refreshMusicPortable(ctx, ids...)
	result := object{"album_id": album, "updated": len(rows), "covers": covers}
	if restore != nil {
		result["restored"] = true
		result["object_kind"] = "cover"
	}
	writeJSON(w, 200, result)
	return nil
}
