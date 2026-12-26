package main

import (
	"context"
	"math"
	"net/http"
	"os"
	"regexp"
	"strconv"
	"strings"
)

type pdfSelection struct {
	Left   float64 `json:"left"`
	Top    float64 `json:"top"`
	Right  float64 `json:"right"`
	Bottom float64 `json:"bottom"`
	Image  bool    `json:"image"`
}

func (s *pdfSelection) UnmarshalJSON(data []byte) error {
	v := struct {
		Left, Top, Right, Bottom *float64
		Image                    *bool
	}{}
	if decodeScopedArgs(data, &v) != nil || v.Left == nil || v.Top == nil || v.Right == nil || v.Bottom == nil || v.Image == nil {
		return failure(422, "reader_invalid_position")
	}
	*s = pdfSelection{*v.Left, *v.Top, *v.Right, *v.Bottom, *v.Image}
	if s.Left < 0 || s.Top < 0 || s.Right > 1 || s.Bottom > 1 || s.Left >= s.Right || s.Top >= s.Bottom {
		return failure(422, "reader_invalid_position")
	}
	return nil
}

var pageQuarterTurn = regexp.MustCompile(`(?m)^Page(?:\s+\d+)?\s+rot:\s+(90|270)\s*$`)

// Poppler takes pixel coordinates on the displayed (rotated) page. Use the same
// rectangle for the preview and the model, without rendering the rest of the book.
func (s pdfSelection) extract(ctx context.Context, input *os.File, page int) ([]byte, error) {
	n := strconv.Itoa(page + 1)
	pages := []string{"-f", n, "-l", n}
	info, err := runPDFTool(ctx, input, "pdfinfo", "-f", n, "-l", n, pdfInput)
	if err != nil {
		return nil, failure(422, "ebook_invalid")
	}
	w, h := parsePDFPageSize(info)
	if w <= 0 || h <= 0 {
		return nil, failure(422, "ebook_invalid")
	}
	if pageQuarterTurn.Match(info) {
		w, h = h, w
	}
	scale := 2.0
	if s.Image {
		scale = min(2048/math.Max(w*(s.Right-s.Left), h*(s.Bottom-s.Top)), 24576/math.Max(w, h), 6)
	}
	x, y := int(math.Floor(s.Left*w*scale)), int(math.Floor(s.Top*h*scale))
	width, height := max(1, int(math.Round((s.Right-s.Left)*w*scale))), max(1, int(math.Round((s.Bottom-s.Top)*h*scale)))
	args := append(pages, "-r", strconv.FormatFloat(scale*72, 'f', 6, 64), "-x", strconv.Itoa(x), "-y", strconv.Itoa(y), "-W", strconv.Itoa(width), "-H", strconv.Itoa(height))
	var out []byte
	if s.Image {
		out, err = runPDFTool(ctx, input, "pdftoppm", append(args, "-jpeg", "-singlefile", "-hide-annotations", pdfInput)...)
		if err != nil || !validMusicCover(out) {
			return nil, failure(422, "ebook_invalid")
		}
		return out, nil
	}
	out, err = runPDFTool(ctx, input, "pdftotext", append(args, "-layout", "-nopgbrk", pdfInput, "-")...)
	if err != nil {
		return nil, failure(422, "ebook_invalid")
	}
	text := []rune(strings.TrimSpace(string(out)))
	return []byte(string(text[:min(len(text), 8001)])), nil
}

func (s *server) bookPDFExcerpt(w http.ResponseWriter, r *http.Request, u user) error {
	_, sha, path, page, err := s.resolvePDFDocument(r, u)
	if err != nil {
		return err
	}
	var area pdfSelection
	if err := readJSON(w, r, &area); err != nil {
		return err
	}
	input, closeInput, err := s.openPDFSource(r, path, sha)
	if err != nil {
		return err
	}
	defer closeInput()
	content, err := area.extract(r.Context(), input, page)
	if err != nil {
		return err
	}
	if area.Image {
		w.Header().Set("Content-Type", "image/jpeg")
	} else {
		w.Header().Set("Content-Type", "text/plain; charset=utf-8")
	}
	w.Header().Set("X-Content-Type-Options", "nosniff")
	_, err = w.Write(content)
	return err
}
