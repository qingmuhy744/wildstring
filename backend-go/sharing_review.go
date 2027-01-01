package main

import (
	"context"
	"errors"
	"mime"
	"net/http"
	"os"
	"strings"

	"github.com/jackc/pgx/v5"
)

func (s *server) enqueueSubmission(ctx context.Context, tx *eventTx, sub mediaSubmission) (string, error) {
	if sub.ID == "" {
		id, err := agentID()
		if err != nil {
			return "", err
		}
		sub.ID = id
	}
	if sub.Status == "" {
		sub.Status = "pending"
	}
	if sub.Data == nil {
		sub.Data = object{}
	}
	_, err := tx.Exec(ctx, `INSERT INTO media_submissions(id,kind,library_id,submitter_id,title,filename,path,content_type,author,description,status,data)
 VALUES($1,$2,$3,$4,$5,$6,$7,$8,$9,$10,$11,$12)`, sub.ID, sub.Kind, sub.LibraryID, sub.SubmitterID, sub.Title, sub.FileName, sub.Path, sub.ContentType, sub.Author, sub.Description, sub.Status, sub.Data)
	if err != nil {
		return "", err
	}
	if err = auditSharing(ctx, tx, user{ID: sub.SubmitterID}, sub.Kind, sub.LibraryID, "submit", sub.ID, object{"version": 1, "status": sub.Status}); err != nil {
		return "", err
	}
	return sub.ID, notifySubmission(ctx, tx, sub)
}

// Use the existing inbox without embedding private filenames or the contents of a draft.
func notifySubmission(ctx context.Context, tx *eventTx, sub mediaSubmission) error {
	// Include every changed recipient, including managers whose earlier
	// review notification was settled by this decision.
	change := func(query string, args ...any) (int, error) {
		rows, err := tx.Query(ctx, query+" RETURNING user_id", args...)
		if err != nil {
			return 0, err
		}
		recipients, err := pgx.CollectRows(rows, pgx.RowTo[string])
		for _, id := range recipients {
			tx.inboxes[id] = true
		}
		return len(recipients), err
	}
	if _, err := change(`UPDATE go_agent_notifications SET read_at=now(),changed_seq=nextval('go_agent_notification_changes')
 WHERE event_type='sharing.review' AND trace_id=$1 AND read_at IS NULL`, sub.ID); err != nil {
		return err
	}
	if sub.Status == "withdrawn" {
		return nil
	}
	if sub.Status == "returned" || sub.Status == "published" {
		_, err := change(`INSERT INTO go_agent_notifications(id,user_id,event_type,title,summary,trace_id)
    VALUES(replace(gen_random_uuid()::text,'-',''),$1,'sharing.result',$2,'查看投稿详情',$3)`, sub.SubmitterID, map[bool]string{true: "投稿已发布", false: "投稿已退回"}[sub.Status == "published"], sub.ID)
		return err
	}
	count, err := change(`INSERT INTO go_agent_notifications(id,user_id,event_type,title,summary,trace_id)
 SELECT replace(gen_random_uuid()::text,'-',''),u.id,'sharing.review',$3,'查看投稿详情',$1
 FROM users u JOIN `+sharingTables[sub.Kind].grants+` g ON g.user_id=u.id AND g.library_id=$2
 WHERE u.enabled AND g.role='manager'`, sub.ID, sub.LibraryID, map[bool]string{true: "有待整理的投稿", false: "有新的投稿待确认"}[sub.Status == "conflict"])
	if err == nil && count == 0 {
		_, err = change(`INSERT INTO go_agent_notifications(id,user_id,event_type,title,summary,trace_id)
    SELECT replace(gen_random_uuid()::text,'-',''),id,'sharing.review','尚未设置库管理员','请在成员设置中指定库管理员。',$1
    FROM users WHERE profile='owner' AND enabled`, sub.ID)
	}
	return err
}

const submissionColumns = `SELECT m.id,m.kind,m.library_id,m.submitter_id,m.title,m.filename,m.path,m.content_type,
 m.author,m.description,m.status,m.reason,m.version,m.data,u.username
 FROM media_submissions m JOIN users u ON u.id=m.submitter_id `

type reviewItem struct {
	mediaSubmission
	Username string
}

func scanReview(row pgx.Row) (reviewItem, error) {
	var v reviewItem
	err := row.Scan(&v.ID, &v.Kind, &v.LibraryID, &v.SubmitterID, &v.Title, &v.FileName, &v.Path, &v.ContentType, &v.Author, &v.Description, &v.Status, &v.Reason, &v.Version, &v.Data, &v.Username)
	if errors.Is(err, pgx.ErrNoRows) {
		return v, failure(404, "submission_not_found")
	}
	return v, err
}

func (v reviewItem) summary(a mediaSpace, u user) object {
	mine := v.SubmitterID == u.ID
	pending := v.Status == "pending"
	conflict := v.Status == "conflict"
	if !mine && !(pending && a.canEdit() || conflict && a.Role == "manager") {
		return nil
	}
	return object{"id": v.ID, "kind": v.Kind, "library_id": v.LibraryID, "library_name": a.Name, "title": v.Title, "submitter": v.Username, "version": v.Version,
		"status": v.Status, "reason": v.Reason, "mine": mine, "can_review": pending && a.Role == "manager",
		"can_edit": pending && (a.canEdit() || mine && a.canAdd()), "can_resolve": conflict && a.Role == "manager",
		"can_withdraw": mine && (pending || conflict || v.Status == "returned"), "can_resubmit": mine && a.canAdd() && v.Status == "returned"}
}

