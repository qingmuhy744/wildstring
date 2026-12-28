package main

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"time"

	"github.com/jackc/pgx/v5"
	"golang.org/x/text/collate"
	"golang.org/x/text/language"
)

func (s *server) enrichDriveBookLibrary(r *http.Request, u user, item object) error {
	var account, folder, scope, status string
	var quota int
	var synced *time.Time
	var lastError *string
	err := s.db.QueryRow(r.Context(), `SELECT d.account_id,d.root_folder_name,d.cache_max_mb,d.last_synced_at,a.scope_mode,a.status,a.last_error FROM drive_book_libraries d JOIN drive_accounts a ON a.id=d.account_id WHERE d.library_id=$1`, item["id"]).Scan(&account, &folder, &quota, &synced, &scope, &status, &lastError)
	if errors.Is(err, pgx.ErrNoRows) {
		return nil
	}
	if err != nil {
		return err
	}
	used, err := s.driveCacheUsed(r, "books", item["id"].(string))
	if err != nil {
		return err
	}
	item["storage_backend"] = "gdrive"
	item["ebook_upload_enabled"] = u.Profile == "owner" && scope == "drive_file" && status == "connected"
	if u.Profile == "owner" {
		item["remote"] = object{"collection": "books", "library_id": item["id"], "account_id": account, "root_folder_name": folder, "cache_max_mb": quota, "cache_used_bytes": used, "last_synced_at": synced, "scope_mode": scope, "account_status": status, "last_error": lastError}
	}
	return nil
}

// Remove only server cache entries for this carrier. A full scan can re-index
// the untouched Drive original even when no provider change has been recorded.
func (s *server) evictDriveBook(r *http.Request, library, book, kind string) error {
	driveCacheMu.Lock()
	defer driveCacheMu.Unlock()
	rows, err := s.db.Query(r.Context(), `WITH reset AS (
 UPDATE drive_book_libraries SET changes_cursor=NULL WHERE library_id=$1)
 DELETE FROM drive_media_cache c USING drive_book_items i
 WHERE c.collection='books' AND c.library_id=$1 AND i.library_id=$1 AND i.book_id=$2 AND ($3='' OR i.kind=$3)
 AND split_part(c.remote_file_id,':',1)=i.remote_file_id RETURNING c.path`, library, book, kind)
	if err != nil {
		return err
	}
	defer rows.Close()
	for rows.Next() {
		var name string
		if err := rows.Scan(&name); err != nil {
			return err
		}
		if err := s.media.Remove(name); err != nil && !os.IsNotExist(err) {
			return err
		}
	}
	return rows.Err()
}

