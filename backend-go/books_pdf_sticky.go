package main

import (
	"encoding/json"
	"errors"
	"net/http"
	"regexp"
	"strconv"
	"strings"
	"unicode/utf8"

	"github.com/jackc/pgx/v5"
)

func (s *server) bookPDFStickies(w http.ResponseWriter, r *http.Request, u user) error {
	book, sha, _, _, err := s.resolvePDFDocument(r, u)
	if err != nil {
		return err
	}
	rows, err := s.db.Query(r.Context(), `SELECT id::text,page,x,y,left(text,100) AS text,version
 FROM book_pdf_stickies WHERE book_id=$1 AND user_id=$2 AND sha256=$3 ORDER BY page,y,x,id`, book, u.ID, sha)
	if err != nil {
		return err
	}
	pins, err := pgx.CollectRows(rows, pgx.RowToMap)
	if err != nil {
		return err
	}
	writeJSON(w, 200, pins)
	return nil
}

var stickyID = regexp.MustCompile(`(?i)^[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}$`)

func (s *server) bookPDFSticky(w http.ResponseWriter, r *http.Request, u user) error {
	book, sha, _, page, err := s.resolvePDFDocument(r, u)
	if err != nil {
		return err
	}
	id := r.PathValue("sticky")
	if !stickyID.MatchString(id) {
		return failure(422, "invalid_request")
	}
	const where = ` WHERE book_id=$1 AND user_id=$2 AND sha256=$3 AND page=$4 AND id=$5`
	key := []any{book, u.ID, sha, page, id}
	ctx := r.Context()
	switch r.Method {
	case http.MethodGet:
		var result json.RawMessage
		err = s.db.QueryRow(ctx, `SELECT json_build_object('id',id,'page',page,'x',x,'y',y,'text',text,'strokes',strokes_json,'version',version) FROM book_pdf_stickies`+where, key...).Scan(&result)
		if errors.Is(err, pgx.ErrNoRows) {
			return failure(404, "book_pdf_sticky_not_found")
		}
		if err != nil {
			return err
		}
		writeJSON(w, 200, result)
	case http.MethodDelete:
		version, err := strconv.Atoi(r.URL.Query().Get("version"))
		if err != nil || version < 1 {
			return failure(422, "invalid_request")
		}
		tag, err := s.db.Exec(ctx, `DELETE FROM book_pdf_stickies`+where+` AND version=$6`, append(key, version)...)
		if err != nil {
			return err
		}
		if tag.RowsAffected() == 0 {
			return failure(409, "book_pdf_sticky_conflict")
		}
		w.WriteHeader(http.StatusNoContent)
	case http.MethodPut:
		var body struct {
			X, Y    *float64
			Version *int
			Text    string
			Strokes []pdfInkStroke
		}
		if err := readJSON(w, r, &body); err != nil {
			return err
		}
		body.Text = strings.TrimSpace(body.Text)
		if body.X == nil || body.Y == nil || *body.X < 0 || *body.X > 1 || *body.Y < 0 || *body.Y > 1 || body.Version == nil || *body.Version < 0 || utf8.RuneCountInString(body.Text) > 8000 || (body.Text == "") == (len(body.Strokes) == 0) {
			return failure(422, "invalid_request")
		}
		if body.Strokes == nil {
			body.Strokes = []pdfInkStroke{}
		}
		for _, stroke := range body.Strokes {
			if stroke.Inputs == "" || len(stroke.Points) > 0 {
				return failure(422, "invalid_stroke_inputs")
			}
		}
		if err := validatePDFInkStrokes(body.Strokes); err != nil {
			return err
		}
		var next int
		if *body.Version == 0 {
			err = s.db.QueryRow(ctx, `INSERT INTO book_pdf_stickies(book_id,user_id,sha256,page,id,x,y,text,strokes_json,version)
    VALUES($1,$2,$3,$4,$5,$6,$7,$8,$9,1) ON CONFLICT DO NOTHING RETURNING version`, append(key, *body.X, *body.Y, body.Text, body.Strokes)...).Scan(&next)
		} else {
			err = s.db.QueryRow(ctx, `UPDATE book_pdf_stickies SET text=$7, strokes_json=$8,version=version+1`+where+` AND version=$6 RETURNING version`, append(key, *body.Version, body.Text, body.Strokes)...).Scan(&next)
		}
		if errors.Is(err, pgx.ErrNoRows) {
			return failure(409, "book_pdf_sticky_conflict")
		}
		if err != nil {
			return err
		}
		writeJSON(w, 200, object{"version": next})
	}
	return nil
}
