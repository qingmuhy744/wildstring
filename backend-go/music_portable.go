package main

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"maps"
	"net/http"
	"os"
	"path/filepath"
	"regexp"
	"slices"
	"sort"
	"strings"
	"sync"

	"github.com/jackc/pgx/v5"
)

const musicPortableType = "wildstring.sidecar.music.v1"
const lyricsPortableType = "wildstring.sidecar.lyrics.v1"
const portableDir = ".wildstring"
const portableDataLimit = 2 << 20

var portableMarkup = regexp.MustCompile(`(?i)<\s*/?\s*(script|iframe|object|embed|svg|style|link|meta|html|body|form|input)\b|javascript:`)
var portablePath = regexp.MustCompile(`^(?:/[A-Za-z0-9._~-]+/|[a-zA-Z]:[\\/]|\\\\[^\\]+\\)`)
var portableDigest = regexp.MustCompile(`^[0-9a-f]{64}$`)

type musicPortable struct {
	Fields map[string]any
	Locked map[string]any
	Lyrics *normalizedPluginLyrics
	Cover  []byte
}

func openPortableAsset(root *os.Root, relative string, maxSize int64) (*os.File, int64, error) {
	if !filepath.IsLocal(relative) {
		return nil, 0, errors.New("invalid portable path")
	}
	parts := strings.Split(filepath.Clean(relative), string(filepath.Separator))
	for i := range parts {
		info, err := root.Lstat(filepath.Join(parts[:i+1]...))
		if err != nil {
			return nil, 0, err
		}
		if info.Mode()&os.ModeSymlink != 0 {
			return nil, 0, errors.New("portable symlink excluded")
		}
	}
	file, err := root.Open(relative)
	if err != nil {
		return nil, 0, err
	}
	stat, err := file.Stat()
	if err != nil {
		file.Close()
		return nil, 0, err
	}
	if !stat.Mode().IsRegular() || stat.Size() > maxSize {
		file.Close()
		return nil, 0, errors.New("invalid portable file")
	}
	return file, stat.Size(), nil
}

func readPortableAsset(root *os.Root, relative string, maxSize int64) ([]byte, error) {
	file, _, err := openPortableAsset(root, relative, maxSize)
	if err != nil {
		return nil, err
	}
	defer file.Close()
	data, err := io.ReadAll(io.LimitReader(file, maxSize+1))
	if int64(len(data)) > maxSize {
		return nil, errors.New("portable file too large")
	}
	return data, err
}

func musicPortableFields(entry map[string]any) map[string]any {
	fields := map[string]any{}
	for key, value := range entry {
		if key != "external_ids" && !metadataStrings[key] && !metadataNumbers[key] {
			if _, ok := metadataArrays[key]; !ok {
				continue
			}
		}
		encoded, err := json.Marshal(value)
		if err != nil || portableMarkup.Match(encoded) {
			continue
		}
		var copyValue any
		decoder := json.NewDecoder(bytes.NewReader(encoded))
		decoder.UseNumber()
		if err = decoder.Decode(&copyValue); err != nil {
			continue
		}
		candidate := map[string]any{key: copyValue}
		if !portableValueSafe(copyValue) {
			continue
		}
		if err := validateMusicOverrides(candidate); err != nil {
			continue
		}
		fields[key] = candidate[key]
	}
	return fields
}

func portableValueSafe(value any) bool {
	switch value := value.(type) {
	case string:
		return !portableMarkup.MatchString(value) && !portablePath.MatchString(value) && !strings.ContainsRune(value, 0)
	case []any:
		for _, item := range value {
			if !portableValueSafe(item) {
				return false
			}
		}
	case map[string]any:
		for name, item := range value {
			if !portableValueSafe(name) || !portableValueSafe(item) {
				return false
			}
		}
	}
	return true
}

