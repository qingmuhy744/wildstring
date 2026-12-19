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
	"os/exec"
	"path/filepath"
	"strconv"
	"strings"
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

func importMusic(ctx context.Context, db *pgxpool.Pool, mediaDir, library, sourceDir string) error {
	var found bool
	if err := db.QueryRow(ctx, "SELECT EXISTS(SELECT 1 FROM libraries WHERE id=$1 AND enabled)", library).Scan(&found); err != nil {
		return err
	}
	if !found {
		return errors.New("target library does not exist or is disabled")
	}
	mediaDir, err := filepath.EvalSymlinks(mediaDir)
	if err != nil {
		return err
	}
	sourceDir, err = filepath.EvalSymlinks(sourceDir)
	if err != nil {
		return err
	}
	mediaDir, err = filepath.Abs(mediaDir)
	if err != nil {
		return err
	}
	sourceDir, err = filepath.Abs(sourceDir)
	if err != nil {
		return err
	}
	within := func(root, path string) bool {
		rel, err := filepath.Rel(root, path)
		return err == nil && rel != ".." && !strings.HasPrefix(rel, ".."+string(filepath.Separator))
	}
	if within(mediaDir, sourceDir) || within(sourceDir, mediaDir) {
		return errors.New("import source and managed media directories must be separate")
	}
	source, err := os.OpenRoot(sourceDir)
	if err != nil {
		return err
	}
	defer source.Close()
	if _, err := exec.LookPath("ffprobe"); err != nil {
		return err
	}
	managed := filepath.Join(mediaDir, "imported", importID(library))
	if err := os.MkdirAll(managed, 0700); err != nil {
		return err
	}
	var imported, failed int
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
		if err := importTrack(ctx, db, source, mediaDir, managed, library, sourceDir, name, format, importOverrides{}); err != nil {
			failed++
			fmt.Fprintf(os.Stderr, "import %q: %v\n", name, err)
		} else {
			imported++
		}
		return nil
	})
	fmt.Printf("Imported %d tracks, %d failures\n", imported, failed)
	if err != nil {
		return err
	}
	if failed > 0 {
		return errors.New("one or more tracks could not be imported")
	}
	return nil
}

