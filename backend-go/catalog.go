package main

import (
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"net/url"
	"strconv"
	"strings"

	"github.com/jackc/pgx/v5"
	"golang.org/x/text/cases"
	"golang.org/x/text/unicode/norm"
)

const allowedLibrary = `l.enabled AND EXISTS (
	SELECT FROM user_library_access a JOIN users actor ON actor.id=a.user_id
	WHERE a.library_id=l.id AND a.user_id=$1 AND actor.enabled AND actor.profile=$2)`
const displayedLibrary = allowedLibrary + ` AND EXISTS (SELECT FROM user_library_access g WHERE g.library_id=l.id AND g.user_id=$1 AND g.displayed)`
const visibleTracks = `
	SELECT t.*, coalesce(p.loved,false) AS loved, coalesce(p.play_count,0) AS play_count,
		coalesce(p.listened_ms,0) AS listened_ms,p.last_played_at,p.loved_at
	FROM tracks t JOIN libraries l ON l.id=t.library_id
	LEFT JOIN user_track_state p ON p.track_id=t.id AND p.user_id=$1
	WHERE ` + allowedLibrary + ` AND NOT t.trashed AND ($3='' OR l.id=$3)`

// Personal playlists and direct playback remain authorized when a library is hidden.
const displayedTracks = visibleTracks + ` AND EXISTS (SELECT FROM user_library_access g WHERE g.library_id=l.id AND g.user_id=$1 AND g.displayed)`
const trackJSON = `metadata || jsonb_build_object('id',id,'library_id',library_id,
	'cover_id',music_cover_id(library_id,cover_path),
	'version',metadata->'version','part_number',metadata->'part_number',
	'split_source_id',metadata->'split_source_id','split_children',coalesce(metadata->'split_children','[]'::jsonb),
	'path',coalesce(nullif(metadata->>'relative_path',''),relative_path),
	'label',coalesce(metadata->>'label',''),'catalog_number',coalesce(metadata->>'catalog_number',''),
	'loved',loved,'play_count',play_count,'listened_ms',listened_ms,'last_played_at',last_played_at)`

func selectedLibrary(r *http.Request) string {
	// Explicit requests in library management can target a different library than the browser.
	id := r.URL.Query().Get("library_id")
	if id == "" {
		id = r.Header.Get("X-Wildstring-Library")
	}
	return id
}

func catalogArgs(r *http.Request, u user) []any {
	return []any{u.ID, u.Profile, selectedLibrary(r)}
}

func normalize(value string) string {
	return cases.Fold().String(norm.NFKC.String(strings.TrimSpace(value)))
}

