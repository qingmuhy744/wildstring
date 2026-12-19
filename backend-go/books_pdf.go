package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
	"strconv"
	"strings"
	"time"

	"github.com/jackc/pgx/v5"
)

var validSHA256Hex = regexp.MustCompile(`^[0-9a-f]{64}$`)

const (
	pdfCommandTimeout = 15 * time.Second
	maxPDFInkStrokes  = 512
	maxPDFInkPoints   = 64000
	maxStrokePoints   = 4096
)

func validatePDFSHA256(sha string) bool {
	return validSHA256Hex.MatchString(sha)
}

func (s *server) resolvePDFDocument(r *http.Request, u user) (bookID, sha, absPath string, err error) {
	bookID = r.PathValue("book")
	sha = strings.ToLower(strings.TrimSpace(r.PathValue("sha256")))
	if !validatePDFSHA256(sha) {
		return "", "", "", failure(http.StatusNotFound, "book_chapter_not_found")
	}
	var libID, storedSHA, relPath string
	err = s.db.QueryRow(r.Context(), `SELECT library_id, sha256, path FROM books WHERE id=$1`, bookID).
		Scan(&libID, &storedSHA, &relPath)
	if errors.Is(err, pgx.ErrNoRows) {
		return "", "", "", failure(http.StatusNotFound, "book_not_found")
	}
	if err != nil {
		return "", "", "", err
	}
	if err := s.allowedBookLibrary(r, u, libID); err != nil {
		return "", "", "", err
	}
	if strings.ToLower(storedSHA) != sha {
		return "", "", "", failure(http.StatusNotFound, "book_chapter_not_found")
	}
	if !strings.HasSuffix(strings.ToLower(relPath), ".pdf") {
		return "", "", "", failure(http.StatusNotFound, "book_chapter_not_found")
	}
	absPath = filepath.Join(s.media.Name(), relPath)
	cleanBase := filepath.Clean(s.media.Name()) + string(os.PathSeparator)
	cleanTarget := filepath.Clean(absPath)
	if !strings.HasPrefix(cleanTarget, cleanBase) {
		return "", "", "", failure(http.StatusForbidden, "invalid_media_path")
	}
	if _, err := os.Stat(cleanTarget); err != nil {
		return "", "", "", failure(http.StatusNotFound, "book_chapter_not_found")
	}
	return bookID, sha, cleanTarget, nil
}

func runPDFTool(ctx context.Context, bin string, args ...string) ([]byte, error) {
	cctx, cancel := context.WithTimeout(ctx, pdfCommandTimeout)
	defer cancel()
	cmd := exec.CommandContext(cctx, bin, args...) //nolint:gosec // args are validated integers/paths without shell
	var stdout, stderr bytes.Buffer
	cmd.Stdout = &stdout
	cmd.Stderr = &stderr
	if err := cmd.Run(); err != nil {
		return nil, fmt.Errorf("%s failed: %w", bin, err)
	}
	return stdout.Bytes(), nil
}

func buildPDFPageRenderArgs(pdfPath string, pageOneIndexed int, format string, maxEdge int) []string {
	flag := "-jpeg"
	if format == "png" {
		flag = "-png"
	}
	pageStr := strconv.Itoa(pageOneIndexed)
	return []string{
		flag,
		"-singlefile",
		"-f", pageStr,
		"-l", pageStr,
		"-scale-to", strconv.Itoa(maxEdge),
		pdfPath,
	}
}

func (s *server) pdfCacheDir(sha string) string {
	return filepath.Join(s.media.Name(), "cache", "pdf", sha)
}

func (s *server) bookPDFOutline(w http.ResponseWriter, r *http.Request, u user) error {
	_, sha, pdfPath, err := s.resolvePDFDocument(r, u)
	if err != nil {
		return err
	}
	out, err := runPDFTool(r.Context(), "pdfinfo", pdfPath)
	if err != nil {
		return failure(http.StatusUnprocessableEntity, "ebook_invalid")
	}
	pages := 0
	for _, line := range strings.Split(string(out), "\n") {
		if strings.HasPrefix(line, "Pages:") {
			val := strings.TrimSpace(strings.TrimPrefix(line, "Pages:"))
			if n, err := strconv.Atoi(val); err == nil {
				pages = n
			}
		}
	}
	writeJSON(w, http.StatusOK, object{
		"sha256":  sha,
		"pages":   pages,
		"outline": []object{},
	})
	return nil
}

