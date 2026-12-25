package main

import (
	"errors"
	"net/http"

	"github.com/jackc/pgx/v5"
)

type chapterInterval struct {
	SHA, Name  string
	Start, End int64
}

func (s *server) bookChapterProgress(w http.ResponseWriter, r *http.Request, u user) error {
	ctx, id := r.Context(), r.PathValue("book")
	var readCheckpoint, listenCheckpoint bool
	var revision string
	var count int
	err := s.db.QueryRow(ctx, `SELECT b.reader_revision,jsonb_array_length(b.chapters),
 EXISTS(SELECT FROM book_reading_progress WHERE book_id=b.id AND user_id=$1),
 EXISTS(SELECT FROM book_listening_progress WHERE book_id=b.id AND user_id=$1)
 FROM books b JOIN book_libraries l ON l.id=b.library_id WHERE b.id=$3 AND `+visibleBookLibrary, u.ID, u.Profile, id).Scan(&revision, &count, &readCheckpoint, &listenCheckpoint)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(404, "book_not_found")
	}
	if err != nil {
		return err
	}

	reading, listening := map[int]object{}, map[int]object{}
	incomplete := []string{}
	var oldReading, oldListening bool
	rows, err := s.db.Query(ctx, `SELECT spine_index,block_index,char_offset,fraction,completed,legacy
 FROM book_reading_history WHERE book_id=$1 AND user_id=$2 AND reader_revision=$3 AND spine_index<$4`, id, u.ID, revision, count)
	if err != nil {
		return err
	}
	defer rows.Close()
	for rows.Next() {
		var index, block, offset int
		var fraction float64
		var completed, legacy bool
		if err = rows.Scan(&index, &block, &offset, &fraction, &completed, &legacy); err != nil {
			return err
		}
		reading[index] = object{"block_index": block, "char_offset": offset, "fraction": fraction, "completed": completed}
		oldReading = oldReading || legacy
	}
	if err = rows.Err(); err != nil {
		return err
	}
	if oldReading || (readCheckpoint && len(reading) == 0) {
		incomplete = append(incomplete, "reading")
	}

	if listenCheckpoint {
		files, err := s.bookAudioFiles(r, id)
		if err != nil {
			return err
		}
		// File order and chapter numbers can change. Match the exact file interval.
		indices := map[chapterInterval]int{}
		for _, ch := range bookAudioChapters(files) {
			f := files[ch.FileIndex]
			indices[chapterInterval{f.SHA, f.Name, ch.StartFile, ch.EndFile}] = ch.Index
		}
		rows, err := s.db.Query(ctx, `SELECT sha256,relative_name,start_file_ms,end_file_ms,position_ms,completed,legacy
 FROM book_listening_history WHERE book_id=$1 AND user_id=$2`, id, u.ID)
		if err != nil {
			return err
		}
		defer rows.Close()
		for rows.Next() {
			var k chapterInterval
			var pos int64
			var completed, legacy bool
			if err = rows.Scan(&k.SHA, &k.Name, &k.Start, &k.End, &pos, &completed, &legacy); err != nil {
				return err
			}
			if idx, ok := indices[k]; ok {
				listening[idx] = object{"position_ms": pos, "completed": completed}
				oldListening = oldListening || legacy
			}
		}
		if err = rows.Err(); err != nil {
			return err
		}
		if oldListening || len(listening) == 0 {
			incomplete = append(incomplete, "listening")
		}
	}
	writeJSON(w, 200, object{"reading": reading, "listening": listening, "incomplete": incomplete})
	return nil
}
