package main

import (
	"errors"
	"io/fs"
	"net/http"
	"os"
	"path/filepath"
	"slices"
	"sort"
	"strings"
	"time"

	"github.com/jackc/pgx/v5"
)

type audioStored struct {
	source                        bookScanFile
	path, title, codec, name, sha string
	tagTitle                      string
	section                       *string
	hidden                        bool
	duration, size, start         int64
	parts                         []bookAudioPart
}

func (s *server) scanBookAudioGroup(r *http.Request, library string, source bookSource, root *os.Root, group string, files []bookScanFile) (bool, bool, error) {
	id := importID("book-audio", library, source.ID, group)
	var mapped string
	err := s.db.QueryRow(r.Context(), `SELECT book_id FROM book_audio_groups WHERE library_id=$1 AND source_id=$2 AND source_group=$3`, library, source.ID, group).Scan(&mapped)
	if err == nil {
		id = mapped
	} else if !errors.Is(err, pgx.ErrNoRows) {
		return false, false, err
	}
	var exists bool
	if err = s.db.QueryRow(r.Context(), `SELECT EXISTS(SELECT 1 FROM books WHERE id=$1)`, id).Scan(&exists); err != nil {
		return false, false, err
	}
	rows, err := s.db.Query(r.Context(), `SELECT source_key,source_size,source_mtime_ns,managed_path,relative_name,chapter_title,codec,duration_ms,file_size,start_book_ms,section_title,hidden,embedded_chapters,source_sha256 FROM book_audio_files WHERE book_id=$1 ORDER BY file_index`, id)
	if err != nil {
		return false, false, err
	}
	old := []audioStored{}
	for rows.Next() {
		var v audioStored
		if err = rows.Scan(&v.source.name, &v.source.size, &v.source.mtime, &v.path, &v.name, &v.title, &v.codec, &v.duration, &v.size, &v.start, &v.section, &v.hidden, &v.parts, &v.sha); err != nil {
			rows.Close()
			return false, false, err
		}
		old = append(old, v)
	}
	err = rows.Err()
	rows.Close()
	if err != nil {
		return false, false, err
	}
	var custom bool
	if exists {
		if err = s.db.QueryRow(r.Context(), `SELECT audio_order_custom FROM books WHERE id=$1`, id).Scan(&custom); err != nil {
			return false, false, err
		}
	}
	repair := r.URL.Query().Get("repair") == "true"
	if custom && !repair {
		rank := map[string]int{}
		for i, v := range old {
			rank[v.source.name] = i
		}
		sort.SliceStable(files, func(i, j int) bool {
			a, aok := rank[files[i].name]
			b, bok := rank[files[j].name]
			if aok != bok {
				return aok
			}
			if aok {
				return a < b
			}
			return false
		})
	}
	same := len(old) == len(files)
	if same {
		for i := range old {
			if old[i].source != files[i] {
				same = false
				break
			}
		}
	}
	storage, closeStorage, err := s.bookStorageRoot(r.Context(), library)
	if err != nil {
		return false, false, err
	}
	defer closeStorage()
	if exists && same && !repair {
		cover, err := importBookCover(root, storage, library, group)
		if err != nil {
			return false, false, err
		}
		if cover != "" {
			result, err := s.db.Exec(r.Context(), `UPDATE books SET cover_path=$2 WHERE id=$1 AND cover_path IS NULL`, id, cover)
			if err != nil {
				return false, false, err
			}
			return false, result.RowsAffected() > 0, nil
		}
		return false, false, nil
	}
	oldIndex := map[string]int{}
	for i, v := range old {
		oldIndex[v.source.name] = i
	}
	plan := []audioStored{}
	changed := map[string]bool{}
	bookTitle := filepath.Base(filepath.Join(source.Root, group))
	authors, narrators := []string{}, []string{}
	groupedDiscs := slices.ContainsFunc(files, func(file bookScanFile) bool {
		return filepath.Dir(file.name) != group
	})
	var start int64
	for _, file := range files {
		var value audioStored
		oldN, found := oldIndex[file.name]
		if found && old[oldN].source == file {
			value = old[oldN]
			if len(files) > 1 && len(value.parts) == 0 {
				input, err := root.Open(file.name)
				if err != nil {
					return false, false, err
				}
				format := strings.TrimPrefix(strings.ToLower(filepath.Ext(file.name)), ".")
				value.tagTitle = readMusicAudioTags(input, format, nil).first("title")
				input.Close()
			}
		} else {
			copied, err := s.copyBookAudio(r, root, storage, library, id, file)
			if err != nil {
				return false, false, err
			}
			if len(plan) == 0 && !groupedDiscs {
				if copied.album != "" {
					bookTitle = copied.album
				} else if len(files) == 1 && copied.title != "" {
					bookTitle = copied.title
				}
			}
			if copied.author != "" && !slices.Contains(authors, copied.author) {
				authors = append(authors, copied.author)
			}
			if copied.narrator != "" && !slices.Contains(narrators, copied.narrator) {
				narrators = append(narrators, copied.narrator)
			}
			value = audioStored{source: file, path: copied.path, sha: copied.sha, name: filepath.Base(file.name), title: copied.title, tagTitle: copied.title, codec: copied.codec, duration: copied.duration, size: copied.sizeBytes, parts: copied.parts}
			if found {
				previous := old[oldN]
				changed[file.name] = previous.path != copied.path
				value.title = previous.title
				value.section = previous.section
				value.hidden = previous.hidden
			}
		}
		value.start = start
		start += value.duration
		plan = append(plan, value)
	}
	// Compare original tags, not manually edited chapter names. A repair
	// also replaces old repeated labels that still match the source tag.
	stems := map[string]string{}
	repeated := map[string]bool{}
	for _, v := range plan {
		if len(v.parts) > 0 || v.tagTitle == "" {
			continue
		}
		key := normalize(v.tagTitle)
		stem := strings.TrimSuffix(v.name, filepath.Ext(v.name))
		if previous, ok := stems[key]; ok && previous != stem {
			repeated[key] = true
		}
		stems[key] = stem
	}
	for i, v := range plan {
		if len(v.parts) == 0 && repeated[normalize(v.tagTitle)] && normalize(v.title) == normalize(v.tagTitle) {
			plan[i].title = strings.TrimSuffix(v.name, filepath.Ext(v.name))
		}
	}
	tx, err := s.db.Begin(r.Context())
	if err != nil {
		return false, false, err
	}
	defer tx.Rollback(r.Context())
	if !exists {
		if _, err = tx.Exec(r.Context(), `INSERT INTO books(id,library_id,title,authors,path,sha256,chapters,total_chars,extra_metadata)
		 VALUES($1,$2,$3,$4,'','','[]',0,$5)`, id, library, bookTitle, authors, object{"narrators": narrators}); err != nil {
			return false, false, err
		}
	} else {
		if _, err = tx.Exec(r.Context(), `SELECT id FROM books WHERE id=$1 FOR UPDATE`, id); err != nil {
			return false, false, err
		}
		if err = remapBookAudio(r, tx, id, old, plan, changed); err != nil {
			return false, false, err
		}
		if _, err = tx.Exec(r.Context(), `DELETE FROM book_audio_files WHERE book_id=$1`, id); err != nil {
			return false, false, err
		}
	}
	for i, v := range plan {
		if v.parts == nil {
			v.parts = []bookAudioPart{}
		}
		_, err = tx.Exec(r.Context(), `INSERT INTO book_audio_files(book_id,file_index,source_key,source_size,source_mtime_ns,managed_path,relative_name,duration_ms,codec,file_size,start_book_ms,chapter_title,section_title,hidden,embedded_chapters,source_sha256) VALUES($1,$2,$3,$4,$5,$6,$7,$8,$9,$10,$11,$12,$13,$14,$15,$16)`, id, i, v.source.name, v.source.size, v.source.mtime, v.path, v.name, v.duration, v.codec, v.size, v.start, v.title, v.section, v.hidden, v.parts, v.sha)
		if err != nil {
			return false, false, err
		}
	}
	cover, err := importBookCover(root, storage, library, group, bookTitle)
	if err != nil {
		return false, false, err
	}
	if cover != "" {
		if _, err = tx.Exec(r.Context(), `UPDATE books SET cover_path=COALESCE(cover_path,$2) WHERE id=$1`, id, cover); err != nil {
			return false, false, err
		}
	}
	if repair && custom {
		if _, err = tx.Exec(r.Context(), `UPDATE books SET audio_order_custom=false WHERE id=$1`, id); err != nil {
			return false, false, err
		}
	}
	if err = applyScannedBookRules(r.Context(), tx, library, id, group, exists); err != nil {
		return false, false, err
	}
	if _, err = tx.Exec(r.Context(), `INSERT INTO book_audio_groups(library_id,source_id,source_group,book_id) VALUES($1,$2,$3,$4) ON CONFLICT(library_id,source_id,source_group) DO UPDATE SET book_id=excluded.book_id`, library, source.ID, group, id); err != nil {
		return false, false, err
	}
	if err = tx.Commit(r.Context()); err != nil {
		return false, false, err
	}
	used := map[string]bool{}
	for _, entry := range plan {
		used[entry.path] = true
	}
	for _, entry := range old {
		if !used[entry.path] {
			if err = storage.Remove(entry.path); err != nil && !errors.Is(err, fs.ErrNotExist) {
				return false, false, err
			}
		}
	}
	return !exists, true, nil
}
func remapBookAudio(r *http.Request, tx pgx.Tx, bookID string, old, plan []audioStored, changed map[string]bool) error {
	indices := map[string]int{}
	for i, v := range plan {
		indices[v.source.name] = i
	}
	moved := false
	for i, v := range old {
		j, ok := indices[v.source.name]
		if !ok || changed[v.source.name] || i != j || v.start != plan[j].start || v.duration != plan[j].duration || len(v.parts) != len(plan[j].parts) {
			moved = true
			break
		}
		for k, p := range v.parts {
			if p.Start != plan[j].parts[k].Start || p.End != plan[j].parts[k].End {
				moved = true
				break
			}
		}
		if moved {
			break
		}
	}
	if !moved {
		return nil
	}
	rows, err := tx.Query(r.Context(), `SELECT user_id,state,version FROM book_listening_progress WHERE book_id=$1 FOR UPDATE`, bookID)
	if err != nil {
		return err
	}
	type progress struct {
		user    string
		state   object
		version int
	}
	all := []progress{}
	for rows.Next() {
		var v progress
		if err = rows.Scan(&v.user, &v.state, &v.version); err != nil {
			rows.Close()
			return err
		}
		all = append(all, v)
	}
	err = rows.Err()
	rows.Close()
	if err != nil {
		return err
	}
	toFiles := func(values []audioStored) []bookAudioFile {
		files := make([]bookAudioFile, len(values))
		for i, v := range values {
			files[i] = bookAudioFile{Index: i, Title: v.title, Duration: v.duration, Start: v.start, Section: v.section, Hidden: v.hidden, Parts: v.parts}
		}
		return files
	}
	oldChapters := bookAudioChapters(toFiles(old))
	newChapters := bookAudioChapters(toFiles(plan))
	resolve := func(index int, offset int64) (int, int64, error) {
		if index < 0 || index >= len(oldChapters) {
			return 0, 0, errors.New("invalid saved chapter")
		}
		chapter := oldChapters[index]
		name := old[chapter.FileIndex].source.name
		fileIndex, ok := indices[name]
		if !ok || changed[name] {
			return 0, 0, errors.New("saved chapter needs review")
		}
		filePosition := chapter.StartFile + min(max(offset, 0), chapter.Duration)
		var last *bookAudioChapter
		for i := range newChapters {
			candidate := &newChapters[i]
			if candidate.FileIndex != fileIndex {
				continue
			}
			last = candidate
			if filePosition >= candidate.StartFile && filePosition < candidate.EndFile {
				return candidate.Index, filePosition - candidate.StartFile, nil
			}
		}
		if last != nil && filePosition == last.EndFile {
			return last.Index, last.Duration, nil
		}
		return 0, 0, errors.New("saved chapter needs review")
	}

	for _, value := range all {
		raw, ok := value.state["chapter_index"].(float64)
		if !ok {
			return errors.New("invalid saved chapter")
		}
		offset, _ := value.state["chapter_position_ms"].(float64)
		index, position, err := resolve(int(raw), int64(offset))
		if err != nil {
			return err
		}
		value.state["chapter_index"] = index
		value.state["chapter_position_ms"] = position
		value.state["book_position_ms"] = newChapters[index].Start + position
		value.state["version"] = value.version + 1
		value.state["session_id"] = ""
		value.state["device_id"] = ""
		value.state["sequence"] = 0
		value.state["updated_at"] = float64(time.Now().UnixMilli()) / 1000
		if _, err = tx.Exec(r.Context(), `UPDATE book_listening_progress SET state=$3,version=$4,session_id='',device_id='',sequence=0 WHERE book_id=$1 AND user_id=$2`, bookID, value.user, value.state, value.version+1); err != nil {
			return err
		}
	}
	rows, err = tx.Query(r.Context(), `SELECT id,state FROM book_personal_items WHERE book_id=$1 AND kind='bookmarks' AND state->>'kind'='audio' FOR UPDATE`, bookID)
	if err != nil {
		return err
	}
	type mark struct {
		id    string
		state object
	}
	marks := []mark{}
	for rows.Next() {
		var m mark
		if err = rows.Scan(&m.id, &m.state); err != nil {
			rows.Close()
			return err
		}
		marks = append(marks, m)
	}
	err = rows.Err()
	rows.Close()
	if err != nil {
		return err
	}
	for _, m := range marks {
		raw, ok := m.state["chapter_index"].(float64)
		if !ok {
			return errors.New("invalid saved bookmark")
		}
		offset, _ := m.state["position_ms"].(float64)
		index, position, err := resolve(int(raw), int64(offset))
		if err != nil {
			return err
		}
		m.state["chapter_index"] = index
		m.state["position_ms"] = position
		if _, err = tx.Exec(r.Context(), `UPDATE book_personal_items SET state=$2 WHERE id=$1`, m.id, m.state); err != nil {
			return err
		}
	}
	return nil
}
