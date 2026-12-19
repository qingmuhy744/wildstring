package main

import (
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"strconv"
	"strings"

	"github.com/jackc/pgx/v5"
	"golang.org/x/text/cases"
	"golang.org/x/text/unicode/norm"
)

const allowedLibrary = `l.enabled AND ($2='owner' OR EXISTS (
	SELECT 1 FROM user_library_access a WHERE a.library_id=l.id AND a.user_id=$1))`
const visibleTracks = `
	SELECT t.*, coalesce(p.loved,false) AS loved, coalesce(p.play_count,0) AS play_count,
		coalesce(p.listened_ms,0) AS listened_ms,p.last_played_at,p.loved_at
	FROM tracks t JOIN libraries l ON l.id=t.library_id
	LEFT JOIN user_track_state p ON p.track_id=t.id AND p.user_id=$1
	WHERE ` + allowedLibrary + ` AND NOT t.trashed AND ($3='' OR l.id=$3)`
const trackJSON = `metadata || jsonb_build_object('id',id,'library_id',library_id,
	'loved',loved,'play_count',play_count,'listened_ms',listened_ms,'last_played_at',last_played_at)`

func selectedLibrary(r *http.Request) string {
	id := r.Header.Get("X-Wildstring-Library")
	if id == "" {
		id = r.URL.Query().Get("library_id")
	}
	if id == "all" {
		return ""
	}
	return id
}

func catalogArgs(r *http.Request, u user) []any {
	return []any{u.ID, u.Profile, selectedLibrary(r)}
}

func normalize(value string) string {
	return cases.Fold().String(norm.NFKC.String(strings.TrimSpace(value)))
}

func (s *server) libraries(w http.ResponseWriter, r *http.Request, u user) error {
	rows, err := s.db.Query(r.Context(), `SELECT jsonb_build_object('id',l.id,'name',l.name,'enabled',l.enabled,'version',l.version,
		'storage_backend',CASE WHEN d.library_id IS NULL THEN 'local' ELSE 'gdrive' END) ||
		CASE WHEN $2='owner' THEN jsonb_build_object('default_access',l.default_access,'sources',coalesce((SELECT jsonb_agg(jsonb_build_object('id',ms.id,'root',ms.root,'watch_enabled',CASE WHEN ms.watch_enabled THEN 1 ELSE 0 END) ORDER BY ms.root) FROM music_sources ms WHERE ms.library_id=l.id),'[]'::jsonb),
			'storage_mode',coalesce(st.mode,'copy'),'managed_root',coalesce(nullif(st.managed_root,''),$4::text),'remote',CASE WHEN d.library_id IS NOT NULL THEN
			jsonb_build_object('collection','music','library_id',l.id,'account_id',d.account_id,
				'root_folder_name',d.root_folder_name,'last_synced_at',d.last_synced_at,
				'cache_max_mb',d.cache_max_mb,'cache_used_bytes',COALESCE((SELECT SUM(size_bytes) FROM drive_media_cache c WHERE c.collection='music' AND c.library_id=l.id),0),'scope_mode',a.scope_mode,
				'account_status',a.status,'last_error',a.last_error) END) ELSE '{}'::jsonb END
		FROM libraries l LEFT JOIN music_library_storage st ON st.library_id=l.id LEFT JOIN drive_music_libraries d ON d.library_id=l.id
		LEFT JOIN drive_accounts a ON a.id=d.account_id WHERE (`+allowedLibrary+`) OR ($2='owner' AND $3)
		ORDER BY l.name,l.id`, u.ID, u.Profile, r.URL.Query().Get("include_disabled") == "true", s.media.Name())
	if err != nil {
		return err
	}
	items, err := collectJSON(rows)
	if err != nil {
		return err
	}
	writeJSON(w, 200, items)
	return nil
}

func collectJSON(rows pgx.Rows) ([]json.RawMessage, error) {
	defer rows.Close()
	items := []json.RawMessage{}
	for rows.Next() {
		var item json.RawMessage
		if err := rows.Scan(&item); err != nil {
			return nil, err
		}
		items = append(items, item)
	}
	return items, rows.Err()
}

