package main

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"io"
	"io/fs"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
	"sort"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/jackc/pgx/v5"
	"golang.org/x/text/collate"
	"golang.org/x/text/language"
)

var bookDiscDirectory = regexp.MustCompile(`(?i)^(?:disc|disk|cd)(?:[ _-]*[0-9]{1,3}(?:(?:\s*[-–—·:：]\s*|\s+)\S.*)?|\s*[-–—·:：]\s*\S.*)?$`)

func bookAudioSourceGroup(directory string) string {
	for directory != "." && filepath.Dir(directory) != "." && bookDiscDirectory.MatchString(filepath.Base(directory)) {
		directory = filepath.Dir(directory)
	}
	return directory
}

func bookScanGroup(name string, audio bool) string {
	group := filepath.Dir(name)
	if audio {
		return bookAudioSourceGroup(group)
	}
	return group
}

type bookSource struct {
	ID    string `json:"id"`
	Root  string `json:"root"`
	Watch bool   `json:"watch_enabled"`
}

// Book and music library editors use the same numeric source flag.
func (source bookSource) MarshalJSON() ([]byte, error) {
	watch := 0
	if source.Watch {
		watch = 1
	}
	return json.Marshal(object{"id": source.ID, "root": source.Root, "watch_enabled": watch})
}

func bookPathsOverlap(a, b string) bool {
	contains := func(root, p string) bool {
		rel, err := filepath.Rel(root, p)
		return err == nil && rel != ".." && !strings.HasPrefix(rel, ".."+string(filepath.Separator))
	}
	return contains(a, b) || contains(b, a)
}
func (s *server) validateBookSources(r *http.Request, roots, paused []string, exclude string) ([]bookSource, error) {
	if len(roots) > 32 {
		return nil, failure(422, "invalid_request")
	}
	media, err := filepath.EvalSymlinks(s.media.Name())
	if err != nil {
		return nil, err
	}
	media, err = filepath.Abs(media)
	if err != nil {
		return nil, err
	}
	rows, err := s.db.Query(r.Context(), `SELECT root FROM book_sources WHERE library_id<>$1 UNION ALL SELECT root FROM music_sources UNION ALL SELECT managed_root FROM book_libraries WHERE managed_root<>'' UNION ALL SELECT managed_root FROM music_library_storage WHERE managed_root<>'' UNION ALL SELECT recovery->>'old_root' FROM music_migration_jobs WHERE state->>'status'='completed' AND coalesce(recovery->>'old_root','')<>''`, exclude)
	if err != nil {
		return nil, err
	}
	existing := []string{}
	for rows.Next() {
		var root string
		if err = rows.Scan(&root); err != nil {
			rows.Close()
			return nil, err
		}
		existing = append(existing, root)
	}
	err = rows.Err()
	rows.Close()
	if err != nil {
		return nil, err
	}
	pausedSet := map[string]bool{}
	for _, p := range paused {
		pausedSet[p] = true
	}
	sources := []bookSource{}
	for _, raw := range roots {
		if !filepath.IsAbs(raw) {
			return nil, failure(422, "library_source_invalid")
		}
		root, err := filepath.EvalSymlinks(raw)
		if err != nil {
			return nil, failure(422, "library_source_invalid")
		}
		source, err := os.OpenRoot(root)
		if err != nil {
			return nil, failure(422, "library_source_invalid")
		}
		source.Close()
		if bookPathsOverlap(media, root) {
			return nil, failure(422, "library_sources_overlap")
		}
		for _, other := range existing {
			if bookPathsOverlap(other, root) {
				return nil, failure(422, "library_sources_overlap")
			}
		}
		existing = append(existing, root)
		sources = append(sources, bookSource{ID: importID("book-source", root, time.Now().UTC().Format(time.RFC3339Nano)), Root: root, Watch: !pausedSet[raw]})
		delete(pausedSet, raw)
	}
	if len(pausedSet) > 0 {
		return nil, failure(422, "invalid_request")
	}
	return sources, nil
}
func (s *server) bookSources(r *http.Request, id string) ([]bookSource, error) {
	rows, err := s.db.Query(r.Context(), `SELECT id,root,watch_enabled FROM book_sources WHERE library_id=$1 ORDER BY id`, id)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	sources := []bookSource{}
	for rows.Next() {
		var source bookSource
		if err = rows.Scan(&source.ID, &source.Root, &source.Watch); err != nil {
			return nil, err
		}
		sources = append(sources, source)
	}
	return sources, rows.Err()
}

