package main

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"net/http"
	"os"
	"path/filepath"
	"runtime"
	"sort"
	"strconv"
	"strings"
	"sync"
	"time"
	"unicode/utf8"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
	"golang.org/x/text/encoding/simplifiedchinese"
	unicodeenc "golang.org/x/text/encoding/unicode"
)

type probeResult struct {
	Format struct {
		Duration string            `json:"duration"`
		BitRate  string            `json:"bit_rate"`
		Tags     map[string]string `json:"tags"`
	} `json:"format"`
	Streams []struct {
		Type        string `json:"codec_type"`
		Codec       string `json:"codec_name"`
		Channels    int    `json:"channels"`
		SampleRate  string `json:"sample_rate"`
		Index       int    `json:"index"`
		Disposition struct {
			AttachedPic int `json:"attached_pic"`
		} `json:"disposition"`
	} `json:"streams"`
}

func importID(parts ...string) string {
	sum := sha256.Sum256([]byte(strings.Join(parts, "\x00")))
	return hex.EncodeToString(sum[:16])
}

const importChunkSize = 128

func importWorkerCount() int {
	if raw := os.Getenv("WILDSTRING_IMPORT_WORKERS"); raw != "" {
		if n, err := strconv.Atoi(raw); err == nil && n >= 1 && n <= 32 {
			return n
		}
	}
	n := runtime.GOMAXPROCS(0)
	if n < 2 {
		return 2
	}
	if n > 8 {
		return 8
	}
	return n
}

type existingTrackRef struct {
	relativePath string
	sourceHash   *string
	hasPortable  bool
}

type importArtistRef struct {
	id, name, sortKey, searchText, role string
}

type preparedTrack struct {
	id           string
	name         string
	library      string
	relative     string
	sizeBytes    int64
	mtimeNs      int64
	sortKey      string
	searchText   string
	metadata     object
	lyrics       any
	coverPath    any
	sourceDigest string
	artists      []importArtistRef
	portable     *musicPortable
	hasPortable  bool
	existingOnly bool
	err          error
}

type importEntry struct {
	name   string
	format string
	id     string
}

