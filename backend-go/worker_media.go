package main

import (
	"context"
	"encoding/json"
	"errors"
	"os"
	"strings"

	"github.com/jackc/pgx/v5"
)

type chapterSnapshot struct {
	SHA   string `json:"sha256"`
	Start int64  `json:"start_file_ms"`
	End   int64  `json:"end_file_ms"`
	Mode  string `json:"content_mode"`
}

func snapshotChapter(c bookAudioChapter, f bookAudioFile, mode string) chapterSnapshot {
	return chapterSnapshot{f.SHA, c.StartFile, c.EndFile, mode}
}

type mediaQuery interface {
	queryable
	bookAudioQuery
}

func (s *server) authorizeWorkerMedia(ctx context.Context, db mediaQuery, j *workerJob, node string) (user, *os.File, error) {
	actor := user{ID: j.Actor}
	err := db.QueryRow(ctx, `SELECT profile FROM users WHERE id=$1 AND enabled`, j.Actor).Scan(&actor.Profile)
	if err != nil && !errors.Is(err, pgx.ErrNoRows) {
		return actor, nil, err
	}
	if j.Episode != "" {
		if err := requirePodcastEpisodeEditor(ctx, db, actor, j.Episode); err != nil {
			return actor, nil, err
		}
		return actor, nil, nil
	}
	var grant bool
	if j.Track != "" {
		if actor.Profile == "" {
			return actor, nil, failure(403, "lyrics_access_revoked")
		}
		t, err := findEditableTrack(ctx, db, []any{actor.ID, actor.Profile, ""}, j.Track)
		if err != nil {
			if errors.Is(err, failure(404, "track_not_found")) || errors.Is(err, failure(403, "metadata_write_required")) {
				return actor, nil, failure(403, "lyrics_access_revoked")
			}
			return actor, nil, err
		}
		if err = db.QueryRow(ctx, `SELECT EXISTS(SELECT 1 FROM worker_libraries WHERE library_id=$1 AND worker_id=$2)`, t.LibraryID, node).Scan(&grant); err != nil {
			return actor, nil, err
		}
		if !grant {
			return actor, nil, failure(403, "worker_not_authorized")
		}
		var payload alignmentPayload
		if err = json.Unmarshal(j.Options, &payload); err != nil {
			return actor, nil, err
		}
		if t.Status != "available" || payload.Audio != (alignmentAudio{t.LibraryID, t.Size, t.Mtime}) {
			return actor, nil, failure(409, "track_changed")
		}
		if strings.HasPrefix(t.RelativePath, "gdrive/") {
			return actor, nil, nil
		}
		file, err := s.openTrack(ctx, db, t)
		return actor, file, err
	}
	if actor.Profile == "" {
		return actor, nil, failure(403, "book_access_revoked")
	}
	var library string
	var remote bool
	err = db.QueryRow(ctx, `SELECT l.id,EXISTS(SELECT 1 FROM worker_book_libraries WHERE library_id=l.id AND worker_id=$4),EXISTS(SELECT 1 FROM drive_book_libraries WHERE library_id=l.id)
 FROM books b JOIN book_libraries l ON l.id=b.library_id WHERE b.id=$3 AND `+visibleBook+` AND `+canEditBook, actor.ID, actor.Profile, j.Book, node).Scan(&library, &grant, &remote)
	if errors.Is(err, pgx.ErrNoRows) {
		return actor, nil, failure(403, "book_access_revoked")
	}
	if err != nil {
		return actor, nil, err
	}
	if !grant {
		return actor, nil, failure(403, "worker_not_authorized")
	}
	files, err := readBookAudioFiles(ctx, db, j.Book)
	if err != nil {
		return actor, nil, err
	}
	chapters := bookAudioChapters(files)
	changed := failure(409, "book_chapter_changed")
	if j.Chapter < 0 || j.Chapter >= len(chapters) {
		return actor, nil, changed
	}
	c := chapters[j.Chapter]
	if c.Hidden || c.Duration <= 0 {
		return actor, nil, changed
	}
	f := files[c.FileIndex]
	var snap chapterSnapshot
	if json.Unmarshal(j.Options, &snap) != nil || snap != snapshotChapter(c, f, snap.Mode) {
		return actor, nil, changed
	}
	if remote {
		var ready bool
		if err := db.QueryRow(ctx, `SELECT EXISTS(SELECT 1 FROM drive_book_items i JOIN drive_book_libraries l ON l.library_id=i.library_id JOIN drive_accounts a ON a.id=l.account_id
		WHERE i.library_id=$1 AND i.book_id=$2 AND i.kind='audio' AND i.file_index=$3 AND i.available AND a.status='connected')`, library, j.Book, c.FileIndex).Scan(&ready); err != nil {
			return actor, nil, err
		}
		if !ready {
			return actor, nil, failure(409, "book_remote_audio_unavailable")
		}
		j.bookFileIndex = c.FileIndex
		return actor, nil, nil
	}
	root, release, err := s.bookStorageRootWith(ctx, db, library)
	if err != nil {
		return actor, nil, err
	}
	defer release()
	file, err := root.Open(f.Path)
	if err != nil {
		return actor, nil, changed
	}
	info, err := file.Stat()
	if err != nil || !info.Mode().IsRegular() || info.Size() != f.Size {
		file.Close()
		return actor, nil, changed
	}
	return actor, file, nil
}