func (d *driveService) syncDriveBooks(w http.ResponseWriter, r *http.Request, library string) error {
	driveSyncMutex.Lock()
	defer driveSyncMutex.Unlock()
	var accountID, rootID string
	var cursor *string
	var previous driveTree
	var mode string
	err := d.s.db.QueryRow(r.Context(), `SELECT d.account_id,d.root_folder_id,d.changes_cursor,d.file_tree,l.mode FROM drive_book_libraries d JOIN book_libraries l ON l.id=d.library_id WHERE d.library_id=$1`, library).Scan(&accountID, &rootID, &cursor, &previous, &mode)
	if mode == "collaboration" {
		return failure(409, "review_required")
	}
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(404, "remote_storage_library_not_found")
	}
	if err != nil {
		return err
	}
	account, err := d.account(r, accountID)
	if err != nil {
		return err
	}
	nextCursor, tree, unchanged, err := d.reconcileDriveTree(r, account, rootID, cursor, previous)
	if err != nil {
		return err
	}
	if unchanged {
		_, err = d.s.db.Exec(r.Context(), `UPDATE drive_book_libraries SET changes_cursor=$2,last_synced_at=now() WHERE library_id=$1`, library, nextCursor)
		if err != nil {
			return err
		}
		writeJSON(w, 200, object{"status": "completed", "counts": object{"visited": 0, "added": 0, "updated": 0, "paired": 0, "errors": 0}})
		return nil
	}
	groups := map[string][]driveFile{}
	all := []string{}
	for _, file := range tree {
		ext := strings.ToLower(filepath.Ext(file.Name))
		if ext != ".epub" && ext != ".txt" && ext != ".pdf" && !bookAudioExtension(ext) {
			continue
		}
		for _, parent := range file.Parents {
			if parent == rootID || tree[parent].MIME == driveFolderMIME {
				groups[parent] = append(groups[parent], file)
				all = append(all, file.ID)
				break
			}
		}
	}
	keys := make([]string, 0, len(groups))
	for key := range groups {
		keys = append(keys, key)
	}
	sort.Strings(keys)
	added, paired, failed, updated := 0, 0, 0, 0
	for _, folderID := range keys {
		files := groups[folderID]
		audio := []driveFile{}
		ebooks := []driveFile{}
		for _, file := range files {
			if bookAudioExtension(strings.ToLower(filepath.Ext(file.Name))) {
				audio = append(audio, file)
			} else {
				ebooks = append(ebooks, file)
			}
		}
		if len(audio) > 0 {
			wasAdded, changed, err := d.syncDriveBookAudio(r, account, library, folderID, tree[folderID].Name, audio, nil)
			if err != nil {
				failed++
			} else if wasAdded {
				added++
			} else if changed {
				updated++
			}
		}
		for _, file := range ebooks {
			wasAdded, wasPaired, wasUpdated, err := d.syncDriveBookEbook(r, account, library, folderID, file, folderID != rootID && len(ebooks) == 1)
			if err != nil {
				failed++
				continue
			}
			if wasAdded {
				added++
			}
			if wasPaired {
				paired++
			}
			if wasUpdated {
				updated++
			}
		}
	}
	if _, err = d.s.db.Exec(r.Context(), `UPDATE drive_book_items SET available=(remote_file_id=ANY($2::text[])) WHERE library_id=$1`, library, all); err != nil {
		return err
	}
	if failed > 0 {
		nextCursor = ""
	}
	if _, err = d.s.db.Exec(r.Context(), `UPDATE drive_book_libraries SET last_synced_at=now(),changes_cursor=NULLIF($2,''),file_tree=$3 WHERE library_id=$1`, library, nextCursor, tree); err != nil {
		return err
	}
	status := "completed"
	if failed > 0 {
		status = "completed_with_errors"
	}
	writeJSON(w, 200, object{"status": status, "counts": object{"visited": len(all), "added": added, "updated": updated, "paired": paired, "errors": failed}})
	return nil
}
func (d *driveService) downloadDriveBook(r *http.Request, a driveAccount, id string, limit int64) ([]byte, error) {
	response, err := d.driveMedia(r, a, id, "")
	if err != nil {
		return nil, err
	}
	defer response.Body.Close()
	if response.StatusCode != 200 {
		return nil, driveHTTPError(response.StatusCode)
	}
	data, err := io.ReadAll(io.LimitReader(response.Body, limit+1))
	if err != nil {
		return nil, err
	}
	if int64(len(data)) > limit {
		return nil, failure(422, "remote_storage_file_too_large")
	}
	return data, nil
}
func (d *driveService) syncDriveBookAudio(r *http.Request, a driveAccount, library, folderID, folderName string, files []driveFile, uploaded map[string]bookAudioCopy) (bool, bool, error) {
	collator := collate.New(language.English, collate.Numeric)
	sort.Slice(files, func(i, j int) bool {
		if cmp := collator.CompareString(files[i].Name, files[j].Name); cmp != 0 {
			return cmp < 0
		}
		return files[i].ID < files[j].ID
	})
	ctx := r.Context()
	id := importID("drive-book-audio", library, folderID)
	var mapped string
	err := d.s.db.QueryRow(ctx, `SELECT book_id FROM drive_book_groups WHERE library_id=$1 AND folder_id=$2`, library, folderID).Scan(&mapped)
	if err == nil {
		id = mapped
	} else if !errors.Is(err, pgx.ErrNoRows) {
		return false, false, err
	}
	rows, err := d.s.db.Query(ctx, `SELECT f.source_key,f.source_size,f.managed_path,f.relative_name,f.chapter_title,f.codec,f.duration_ms,f.file_size,
	 f.start_book_ms,f.section_title,f.hidden,f.embedded_chapters,f.source_sha256,coalesce(i.remote_version,'')
	 FROM book_audio_files f LEFT JOIN drive_book_items i ON i.library_id=$1 AND i.book_id=f.book_id AND i.remote_file_id=f.source_key
	 WHERE f.book_id=$2 ORDER BY f.file_index`, library, id)
	if err != nil {
		return false, false, err
	}
	old := []audioStored{}
	prior := map[string]audioStored{}
	versions := map[string]string{}
	for rows.Next() {
		var file audioStored
		var version string
		if err = rows.Scan(&file.source.name, &file.source.size, &file.path, &file.name, &file.title, &file.codec, &file.duration, &file.size, &file.start, &file.section, &file.hidden, &file.parts, &file.sha, &version); err != nil {
			rows.Close()
			return false, false, err
		}
		old = append(old, file)
		prior[file.source.name], versions[file.source.name] = file, version
	}
	err = rows.Err()
	rows.Close()
	if err != nil {
		return false, false, err
	}
	plan := make([]audioStored, 0, len(files))
	updates := map[string]bool{}
	var start int64
	changed := len(old) != len(files)
	for i, file := range files {
		version := file.Version
		if version == "" {
			version = file.Size
		}
		entry, exists := prior[file.ID]
		if !exists || version != versions[file.ID] {
			copy, ok := uploaded[file.ID]
			if !ok {
				copy, err = d.probeDriveBookAudio(r, a, file)
				if err != nil {
					return false, false, err
				}
			}
			entry.path = "gdrive/" + file.ID + strings.ToLower(filepath.Ext(file.Name))
			entry.codec, entry.duration, entry.size, entry.parts = copy.codec, copy.duration, copy.sizeBytes, copy.parts
			if !exists {
				entry.title = copy.title
				if i == 0 && copy.album != "" {
					folderName = copy.album
				}
			}
			entry.sha = copy.sha
			entry.source = bookScanFile{name: file.ID, size: copy.sizeBytes}
			versions[file.ID] = version
			updates[file.ID], changed = exists, true
		}
		if i >= len(old) || old[i].source.name != file.ID || entry.name != file.Name {
			changed = true
		}
		entry.name, entry.start = file.Name, start
		plan = append(plan, entry)
		start += entry.duration
	}
	if !changed {
		return false, false, nil
	}
	tx, err := d.s.db.Begin(ctx)
	if err != nil {
		return false, false, err
	}
	defer tx.Rollback(ctx)
	title := folderName
	if title == "" {
		title = strings.TrimSuffix(files[0].Name, filepath.Ext(files[0].Name))
	}
	if _, err = tx.Exec(ctx, `INSERT INTO books(id,library_id,title,authors,path,sha256,chapters,total_chars) VALUES($1,$2,$3,'[]','','','[]',0) ON CONFLICT DO NOTHING`, id, library, title); err != nil {
		return false, false, err
	}
	if _, err = tx.Exec(ctx, `INSERT INTO drive_book_groups(library_id,folder_id,book_id) VALUES($1,$2,$3) ON CONFLICT DO NOTHING`, library, folderID, id); err != nil {
		return false, false, err
	}
	if err = remapBookAudio(r, tx, id, old, plan, updates); err != nil {
		return false, false, err
	}
	if _, err = tx.Exec(ctx, "DELETE FROM book_audio_files WHERE book_id=$1", id); err != nil {
		return false, false, err
	}
	if _, err = tx.Exec(ctx, "UPDATE drive_book_items SET file_index=NULL,available=false WHERE library_id=$1 AND book_id=$2 AND kind='audio'", library, id); err != nil {
		return false, false, err
	}
	for i, file := range plan {
		if file.parts == nil {
			file.parts = []bookAudioPart{}
		}
		if _, err = tx.Exec(ctx, `INSERT INTO book_audio_files(book_id,file_index,source_key,source_size,source_mtime_ns,managed_path,relative_name,duration_ms,codec,file_size,start_book_ms,chapter_title,section_title,hidden,embedded_chapters,source_sha256)
		 VALUES($1,$2,$3,$4,0,$5,$6,$7,$8,$9,$10,$11,$12,$13,$14,$15)`, id, i, file.source.name, file.source.size, file.path, file.name, file.duration, file.codec, file.size, file.start, file.title, file.section, file.hidden, file.parts, file.sha); err != nil {
			return false, false, err
		}
		if _, err = tx.Exec(ctx, `INSERT INTO drive_book_items(library_id,remote_file_id,remote_version,book_id,kind,file_index,file_size) VALUES($1,$2,$3,$4,'audio',$5,$6)
		 ON CONFLICT(library_id,remote_file_id) DO UPDATE SET remote_version=excluded.remote_version,book_id=excluded.book_id,file_index=excluded.file_index,file_size=excluded.file_size,available=true`, library, file.source.name, versions[file.source.name], id, i, file.size); err != nil {
			return false, false, err
		}
	}
	if _, err = tx.Exec(ctx, "UPDATE books SET metadata_version=metadata_version+1 WHERE id=$1", id); err != nil {
		return false, false, err
	}
	return len(old) == 0, true, tx.Commit(ctx)
}