func importMusic(ctx context.Context, db *pgxpool.Pool, defaultMediaDir, library, sourceDir string) error {
	var found bool
	if err := db.QueryRow(ctx, `SELECT EXISTS(SELECT 1 FROM libraries l WHERE l.id=$1 AND l.enabled
		AND NOT EXISTS(SELECT 1 FROM drive_music_libraries d WHERE d.library_id=l.id))`, library).Scan(&found); err != nil {
		return err
	}
	if !found {
		return errors.New("import requires an enabled local music library")
	}
	media, err := os.OpenRoot(defaultMediaDir)
	if err != nil {
		return err
	}
	defer media.Close()
	s := server{db: db, media: media}
	sourceDir = filepath.Clean(sourceDir)
	if _, err := s.prepareMusicSources(ctx, localLibraryInput{SourceRoots: []string{sourceDir}}, library); err != nil {
		return err
	}
	source, err := os.OpenRoot(sourceDir)
	if err != nil {
		return err
	}
	defer source.Close()
	target, err := s.openMusicImportTarget(ctx, library)
	if err != nil {
		return err
	}
	defer target.release()
	mediaDir := target.storage.Name()
	options := target.sourceOptions(source)
	var entries []importEntry
	err = fs.WalkDir(source.FS(), ".", func(name string, entry fs.DirEntry, walkErr error) error {
		if walkErr != nil {
			return walkErr
		}
		if err := ctx.Err(); err != nil {
			return err
		}
		if name != "." && strings.HasPrefix(entry.Name(), ".") {
			if entry.IsDir() {
				return filepath.SkipDir
			}
			return nil
		}
		format := strings.TrimPrefix(strings.ToLower(filepath.Ext(name)), ".")
		if !entry.Type().IsRegular() || mediaTypes[format].media == "" {
			return nil
		}
		entries = append(entries, importEntry{
			name:   name,
			format: format,
			id:     importID(library, sourceDir, name),
		})
		return nil
	})
	if err != nil {
		return err
	}
	sort.Slice(entries, func(i, j int) bool { return entries[i].name < entries[j].name })

	workers := importWorkerCount()
	var imported, failed int
	for start := 0; start < len(entries); start += importChunkSize {
		if err := ctx.Err(); err != nil {
			return err
		}
		end := min(start+importChunkSize, len(entries))
		chunk := entries[start:end]

		// Preload existing rows for the chunk in a single query.
		ids := make([]string, len(chunk))
		for i, e := range chunk {
			ids[i] = e.id
		}
		existingMap := make(map[string]existingTrackRef, len(chunk))
		rows, qErr := db.Query(ctx, "SELECT t.id, t.relative_path, t.source_sha256, (p.track_id IS NOT NULL) FROM tracks t LEFT JOIN music_portable_imports p ON p.track_id=t.id WHERE t.id = ANY($1)", ids)
		if qErr != nil {
			return qErr
		}
		for rows.Next() {
			var id, rel string
			var hash *string
			var hasPortable bool
			if sErr := rows.Scan(&id, &rel, &hash, &hasPortable); sErr != nil {
				rows.Close()
				return sErr
			}
			existingMap[id] = existingTrackRef{relativePath: rel, sourceHash: hash, hasPortable: hasPortable}
		}
		rows.Close()
		if rErr := rows.Err(); rErr != nil {
			return rErr
		}

		// Prepare tracks in parallel with bounded workers (pure fs + CPU work).
		results := make([]preparedTrack, len(chunk))
		jobs := make(chan int, len(chunk))
		for i := range chunk {
			jobs <- i
		}
		close(jobs)
		wCount := min(workers, len(chunk))
		var wg sync.WaitGroup
		wg.Add(wCount)
		for range wCount {
			go func() {
				defer wg.Done()
				for idx := range jobs {
					e := chunk[idx]
					var existing *existingTrackRef
					if ref, ok := existingMap[e.id]; ok {
						r := ref
						existing = &r
					}
					results[idx] = prepareTrackImport(ctx, source, mediaDir, target.managed, library, sourceDir, e.name, e.format, options, existing)
				}
			}()
		}
		wg.Wait()

		// Persist the whole chunk inside a single PostgreSQL transaction using pgx.Batch.
		var toInsert []preparedTrack
		var existingUpdates []preparedTrack
		ids = ids[:0]
		for _, res := range results {
			if res.err != nil {
				failed++
				fmt.Fprintf(os.Stderr, "import %q: %v\n", res.name, res.err)
				continue
			}
			ids = append(ids, res.id)
			if res.existingOnly {
				if res.portable != nil || res.hasPortable {
					existingUpdates = append(existingUpdates, res)
				} else {
					imported++
				}
				continue
			}
			toInsert = append(toInsert, res)
		}

		if len(toInsert) > 0 || len(existingUpdates) > 0 {
			tx, bErr := db.Begin(ctx)
			if bErr != nil {
				return bErr
			}
			batch := &pgx.Batch{}
			seenArtists := make(map[string]struct{}, len(toInsert)*2)
			for _, p := range toInsert {
				batch.Queue(`INSERT INTO tracks(id,library_id,relative_path,size_bytes,mtime_ns,sort_key,search_text,metadata,lyrics,cover_path,source_sha256)
					VALUES($1,$2,$3,$4,$5,$6,$7,$8,$9,$10,$11) ON CONFLICT(id) DO UPDATE SET relative_path=excluded.relative_path,
					size_bytes=excluded.size_bytes,mtime_ns=excluded.mtime_ns,sort_key=excluded.sort_key,search_text=excluded.search_text,
					metadata=jsonb_set(excluded.metadata,'{added_at}',tracks.metadata->'added_at'),lyrics=CASE WHEN tracks.lyrics->>'source'='online' OR excluded.lyrics IS NULL THEN tracks.lyrics ELSE excluded.lyrics END,cover_path=excluded.cover_path`,
					p.id, p.library, p.relative, p.sizeBytes, p.mtimeNs, p.sortKey, p.searchText, p.metadata, p.lyrics, p.coverPath, p.sourceDigest)
				batch.Queue("DELETE FROM track_artists WHERE track_id=$1", p.id)
				for _, a := range p.artists {
					if _, seen := seenArtists[a.id]; !seen {
						seenArtists[a.id] = struct{}{}
						batch.Queue(`INSERT INTO artists VALUES($1,$2,$3,$4) ON CONFLICT DO NOTHING`, a.id, a.name, a.sortKey, a.searchText)
					}
					batch.Queue(`INSERT INTO track_artists VALUES($1,$2,$3) ON CONFLICT DO NOTHING`, p.id, a.id, a.role)
				}
			}
			br := tx.SendBatch(ctx, batch)
			var execErr error
			for range batch.Len() {
				if _, e := br.Exec(); e != nil && execErr == nil {
					execErr = e
				}
			}
			closeErr := br.Close()
			if execErr == nil {
				execErr = closeErr
			}
			if execErr != nil {
				_ = tx.Rollback(ctx)
				// Fall back to per-track commit so one bad row doesn't drop the whole chunk.
				for _, p := range toInsert {
					if pErr := commitPreparedTrack(ctx, db, mediaDir, p); pErr != nil {
						failed++
						fmt.Fprintf(os.Stderr, "import %q: %v\n", p.name, pErr)
					} else {
						imported++
					}
				}
				for _, p := range existingUpdates {
					if pErr := commitPreparedTrack(ctx, db, mediaDir, p); pErr != nil {
						failed++
						fmt.Fprintf(os.Stderr, "import %q: %v\n", p.name, pErr)
					} else {
						imported++
					}
				}
				continue
			}
			for _, p := range toInsert {
				if p.portable != nil || p.hasPortable {
					if pErr := applyImportedMusicPortable(ctx, tx, mediaDir, p.id, p.portable); pErr != nil {
						_ = tx.Rollback(ctx)
						return pErr
					}
				}
			}
			for _, p := range existingUpdates {
				if pErr := applyImportedMusicPortable(ctx, tx, mediaDir, p.id, p.portable); pErr != nil {
					_ = tx.Rollback(ctx)
					return pErr
				}
			}
			if err := restoreImportedTracks(ctx, tx, ids); err != nil {
				_ = tx.Rollback(ctx)
				return err
			}
			if cErr := tx.Commit(ctx); cErr != nil {
				return cErr
			}
			imported += len(toInsert) + len(existingUpdates)
		} else if len(ids) > 0 {
			if err := restoreImportedTracks(ctx, db, ids); err != nil {
				return err
			}
		}
	}
	if imported > 0 {
		invalidateGlobalCatalogCache()
	}
	fmt.Printf("Imported %d tracks, %d failures\n", imported, failed)
	if failed > 0 {
		return errors.New("one or more tracks could not be imported")
	}
	return nil
}