func (s *server) bookPDFSearch(w http.ResponseWriter, r *http.Request, u user) error {
	_, sha, pdfPath, err := s.resolvePDFDocument(r, u)
	if err != nil {
		return err
	}
	q := strings.TrimSpace(r.URL.Query().Get("q"))
	if q == "" {
		writeJSON(w, http.StatusOK, object{"sha256": sha, "query": q, "hits": []object{}})
		return nil
	}
	out, err := runPDFTool(r.Context(), "pdftotext", "-q", pdfPath, "-")
	if err != nil {
		return failure(http.StatusUnprocessableEntity, "ebook_invalid")
	}
	qLower := strings.ToLower(q)
	pages := strings.Split(string(out), "\f")
	hits := []object{}
	for idx, text := range pages {
		pos := strings.Index(strings.ToLower(text), qLower)
		if pos < 0 {
			continue
		}
		start := pos - 40
		if start < 0 {
			start = 0
		}
		end := pos + len(q) + 60
		if end > len(text) {
			end = len(text)
		}
		hits = append(hits, object{
			"page":    idx,
			"snippet": strings.TrimSpace(text[start:end]),
		})
		if len(hits) >= 50 {
			break
		}
	}
	writeJSON(w, http.StatusOK, object{"sha256": sha, "query": q, "hits": hits})
	return nil
}

func (s *server) bookPDFLines(w http.ResponseWriter, r *http.Request, u user) error {
	_, sha, pdfPath, err := s.resolvePDFDocument(r, u)
	if err != nil {
		return err
	}
	page, err := strconv.Atoi(r.PathValue("page"))
	if err != nil || page < 0 || page > 5000 {
		return failure(http.StatusNotFound, "book_chapter_not_found")
	}
	pStr := strconv.Itoa(page + 1)
	out, err := runPDFTool(r.Context(), "pdftotext", "-q", "-f", pStr, "-l", pStr, pdfPath, "-")
	if err != nil {
		return failure(http.StatusUnprocessableEntity, "ebook_invalid")
	}
	lines := []object{}
	for i, raw := range strings.Split(string(out), "\n") {
		txt := strings.TrimSpace(raw)
		if txt == "" {
			continue
		}
		lines = append(lines, object{"index": i, "text": txt})
	}
	writeJSON(w, http.StatusOK, object{"sha256": sha, "page": page, "lines": lines})
	return nil
}

func (s *server) renderAndServePDFPage(w http.ResponseWriter, r *http.Request, u user, format string, maxEdge int) error {
	_, sha, pdfPath, err := s.resolvePDFDocument(r, u)
	if err != nil {
		return err
	}
	page, err := strconv.Atoi(r.PathValue("page"))
	if err != nil || page < 0 || page > 5000 {
		return failure(http.StatusNotFound, "book_chapter_not_found")
	}
	ext := "jpg"
	contentType := "image/jpeg"
	if format == "png" {
		ext = "png"
		contentType = "image/png"
	}
	cacheDir := s.pdfCacheDir(sha)
	cacheFile := filepath.Join(cacheDir, fmt.Sprintf("p%d_%d.%s", page, maxEdge, ext))
	if cached, err := os.ReadFile(cacheFile); err == nil && len(cached) > 0 {
		w.Header().Set("Content-Type", contentType)
		w.Header().Set("Cache-Control", "private, no-store")
		w.WriteHeader(http.StatusOK)
		_, _ = w.Write(cached)
		return nil
	}
	if err := os.MkdirAll(cacheDir, 0o700); err != nil {
		return err
	}
	tmpPrefix := filepath.Join(cacheDir, fmt.Sprintf(".tmp_%d_%d_%d", page, maxEdge, time.Now().UnixNano()))
	args := append(buildPDFPageRenderArgs(pdfPath, page+1, format, maxEdge), tmpPrefix)
	if _, err := runPDFTool(r.Context(), "pdftoppm", args...); err != nil {
		_ = os.Remove(tmpPrefix + "." + ext)
		return failure(http.StatusUnprocessableEntity, "ebook_invalid")
	}
	renderedPath := tmpPrefix + "." + ext
	data, err := os.ReadFile(renderedPath)
	if err != nil {
		_ = os.Remove(renderedPath)
		return failure(http.StatusUnprocessableEntity, "ebook_invalid")
	}
	_ = os.Rename(renderedPath, cacheFile)
	w.Header().Set("Content-Type", contentType)
	w.Header().Set("Cache-Control", "private, no-store")
	w.WriteHeader(http.StatusOK)
	_, _ = w.Write(data)
	return nil
}