var bookScanLocks sync.Map

func bookAudioExtension(ext string) bool {
	switch ext {
	case ".mp3", ".m4a", ".m4b", ".flac", ".ogg", ".opus", ".wav":
		return true
	}
	return false
}

type bookScanFile struct {
	name  string
	size  int64
	mtime int64
}

func (s *server) scanBookLibrary(w http.ResponseWriter, r *http.Request, u user) error {
	library := r.PathValue("library")
	if strings.HasSuffix(r.URL.Path, "/repair") {
		r = r.Clone(r.Context())
		q := r.URL.Query()
		q.Set("repair", "true")
		r.URL.RawQuery = q.Encode()
	}

	if err := s.requireBookLibraryManager(r, u, library); err != nil {
		return err
	}
	return s.scanBookSources(w, r, library)
}

func (s *server) scanBookSources(w http.ResponseWriter, r *http.Request, library string) error {
	rawLock, _ := bookScanLocks.LoadOrStore(library, &sync.Mutex{})
	lock := rawLock.(*sync.Mutex)
	if !lock.TryLock() {
		return failure(409, "scan_busy")
	}
	defer lock.Unlock()
	sources, err := s.bookSources(r, library)
	if err != nil {
		return err
	}
	var patterns []string
	var externalMode string
	var rules bookRules
	if err = s.db.QueryRow(r.Context(), `SELECT ignore_patterns,external_metadata_mode,book_rules FROM book_libraries WHERE id=$1`, library).Scan(&patterns, &externalMode, &rules); err != nil {
		return err
	}
	scanned, added, updated, paired, failed, restored := 0, 0, 0, 0, 0, 0
	repair := r.URL.Query().Get("repair") == "true"
	affected := map[string]bool{}
	for _, source := range sources {
		if only := r.URL.Query().Get("source_id"); only != "" && only != source.ID {
			continue
		}
		actual, err := filepath.EvalSymlinks(source.Root)
		if err != nil || actual != source.Root || bookPathsOverlap(actual, s.media.Name()) {
			failed++
			continue
		}
		root, err := os.OpenRoot(source.Root)
		if err != nil {
			failed++
			continue
		}
		metadataBooks := map[string]string{}
		groups := map[string][]bookScanFile{}
		ebooks := map[string][]bookScanFile{}
		seenPaths := []string{}
		err = fs.WalkDir(root.FS(), ".", func(name string, entry fs.DirEntry, err error) error {
			if err != nil {
				return err
			}
			if entry.IsDir() {
				if name != "." && strings.HasPrefix(entry.Name(), ".") {
					return fs.SkipDir
				}
				return nil
			}
			if !entry.Type().IsRegular() || strings.HasPrefix(entry.Name(), ".") {
				return nil
			}
			format := strings.TrimPrefix(strings.ToLower(filepath.Ext(name)), ".")
			audio := bookAudioExtension("." + format)
			if !audio && format != "epub" && format != "txt" && format != "pdf" {
				return nil
			}
			if format == "txt" {
				seenPaths = append(seenPaths, name)
			}
			if bookPatternMatches(name, patterns) {
				return nil
			}
			if format == "txt" && (strings.EqualFold(entry.Name(), "desc.txt") || strings.EqualFold(entry.Name(), "reader.txt")) {
				return nil
			}
			info, err := entry.Info()
			if err != nil {
				return err
			}
			group := bookScanGroup(name, audio)
			item := bookScanFile{name, info.Size(), info.ModTime().UnixNano()}
			if !audio {
				ebooks[group] = append(ebooks[group], item)
			} else {
				groups[group] = append(groups[group], item)
			}
			return nil
		})
		if err != nil {
			root.Close()
			failed++
			continue
		}
		if r.URL.Query().Get("book_id") == "" {
			if _, err = s.db.Exec(r.Context(), `DELETE FROM book_skipped_files WHERE source_id=$1 AND NOT(relative_path=ANY($2::text[]))`, source.ID, seenPaths); err != nil {
				root.Close()
				return err
			}
		}
		rootAudio := groups["."]
		if len(rootAudio) > 0 {
			// Older Go scans assigned one book per root file. Keep those
			// existing IDs and checkpoints instead of importing them twice.
			var mapped map[string]string
			if err := s.db.QueryRow(r.Context(), `SELECT coalesce(jsonb_object_agg(f.source_key,g.source_group),'{}')
				FROM book_audio_groups g JOIN book_audio_files f ON f.book_id=g.book_id
				WHERE g.source_id=$1 AND g.source_group LIKE './%'`, source.ID).Scan(&mapped); err != nil {
				root.Close()
				return err
			}
			if len(mapped) > 0 {
				delete(groups, ".")
				for _, file := range rootAudio {
					group := mapped[file.name]
					if group == "" {
						group = "."
					}
					groups[group] = append(groups[group], file)
				}
			}
		}
		keys := make([]string, 0, len(groups))
		for key := range groups {
			keys = append(keys, key)
		}
		sort.Strings(keys)
		for _, group := range keys {
			if only := r.URL.Query().Get("book_id"); only != "" {
				var mapped string
				err := s.db.QueryRow(r.Context(), `SELECT book_id FROM book_audio_groups WHERE library_id=$1 AND source_id=$2 AND source_group=$3`, library, source.ID, group).Scan(&mapped)
				if errors.Is(err, pgx.ErrNoRows) {
					continue
				}
				if err != nil {
					return err
				}
				if mapped != only {
					continue
				}
			}
			files := groups[group]
			collator := collate.New(language.English, collate.Numeric)
			sort.Slice(files, func(i, j int) bool { return collator.CompareString(files[i].name, files[j].name) < 0 })
			scanned += len(files)
			wasAdded, changed, err := s.scanBookAudioGroup(r, library, source, root, group, files)
			if err != nil {
				failed++
				continue
			}
			if wasAdded || changed {
				if wasAdded {
					added++
				} else {
					updated++
				}
				var id string
				if e := s.db.QueryRow(r.Context(), `SELECT book_id FROM book_audio_groups WHERE source_id=$1 AND source_group=$2`, source.ID, group).Scan(&id); e == nil {
					affected[id] = true
					if wasAdded || repair {
						metadataBooks[id] = bookAudioSourceGroup(filepath.Dir(files[0].name))
					}
				}
			}
		}
		ebookKeys := make([]string, 0, len(ebooks))
		for group := range ebooks {
			ebookKeys = append(ebookKeys, group)
		}
		sort.Strings(ebookKeys)
		for _, group := range ebookKeys {
			audioGroup := bookAudioSourceGroup(group)
			hasAudio := len(groups[audioGroup]) > 0 || audioGroup == "." && len(rootAudio) > 0
			candidates := []bookScanFile{}
			for _, file := range ebooks[group] {
				if preview := skippedBookText(root, file, hasAudio); preview != "" {
					var tracked bool
					if err := s.db.QueryRow(r.Context(), `SELECT EXISTS(SELECT 1 FROM book_ebook_sources WHERE source_id=$1 AND source_path=$2)`, source.ID, file.name).Scan(&tracked); err != nil {
						root.Close()
						return err
					}
					if !tracked {
						if r.URL.Query().Get("book_id") == "" {
							scanned++
							if err := queueShortBookText(r.Context(), s.db, library, source, audioGroup, file, preview, false); err != nil {
								failed++
							}
						}
						continue
					}
				}
				candidates = append(candidates, file)
			}
			for _, file := range candidates {
				if only := r.URL.Query().Get("book_id"); only != "" {
					var mapped string
					err := s.db.QueryRow(r.Context(), `SELECT book_id FROM book_ebook_sources WHERE source_id=$1 AND source_path=$2`, source.ID, file.name).Scan(&mapped)
					if errors.Is(err, pgx.ErrNoRows) {
						continue
					}
					if err != nil {
						return err
					}
					if mapped != only {
						continue
					}
				}
				scanned++
				wasAdded, wasPaired, err := s.scanBookEbook(r, library, source, root, group, file, len(candidates) == 1, false, "")
				if err != nil {
					failed++
					continue
				}
				if wasAdded || wasPaired || repair {
					if wasAdded {
						added++
					}
					var id string
					if e := s.db.QueryRow(r.Context(), `SELECT book_id FROM book_ebook_sources WHERE source_id=$1 AND source_path=$2`, source.ID, file.name).Scan(&id); e == nil {
						if repair && !wasAdded && !wasPaired && !affected[id] {
							updated++
						}
						affected[id] = true
						if wasAdded || repair {
							if _, seen := metadataBooks[id]; !seen {
								metadataBooks[id] = group
							}
						}
					}
				}
				if wasPaired {
					paired++
				}
			}
		}
		numbers := numberedBookSeries(append(keys, ebookKeys...))
		for id, folder := range metadataBooks {
			if number, ok := numbers[folder]; ok && !repair {
				name := filepath.Base(filepath.Dir(folder))
				series, _ := ruleSeries(name, number, folder, rules)
				origin := "scan"
				if series != name {
					origin = "rule"
				}
				if _, err := s.db.Exec(r.Context(), `UPDATE books SET extra_metadata=extra_metadata||$2::jsonb WHERE id=$1 AND NOT (extra_metadata ? 'series_name')`, id, object{"series_name": series, "series_index": number, "series_origin": origin}); err != nil {
					root.Close()
					return err
				}
			}
			fields := readBookFolderMetadata(root, folder, externalMode == "sanitized", patterns)
			if err := s.importBookFolderMetadata(r, id, fields); err != nil {
				failed++
			}
			ok, e := s.restoreBookSidecar(r, root, library, id, folder)
			if e != nil {
				failed++
			} else if ok {
				restored++
			}
		}
		root.Close()
	}
	status := "completed"
	if failed > 0 {
		status = "completed_with_errors"
	}
	id := importID("book-scan", library, time.Now().UTC().Format(time.RFC3339Nano))
	ids := make([]string, 0, len(affected))
	for book := range affected {
		ids = append(ids, book)
	}
	sort.Strings(ids)
	result := object{"id": id, "status": status, "affected_book_ids": ids, "scanned_files": scanned, "added_books": added, "updated_books": updated, "paired_books": paired, "sidecars_applied": restored, "errors": failed, "error_message": nil}
	if failed > 0 {
		result["error_message"] = "book_scan_item_failed"
	}
	_, err = s.db.Exec(r.Context(), `INSERT INTO book_scan_jobs(id,library_id,state) VALUES($1,$2,$3)`, id, library, result)
	if err != nil {
		return err
	}
	writeJSON(w, 200, result)
	return nil
}
func (s *server) bookScans(w http.ResponseWriter, r *http.Request, u user) error {
	id := r.PathValue("library")
	if err := s.requireBookLibraryManager(r, u, id); err != nil {
		return err
	}
	rows, err := s.db.Query(r.Context(), `SELECT state FROM book_scan_jobs WHERE library_id=$1 ORDER BY started_at DESC`, id)
	if err != nil {
		return err
	}
	defer rows.Close()
	items := []object{}
	for rows.Next() {
		var value object
		if err = rows.Scan(&value); err != nil {
			return err
		}
		items = append(items, value)
	}
	if rows.Err() != nil {
		return rows.Err()
	}
	writeJSON(w, 200, object{"items": items})
	return nil
}

