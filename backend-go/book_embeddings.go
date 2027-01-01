package main

import (
	"context"
	"crypto/sha256"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"os"
	"strconv"
	"strings"
	"time"

	"github.com/jackc/pgx/v5"
)

// A text job stores references only. Query text is short-lived and removed
// together with its job as soon as the initiating request finishes.
type embeddingRequest struct {
	Purpose string `json:"purpose"`
	Library string `json:"library_id"`
	Kind    string `json:"kind,omitempty"`
	Episode string `json:"episode_id,omitempty"`
	Query   string `json:"query,omitempty"`
	Count   int    `json:"count,omitempty"`
}

const documentAccess = `b.trashed_at IS NULL AND EXISTS (
 SELECT FROM book_library_grants g JOIN users member ON member.id=g.user_id AND member.enabled
 WHERE g.library_id=b.library_id AND (d.user_id IS NULL OR g.user_id=d.user_id))
 AND (d.user_id IS NULL OR EXISTS (SELECT FROM user_note_settings n WHERE n.user_id=d.user_id AND n.allow_worker_note_processing))`

type embeddingBook struct {
	id, library, path, sha string
	indexed                bool
}

func nextEmbeddingBook(ctx context.Context, tx pgx.Tx, node string) (embeddingBook, error) {
	var b embeddingBook
	err := tx.QueryRow(ctx, `SELECT b.id,b.library_id,b.path,b.sha256,
 EXISTS(SELECT FROM book_embeddings WHERE book_id=b.id AND kind IN ('text','pdf'))
 FROM books b JOIN worker_book_libraries g ON g.library_id=b.library_id
 WHERE b.embedding_dirty AND b.trashed_at IS NULL AND g.worker_id=$1
 AND EXISTS (SELECT FROM book_library_grants a WHERE a.library_id=b.library_id)
 ORDER BY b.id LIMIT 1 FOR UPDATE OF b SKIP LOCKED`, node).Scan(&b.id, &b.library, &b.path, &b.sha, &b.indexed)
	if errors.Is(err, pgx.ErrNoRows) {
		return embeddingBook{}, nil
	}
	return b, err
}

func queueEmbeddingDocuments(ctx context.Context, tx pgx.Tx, node string) error {
	var book, library string
	// Keep owners separate. Never expose a different reader's note in a batch.
	var actor *string
	var ids []string
	err := tx.QueryRow(ctx, `WITH batch AS (
 SELECT d.id,d.book_id,b.library_id,d.user_id FROM book_embeddings d JOIN books b ON b.id=d.book_id
 JOIN worker_book_libraries w ON w.library_id=b.library_id
 WHERE w.worker_id=$1 AND d.embedding IS NULL AND d.job_id IS NULL AND `+documentAccess+`
 ORDER BY d.book_id,d.user_id,d.id LIMIT 16 FOR UPDATE OF d SKIP LOCKED)
 SELECT book_id,library_id,user_id,array_agg(id) FROM batch GROUP BY book_id,library_id,user_id ORDER BY book_id,user_id LIMIT 1`, node).Scan(&book, &library, &actor, &ids)
	if errors.Is(err, pgx.ErrNoRows) {
		return queuePodcastDocuments(ctx, tx, node)
	}
	if err != nil {
		return err
	}
	id := newID("cj_")
	opts := embeddingRequest{Library: library, Purpose: "document", Count: len(ids)}
	if _, err = tx.Exec(ctx, `INSERT INTO compute_jobs(id,job_type,book_id,requested_by_user_id,extract_voiceprints,extra_options_json)
 VALUES($1,'text_embed',$2,$3,false,$4)`, id, book, actor, opts); err != nil {
		return err
	}
	_, err = tx.Exec(ctx, "UPDATE book_embeddings SET job_id=$1 WHERE id=ANY($2)", id, ids)
	return err
}