func pageValues(r *http.Request, max int) (int, int, error) {
	q := r.URL.Query()
	limit, offset := 50, 0
	for key, value := range map[string]*int{"limit": &limit, "offset": &offset} {
		if raw := q.Get(key); raw != "" {
			parsed, err := strconv.Atoi(raw)
			if err != nil || parsed < 0 || (key == "limit" && (parsed == 0 || parsed > max)) {
				return 0, 0, failure(422, "invalid_pagination")
			}
			*value = parsed
		}
	}
	return limit, offset, nil
}

func page(items any, total, limit, offset int) object {
	return object{"items": items, "total": total, "limit": limit, "offset": offset}
}

func (s *server) catalogQuery(r *http.Request, u user, kind string) (string, string, []any, error) {
	q := r.URL.Query()
	query := normalize(q.Get("q"))
	if len([]rune(query)) > 256 {
		return "", "", nil, failure(422, "invalid_query")
	}
	artistID := r.PathValue("artist")
	if artistID == "" {
		artistID = q.Get("artist_id")
	}
	albumID := r.PathValue("album")
	if albumID == "" {
		albumID = q.Get("album_id")
	}
	role := q.Get("role")
	switch role {
	case "", "artist", "album_artist", "vocalist", "lyricist", "composer", "arranger":
	default:
		return "", "", nil, failure(422, "invalid_role")
	}
	args := append(catalogArgs(r, u), query, artistID, albumID, role, q.Get("include_unavailable") == "true", q.Get("played_only") == "true")
	ctes := `WITH visible AS (` + visibleTracks + `), matched AS (
		SELECT v.* FROM visible v
		WHERE ($8 OR v.metadata->>'status'='available') AND (NOT $9 OR v.last_played_at IS NOT NULL)
		AND ($6='' OR v.metadata->>'album_id'=$6)
		AND ($5='' OR EXISTS (SELECT 1 FROM track_artists ta WHERE ta.track_id=v.id AND ta.artist_id=$5 AND ($7='' OR ta.role=$7)))
	)`
	var listing string
	switch kind {
	case "tracks":
		listing = `SELECT id,sort_key,metadata,library_id,loved,
			play_count,listened_ms,last_played_at,(metadata->>'duration_ms')::bigint AS duration_ms,
			(metadata->>'disc_number')::int AS disc,(metadata->>'track_number')::int AS number,
			metadata->>'added_at' AS added_at
			FROM matched WHERE strpos(search_text,$4)>0`
	case "albums":
		listing = `SELECT metadata->>'album_id' AS id,min(metadata->>'album_sort_key') AS sort_key,
			jsonb_build_object('id',metadata->>'album_id','title',coalesce(nullif(min(metadata->>'album'),''),'未命名专辑'),
			'artists',(array_agg(metadata->'album_artists' ORDER BY id))[1],
			'track_count',count(*),'duration_ms',sum((metadata->>'duration_ms')::bigint),
			'cover_track_id',(array_agg(id ORDER BY (metadata->>'has_cover')::boolean DESC NULLS LAST,id))[1]) AS document,
			sum(play_count) AS play_count,sum(listened_ms) AS listened_ms,max(last_played_at) AS last_played_at,
			sum((metadata->>'duration_ms')::bigint) AS duration_ms,count(*) AS track_count,
			max(metadata->>'added_at') AS added_at,max(metadata->>'release_date') AS release_date
			FROM matched WHERE coalesce(metadata->>'album_id','')<>'' AND metadata->>'album' IS NOT NULL
			GROUP BY metadata->>'album_id'
			HAVING $4='' OR bool_or(strpos(search_text,$4)>0)`
	case "artists":
		listing = `SELECT a.id,a.sort_key,jsonb_build_object('id',a.id,'name',a.name,
			'track_count',count(*),'album_count',count(DISTINCT nullif(v.metadata->>'album_id','')),
			'duration_ms',sum((v.metadata->>'duration_ms')::bigint),
			'cover_track_id',(array_agg(v.id ORDER BY (v.metadata->>'has_cover')::boolean DESC NULLS LAST,v.id))[1]) AS document
			FROM artists a JOIN (SELECT DISTINCT track_id,artist_id FROM track_artists WHERE $7='' OR role=$7) ta ON ta.artist_id=a.id
			JOIN matched v ON v.id=ta.track_id WHERE strpos(a.search_text,$4)>0 GROUP BY a.id`
	default:
		return "", "", nil, failure(422, "invalid_browse_kind")
	}
	if artistID != "" || albumID != "" {
		var exists bool
		err := s.db.QueryRow(r.Context(), ctes+` SELECT EXISTS(SELECT 1 FROM matched WHERE $4::text IS NOT NULL)`,
			args...).Scan(&exists)
		if err != nil {
			return "", "", nil, err
		}
		if !exists {
			code := "album_not_found"
			if artistID != "" {
				code = "artist_not_found"
			}
			return "", "", nil, failure(404, code)
		}
	}
	return ctes, listing, args, nil
}

