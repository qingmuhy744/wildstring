package main

import (
	"crypto/sha256"
	"encoding/binary"
	"encoding/hex"
	"errors"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"unicode/utf16"

	"github.com/jackc/pgx/v5"
	"golang.org/x/text/encoding/charmap"
)

const maxReaderFontBytes = 30 << 20

var readerFontID = regexp.MustCompile(`^[a-f0-9]{32}$`)

func (s *server) registerReaderFonts(mux *http.ServeMux) {
	mux.HandleFunc("GET /api/v1/reader-fonts", s.protected(s.readerFonts))
	mux.HandleFunc("POST /api/v1/reader-fonts", s.protected(s.uploadReaderFont))
	mux.HandleFunc("DELETE /api/v1/reader-fonts/{font}", s.protected(s.deleteReaderFont))
	mux.HandleFunc("GET /api/v1/reader-fonts/{font}/file", s.protected(s.readerFontFile))
}

func canManageReaderFonts(u user) bool {
	return u.Profile == "owner" || u.Profile == "librarian"
}

func (s *server) readerFontDir() string {
	return filepath.Join(s.media.Name(), "reader_fonts")
}

func cleanFontName(text string) string {
	parts := strings.FieldsFunc(text, func(r rune) bool { return r < 32 || r == 127 })
	name, _ := truncateReviewText(strings.Join(strings.Fields(strings.Join(parts, " ")), " "), 80)
	return name
}

// Prefer typographic family, family, then full name. Within a name type,
// prioritize Chinese and English Windows records, Unicode and Mac Roman.
func readerFontFamily(table []byte) string {
	read := func(raw []byte) int { return int(binary.BigEndian.Uint16(raw)) }
	if len(table) < 6 {
		return ""
	}
	count, base := read(table[2:]), read(table[4:])
	if base > len(table) || 6+12*count > len(table) {
		return ""
	}
	best, score := "", 0
	for i := 0; i < count; i++ {
		record := table[6+i*12:]
		platform, encoding, lang := read(record), read(record[2:]), read(record[4:])
		rank := map[int]int{16: 300, 1: 200, 4: 100}[read(record[6:])]
		begin := base + read(record[10:])
		end := begin + read(record[8:])
		if rank == 0 || end > len(table) {
			continue
		}
		switch {
		case platform == 3 && (encoding == 1 || encoding == 10):
			switch lang {
			case 0x0804:
				rank += 9
			case 0x0409:
				rank += 8
			default:
				rank += 6
			}
		case platform == 0:
			rank += 4
		case platform == 1 && encoding == 0:
			rank += 2
		default:
			continue
		}
		if rank <= score {
			continue
		}
		raw := table[begin:end]
		var text string
		if platform == 1 {
			text, _ = charmap.Macintosh.NewDecoder().String(string(raw))
		} else {
			words := make([]uint16, len(raw)/2)
			for j := range words {
				words[j] = binary.BigEndian.Uint16(raw[j*2:])
			}
			text = string(utf16.Decode(words))
		}
		if name := cleanFontName(text); name != "" {
			best, score = name, rank
		}
	}
	return best
}

func inspectReaderFont(data []byte) (string, string, error) {
	invalid := failure(422, "invalid_font_file")
	if len(data) < 12 {
		return "", "", invalid
	}
	var format string
	switch string(data[:4]) {
	case "\x00\x01\x00\x00", "true":
		format = "ttf"
	case "OTTO":
		format = "otf"
	default:
		return "", "", invalid
	}
	n := int(binary.BigEndian.Uint16(data[4:]))
	if n < 1 || n > 64 || 12+n*16 > len(data) {
		return "", "", invalid
	}
	var name []byte
	head := false
	for i := 0; i < n; i++ {
		entry := data[12+16*i:]
		start := int64(binary.BigEndian.Uint32(entry[8:]))
		end := start + int64(binary.BigEndian.Uint32(entry[12:]))
		if end > int64(len(data)) {
			return "", "", invalid
		}
		switch string(entry[:4]) {
		case "name":
			name = data[start:end]
		case "head":
			head = true
		}
	}
	if !head || name == nil {
		return "", "", invalid
	}
	return format, readerFontFamily(name), nil
}

func (s *server) readerFonts(w http.ResponseWriter, r *http.Request, u user) error {
	rows, err := s.db.Query(r.Context(), `SELECT to_jsonb(f)-'uploaded_by' FROM reader_fonts f ORDER BY created_at DESC,id DESC`)
	if err != nil {
		return err
	}
	items, err := collectJSON(rows)
	if err != nil {
		return err
	}
	writeJSON(w, 200, object{"items": items, "can_manage": canManageReaderFonts(u)})
	return nil
}