func (s *server) embeddingItems(ctx context.Context, tx pgx.Tx, job workerJob, node string) ([]embedItem, error) {
	var opts embeddingRequest
	if err := json.Unmarshal(job.Options, &opts); err != nil {
		return nil, err
	}
	var err error
	if opts.Kind != "podcast" {
		var allowed bool
		err = tx.QueryRow(ctx, `SELECT EXISTS(SELECT FROM worker_book_libraries g JOIN transcription_workers w ON w.id=g.worker_id
 WHERE g.worker_id=$1 AND g.library_id=$2 AND w.revoked_at IS NULL)`, node, opts.Library).Scan(&allowed)
		if err != nil {
			return nil, err
		}
		if !allowed {
			return nil, failure(403, "worker_not_authorized")
		}
	}
	if opts.Purpose == "query" {
		var allowed bool
		if opts.Kind == "podcast" {
			err = tx.QueryRow(ctx, `SELECT EXISTS (SELECT FROM podcast_embedding_access a
   JOIN podcast_library_members g USING(library_id) JOIN users u ON u.id=g.user_id AND u.enabled
   WHERE a.worker_id=$1 AND a.library_id=$2 AND g.user_id=$3 AND g.displayed)`, node, opts.Library, job.Actor).Scan(&allowed)
		} else {
			err = tx.QueryRow(ctx, `SELECT EXISTS(SELECT FROM book_library_grants g JOIN users u ON u.id=g.user_id AND u.enabled
   WHERE g.library_id=$1 AND g.user_id=$2 AND g.displayed
   AND ($3<>'notes' OR EXISTS (SELECT FROM user_note_settings n WHERE n.user_id=g.user_id AND n.allow_worker_note_processing))
   AND ($4='' OR EXISTS (SELECT FROM books b WHERE b.id=$4 AND b.library_id=g.library_id AND b.trashed_at IS NULL)))`,
				opts.Library, job.Actor, opts.Kind, job.Book).Scan(&allowed)
		}
		if err != nil {
			return nil, err
		}
		if !allowed {
			return nil, failure(409, "embedding_source_changed")
		}
		return []embedItem{{ID: job.ID, Text: opts.Query, Purpose: "query", Instruction: "Given a web search query, retrieve relevant passages that answer the query"}}, nil
	}
	var rows pgx.Rows
	if opts.Kind == "podcast" {
		rows, err = tx.Query(ctx, `SELECT d.id,d.content FROM podcast_embeddings d JOIN podcast_episodes e ON e.id=d.episode_id
   WHERE d.job_id=$1 AND e.id=$2 AND EXISTS (SELECT FROM podcast_embedding_access a
   WHERE a.worker_id=$3 AND a.library_id=$4 AND a.show_id=e.show_id) ORDER BY d.id`, job.ID, opts.Episode, node, opts.Library)
	} else {
		rows, err = tx.Query(ctx, `SELECT d.id,d.content FROM book_embeddings d JOIN books b ON b.id=d.book_id
 WHERE d.job_id=$1 AND d.book_id=$2 AND b.library_id=$3 AND coalesce(d.user_id,'')=$4 AND `+documentAccess+` ORDER BY d.id`, job.ID, job.Book, opts.Library, job.Actor)
	}
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var items []embedItem
	for rows.Next() {
		it := embedItem{Purpose: "document"}
		if err := rows.Scan(&it.ID, &it.Text); err != nil {
			return nil, err
		}
		items = append(items, it)
	}
	if err := rows.Err(); err != nil {
		return nil, err
	}
	if len(items) == 0 || len(items) != opts.Count {
		return nil, failure(409, "embedding_source_changed")
	}
	return items, nil
}

func (s *server) saveEmbeddings(ctx context.Context, tx pgx.Tx, job workerJob, vectors []embedVector) error {
	statement := `UPDATE book_embeddings SET embedding=$3::public.vector,job_id=NULL WHERE job_id=$1 AND id=$2`
	if job.Book == "" {
		statement = `UPDATE podcast_embeddings SET embedding=$3::public.vector,job_id=NULL WHERE job_id=$1 AND id=$2`
	}
	for _, v := range vectors {
		raw, err := json.Marshal(v.Embedding)
		if err != nil {
			return err
		}
		tag, err := tx.Exec(ctx, statement, job.ID, v.ID, string(raw))
		if err != nil {
			return err
		}
		if tag.RowsAffected() != 1 {
			return failure(409, "embedding_source_changed")
		}
	}
	return nil
}

