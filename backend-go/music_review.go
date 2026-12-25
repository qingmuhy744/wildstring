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
	"os/exec"
	"path/filepath"
	"strings"
	"time"

	"github.com/jackc/pgx/v5"
)

type musicReview struct {
	ID, Library, SourceID, Path, Hash, Stage, State string
	Size, Mtime                                     int64
	Version                                         int
	Metadata, Overrides                             map[string]any
	Issues                                          []string
}

func musicReviewDoc(item musicReview) object {
	return object{"id": item.ID, "source_path": item.Path, "state": item.State, "metadata": item.Metadata, "overrides": item.Overrides, "issues": item.Issues, "version": item.Version, "can_approve": item.State == "review"}
}
func readMusicReview(row pgx.Row) (musicReview, error) {
	var item musicReview
	err := row.Scan(&item.ID, &item.Library, &item.SourceID, &item.Path, &item.Size, &item.Mtime, &item.Hash, &item.Stage, &item.State, &item.Version, &item.Metadata, &item.Overrides, &item.Issues)
	return item, err
}

const musicReviewColumns = `id,library_id,source_id,source_path,source_size,source_mtime,source_sha256,stage_root,state,version,metadata,overrides,issues`

func (s *server) stageMusicReview(ctx context.Context, source *os.Root, library, sourceID, name string, info os.FileInfo, cue *musicCue) (*musicReview, error) {
	f, err := source.Open(name)
	if err != nil {
		return nil, err
	}
	defer f.Close()
	format := strings.TrimPrefix(strings.ToLower(filepath.Ext(name)), ".")
	var probe probeResult
	if native, nativeErr := probeAudioNative(f, info.Size(), format); nativeErr == nil {
		probe = native.toProbeResult()
		_, _ = f.Seek(0, io.SeekStart)
	} else {
		_, _ = f.Seek(0, io.SeekStart)
		probeCtx, cancel := context.WithTimeout(ctx, 15*time.Second)
		defer cancel()
		cmd := exec.CommandContext(probeCtx, "ffprobe", "-v", "error", "-show_format", "-of", "json", "/dev/fd/3")
		cmd.ExtraFiles = []*os.File{f}
		raw, err := cmd.Output()
		if err != nil {
			return nil, errors.New("audio_probe_failed")
		}
		if err = json.Unmarshal(raw, &probe); err != nil {
			return nil, err
		}
		_, _ = f.Seek(0, io.SeekStart)
	}
	tags := readMusicAudioTags(f, format, probe.Format.Tags)
	title, album := tags.first("title"), tags.first("album")
	artists, albumArtists := tags.artistLists()
	if cue != nil {
		if title == "" {
			title = cue.Songs[0].Title
		}
		if len(artists) == 0 && cue.Songs[0].Artist != "" {
			artists = []string{cue.Songs[0].Artist}
		}
		if len(albumArtists) == 0 && cue.Artist != "" {
			albumArtists = []string{cue.Artist}
		}
		if album == "" {
			album = cue.Title
		}
	}
	issues := []string{}
	if title == "" {
		issues = append(issues, "missing_title")
		title = strings.TrimSuffix(filepath.Base(name), filepath.Ext(name))
	}
	if len(artists) == 0 {
		artists = albumArtists
	}
	if len(artists) == 0 {
		issues = append(issues, "missing_artists")
	}
	if album == "" {
		issues = append(issues, "missing_album")
	}
	if cue == nil && musicAlbumArtistAmbiguous(ctx, source, name, tags) {
		issues = append(issues, "album_artist_ambiguous")
	}
	if len(issues) == 0 {
		return nil, nil
	}
	// A portable manifest can supply fields absent from the audio tags.
	var portableFields map[string]any
	if _, err := source.Lstat(filepath.Join(musicAlbumFolder(name), portableDir, "manifest.json")); err == nil {
		if _, err = f.Seek(0, io.SeekStart); err != nil {
			return nil, err
		}
		hash := sha256.New()
		if _, err = io.Copy(hash, f); err != nil {
			return nil, err
		}
		if portable := readMusicPortable(source, name, hex.EncodeToString(hash.Sum(nil))); portable != nil {
			fields := portable.Fields
			portableFields = fields
			remaining := []string{}
			for _, issue := range issues {
				resolved := false
				switch issue {
				case "missing_title":
					value, _ := fields["title"].(string)
					resolved = strings.TrimSpace(value) != ""
				case "missing_album":
					value, _ := fields["album"].(string)
					resolved = strings.TrimSpace(value) != ""
				case "missing_artists":
					value, _ := fields["artists"].([]string)
					resolved = len(value) > 0
				case "album_artist_ambiguous":
					value, _ := fields["album_artists"].([]string)
					resolved = len(value) > 0
				}
				if !resolved {
					remaining = append(remaining, issue)
				}
			}
			if len(remaining) == 0 {
				return nil, nil
			}
			issues = remaining
		}
	}
	if _, err = f.Seek(0, io.SeekStart); err != nil {
		return nil, err
	}
	id := importID(sourceID, name)
	rootPath := filepath.Join(s.media.Name(), "intake", "music", id)
	if err = os.MkdirAll(rootPath, 0700); err != nil {
		return nil, err
	}
	temp, err := os.CreateTemp(rootPath, ".stage-*")
	if err != nil {
		return nil, err
	}
	defer os.Remove(temp.Name())
	hash := sha256.New()
	_, copyErr := io.Copy(io.MultiWriter(temp, hash), f)
	syncErr := temp.Sync()
	closeErr := temp.Close()
	if err = errors.Join(copyErr, syncErr, closeErr); err != nil {
		return nil, err
	}
	after, err := f.Stat()
	if err != nil || after.Size() != info.Size() || after.ModTime().UnixNano() != info.ModTime().UnixNano() {
		return nil, errors.New("source_changed")
	}
	digest := hex.EncodeToString(hash.Sum(nil))
	stageDir := filepath.Join(rootPath, digest)
	target := filepath.Join(stageDir, filepath.FromSlash(name))
	if err = os.MkdirAll(filepath.Dir(target), 0700); err != nil {
		return nil, err
	}
	if err = os.Link(temp.Name(), target); err != nil && !errors.Is(err, os.ErrExist) {
		return nil, err
	}
	if err = copyMusicSidecars(source, filepath.Dir(target), target, name, nil); err != nil {
		return nil, err
	}
	if portableFields != nil {
		stage, err := os.OpenRoot(stageDir)
		if err != nil {
			return nil, err
		}
		folder := filepath.Join(musicAlbumFolder(name), portableDir)
		for _, asset := range []struct {
			name  string
			limit int64
		}{
			{"manifest.json", portableDataLimit}, {"cover.jpg", 8 << 20},
			{filepath.Join("lyrics", digest+".lrc"), portableDataLimit}, {filepath.Join("lyrics", digest+".json"), portableDataLimit},
			{filepath.Join("covers", digest+".jpg"), 8 << 20},
		} {
			data, readErr := readPortableAsset(source, filepath.Join(folder, asset.name), asset.limit)
			if readErr == nil {
				if err = publishPortableAsset(stage, filepath.Join(folder, asset.name), data); err != nil {
					stage.Close()
					return nil, err
				}
			}
		}
		stage.Close()
	}
	metadata := object{"title": title, "artists": artists, "album": album, "album_artists": albumArtists, "track_number": nil, "disc_number": nil}
	for key, value := range portableFields {
		metadata[key] = value
	}
	stageRelative, err := filepath.Rel(s.media.Name(), stageDir)
	if err != nil {
		return nil, err
	}
	_, err = s.db.Exec(ctx, `INSERT INTO music_intake_reviews(id,library_id,source_id,source_path,source_size,source_mtime,source_sha256,stage_root,state,metadata,issues) VALUES($1,$2,$3,$4,$5,$6,$7,$8,'review',$9,$10) ON CONFLICT(source_id,source_path) DO UPDATE SET source_size=excluded.source_size,source_mtime=excluded.source_mtime,source_sha256=excluded.source_sha256,stage_root=excluded.stage_root,state='review',version=music_intake_reviews.version+1,metadata=excluded.metadata,overrides='{}'::jsonb,issues=excluded.issues,updated_at=now()`, id, library, sourceID, name, info.Size(), info.ModTime().UnixNano(), digest, stageRelative, metadata, issues)
	if err != nil {
		return nil, err
	}
	item, err := readMusicReview(s.db.QueryRow(ctx, "SELECT "+musicReviewColumns+" FROM music_intake_reviews WHERE id=$1", id))
	return &item, err
}
func (s *server) approveMusicIntake(w http.ResponseWriter, r *http.Request, u user) error {
	if err := musicDeletePermission(u); err != nil {
		return err
	}
	library, err := s.selectedMusicLibrary(r, u)
	if err != nil {
		return err
	}
	var body struct {
		Version   int             `json:"version"`
		Overrides json.RawMessage `json:"overrides"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	decoder := json.NewDecoder(strings.NewReader(string(body.Overrides)))
	decoder.UseNumber()
	var overrides map[string]any
	if err := decoder.Decode(&overrides); err != nil || overrides == nil {
		return failure(422, "invalid_metadata")
	}
	ctx := r.Context()
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	doc, err := s.approveMusicIntakeTx(ctx, tx, r, u, r.PathValue("item"), library, body.Version, overrides)
	if err != nil {
		return err
	}
	if err = tx.Commit(ctx); err != nil {
		return err
	}
	writeJSON(w, 200, doc)
	return nil
}

func (s *server) approveMusicIntakeTx(ctx context.Context, tx pgx.Tx, r *http.Request, u user, itemID, library string, version int, overrides map[string]any) (object, error) {
	if err := musicDeletePermission(u); err != nil {
		return nil, err
	}
	if err := validateMusicOverrides(overrides); err != nil {
		return nil, err
	}
	var allowed bool
	if err := tx.QueryRow(ctx, `SELECT EXISTS(SELECT 1 FROM libraries l WHERE `+allowedLibrary+` AND l.id=$3)`, u.ID, u.Profile, library).Scan(&allowed); err != nil {
		return nil, err
	}
	if !allowed {
		return nil, failure(404, "library_not_found")
	}
	r = r.Clone(ctx)
	r.Header = r.Header.Clone()
	r.Header.Set("X-Wildstring-Library", library)
	item, err := readMusicReview(tx.QueryRow(ctx, "SELECT "+musicReviewColumns+" FROM music_intake_reviews WHERE id=$1 AND library_id=$2 FOR UPDATE", itemID, library))
	if errors.Is(err, pgx.ErrNoRows) {
		return nil, failure(404, "intake_not_found")
	}
	if err != nil {
		return nil, err
	}
	if item.Version != version || item.State != "review" {
		return nil, failure(409, "metadata_version_conflict")
	}
	effective := map[string]any{}
	for k, v := range item.Metadata {
		effective[k] = v
	}
	for k, v := range overrides {
		effective[k] = v
	}
	title, _ := effective["title"].(string)
	album, _ := effective["album"].(string)
	if strings.TrimSpace(title) == "" || strings.TrimSpace(album) == "" || len(stringList(effective["artists"])) == 0 {
		return nil, failure(422, "metadata_incomplete")
	}
	for _, issue := range item.Issues {
		if issue == "album_artist_ambiguous" && len(stringList(effective["album_artists"])) == 0 {
			return nil, failure(422, "intake_album_artist_required")
		}
	}
	var root string
	if err = tx.QueryRow(ctx, "SELECT root FROM music_sources WHERE id=$1 AND library_id=$2", item.SourceID, library).Scan(&root); err != nil {
		return nil, failure(409, "source_changed")
	}
	if _, err = s.resolveMusicSource(r, u, item.SourceID, filepath.ToSlash(filepath.Dir(item.Path))); err != nil {
		return nil, failure(409, "source_changed")
	}
	source, err := os.OpenRoot(root)
	if err != nil {
		return nil, failure(409, "source_changed")
	}
	f, err := source.Open(item.Path)
	if err != nil {
		source.Close()
		return nil, failure(409, "source_changed")
	}
	info, err := f.Stat()
	if err != nil || info.Size() != item.Size || info.ModTime().UnixNano() != item.Mtime {
		f.Close()
		source.Close()
		return nil, failure(409, "source_changed")
	}
	hash := sha256.New()
	_, err = io.Copy(hash, f)
	f.Close()
	source.Close()
	if err != nil || hex.EncodeToString(hash.Sum(nil)) != item.Hash {
		return nil, failure(409, "source_changed")
	}
	stage, err := s.media.OpenRoot(item.Stage)
	if err != nil {
		return nil, failure(409, "intake_snapshot_changed")
	}
	validStage := matchesMusicReviewStage(stage, item)
	stage.Close()
	if !validStage {
		return nil, failure(409, "intake_snapshot_changed")
	}
	job, err := agentID()
	if err != nil {
		return nil, err
	}
	_, err = tx.Exec(ctx, `UPDATE music_intake_reviews SET state='approved',version=version+1,overrides=$2,updated_at=now() WHERE id=$1`, item.ID, overrides)
	if err != nil {
		return nil, err
	}
	_, err = tx.Exec(ctx, `INSERT INTO music_jobs(id,library_id,user_id,kind,full_scan,source_id,source_path) VALUES($1,$2,$3,'import',false,$4,$5)`, job, library, u.ID, item.SourceID, item.Path)
	if err != nil {
		return nil, failure(409, "library_busy")
	}
	item.State = "approved"
	item.Version++
	item.Overrides = overrides
	return musicReviewDoc(item), nil
}

func matchesMusicReviewSource(source *os.Root, item musicReview) bool {
	f, err := source.Open(item.Path)
	if err != nil {
		return false
	}
	defer f.Close()
	info, err := f.Stat()
	if err != nil || info.Size() != item.Size || info.ModTime().UnixNano() != item.Mtime {
		return false
	}
	digest := sha256.New()
	if _, err := io.Copy(digest, f); err != nil {
		return false
	}
	after, err := f.Stat()
	return err == nil && after.Size() == item.Size && after.ModTime().UnixNano() == item.Mtime && hex.EncodeToString(digest.Sum(nil)) == item.Hash
}

func matchesMusicReviewStage(stage *os.Root, item musicReview) bool {
	f, err := stage.Open(item.Path)
	if err != nil {
		return false
	}
	defer f.Close()
	before, err := f.Stat()
	if err != nil || !before.Mode().IsRegular() || before.Size() != item.Size {
		return false
	}
	hash := sha256.New()
	if _, err = io.Copy(hash, f); err != nil {
		return false
	}
	after, err := f.Stat()
	return err == nil && before.Size() == after.Size() && before.ModTime().Equal(after.ModTime()) && hex.EncodeToString(hash.Sum(nil)) == item.Hash
}