var catalogLikeEscaper = strings.NewReplacer(`\`, `\\`, `%`, `\%`, `_`, `\_`)

func catalogLikePattern(query string) string {
	if query == "" {
		return ""
	}
	return "%" + catalogLikeEscaper.Replace(query) + "%"
}

func (s *server) libraries(w http.ResponseWriter, r *http.Request, u user) error {
	rows, err := s.db.Query(r.Context(), `SELECT jsonb_build_object('id',l.id,'name',l.name,'enabled',l.enabled,'version',l.version,
        'kind','music','role',coalesce(g.role,''),'displayed',coalesce(g.displayed,false),
        'require_confirmation',l.require_confirmation,'storage_mode',coalesce(st.mode,'copy'),
        'storage_backend',CASE WHEN d.library_id IS NULL THEN 'local' ELSE 'gdrive' END) ||
		CASE WHEN $2='owner' THEN jsonb_build_object('sources',coalesce((SELECT jsonb_agg(jsonb_build_object('id',ms.id,'root',ms.root,'watch_enabled',CASE WHEN ms.watch_enabled THEN 1 ELSE 0 END) ORDER BY ms.root) FROM music_sources ms WHERE ms.library_id=l.id),'[]'::jsonb),
			'managed_root',coalesce(nullif(st.managed_root,''),$4::text),'remote',CASE WHEN d.library_id IS NOT NULL THEN
			jsonb_build_object('collection','music','library_id',l.id,'account_id',d.account_id,
				'root_folder_name',d.root_folder_name,'last_synced_at',d.last_synced_at,
				'cache_max_mb',d.cache_max_mb,'cache_used_bytes',COALESCE((SELECT SUM(size_bytes) FROM drive_media_cache c WHERE c.collection='music' AND c.library_id=l.id),0),'scope_mode',a.scope_mode,
				'account_status',a.status,'last_error',a.last_error) END) ELSE '{}'::jsonb END
		FROM libraries l LEFT JOIN user_library_access g ON g.library_id=l.id AND g.user_id=$1 LEFT JOIN music_library_storage st ON st.library_id=l.id LEFT JOIN drive_music_libraries d ON d.library_id=l.id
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

const albumTrackOrder = `coalesce((metadata->>'disc_number')::int,1),(metadata->>'track_number')::int NULLS LAST,
	coalesce((metadata->>'part_number')::int,0),sort_key COLLATE "C",id`

const albumListing = `SELECT metadata->>'album_id' AS id,min(metadata->>'album_sort_key') AS sort_key,
	jsonb_build_object('id',metadata->>'album_id','title',coalesce(nullif(min(metadata->>'album'),''),'未命名专辑'),
	'library_id',(array_agg(library_id ORDER BY (cover_path IS NOT NULL) DESC,` + albumTrackOrder + `))[1],
	'artists',coalesce(nullif((array_agg(metadata->'album_artists' ORDER BY id))[1],'null'::jsonb),'[]'::jsonb),
	'track_count',count(*),'duration_ms',sum((metadata->>'duration_ms')::bigint),
	'cover_track_id',(array_agg(id ORDER BY (cover_path IS NOT NULL) DESC,id))[1],
	'cover_id',(array_agg(music_cover_id(library_id,cover_path) ORDER BY id) FILTER (WHERE cover_path IS NOT NULL))[1],
	'added_at',max(metadata->>'added_at'),
	'release_date',min(nullif(metadata->>'release_date','')),
	'label',CASE WHEN count(DISTINCT nullif(btrim(metadata->>'label'),''))=1 THEN min(nullif(btrim(metadata->>'label'),'')) ELSE '' END) AS document,
	sum(play_count) AS play_count,sum(listened_ms) AS listened_ms,max(last_played_at) AS last_played_at,
	sum((metadata->>'duration_ms')::bigint) AS duration_ms,count(*) AS track_count,
	max(metadata->>'added_at') AS added_at,min(nullif(metadata->>'release_date','')) AS release_date
	FROM matched WHERE coalesce(metadata->>'album_id','')<>'' AND metadata->>'album' IS NOT NULL`

// Facets cover all displayed tracks of the selected albums, even if a single
// artist or a play history filter qualified the album for this page.
const albumFacets = `, facets AS (
	SELECT a.id,
		jsonb_agg(DISTINCT label ORDER BY label) FILTER (WHERE kind='genre') AS genres,
		jsonb_agg(DISTINCT label ORDER BY label) FILTER (WHERE kind='tag') AS tags
	FROM album_page a JOIN tracks t ON t.metadata->>'album_id'=a.id JOIN libraries l ON l.id=t.library_id
	CROSS JOIN LATERAL (
		SELECT 'genre' AS kind,btrim(value) AS label FROM jsonb_array_elements_text(nullif(t.metadata->'genres','null'::jsonb))
		UNION ALL SELECT 'tag',btrim(value) FROM jsonb_array_elements_text(nullif(t.metadata->'tags','null'::jsonb))
	) labels
	WHERE ` + displayedLibrary + ` AND NOT t.trashed AND ($3='' OR l.id=$3)
		AND ($8 OR t.metadata->>'status'='available') AND label<>''
	GROUP BY a.id
)`

const albumDocument = `a.document || jsonb_build_object(
	'genres',coalesce(f.genres,'[]'::jsonb),'tags',coalesce(f.tags,'[]'::jsonb))`

func (s *server) catalogQuery(r *http.Request, u user, kind string) (string, string, []any, error) {
	q := r.URL.Query()
	query := normalize(q.Get("q"))
	maxQuery := 256
	if kind == "artists" {
		maxQuery = 1024
	}
	if len([]rune(query)) > maxQuery {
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
	args := append(catalogArgs(r, u), catalogLikePattern(query), artistID, albumID, role, q.Get("include_unavailable") == "true", q.Get("played_only") == "true")
	ctes := `WITH visible AS (` + displayedTracks + `), matched AS (
		SELECT v.* FROM visible v
		WHERE ($8 OR v.metadata->>'status'='available') AND (NOT $9 OR v.last_played_at IS NOT NULL)
		AND ($6='' OR v.metadata->>'album_id'=$6)
		AND ($5='' OR EXISTS (SELECT 1 FROM track_artists ta WHERE ta.track_id=v.id AND ta.artist_id=$5 AND ($7='' OR ta.role=$7)))
	)`
	var listing string
	switch kind {
	case "tracks":
		listing = `SELECT id,sort_key,relative_path,metadata,library_id,cover_path,loved,
			play_count,listened_ms,last_played_at,(metadata->>'duration_ms')::bigint AS duration_ms,
			(metadata->>'disc_number')::int AS disc,(metadata->>'track_number')::int AS number,
			metadata->>'added_at' AS added_at
			FROM matched WHERE ($4='' OR search_text LIKE $4 ESCAPE '\')
            AND ($10='' OR EXISTS (SELECT 1 FROM jsonb_array_elements_text(nullif(metadata->'tags','null'::jsonb)) tag WHERE lower(normalize(btrim(tag),NFKC))=$10))
            AND ($11='' OR EXISTS (SELECT 1 FROM jsonb_array_elements_text(nullif(metadata->'genres','null'::jsonb)) genre WHERE lower(normalize(btrim(genre),NFKC))=$11))
            AND ($12='' OR lower(normalize(btrim(metadata->>'label'),NFKC))=$12)`
	case "albums":
		listing = albumListing + `
			AND ($4='' OR (metadata->>'album_id') IN (
				SELECT metadata->>'album_id' FROM matched
				WHERE coalesce(metadata->>'album_id','')<>'' AND search_text LIKE $4 ESCAPE '\'
			))
			GROUP BY metadata->>'album_id'`
	case "artists":
		listing = `SELECT a.id,a.sort_key,jsonb_build_object('id',a.id,'name',a.name,
			'track_count',count(*),'album_count',count(DISTINCT nullif(v.metadata->>'album_id','')),
			'duration_ms',sum((v.metadata->>'duration_ms')::bigint),
			'cover_id',(array_agg(music_cover_id(v.library_id,v.cover_path) ORDER BY v.id) FILTER (WHERE v.cover_path IS NOT NULL))[1],
			'cover_track_id',(array_agg(v.id ORDER BY (v.cover_path IS NOT NULL) DESC,v.id))[1]) AS document
			FROM artists a JOIN (SELECT DISTINCT track_id,artist_id FROM track_artists WHERE $7='' OR role=$7) ta ON ta.artist_id=a.id
			JOIN matched v ON v.id=ta.track_id WHERE `
		if q.Get("exact") == "true" {
			args[3] = query
			listing += `$4<>'' AND a.search_text=$4 GROUP BY a.id`
		} else {
			listing += `($4='' OR a.search_text LIKE $4 ESCAPE '\') GROUP BY a.id`
		}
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
	if kind == "tracks" {
		tag, genre, label := normalize(q.Get("tag")), normalize(q.Get("genre")), normalize(q.Get("label"))
		if len([]rune(tag)) > 128 || len([]rune(genre)) > 128 || len([]rune(label)) > 256 {
			return "", "", nil, failure(422, "invalid_query")
		}
		args = append(args, tag, genre, label)
	}
	return ctes, listing, args, nil
}

func hasCatalogFilter(q url.Values) bool {
	return q.Get("tag") != "" || q.Get("genre") != "" || q.Get("label") != "" || q.Get("exact") == "true"
}

// Both pagination and disc summaries must see the same physical tracks.
// A partial split (missing, unavailable or filtered children) never hides its master.
func foldedAlbumListing(listing string) string {
	return `WITH physical AS (` + listing + `),
	masters AS (
		SELECT id,metadata->'split_children' AS children,` + trackJSON + ` AS mother
		FROM physical m
		WHERE jsonb_array_length(metadata->'split_children') >= 2
		  AND metadata->>'status'='available'
		  AND NOT EXISTS (
			SELECT FROM jsonb_array_elements_text(m.metadata->'split_children') c(child)
			WHERE NOT EXISTS (SELECT FROM physical t WHERE t.id=c.child AND t.library_id=m.library_id
			  AND t.metadata->>'split_source_id'=m.id AND t.metadata->>'status'='available'))
	), ranked AS (
		SELECT *,first_value(id) OVER slot AS primary_id,row_number() OVER slot AS pos
		FROM physical
		WHERE id NOT IN (SELECT id FROM masters)
		WINDOW slot AS (PARTITION BY library_id,coalesce(disc,1),number,coalesce((metadata->>'part_number')::int,0),
			lower(normalize(btrim(metadata->>'title'),NFKC)),
			CASE WHEN number>0 AND metadata->>'status'='available'
				AND coalesce(jsonb_array_length(metadata->'split_children'),0)=0 THEN NULL ELSE id END
			ORDER BY coalesce(metadata->>'version','') ~ '纯享|剪辑' DESC,sort_key COLLATE "C",id)
	), variants AS (
		SELECT primary_id,jsonb_agg(` + trackJSON + ` ORDER BY pos) AS alternates
		FROM ranked WHERE pos>1 GROUP BY primary_id
	), groups AS (
		SELECT r.primary_id,jsonb_build_object('mother_track',m.mother,'child_ids',m.children) AS split_group
		FROM masters m JOIN ranked r ON r.id=m.children->>0
	)
	SELECT r.id,sort_key,relative_path,library_id,cover_path,loved,play_count,listened_ms,last_played_at,
		duration_ms,disc,number,added_at,metadata ||
		CASE WHEN alternates IS NULL THEN '{}'::jsonb ELSE jsonb_build_object('alternates',alternates) END ||
		CASE WHEN split_group IS NULL THEN '{}'::jsonb ELSE jsonb_build_object('split_group',split_group) END AS metadata
	FROM ranked r LEFT JOIN variants USING (primary_id) LEFT JOIN groups USING (primary_id)
	WHERE pos=1`
}

func catalogOrder(r *http.Request, kind string) (string, error) {
	q := r.URL.Query()
	sort, order := q.Get("sort"), q.Get("order")
	if order != "" && order != "asc" && order != "desc" {
		return "", failure(422, "invalid_sort")
	}
	var column string
	switch {
	case kind == "tracks" && sort == "track_number":
		if order == "desc" {
			return "coalesce(disc,1) DESC, number DESC NULLS LAST,coalesce((metadata->>'part_number')::int,0) DESC,sort_key COLLATE \"C\",id", nil
		}
		return albumTrackOrder, nil
	case kind == "tracks" && (sort == "added_at" || sort == "duration_ms"):
		column = sort
	case kind == "tracks" && sort == "name":
		column = `sort_key COLLATE "C"`
	case kind == "albums" && sort == "artist":
		column = `document->'artists'->>0`
	case sort == "" || sort == "title":
		if kind == "tracks" && (r.PathValue("album") != "" || q.Get("album_id") != "") {
			return albumTrackOrder, nil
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
	tie := `sort_key COLLATE "C",id`
	if kind == "tracks" && (r.PathValue("album") != "" || q.Get("album_id") != "") {
		tie = albumTrackOrder
	}
	return column + " " + order + " NULLS LAST," + tie, nil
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
	q := r.URL.Query()
	albumID := r.PathValue("album")
	if albumID == "" {
		albumID = q.Get("album_id")
	}
	if kind == "tracks" && albumID != "" && q.Get("fold_editions") == "1" {
		listing = foldedAlbumListing(listing)
	}
	fastTracks := kind == "tracks" && !hasCatalogFilter(q) &&
		q.Get("q") == "" &&
		r.PathValue("artist") == "" && q.Get("artist_id") == "" &&
		r.PathValue("album") == "" && q.Get("album_id") == "" &&
		q.Get("played_only") != "true" &&
		(q.Get("sort") == "" || q.Get("sort") == "title") &&
		(q.Get("order") == "" || q.Get("order") == "asc")
	if fastTracks {
		lib := selectedLibrary(r)
		incUnavail := q.Get("include_unavailable") == "true"
		statusFilter := "AND (t.metadata->>'status')='available'"
		if incUnavail {
			statusFilter = ""
		}
		libFilter := `EXISTS (SELECT 1 FROM libraries l WHERE l.id=t.library_id AND ` + displayedLibrary + ` AND ($3='' OR l.id=$3))`
		err = s.db.QueryRow(r.Context(), `
			SELECT
				(SELECT count(*) FROM tracks t
				 WHERE `+libFilter+` AND NOT t.trashed `+statusFilter+`),
				coalesce((
					SELECT jsonb_agg(doc ORDER BY pos)
					FROM (
						SELECT `+trackJSON+` AS doc, q.pos
						FROM (
							SELECT page.pos, t.id, t.library_id, t.relative_path, t.cover_path, t.metadata,
								coalesce(p.loved,false) AS loved,
								coalesce(p.play_count,0) AS play_count,
								coalesce(p.listened_ms,0) AS listened_ms,
								p.last_played_at
							FROM (
								SELECT t.id, row_number() OVER () AS pos
								FROM (
									SELECT t.id
									FROM tracks t
									WHERE `+libFilter+` AND NOT t.trashed `+statusFilter+`
									ORDER BY t.sort_key COLLATE "C", t.id
									LIMIT $4 OFFSET $5
								) t
							) page
							JOIN tracks t ON t.id=page.id
							LEFT JOIN user_track_state p ON p.track_id=t.id AND p.user_id=$1
							ORDER BY page.pos
						) q
					) r
				), '[]'::jsonb)
		`, u.ID, u.Profile, lib, limit, offset).Scan(&total, &items)
	} else if kind == "tracks" {
		err = s.db.QueryRow(r.Context(), ctes+`, listed AS (`+listing+`)
		SELECT (SELECT count(*) FROM listed),
			coalesce((
				SELECT jsonb_agg(doc ORDER BY pos)
				FROM (
					SELECT `+trackJSON+` AS doc, row_number() OVER () AS pos
					FROM (
						SELECT id, library_id, relative_path, cover_path, metadata, loved, play_count, listened_ms, last_played_at
						FROM listed
						ORDER BY `+order+`
						LIMIT $14 OFFSET $13
					) q
				) r
			), '[]'::jsonb)`, append(args, offset, limit)...).Scan(&total, &items)
	} else if kind == "albums" {
		err = s.db.QueryRow(r.Context(), ctes+`, listed AS (`+listing+`), album_page AS (
			SELECT id,document,row_number() OVER () AS pos
			FROM (SELECT id,document FROM listed ORDER BY `+order+` LIMIT $11 OFFSET $10) q
		)`+albumFacets+`
		SELECT (SELECT count(*) FROM listed),coalesce(jsonb_agg(`+albumDocument+` ORDER BY a.pos),'[]'::jsonb)
		FROM album_page a LEFT JOIN facets f ON f.id=a.id`, append(args, offset, limit)...).Scan(&total, &items)
	} else {
		err = s.db.QueryRow(r.Context(), ctes+`, listed AS (`+listing+`)
		SELECT (SELECT count(*) FROM listed),
			coalesce((
				SELECT jsonb_agg(document ORDER BY pos)
				FROM (
					SELECT document, row_number() OVER () AS pos
					FROM (
						SELECT document
						FROM listed
						ORDER BY `+order+`
						LIMIT $11 OFFSET $10
					) q
				) r
			), '[]'::jsonb)`, append(args, offset, limit)...).Scan(&total, &items)
	}
	if err != nil {
		return err
	}
	if kind == "tracks" {
		discs := []object{}
		if albumID != "" {
			dir := "ASC"
			if q.Get("order") == "desc" {
				dir = "DESC"
			}
			dRows, dErr := s.db.Query(r.Context(), ctes+`
				SELECT coalesce(disc, 1) AS number, count(*) AS track_count, coalesce(sum(duration_ms), 0) AS duration_ms
                FROM (`+listing+`) listed
				GROUP BY 1
				ORDER BY 1 `+dir, args...)
			if dErr != nil {
				return dErr
			}
			defer dRows.Close()
			cursor := 0
			for dRows.Next() {
				var num, tc int
				var dur int64
				if sErr := dRows.Scan(&num, &tc, &dur); sErr != nil {
					return sErr
				}
				discs = append(discs, object{
					"number":      num,
					"track_count": tc,
					"duration_ms": dur,
					"offset":      cursor,
				})
				cursor += tc
			}
			if rErr := dRows.Err(); rErr != nil {
				return rErr
			}
		}
		writeJSON(w, 200, object{"discs": discs, "items": items, "total": total, "limit": limit, "offset": offset})
		return nil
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
	if kind == "albums" {
		err = s.db.QueryRow(r.Context(), ctes+`, album_page AS (
			SELECT id,document FROM (`+listing+`) d WHERE id=$10
		)`+albumFacets+` SELECT `+albumDocument+` || jsonb_build_object(
			'description',coalesce(am.description,''),'metadata_version',coalesce(am.version,0))
		FROM album_page a LEFT JOIN facets f ON f.id=a.id
		LEFT JOIN music_album_metadata am ON am.album_id=a.id AND am.library_id=a.document->>'library_id'`, append(args, id)...).Scan(&item)
	} else {
		err = s.db.QueryRow(r.Context(), ctes+` SELECT document FROM (`+listing+`) d WHERE id=$10`, append(args, id)...).Scan(&item)
	}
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

// Playback needs the file version and codec details, without the catalog
// document, cover, or potentially large lyrics.
func findPlaybackTrack(ctx context.Context, db queryable, args []any, id string) (trackRecord, error) {
	var t trackRecord
	err := db.QueryRow(ctx, `WITH visible AS (`+visibleTracks+`) SELECT
		jsonb_build_object('sample_rate',metadata->'sample_rate','channels',metadata->'channels',
			'bitrate_kbps',metadata->'bitrate_kbps','codec',metadata->'codec'),
		relative_path,size_bytes,mtime_ns,metadata->>'status',metadata->>'format',library_id,
		(metadata->>'duration_ms')::bigint FROM visible WHERE id=$4`, append(args, id)...).
		Scan(&t.Metadata, &t.RelativePath, &t.Size, &t.Mtime, &t.Status, &t.Format, &t.LibraryID, &t.Duration)
	if errors.Is(err, pgx.ErrNoRows) {
		return t, failure(404, "track_not_found")
	}
	return t, err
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
	q := r.URL.Query()
	kind := q.Get("kind")
	if q.Has("album_id") || (kind == "artists" && q.Has("artist_id")) {
		return failure(400, "browse_index_not_supported")
	}
	normQuery := normalize(q.Get("q"))
	artistID := q.Get("artist_id")
	role := q.Get("role")
	incUnavail := q.Get("include_unavailable") == "true"
	playedOnly := q.Get("played_only") == "true"
	lib := selectedLibrary(r)

	var cacheKey string
	var cacheable bool
	if !hasCatalogFilter(q) && len([]rune(normQuery)) <= 256 && (kind == "tracks" || kind == "albums" || kind == "artists") {
		cacheKey, cacheable = s.browseCacheKey(r.Context(), u, lib, kind, normQuery, artistID, role, incUnavail, playedOnly)
		if cacheable {
			if cached, ok := s.catalogCache.get(cacheKey); ok {
				w.Header().Set("Content-Type", "application/json")
				w.WriteHeader(200)
				_, _ = w.Write(cached)
				return nil
			}
		}
	}

	ctes, listing, args, err := s.catalogQuery(r, u, kind)
	if err != nil {
		return err
	}
	var sqlText string
	if kind == "tracks" && !hasCatalogFilter(q) && !playedOnly && artistID == "" && normQuery == "" {
		sqlText = `SELECT t.sort_key FROM tracks t JOIN libraries l ON l.id=t.library_id
			WHERE ` + displayedLibrary + ` AND NOT t.trashed AND ($3='' OR l.id=$3)
			AND ($4 OR t.metadata->>'status'='available')
			ORDER BY t.sort_key COLLATE "C", t.id`
		args = []any{u.ID, u.Profile, lib, incUnavail}
	} else {
		sqlText = ctes + ` SELECT sort_key FROM (` + listing + `) d ORDER BY sort_key COLLATE "C",id`
	}
	rows, err := s.db.Query(r.Context(), sqlText, args...)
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
	payload, err := marshalBrowseIndexJSON(object{"kind": kind, "total": total, "groups": groups})
	if err != nil {
		return err
	}
	if cacheable {
		s.catalogCache.set(cacheKey, payload)
	}
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(200)
	_, _ = w.Write(payload)
	return nil
}