func (b embeddingBook) stage(ctx context.Context, tx pgx.Tx, pages []string) error {
	book, library, path, sha := b.id, b.library, b.path, b.sha
	var chapters []bookChapter
	err := tx.QueryRow(ctx, `SELECT chapters FROM books WHERE id=$1`, book).Scan(&chapters)
	if err != nil {
		return err
	}
	batch := &pgx.Batch{}
	// Keep each passage bounded, even for a single long page or ink note.
	// Locations stay in reader coordinates, independent of the embedding model.
	add := func(owner *string, kind, key string, text string, loc object) {
		chars := []rune(text)
		for offset := 0; offset < len(chars); offset += 768 {
			part := strings.TrimSpace(string(chars[offset:min(len(chars), offset+768)]))
			if part == "" {
				continue
			}
			position := loc
			if kind == "text" {
				position = object{"spine_index": loc["spine_index"], "block_index": loc["block_index"], "char_offset": offset}
			}
			batch.Queue(`INSERT INTO book_embeddings(book_id,user_id,kind,source_id,chunk,content,location,content_hash,embedding_model)
              VALUES($1,$2,$3,$4,$5,$6,$7,$8,$9) ON CONFLICT DO NOTHING`, book, owner, kind, key, offset, part, position, fmt.Sprintf("%x", sha256.Sum256([]byte(part))), embeddingModel)
		}
	}
	if !b.indexed {
		switch bookPathFormat(path) {
		case "txt", "epub":
			for i, ch := range chapters {
				for _, block := range ch.Blocks {
					add(nil, "text", fmt.Sprintf("%d:%d", i, block.BlockIndex), block.Text, object{"spine_index": i, "block_index": block.BlockIndex})
				}
			}
		case "pdf":
			for page, text := range pages {
				add(nil, "pdf", strconv.Itoa(page), text, object{"page": page, "rects": []any{}})
			}
		}
	}
	audio, err := currentBookTranscripts(ctx, tx, book)
	if err != nil {
		return err
	}
	for _, seg := range audio {
		text := stringField(seg, "text")
		delete(seg, "text")
		key := fmt.Sprintf("%v:%v", seg["chapter_index"], seg["start"])
		add(nil, "audio", key, text, seg)
	}
	rows, err := tx.Query(ctx, `SELECT p.user_id,p.id,p.kind,p.state FROM book_personal_items p
 JOIN user_note_settings n ON n.user_id=p.user_id AND n.allow_worker_note_processing
 JOIN book_library_grants g ON g.user_id=p.user_id AND g.library_id=$2
 WHERE p.book_id=$1 AND p.kind IN ('annotations','bookmarks')`, book, library)
	if err != nil {
		return err
	}
	defer rows.Close()
	for rows.Next() {
		var owner, id, kind string
		var state object
		if err = rows.Scan(&owner, &id, &kind, &state); err != nil {
			return err
		}
		spine := jsonIntPtr(state, "spine_index")
		loc := object{"page": nil, "sha256": nil, "ink_version": nil, "bboxes": nil, "spine_index": spine, "chapter_title": chapterTitleAt(chapters, spine), "updated_at": state["updated_at"], "color": state["color"], "edited": false}
		text := stringField(state, "note")
		if kind == "annotations" {
			id = "ann:" + id
			loc["kind"] = "annotation_note"
			loc["block_index"], loc["char_offset"] = state["start_block_index"], state["start_char_offset"]
			if text == "" {
				loc["kind"] = "highlight"
			}
			text += "\n" + stringField(state, "selected_text")
		} else {
			id = "mark:" + id
			loc["kind"] = "bookmark"
			loc["block_index"], loc["char_offset"] = state["block_index"], state["char_offset"]
			if bookPathFormat(path) == "pdf" {
				loc["page"] = spine
			}
			text += "\n" + stringField(state, "excerpt")
		}
		loc["id"] = id
		add(&owner, "notes", id, text, loc)
	}
	if err = rows.Err(); err != nil {
		return err
	}
	if bookPathFormat(path) == "pdf" {
		rows, err = tx.Query(ctx, `SELECT n.user_id,n.page,n.ink_version,coalesce(n.manual_text,n.recognized_text),n.manual_text IS NOT NULL,n.bboxes_json,n.updated_at
   FROM book_pdf_ink_notes n JOIN book_pdf_ink i USING(book_id,user_id,sha256,page)
   JOIN user_note_settings ns ON ns.user_id=n.user_id AND ns.allow_worker_note_processing
   JOIN book_library_grants g ON g.user_id=n.user_id AND g.library_id=$2
   WHERE n.book_id=$1 AND n.sha256=$3 AND i.strokes_json!='[]' AND i.version=n.ink_version`, book, library, sha)
		if err != nil {
			return err
		}
		defer rows.Close()
		for rows.Next() {
			var owner, text string
			var page, v int
			var edited bool
			var boxes json.RawMessage
			var updated float64
			if err = rows.Scan(&owner, &page, &v, &text, &edited, &boxes, &updated); err != nil {
				return err
			}
			id := "ink:" + book + ":" + sha + ":" + strconv.Itoa(page)
			add(&owner, "notes", id, text, object{"id": id, "kind": "pdf_ink", "page": page, "spine_index": page, "block_index": 0, "char_offset": 0, "sha256": sha, "ink_version": v, "edited": edited, "bboxes": boxes, "updated_at": updated})
		}
		if err = rows.Err(); err != nil {
			return err
		}
	}
	if err = tx.SendBatch(ctx, batch).Close(); err != nil {
		return err
	}
	_, err = tx.Exec(ctx, "UPDATE books SET embedding_dirty=false WHERE id=$1", book)
	return err
}