func commitPreparedTrack(ctx context.Context, db musicImportDatabase, media string, p preparedTrack) error {
	tx, err := db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	if p.existingOnly {
		if p.portable != nil || p.hasPortable {
			if err := applyImportedMusicPortable(ctx, tx, media, p.id, p.portable); err != nil {
				return err
			}
		}
		if err := restoreImportedTracks(ctx, tx, []string{p.id}); err != nil {
			return err
		}
		return tx.Commit(ctx)
	}
	_, err = tx.Exec(ctx, `INSERT INTO tracks(id,library_id,relative_path,size_bytes,mtime_ns,sort_key,search_text,metadata,lyrics,cover_path,source_sha256)
		VALUES($1,$2,$3,$4,$5,$6,$7,$8,$9,$10,$11) ON CONFLICT(id) DO UPDATE SET relative_path=excluded.relative_path,
		size_bytes=excluded.size_bytes,mtime_ns=excluded.mtime_ns,sort_key=excluded.sort_key,search_text=excluded.search_text,
		metadata=jsonb_set(excluded.metadata,'{added_at}',tracks.metadata->'added_at'),lyrics=CASE WHEN tracks.lyrics->>'source'='online' OR excluded.lyrics IS NULL THEN tracks.lyrics ELSE excluded.lyrics END,cover_path=excluded.cover_path`,
		p.id, p.library, p.relative, p.sizeBytes, p.mtimeNs, p.sortKey, p.searchText, p.metadata, p.lyrics, p.coverPath, p.sourceDigest)
	if err != nil {
		return err
	}
	if _, err := tx.Exec(ctx, "DELETE FROM track_artists WHERE track_id=$1", p.id); err != nil {
		return err
	}
	for _, a := range p.artists {
		if _, err := tx.Exec(ctx, `INSERT INTO artists VALUES($1,$2,$3,$4) ON CONFLICT DO NOTHING`, a.id, a.name, a.sortKey, a.searchText); err != nil {
			return err
		}
		if _, err := tx.Exec(ctx, `INSERT INTO track_artists VALUES($1,$2,$3) ON CONFLICT DO NOTHING`, p.id, a.id, a.role); err != nil {
			return err
		}
	}
	if p.portable != nil || p.hasPortable {
		if err := applyImportedMusicPortable(ctx, tx, media, p.id, p.portable); err != nil {
			return err
		}
	}
	if err := restoreImportedTracks(ctx, tx, []string{p.id}); err != nil {
		return err
	}
	return tx.Commit(ctx)
}

