package main

import (
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"path/filepath"
	"sort"
	"strconv"
	"strings"
	"time"
	"unicode/utf8"

	"github.com/jackc/pgx/v5"
)

type noteSettings struct {
	SyncRecognizedNotes       bool `json:"sync_recognized_notes"`
	AllowWorkerNoteProcessing bool `json:"allow_worker_note_processing"`
}

func loadNoteSettings(ctx context.Context, q interface {
	QueryRow(context.Context, string, ...any) pgx.Row
}, userID string) (noteSettings, error) {
	var ns noteSettings
	err := q.QueryRow(ctx, `SELECT sync_recognized_notes, allow_worker_note_processing
		FROM user_note_settings WHERE user_id=$1`, userID).
		Scan(&ns.SyncRecognizedNotes, &ns.AllowWorkerNoteProcessing)
	if errors.Is(err, pgx.ErrNoRows) {
		return noteSettings{}, nil
	}
	return ns, err
}

func (s *server) getNoteSettings(w http.ResponseWriter, r *http.Request, u user) error {
	ns, err := loadNoteSettings(r.Context(), s.db, u.ID)
	if err != nil {
		return err
	}
	writeJSON(w, http.StatusOK, ns)
	return nil
}

func (s *server) putNoteSettings(w http.ResponseWriter, r *http.Request, u user) error {
	var raw map[string]json.RawMessage
	if err := readJSON(w, r, &raw); err != nil {
		return err
	}
	if len(raw) != 2 {
		return failure(http.StatusUnprocessableEntity, "invalid_note_settings")
	}
	syncRaw, ok1 := raw["sync_recognized_notes"]
	workerRaw, ok2 := raw["allow_worker_note_processing"]
	if !ok1 || !ok2 {
		return failure(http.StatusUnprocessableEntity, "invalid_note_settings")
	}
	parseStrictBool := func(b []byte) (bool, bool) {
		trimmed := strings.TrimSpace(string(b))
		if trimmed == "true" {
			return true, true
		}
		if trimmed == "false" {
			return false, true
		}
		return false, false
	}
	syncVal, ok := parseStrictBool(syncRaw)
	if !ok {
		return failure(http.StatusUnprocessableEntity, "invalid_note_settings")
	}
	workerVal, ok := parseStrictBool(workerRaw)
	if !ok {
		return failure(http.StatusUnprocessableEntity, "invalid_note_settings")
	}
	now := float64(time.Now().UnixNano()) / 1e9
	_, err := s.db.Exec(r.Context(), `INSERT INTO user_note_settings
		(user_id, sync_recognized_notes, allow_worker_note_processing, updated_at)
		VALUES ($1,$2,$3,$4)
		ON CONFLICT(user_id) DO UPDATE SET
			sync_recognized_notes=EXCLUDED.sync_recognized_notes,
			allow_worker_note_processing=EXCLUDED.allow_worker_note_processing,
			updated_at=EXCLUDED.updated_at`,
		u.ID, syncVal, workerVal, now)
	if err != nil {
		return err
	}
	writeJSON(w, http.StatusOK, noteSettings{
		SyncRecognizedNotes:       syncVal,
		AllowWorkerNoteProcessing: workerVal,
	})
	return nil
}

func noteExcerpt(text, needleLower string, radius int) string {
	lower := strings.ToLower(text)
	pos := strings.Index(lower, needleLower)
	if pos < 0 {
		runes := []rune(text)
		maxLen := radius*2 + utf8.RuneCountInString(needleLower)
		if len(runes) > maxLen {
			return string(runes[:maxLen])
		}
		return text
	}
	prefixRunes := len([]rune(lower[:pos]))
	needleRunes := utf8.RuneCountInString(needleLower)
	runes := []rune(text)
	start := prefixRunes - radius
	if start < 0 {
		start = 0
	}
	end := prefixRunes + needleRunes + radius*2
	if end > len(runes) {
		end = len(runes)
	}
	return string(runes[start:end])
}