func portableLyricsSafe(lyrics normalizedPluginLyrics) bool {
	check := func(lines []normalizedLyricLine) bool {
		for _, line := range lines {
			if !portableValueSafe(line.Text) || !portableValueSafe(line.Translation) || !portableValueSafe(line.Romanization) {
				return false
			}
			for _, word := range line.Words {
				if !portableValueSafe(word.Text) {
					return false
				}
			}
		}
		return true
	}
	if !check(lyrics.Lines) {
		return false
	}
	for _, lines := range lyrics.Layers {
		if !check(lines) {
			return false
		}
	}
	return true
}

func readMusicPortable(root *os.Root, name, digest string) *musicPortable {
	folder := filepath.Join(musicAlbumFolder(name), portableDir)
	data, err := readPortableAsset(root, filepath.Join(folder, "manifest.json"), portableDataLimit)
	if err != nil {
		return nil
	}
	var raw struct {
		Schema       string           `json:"schema"`
		Tracks       []map[string]any `json:"tracks"`
		Locked       []string         `json:"locked_fields"`
		Album        string           `json:"album"`
		AlbumArtists []any            `json:"album_artists"`
		Cover        string           `json:"cover_file"`
		CoverDigest  string           `json:"cover_sha256"`
	}
	if json.Unmarshal(data, &raw) != nil || raw.Schema != musicPortableType {
		return nil
	}
	for _, entry := range raw.Tracks {
		if entry["sha256"] != digest {
			continue
		}
		values := musicPortableFields(entry)
		if raw.Album != "" || len(raw.AlbumArtists) > 0 {
			album := musicPortableFields(map[string]any{"album": raw.Album, "album_artists": raw.AlbumArtists})
			for key, value := range album {
				if _, ok := values[key]; !ok {
					values[key] = value
				}
			}
		}
		locked := map[string]any{}
		lockOne := func(key string) {
			if value, ok := values[key]; ok {
				locked[key] = value
			}
		}
		for _, key := range raw.Locked {
			lockOne(key)
		}
		for _, key := range remoteItems(entry["locked_fields"]) {
			lockOne(remoteText(key))
		}
		result := &musicPortable{Fields: values, Locked: locked}
		bundleName := "lyrics/" + digest + ".json"
		if entry["lyric_bundle_file"] == bundleName {
			payload, err := readPortableAsset(root, filepath.Join(folder, bundleName), portableDataLimit)
			if err == nil && !portableMarkup.Match(payload) {
				var bundle struct {
					Schema string `json:"schema"`
					normalizedPluginLyrics
				}
				if json.Unmarshal(payload, &bundle) == nil && bundle.Schema == lyricsPortableType && bundle.valid() && portableLyricsSafe(bundle.normalizedPluginLyrics) {
					bundle.Source = "wildstring-sidecar"
					result.Lyrics = &bundle.normalizedPluginLyrics
				}
			}
		}
		lyricFile := "lyrics/" + digest + ".lrc"
		if result.Lyrics == nil && entry["lyric_file"] == lyricFile {
			payload, err := readPortableAsset(root, filepath.Join(folder, lyricFile), portableDataLimit)
			if err == nil && !portableMarkup.Match(payload) {
				if value, err := parseMusicLyrics(string(payload)); err == nil && len(value.Lines) > 0 {
					encoded, _ := json.Marshal(value)
					var normalized normalizedPluginLyrics
					if json.Unmarshal(encoded, &normalized) == nil && normalized.valid() {
						normalized.Source = "wildstring-sidecar"
						result.Lyrics = &normalized
					}
				}
			}
		}
		if name, hash := remoteText(entry["cover_file"]), remoteText(entry["cover_sha256"]); name == "covers/"+digest+".jpg" && portableDigest.MatchString(hash) {
			result.Cover = musicPortableCover(root, filepath.Join(folder, name), hash)
		}
		if len(result.Cover) == 0 && (raw.Cover == "" || raw.Cover == "cover.jpg") && portableDigest.MatchString(raw.CoverDigest) {
			result.Cover = musicPortableCover(root, filepath.Join(folder, "cover.jpg"), raw.CoverDigest)
		}
		return result
	}
	return nil
}