func (s *server) embeddingPDFPages(ctx context.Context, library, book, path, sha string) ([]string, error) {
	if !validatePDFSHA256(sha) {
		return nil, failure(422, "invalid_book_pdf")
	}
	var f *os.File
	if strings.HasPrefix(path, "gdrive/") {
		req, err := http.NewRequestWithContext(ctx, http.MethodGet, "/", nil)
		if err != nil {
			return nil, err
		}
		req.SetPathValue("book", book)
		var release func()
		f, release, err = s.openPDFSource(req, "", sha)
		if err != nil {
			return nil, err
		}
		defer release()
	} else {
		storage, release, err := s.bookStorageRoot(ctx, library)
		if err != nil {
			return nil, err
		}
		defer release()
		f, err = storage.Open(path)
		if err != nil {
			return nil, err
		}
		defer f.Close()
	}
	return s.cachedPDFText(ctx, sha, f)
}

// Select only from this account's current, displayed shelves, including after
// the worker round trip. A worker grant never substitutes for note consent.
func searchableEmbeddings(u user, libraryID, bookID string, kinds []string, queryArg any) (string, []any) {
	scope := `
 FROM book_embeddings d JOIN books b ON b.id=d.book_id JOIN book_libraries l ON l.id=b.library_id
 WHERE ` + displayedBook + ` AND ($4='' OR b.library_id=$4)
 AND d.kind=ANY($5) AND d.embedding_model=$6 AND d.embedding IS NOT NULL
 AND ((d.kind<>'notes' AND d.user_id IS NULL) OR (d.kind='notes' AND d.user_id=$1 AND EXISTS (
 SELECT FROM user_note_settings ns WHERE ns.user_id=$1 AND ns.allow_worker_note_processing)))`
	args := []any{u.ID, u.Profile, queryArg, libraryID, kinds, embeddingModel}
	if bookID != "" {
		// Keep the leading key of the unique index usable in generic plans.
		scope += " AND d.book_id=$7"
		args = append(args, bookID)
	}
	return scope, args
}

// The same query vector can rank multiple kinds from the same model.
func (s *server) bookQueryVector(ctx context.Context, u user, libraryID, bookID string, kinds []string, query string) (string, error) {
	lib, kind, err := s.bookQuerySource(ctx, u, libraryID, bookID, kinds)
	if err != nil || lib == "" {
		return "", err
	}
	return s.queryEmbedding(ctx, u.ID, lib, bookID, kind, query)
}

var encoderCapability = object{"job_types": []string{"text_embed"}, "text_embed": true, "embedding_model": embeddingModel, "embedding_dim": embeddingDim}

func (s *server) bookQuerySource(ctx context.Context, u user, libraryID, bookID string, kinds []string) (string, string, error) {
	scope, args := searchableEmbeddings(u, libraryID, bookID, kinds, encoderCapability)
	var lib, kind string
	err := s.db.QueryRow(ctx, `SELECT b.library_id,d.kind `+scope+`
 AND EXISTS(SELECT FROM worker_book_libraries g JOIN transcription_workers w ON w.id=g.worker_id
 JOIN users actor ON actor.id=w.owner_user_id WHERE g.library_id=b.library_id AND actor.enabled AND actor.profile='owner'
 AND w.revoked_at IS NULL AND w.protocol_version=1 AND w.last_seen_at>=now()-interval '120 seconds'
 AND w.capabilities_json @> $3::jsonb) LIMIT 1`, args...).Scan(&lib, &kind)
	if errors.Is(err, pgx.ErrNoRows) {
		return "", "", nil
	}
	return lib, kind, err
}

