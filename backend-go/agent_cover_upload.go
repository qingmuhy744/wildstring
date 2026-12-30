package main

import (
	"bytes"
	"context"
	"errors"
	"image/jpeg"
	"io"
	"io/fs"
	"net/http"
	"path/filepath"
	"strings"
	"time"

	"github.com/jackc/pgx/v5"
)

const coverUploadDir = "agent-uploads"

const agentUploadSchema = `
CREATE TABLE IF NOT EXISTS go_agent_upload_assets (
 id text PRIMARY KEY, user_id text NOT NULL REFERENCES users ON DELETE CASCADE, kind text NOT NULL,
 sha256 text NOT NULL, mime_type text NOT NULL, width integer NOT NULL, height integer NOT NULL,
 size_bytes bigint NOT NULL, storage_path text NOT NULL UNIQUE, created_at timestamptz NOT NULL DEFAULT now(),
 expires_at timestamptz NOT NULL DEFAULT now()+interval '24 hours');
CREATE INDEX IF NOT EXISTS go_agent_upload_expiry ON go_agent_upload_assets(expires_at);
`

type coverAsset struct {
	ID      string    `json:"asset_id"`
	SHA     string    `json:"sha256"`
	MIME    string    `json:"mime_type"`
	Width   int       `json:"width"`
	Height  int       `json:"height"`
	Size    int       `json:"size_bytes"`
	Expires time.Time `json:"expires_at"`
}

func readCoverUpload(w http.ResponseWriter, r *http.Request, book bool) ([]byte, error) {
	r.Body = http.MaxBytesReader(w, r.Body, 9<<20)
	if err := r.ParseMultipartForm(1 << 20); err != nil {
		var tooLarge *http.MaxBytesError
		if errors.As(err, &tooLarge) {
			return nil, failure(413, "cover_too_large")
		}
		return nil, failure(422, "invalid_request")
	}
	defer r.MultipartForm.RemoveAll()
	if len(r.MultipartForm.File) != 1 || len(r.MultipartForm.File["file"]) != 1 || r.FormValue("upload_asset_id") != "" {
		return nil, failure(422, "invalid_request")
	}
	file, header, err := r.FormFile("file")
	if err != nil {
		return nil, failure(422, "invalid_request")
	}
	defer file.Close()
	invalid := "invalid_cover"
	if book {
		invalid = "book_image_invalid"
		switch strings.ToLower(filepath.Ext(header.Filename)) {
		case ".jpg", ".jpeg", ".png", ".webp":
		default:
			return nil, failure(422, invalid)
		}
	}
	data, err := io.ReadAll(io.LimitReader(file, (8<<20)+1))
	if err != nil {
		return nil, err
	}
	if len(data) > 8<<20 {
		return nil, failure(413, "cover_too_large")
	}
	// DecodeConfig validates the signature and pixel count before a full decode.
	normalized, err := normalizeBookImage(data, 24_000_000)
	if err != nil {
		return nil, failure(422, invalid)
	}
	return normalized, nil
}

func (s *server) stageCoverAsset(ctx context.Context, u user, data []byte) (coverAsset, error) {
	var asset coverAsset
	cfg, err := jpeg.DecodeConfig(bytes.NewReader(data))
	if err != nil {
		return asset, err
	}
	id, err := agentID()
	if err != nil {
		return asset, err
	}
	path := coverUploadDir + "/" + id + ".jpg"
	if err = publishPortableAsset(s.media, path, data); err != nil {
		return asset, err
	}
	asset = coverAsset{ID: id, SHA: tokenHash(string(data)), MIME: "image/jpeg", Width: cfg.Width, Height: cfg.Height, Size: len(data)}
	err = s.db.QueryRow(ctx, `INSERT INTO go_agent_upload_assets(id,user_id,kind,sha256,mime_type,width,height,size_bytes,storage_path)
 VALUES($1,$2,'cover',$3,$4,$5,$6,$7,$8) RETURNING expires_at`, id, u.ID, asset.SHA, asset.MIME, asset.Width, asset.Height, asset.Size, path).Scan(&asset.Expires)
	if err != nil {
		_ = s.media.Remove(path)
	}
	return asset, err
}

