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
	"regexp"
	"strconv"
	"strings"
	"time"

	"github.com/jackc/pgx/v5/pgxpool"
)

type probeResult struct {
	Format struct {
		Duration string            `json:"duration"`
		BitRate  string            `json:"bit_rate"`
		Tags     map[string]string `json:"tags"`
	} `json:"format"`
	Streams []struct {
		Type       string `json:"codec_type"`
		Codec      string `json:"codec_name"`
		Channels   int    `json:"channels"`
		SampleRate string `json:"sample_rate"`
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

type importOverrides struct{ artist, album string }

func importTrack(ctx context.Context, db *pgxpool.Pool, source *os.Root, media, managed, library, sourceDir, name, format string, overrides importOverrides) error {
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
	tags := map[string]string{}
	for key, value := range info.Format.Tags {
		tags[strings.ToLower(key)] = strings.TrimSpace(value)
	}
	title, titleSource := tags["title"], "tag"
	if title == "" {
		title = strings.TrimSuffix(filepath.Base(name), filepath.Ext(name))
		titleSource = "filename"
	}
	artist, albumArtist, album := tags["artist"], tags["album_artist"], tags["album"]
	if overrides.artist != "" {
		artist, albumArtist = overrides.artist, overrides.artist
	}
	if overrides.album != "" {
		album = overrides.album
	}
	if albumArtist == "" {
		albumArtist = artist
	}
	artistNames, albumArtists := []string{}, []string{}
	if artist != "" {
		artistNames = append(artistNames, artist)
	}
	if albumArtist != "" {
		albumArtists = append(albumArtists, albumArtist)
	}
	id := importID(library, sourceDir, name)
	albumID := ""
	if album != "" {
		albumID = importID(library, normalize(album), normalize(albumArtist))
	}
	final := filepath.Join(managed, id+"-"+hex.EncodeToString(digest.Sum(nil))+"."+format)
	if err := os.Link(temp.Name(), final); err != nil && !errors.Is(err, fs.ErrExist) {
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
		value, _, _ := strings.Cut(tags[key], "/")
		if n, err := strconv.Atoi(value); err == nil && n > 0 {
			return n
		}
		return nil
	}
	metadata := object{
		"title": title, "title_source": titleSource, "album": album, "album_id": albumID, "album_sort_key": normalize(album),
		"artists": artistNames, "album_artists": albumArtists, "artist_credit": artist, "album_artist_credit": albumArtist,
		"track_number": number("track"), "disc_number": number("disc"), "track_total": nil, "disc_total": nil,
		"duration_ms": int64(duration * 1000), "format": format, "codec": codec, "sample_rate": rate, "channels": channels, "bitrate_kbps": bitrate / 1000,
		"size_bytes": finalInfo.Size(), "relative_path": name, "status": "available", "has_cover": false, "added_at": time.Now().UTC(),
		"composers": []string{}, "lyricists": []string{}, "arrangers": []string{}, "vocalists": []string{}, "genres": []string{}, "tags": []string{},
		"release_date": nil, "original_date": nil, "external_ids": object{}, "description": "",
	}
	sidecar, err := readSidecar(source, name)
	if err != nil {
		return err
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
	_, err = tx.Exec(ctx, `INSERT INTO tracks(id,library_id,relative_path,size_bytes,mtime_ns,sort_key,search_text,metadata,lyrics)
		VALUES($1,$2,$3,$4,$5,$6,$7,$8,$9) ON CONFLICT(id) DO UPDATE SET relative_path=excluded.relative_path,
		size_bytes=excluded.size_bytes,mtime_ns=excluded.mtime_ns,sort_key=excluded.sort_key,search_text=excluded.search_text,
		metadata=jsonb_set(excluded.metadata,'{added_at}',tracks.metadata->'added_at'),lyrics=CASE WHEN tracks.lyrics->>'source'='online' OR excluded.lyrics IS NULL THEN tracks.lyrics ELSE excluded.lyrics END`,
		id, library, relative, finalInfo.Size(), finalInfo.ModTime().UnixNano(), normalize(title),
		normalize(title+" "+artist+" "+album+" "+albumArtist), metadata, lyrics)
	if err != nil {
		return err
	}
	if _, err := tx.Exec(ctx, "DELETE FROM track_artists WHERE track_id=$1", id); err != nil {
		return err
	}
	for _, credit := range []struct{ name, role string }{{artist, "artist"}, {albumArtist, "album_artist"}} {
		if credit.name == "" {
			continue
		}
		artistID := importID("artist", normalize(credit.name))
		if _, err := tx.Exec(ctx, `INSERT INTO artists VALUES($1,$2,$3,$3) ON CONFLICT DO NOTHING`, artistID, credit.name, normalize(credit.name)); err != nil {
			return err
		}
		if _, err := tx.Exec(ctx, `INSERT INTO track_artists VALUES($1,$2,$3)`, id, artistID, credit.role); err != nil {
			return err
		}
	}
	return tx.Commit(ctx)
}

var lrcTime = regexp.MustCompile(`^\[(\d{1,5}):(\d{2})(?:\.(\d{1,3}))?\]`)

func readSidecar(source *os.Root, name string) (object, error) {
	stem := strings.TrimSuffix(name, filepath.Ext(name))
	for _, extension := range []string{".lrc", ".txt"} {
		file, err := source.Open(stem + extension)
		if errors.Is(err, fs.ErrNotExist) {
			continue
		}
		if err != nil {
			return nil, err
		}
		data, err := io.ReadAll(io.LimitReader(file, 1<<20+1))
		file.Close()
		if err != nil {
			return nil, err
		}
		if len(data) > 1<<20 {
			return nil, errors.New("lyric sidecar is larger than 1 MiB")
		}
		lines := []object{}
		kind := "plain"
		for _, raw := range strings.Split(strings.TrimPrefix(string(data), "\ufeff"), "\n") {
			text := strings.TrimSpace(raw)
			var timeMS any
			if extension == ".lrc" {
				if match := lrcTime.FindStringSubmatch(text); match != nil {
					minutes, _ := strconv.Atoi(match[1])
					seconds, _ := strconv.Atoi(match[2])
					millis, _ := strconv.Atoi((match[3] + "000")[:3])
					timeMS = (minutes*60+seconds)*1000 + millis
					text = strings.TrimSpace(strings.TrimPrefix(text, match[0]))
					kind = "synced"
				}
			}
			if text != "" {
				lines = append(lines, object{"time_ms": timeMS, "text": text})
			}
		}
		if len(lines) > 0 {
			return object{"kind": kind, "source": "sidecar", "lines": lines}, nil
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
	if !input.basicStorage() {
		return failure(501, "go_preview_library_storage_unimplemented")
	}
	enabled := input.Enabled == nil || *input.Enabled
	defaultAccess := input.DefaultAccess != nil && *input.DefaultAccess
	id := importID(input.Name, time.Now().UTC().Format(time.RFC3339Nano))
	if _, err := s.db.Exec(r.Context(), "INSERT INTO libraries(id,name,enabled,default_access) VALUES($1,$2,$3,$4)", id, input.Name, enabled, defaultAccess); err != nil {
		return err
	}
	writeJSON(w, 201, localLibraryDocument(id, input.Name, enabled, defaultAccess, 1, s.media.Name()))
	return nil
}
