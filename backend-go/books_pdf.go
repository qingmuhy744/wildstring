package main

import (
	"bytes"
	"context"
	"encoding/json"
	"encoding/xml"
	"errors"
	"fmt"
	"io"
	"math"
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

func (s *server) resolvePDFDocument(r *http.Request, u user) (bookID, sha, absPath string, page int, err error) {
	bookID = r.PathValue("book")
	sha = strings.ToLower(strings.TrimSpace(r.PathValue("sha256")))
	if !validatePDFSHA256(sha) {
		return "", "", "", 0, failure(http.StatusNotFound, "book_chapter_not_found")
	}
	var libID, storedSHA, relPath string
	var pages int
	err = s.db.QueryRow(r.Context(), `SELECT library_id, sha256, path, jsonb_array_length(chapters) FROM books WHERE id=$1 AND trashed_at IS NULL`, bookID).
		Scan(&libID, &storedSHA, &relPath, &pages)
	if errors.Is(err, pgx.ErrNoRows) {
		return "", "", "", 0, failure(http.StatusNotFound, "book_not_found")
	}
	if err != nil {
		return "", "", "", 0, err
	}
	if err := s.allowedBookLibrary(r, u, libID); err != nil {
		return "", "", "", 0, err
	}
	if strings.ToLower(storedSHA) != sha {
		return "", "", "", 0, failure(http.StatusNotFound, "book_chapter_not_found")
	}
	if !strings.HasSuffix(strings.ToLower(relPath), ".pdf") {
		return "", "", "", 0, failure(http.StatusNotFound, "book_chapter_not_found")
	}
	if value := r.PathValue("page"); value != "" {
		page, err = strconv.Atoi(value)
		if err != nil || page < 0 || page >= pages {
			return "", "", "", 0, failure(http.StatusNotFound, "book_chapter_not_found")
		}
	}
	if strings.HasPrefix(relPath, "gdrive/") {
		// Ink and rendered-page cache hits only require an authorized edition.
		return bookID, sha, "", page, nil
	}
	storage, closeStorage, err := s.bookStorageRoot(r.Context(), libID)
	if err != nil {
		return "", "", "", 0, err
	}
	defer closeStorage()
	absPath = filepath.Join(storage.Name(), relPath)
	cleanBase := filepath.Clean(storage.Name()) + string(os.PathSeparator)
	cleanTarget := filepath.Clean(absPath)
	if !strings.HasPrefix(cleanTarget, cleanBase) {
		return "", "", "", 0, failure(http.StatusForbidden, "invalid_media_path")
	}
	if _, err := os.Stat(cleanTarget); err != nil {
		return "", "", "", 0, failure(http.StatusNotFound, "book_chapter_not_found")
	}
	return bookID, sha, cleanTarget, page, nil
}

// Cache admission can rename the temporary download. Give Poppler the
// validated open file, so a render does not depend on the temporary path.
const pdfInput = "/dev/fd/3"

func (s *server) openPDFSource(r *http.Request, localPath, sha string) (*os.File, func(), error) {
	if localPath == "" {
		return s.openDriveBookInput(r, r.PathValue("book"), "ebook", 0, sha)
	}
	file, err := os.Open(localPath)
	if err != nil {
		return nil, nil, failure(404, "book_chapter_not_found")
	}
	return file, func() { _ = file.Close() }, nil
}

func runPDFTool(ctx context.Context, input *os.File, bin string, args ...string) ([]byte, error) {
	cctx, cancel := context.WithTimeout(ctx, pdfCommandTimeout)
	defer cancel()
	cmd := exec.CommandContext(cctx, bin, args...) //nolint:gosec // args are validated integers/paths without shell
	cmd.ExtraFiles = []*os.File{input}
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

func parseBookPDF(ctx context.Context, data []byte) ([]bookChapter, error) {
	ctx, cancel := context.WithTimeout(ctx, pdfCommandTimeout)
	defer cancel()
	cmd := exec.CommandContext(ctx, "pdfinfo", "-")
	cmd.Stdin = bytes.NewReader(data)
	out, err := cmd.Output()
	count := parsePDFPageCount(out)
	if err != nil || count < 1 || count > 5000 {
		return nil, failure(422, "ebook_invalid")
	}
	pages := make([]bookChapter, count)
	for i := range pages {
		pages[i] = bookChapter{Title: strconv.Itoa(i + 1), Blocks: []bookBlock{{Tag: "p", Runs: []object{}}}}
	}
	return pages, nil
}

func parsePDFPageCount(pdfinfoOutput []byte) int {
	for _, line := range strings.Split(string(pdfinfoOutput), "\n") {
		if strings.HasPrefix(line, "Pages:") {
			val := strings.TrimSpace(strings.TrimPrefix(line, "Pages:"))
			if n, err := strconv.Atoi(val); err == nil {
				return n
			}
		}
	}
	return 0
}

var pdfPageSizeRE = regexp.MustCompile(`(?m)^Page(?:\s+\d+)?\s+size:\s*([0-9.]+)\s*x\s*([0-9.]+)`)

func parsePDFPageSize(pdfinfoOutput []byte) (float64, float64) {
	m := pdfPageSizeRE.FindSubmatch(pdfinfoOutput)
	if len(m) < 3 {
		return 0, 0
	}
	w, errW := strconv.ParseFloat(string(m[1]), 64)
	h, errH := strconv.ParseFloat(string(m[2]), 64)
	if errW == nil && errH == nil && w > 0 && h > 0 {
		return w, h
	}
	return 0, 0
}

func parsePDFOutlineXML(xmlData []byte, pageCount int) []object {
	dec := xml.NewDecoder(bytes.NewReader(xmlData))
	entries := []object{}
	inOutline := false
	level := -1
	for {
		tok, err := dec.Token()
		if err != nil {
			if err == io.EOF {
				break
			}
			break
		}
		switch t := tok.(type) {
		case xml.StartElement:
			if t.Name.Local == "outline" {
				inOutline = true
				level++
			} else if inOutline && t.Name.Local == "item" {
				pageNum := 0
				for _, attr := range t.Attr {
					if attr.Name.Local == "page" {
						if n, err := strconv.Atoi(attr.Value); err == nil {
							pageNum = n - 1
						}
					}
				}
				var text string
				if err := dec.DecodeElement(&text, &t); err == nil {
					title := strings.Join(strings.Fields(text), " ")
					if title != "" && pageNum >= 0 && (pageCount == 0 || pageNum < pageCount) {
						entries = append(entries, object{
							"title":       title,
							"level":       level,
							"spine_index": pageNum,
						})
					}
				}
			}
		case xml.EndElement:
			if t.Name.Local == "outline" {
				level--
				if level < 0 {
					inOutline = false
				}
			}
		}
	}
	return entries
}

func (s *server) bookPDFOutline(w http.ResponseWriter, r *http.Request, u user) error {
	_, sha, pdfPath, _, err := s.resolvePDFDocument(r, u)
	if err != nil {
		return err
	}
	input, release, err := s.openPDFSource(r, pdfPath, sha)
	if err != nil {
		return err
	}
	defer release()
	infoOut, err := runPDFTool(r.Context(), input, "pdfinfo", pdfInput)
	if err != nil {
		return failure(http.StatusUnprocessableEntity, "ebook_invalid")
	}
	pages := parsePDFPageCount(infoOut)
	if pages < 1 || pages > 5000 {
		return failure(http.StatusUnprocessableEntity, "ebook_invalid")
	}
	entries := []object{}
	if xmlOut, err := runPDFTool(r.Context(), input, "pdftohtml", "-xml", "-i", "-noframes", "-stdout", "-l", "1", pdfInput); err == nil {
		entries = parsePDFOutlineXML(xmlOut, pages)
	}
	w.Header().Set("Cache-Control", "private, no-store")
	writeJSON(w, http.StatusOK, entries)
	return nil
}

func (s *server) readPDFTextCache(sha string) []string {
	var pages []string
	raw, err := s.media.ReadFile(filepath.Join("cache", "pdf-text", sha+".json"))
	if err != nil || json.Unmarshal(raw, &pages) != nil {
		return nil
	}
	return pages
}

func extractPDFText(ctx context.Context, input *os.File) ([]string, error) {
	out, err := runPDFTool(ctx, input, "pdftotext", "-q", pdfInput, "-")
	if err != nil {
		return nil, err
	}
	pages := strings.Split(string(out), "\f")
	if pages[len(pages)-1] == "" {
		pages = pages[:len(pages)-1]
	}
	return pages, nil
}

func (s *server) cachedPDFText(ctx context.Context, sha string, input *os.File) ([]string, error) {
	if pages := s.readPDFTextCache(sha); pages != nil {
		return pages, nil
	}
	pages, err := extractPDFText(ctx, input)
	if err != nil {
		return nil, err
	}
	cachePath := filepath.Join(s.media.Name(), "cache", "pdf-text", sha+".json")
	if err := os.MkdirAll(filepath.Dir(cachePath), 0o700); err == nil {
		if encoded, err := json.Marshal(pages); err == nil {
			tmp := cachePath + ".tmp"
			if os.WriteFile(tmp, encoded, 0o600) == nil {
				_ = os.Rename(tmp, cachePath)
			}
		}
	}
	return pages, nil
}

type pdfBBoxWord struct {
	text string
	xMin float64
	yMin float64
	xMax float64
	yMax float64
}

func parsePDFBBoxWords(xmlData []byte) (pageW, pageH float64, words []pdfBBoxWord) {
	dec := xml.NewDecoder(bytes.NewReader(xmlData))
	for {
		tok, err := dec.Token()
		if err != nil {
			break
		}
		se, ok := tok.(xml.StartElement)
		if !ok {
			continue
		}
		switch se.Name.Local {
		case "page":
			for _, a := range se.Attr {
				if a.Name.Local == "width" {
					pageW, _ = strconv.ParseFloat(a.Value, 64)
				} else if a.Name.Local == "height" {
					pageH, _ = strconv.ParseFloat(a.Value, 64)
				}
			}
		case "word":
			var w pdfBBoxWord
			for _, a := range se.Attr {
				switch a.Name.Local {
				case "xMin":
					w.xMin, _ = strconv.ParseFloat(a.Value, 64)
				case "yMin":
					w.yMin, _ = strconv.ParseFloat(a.Value, 64)
				case "xMax":
					w.xMax, _ = strconv.ParseFloat(a.Value, 64)
				case "yMax":
					w.yMax, _ = strconv.ParseFloat(a.Value, 64)
				}
			}
			var txt string
			if dec.DecodeElement(&txt, &se) == nil && strings.TrimSpace(txt) != "" {
				w.text = txt
				words = append(words, w)
			}
		}
	}
	return pageW, pageH, words
}

func parsePDFBBoxLines(xmlData []byte) [][4]float64 {
	dec := xml.NewDecoder(bytes.NewReader(xmlData))
	var pageW, pageH float64
	bounds := [][4]float64{}
	for {
		tok, err := dec.Token()
		if err != nil {
			break
		}
		se, ok := tok.(xml.StartElement)
		if !ok {
			continue
		}
		switch se.Name.Local {
		case "page":
			for _, a := range se.Attr {
				if a.Name.Local == "width" {
					pageW, _ = strconv.ParseFloat(a.Value, 64)
				} else if a.Name.Local == "height" {
					pageH, _ = strconv.ParseFloat(a.Value, 64)
				}
			}
		case "line":
			if pageW <= 0 || pageH <= 0 || len(bounds) >= 4096 {
				continue
			}
			var xMin, yMin, xMax, yMax float64
			for _, a := range se.Attr {
				switch a.Name.Local {
				case "xMin":
					xMin, _ = strconv.ParseFloat(a.Value, 64)
				case "yMin":
					yMin, _ = strconv.ParseFloat(a.Value, 64)
				case "xMax":
					xMax, _ = strconv.ParseFloat(a.Value, 64)
				case "yMax":
					yMax, _ = strconv.ParseFloat(a.Value, 64)
				}
			}
			x0, x1 := xMin/pageW, xMax/pageW
			y0, y1 := yMin/pageH, yMax/pageH
			if !(0 <= x0 && x0 < x1 && x1 <= 1 && 0 <= y0 && y0 < y1 && y1 <= 1) {
				continue
			}
			if len(bounds) > 0 {
				prev := bounds[len(bounds)-1]
				overlap := math.Min(prev[3], y1) - math.Max(prev[1], y0)
				gap := math.Max(prev[0]-x1, x0-prev[2]) * pageW
				minH := math.Min(y1-y0, prev[3]-prev[1])
				if overlap >= 0.5*minH && gap < 0.8*(prev[3]-prev[1])*pageH {
					bounds[len(bounds)-1] = [4]float64{
						math.Min(prev[0], x0),
						math.Min(prev[1], y0),
						math.Max(prev[2], x1),
						math.Max(prev[3], y1),
					}
					continue
				}
			}
			bounds = append(bounds, [4]float64{x0, y0, x1, y1})
		}
	}
	return bounds
}

func round5(v float64) float64 {
	return math.Round(v*100000) / 100000
}

func (s *server) bookPDFSearch(w http.ResponseWriter, r *http.Request, u user) error {
	rawQ := r.URL.Query().Get("q")
	if len([]rune(rawQ)) < 1 || len([]rune(rawQ)) > 200 {
		return failure(http.StatusUnprocessableEntity, "invalid_query")
	}
	term := strings.TrimSpace(rawQ)
	semantic, available, err := s.bookSearchVectors(r, u, "", "pdf", term)
	if err != nil {
		return err
	}
	_, sha, pdfPath, _, err := s.resolvePDFDocument(r, u)
	if err != nil {
		return err
	}
	if term == "" {
		w.Header().Set("Cache-Control", "private, no-store")
		writeJSON(w, http.StatusOK, object{"items": []object{}, "semantic_available": false})
		return nil
	}
	input, release, err := s.openPDFSource(r, pdfPath, sha)
	if err != nil {
		return err
	}
	defer release()
	pages, err := s.cachedPDFText(r.Context(), sha, input)
	if err != nil {
		return failure(http.StatusUnprocessableEntity, "ebook_invalid")
	}
	needle := strings.ToLower(term)
	matching := []int{}
	for i, text := range pages {
		if text != "" && strings.Contains(strings.ToLower(text), needle) {
			matching = append(matching, i)
			if len(matching) >= 50 {
				break
			}
		}
	}
	items := []object{}
	for _, pageIdx := range matching {
		if len(items) >= 100 {
			break
		}
		pStr := strconv.Itoa(pageIdx + 1)
		bboxOut, err := runPDFTool(r.Context(), input, "pdftotext", "-q", "-bbox", "-f", pStr, "-l", pStr, pdfInput, "-")
		if err == nil {
			pageW, pageH, words := parsePDFBBoxWords(bboxOut)
			if pageW > 0 && pageH > 0 && len(words) > 0 {
				var joined strings.Builder
				offsets := make([]int, len(words))
				ends := make([]int, len(words))
				for i, wd := range words {
					if i > 0 {
						joined.WriteByte(' ')
					}
					offsets[i] = joined.Len()
					joined.WriteString(wd.text)
					ends[i] = joined.Len()
				}
				full := joined.String()
				lowerFull := strings.ToLower(full)
				searchFrom := 0
				pageHits := 0
				for len(items) < 100 {
					idx := strings.Index(lowerFull[searchFrom:], needle)
					if idx < 0 {
						break
					}
					startByte := searchFrom + idx
					endByte := startByte + len(needle)
					rects := [][4]float64{}
					for i, wd := range words {
						if ends[i] > startByte && offsets[i] < endByte {
							x0, y0 := wd.xMin/pageW, wd.yMin/pageH
							x1, y1 := wd.xMax/pageW, wd.yMax/pageH
							if 0 <= x0 && x0 < x1 && x1 <= 1 && 0 <= y0 && y0 < y1 && y1 <= 1 {
								rects = append(rects, [4]float64{round5(x0), round5(y0), round5(x1), round5(y1)})
								if len(rects) >= 32 {
									break
								}
							}
						}
					}
					ctxStart := startByte - 35
					if ctxStart < 0 {
						ctxStart = 0
					}
					for ctxStart > 0 && ctxStart < len(full) && (full[ctxStart]&0xC0) == 0x80 {
						ctxStart--
					}
					ctxEnd := endByte + 55
					if ctxEnd > len(full) {
						ctxEnd = len(full)
					}
					for ctxEnd < len(full) && (full[ctxEnd]&0xC0) == 0x80 {
						ctxEnd++
					}
					excerpt := strings.Join(strings.Fields(full[ctxStart:ctxEnd]), " ")
					items = append(items, object{
						"match_kind": "exact",
						"page":       pageIdx,
						"excerpt":    excerpt,
						"rects":      rects,
					})
					pageHits++
					searchFrom = startByte + len(needle)
					if searchFrom >= len(lowerFull) {
						break
					}
				}
				if pageHits > 0 {
					continue
				}
			}
		}
		// Fallback to cached page text excerpt when bbox parsing yields no word hits.
		text := pages[pageIdx]
		pos := strings.Index(strings.ToLower(text), needle)
		if pos >= 0 {
			cs := pos - 35
			if cs < 0 {
				cs = 0
			}
			for cs > 0 && (text[cs]&0xC0) == 0x80 {
				cs--
			}
			ce := pos + len(needle) + 55
			if ce > len(text) {
				ce = len(text)
			}
			for ce < len(text) && (text[ce]&0xC0) == 0x80 {
				ce++
			}
			items = append(items, object{
				"match_kind": "exact",
				"page":       pageIdx,
				"excerpt":    strings.Join(strings.Fields(text[cs:ce]), " "),
				"rects":      [][4]float64{},
			})
		}
	}
	items = fuseBookMatches(items, semantic, func(hit object) string { return fmt.Sprint(hit["page"]) })
	w.Header().Set("Cache-Control", "private, no-store")
	writeJSON(w, http.StatusOK, object{"items": items[:min(len(items), 100)], "semantic_available": available})
	return nil
}

func (s *server) bookPDFLines(w http.ResponseWriter, r *http.Request, u user) error {
	_, sha, pdfPath, page, err := s.resolvePDFDocument(r, u)
	if err != nil {
		return err
	}
	pStr := strconv.Itoa(page + 1)
	input, release, err := s.openPDFSource(r, pdfPath, sha)
	if err != nil {
		return err
	}
	defer release()
	out, err := runPDFTool(r.Context(), input, "pdftotext", "-q", "-bbox-layout", "-f", pStr, "-l", pStr, pdfInput, "-")
	if err != nil {
		return failure(http.StatusUnprocessableEntity, "ebook_invalid")
	}
	// Never return extracted text; return normalized bounding boxes matching Python pdf_render.py:text_lines.
	bounds := parsePDFBBoxLines(out)
	w.Header().Set("Cache-Control", "private, no-store")
	writeJSON(w, http.StatusOK, bounds)
	return nil
}

func (s *server) renderAndServePDFPage(w http.ResponseWriter, r *http.Request, u user, format string, maxEdge int) error {
	_, sha, pdfPath, page, err := s.resolvePDFDocument(r, u)
	if err != nil {
		return err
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
	input, release, err := s.openPDFSource(r, pdfPath, sha)
	if err != nil {
		return err
	}
	defer release()
	tmpPrefix := filepath.Join(cacheDir, fmt.Sprintf(".tmp_%d_%d_%d", page, maxEdge, time.Now().UnixNano()))
	args := append(buildPDFPageRenderArgs(pdfInput, page+1, format, maxEdge), tmpPrefix)
	if _, err := runPDFTool(r.Context(), input, "pdftoppm", args...); err != nil {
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
	_, sha, pdfPath, page, err := s.resolvePDFDocument(r, u)
	if err != nil {
		return err
	}
	q := r.URL.Query()
	parseFrac := func(name string) (float64, bool) {
		v, err := strconv.ParseFloat(q.Get(name), 64)
		if err != nil || math.IsNaN(v) || math.IsInf(v, 0) || v < 0 || v > 1 {
			return 0, false
		}
		return v, true
	}
	edge, err := strconv.Atoi(q.Get("edge"))
	if err != nil || edge < 1 || edge > 24576 {
		return failure(http.StatusUnprocessableEntity, "invalid_detail_region")
	}
	left, okL := parseFrac("left")
	top, okT := parseFrac("top")
	right, okR := parseFrac("right")
	bottom, okB := parseFrac("bottom")
	if !okL || !okT || !okR || !okB || right <= left || bottom <= top {
		return failure(http.StatusUnprocessableEntity, "invalid_detail_region")
	}

	pStr := strconv.Itoa(page + 1)
	input, release, err := s.openPDFSource(r, pdfPath, sha)
	if err != nil {
		return err
	}
	defer release()
	infoOut, err := runPDFTool(r.Context(), input, "pdfinfo", "-f", pStr, "-l", pStr, pdfInput)
	if err != nil {
		return failure(http.StatusUnprocessableEntity, "ebook_invalid")
	}
	pageW, pageH := parsePDFPageSize(infoOut)
	if pageW <= 0 || pageH <= 0 {
		return failure(http.StatusUnprocessableEntity, "ebook_invalid")
	}
	scale := float64(edge) / math.Max(pageW, pageH)
	fullW := pageW * scale
	fullH := pageH * scale
	cropX := int(math.Floor(left * fullW))
	cropY := int(math.Floor(top * fullH))
	cropW := int(math.Round((right - left) * fullW))
	cropH := int(math.Round((bottom - top) * fullH))
	if cropW <= 0 || cropH <= 0 || cropW > 4096 || cropH > 4096 || int64(cropW)*int64(cropH) > 12000000 {
		return failure(http.StatusUnprocessableEntity, "ebook_invalid")
	}
	dpi := scale * 72.0
	cacheDir := s.pdfCacheDir(sha)
	if err := os.MkdirAll(cacheDir, 0o700); err != nil {
		return err
	}
	tmpPrefix := filepath.Join(cacheDir, fmt.Sprintf(".detail_%d_%d", page, time.Now().UnixNano()))
	args := []string{
		"-png",
		"-singlefile",
		"-f", pStr,
		"-l", pStr,
		"-r", strconv.FormatFloat(dpi, 'f', 2, 64),
		"-x", strconv.Itoa(cropX),
		"-y", strconv.Itoa(cropY),
		"-W", strconv.Itoa(cropW),
		"-H", strconv.Itoa(cropH),
		pdfInput,
		tmpPrefix,
	}
	if _, err := runPDFTool(r.Context(), input, "pdftoppm", args...); err != nil {
		_ = os.Remove(tmpPrefix + ".png")
		return failure(http.StatusUnprocessableEntity, "ebook_invalid")
	}
	renderedPath := tmpPrefix + ".png"
	defer os.Remove(renderedPath)
	data, err := os.ReadFile(renderedPath)
	if err != nil {
		return failure(http.StatusUnprocessableEntity, "ebook_invalid")
	}
	w.Header().Set("Content-Type", "image/png")
	w.Header().Set("Cache-Control", "private, no-store")
	w.WriteHeader(http.StatusOK)
	_, _ = w.Write(data)
	return nil
}

func (s *server) bookPDFGetInk(w http.ResponseWriter, r *http.Request, u user) error {
	bookID, sha, _, page, err := s.resolvePDFDocument(r, u)
	if err != nil {
		return err
	}
	includeGeometry := strings.EqualFold(r.URL.Query().Get("include_geometry"), "true") || r.URL.Query().Get("include_geometry") == "1"
	var strokesRaw []byte
	var version int
	var format string
	err = s.db.QueryRow(r.Context(), `SELECT strokes_json, version, format FROM book_pdf_ink
		WHERE book_id=$1 AND user_id=$2 AND sha256=$3 AND page=$4`,
		bookID, u.ID, sha, page).Scan(&strokesRaw, &version, &format)
	if errors.Is(err, pgx.ErrNoRows) {
		writeJSON(w, http.StatusOK, object{"format": "google_ink_v1", "strokes": []any{}, "version": 0})
		return nil
	}
	if err != nil {
		return err
	}
	if format == "" {
		format = "google_ink_v1"
	}
	var strokesOut any = json.RawMessage(strokesRaw)
	if includeGeometry && len(strokesRaw) > 0 {
		var rawList []map[string]any
		if json.Unmarshal(strokesRaw, &rawList) == nil && len(rawList) > 0 {
			for i, st := range rawList {
				if inputsB64, ok := st["inputs"].(string); ok && inputsB64 != "" {
					if decoded, err := decodeInkInputBatch(inputsB64); err == nil {
						pts := make([][2]float64, len(decoded))
						prs := make([]float64, len(decoded))
						for j, d := range decoded {
							pts[j] = [2]float64{d[0], d[1]}
							prs[j] = d[2]
						}
						st["points"] = pts
						st["pressures"] = prs
						rawList[i] = st
					}
				}
			}
			strokesOut = rawList
		}
	}
	writeJSON(w, http.StatusOK, object{"format": format, "strokes": strokesOut, "version": version})
	return nil
}

type pdfInkStroke struct {
	Tool    string       `json:"tool"`
	Family  string       `json:"family,omitempty"`
	Color   *int         `json:"color,omitempty"`
	Size    *float64     `json:"size,omitempty"`
	Epsilon *float64     `json:"epsilon,omitempty"`
	Opacity *float64     `json:"opacity,omitempty"`
	Inputs  string       `json:"inputs,omitempty"`
	Points  [][2]float64 `json:"points,omitempty"`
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
		if st.Inputs != "" || st.Family != "" || st.Color != nil || st.Size != nil {
			// Google Ink v1 stroke contract
			switch st.Family {
			case "pressure_pen", "marker", "highlighter", "dashed_line":
			default:
				return failure(http.StatusUnprocessableEntity, "invalid_stroke_family")
			}
			if st.Color == nil || *st.Color < 0 || *st.Color > 0xFFFFFF {
				return failure(http.StatusUnprocessableEntity, "invalid_stroke_color")
			}
			if st.Size == nil || *st.Size < 0.5 || *st.Size > 40 {
				return failure(http.StatusUnprocessableEntity, "invalid_stroke_size")
			}
			if st.Epsilon != nil && (*st.Epsilon < 0.001 || *st.Epsilon > 2.0) {
				return failure(http.StatusUnprocessableEntity, "invalid_stroke_epsilon")
			}
			if st.Opacity != nil && (*st.Opacity < 0 || *st.Opacity > 1) {
				return failure(http.StatusUnprocessableEntity, "invalid_stroke_opacity")
			}
			decoded, err := decodeInkInputBatch(st.Inputs)
			if err != nil {
				return failure(http.StatusUnprocessableEntity, "invalid_stroke_inputs")
			}
			totalPoints += len(decoded)
			if totalPoints > maxPDFInkPoints {
				return failure(http.StatusUnprocessableEntity, "too_many_points")
			}
			continue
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
	bookID, sha, _, page, err := s.resolvePDFDocument(r, u)
	if err != nil {
		return err
	}
	var body struct {
		Version int            `json:"version"`
		Format  string         `json:"format"`
		Strokes []pdfInkStroke `json:"strokes"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	if body.Version < 0 {
		return failure(http.StatusUnprocessableEntity, "invalid_ink_version")
	}
	if body.Format == "" {
		body.Format = "google_ink_v1"
	}
	if body.Format != "google_ink_v1" {
		return failure(http.StatusUnprocessableEntity, "invalid_ink_format")
	}
	if body.Strokes == nil {
		body.Strokes = []pdfInkStroke{}
	}
	if err := validatePDFInkStrokes(body.Strokes); err != nil {
		return err
	}
	for i := range body.Strokes {
		if body.Strokes[i].Inputs != "" {
			if body.Strokes[i].Epsilon == nil {
				eps := 0.05
				body.Strokes[i].Epsilon = &eps
			}
			if body.Strokes[i].Opacity == nil {
				op := 1.0
				body.Strokes[i].Opacity = &op
			}
		}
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
	_, err = tx.Exec(ctx, `INSERT INTO book_pdf_ink(book_id, user_id, sha256, page, strokes_json, version, format)
		VALUES($1,$2,$3,$4,$5,$6,$7)
		ON CONFLICT(book_id, user_id, sha256, page) DO UPDATE SET
		strokes_json=EXCLUDED.strokes_json, version=EXCLUDED.version, format=EXCLUDED.format`,
		bookID, u.ID, sha, page, strokesBytes, newVer, body.Format)
	if err != nil {
		return err
	}
	if len(body.Strokes) == 0 {
		if _, err := tx.Exec(ctx, `DELETE FROM book_pdf_ink_notes
			WHERE book_id=$1 AND user_id=$2 AND sha256=$3 AND page=$4`,
			bookID, u.ID, sha, page); err != nil {
			return err
		}
	}
	if err := tx.Commit(ctx); err != nil {
		return err
	}
	writeJSON(w, http.StatusOK, object{"version": newVer})
	return nil
}