func (d *driveService) probeDriveBookAudio(r *http.Request, a driveAccount, file driveFile) (bookAudioCopy, error) {
	response, err := d.driveMedia(r, a, file.ID, "")
	if err != nil {
		return bookAudioCopy{}, err
	}
	defer response.Body.Close()
	if response.StatusCode != http.StatusOK {
		return bookAudioCopy{}, driveHTTPError(response.StatusCode)
	}
	audio, temp, err := d.stageDriveAudio(r.Context(), file.Name, response.Body)
	if err != nil {
		return bookAudioCopy{}, err
	}
	temp.Close()
	return audio, nil
}

// Only one track is staged at a time. An upload reuses the open descriptor after probing.
func (d *driveService) stageDriveAudio(ctx context.Context, name string, source io.Reader) (bookAudioCopy, *os.File, error) {
	out, err := os.CreateTemp(d.s.media.Name(), ".drive-audio-*")
	if err != nil {
		return bookAudioCopy{}, nil, err
	}
	defer os.Remove(out.Name())
	hash := sha256.New()
	copied, err := io.Copy(io.MultiWriter(out, hash), io.LimitReader(source, 1<<30+1))
	if err != nil {
		out.Close()
		return bookAudioCopy{}, nil, err
	}
	if copied > 1<<30 {
		out.Close()
		return bookAudioCopy{}, nil, failure(422, "remote_storage_file_too_large")
	}
	audio, err := probeBookAudio(ctx, out.Name(), name, out)
	if err != nil {
		out.Close()
		return bookAudioCopy{}, nil, failure(422, "audiobook_invalid")
	}
	audio.sha = hex.EncodeToString(hash.Sum(nil))
	audio.sizeBytes = copied
	return audio, out, nil
}