func musicPortableCover(root *os.Root, path, digest string) []byte {
	data, err := readPortableAsset(root, path, 8<<20)
	if err != nil {
		return nil
	}
	sum := sha256.Sum256(data)
	if hex.EncodeToString(sum[:]) != digest {
		return nil
	}
	image, err := normalizedPicture(data, 1400, false)
	if err != nil {
		return nil
	}
	return image
}

func publishPortableAsset(root *os.Root, path string, data []byte) error {
	if err := root.MkdirAll(filepath.Dir(path), 0700); err != nil {
		return err
	}
	id, err := agentID()
	if err != nil {
		return err
	}
	stage := filepath.Join(filepath.Dir(path), ".stage-"+id)
	file, err := root.OpenFile(stage, os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0600)
	if err != nil {
		return err
	}
	defer root.Remove(stage)
	_, writeErr := file.Write(data)
	err = errors.Join(writeErr, file.Sync(), file.Close())
	if err != nil {
		return err
	}
	return root.Rename(stage, path)
}

func (s *server) exportMusicPortable(w http.ResponseWriter, r *http.Request, u user) error {
	if err := userOwner(u); err != nil {
		return err
	}
	library := r.URL.Query().Get("library_id")
	if library == "" {
		library = selectedLibrary(r)
	}
	if library == "" {
		return failure(422, "library_selection_required")
	}
	ctx := r.Context()
	var exists, remote bool
	if err := s.db.QueryRow(ctx, `SELECT EXISTS(SELECT 1 FROM libraries WHERE id=$1), EXISTS(SELECT 1 FROM drive_music_libraries WHERE library_id=$1)`,
		library).Scan(&exists, &remote); err != nil {
		return err
	}
	if !exists {
		return failure(404, "library_not_found")
	}
	if remote {
		return failure(409, "remote_storage_read_only")
	}
	count, err := s.writeMusicPortable(ctx, library, nil)
	if err != nil {
		return err
	}
	writeJSON(w, 200, object{"sidecars_written": count})
	return nil
}

type portableMusicExportRow struct {
	ID, Path            string
	Size, Mtime         int64
	Lyrics              json.RawMessage
	Metadata, Overrides map[string]any
	Cover               *string
	Hash                *string
}

type portablePublishLock struct {
	mu    sync.RWMutex
	users int
}

var portablePublishMu sync.Mutex
var portablePublishLocks = map[string]*portablePublishLock{}

// Count waiters as well as writers, so a key can be reclaimed after its last use.
func lockMusicPortable(key string, shared bool) func() {
	portablePublishMu.Lock()
	entry := portablePublishLocks[key]
	if entry == nil {
		entry = &portablePublishLock{}
		portablePublishLocks[key] = entry
	}
	entry.users++
	portablePublishMu.Unlock()

	var lock sync.Locker = &entry.mu
	if shared {
		lock = entry.mu.RLocker()
	}
	lock.Lock()
	return func() {
		lock.Unlock()
		portablePublishMu.Lock()
		entry.users--
		if entry.users == 0 {
			delete(portablePublishLocks, key)
		}
		portablePublishMu.Unlock()
	}
}

