package main

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"io"
	"log"
	"net/http"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"sync"
	"time"

	"github.com/jackc/pgx/v5"
)

// exportBookSidecars writes public metadata alongside managed copies, never to the source.
func (s *server) exportBookSidecars(w http.ResponseWriter, r *http.Request, u user) error {
	if err := requireClient(r); err != nil {
		return err
	}
	library := r.PathValue("library")
	if err := s.requireBookLibraryManager(r, u, library); err != nil {
		return err
	}
	count, err := s.writeBookSidecars(r, library, "")
	if err != nil {
		return err
	}
	writeJSON(w, 200, object{"sidecars_written": count})
	return nil
}

func (s *server) writeBookSidecars(r *http.Request, library, only string) (int, error) {
	var remote bool
	if err := s.db.QueryRow(r.Context(), `SELECT EXISTS(SELECT 1 FROM drive_book_libraries WHERE library_id=$1)`, library).Scan(&remote); err != nil {
		return 0, err
	}
	if remote {
		return 0, failure(409, "remote_storage_local_operation")
	}
	rawLock, _ := bookScanLocks.LoadOrStore(library, &sync.Mutex{})
	lock := rawLock.(*sync.Mutex)
	if !lock.TryLock() {
		return 0, failure(409, "scan_busy")
	}
	defer lock.Unlock()
	root, closeRoot, err := s.bookStorageRoot(r.Context(), library)
	if err != nil {
		return 0, err
	}
	defer closeRoot()
	rows, err := s.db.Query(r.Context(), `SELECT id,title,authors,path,sha256,extra_metadata,cover_path FROM books WHERE library_id=$1 AND trashed_at IS NULL AND ($2='' OR id=$2) ORDER BY id`, library, only)
	if err != nil {
		return 0, err
	}
	type book struct {
		id, title, path, hash string
		authors               []string
		extra                 object
		cover                 *string
	}
	var books []book
	for rows.Next() {
		var b book
		if err = rows.Scan(&b.id, &b.title, &b.authors, &b.path, &b.hash, &b.extra, &b.cover); err != nil {
			rows.Close()
			return 0, err
		}
		books = append(books, b)
	}
	err = rows.Err()
	rows.Close()
	if err != nil {
		return 0, err
	}
	for _, b := range books {
		m := object{"schema": "wildstring.sidecar.book.v1", "title": b.title, "authors": b.authors, "narrators": []string{}, "tags": []string{}, "locked_fields": []string{}}
		for key := range bookMetadataFields {
			if v, ok := b.extra[key]; ok && key != "title" && key != "authors" {
				m[key] = v
			}
		}
		if v, ok := b.extra["locked_fields"]; ok {
			m["locked_fields"] = v
		}
		if b.path != "" {
			m["ebook"] = object{"format": strings.TrimPrefix(strings.ToLower(filepath.Ext(b.path)), "."), "sha256": b.hash}
		}
		files, err := s.bookAudioFiles(r, b.id)
		if err != nil {
			return 0, err
		}
		if len(files) > 0 {
			var tracks, chapters []object
			for _, f := range files {
				stream, err := root.Open(f.Path)
				if err != nil {
					return 0, err
				}
				hash := sha256.New()
				_, e := io.Copy(hash, stream)
				closeErr := stream.Close()
				if e != nil {
					return 0, e
				}
				if closeErr != nil {
					return 0, closeErr
				}
				tracks = append(tracks, object{"file_index": f.Index, "sha256": hex.EncodeToString(hash.Sum(nil))})
			}
			for _, c := range bookAudioChapters(files) {
				chapter := object{"chapter_index": c.Index, "file_index": c.FileIndex, "title": c.Title, "start_file_ms": c.StartFile, "end_file_ms": c.EndFile, "hidden": c.Hidden}
				if c.Section != nil {
					chapter["section_title"] = *c.Section
				}
				chapters = append(chapters, chapter)
			}
			m["audiobook"] = object{"files": tracks, "chapters": chapters}
		}
		dir := filepath.Join("books", library, b.id, ".wildstring")
		if err = root.MkdirAll(dir, 0700); err != nil {
			return 0, err
		}
		if b.cover != nil {
			data, err := root.ReadFile(*b.cover)
			if err != nil {
				return 0, err
			}
			sum := sha256.Sum256(data)
			if err = root.WriteFile(filepath.Join(dir, "cover.jpg"), data, 0600); err != nil {
				return 0, err
			}
			m["cover_file"] = "cover.jpg"
			m["cover_sha256"] = hex.EncodeToString(sum[:])
		}
		data, err := json.MarshalIndent(m, "", "  ")
		if err != nil {
			return 0, err
		}
		tmp := filepath.Join(dir, ".manifest.tmp")
		if err = root.WriteFile(tmp, data, 0600); err != nil {
			return 0, err
		}
		if err = root.Rename(tmp, filepath.Join(dir, "manifest.json")); err != nil {
			return 0, fmt.Errorf("export book sidecar: %w", err)
		}
	}
	return len(books), nil
}