func saveNativeCoverBytes(managed, media string, data []byte, ext string) (string, error) {
	if len(data) == 0 {
		return "", nil
	}
	sum := sha256.Sum256(data)
	if ext == "" {
		ext = coverExt(data)
	}
	filename := filepath.Join(managed, "cover-"+hex.EncodeToString(sum[:])+ext)
	if _, err := os.Stat(filename); err == nil {
		return filepath.Rel(media, filename)
	}
	temp, err := os.CreateTemp(managed, ".cover-*")
	if err != nil {
		return "", err
	}
	defer os.Remove(temp.Name())
	_, writeErr := temp.Write(data)
	closeErr := temp.Close()
	if err := errors.Join(writeErr, closeErr); err != nil {
		return "", err
	}
	if err := os.Link(temp.Name(), filename); err != nil && !errors.Is(err, fs.ErrExist) {
		return "", err
	}
	return filepath.Rel(media, filename)
}

func importSidecarCover(source *os.Root, managed, media, name string) (string, string, error) {
	dir := filepath.Dir(name)
	entries, err := fs.ReadDir(source.FS(), dir)
	if err != nil {
		return "", "", err
	}
	stem := strings.TrimSuffix(filepath.Base(name), filepath.Ext(name))
	var data []byte
	for _, base := range []string{stem, "cover", "folder", "front"} {
		for _, ext := range []string{".jpg", ".jpeg", ".png"} {
			for _, entry := range entries {
				if !entry.Type().IsRegular() || !strings.EqualFold(entry.Name(), base+ext) {
					continue
				}
				f, err := source.Open(filepath.Join(dir, entry.Name()))
				if err != nil {
					continue
				}
				data, err = io.ReadAll(io.LimitReader(f, (8<<20)+1))
				f.Close()
				if err == nil && validMusicCover(data) {
					break
				}
				data = nil
			}
			if len(data) > 0 {
				break
			}
		}
		if len(data) > 0 {
			break
		}
	}
	if len(data) == 0 {
		return "", "", nil
	}
	rel, err := saveNativeCoverBytes(managed, media, data, coverExt(data))
	return rel, "sidecar", err
}