type importOverrides struct {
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
	in, err := source.Open(name)
	if err != nil {
		return err
	}
	defer in.Close()
	before, err := in.Stat()
	if err != nil {
		return err
	}
	temp, err := os.CreateTemp(managed, ".import-*."+format)
	if err != nil {
		return err
	}
	defer os.Remove(temp.Name())
	digest := sha256.New()
	_, copyError := io.Copy(io.MultiWriter(temp, digest), in)
	syncError := temp.Sync()
	closeError := temp.Close()
	if err := errors.Join(copyError, syncError, closeError); err != nil {
		return err
	}
	after, err := in.Stat()
	if err != nil {
		return err
	}
	if before.Size() != after.Size() || !before.ModTime().Equal(after.ModTime()) {
		return errors.New("source changed during import")
	}
	identityName := name
	if overrides.identityName != "" {
		identityName = overrides.identityName
	}
	id := importID(library, sourceDir, identityName)
	if overrides.identityID != "" {
		id = overrides.identityID
	}
	sourceDigest := hex.EncodeToString(digest.Sum(nil))
	filename := id + "-" + sourceDigest + "." + format
	portable := readMusicPortable(source, name, sourceDigest)
	var existing string
	var sourceHash *string
	err = db.QueryRow(ctx, "SELECT relative_path,source_sha256 FROM tracks WHERE id=$1", id).Scan(&existing, &sourceHash)
	if err == nil {
		if (sourceHash != nil && *sourceHash != sourceDigest) || (sourceHash == nil && filepath.Base(existing) != filename) {
			return errors.New("source_content_conflict")
		}
		managedRoot, err := os.OpenRoot(media)
		if err != nil {
			return err
		}
		defer managedRoot.Close()
		f, err := managedRoot.Open(existing)
		if err != nil {
			return errors.New("managed_copy_missing")
		}
		f.Close()
		tx, err := db.Begin(ctx)
		if err != nil {
			return err
		}
		defer tx.Rollback(ctx)
		if err := applyImportedMusicPortable(ctx, tx, media, id, portable); err != nil {
			return err
		}
		return tx.Commit(ctx)
	}
	if !errors.Is(err, pgx.ErrNoRows) {
		return err
	}
	probeCtx, cancel := context.WithTimeout(ctx, 15*time.Second)
	defer cancel()
	output, err := exec.CommandContext(probeCtx, "ffprobe", "-v", "error", "-show_format", "-show_streams", "-of", "json", temp.Name()).Output()
	if err != nil {
		return fmt.Errorf("read audio metadata: %w", err)
	}
	var info probeResult
	if err := json.Unmarshal(output, &info); err != nil {
		return err
	}
	duration, err := strconv.ParseFloat(info.Format.Duration, 64)
	if err != nil || !(duration > 0 && duration <= 86_400) {
		return errors.New("invalid audio duration")
	}
	var channels, rate int
	var codec string
	for _, stream := range info.Streams {
		if stream.Type == "audio" {
			channels = stream.Channels
			codec = stream.Codec
			rate, _ = strconv.Atoi(stream.SampleRate)
			break
		}
	}
	if channels <= 0 {
		return errors.New("no valid audio stream")
	}
	tagFile, err := os.Open(temp.Name())
	if err != nil {
		return err
	}
	tags := readMusicAudioTags(tagFile, format, info.Format.Tags)
	tagFile.Close()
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
	albumID := ""
	if album != "" {
		albumID = importID(library, normalize(album), normalize(strings.Join(albumArtists, " ")))
	}
	final := filepath.Join(managed, filename)
	if overrides.hardlinkSource != nil {
		original, err := overrides.hardlinkSource.Open(name)
		if err != nil {
			return err
		}
		defer original.Close()
		stat, err := original.Stat()
		if err != nil || !stat.Mode().IsRegular() {
			return errors.New("source_changed")
		}
		hash := sha256.New()
		if _, err := io.Copy(hash, original); err != nil {
			return err
		}
		after, err := original.Stat()
		if err != nil || stat.Size() != after.Size() || !stat.ModTime().Equal(after.ModTime()) || hex.EncodeToString(hash.Sum(nil)) != sourceDigest {
			return errors.New("source_changed")
		}
		if err := safeBookHardlink(overrides.hardlinkSource, name, final, original); err != nil {
			return err
		}
	} else if err := os.Link(temp.Name(), final); err != nil && !errors.Is(err, fs.ErrExist) {
		return err
	}
	if err := copyMusicSidecars(source, managed, final, name); err != nil {
		return err
	}
	finalInfo, err := os.Stat(final)
	if err != nil {
		return err
	}
	relative, err := filepath.Rel(media, final)
	if err != nil {
		return err
	}
	bitrate, _ := strconv.Atoi(info.Format.BitRate)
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
		"duration_ms": int64(duration * 1000), "format": format, "codec": codec, "sample_rate": rate, "channels": channels, "bitrate_kbps": bitrate / 1000,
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
		return err
	}
	var coverPath any
	cover, coverSource, err := importMusicCover(ctx, source, temp.Name(), managed, media, name, info)
	if err != nil {
		return err
	}
	if cover != "" {
		coverPath = cover
		metadata["has_cover"] = true
		metadata["cover_source"] = coverSource
	}
	var lyrics any
	if sidecar != nil {
		lyrics = sidecar
	}
	tx, err := db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	_, err = tx.Exec(ctx, `INSERT INTO tracks(id,library_id,relative_path,size_bytes,mtime_ns,sort_key,search_text,metadata,lyrics,cover_path,source_sha256)
		VALUES($1,$2,$3,$4,$5,$6,$7,$8,$9,$10,$11) ON CONFLICT(id) DO UPDATE SET relative_path=excluded.relative_path,
		size_bytes=excluded.size_bytes,mtime_ns=excluded.mtime_ns,sort_key=excluded.sort_key,search_text=excluded.search_text,
		metadata=jsonb_set(excluded.metadata,'{added_at}',tracks.metadata->'added_at'),lyrics=CASE WHEN tracks.lyrics->>'source'='online' OR excluded.lyrics IS NULL THEN tracks.lyrics ELSE excluded.lyrics END,cover_path=excluded.cover_path`,
		id, library, relative, finalInfo.Size(), finalInfo.ModTime().UnixNano(), browseSortKey(title),
		normalize(strings.Join(searchTerms, " ")), metadata, lyrics, coverPath, sourceDigest)
	if err != nil {
		return err
	}
	if _, err := tx.Exec(ctx, "DELETE FROM track_artists WHERE track_id=$1", id); err != nil {
		return err
	}
	for field, role := range metadataArrays {
		if role == "" {
			continue
		}
		names, _ := metadata[field].([]string)
		for _, name := range names {
			artistID := importID("artist", normalize(name))
			if _, err := tx.Exec(ctx, `INSERT INTO artists VALUES($1,$2,$3,$4) ON CONFLICT DO NOTHING`, artistID, name, browseSortKey(name), normalize(name)); err != nil {
				return err
			}
			if _, err := tx.Exec(ctx, `INSERT INTO track_artists VALUES($1,$2,$3) ON CONFLICT DO NOTHING`, id, artistID, role); err != nil {
				return err
			}
		}
	}
	if portable != nil {
		if err := applyImportedMusicPortable(ctx, tx, media, id, portable); err != nil {
			return err
		}
	}
	if overrides.review != nil || (portable != nil && (overrides.artist != "" || overrides.album != "")) {
		version, _, combined, err := loadMetadataEdit(ctx, tx, id)
		if err != nil {
			return err
		}
		if overrides.artist != "" {
			combined["artists"], combined["artist_credit"] = artistNames, artist
		}
		if overrides.album != "" {
			combined["album"] = album
		}
		for key, value := range overrides.review {
			combined[key] = value
		}
		if _, err := saveMetadataEdit(ctx, tx, id, version, combined, trackRecord{RelativePath: relative}); err != nil {
			return err
		}
	}
	finish, err := organizeImportedMusic(ctx, tx, media, library, id, relative, sourceDigest)
	if err != nil {
		return err
	}
	if err = tx.Commit(ctx); err != nil {
		finish(false)
		return err
	}
	finish(true)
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
			origin := "sidecar"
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
	roots, err := s.prepareMusicSources(r, input, "")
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
	target := s.media.Name()
	if managedRoot != "" {
		target = managedRoot
	}
	if mode == "hardlink" {
		if err := s.preflightMusicHardlink(target, roots); err != nil {
			return err
		}
	}
	enabled := input.Enabled == nil || *input.Enabled
	defaultAccess := input.DefaultAccess != nil && *input.DefaultAccess
	id := importID(input.Name, time.Now().UTC().Format(time.RFC3339Nano))
	tx, err := s.db.Begin(r.Context())
	if err != nil {
		return err
	}
	defer tx.Rollback(r.Context())
	if _, err := tx.Exec(r.Context(), "INSERT INTO libraries(id,name,enabled,default_access) VALUES($1,$2,$3,$4)", id, input.Name, enabled, defaultAccess); err != nil {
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
	writeJSON(w, 201, localLibraryDocument(id, input.Name, enabled, defaultAccess, 1, target, mode, roots, input.PausedSourceRoots))
	return nil
}