type bookAudioCopy struct {
	path, title, codec, sha string
	album, author, narrator string
	duration, sizeBytes     int64
	parts                   []bookAudioPart
}

func (s *server) copyBookAudio(r *http.Request, root *os.Root, library, id string, item bookScanFile) (bookAudioCopy, error) {
	var out bookAudioCopy
	storage, closeStorage, err := s.bookStorageRoot(r.Context(), library)
	if err != nil {
		return out, err
	}
	defer closeStorage()
	in, err := root.Open(item.name)
	if err != nil {
		return out, err
	}
	defer in.Close()
	dir := "books/" + library + "/" + id
	if err = storage.MkdirAll(dir, 0700); err != nil {
		return out, err
	}
	var mode string
	if err = s.db.QueryRow(r.Context(), `SELECT storage_mode FROM book_libraries WHERE id=$1`, library).Scan(&mode); err != nil {
		return out, err
	}
	var size int64
	var temp string
	probe := in
	hash := sha256.New()
	if mode == "hardlink" {
		size, err = io.Copy(hash, in)
	} else {
		temp = dir + "/" + newID(".audio-")
		probe, err = storage.OpenFile(temp, os.O_CREATE|os.O_EXCL|os.O_RDWR, 0600)
		if err != nil {
			return out, err
		}
		defer storage.Remove(temp)
		size, err = copyIndependent(probe, in, hash)
	}
	if err == nil {
		out, err = probeBookAudio(r.Context(), item.name, probe)
	}
	if probe != in {
		err = errors.Join(err, probe.Sync(), probe.Close())
	}
	if err != nil {
		return out, err
	}
	info, err := in.Stat()
	if err != nil {
		return out, err
	}
	if size != item.size || info.Size() != item.size || info.ModTime().UnixNano() != item.mtime {
		return out, errors.New("source changed during copy")
	}
	digest := hex.EncodeToString(hash.Sum(nil))
	final := dir + "/" + importID(item.name) + "-" + digest + strings.ToLower(filepath.Ext(item.name))
	if mode == "hardlink" {
		if err = linkBookFile(root, item.name, storage, final, in); err != nil {
			return out, err
		}
	} else if err = storage.Rename(temp, final); err != nil {
		return out, err
	}
	out.path, out.sha, out.sizeBytes = final, digest, size
	return out, nil
}