func catalogOrder(r *http.Request, kind string) (string, error) {
	q := r.URL.Query()
	sort, order := q.Get("sort"), q.Get("order")
	if order != "" && order != "asc" && order != "desc" {
		return "", failure(422, "invalid_sort")
	}
	var column string
	switch {
	case sort == "" || sort == "title":
		if kind == "tracks" && (r.PathValue("album") != "" || q.Get("album_id") != "") {
			return "coalesce(disc,1),coalesce(number,2147483647),sort_key COLLATE \"C\",id", nil
		}
		column = `sort_key COLLATE "C"`
	case kind != "artists" && (sort == "play_count" || sort == "listened_ms" || sort == "last_played_at"):
		column = sort
	case kind == "albums" && (sort == "release_date" || sort == "added_at" || sort == "track_count"):
		column = sort
	default:
		return "", failure(422, "invalid_sort")
	}
	if order == "" {
		order = "desc"
		if sort == "" || sort == "title" {
			order = "asc"
		}
	}
	return column + " " + order + " NULLS LAST,sort_key COLLATE \"C\",id", nil
}

func (s *server) listCatalog(w http.ResponseWriter, r *http.Request, u user, kind string) error {
	max := 100
	if kind == "tracks" {
		max = 200
	}
	limit, offset, err := pageValues(r, max)
	if err != nil {
		return err
	}
	ctes, listing, args, err := s.catalogQuery(r, u, kind)
	if err != nil {
		return err
	}
	order, err := catalogOrder(r, kind)
	if err != nil {
		return err
	}
	var total int
	var items []json.RawMessage
	if kind == "tracks" {
		err = s.db.QueryRow(r.Context(), ctes+`, listed AS (`+listing+`), paged AS (
			SELECT id,library_id,metadata,loved,play_count,listened_ms,last_played_at,
				row_number() OVER(ORDER BY `+order+`) AS position
			FROM listed
		) SELECT (SELECT count(*) FROM listed),coalesce(jsonb_agg(`+trackJSON+` ORDER BY position),'[]'::jsonb)
		FROM paged WHERE position>$10 AND position<=$10::bigint+$11::bigint`, append(args, offset, limit)...).Scan(&total, &items)
	} else {
		err = s.db.QueryRow(r.Context(), ctes+`, listed AS (`+listing+`), numbered AS (
			SELECT document,row_number() OVER(ORDER BY `+order+`) AS position FROM listed
		) SELECT (SELECT count(*) FROM listed),coalesce(jsonb_agg(document ORDER BY position),'[]'::jsonb)
		FROM numbered WHERE position>$10 AND position<=$10::bigint+$11::bigint`, append(args, offset, limit)...).Scan(&total, &items)
	}
	if err != nil {
		return err
	}
	writeJSON(w, 200, page(items, total, limit, offset))
	return nil
}

func (s *server) tracks(w http.ResponseWriter, r *http.Request, u user) error {
	return s.listCatalog(w, r, u, "tracks")
}