func prepareTrackImport(ctx context.Context, source *os.Root, media, managed, library, sourceDir, name, format string, overrides importOverrides, existing *existingTrackRef) preparedTrack {
	res := preparedTrack{name: name, library: library}
	in, err := source.Open(name)
	if err != nil {
		res.err = err
		return res
	}
	defer in.Close()
	before, err := in.Stat()
	if err != nil {
		res.err = err
		return res
	}
	digest := sha256.New()
	target := source
	if !overrides.inPlace && existing == nil {
		target, err = os.OpenRoot(managed)
		if err != nil {
			res.err = err
			return res
		}
		defer target.Close()
	}
	var staged string
	if overrides.inPlace || existing != nil || overrides.hardlinkSource != nil {
		_, err = io.Copy(digest, in)
	} else {
		staged = newID(".import-") + "." + format
		temp, createErr := target.OpenFile(staged, os.O_CREATE|os.O_EXCL|os.O_RDWR, 0600)
		if createErr != nil {
			res.err = createErr
			return res
		}
		defer target.Remove(staged)
		_, copyErr := copyIndependent(temp, in, digest)
		err = errors.Join(copyErr, temp.Close())
	}
	if err != nil {
		res.err = err
		return res
	}
	after, err := in.Stat()
	if err != nil {
		res.err = err
		return res
	}
	if before.Size() != after.Size() || !before.ModTime().Equal(after.ModTime()) {
		res.err = errors.New("source changed during import")
		return res
	}
	identityName := name
	if overrides.identityName != "" {
		identityName = overrides.identityName
	}
	id := importID(library, sourceDir, identityName)
	if overrides.identityID != "" {
		id = overrides.identityID
	}
	res.id = id
	sourceDigest := hex.EncodeToString(digest.Sum(nil))
	res.sourceDigest = sourceDigest
	filename := id + "-" + sourceDigest + "." + format
	portable := readMusicPortable(source, name, sourceDigest)
	res.portable = portable

	if existing != nil {
		res.hasPortable = existing.hasPortable
		if (existing.sourceHash != nil && *existing.sourceHash != sourceDigest) || (existing.sourceHash == nil && filepath.Base(existing.relativePath) != filename) {
			res.err = errors.New("source_content_conflict")
			return res
		}
		managedRoot, err := os.OpenRoot(media)
		if err != nil {
			res.err = err
			return res
		}
		defer managedRoot.Close()
		f, err := managedRoot.Open(existing.relativePath)
		if err != nil {
			res.err = errors.New("managed_copy_missing")
			return res
		}
		f.Close()
		res.existingOnly = true
		return res
	}

	tagFile := in
	if staged != "" {
		tagFile, err = target.Open(staged)
		if err != nil {
			res.err = err
			return res
		}
		defer tagFile.Close()
	}
	nativeInfo, probe, usedNative, err := probeAudioWithFallback(ctx, tagFile, before.Size(), format)
	if err != nil {
		res.err = err
		return res
	}
	tags := readMusicAudioTags(tagFile, format, probe.Format.Tags)
	if len(nativeInfo.Tags) > 0 && len(tags.native) == 0 {
		tags.native = nativeInfo.Tags
		for key, values := range tags.native {
			tags.native[key] = uniqueMusicTagValues(values)
		}
	}
	if tags.probe["lyrics"] == "" && nativeInfo.Lyrics != "" {
		tags.probe["lyrics"] = nativeInfo.Lyrics
	}

	title, titleSource := tags.first("title"), "tag"
	if title == "" {
		title = strings.TrimSuffix(filepath.Base(name), filepath.Ext(name))
		titleSource = "filename"
	}
	artist, albumArtist, album := tags.first("artist"), tags.first("album_artist"), tags.first("album")
	artistNames, albumArtists := tags.artistLists()
	if overrides.artist != "" {
		artist, albumArtist = overrides.artist, overrides.artist
		artistNames, albumArtists = []string{artist}, []string{albumArtist}
	}
	if overrides.album != "" {
		album = overrides.album
	}
	if albumArtist == "" {
		albumArtist = artist
	}
	if len(albumArtists) == 0 {
		albumArtists = artistNames
	}
	albumID := musicAlbumID(library, album, albumArtists, name)
	if overrides.inPlace {
		filename = name
	} else if overrides.hardlinkSource != nil {
		original, stat := in, before
		// An approved review is read from an independent snapshot. Link the
		// original only after confirming that it still matches that snapshot.
		if overrides.hardlinkSource != source {
			original, err = overrides.hardlinkSource.Open(name)
			if err != nil {
				res.err = err
				return res
			}
			defer original.Close()
			stat, err = original.Stat()
			if err != nil || !stat.Mode().IsRegular() {
				res.err = errors.New("source_changed")
				return res
			}
			hash := sha256.New()
			if _, err := io.Copy(hash, original); err != nil {
				res.err = err
				return res
			}
			if hex.EncodeToString(hash.Sum(nil)) != sourceDigest {
				res.err = errors.New("source_changed")
				return res
			}
		}
		after, err := original.Stat()
		if err != nil || stat.Size() != after.Size() || !stat.ModTime().Equal(after.ModTime()) {
			res.err = errors.New("source_changed")
			return res
		}
		if err := linkBookFile(overrides.hardlinkSource, name, target, filename, original); err != nil {
			res.err = err
			return res
		}
	} else if err := target.Link(staged, filename); err != nil && !errors.Is(err, fs.ErrExist) {
		res.err = err
		return res
	}
	if !overrides.inPlace {
		if err := copyMusicSidecars(source, managed, filename, name, overrides.assetsCopied); err != nil {
			res.err = err
			return res
		}
	}
	finalInfo, err := target.Stat(filename)
	if err != nil {
		res.err = err
		return res
	}
	relative, err := filepath.Rel(media, filepath.Join(target.Name(), filename))
	if err != nil {
		res.err = err
		return res
	}
	number := func(key string) any {
		value, _, _ := strings.Cut(tags.first(key), "/")
		if n, err := strconv.Atoi(value); err == nil && n > 0 {
			return n
		}
		return nil
	}
	metadata := object{
		"title": title, "title_source": titleSource, "album": album, "album_id": albumID, "album_sort_key": browseSortKey(album),
		"artists": artistNames, "album_artists": albumArtists, "artist_credit": artist, "album_artist_credit": albumArtist,
		"track_number": number("track"), "disc_number": number("disc"), "track_total": nil, "disc_total": nil,
		"duration_ms": int64(nativeInfo.Duration * 1000), "format": format, "codec": nativeInfo.Codec, "sample_rate": nativeInfo.SampleRate, "channels": nativeInfo.Channels, "bitrate_kbps": nativeInfo.BitRate / 1000,
		"size_bytes": finalInfo.Size(), "relative_path": name, "status": "available", "has_cover": false, "added_at": time.Now().UTC(),
		"composers": []string{}, "lyricists": []string{}, "arrangers": []string{}, "vocalists": []string{}, "genres": []string{}, "tags": []string{},
		"release_date": nil, "original_date": nil, "external_ids": object{}, "description": "",
	}
	for key, value := range tags.details() {
		metadata[key] = value
	}
	searchTerms := []string{title, artist, album, albumArtist}
	for field := range metadataArrays {
		names, _ := metadata[field].([]string)
		searchTerms = append(searchTerms, names...)
	}
	if overrides.sourceName != "" {
		metadata["relative_path"] = overrides.sourceName
	}
	sidecar, err := readSidecarWithTags(source, name, tags.probe)
	if err != nil {
		res.err = err
		return res
	}
	var cover, coverSource string
	if len(nativeInfo.CoverData) > 0 {
		cover, err = saveNativeCoverBytes(managed, media, nativeInfo.CoverData, nativeInfo.CoverExt)
		coverSource = "embedded"
	} else if usedNative {
		cover, coverSource, err = importSidecarCover(source, managed, media, name)
	} else {
		cover, coverSource, err = importMusicCover(ctx, source, tagFile, managed, media, name, probe)
	}
	if err != nil {
		res.err = err
		return res
	}
	if cover != "" {
		if coverSource == "sidecar" && overrides.assetsCopied != nil {
			*overrides.assetsCopied++
		}
		res.coverPath = cover
		metadata["has_cover"] = true
		metadata["cover_source"] = coverSource
	}
	if sidecar != nil {
		res.lyrics = sidecar
	}
	res.relative = relative
	res.sizeBytes = finalInfo.Size()
	res.mtimeNs = finalInfo.ModTime().UnixNano()
	res.sortKey = browseSortKey(title)
	res.searchText = normalize(strings.Join(searchTerms, " "))
	res.metadata = metadata
	for field, role := range metadataArrays {
		if role == "" {
			continue
		}
		names, _ := metadata[field].([]string)
		for _, aName := range names {
			aID := importID("artist", normalize(aName))
			res.artists = append(res.artists, importArtistRef{
				id:         aID,
				name:       aName,
				sortKey:    browseSortKey(aName),
				searchText: normalize(aName),
				role:       role,
			})
		}
	}
	return res
}