func escapeSQLLike(term string) string {
	r := strings.NewReplacer(`\`, `\\`, `%`, `\%`, `_`, `\_`)
	return "%" + r.Replace(strings.ToLower(term)) + "%"
}

func bookPathFormat(p string) string {
	ext := strings.TrimPrefix(strings.ToLower(filepath.Ext(p)), ".")
	if ext == "" {
		return ""
	}
	return ext
}

func jsonIntPtr(m map[string]any, key string) *int {
	v, ok := m[key]
	if !ok || v == nil {
		return nil
	}
	switch n := v.(type) {
	case float64:
		i := int(n)
		return &i
	case int:
		i := n
		return &i
	default:
		return nil
	}
}

func jsonString(m map[string]any, key string) string {
	v, _ := m[key].(string)
	return v
}

func jsonFloat(m map[string]any, key string) float64 {
	v, _ := m[key].(float64)
	return v
}

func chapterTitleAt(chapters []bookChapter, spine *int) any {
	if spine == nil || *spine < 0 || *spine >= len(chapters) {
		return nil
	}
	if chapters[*spine].Title == "" {
		return nil
	}
	return chapters[*spine].Title
}

func (s *server) bookSearchVectors(r *http.Request, u user, libraryID, kind, term string) ([]object, bool, error) {
	switch r.URL.Query().Get("mode") {
	case "keyword":
		return nil, false, nil
	case "", "hybrid":
		if strings.TrimSpace(term) == "" {
			return nil, false, nil
		}
		book, kinds := r.PathValue("book"), []string{kind}
		vector, err := s.bookQueryVector(r.Context(), u, libraryID, book, kinds, term)
		if err != nil || vector == "" {
			return nil, false, err
		}
		hits, err := s.semanticBookMatches(r.Context(), u, libraryID, book, kinds, term, vector)
		return hits, true, err
	default:
		return nil, false, failure(http.StatusUnprocessableEntity, "invalid_mode")
	}
}

// Reciprocal rank fusion. A paragraph or page can have several exact hits:
// keep every highlight, but credit the best semantic rank only once.
func fuseBookMatches(exact, semantic []object, location func(object) string) []object {
	if len(semantic) == 0 {
		return exact
	}
	type match struct {
		item  object
		score float64
	}
	weight := func(index int) float64 { return 1 / float64(60+index+1) }
	ranked := make([]match, 0, len(exact)+len(semantic))
	best := make(map[string]int)
	for i, item := range exact {
		key := location(item)
		if _, exists := best[key]; !exists {
			best[key] = i
		}
		ranked = append(ranked, match{item, weight(i)})
	}
	for i, item := range semantic {
		key := location(item)
		if index, exists := best[key]; !exists {
			ranked = append(ranked, match{item, weight(i)})
		} else if index >= 0 {
			ranked[index].score += weight(i)
		}
		best[key] = -1
	}
	sort.SliceStable(ranked, func(i, j int) bool { return ranked[i].score > ranked[j].score })
	items := make([]object, len(ranked))
	for i, hit := range ranked {
		items[i] = hit.item
	}
	return items
}

func (s *server) searchBookNotes(w http.ResponseWriter, r *http.Request, u user) error {
	q := r.URL.Query()
	rawQ := q.Get("q")
	if len([]rune(rawQ)) < 1 || len([]rune(rawQ)) > 200 {
		return failure(http.StatusUnprocessableEntity, "invalid_query")
	}
	limit := 50
	if raw := q.Get("limit"); raw != "" {
		n, err := strconv.Atoi(raw)
		if err != nil || n < 1 || n > 100 {
			return failure(http.StatusUnprocessableEntity, "invalid_limit")
		}
		limit = n
	}
	offset := 0
	if raw := q.Get("offset"); raw != "" {
		n, err := strconv.Atoi(raw)
		if err != nil || n < 0 {
			return failure(http.StatusUnprocessableEntity, "invalid_offset")
		}
		offset = n
	}
	libraryID := strings.TrimSpace(q.Get("library_id"))
	term := strings.TrimSpace(rawQ)
	semantic, available, err := s.bookSearchVectors(r, u, libraryID, "notes", term)
	if err != nil {
		return err
	}
	if term == "" {
		writeJSON(w, http.StatusOK, object{
			"items":              []object{},
			"total":              0,
			"has_more":           false,
			"semantic_available": false,
		})
		return nil
	}
	if libraryID != "" {
		if err := s.allowedBookLibrary(r, u, libraryID); err != nil {
			return err
		}
	}

	items, err := s.keywordBookNotes(r.Context(), u, libraryID, term, 0)
	if err != nil {
		return err
	}
	items = fuseBookMatches(items, semantic, func(hit object) string { return hit["id"].(string) })
	total := len(items)
	start := min(offset, total)
	end := min(start+limit, total)
	writeJSON(w, http.StatusOK, object{
		"items":              items[start:end],
		"total":              total,
		"has_more":           end < total,
		"semantic_available": available,
	})
	return nil
}

// The notes endpoint needs the complete count. Archive search only needs
// the first candidates from each source for rank fusion.
func (s *server) keywordBookNotes(ctx context.Context, u user, libraryID, term string, limit int) ([]object, error) {
	needle := strings.ToLower(term)
	like := escapeSQLLike(term)

	type scoredItem struct {
		kindOrder int
		updatedAt float64
		doc       object
	}
	collected := []scoredItem{}

	// 1 & 2. Text annotations and bookmarks from book_personal_items.
	rows, err := s.db.Query(ctx, `SELECT p.id, p.book_id, p.kind, p.state,
			b.title, b.library_id, b.path,
			CASE WHEN $5=0 AND (p.state->>'spine_index')::int >= 0
				THEN nullif(b.chapters -> (p.state->>'spine_index')::int ->> 'title','') END
		FROM book_personal_items p
		JOIN books b ON b.id=p.book_id
		JOIN book_libraries l ON l.id=b.library_id
		WHERE p.user_id=$1 AND `+displayedBook+` AND ($3='' OR l.id=$3)
		  AND p.kind IN ('annotations', 'bookmarks')
          AND ($5=0 OR p.state->>'kind' IS DISTINCT FROM 'audio' OR EXISTS (
            SELECT FROM (`+bookChapterRows+`) c WHERE NOT c.hidden AND c.chapter_index=(p.state->>'chapter_index')::int))
		  AND (
			LOWER(COALESCE(p.state->>'note','')) LIKE $4 ESCAPE '\'
			OR LOWER(COALESCE(p.state->>'selected_text','')) LIKE $4 ESCAPE '\'
			OR LOWER(COALESCE(p.state->>'excerpt','')) LIKE $4 ESCAPE '\'
		  )
		ORDER BY CASE WHEN p.kind='bookmarks' THEN 1
			WHEN LOWER(p.state->>'note') LIKE $4 ESCAPE '\' THEN 0 ELSE 2 END,
			(p.state->>'updated_at')::float8 DESC NULLS LAST,p.id
		LIMIT NULLIF($5,0)`,
		u.ID, u.Profile, libraryID, like, limit)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	for rows.Next() {
		var itemID, bookID, kind, bookTitle, libID, bookPath string
		var state map[string]any
		var chTitle any
		if err := rows.Scan(&itemID, &bookID, &kind, &state, &bookTitle, &libID, &bookPath, &chTitle); err != nil {
			return nil, err
		}
		if state == nil {
			continue
		}
		format := bookPathFormat(bookPath)
		var formatVal any
		if format != "" {
			formatVal = format
		}
		noteText := jsonString(state, "note")
		updatedAt := jsonFloat(state, "updated_at")
		spine := jsonIntPtr(state, "spine_index")

		if kind == "annotations" {
			selected := jsonString(state, "selected_text")
			inNote := strings.Contains(strings.ToLower(noteText), needle)
			if !inNote && !strings.Contains(strings.ToLower(selected), needle) {
				continue
			}
			source := selected
			resultKind := "highlight"
			order := 2
			if inNote {
				source = noteText
				resultKind = "annotation_note"
				order = 0
			}
			var colorVal any
			if c := jsonString(state, "color"); c != "" {
				colorVal = c
			}
			collected = append(collected, scoredItem{
				kindOrder: order,
				updatedAt: updatedAt,
				doc: object{
					"id":            "ann:" + itemID,
					"kind":          resultKind,
					"match_kind":    "exact",
					"book_id":       bookID,
					"book_title":    bookTitle,
					"library_id":    libID,
					"book_format":   formatVal,
					"spine_index":   state["spine_index"],
					"block_index":   state["start_block_index"],
					"char_offset":   state["start_char_offset"],
					"chapter_title": chTitle,
					"page":          nil,
					"sha256":        nil,
					"ink_version":   nil,
					"edited":        false,
					"bboxes":        nil,
					"color":         colorVal,
					"excerpt":       noteExcerpt(source, needle, 40),
					"updated_at":    updatedAt,
				},
			})
		} else {
			excerptText := jsonString(state, "excerpt")
			inNote := strings.Contains(strings.ToLower(noteText), needle)
			if !inNote && !strings.Contains(strings.ToLower(excerptText), needle) {
				continue
			}
			source := excerptText
			if inNote {
				source = noteText
			}
			var pageVal any
			if format == "pdf" && spine != nil {
				pageVal = *spine
			}
			collected = append(collected, scoredItem{
				kindOrder: 1,
				updatedAt: updatedAt,
				doc: object{
					"id":            "mark:" + itemID,
					"kind":          "bookmark",
					"match_kind":    "exact",
					"book_id":       bookID,
					"book_title":    bookTitle,
					"library_id":    libID,
					"book_format":   formatVal,
					"spine_index":   state["spine_index"],
					"block_index":   state["block_index"],
					"char_offset":   state["char_offset"],
					"chapter_title": chTitle,
					"page":          pageVal,
					"sha256":        nil,
					"ink_version":   nil,
					"edited":        false,
					"bboxes":        nil,
					"color":         nil,
					"excerpt":       noteExcerpt(source, needle, 40),
					"updated_at":    updatedAt,
				},
			})
		}
	}
	if err := rows.Err(); err != nil {
		return nil, err
	}

	// 3. Synced PDF handwriting notes bound to current edition sha256 and non-empty ink.
	inkRows, err := s.db.Query(ctx, `SELECT n.book_id, n.sha256, n.page, n.language, n.ink_version,
			n.recognized_text, n.manual_text, n.bboxes_json, n.updated_at,
			b.title, b.library_id
		FROM book_pdf_ink_notes n
		JOIN books b ON b.id=n.book_id
		JOIN book_libraries l ON l.id=b.library_id
		JOIN book_pdf_ink i ON i.book_id=n.book_id AND i.user_id=n.user_id
			AND i.sha256=n.sha256 AND i.page=n.page AND i.strokes_json != '[]'::jsonb AND i.version=n.ink_version
		WHERE n.user_id=$1 AND `+displayedBook+` AND ($3='' OR l.id=$3)
		  AND lower(right(b.path, 4))='.pdf' AND lower(b.sha256)=lower(n.sha256)
		  AND LOWER(COALESCE(n.manual_text, n.recognized_text)) LIKE $4 ESCAPE '\'
		ORDER BY n.updated_at DESC,n.book_id,n.page LIMIT NULLIF($5,0)`,
		u.ID, u.Profile, libraryID, like, limit)
	if err != nil {
		return nil, err
	}
	defer inkRows.Close()
	for inkRows.Next() {
		var bookID, sha, lang, recognized, bookTitle, libID string
		var page, inkVersion int
		var manual *string
		var bboxesRaw []byte
		var updatedAt float64
		if err := inkRows.Scan(&bookID, &sha, &page, &lang, &inkVersion,
			&recognized, &manual, &bboxesRaw, &updatedAt, &bookTitle, &libID); err != nil {
			return nil, err
		}
		effective := recognized
		edited := false
		if manual != nil {
			effective = *manual
			edited = true
		}
		var bboxesVal any
		if len(bboxesRaw) > 0 && string(bboxesRaw) != "null" {
			bboxesVal = json.RawMessage(bboxesRaw)
		}
		collected = append(collected, scoredItem{
			kindOrder: 0,
			updatedAt: updatedAt,
			doc: object{
				"id":            "ink:" + bookID + ":" + sha + ":" + strconv.Itoa(page),
				"kind":          "pdf_ink",
				"match_kind":    "exact",
				"book_id":       bookID,
				"book_title":    bookTitle,
				"library_id":    libID,
				"book_format":   "pdf",
				"spine_index":   page,
				"block_index":   0,
				"char_offset":   0,
				"chapter_title": nil,
				"page":          page,
				"sha256":        sha,
				"ink_version":   inkVersion,
				"edited":        edited,
				"bboxes":        bboxesVal,
				"color":         nil,
				"excerpt":       noteExcerpt(effective, needle, 40),
				"updated_at":    updatedAt,
			},
		})
	}
	if err := inkRows.Err(); err != nil {
		return nil, err
	}

	sort.SliceStable(collected, func(i, j int) bool {
		if collected[i].kindOrder != collected[j].kindOrder {
			return collected[i].kindOrder < collected[j].kindOrder
		}
		return collected[i].updatedAt > collected[j].updatedAt
	})

	items := make([]object, len(collected))
	for i, it := range collected {
		items[i] = it.doc
	}
	return items, nil
}
