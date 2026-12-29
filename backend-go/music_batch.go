package main

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"io/fs"
	"net/http"
	"sort"
	"strings"

	"github.com/jackc/pgx/v5"
)

type musicBatchRow struct {
	id, path            string
	metadata, overrides map[string]any
	version             int
	track               trackRecord
	custom              bool
}
type musicQueryRows interface {
	Query(context.Context, string, ...any) (pgx.Rows, error)
}

func loadMusicBatch(ctx context.Context, db musicQueryRows, u user, scope, album, folder string) ([]musicBatchRow, error) {
	rows, err := db.Query(ctx, `WITH visible AS (`+visibleTracks+`) SELECT v.id,v.relative_path,v.metadata,coalesce(m.version,1),coalesce(m.overrides,'{}'::jsonb),v.size_bytes,v.mtime_ns,v.cover_path,v.library_id,coalesce(v.metadata->>'status',''),coalesce(v.metadata->>'format',''),(v.metadata->>'duration_ms')::bigint,EXISTS(SELECT 1 FROM music_cover_overrides c WHERE c.track_id=v.id),(EXISTS(SELECT FROM user_library_access a WHERE a.library_id=v.library_id AND a.user_id=$1 AND a.role IN ('editor','manager'))) FROM visible v LEFT JOIN music_metadata m ON m.track_id=v.id WHERE v.metadata->>'status'='available' AND ($4='' OR v.metadata->>'album_id'=$4) AND ($5='' OR `+musicParentSQL+`=$5) ORDER BY (v.metadata->>'disc_number')::int NULLS FIRST,(v.metadata->>'track_number')::int NULLS LAST,v.relative_path,v.id`, u.ID, u.Profile, scope, album, folder)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	out := []musicBatchRow{}
	for rows.Next() {
		var item musicBatchRow
		var editable bool
		var data, over []byte
		err := rows.Scan(&item.id, &item.path, &data, &item.version, &over, &item.track.Size, &item.track.Mtime, &item.track.CoverPath, &item.track.LibraryID, &item.track.Status, &item.track.Format, &item.track.Duration, &item.custom, &editable)
		if err != nil {
			return nil, err
		}
		if len(out) > 0 && out[0].track.LibraryID != item.track.LibraryID {
			return nil, failure(422, "library_required")
		}
		if !editable {
			return nil, failure(403, "metadata_write_required")
		}
		if err = json.Unmarshal(data, &item.metadata); err != nil {
			return nil, err
		}
		if err = json.Unmarshal(over, &item.overrides); err != nil {
			return nil, err
		}
		item.track.Metadata = data
		item.track.RelativePath = item.path
		out = append(out, item)
	}
	return out, rows.Err()
}
func musicMembership(rows []musicBatchRow) string {
	ids := []string{}
	for _, row := range rows {
		ids = append(ids, row.id)
	}
	sort.Strings(ids)
	data, _ := json.Marshal(ids)
	sum := sha256.Sum256(data)
	return hex.EncodeToString(sum[:])
}
func stringList(value any) []string {
	out := []string{}
	switch items := value.(type) {
	case []string:
		return items
	case []any:
		for _, v := range items {
			if s, ok := v.(string); ok {
				out = append(out, s)
			}
		}
	}
	return out
}
func stringField(m map[string]any, key string) string { v, _ := m[key].(string); return v }
func (row musicBatchRow) customCover() *string {
	if row.custom || stringField(row.metadata, "cover_source") == "online" {
		return row.track.CoverPath
	}
	return nil
}