var errTrackUploadConflict = errors.New("track already exists")

type importOverrides struct {
	addOnly        bool
	inPlace        bool
	assetsCopied   *int
	artist, album  string
	review         map[string]any
	hardlinkSource *os.Root
	identityName   string
	identityID     string
	sourceName     string
}

type musicImportDatabase interface {
	queryable
	Begin(context.Context) (pgx.Tx, error)
}

func importTrack(ctx context.Context, db musicImportDatabase, source *os.Root, media, managed, library, sourceDir, name, format string, overrides importOverrides) error {
	identityName := name
	if overrides.identityName != "" {
		identityName = overrides.identityName
	}
	id := importID(library, sourceDir, identityName)
	if overrides.identityID != "" {
		id = overrides.identityID
	}
	var existing *existingTrackRef
	var existingPath string
	var sourceHash *string
	var hasPortable bool
	err := db.QueryRow(ctx, "SELECT t.relative_path,t.source_sha256,(p.track_id IS NOT NULL) FROM tracks t LEFT JOIN music_portable_imports p ON p.track_id=t.id WHERE t.id=$1", id).Scan(&existingPath, &sourceHash, &hasPortable)
	if err == nil {
		if overrides.addOnly {
			return errTrackUploadConflict
		}
		existing = &existingTrackRef{relativePath: existingPath, sourceHash: sourceHash, hasPortable: hasPortable}
	} else if !errors.Is(err, pgx.ErrNoRows) {
		return err
	}
	// A failed addition must not leave a managed audio or lyric file that
	// blocks a retry with corrected sidecars.
	staging := managed
	if overrides.addOnly {
		staging, err = os.MkdirTemp(managed, ".upload-*")
		if err != nil {
			return err
		}
		defer os.RemoveAll(staging)
	}
	p := prepareTrackImport(ctx, source, media, staging, library, sourceDir, name, format, overrides, existing)
	if p.err != nil {
		return p.err
	}
	if p.existingOnly {
		if err := commitPreparedTrack(ctx, db, media, p); err != nil {
			return err
		}
		invalidateGlobalCatalogCache()
		return nil
	}
	tx, err := db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	var stagedCover, sharedCover string
	if cover, ok := p.coverPath.(string); overrides.addOnly && ok {
		stagedCover = filepath.Join(media, cover)
		sharedCover = filepath.Join(managed, filepath.Base(cover))
		p.coverPath, err = filepath.Rel(media, sharedCover)
		if err != nil {
			return err
		}
	}
	query := `INSERT INTO tracks(id,library_id,relative_path,size_bytes,mtime_ns,sort_key,search_text,metadata,lyrics,cover_path,source_sha256)
		VALUES($1,$2,$3,$4,$5,$6,$7,$8,$9,$10,$11)`
	if overrides.addOnly {
		query += ` ON CONFLICT DO NOTHING`
	} else {
		query += ` ON CONFLICT(id) DO UPDATE SET relative_path=excluded.relative_path,
		size_bytes=excluded.size_bytes,mtime_ns=excluded.mtime_ns,sort_key=excluded.sort_key,search_text=excluded.search_text,
		metadata=jsonb_set(excluded.metadata,'{added_at}',tracks.metadata->'added_at'),lyrics=CASE WHEN tracks.lyrics->>'source'='online' OR excluded.lyrics IS NULL THEN tracks.lyrics ELSE excluded.lyrics END,cover_path=excluded.cover_path`
	}
	result, err := tx.Exec(ctx, query,
		p.id, p.library, p.relative, p.sizeBytes, p.mtimeNs, p.sortKey, p.searchText, p.metadata, p.lyrics, p.coverPath, p.sourceDigest)
	if err != nil {
		return err
	}
	if result.RowsAffected() == 0 {
		return errTrackUploadConflict
	}
	if _, err := tx.Exec(ctx, "DELETE FROM track_artists WHERE track_id=$1", p.id); err != nil {
		return err
	}
	for _, a := range p.artists {
		if _, err := tx.Exec(ctx, `INSERT INTO artists VALUES($1,$2,$3,$4) ON CONFLICT DO NOTHING`, a.id, a.name, a.sortKey, a.searchText); err != nil {
			return err
		}
		if _, err := tx.Exec(ctx, `INSERT INTO track_artists VALUES($1,$2,$3) ON CONFLICT DO NOTHING`, p.id, a.id, a.role); err != nil {
			return err
		}
	}
	if p.portable != nil {
		if err := applyImportedMusicPortable(ctx, tx, media, p.id, p.portable); err != nil {
			return err
		}
	}
	if overrides.review != nil || (p.portable != nil && (overrides.artist != "" || overrides.album != "")) {
		version, _, combined, err := loadMetadataEdit(ctx, tx, p.id)
		if err != nil {
			return err
		}
		if overrides.artist != "" {
			combined["artists"], combined["artist_credit"] = p.metadata["artists"], p.metadata["artist_credit"]
		}
		if overrides.album != "" {
			combined["album"] = p.metadata["album"]
		}
		for key, value := range overrides.review {
			combined[key] = value
		}
		if _, err := saveMetadataEdit(ctx, tx, p.id, version, combined, trackRecord{RelativePath: p.relative}); err != nil {
			return err
		}
	}
	if err := restoreImportedTracks(ctx, tx, []string{p.id}); err != nil {
		return err
	}
	finish, err := organizeImportedMusic(ctx, tx, media, library, p.id, p.relative, p.sourceDigest)
	if err != nil {
		return err
	}
	if stagedCover != "" {
		if err := os.Link(stagedCover, sharedCover); err != nil && !errors.Is(err, fs.ErrExist) {
			finish(false)
			return err
		}
	}
	if err = tx.Commit(ctx); err != nil {
		finish(false)
		return err
	}
	finish(true)
	invalidateGlobalCatalogCache()
	return nil
}