func (s *server) uploadAgentCover(w http.ResponseWriter, r *http.Request, u user) error {
	if r.Header.Get("Authorization") == "" && !agentRoleAllows(u, "media:upload") {
		return failure(403, "permission_required")
	}
	data, err := readCoverUpload(w, r, false)
	if err != nil {
		return err
	}
	asset, err := s.stageCoverAsset(r.Context(), u, data)
	if err != nil {
		return err
	}
	writeJSON(w, 201, asset)
	return nil
}

func (s *server) readCoverAsset(ctx context.Context, u user, id string) ([]byte, error) {
	var path, sha string
	err := s.db.QueryRow(ctx, `SELECT storage_path,sha256 FROM go_agent_upload_assets
 WHERE id=$1 AND user_id=$2 AND kind='cover' AND expires_at>now()`, id, u.ID).Scan(&path, &sha)
	if errors.Is(err, pgx.ErrNoRows) {
		return nil, failure(404, "upload_asset_not_found")
	}
	if err != nil {
		return nil, err
	}
	return s.verifiedCoverImage(path, sha)
}

func (s *server) verifiedCoverImage(path, sha string) ([]byte, error) {
	data, err := s.media.ReadFile(path)
	if err != nil || tokenHash(string(data)) != sha {
		return nil, failure(409, "cover_candidate_changed")
	}
	return data, nil
}

func (s *server) pruneCoverUploads(ctx context.Context, now time.Time) error {
	rows, err := s.db.Query(ctx, `DELETE FROM go_agent_upload_assets WHERE expires_at<=$1 RETURNING storage_path`, now)
	if err != nil {
		return err
	}
	expired, err := pgx.CollectRows(rows, pgx.RowTo[string])
	if err != nil {
		return err
	}
	for _, path := range expired {
		if err = s.media.Remove(path); err != nil && !errors.Is(err, fs.ErrNotExist) {
			return err
		}
	}
	// A crash before INSERT or a cascading account deletion leaves no row.
	entries, err := fs.ReadDir(s.media.FS(), coverUploadDir)
	if err != nil && !errors.Is(err, fs.ErrNotExist) {
		return err
	}
	for _, entry := range entries {
		if err = ctx.Err(); err != nil {
			return err
		}
		if !strings.HasPrefix(entry.Name(), ".stage-") && !providerCoverName.MatchString(entry.Name()) {
			continue
		}
		info, err := entry.Info()
		if err != nil || !info.Mode().IsRegular() || now.Sub(info.ModTime()) <= coverWriteGrace {
			continue
		}
		path := coverUploadDir + "/" + entry.Name()
		var live bool
		if err = s.db.QueryRow(ctx, `SELECT EXISTS(SELECT FROM go_agent_upload_assets WHERE storage_path=$1)`, path).Scan(&live); err != nil {
			return err
		}
		if !live {
			if err = s.media.Remove(path); err != nil && !errors.Is(err, fs.ErrNotExist) {
				return err
			}
		}
	}
	return nil
}

func (s *server) agentPrepareUploadedCover(r *http.Request, u user, title string, p agentCoverPayload, evidence []agentEvidence) (object, error) {
	n := 0
	for _, id := range []string{p.TrackID, p.BookID, p.PodcastID, p.AlbumID} {
		if len([]rune(id)) > 128 {
			return nil, failure(422, "agent_invalid_input")
		}
		if id != "" {
			n++
		}
	}
	if len(p.Targets) > 0 {
		n++
	}
	if n != 1 || len(p.UploadAssetID) > 128 || len([]rune(p.LibraryID)) > 128 || p.SuggestionID != "" || p.SourceTrackID != "" || p.SourceMetadataVersion != 0 {
		return nil, failure(422, "agent_invalid_input")
	}
	if p.MetadataVersion != nil && (*p.MetadataVersion < 1 || p.AlbumID != "" || len(p.Targets) > 0) {
		return nil, failure(422, "agent_invalid_input")
	}
	if err := s.agentRequireScope(r, u, "media:upload"); err != nil {
		return nil, err
	}
	ctx := r.Context()
	data, err := s.readCoverAsset(ctx, u, p.UploadAssetID)
	if err != nil {
		return nil, err
	}
	var targets []agentCoverTarget
	var before object
	if p.BookID != "" || p.PodcastID != "" {
		target, name, err := mediaCoverTarget(ctx, s.db, u.ID, p.LibraryID, p.BookID, p.PodcastID, false)
		if err != nil {
			return nil, err
		}
		targets, before = []agentCoverTarget{target}, object{"title": name}
	} else {
		if p.LibraryID == "" {
			p.LibraryID = selectedLibrary(r)
		}
		ids := []string{}
		if p.TrackID != "" {
			ids = append(ids, p.TrackID)
		}
		expected := map[string]int{}
		for _, target := range p.Targets {
			if target.TrackID == "" || len([]rune(target.TrackID)) > 128 || target.MetadataVersion < 1 || expected[target.TrackID] != 0 {
				return nil, failure(422, "agent_invalid_input")
			}
			ids = append(ids, target.TrackID)
			expected[target.TrackID] = target.MetadataVersion
		}
		targets, before, err = musicCoverTargets(ctx, s.db, u.ID, p.LibraryID, p.AlbumID, ids, false)
		if err != nil {
			return nil, err
		}
		for _, target := range targets {
			if version := expected[target.TrackID]; version != 0 && version != target.MetadataVersion {
				return nil, failure(409, "metadata_version_conflict")
			}
		}
	}
	if p.MetadataVersion != nil && *p.MetadataVersion != targets[0].MetadataVersion {
		return nil, failure(409, "metadata_version_conflict")
	}
	return s.saveUploadedCoverDraft(ctx, u, title, p.UploadAssetID, data, targets, before, evidence)
}