// HNSW applies filters after searching the global graph. If it can't fill the
// window, replace it with an exact top 50 from the same visible rows. The
// function form of <=> keeps that sort off HNSW, including for a single book.
func rankedEmbeddings(source string, exact bool) string {
	scope := `WITH visible AS NOT MATERIALIZED (` + source + `)`
	const scan = `SELECT *,public.cosine_distance(embedding,$3::public.vector) AS distance FROM visible`
	if exact {
		return scope + `, ranked AS (` + scan + ` ORDER BY distance LIMIT 50)`
	}
	return scope + `, nearest AS (
 SELECT *,embedding OPERATOR(public.<=>) $3::public.vector AS distance FROM visible ORDER BY distance LIMIT 50
 ), coverage AS (SELECT count(*)=50 AS complete FROM nearest), ranked AS (
 SELECT * FROM nearest WHERE (SELECT complete FROM coverage)
 UNION ALL
 (` + scan + ` WHERE NOT (SELECT complete FROM coverage) ORDER BY distance LIMIT 50)
 )`
}

func (s *server) semanticBookMatches(ctx context.Context, u user, libraryID, bookID string, kinds []string, query, vector string) ([]object, error) {
	scope, args := searchableEmbeddings(u, libraryID, bookID, kinds, vector)
	source := `SELECT d.kind,d.location,d.content,b.id,b.library_id,b.title,b.path,d.embedding` + scope
	rows, err := s.db.Query(ctx, rankedEmbeddings(source, bookID != "")+`
 SELECT kind,location,content,id,library_id,title,path FROM ranked WHERE distance<1 ORDER BY distance`, args...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var hits []object
	for rows.Next() {
		var loc object
		var kind, text, id, library, title, path string
		if err = rows.Scan(&kind, &loc, &text, &id, &library, &title, &path); err != nil {
			return nil, err
		}
		loc["match_kind"] = "semantic"
		if bookID == "" {
			loc["book_id"], loc["library_id"], loc["book_title"], loc["book_format"] = id, library, title, bookPathFormat(path)
		}
		if kind == "audio" {
			loc["text"] = text
		} else {
			loc["excerpt"] = noteExcerpt(text, strings.ToLower(query), 70)
		}
		hits = append(hits, loc)
	}
	return hits, rows.Err()
}

func (s *server) queryEmbedding(ctx context.Context, actor, lib, book, kind, query string) (string, error) {
	id := newID("cj_")
	opts := embeddingRequest{Purpose: "query", Library: lib, Kind: kind, Query: query}
	_, err := s.db.Exec(ctx, `INSERT INTO compute_jobs(id,job_type,book_id,requested_by_user_id,extract_voiceprints,extra_options_json)
 VALUES($1,'text_embed',nullif($2,''),$3,false,$4)`, id, book, actor, opts)
	if err != nil {
		return "", err
	}
	s.workerQueue.notify()
	defer func() {
		clean, cancel := context.WithTimeout(context.WithoutCancel(ctx), time.Second)
		defer cancel()
		_, _ = s.db.Exec(clean, "DELETE FROM compute_jobs WHERE id=$1", id)
	}()
	timer := time.NewTimer(2750 * time.Millisecond)
	defer timer.Stop()
	tick := time.NewTicker(75 * time.Millisecond)
	defer tick.Stop()
	for {
		select {
		case <-ctx.Done():
			return "", ctx.Err()
		case <-timer.C:
			return "", nil
		case <-tick.C:
			var status, vector string
			err = s.db.QueryRow(ctx, `SELECT status,coalesce((result_json->'embedding')::text,'') FROM compute_jobs WHERE id=$1`, id).Scan(&status, &vector)
			if errors.Is(err, pgx.ErrNoRows) {
				return "", nil
			}
			if err != nil {
				return "", err
			}
			if status != "queued" && status != "running" {
				return vector, nil
			}
		}
	}
}