func (s *server) writeMusicPortable(ctx context.Context, library string, folders map[string]bool) (int, error) {
	// Full exports own the library. Partial exports share it and lock folders in order before reading.
	defer lockMusicPortable(library, folders != nil)()
	names := slices.Sorted(maps.Keys(folders))
	for _, folder := range names {
		defer lockMusicPortable(library+"\x00"+folder, false)()
	}
	prefix := ""
	if len(names) == 1 && names[0] != "." {
		prefix = names[0] + "/"
	}
	// Mirror musicAlbumFolder for clean paths. Under C collation, include ſ and K
	// explicitly for Go's case folding of disc/disk. Leave noncanonical paths to filepath.Dir below.
	rows, err := s.db.Query(ctx, `SELECT t.id,t.relative_path,t.size_bytes,t.mtime_ns,t.lyrics,t.metadata,coalesce(m.overrides,'{}'),t.cover_path,h.sha256
	 FROM tracks t LEFT JOIN music_metadata m ON m.track_id=t.id LEFT JOIN music_portable_hashes h ON h.track_id=t.id AND h.size_bytes=t.size_bytes AND h.mtime_ns=t.mtime_ns
	 WHERE t.library_id=$1 AND NOT t.trashed AND t.relative_path NOT LIKE 'gdrive/%'
	 AND ($2::text[] IS NULL OR t.relative_path ~ '(^/|//|(^|/)\.\.?/)'
	      OR (starts_with(t.relative_path,$3) AND coalesce(nullif(regexp_replace(t.relative_path COLLATE "C",
	          '(?i)(^|/)((cd|di[sſ][ckK]|碟)[ _-]*[0-9]+/)?[^/]*$', ''), ''), '.') = ANY($2)))
	 AND t.metadata->>'status'='available' ORDER BY t.relative_path`, library, names, prefix)
	if err != nil {
		return 0, err
	}
	values, err := pgx.CollectRows(rows, pgx.RowToStructByPos[portableMusicExportRow])
	if err != nil {
		return 0, err
	}
	storage, release, _, err := s.musicStorageRoot(ctx, library)
	if err != nil {
		return 0, err
	}
	defer release()
	group := map[string][]portableMusicExportRow{}
	for _, t := range values {
		folder := musicAlbumFolder(t.Path)
		if folders == nil || folders[folder] {
			group[folder] = append(group[folder], t)
		}
	}
	count := 0
	for folder, tracks := range group {
		if err := s.writeMusicPortableFolder(ctx, storage, folder, tracks); err != nil {
			return count, err
		}
		count++
	}
	for folder := range folders {
		if len(group[folder]) == 0 {
			dir := filepath.Join(folder, portableDir)
			if err := storage.Remove(filepath.Join(dir, "manifest.json")); err != nil && !errors.Is(err, fs.ErrNotExist) {
				return count, err
			}
			if err := pruneMusicPortableAssets(storage, dir, nil); err != nil {
				return count, err
			}
			// Leave unrecognized files and referenced imported artwork in place.
			_ = storage.Remove(dir)
		}
	}
	return count, nil
}

func portableLyricsText(value normalizedPluginLyrics) []byte {
	var out strings.Builder
	for _, line := range value.Lines {
		if line.Time != nil {
			ms := *line.Time
			fmt.Fprintf(&out, "[%02d:%02d.%03d]", ms/60000, ms/1000%60, ms%1000)
		}
		out.WriteString(line.Text)
		out.WriteByte('\n')
	}
	return []byte(out.String())
}