func (s *server) sharingHome(w http.ResponseWriter, r *http.Request, u user) error {
	ctx := r.Context()
	spaces := []mediaSpace{}
	index := map[[2]string]mediaSpace{}
	for _, kind := range []string{"music", "book", "podcast"} {
		t := sharingTables[kind]
		rows, err := s.db.Query(ctx, spaceQuery(t, true)+` ORDER BY lower(l.name),l.id`, u.ID)
		if err != nil {
			return err
		}
		group, err := pgx.CollectRows(rows, func(row pgx.CollectableRow) (mediaSpace, error) { return readSpace(row, kind) })
		if err != nil {
			return err
		}
		for _, a := range group {
			index[[2]string{kind, a.ID}] = a
		}
		spaces = append(spaces, group...)
	}
	rows, err := s.db.Query(ctx, submissionColumns+`WHERE m.submitter_id=$1 OR m.status IN ('pending','conflict') ORDER BY m.updated_at DESC,m.id`, u.ID)
	if err != nil {
		return err
	}
	submissions := []object{}
	defer rows.Close()
	for rows.Next() {
		v, e := scanReview(rows)
		if e != nil {
			return e
		}
		a, ok := index[[2]string{v.Kind, v.LibraryID}]
		if !ok {
			continue
		}
		if doc := v.summary(a, u); doc != nil {
			submissions = append(submissions, doc)
		}
	}
	if rows.Err() != nil {
		return rows.Err()
	}
	writeJSON(w, 200, object{"spaces": spaces, "submissions": submissions})
	return nil
}

func (s *server) reviewAccess(r *http.Request, u user, db queryable, lock bool) (reviewItem, object, error) {
	query := submissionColumns + `WHERE m.id=$1`
	if lock {
		query += " FOR UPDATE OF m"
	}
	ctx := r.Context()
	v, err := scanReview(db.QueryRow(ctx, query, r.PathValue("submission")))
	if err != nil {
		return v, nil, err
	}
	t := sharingTables[v.Kind]
	a, err := readSpace(db.QueryRow(ctx, spaceQuery(t, false)+` AND l.id=$2`, u.ID, v.LibraryID), v.Kind)
	if err != nil {
		return v, nil, err
	}
	doc := v.summary(a, u)
	if doc == nil {
		return v, nil, failure(404, "submission_not_found")
	}
	return v, doc, nil
}

func (s *server) submissionDetail(w http.ResponseWriter, r *http.Request, u user) error {
	v, doc, err := s.reviewAccess(r, u, s.db, false)
	if err != nil {
		return err
	}
	if v.Kind == "book" {
		doc["metadata"] = v.Data["metadata"]
		doc["authors"] = v.Data["authors"]
	}
	doc["author"], doc["filename"], doc["description"] = v.Author, v.FileName, v.Description
	doc["source_url"], doc["preview_url"], doc["preview_type"] = stringField(v.Data, "feed_url"), "", v.ContentType
	if v.Status != "published" && v.Status != "withdrawn" && v.Path != "" {
		doc["preview_url"] = "/api/v1/sharing/submissions/" + v.ID + "/preview"
	}
	writeJSON(w, 200, doc)
	return nil
}

type previewWriter struct {
	http.ResponseWriter
	status int
}

// A preview may come from a remote feed or an uploaded original. Never let the
// browser infer a document type from the first bytes of an unknown stream.
func (p *previewWriter) WriteHeader(code int) {
	if p.status != 0 {
		return
	}
	p.status = code
	kind, _, _ := mime.ParseMediaType(p.Header().Get("Content-Type"))
	switch kind {
	case "application/octet-stream", "video/mp4", "text/plain", "application/pdf", "application/epub+zip", "application/x-mobipocket-ebook", "application/vnd.amazon.ebook", "multipart/byteranges":
	default:
		if !strings.HasPrefix(kind, "audio/") {
			p.Header().Set("Content-Type", "application/octet-stream")
		}
	}
	p.ResponseWriter.WriteHeader(code)
}

func (p *previewWriter) Write(data []byte) (int, error) {
	if p.status == 0 {
		if p.Header().Get("Content-Type") == "" {
			p.Header().Set("Content-Type", "application/octet-stream")
		}
		p.WriteHeader(http.StatusOK)
	}
	return p.ResponseWriter.Write(data)
}

func (s *server) submissionPreview(w http.ResponseWriter, r *http.Request, u user) error {
	v, _, err := s.reviewAccess(r, u, s.db, false)
	if err != nil {
		return err
	}
	if v.Path == "" || v.Status == "published" || v.Status == "withdrawn" {
		return failure(404, "preview_unavailable")
	}
	out := &previewWriter{ResponseWriter: w}
	w.Header().Set("X-Content-Type-Options", "nosniff")
	w.Header().Set("Content-Security-Policy", "sandbox; default-src 'none'")
	if v.Kind == "podcast" {
		if err = s.reviewEpisode(out, r, v.mediaSubmission); err != nil {
			return err
		}
	} else {
		root := s.media
		if v.Kind == "book" {
			storage, closeStorage, e := s.bookStorageRoot(r.Context(), v.LibraryID)
			if e != nil {
				return e
			}
			defer closeStorage()
			root = storage
			w.Header().Set("Content-Disposition", mime.FormatMediaType("attachment", map[string]string{"filename": v.FileName}))
		}
		f, e := root.Open(v.Path)
		if errors.Is(e, os.ErrNotExist) {
			return failure(404, "preview_unavailable")
		}
		if e != nil {
			return e
		}
		defer f.Close()
		st, e := f.Stat()
		if e != nil {
			return e
		}
		w.Header().Set("Content-Type", v.ContentType)
		http.ServeContent(out, r, v.FileName, st.ModTime(), f)
	}

	return err
}
