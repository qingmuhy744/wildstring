package main

import (
	"encoding/json"
	"net/http"
	"strings"
)

// Management is independent of the account's personal display filters. Owners
// can inventory a library without receiving access to its songs or books.
func (s *server) managementLibraries(w http.ResponseWriter, r *http.Request, u user) error {
	var queries []string
	for _, kind := range []string{"music", "book", "podcast"} {
		t := sharingTables[kind]
		queries = append(queries, `SELECT '`+kind+`' AS kind,l.id,l.name,coalesce(g.role,'') AS role
    FROM `+t.libraries+` l LEFT JOIN `+t.grants+` g ON g.library_id=l.id AND g.user_id=$1
    WHERE (`+t.condition+`) AND ($2 OR g.role='manager')`)
	}
	rows, err := s.db.Query(r.Context(), `SELECT to_jsonb(entry) FROM (`+strings.Join(queries, " UNION ALL ")+`) entry ORDER BY kind,lower(name),id`, u.ID, u.Profile == "owner")
	if err != nil {
		return err
	}
	items, err := collectJSON(rows)
	if err != nil {
		return err
	}
	if len(items) == 0 && u.Profile != "owner" {
		return failure(403, "forbidden")
	}
	writeJSON(w, 200, object{"items": items})
	return nil
}

func (s *server) managementSummary(w http.ResponseWriter, r *http.Request, u user) error {
	library := r.URL.Query().Get("library_id")
	var query string
	switch r.PathValue("kind") {
	case "music":
		query = `WITH scope AS (
 SELECT l.id FROM libraries l WHERE l.enabled AND ($2 OR ` + canManageMusic + `) AND ($3='' OR l.id=$3)
 ), totals AS (
 SELECT l.id,count(t.id) AS tracks,coalesce(sum(t.size_bytes),0) AS size_bytes,
 count(*) FILTER (WHERE t.metadata->>'status'<>'available') AS unavailable,
 count(DISTINCT nullif(t.metadata->>'album_id','')) FILTER (WHERE t.metadata->>'status'='available') AS albums
 FROM scope l LEFT JOIN tracks t ON t.library_id=l.id AND NOT t.trashed GROUP BY l.id)
 SELECT to_jsonb(totals) FROM totals`
	case "book":
		query = `WITH totals AS (
 SELECT l.id,count(b.id) AS books,count(*) FILTER(WHERE b.path<>'') AS ebooks,
 count(*) FILTER(WHERE a.book_id IS NOT NULL) AS audiobooks
 FROM book_libraries l LEFT JOIN book_library_grants g ON g.library_id=l.id AND g.user_id=$1
 LEFT JOIN books b ON b.library_id=l.id AND b.trashed_at IS NULL
 LEFT JOIN (SELECT DISTINCT book_id FROM book_audio_files) a ON a.book_id=b.id
 WHERE ($2 OR g.role='manager') AND ($3='' OR l.id=$3) GROUP BY l.id)
 SELECT to_jsonb(totals) FROM totals`
	default:
		return failure(404, "library_not_found")
	}
	rows, err := s.db.Query(r.Context(), query, u.ID, u.Profile == "owner", library)
	if err != nil {
		return err
	}
	items, err := collectJSON(rows)
	if err != nil {
		return err
	}
	if len(items) == 0 && (u.Profile != "owner" || library != "") {
		return failure(403, "forbidden")
	}
	writeJSON(w, 200, object{"items": items})
	return nil
}

func (s *server) managementCatalog(w http.ResponseWriter, r *http.Request, u user, kind string) error {
	limit, offset, err := pageValues(r, 100)
	if err != nil {
		return err
	}
	q := strings.TrimSpace(r.URL.Query().Get("q"))
	if len([]rune(q)) > 256 {
		return failure(422, "invalid_query")
	}
	t := sharingTables[kind]
	library := r.URL.Query().Get("library_id")
	var sql string
	if kind == "music" {
		library = selectedLibrary(r)
		q = catalogLikePattern(normalize(q))
		sql = `SELECT t.id,t.library_id,t.sort_key FROM tracks t JOIN scope l ON l.id=t.library_id
      WHERE NOT t.trashed AND t.metadata->>'status'='available' AND ($3='' OR t.search_text LIKE $3 ESCAPE '\')`
	} else {
		sql = `SELECT b.id,b.library_id,lower(b.title) AS sort_key FROM books b JOIN scope l ON l.id=b.library_id
      WHERE b.trashed_at IS NULL AND ($3='' OR strpos(lower(b.title),lower($3))>0 OR strpos(lower(b.authors::text),lower($3))>0)`
	}
	// Page IDs first: neither large metadata nor personal records belong in the count.
	details := `SELECT p.sort_key,p.id,jsonb_build_object('id',p.id,'library_id',p.library_id,'title',b.title,'authors',b.authors) AS doc
           FROM page p JOIN books b ON b.id=p.id`
	if kind == "music" {
		details = `SELECT sort_key,id,` + trackJSON + ` AS doc FROM (SELECT t.*,coalesce(f.loved,false) AS loved,coalesce(f.play_count,0) AS play_count,
  coalesce(f.listened_ms,0) AS listened_ms,f.last_played_at FROM page p JOIN tracks t ON t.id=p.id
  LEFT JOIN user_track_state f ON f.track_id=t.id AND f.user_id=$1) result`
	}
	var allowed bool
	var total int
	var items []json.RawMessage
	err = s.db.QueryRow(r.Context(), `WITH scope AS (
 SELECT l.id FROM `+t.libraries+` l JOIN `+t.grants+` g ON g.library_id=l.id
 WHERE g.user_id=$1 AND g.role='manager' AND (`+t.condition+`) AND ($2='' OR l.id=$2)
 ), matches AS (`+sql+`), page AS (SELECT * FROM matches ORDER BY sort_key,id LIMIT $4 OFFSET $5),
 docs AS (`+details+`)
 SELECT EXISTS(SELECT FROM scope),(SELECT count(*) FROM matches),coalesce(jsonb_agg(doc ORDER BY sort_key,id),'[]') FROM docs`,
		u.ID, library, q, limit, offset).Scan(&allowed, &total, &items)
	if err != nil {
		return err
	}
	if !allowed {
		return failure(403, "forbidden")
	}
	writeJSON(w, 200, page(items, total, limit, offset))
	return nil
}