func (d *driveService) syncDriveBookEbook(r *http.Request, a driveAccount, library, folderID string, file driveFile, unique bool) (bool, bool, bool, error) {
	var id, oldVersion string
	err := d.s.db.QueryRow(r.Context(), `SELECT book_id,remote_version FROM drive_book_items WHERE library_id=$1 AND remote_file_id=$2`, library, file.ID).Scan(&id, &oldVersion)
	version := file.Version
	if version == "" {
		version = file.Size
	}
	existing := err == nil
	if existing && oldVersion == version {
		return false, false, false, nil
	}
	if err != nil && !errors.Is(err, pgx.ErrNoRows) {
		return false, false, false, err
	}
	data, err := d.downloadDriveBook(r, a, file.ID, 256<<20)
	if err != nil {
		return false, false, false, err
	}
	ext := strings.ToLower(filepath.Ext(file.Name))
	var title string
	authors := []string{}
	var chapters []bookChapter
	assets := map[string][]byte{}
	if ext == ".epub" {
		title, authors, chapters, assets, err = parseBookEPUBFull(data)
	} else if ext == ".pdf" {
		chapters, err = parseBookPDF(r.Context(), data)
	} else {
		chapters, err = parseBookTXT(data)
	}
	if err != nil {
		return false, false, false, err
	}
	if title == "" {
		title = strings.TrimSuffix(file.Name, filepath.Ext(file.Name))
	}
	if !existing {
		id = importID("drive-book-ebook", library, file.ID)
	}
	paired := false
	var auto bool
	if err = d.s.db.QueryRow(r.Context(), `SELECT auto_pair FROM book_libraries WHERE id=$1`, library).Scan(&auto); err != nil {
		return false, false, false, err
	}
	if !existing && auto && unique {
		var target, path string
		err = d.s.db.QueryRow(r.Context(), `SELECT g.book_id,b.path FROM drive_book_groups g JOIN books b ON b.id=g.book_id WHERE g.library_id=$1 AND g.folder_id=$2`, library, folderID).Scan(&target, &path)
		if err == nil && path == "" {
			id = target
			paired = true
		} else if err != nil && !errors.Is(err, pgx.ErrNoRows) {
			return false, false, false, err
		}
	}
	digest := sha256.Sum256(data)
	filename := "gdrive/" + file.ID + ext
	total := 0
	for _, chapter := range chapters {
		for _, block := range chapter.Blocks {
			total += block.CharLen
		}
	}
	tx, err := d.s.db.Begin(r.Context())
	if err != nil {
		return false, false, false, err
	}
	defer tx.Rollback(r.Context())
	if paired || existing {
		_, err = tx.Exec(r.Context(), `UPDATE books SET path=$2,sha256=$3,chapters=$4,total_chars=$5,
 reader_revision=CASE WHEN sha256<>$3 OR chapters<>$4 THEN gen_random_uuid()::text ELSE reader_revision END,metadata_version=metadata_version+1 WHERE id=$1 AND library_id=$6`, id, filename, hex.EncodeToString(digest[:]), chapters, total, library)
	} else {
		_, err = tx.Exec(r.Context(), `INSERT INTO books(id,library_id,title,authors,path,sha256,chapters,total_chars) VALUES($1,$2,$3,$4,$5,$6,$7,$8)`, id, library, title, authors, filename, hex.EncodeToString(digest[:]), chapters, total)
	}
	if err == nil && existing {
		_, err = tx.Exec(r.Context(), "DELETE FROM book_ebook_assets WHERE book_id=$1", id)
	}
	if err == nil {
		err = storeBookAssets(r.Context(), tx, id, assets)
	}
	if err == nil {
		_, err = tx.Exec(r.Context(), `INSERT INTO drive_book_items(library_id,remote_file_id,remote_version,book_id,kind,file_size) VALUES($1,$2,$3,$4,'ebook',$5) ON CONFLICT(library_id,remote_file_id) DO UPDATE SET remote_version=excluded.remote_version,file_size=excluded.file_size,available=true`, library, file.ID, version, id, int64(len(data)))
	}
	if err == nil {
		err = tx.Commit(r.Context())
	}
	if err != nil {
		return false, false, false, err
	}
	return !paired && !existing, paired, existing, nil
}