func musicBatchTrack(row musicBatchRow) object {
	return object{"track_id": row.id, "title": row.metadata["title"], "album": row.metadata["album"], "album_artists": stringList(row.metadata["album_artists"]), "artists": stringList(row.metadata["artists"]), "track_number": row.metadata["track_number"], "disc_number": row.metadata["disc_number"], "metadata_version": row.version, "metadata": row.metadata, "overrides": row.overrides, "has_cover": row.track.CoverPath != nil, "custom_cover": row.customCover()}
}
func musicGroupSummary(rows []musicBatchRow, folder string) object {
	albums, artists, genres := map[string]bool{}, map[string]bool{}, map[string]bool{}
	tracks := []object{}
	discs := map[int]bool{}
	discTotal := 1
	var cover any
	custom := false
	for _, row := range rows {
		tracks = append(tracks, musicBatchTrack(row))
		if album := stringField(row.metadata, "album"); album != "" {
			albums[album] = true
		}
		for _, artist := range stringList(row.metadata["album_artists"]) {
			artists[artist] = true
		}
		for _, genre := range stringList(row.metadata["genres"]) {
			genres[genre] = true
		}
		if disc, ok := row.metadata["disc_number"].(float64); ok && disc > 0 {
			discs[int(disc)] = true
			if int(disc) > discTotal {
				discTotal = int(disc)
			}
		}
		if n, ok := row.metadata["disc_total"].(float64); ok && int(n) > discTotal {
			discTotal = int(n)
		}
		if cover == nil && row.track.CoverPath != nil {
			cover = row.id
		}
		custom = custom || row.custom || stringField(row.metadata, "cover_source") == "online"
	}
	sortedKeys := func(m map[string]bool) []string {
		keys := []string{}
		for k := range m {
			keys = append(keys, k)
		}
		sort.Strings(keys)
		return keys
	}
	as, ars, gs := sortedKeys(albums), sortedKeys(artists), sortedKeys(genres)
	if cover == nil && len(rows) > 0 {
		cover = rows[0].id
	}
	discList := []int{}
	for disc := range discs {
		discList = append(discList, disc)
	}
	sort.Ints(discList)
	if len(discList) == 0 {
		discList = []int{1}
	}
	result := object{"folder": folder, "track_count": len(rows), "tracks": tracks, "album_variants": as, "album_artist_variants": ars, "warning": len(as) > 1 || len(ars) > 1}
	if len(rows) > 0 {
		m := rows[0].metadata
		title := stringField(m, "album")
		if len(as) == 1 {
			title = as[0]
		}
		result["album_id"] = stringField(m, "album_id")
		result["membership"] = musicMembership(rows)
		result["primary_title"] = title
		result["primary_artists"] = ars
		result["cover_track_id"] = cover
		result["has_custom_cover"] = custom
		result["release_date"] = stringField(m, "release_date")
		result["original_date"] = stringField(m, "original_date")
		result["label"] = stringField(m, "label")
		result["catalog_number"] = stringField(m, "catalog_number")
		result["description"] = stringField(m, "description")
		result["disc_total"] = discTotal
		result["discs"] = discList
		result["genres"] = gs
	}
	return result
}
func (s *server) registerMusicBatch(mux *http.ServeMux) {
	mux.HandleFunc("GET /api/v1/manage/metadata/albums", s.protected(s.getMusicAlbumMetadata))
	mux.HandleFunc("PUT /api/v1/manage/metadata/albums", s.protected(s.putMusicAlbumMetadata))
	mux.HandleFunc("GET /api/v1/manage/metadata/folders", s.protected(s.getMusicFolderMetadata))
	mux.HandleFunc("PUT /api/v1/manage/metadata/folders/mixed", s.protected(s.setMixedMusicFolder))
	mux.HandleFunc("PUT /api/v1/manage/metadata/folders", s.protected(s.putMusicFolderMetadata))
	mux.HandleFunc("POST /api/v1/manage/albums/{album}/cover", s.protected(s.uploadMusicAlbumCover))
	mux.HandleFunc("DELETE /api/v1/manage/albums/{album}/cover", s.protected(s.removeMusicAlbumCover))
}
func (s *server) getMusicAlbumMetadata(w http.ResponseWriter, r *http.Request, u user) error {
	id := r.URL.Query().Get("album_id")
	if id == "" {
		return failure(422, "invalid_album")
	}
	rows, err := loadMusicBatch(r.Context(), s.db, u, selectedLibrary(r), id, "")
	if err != nil {
		return err
	}
	if len(rows) == 0 {
		return failure(404, "album_not_found")
	}
	var description string
	var version int
	err = s.db.QueryRow(r.Context(), `SELECT description,version FROM music_album_metadata WHERE library_id=$1 AND album_id=$2`, rows[0].track.LibraryID, id).Scan(&description, &version)
	if err != nil && err != pgx.ErrNoRows {
		return err
	}
	summary := musicGroupSummary(rows, "")
	summary["cover_version"] = albumCoverVersion(rows)
	summary["description"] = description
	summary["album_metadata_version"] = version
	writeJSON(w, 200, summary)
	return nil
}