func (s *server) writeMusicPortableFolder(ctx context.Context, storage *os.Root, folder string, tracks []portableMusicExportRow) error {
	folder = filepath.Join(folder, portableDir)
	entries := []map[string]any{}
	assets := map[string]bool{}
	type coverEntry struct {
		entry  map[string]any
		digest string
		data   []byte
	}
	covers := []coverEntry{}
	manifest := object{"schema": musicPortableType}
	for _, t := range tracks {
		digest, err := s.portableMusicDigest(ctx, storage, t)
		if err != nil {
			if errors.Is(err, fs.ErrNotExist) {
				continue
			}
			return err
		}
		entry := musicPortableFields(t.Metadata)
		entry["sha256"] = digest
		locked := []string{}
		for name := range t.Overrides {
			if _, ok := entry[name]; ok {
				locked = append(locked, name)
			}
		}
		sort.Strings(locked)
		entry["locked_fields"] = locked
		var lyrics normalizedPluginLyrics
		if json.Unmarshal(t.Lyrics, &lyrics) == nil && lyrics.valid() && portableLyricsSafe(lyrics) {
			name := "lyrics/" + digest + ".lrc"
			payload := portableLyricsText(lyrics)
			if len(payload) <= portableDataLimit {
				if err := publishPortableAsset(storage, filepath.Join(folder, name), payload); err != nil {
					return err
				}
				entry["lyric_file"], assets[name] = name, true
			}
			if lyrics.Kind == "synced" {
				name = "lyrics/" + digest + ".json"
				bundle := struct {
					Schema string `json:"schema"`
					normalizedPluginLyrics
				}{lyricsPortableType, lyrics}
				bundle.Source = "wildstring-sidecar"
				data, err := json.Marshal(bundle)
				if err != nil {
					return err
				}
				if len(data) <= portableDataLimit {
					if err := publishPortableAsset(storage, filepath.Join(folder, name), data); err != nil {
						return err
					}
					entry["lyric_bundle_file"], assets[name] = name, true
				}
			}
		}
		if t.Cover != nil {
			coverStorage := storage
			if strings.HasPrefix(*t.Cover, "provider-covers/") {
				coverStorage = s.media
			}
			if raw, err := readPortableAsset(coverStorage, *t.Cover, 8<<20); err == nil {
				if cover, err := normalizedPicture(raw, 1400, false); err == nil {
					covers = append(covers, coverEntry{entry, digest, cover})
				}
			}
		}
		entries = append(entries, entry)
	}
	if len(entries) == 0 {
		return nil
	}
	commonCover := len(covers) == len(entries)
	for _, cover := range covers {
		commonCover = commonCover && bytes.Equal(cover.data, covers[0].data)
	}
	var albumCover []byte
	if commonCover {
		albumCover = covers[0].data
	}
	for _, cover := range covers {
		if commonCover {
			break
		}
		name := "covers/" + cover.digest + ".jpg"
		sum := sha256.Sum256(cover.data)
		if err := publishPortableAsset(storage, filepath.Join(folder, name), cover.data); err != nil {
			return err
		}
		cover.entry["cover_file"], cover.entry["cover_sha256"], assets[name] = name, hex.EncodeToString(sum[:]), true
	}
	if len(albumCover) > 0 {
		if err := publishPortableAsset(storage, filepath.Join(folder, "cover.jpg"), albumCover); err != nil {
			return err
		}
		hash := sha256.Sum256(albumCover)
		manifest["cover_file"], manifest["cover_sha256"] = "cover.jpg", hex.EncodeToString(hash[:])
		assets["cover.jpg"] = true
	}
	manifest["tracks"] = entries
	data, err := json.MarshalIndent(manifest, "", "  ")
	if err != nil {
		return err
	}
	if len(data) > portableDataLimit {
		return failure(409, "sidecar_manifest_too_large")
	}
	if err := publishPortableAsset(storage, filepath.Join(folder, "manifest.json"), data); err != nil {
		return err
	}
	return pruneMusicPortableAssets(storage, folder, assets)
}

func pruneMusicPortableAssets(storage *os.Root, folder string, assets map[string]bool) error {
	for _, sub := range []string{"lyrics", "covers"} {
		children, err := fs.ReadDir(storage.FS(), filepath.Join(folder, sub))
		if err != nil && !errors.Is(err, fs.ErrNotExist) {
			return err
		}
		for _, child := range children {
			ext := filepath.Ext(child.Name())
			known := (sub == "lyrics" && (ext == ".lrc" || ext == ".json")) || (sub == "covers" && ext == ".jpg")
			if known && child.Type().IsRegular() && portableDigest.MatchString(strings.TrimSuffix(child.Name(), ext)) && !assets[sub+"/"+child.Name()] {
				if err := storage.Remove(filepath.Join(folder, sub, child.Name())); err != nil && !errors.Is(err, fs.ErrNotExist) {
					return err
				}
			}
		}
		if assets == nil && err == nil {
			_ = storage.Remove(filepath.Join(folder, sub))
		}
	}
	if !assets["cover.jpg"] {
		if err := storage.Remove(filepath.Join(folder, "cover.jpg")); err != nil && !errors.Is(err, fs.ErrNotExist) {
			return err
		}
	}
	return nil
}