// Open an indexed original for a server-side consumer (PDF renderer or
// chapter encoder). Do not expose cloud URLs or credentials to clients.
func (s *server) openDriveBookInput(r *http.Request, book, kind string, index int, expected string) (*os.File, func(), error) {
	var library, accountID, fileID, version string
	var size int64
	err := s.db.QueryRow(r.Context(), `SELECT i.library_id,l.account_id,i.remote_file_id,i.remote_version,i.file_size
	FROM drive_book_items i JOIN drive_book_libraries l ON l.library_id=i.library_id
	JOIN books b ON b.id=i.book_id AND b.library_id=i.library_id
	WHERE i.book_id=$1 AND i.kind=$2 AND ($2='ebook' OR i.file_index=$3) AND i.available`, book, kind, index).Scan(&library, &accountID, &fileID, &version, &size)
	if errors.Is(err, pgx.ErrNoRows) {
		return nil, nil, failure(404, "remote_storage_file_not_found")
	}
	if err != nil {
		return nil, nil, err
	}
	d := &driveService{s: s, client: driveHTTPClient}
	account, err := d.account(r, accountID)
	if err != nil {
		return nil, nil, err
	}
	file, release, err := d.openDriveTranscodeSource(r, account, "books", library, fileID, version, size)
	if err != nil {
		return nil, nil, err
	}
	if expected != "" {
		digest, _, err := musicRebindDigest(file)
		if err != nil || digest != expected {
			release()
			return nil, nil, failure(409, "book_repair_source_changed")
		}
		if _, err = file.Seek(0, io.SeekStart); err != nil {
			release()
			return nil, nil, err
		}
	}
	return file, release, nil
}