const musicParentSQL = `coalesce(nullif(regexp_replace(v.relative_path,'/?[^/]+$',''),''),'.')`

// Summarize before loading any individual edits. A flat import directory can
// contain the entire library, well above the editable batch size.
func musicFolderSummaries(ctx context.Context, db musicQueryRows, u user, scope, folder string) ([]object, error) {
	rows, err := db.Query(ctx, `WITH visible AS (`+visibleTracks+`), grouped AS (
	  SELECT v.library_id, `+musicParentSQL+` folder, v.id, v.metadata->>'album' album,
	    nullif(v.metadata->>'album_id','') album_id, nullif(v.metadata->'album_artists','null') artists
	  FROM visible v WHERE v.metadata->>'status'='available'
	)
	SELECT g.library_id,g.folder,count(DISTINCT g.id),count(DISTINCT g.album_id),
	  coalesce(array_agg(DISTINCT album ORDER BY album) FILTER (WHERE album<>''),'{}'),
	  coalesce(array_agg(DISTINCT artist ORDER BY artist) FILTER (WHERE artist<>''),'{}'),
	  m.folder IS NOT NULL, a.role IN ('editor','manager')
	FROM grouped g JOIN user_library_access a ON a.library_id=g.library_id AND a.user_id=$1
	LEFT JOIN music_mixed_folders m ON m.library_id=g.library_id AND m.folder=g.folder
	LEFT JOIN LATERAL jsonb_array_elements_text(artists) artist ON true
	WHERE ($4='' OR g.folder=$4) GROUP BY g.library_id,g.folder,m.folder,a.role ORDER BY g.folder`, u.ID, u.Profile, scope, folder)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	items := []object{}
	for rows.Next() {
		var library, path string
		var count, albums int
		var names, artists []string
		var marked, editable bool
		if err := rows.Scan(&library, &path, &count, &albums, &names, &artists, &marked, &editable); err != nil {
			return nil, err
		}
		if scope != "" && scope != library {
			return nil, failure(422, "library_required")
		}
		scope = library
		if !editable {
			return nil, failure(403, "metadata_write_required")
		}
		albums = max(albums, len(names))
		automatic := albums > 10 || count > 200
		mixed := automatic || marked
		items = append(items, object{"folder": path, "track_count": count, "album_count": albums,
			"album_variants": names, "album_artist_variants": artists, "mixed": mixed, "marked_mixed": marked,
			"automatic_mixed": automatic, "warning": !mixed && (len(names) > 1 || len(artists) > 1)})
	}
	return items, rows.Err()
}

func (s *server) getMusicFolderMetadata(w http.ResponseWriter, r *http.Request, u user) error {
	folder := r.URL.Query().Get("folder")
	if folder != "" && !fs.ValidPath(folder) {
		return failure(422, "invalid_folder")
	}
	ctx, scope := r.Context(), selectedLibrary(r)
	items, err := musicFolderSummaries(ctx, s.db, u, scope, folder)
	if err != nil {
		return err
	}
	if folder == "" {
		if r.URL.Query().Get("all") == "true" {
			writeJSON(w, 200, page(items, len(items), len(items), 0))
			return nil
		}
		limit, offset, err := pageValues(r, 200)
		if err != nil {
			return err
		}
		offset = min(offset, len(items))
		writeJSON(w, 200, page(items[offset:min(offset+limit, len(items))], len(items), limit, offset))
		return nil
	}
	if len(items) == 0 {
		writeJSON(w, 200, nil)
		return nil
	}
	detail := items[0]
	tracks := []object{}
	if detail["mixed"] != true {
		rows, err := loadMusicBatch(ctx, s.db, u, scope, "", folder)
		if err != nil {
			return err
		}
		for _, row := range rows {
			tracks = append(tracks, musicBatchTrack(row))
		}
	}
	detail["tracks"] = tracks
	writeJSON(w, 200, detail)
	return nil
}