func (s *server) albums(w http.ResponseWriter, r *http.Request, u user) error {
	return s.listCatalog(w, r, u, "albums")
}

func (s *server) artists(w http.ResponseWriter, r *http.Request, u user) error {
	return s.listCatalog(w, r, u, "artists")
}

func (s *server) catalogDetail(w http.ResponseWriter, r *http.Request, u user, kind, id string) error {
	ctes, listing, args, err := s.catalogQuery(r, u, kind)
	if err != nil {
		return err
	}
	var item json.RawMessage
	err = s.db.QueryRow(r.Context(), ctes+` SELECT document FROM (`+listing+`) d WHERE id=$10`, append(args, id)...).Scan(&item)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(404, strings.TrimSuffix(kind, "s")+"_not_found")
	}
	if err != nil {
		return err
	}
	writeJSON(w, 200, item)
	return nil
}

func (s *server) album(w http.ResponseWriter, r *http.Request, u user) error {
	return s.catalogDetail(w, r, u, "albums", r.PathValue("album"))
}

func (s *server) artist(w http.ResponseWriter, r *http.Request, u user) error {
	return s.catalogDetail(w, r, u, "artists", r.PathValue("artist"))
}

type queryable interface {
	QueryRow(context.Context, string, ...any) pgx.Row
}

type trackRecord struct {
	LibraryID    string
	Metadata     json.RawMessage
	Lyrics       json.RawMessage
	RelativePath string
	Size         int64
	Mtime        int64
	CoverPath    *string
	Status       string
	Format       string
	Duration     int64
}

func findTrack(ctx context.Context, db queryable, args []any, id string) (trackRecord, error) {
	var track trackRecord
	err := db.QueryRow(ctx, `WITH visible AS (`+visibleTracks+`) SELECT `+trackJSON+`,lyrics,
		relative_path,size_bytes,mtime_ns,cover_path,metadata->>'status',metadata->>'format',library_id,
		(metadata->>'duration_ms')::bigint FROM visible WHERE id=$4`, append(args, id)...).
		Scan(&track.Metadata, &track.Lyrics, &track.RelativePath, &track.Size, &track.Mtime, &track.CoverPath, &track.Status, &track.Format, &track.LibraryID, &track.Duration)
	if errors.Is(err, pgx.ErrNoRows) {
		return track, failure(404, "track_not_found")
	}
	return track, err
}

func (s *server) track(w http.ResponseWriter, r *http.Request, u user) error {
	t, err := findTrack(r.Context(), s.db, catalogArgs(r, u), r.PathValue("track"))
	if err != nil {
		return err
	}
	writeJSON(w, 200, t.Metadata)
	return nil
}

func (s *server) browseIndex(w http.ResponseWriter, r *http.Request, u user) error {
	kind := r.URL.Query().Get("kind")
	if r.URL.Query().Has("album_id") || (kind == "artists" && r.URL.Query().Has("artist_id")) {
		return failure(400, "browse_index_not_supported")
	}
	ctes, listing, args, err := s.catalogQuery(r, u, kind)
	if err != nil {
		return err
	}
	rows, err := s.db.Query(r.Context(), ctes+` SELECT sort_key FROM (`+listing+`) d ORDER BY sort_key COLLATE "C",id`, args...)
	if err != nil {
		return err
	}
	defer rows.Close()
	type group struct {
		Key    string `json:"key"`
		Offset *int   `json:"offset"`
		Count  int    `json:"count"`
	}
	groups := make([]group, len(browseKeys))
	for i, k := range browseKeys {
		groups[i] = group{Key: k}
	}
	total := 0
	for rows.Next() {
		var key string
		if err := rows.Scan(&key); err != nil {
			return err
		}
		bucket := browseBucketIndex(key)
		if groups[bucket].Offset == nil {
			start := total
			groups[bucket].Offset = &start
		}
		groups[bucket].Count++
		total++
	}
	if err := rows.Err(); err != nil {
		return err
	}
	writeJSON(w, 200, object{"kind": kind, "total": total, "groups": groups})
	return nil
}