func (s *server) portableMusicDigest(ctx context.Context, storage *os.Root, t portableMusicExportRow) (string, error) {
	file, err := storage.Open(t.Path)
	if err != nil {
		return "", err
	}
	defer file.Close()
	before, err := file.Stat()
	if err != nil {
		return "", err
	}
	if !before.Mode().IsRegular() || before.Size() != t.Size || before.ModTime().UnixNano() != t.Mtime {
		return "", failure(409, "track_changed")
	}
	if t.Hash != nil {
		return *t.Hash, nil
	}
	hash := sha256.New()
	if _, err := io.Copy(hash, file); err != nil {
		return "", err
	}
	after, err := file.Stat()
	if err != nil || after.Size() != before.Size() || !after.ModTime().Equal(before.ModTime()) {
		return "", failure(409, "track_changed")
	}
	value := hex.EncodeToString(hash.Sum(nil))
	_, err = s.db.Exec(ctx, `INSERT INTO music_portable_hashes VALUES($1,$2,$3,$4) ON CONFLICT(track_id)
	 DO UPDATE SET size_bytes=excluded.size_bytes,mtime_ns=excluded.mtime_ns,sha256=excluded.sha256`, t.ID, t.Size, t.Mtime, value)
	return value, err
}

func (s *server) refreshMusicPortable(ctx context.Context, ids ...string) {
	files, err := s.db.Query(ctx, "SELECT library_id,relative_path FROM tracks WHERE id=ANY($1) AND relative_path NOT LIKE 'gdrive/%'", ids)
	if err != nil {
		return
	}
	type target struct{ Library, Path string }
	targets, err := pgx.CollectRows(files, pgx.RowToStructByPos[target])
	if err != nil {
		return
	}
	libraries := map[string]map[string]bool{}
	for _, item := range targets {
		if libraries[item.Library] == nil {
			libraries[item.Library] = map[string]bool{}
		}
		libraries[item.Library][musicAlbumFolder(item.Path)] = true
	}
	for id, paths := range libraries {
		if _, err := s.writeMusicPortable(ctx, id, paths); err != nil {
			s.diagnosticEmit(ctx, "WARNING", "music.sidecar.export_failed", "", object{}, err)
		}
	}
}

type musicPortablePrevious struct {
	Observed      map[string]any  `json:"observed"`
	Locks         map[string]any  `json:"locks"`
	Lyrics        json.RawMessage `json:"lyrics"`
	AppliedLyrics bool            `json:"applied_lyrics"`
	Cover         *string         `json:"cover"`
	CoverSource   any             `json:"cover_source"`
	AppliedCover  string          `json:"applied_cover"`
}