// Read lyric sidecars case-insensitively without following links out of the source.
func readSidecar(source *os.Root, name string) (object, error) {
	return readSidecarWithTags(source, name, nil)
}
func readSidecarWithTags(source *os.Root, name string, tags map[string]string) (object, error) {
	stem := strings.TrimSuffix(filepath.Base(name), filepath.Ext(name))
	dir := filepath.Dir(name)
	entries, err := fs.ReadDir(source.FS(), dir)
	if err != nil {
		return nil, err
	}
	for _, extension := range []string{".lrc", ".lryc", "embedded", ".txt"} {
		if extension == "embedded" {
			for _, key := range []string{"syncedlyrics", "lyrics", "unsyncedlyrics", "unsynced lyrics"} {
				if text := tags[key]; text != "" {
					parsed, err := parseMusicLyricsMode(text, false)
					if err == nil && parsed.Kind != "none" {
						origin := "embedded"
						parsed.Source = &origin
						raw, _ := json.Marshal(parsed)
						var result object
						_ = json.Unmarshal(raw, &result)
						return result, nil
					}
				}
			}
			continue
		}
		for _, entry := range entries {
			if !entry.Type().IsRegular() || !strings.EqualFold(entry.Name(), stem+extension) {
				continue
			}
			file, err := source.Open(filepath.Join(dir, entry.Name()))
			if err != nil {
				return nil, err
			}
			data, err := io.ReadAll(io.LimitReader(file, 512*1024+1))
			file.Close()
			if err != nil {
				return nil, err
			}
			if len(data) > 512*1024 {
				continue
			}
			text := string(data)
			if len(data) >= 2 && ((data[0] == 0xff && data[1] == 0xfe) || (data[0] == 0xfe && data[1] == 0xff)) {
				decoded, e := unicodeenc.UTF16(unicodeenc.LittleEndian, unicodeenc.UseBOM).NewDecoder().Bytes(data)
				if e != nil {
					continue
				}
				text = string(decoded)
			} else if !utf8.Valid(data) {
				decoded, e := simplifiedchinese.GB18030.NewDecoder().Bytes(data)
				if e != nil {
					continue
				}
				text = string(decoded)
			}
			parsed, err := parseMusicLyricsMode(strings.TrimPrefix(text, "\ufeff"), false)
			if err != nil || parsed.Kind == "none" {
				continue
			}
			origin := "sidecar_lrc"
			if extension == ".txt" {
				origin = "sidecar_text"
			}
			parsed.Source = &origin
			raw, err := json.Marshal(parsed)
			if err != nil {
				return nil, err
			}
			var result object
			if err := json.Unmarshal(raw, &result); err != nil {
				return nil, err
			}
			return result, nil
		}
	}
	return nil, nil
}