func (s *server) streamDriveBook(w http.ResponseWriter, r *http.Request, bookID, kind string, index int, audio *bookAudioFile) (bool, error) {
	var accountID, fileID, library, version string
	var available bool
	var size int64
	err := s.db.QueryRow(r.Context(), `SELECT l.account_id,i.remote_file_id,i.available,i.library_id,i.remote_version,i.file_size FROM drive_book_items i JOIN drive_book_libraries l ON l.library_id=i.library_id JOIN books b ON b.id=i.book_id AND b.library_id=i.library_id WHERE i.book_id=$1 AND i.kind=$2 AND ($2='ebook' OR i.file_index=$3)`, bookID, kind, index).Scan(&accountID, &fileID, &available, &library, &version, &size)
	if errors.Is(err, pgx.ErrNoRows) {
		return false, nil
	}
	if err != nil {
		return true, err
	}
	if !available {
		return true, failure(404, "remote_storage_file_not_found")
	}
	d := &driveService{s: s, client: driveHTTPClient}
	account, err := d.account(r, accountID)
	if err != nil {
		return true, err
	}
	if audio != nil && r.URL.Query().Get("format") == "aac" {
		request := r.Clone(r.Context())
		values := request.URL.Query()
		if values.Get("bitrate_kbps") == "" {
			values.Set("bitrate_kbps", "192")
		}
		request.URL.RawQuery = values.Encode()
		format := strings.TrimPrefix(strings.ToLower(filepath.Ext(audio.Path)), ".")
		if format == "m4b" {
			format = "m4a"
		}
		metadata, _ := json.Marshal(object{"codec": audio.Codec})
		source, closeSource, err := d.openDriveTranscodeSource(request, account, "books", library, fileID, version, size)
		if err != nil {
			return true, err
		}
		defer closeSource()
		plan, err := playbackPlan(request, trackRecord{Format: format, Duration: audio.Duration, Metadata: metadata}, source)
		if err != nil {
			return true, err
		}
		if plan["mode"] == "transcode" {
			return true, transcodeStream(w, request, source, plan)
		}
	}
	return true, d.serveDriveMedia(w, r, account, "books", library, fileID, version, size)
}