func (s *server) saveUploadedCoverDraft(ctx context.Context, u user, title, asset string, data []byte, targets []agentCoverTarget, before object, evidence []agentEvidence) (object, error) {
	id, err := agentID()
	if err != nil {
		return nil, err
	}
	// A pending draft owns a private snapshot independent of the upload lease.
	path := "provider-covers/" + id + ".jpg"
	if err = publishPortableAsset(s.media, path, data); err != nil {
		return nil, err
	}
	sha := tokenHash(string(data))
	first := targets[0]
	d := agentCoverDraft{Title: title, UploadAssetID: asset, Provider: "upload", SourceTrack: first.TrackID, SourceVersion: first.MetadataVersion, Targets: targets, ImagePath: path, ImageSHA: sha, CandidateDigest: sha}
	before["provider"], before["has_cover"] = "upload", first.HasCover
	doc, err := s.agentStoreCoverDraft(ctx, u, d, before, evidence)
	if err != nil {
		_ = s.media.Remove(path)
	}
	return doc, err
}

// Load and lock one bounded set for album membership, versions and prior artwork.
func musicCoverTargets(ctx context.Context, db musicQueryRows, actor, library, album string, ids []string, lock bool) ([]agentCoverTarget, object, error) {
	query := `SELECT t.id,t.library_id,g.role,coalesce(m.version,1),t.cover_path,coalesce(t.metadata->'cover_source','null'),
 coalesce((t.metadata->>'has_cover')::boolean,false),EXISTS(SELECT FROM music_cover_overrides o WHERE o.track_id=t.id),
 coalesce(t.metadata->>'title',''),coalesce(t.metadata->>'album','')
 FROM tracks t JOIN libraries l ON l.id=t.library_id JOIN user_library_access g ON g.library_id=l.id
 LEFT JOIN music_metadata m ON m.track_id=t.id WHERE g.user_id=$1 AND l.enabled AND ($2='' OR l.id=$2)
 AND NOT t.trashed AND t.metadata->>'status'='available'
 AND (($3<>'' AND t.metadata->>'album_id'=$3) OR ($3='' AND t.id=ANY($4::text[])))
 ORDER BY t.id LIMIT 501`
	if lock {
		query += " FOR UPDATE OF t"
	}
	rows, err := db.Query(ctx, query, actor, library, album, ids)
	if err != nil {
		return nil, nil, err
	}
	defer rows.Close()
	var targets []agentCoverTarget
	var items []object
	before := object{}
	for rows.Next() {
		target := agentCoverTarget{AlbumID: album}
		var member mediaSpace
		var title, albumTitle string
		if err = rows.Scan(&target.TrackID, &target.LibraryID, &member.Role, &target.MetadataVersion, &target.CoverPath, &target.CoverSource, &target.HasCover, &target.HadOverride, &title, &albumTitle); err != nil {
			return nil, nil, err
		}
		if !member.canEdit() {
			return nil, nil, failure(403, "metadata_write_required")
		}
		if len(targets) > 0 && targets[0].LibraryID != target.LibraryID {
			return nil, nil, failure(422, "library_required")
		}
		if !lock {
			if len(targets) == 0 {
				before["track_id"], before["title"] = target.TrackID, title
				if album != "" {
					before["title"] = albumTitle
				}
			}
			items = append(items, object{"track_id": target.TrackID, "title": title})
		}
		targets = append(targets, target)
	}
	if err = rows.Err(); err != nil {
		return nil, nil, err
	}
	if len(targets) > 500 {
		return nil, nil, failure(422, "agent_invalid_input")
	}
	if album != "" && len(targets) == 0 {
		return nil, nil, failure(404, "album_not_found")
	}
	if album == "" && len(targets) != len(ids) {
		return nil, nil, failure(404, "track_not_found")
	}
	before["items"] = items
	return targets, before, nil
}