func (s *server) createLibrary(w http.ResponseWriter, r *http.Request, u user) error {
	if u.Profile != "owner" {
		return failure(403, "owner_required")
	}
	var input localLibraryInput

	if err := readJSON(w, r, &input); err != nil {
		return err
	}
	input.Name = strings.TrimSpace(input.Name)
	if input.Name == "" || len([]rune(input.Name)) > 120 {
		return failure(422, "invalid_library_name")
	}
	roots, err := s.prepareMusicSources(r.Context(), input, "")
	if err != nil {
		return err
	}
	mode := input.StorageMode
	if mode == "" {
		mode = "copy"
	}
	if mode != "copy" && mode != "hardlink" {
		return failure(422, "invalid_request")
	}
	managedRoot, err := s.validateMusicDestination(r, input.ManagedRoot, roots, "")
	if err != nil {
		return err
	}
	id := importID(input.Name, time.Now().UTC().Format(time.RFC3339Nano))
	if managedRoot == "" {
		dir := filepath.Join("music-libraries", id)
		if err := s.media.MkdirAll(dir, 0700); err != nil {
			return err
		}
		managedRoot = filepath.Join(s.media.Name(), dir)
	}
	if mode == "hardlink" {
		if err := s.preflightMusicHardlink(managedRoot, roots); err != nil {
			return err
		}
	}
	enabled := input.Enabled == nil || *input.Enabled
	tx, err := s.db.Begin(r.Context())
	if err != nil {
		return err
	}
	defer tx.Rollback(r.Context())
	if _, err := tx.Exec(r.Context(), "INSERT INTO libraries(id,name,enabled) VALUES($1,$2,$3)", id, input.Name, enabled); err != nil {
		return err
	}
	if err = grantInitialManager(r.Context(), tx, "music", id, input.InitialMemberID, u); err != nil {
		return err
	}
	if _, err := tx.Exec(r.Context(), "INSERT INTO music_library_storage(library_id,managed_root,mode) VALUES($1,$2,$3)", id, managedRoot, mode); err != nil {
		return err
	}
	if err := saveMusicSources(r.Context(), tx, id, roots, input.PausedSourceRoots); err != nil {
		return err
	}
	if err := tx.Commit(r.Context()); err != nil {
		return err
	}
	writeJSON(w, 201, localLibraryDocument(id, input.Name, enabled, 1, managedRoot, mode, roots, input.PausedSourceRoots))
	return nil
}