func probeBookAudio(ctx context.Context, name string, in *os.File) (bookAudioCopy, error) {
	var out bookAudioCopy
	if _, err := in.Seek(0, io.SeekStart); err != nil {
		return out, err
	}
	ctx, cancel := context.WithTimeout(ctx, 30*time.Second)
	defer cancel()
	cmd := exec.CommandContext(ctx, "ffprobe", "-v", "error", "-show_format", "-show_streams", "-show_chapters", "-of", "json", "/dev/fd/3")
	cmd.ExtraFiles = []*os.File{in}
	data, err := cmd.Output()
	if err != nil {
		return out, err
	}
	var probe probeResult
	if json.Unmarshal(data, &probe) != nil {
		return out, errors.New("invalid audio probe")
	}
	seconds, err := strconv.ParseFloat(probe.Format.Duration, 64)
	if err != nil || seconds <= 0 || seconds > 86400 {
		return out, errors.New("invalid audio duration")
	}
	codec := ""
	for _, stream := range probe.Streams {
		if stream.Type == "audio" {
			codec = stream.Codec
			break
		}
	}
	if codec == "" {
		return out, errors.New("missing audio stream")
	}
	tags := readMusicAudioTags(in, strings.TrimPrefix(strings.ToLower(filepath.Ext(name)), "."), probe.Format.Tags)
	title := tags.first("title")
	if title == "" {
		title = strings.TrimSuffix(filepath.Base(name), filepath.Ext(name))
	}
	duration := int64(seconds * 1000)
	parts := parseBookAudioParts(data, duration, title)
	return bookAudioCopy{title: title, codec: codec, album: tags.first("album"), author: tags.first("author"),
		narrator: tags.first("narrator"), duration: duration, parts: parts}, nil
}
func parseBookAudioParts(data []byte, duration int64, fallback string) []bookAudioPart {
	var embedded struct {
		Chapters []struct {
			Start string            `json:"start_time"`
			Tags  map[string]string `json:"tags"`
		} `json:"chapters"`
	}
	if json.Unmarshal(data, &embedded) != nil || len(embedded.Chapters) == 0 {
		return nil
	}
	byStart := map[int64]string{}
	for _, chapter := range embedded.Chapters {
		value, err := strconv.ParseFloat(chapter.Start, 64)
		if err != nil {
			continue
		}
		start := int64(value * 1000)
		if start < 0 || start >= duration {
			continue
		}
		name := strings.TrimSpace(chapter.Tags["title"])
		if name == "" {
			name = fallback
		}
		byStart[start] = name
	}
	if len(byStart) == 0 {
		return nil
	}
	if _, ok := byStart[0]; !ok {
		byStart[0] = fallback
	}
	starts := make([]int64, 0, len(byStart))
	for start := range byStart {
		starts = append(starts, start)
	}
	sort.Slice(starts, func(i, j int) bool { return starts[i] < starts[j] })
	parts := make([]bookAudioPart, 0, len(starts))
	for i, start := range starts {
		end := duration
		if i+1 < len(starts) {
			end = starts[i+1]
		}
		parts = append(parts, bookAudioPart{Title: byStart[start], Start: start, End: end})
	}
	return parts
}
func (s *server) scanBookEbook(r *http.Request, library string, source bookSource, root *os.Root, group string, item bookScanFile, unique, force bool, target string) (bool, bool, error) {
	storage, closeStorage, err := s.bookStorageRoot(r.Context(), library)
	if err != nil {
		return false, false, err
	}
	defer closeStorage()
	var existingID string
	var size, mtime int64
	err = s.db.QueryRow(r.Context(), `SELECT book_id,source_size,source_mtime_ns FROM book_ebook_sources WHERE source_id=$1 AND source_path=$2`, source.ID, item.name).Scan(&existingID, &size, &mtime)
	if err == nil {
		if size != item.size || mtime != item.mtime {
			if item.size > 256<<20 {
				return false, false, errors.New("ebook source changed; repair required")
			}
			file, e := root.Open(item.name)
			if e != nil {
				return false, false, e
			}
			h := sha256.New()
			_, e = io.Copy(h, io.LimitReader(file, 256<<20+1))
			info, statErr := file.Stat()
			file.Close()
			if e != nil {
				return false, false, e
			}
			if statErr != nil {
				return false, false, statErr
			}
			var expected string
			if e = s.db.QueryRow(r.Context(), `SELECT sha256 FROM books WHERE id=$1`, existingID).Scan(&expected); e != nil {
				return false, false, e
			}
			if info.Size() != item.size || info.ModTime().UnixNano() != item.mtime || hex.EncodeToString(h.Sum(nil)) != expected {
				return false, false, errors.New("ebook source changed; repair required")
			}
			if _, e = s.db.Exec(r.Context(), `UPDATE book_ebook_sources SET source_size=$3,source_mtime_ns=$4 WHERE source_id=$1 AND source_path=$2`, source.ID, item.name, item.size, item.mtime); e != nil {
				return false, false, e
			}
		}
		if r.URL.Query().Get("repair") == "true" {
			if err = s.repairBookContent(r, root, item.name, existingID); err != nil {
				return false, false, err
			}
		}
		cover, err := s.importBookCover(r, root, library, group)
		if err != nil {
			return false, false, err
		}
		if cover != "" {
			if _, err = s.db.Exec(r.Context(), `UPDATE books SET cover_path=$2 WHERE id=$1 AND cover_path IS NULL`, existingID, cover); err != nil {
				return false, false, err
			}
		}
		return false, false, nil
	}
	if !errors.Is(err, pgx.ErrNoRows) {
		return false, false, err
	}
	if item.size > 256<<20 {
		return false, false, errors.New("ebook too large")
	}
	in, err := root.Open(item.name)
	if err != nil {
		return false, false, err
	}
	defer in.Close()
	var mode string
	if err = s.db.QueryRow(r.Context(), `SELECT storage_mode FROM book_libraries WHERE id=$1`, library).Scan(&mode); err != nil {
		return false, false, err
	}
	// Read the snapshot once so parsing, hashing and publication use the same bytes.
	input := in
	var snapshot string
	if mode != "hardlink" {
		dir := "books/" + library
		if err = storage.MkdirAll(dir, 0700); err != nil {
			return false, false, err
		}
		temp := dir + "/" + newID(".ebook-")
		file, err := storage.OpenFile(temp, os.O_CREATE|os.O_EXCL|os.O_RDWR, 0600)
		if err != nil {
			return false, false, err
		}
		defer storage.Remove(temp)
		cloned, err := cloneFile(file, in)
		if cloned {
			input, snapshot = file, temp
		} else if err = errors.Join(err, file.Close()); err != nil {
			return false, false, err
		}
	}
	data, err := io.ReadAll(io.LimitReader(input, 256<<20+1))
	if snapshot != "" {
		err = errors.Join(err, input.Close())
	}
	if err != nil {
		return false, false, err
	}
	after, err := in.Stat()
	if err != nil {
		return false, false, err
	}
	if int64(len(data)) != item.size || after.Size() != item.size || after.ModTime().UnixNano() != item.mtime {
		return false, false, errors.New("source changed during copy")
	}
	extension := strings.ToLower(filepath.Ext(item.name))
	var title string
	authors := []string{}
	var chapters []bookChapter
	assets := map[string][]byte{}
	if extension == ".epub" {
		title, authors, chapters, assets, err = parseBookEPUBFull(data)
	} else if extension == ".pdf" {
		chapters, err = parseBookPDF(r.Context(), data)
	} else {
		chapters, err = parseBookTXT(data)

	}
	if err != nil {
		return false, false, err
	}
	if title == "" {
		title = strings.TrimSuffix(filepath.Base(item.name), filepath.Ext(item.name))
	}
	bookID := importID("book-ebook", library, source.ID, item.name)
	paired := false
	if target != "" {
		var targetLibrary, path string
		if err = s.db.QueryRow(r.Context(), `SELECT library_id,path FROM books WHERE id=$1 AND trashed_at IS NULL`, target).Scan(&targetLibrary, &path); err != nil {
			return false, false, err
		}
		if targetLibrary != library {
			return false, false, failure(404, "book_not_found")
		}
		if path != "" {
			return false, false, failure(409, "book_ebook_already_attached")
		}
		bookID = target
		paired = true
	}
	if unique && !force && !paired {
		var auto bool
		if err = s.db.QueryRow(r.Context(), `SELECT auto_pair FROM book_libraries WHERE id=$1`, library).Scan(&auto); err != nil {
			return false, false, err
		}
		if auto {
			var target, path string
			err = s.db.QueryRow(r.Context(), `SELECT g.book_id,b.path FROM book_audio_groups g JOIN books b ON b.id=g.book_id WHERE g.library_id=$1 AND g.source_id=$2 AND g.source_group=$3`, library, source.ID, group).Scan(&target, &path)
			if err == nil && path == "" {
				bookID = target
				paired = true
			} else if err != nil && !errors.Is(err, pgx.ErrNoRows) {
				return false, false, err
			}
		}
	}
	digest := sha256.Sum256(data)
	managed := "books/" + library + "/" + bookID + "/" + importID("ebook-file", source.ID, item.name, hex.EncodeToString(digest[:])) + extension
	if err = storage.MkdirAll(filepath.Dir(managed), 0700); err != nil {
		return false, false, err
	}
	if mode == "hardlink" {
		if err = linkBookFile(root, item.name, storage, managed, in); err != nil {
			return false, false, err
		}
	} else if snapshot != "" {
		// Publish the private clone without replacing an existing destination.
		if err = storage.Link(snapshot, managed); err != nil {
			return false, false, err
		}
	} else {
		out, err := storage.OpenFile(managed, os.O_CREATE|os.O_WRONLY|os.O_EXCL, 0600)
		if err != nil {
			return false, false, err
		}
		_, writeErr := out.Write(data)
		closeErr := out.Close()
		if err = errors.Join(writeErr, closeErr); err != nil {
			_ = storage.Remove(managed)
			return false, false, err
		}
	}
	total := 0
	for _, chapter := range chapters {
		for _, block := range chapter.Blocks {
			total += block.CharLen
		}
	}
	tx, err := s.db.Begin(r.Context())
	if err != nil {
		_ = storage.Remove(managed)
		return false, false, err
	}
	defer tx.Rollback(r.Context())
	if paired {
		_, err = tx.Exec(r.Context(), `UPDATE books SET path=$2,ebook_bytes=$6,sha256=$3,chapters=$4,total_chars=$5,
 reader_revision=CASE WHEN sha256<>$3 OR chapters<>$4 THEN gen_random_uuid()::text ELSE reader_revision END,metadata_version=metadata_version+1 WHERE id=$1`, bookID, managed, hex.EncodeToString(digest[:]), chapters, total, len(data))
	} else {
		_, err = tx.Exec(r.Context(), `INSERT INTO books(id,library_id,title,authors,path,sha256,chapters,total_chars,ebook_bytes) VALUES($1,$2,$3,$4,$5,$6,$7,$8,$9)`, bookID, library, title, authors, managed, hex.EncodeToString(digest[:]), chapters, total, len(data))
	}
	if err == nil {
		var cover string
		cover, err = s.importBookCover(r, root, library, group, title)
		if err == nil && cover != "" {
			_, err = tx.Exec(r.Context(), `UPDATE books SET cover_path=COALESCE(cover_path,$2) WHERE id=$1`, bookID, cover)
		}
	}
	if err == nil {
		err = storeBookAssets(r.Context(), tx, bookID, assets)
	}
	if err == nil {
		err = applyScannedBookRules(r.Context(), tx, library, bookID, group, paired)
	}
	if err == nil {
		_, err = tx.Exec(r.Context(), `INSERT INTO book_ebook_sources(source_id,source_path,source_size,source_mtime_ns,book_id) VALUES($1,$2,$3,$4,$5)`, source.ID, item.name, item.size, item.mtime, bookID)
	}
	if err == nil && !force {
		_, err = tx.Exec(r.Context(), `DELETE FROM book_skipped_files WHERE source_id=$1 AND relative_path=$2`, source.ID, item.name)
	}
	if err == nil {
		err = tx.Commit(r.Context())
	}
	if err != nil {
		_ = storage.Remove(managed)
		return false, false, err
	}
	return !paired, paired, nil
}