func (s *server) bookPDFPageImage(w http.ResponseWriter, r *http.Request, u user) error {
	return s.renderAndServePDFPage(w, r, u, "jpeg", 2304)
}

func (s *server) bookPDFDetailImage(w http.ResponseWriter, r *http.Request, u user) error {
	return s.renderAndServePDFPage(w, r, u, "png", 3200)
}

func (s *server) bookPDFGetInk(w http.ResponseWriter, r *http.Request, u user) error {
	bookID, sha, _, err := s.resolvePDFDocument(r, u)
	if err != nil {
		return err
	}
	page, err := strconv.Atoi(r.PathValue("page"))
	if err != nil || page < 0 || page > 5000 {
		return failure(http.StatusNotFound, "book_chapter_not_found")
	}
	var strokesRaw []byte
	var version int
	err = s.db.QueryRow(r.Context(), `SELECT strokes_json, version FROM book_pdf_ink
		WHERE book_id=$1 AND user_id=$2 AND sha256=$3 AND page=$4`,
		bookID, u.ID, sha, page).Scan(&strokesRaw, &version)
	if errors.Is(err, pgx.ErrNoRows) {
		writeJSON(w, http.StatusOK, object{"strokes": []any{}, "version": 0})
		return nil
	}
	if err != nil {
		return err
	}
	writeJSON(w, http.StatusOK, object{"strokes": json.RawMessage(strokesRaw), "version": version})
	return nil
}

type pdfInkStroke struct {
	Tool   string       `json:"tool"`
	Points [][2]float64 `json:"points"`
}

func validatePDFInkStrokes(strokes []pdfInkStroke) error {
	if len(strokes) > maxPDFInkStrokes {
		return failure(http.StatusUnprocessableEntity, "too_many_strokes")
	}
	totalPoints := 0
	for _, st := range strokes {
		if st.Tool != "pen" && st.Tool != "marker" {
			return failure(http.StatusUnprocessableEntity, "invalid_stroke_tool")
		}
		if len(st.Points) == 0 || len(st.Points) > maxStrokePoints {
			return failure(http.StatusUnprocessableEntity, "invalid_stroke_points")
		}
		for _, pt := range st.Points {
			if pt[0] < 0 || pt[0] > 1 || pt[1] < 0 || pt[1] > 1 {
				return failure(http.StatusUnprocessableEntity, "invalid_stroke_coordinate")
			}
		}
		totalPoints += len(st.Points)
		if totalPoints > maxPDFInkPoints {
			return failure(http.StatusUnprocessableEntity, "too_many_points")
		}
	}
	return nil
}

func (s *server) bookPDFPutInk(w http.ResponseWriter, r *http.Request, u user) error {
	bookID, sha, _, err := s.resolvePDFDocument(r, u)
	if err != nil {
		return err
	}
	page, err := strconv.Atoi(r.PathValue("page"))
	if err != nil || page < 0 || page > 5000 {
		return failure(http.StatusNotFound, "book_chapter_not_found")
	}
	var body struct {
		Version int            `json:"version"`
		Strokes []pdfInkStroke `json:"strokes"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	if body.Version < 0 {
		return failure(http.StatusUnprocessableEntity, "invalid_ink_version")
	}
	if err := validatePDFInkStrokes(body.Strokes); err != nil {
		return err
	}
	strokesBytes, err := json.Marshal(body.Strokes)
	if err != nil {
		return err
	}

	ctx := r.Context()
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	var currentVer int
	err = tx.QueryRow(ctx, `SELECT version FROM book_pdf_ink
		WHERE book_id=$1 AND user_id=$2 AND sha256=$3 AND page=$4 FOR UPDATE`,
		bookID, u.ID, sha, page).Scan(&currentVer)
	if errors.Is(err, pgx.ErrNoRows) {
		currentVer = 0
	} else if err != nil {
		return err
	}
	if body.Version != currentVer {
		return failure(http.StatusConflict, "book_pdf_ink_conflict")
	}
	newVer := body.Version + 1
	_, err = tx.Exec(ctx, `INSERT INTO book_pdf_ink(book_id, user_id, sha256, page, strokes_json, version)
		VALUES($1,$2,$3,$4,$5,$6)
		ON CONFLICT(book_id, user_id, sha256, page) DO UPDATE SET
		strokes_json=EXCLUDED.strokes_json, version=EXCLUDED.version`,
		bookID, u.ID, sha, page, strokesBytes, newVer)
	if err != nil {
		return err
	}
	if err := tx.Commit(ctx); err != nil {
		return err
	}
	writeJSON(w, http.StatusOK, object{"version": newVer})
	return nil
}