func (s *server) uploadReaderFont(w http.ResponseWriter, r *http.Request, u user) error {
	if !canManageReaderFonts(u) {
		return failure(403, "permission_denied")
	}
	r.Body = http.MaxBytesReader(w, r.Body, maxReaderFontBytes+(1<<20))
	if err := r.ParseMultipartForm(1 << 20); err != nil {
		var sizeErr *http.MaxBytesError
		if errors.As(err, &sizeErr) {
			return failure(422, "font_too_large")
		}
		return failure(422, "invalid_font_file")
	}
	defer r.MultipartForm.RemoveAll()
	file, header, err := r.FormFile("file")
	if err != nil {
		return failure(422, "invalid_font_file")
	}
	defer file.Close()
	if header.Size > maxReaderFontBytes {
		return failure(422, "font_too_large")
	}
	data, err := io.ReadAll(file)
	if err != nil {
		return err
	}
	format, family, err := inspectReaderFont(data)
	if err != nil {
		return err
	}
	name := cleanFontName(r.PostFormValue("name"))
	if name == "" {
		name = family
	}
	if name == "" {
		name = cleanFontName(strings.TrimSuffix(header.Filename, filepath.Ext(header.Filename)))
	}
	if name == "" {
		name = "Custom Font"
	}
	id, err := agentID()
	if err != nil {
		return err
	}
	filename := id + "." + format
	dir := s.readerFontDir()
	if err = os.MkdirAll(dir, 0700); err != nil {
		return err
	}
	path := filepath.Join(dir, filename)
	out, err := os.OpenFile(path, os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0600)
	if err != nil {
		return err
	}
	// The file becomes visible to readers only after its database row commits.
	if _, err = out.Write(data); err == nil {
		err = out.Sync()
	}
	if err = errors.Join(err, out.Close()); err != nil {
		_ = os.Remove(path)
		return err
	}
	digest := sha256.Sum256(data)
	var result object
	err = s.db.QueryRow(r.Context(), `INSERT INTO reader_fonts AS f (id,name,family,format,filename,sha256,file_size,uploaded_by,created_at)
 VALUES($1,$2,$3,$4,$5,$6,$7,$8,extract(epoch from now())) ON CONFLICT(sha256) DO NOTHING
 RETURNING to_jsonb(f)-'uploaded_by'`, id, name, family, format, filename, hex.EncodeToString(digest[:]), len(data), u.ID).Scan(&result)
	if err != nil {
		_ = os.Remove(path)
		if errors.Is(err, pgx.ErrNoRows) {
			return failure(409, "font_already_exists")
		}
		return err
	}
	writeJSON(w, 201, result)
	return nil
}

func (s *server) deleteReaderFont(w http.ResponseWriter, r *http.Request, u user) error {
	if !canManageReaderFonts(u) {
		return failure(403, "permission_denied")
	}
	id := r.PathValue("font")
	if !readerFontID.MatchString(id) {
		return failure(404, "font_not_found")
	}
	var name string
	err := s.db.QueryRow(r.Context(), `DELETE FROM reader_fonts WHERE id=$1 AND filename=id||'.'||format RETURNING filename`, id).Scan(&name)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(404, "font_not_found")
	}
	if err != nil {
		return err
	}
	if err = os.Remove(filepath.Join(s.readerFontDir(), name)); err != nil && !errors.Is(err, os.ErrNotExist) {
		return err
	}
	writeJSON(w, 200, object{"ok": true})
	return nil
}

func (s *server) readerFontFile(w http.ResponseWriter, r *http.Request, u user) error {
	id := r.PathValue("font")
	if !readerFontID.MatchString(id) {
		return failure(404, "font_not_found")
	}
	var name, format, digest string
	err := s.db.QueryRow(r.Context(), `SELECT filename,format,sha256 FROM reader_fonts WHERE id=$1 AND filename=id||'.'||format`, id).Scan(&name, &format, &digest)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(404, "font_not_found")
	}
	if err != nil {
		return err
	}
	file, err := os.OpenInRoot(s.readerFontDir(), name)
	if err != nil {
		return failure(404, "font_not_found")
	}
	defer file.Close()
	info, err := file.Stat()
	if err != nil || !info.Mode().IsRegular() {
		return failure(404, "font_not_found")
	}
	w.Header().Set("ETag", `"`+digest+`"`)
	w.Header().Set("Cache-Control", "private, max-age=31536000, immutable")
	w.Header().Set("Content-Type", "font/"+format)
	http.ServeContent(w, r, name, info.ModTime(), file)
	return nil
}