func (s *server) setMixedMusicFolder(w http.ResponseWriter, r *http.Request, u user) error {
	var body struct {
		Folder string `json:"folder"`
		Mixed  *bool  `json:"mixed"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	if !fs.ValidPath(body.Folder) || body.Mixed == nil {
		return failure(422, "invalid_folder")
	}
	ctx, library := r.Context(), selectedLibrary(r)
	if err := musicManager(ctx, s.db, u, library); err != nil {
		return err
	}
	query := "DELETE FROM music_mixed_folders WHERE library_id=$1 AND folder=$2"
	if *body.Mixed {
		query = `INSERT INTO music_mixed_folders (library_id,folder)
		 SELECT $1,$2 WHERE EXISTS(SELECT FROM tracks v WHERE v.library_id=$1 AND NOT v.trashed
		  AND v.metadata->>'status'='available' AND ` + musicParentSQL + `=$2) ON CONFLICT DO NOTHING`
	}
	if _, err := s.db.Exec(ctx, query, library, body.Folder); err != nil {
		return err
	}
	w.WriteHeader(http.StatusNoContent)
	return nil
}

type musicBatchRequest struct {
	AlbumDescription *string `json:"album_description"`
	AlbumVersion     *int    `json:"album_metadata_version"`
	AlbumID          string  `json:"album_id"`
	Folder           string  `json:"folder"`
	Tracks           []struct {
		TrackID string `json:"track_id"`
		Version int    `json:"version"`
	} `json:"tracks"`
	Overrides json.RawMessage `json:"overrides"`
}

func (s *server) putMusicAlbumMetadata(w http.ResponseWriter, r *http.Request, u user) error {
	return s.putMusicBatch(w, r, u, true)
}
func (s *server) putMusicFolderMetadata(w http.ResponseWriter, r *http.Request, u user) error {
	return s.putMusicBatch(w, r, u, false)
}
func (s *server) putMusicBatch(w http.ResponseWriter, r *http.Request, u user, album bool) error {
	var body musicBatchRequest
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	if (album && body.AlbumID == "") || (!album && (body.Folder == "" || !fs.ValidPath(body.Folder))) || len(body.Tracks) > 1000 {
		return failure(422, "invalid_metadata")
	}
	if !album && (body.AlbumDescription != nil || body.AlbumVersion != nil) {
		return failure(422, "invalid_metadata")
	}
	if body.AlbumDescription != nil && body.Overrides == nil {
		body.Overrides = json.RawMessage("{}")
	}
	decoder := json.NewDecoder(strings.NewReader(string(body.Overrides)))
	decoder.UseNumber()
	var patch map[string]any
	if err := decoder.Decode(&patch); err != nil || patch == nil {
		return failure(422, "invalid_metadata")
	}
	if err := validateMusicOverrides(patch); err != nil {
		return err
	}
	ctx := r.Context()
	tx, err := s.db.BeginTx(ctx, pgx.TxOptions{IsoLevel: pgx.Serializable})
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	queryAlbum, queryFolder := "", ""
	if album {
		queryAlbum = body.AlbumID
	} else {
		queryFolder = body.Folder
		items, err := musicFolderSummaries(ctx, tx, u, selectedLibrary(r), queryFolder)
		if err != nil {
			return err
		}
		if len(items) > 0 && items[0]["mixed"] == true {
			return failure(409, "mixed_folder")
		}
	}
	rows, err := loadMusicBatch(ctx, tx, u, selectedLibrary(r), queryAlbum, queryFolder)
	if err != nil {
		return err
	}
	if len(rows) == 0 {
		if album {
			return failure(404, "album_not_found")
		}
		return failure(404, "folder_not_found")
	}
	if body.AlbumDescription != nil && len(patch) == 0 {
		if err := saveAlbumDescription(ctx, tx, rows[0].track.LibraryID, body.AlbumID, *body.AlbumDescription, body.AlbumVersion, u.ID, "manual", ""); err != nil {
			return err
		}
		if err := tx.Commit(ctx); err != nil {
			return err
		}
		ids := make([]string, len(rows))
		for i, row := range rows {
			ids[i] = row.id
		}
		s.refreshMusicPortable(ctx, ids...)
		writeJSON(w, 200, object{"album_id": body.AlbumID, "updated": 0, "album_ids": []string{body.AlbumID}, "destination_track_count": len(rows), "destination_membership": musicMembership(rows)})
		return nil
	}
	available := map[string]musicBatchRow{}
	for _, row := range rows {
		available[row.id] = row
	}
	if body.Tracks == nil && album {
		for _, row := range rows {
			body.Tracks = append(body.Tracks, struct {
				TrackID string `json:"track_id"`
				Version int    `json:"version"`
			}{row.id, row.version})
		}
	}
	if len(body.Tracks) == 0 {
		return failure(422, "invalid_metadata")
	}
	requested := map[string]int{}
	order := []string{}
	for _, item := range body.Tracks {
		if item.TrackID == "" || item.Version < 1 {
			return failure(422, "invalid_metadata")
		}
		if _, exists := requested[item.TrackID]; exists {
			return failure(422, "invalid_metadata")
		}
		if _, ok := available[item.TrackID]; !ok {
			if album {
				return failure(409, "album_membership_changed")
			}
			return failure(409, "folder_membership_changed")
		}
		requested[item.TrackID] = item.Version
		order = append(order, item.TrackID)
	}
	sorted := append([]string(nil), order...)
	sort.Strings(sorted)
	albumIDs := map[string]string{}
	for _, id := range sorted {
		row := available[id]
		combined := map[string]any{}
		for k, v := range row.overrides {
			combined[k] = v
		}
		for k, v := range patch {
			combined[k] = v
		}
		doc, err := saveMetadataWithHistory(ctx, tx, id, requested[id], combined, row.track, u.ID, "manual", "")
		if err != nil {
			return err
		}
		albumIDs[id], _ = doc["album_id"].(string)
	}
	destinations := []string{}
	seen := map[string]bool{}
	for _, id := range order {
		if !seen[albumIDs[id]] {
			seen[albumIDs[id]] = true
			destinations = append(destinations, albumIDs[id])
		}
	}
	if body.AlbumDescription != nil {
		if len(destinations) != 1 || destinations[0] != body.AlbumID {
			return failure(409, "album_metadata_version_conflict")
		}
		if err := saveAlbumDescription(ctx, tx, rows[0].track.LibraryID, body.AlbumID, *body.AlbumDescription, body.AlbumVersion, u.ID, "manual", ""); err != nil {
			return err
		}
	}
	var count, membership any
	if len(destinations) == 1 && destinations[0] != "" {
		destination, err := loadMusicBatch(ctx, tx, u, selectedLibrary(r), destinations[0], "")
		if err != nil {
			return err
		}
		count = len(destination)
		membership = musicMembership(destination)
	}
	if err = tx.Commit(ctx); err != nil {
		return err
	}
	s.refreshMusicPortable(ctx, order...)
	if album {
		var first any
		if len(destinations) > 0 {
			first = destinations[0]
		}
		writeJSON(w, 200, object{"updated": len(order), "album_id": first, "album_ids": destinations, "destination_track_count": count, "destination_membership": membership})
	} else {
		writeJSON(w, 200, object{"updated": len(order), "folder": body.Folder, "album_variants": []string{}})
	}
	return nil
}