func (s *server) exportChangedBook(r *http.Request, id string) {
	var library string
	var remote bool
	if err := s.db.QueryRow(r.Context(), `SELECT b.library_id,EXISTS(SELECT 1 FROM drive_book_libraries d WHERE d.library_id=b.library_id) FROM books b WHERE b.id=$1`, id).Scan(&library, &remote); err != nil {
		log.Printf("book sidecar lookup failed: %v", err)
		return
	}
	if remote {
		return
	}
	if _, err := s.writeBookSidecars(r, library, id); err != nil {
		log.Printf("book sidecar export failed: %v", err)
	}
}

func (s *server) restoreBookSidecar(r *http.Request, source *os.Root, library, id, folder string) (bool, error) {
	data, err := readPortableAsset(source, filepath.Join(folder, ".wildstring", "manifest.json"), portableDataLimit)
	if err != nil {
		return false, nil
	}
	var manifest object
	if json.Unmarshal(data, &manifest) != nil || manifest["schema"] != "wildstring.sidecar.book.v1" {
		return false, nil
	}
	var hash string
	if err = s.db.QueryRow(r.Context(), `SELECT sha256 FROM books WHERE id=$1`, id).Scan(&hash); err != nil {
		return false, err
	}
	ebookMatch := false
	if ebook, ok := manifest["ebook"].(map[string]any); ok && hash != "" {
		ebookMatch = ebook["sha256"] == hash
	}
	files, err := s.bookAudioFiles(r, id)
	if err != nil {
		return false, err
	}
	storage, closeStorage, err := s.bookStorageRoot(r.Context(), library)
	if err != nil {
		return false, err
	}
	defer closeStorage()
	audioMatch := false
	indexMap := map[int]int{}
	audio, _ := manifest["audiobook"].(map[string]any)
	incoming, _ := audio["files"].([]any)
	if len(files) > 0 && len(files) == len(incoming) {
		byHash := map[string][]int{}
		for _, f := range files {
			file, e := storage.Open(f.Path)
			if e != nil {
				return false, e
			}
			h := sha256.New()
			_, e = io.Copy(h, file)
			file.Close()
			if e != nil {
				return false, e
			}
			key := hex.EncodeToString(h.Sum(nil))
			byHash[key] = append(byHash[key], f.Index)
		}
		audioMatch = true
		for i, item := range incoming {
			entry, ok := item.(map[string]any)
			if !ok {
				audioMatch = false
				break
			}
			key, _ := entry["sha256"].(string)
			available := byHash[key]
			if len(available) == 0 {
				audioMatch = false
				break
			}
			indexMap[i] = available[0]
			byHash[key] = available[1:]
		}
	}
	if !ebookMatch && !audioMatch {
		return false, nil
	}
	tx, err := s.db.Begin(r.Context())
	if err != nil {
		return false, err
	}
	defer tx.Rollback(r.Context())
	if err := mergeBookSidecar(r.Context(), tx, id, manifest); err != nil {
		return false, err
	}
	if audioMatch {
		if chapters, ok := audio["chapters"].([]any); ok {
			for _, raw := range chapters {
				c, ok := raw.(map[string]any)
				if !ok {
					continue
				}
				idx, ok := c["file_index"].(float64)
				mapped, exists := indexMap[int(idx)]
				if !ok || idx != float64(int(idx)) || !exists {
					continue
				}
				title, ok := c["title"].(string)
				if !ok || strings.TrimSpace(title) == "" || len([]rune(title)) > 4096 || !portableValueSafe(title) {
					continue
				}
				section, _ := c["section_title"].(string)
				hidden, _ := c["hidden"].(bool)
				if !portableValueSafe(section) || len([]rune(section)) > 4096 {
					continue
				}
				start, startOK := c["start_file_ms"].(float64)
				end, endOK := c["end_file_ms"].(float64)
				if !startOK || !endOK {
					continue
				}
				file := &files[mapped]
				if len(file.Parts) > 0 {
					for i := range file.Parts {
						part := &file.Parts[i]
						if float64(part.Start) == start && float64(part.End) == end {
							part.Title = title
							part.Hidden = hidden
							part.Section = nil
							if section != "" {
								value := section
								part.Section = &value
							}
							break
						}
					}
					if _, err = tx.Exec(r.Context(), `UPDATE book_audio_files SET embedded_chapters=$3 WHERE book_id=$1 AND file_index=$2`, id, mapped, file.Parts); err != nil {
						return false, err
					}
				} else if start == 0 && end == float64(file.Duration) {
					if _, err = tx.Exec(r.Context(), `UPDATE book_audio_files SET chapter_title=$3,section_title=NULLIF($4,''),hidden=$5 WHERE book_id=$1 AND file_index=$2`, id, mapped, title, section, hidden); err != nil {
						return false, err
					}
				}
			}
		}
	}
	if manifest["cover_file"] == "cover.jpg" {
		raw, e := readPortableAsset(source, filepath.Join(folder, ".wildstring", "cover.jpg"), 8<<20)
		if e == nil {
			sum := sha256.Sum256(raw)
			if hex.EncodeToString(sum[:]) == manifest["cover_sha256"] {
				if normalized, e := normalizeBookImage(raw, 24_000_000); e == nil {
					name := filepath.Join("books", library, "covers", id+"-sidecar.jpg")
					if e = storage.MkdirAll(filepath.Dir(name), 0700); e != nil {
						return false, e
					}
					if e = storage.WriteFile(name, normalized, 0600); e != nil {
						return false, e
					}
					if _, err = tx.Exec(r.Context(), `UPDATE books SET cover_path=COALESCE(cover_path,$2) WHERE id=$1`, id, name); err != nil {
						return false, err
					}
				}
			}
		}
	}
	if err = tx.Commit(r.Context()); err != nil {
		return false, err
	}
	return true, nil
}