func mediaCoverTarget(ctx context.Context, db queryable, actor, library, book, podcast string, lock bool) (agentCoverTarget, string, error) {
	target := agentCoverTarget{BookID: book, PodcastID: podcast}
	var title string
	var member mediaSpace
	var count int
	id, missing := book, "book_not_found"
	query := `SELECT t.library_id,g.role,t.metadata_version,t.cover_path,t.title,1,t.cover_path IS NOT NULL
 FROM books t JOIN book_library_grants g USING(library_id)
 WHERE t.id=$1 AND g.user_id=$2 AND ($3='' OR t.library_id=$3) AND t.trashed_at IS NULL`
	if podcast != "" {
		id, missing = podcast, "podcast_not_found"
		query = `SELECT t.library_id,g.role,t.cover_version,t.cover_path,p.title,
 (SELECT count(*) FROM podcast_library_shows m JOIN podcast_library_members a USING(library_id)
 WHERE m.show_id=$1 AND a.user_id=$2 AND a.role IN ('manager','editor') AND ($3='' OR a.library_id=$3)),
 (t.cover_path IS NOT NULL OR coalesce(p.metadata->>'upstream_cover','')<>'' OR p.itunes_id IS NOT NULL
 OR EXISTS(SELECT FROM podcast_show_artwork art WHERE art.show_id=t.show_id))
 FROM podcast_library_shows t JOIN podcast_library_members g USING(library_id) JOIN podcast_shows p ON p.id=t.show_id
 WHERE t.show_id=$1 AND g.user_id=$2 AND ($3='' OR t.library_id=$3)
 ORDER BY (g.role IN ('editor','manager')) DESC,t.library_id LIMIT 1`
	}
	if lock {
		query += " FOR UPDATE OF t"
	}
	err := db.QueryRow(ctx, query, id, actor, library).Scan(&target.LibraryID, &member.Role, &target.MetadataVersion, &target.CoverPath, &title, &count, &target.HasCover)
	if errors.Is(err, pgx.ErrNoRows) {
		return target, "", failure(404, missing)
	}
	if err != nil {
		return target, "", err
	}
	if !member.canEdit() {
		return target, "", failure(403, "permission_denied")
	}
	if count > 1 {
		return target, "", failure(422, "library_required")
	}
	return target, title, nil
}

func validateUploadedCover(ctx context.Context, tx pgx.Tx, draft agentCoverDraft, scope string) error {
	first := draft.Targets[0]
	var current []agentCoverTarget
	if first.TrackID != "" {
		if scope != "" && scope != first.LibraryID {
			return failure(404, "track_not_found")
		}
		tracks, _, err := musicCoverTargets(ctx, tx, draft.UserID, first.LibraryID, first.AlbumID, coverTargetIDs(draft.Targets), true)
		if err != nil {
			return err
		}
		if len(tracks) != len(draft.Targets) {
			return failure(409, "album_membership_changed")
		}
		current = tracks
	} else {
		target, _, err := mediaCoverTarget(ctx, tx, draft.UserID, first.LibraryID, first.BookID, first.PodcastID, true)
		if err != nil {
			return err
		}
		current = []agentCoverTarget{target}
	}
	for i, target := range current {
		saved := draft.Targets[i]
		if target.TrackID != saved.TrackID || target.MetadataVersion != saved.MetadataVersion || !sameOptionalString(target.CoverPath, saved.CoverPath) {
			return failure(409, "metadata_version_conflict")
		}
	}
	return nil
}