func applyImportedMusicPortable(ctx context.Context, tx pgx.Tx, media, id string, incoming *musicPortable) error {
	var old string
	var original musicPortablePrevious
	err := tx.QueryRow(ctx, "SELECT fingerprint,previous FROM music_portable_imports WHERE track_id=$1", id).Scan(&old, &original)
	if err != nil && !errors.Is(err, pgx.ErrNoRows) {
		return err
	}
	if old == "" && incoming == nil {
		return nil
	}
	var signature string
	if incoming != nil {
		data, err := json.Marshal(incoming)
		if err != nil {
			return err
		}
		digest := sha256.Sum256(data)
		signature = hex.EncodeToString(digest[:])
		if signature == old {
			return nil
		}
	}
	var path string
	var metadata []byte
	var currentLyrics json.RawMessage
	var currentCover *string
	err = tx.QueryRow(ctx, "SELECT relative_path,metadata,lyrics,cover_path FROM tracks WHERE id=$1 FOR UPDATE", id).
		Scan(&path, &metadata, &currentLyrics, &currentCover)
	if err != nil {
		return err
	}
	version, observed, overrides, err := loadMetadataEdit(ctx, tx, id)
	if err != nil {
		return err
	}
	if old != "" {
		for key, value := range original.Observed {
			observed[key] = value
		}
		for key, value := range original.Locks {
			if saved, ok := overrides[key]; ok {
				main, _ := json.Marshal(saved)
				prior, _ := json.Marshal(value)
				if bytes.Equal(main, prior) {
					delete(overrides, key)
				}
			}
		}
		if original.AppliedLyrics && providerMetadata(currentLyrics)["source"] == "wildstring-sidecar" {
			if _, err := tx.Exec(ctx, "UPDATE tracks SET lyrics=$2,lyrics_version=lyrics_version+1 WHERE id=$1", id, original.Lyrics); err != nil {
				return err
			}
			currentLyrics = original.Lyrics
		}
		if currentCover != nil && original.AppliedCover == *currentCover {
			if _, err := tx.Exec(ctx, `UPDATE tracks SET cover_path=$2, metadata=metadata||
			 jsonb_build_object('has_cover',$2::text IS NOT NULL,'cover_source',$3::jsonb) WHERE id=$1`, id, original.Cover, original.CoverSource); err != nil {
				return err
			}
			currentCover = original.Cover
		}
	}
	next := musicPortablePrevious{Observed: map[string]any{}, Locks: map[string]any{}}
	if incoming != nil {
		for key, value := range incoming.Fields {
			next.Observed[key], observed[key] = observed[key], value
		}
		for key, value := range incoming.Locked {
			if _, exists := overrides[key]; !exists {
				next.Locks[key], overrides[key] = value, value
			}
		}
		if incoming.Lyrics != nil {
			var protected bool
			if err := tx.QueryRow(ctx, `SELECT EXISTS(SELECT 1 FROM go_lyric_locks WHERE track_id=$1 AND locked)
			 OR EXISTS(SELECT 1 FROM music_lyric_overrides WHERE track_id=$1)`, id).Scan(&protected); err != nil {
				return err
			}
			source := providerMetadata(currentLyrics)["source"]
			if !protected && source != "online" && source != "user" {
				next.Lyrics, next.AppliedLyrics = currentLyrics, true
				if _, err := tx.Exec(ctx, "UPDATE tracks SET lyrics=$2,lyrics_version=lyrics_version+1 WHERE id=$1", id, incoming.Lyrics); err != nil {
					return err
				}
			}
		}
		coverSource := providerMetadata(metadata)["cover_source"]
		if old != "" && original.AppliedCover != "" {
			coverSource = original.CoverSource
		}
		if len(incoming.Cover) > 0 && coverSource != "online" && coverSource != "manual" {
			root, err := os.OpenRoot(media)
			if err != nil {
				return err
			}
			defer root.Close()
			hash := sha256.Sum256(incoming.Cover)
			next.Cover, next.CoverSource = currentCover, coverSource
			next.AppliedCover = filepath.Join(musicAlbumFolder(path), portableDir, "imported-"+hex.EncodeToString(hash[:])+".jpg")
			if err := publishPortableAsset(root, next.AppliedCover, incoming.Cover); err != nil {
				return err
			}
			if _, err := tx.Exec(ctx, `UPDATE tracks SET cover_path=$2,metadata=metadata||'{"cover_source":"wildstring-sidecar","has_cover":true}'::jsonb WHERE id=$1`,
				id, next.AppliedCover); err != nil {
				return err
			}
		}
	}
	if len(next.Observed) > 0 || len(original.Observed) > 0 {
		if _, err := tx.Exec(ctx, `INSERT INTO music_metadata(track_id,version,observed,overrides) VALUES($1,$2,$3,$4)
		 ON CONFLICT(track_id) DO UPDATE SET observed=excluded.observed`, id, version, observed, overrides); err != nil {
			return err
		}
		if _, err := saveMetadataEdit(ctx, tx, id, version, overrides, trackRecord{RelativePath: path}); err != nil {
			return err
		}
	}
	if incoming == nil {
		_, err = tx.Exec(ctx, "DELETE FROM music_portable_imports WHERE track_id=$1", id)
	} else {
		_, err = tx.Exec(ctx, `INSERT INTO music_portable_imports VALUES($1,$2,$3) ON CONFLICT(track_id)
		 DO UPDATE SET fingerprint=excluded.fingerprint,previous=excluded.previous`, id, signature, next)
	}
	return err
}