func mergeBookSidecar(ctx context.Context, tx pgx.Tx, id string, manifest object) error {
	var extra object
	var title string
	var authors []string
	if err := tx.QueryRow(ctx, `SELECT title,authors,extra_metadata FROM books WHERE id=$1 FOR UPDATE`, id).Scan(&title, &authors, &extra); err != nil {
		return err
	}
	protected := map[string]bool{}
	if locks, ok := extra["locked_fields"].([]any); ok {
		for _, v := range locks {
			if k, ok := v.(string); ok {
				protected[k] = true
			}
		}
	}
	if overrides, ok := extra["overrides"].(map[string]any); ok {
		for k := range overrides {
			protected[k] = true
		}
	}
	if protected["series_name"] || protected["series_index"] {
		protected["series_name"] = true
		protected["series_index"] = true
	}
	// Keep the embedded date independently of the editable publication year.
	if date, ok := manifest["source_published_date"].(string); ok {
		if _, err := time.Parse(time.DateOnly, date); err == nil {
			extra["source_published_date"] = date
		}
	}
	for key, kind := range bookMetadataFields {
		v, exists := manifest[key]
		if !exists || protected[key] || !portableValueSafe(v) {
			continue
		}
		valid := false
		switch kind {
		case "text", "nullable":
			if v == nil && kind == "nullable" {
				valid = true
			} else if x, ok := v.(string); ok && len([]rune(x)) <= 4096 && (key != "title" || strings.TrimSpace(x) != "") {
				valid = true
			}
		case "list":
			if a, ok := v.([]any); ok && len(a) <= 64 {
				valid = true
				for _, x := range a {
					value, ok := x.(string)
					if !ok || len([]rune(value)) > 4096 {
						valid = false
						break
					}
				}
			}
		case "number", "year":
			if v == nil {
				valid = true
			} else if n, ok := v.(float64); ok && n >= 0 && n <= 9999 && (kind != "year" || n == float64(int(n))) {
				valid = true
			}
		}
		if !valid {
			continue
		}
		if key == "series_name" || key == "series_index" {
			extra["series_origin"] = "sidecar"
		}
		if key == "title" {
			title = v.(string)
		} else if key == "authors" {
			authors = []string{}
			for _, x := range v.([]any) {
				authors = append(authors, x.(string))
			}
		} else {
			extra[key] = v
		}
	}
	if list, ok := manifest["locked_fields"].([]any); ok {
		locks := map[string]bool{}
		for k := range protected {
			locks[k] = true
		}
		for _, v := range list {
			if k, ok := v.(string); ok {
				if _, valid := bookMetadataFields[k]; valid {
					locks[k] = true
				}
			}
		}
		names := make([]string, 0, len(locks))
		for k := range locks {
			names = append(names, k)
		}
		sort.Strings(names)
		extra["locked_fields"] = names
	}
	if _, err := tx.Exec(ctx, `UPDATE books SET title=$2,authors=$3,extra_metadata=$4,metadata_version=metadata_version+1 WHERE id=$1 AND (title,authors,extra_metadata) IS DISTINCT FROM ($2,$3,$4)`, id, title, authors, extra); err != nil {
		return err
	}
	return nil
}
