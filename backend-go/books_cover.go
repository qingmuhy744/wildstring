package main

import (
	"bytes"
	"crypto/sha256"
	"encoding/binary"
	"encoding/hex"
	"errors"
	"fmt"
	"image"
	"image/color"
	"image/jpeg"
	"io"
	"io/fs"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"unicode/utf8"

	"github.com/jackc/pgx/v5"
	"golang.org/x/image/draw"
)

func (s *server) searchBookText(w http.ResponseWriter, r *http.Request, u user) error {
	query := r.URL.Query().Get("q")
	if query == "" || utf8.RuneCountInString(query) > 200 {
		return failure(422, "invalid_request")
	}
	semantic, available, err := s.bookSearchVectors(r, u, "", "text", query)
	if err != nil {
		return err
	}
	_, _, _, filename, chapters, _, err := s.bookRecord(r, u)
	if err != nil {
		return err
	}
	if filename == "" {
		return failure(404, "ebook_not_found")
	}
	needle := strings.ToLower(query)
	items := []object{}
search:
	for spine, chapter := range chapters {
		for _, block := range chapter.Blocks {
			lower := strings.ToLower(block.Text)
			offset := 0
			for offset <= len(lower) {
				match := strings.Index(lower[offset:], needle)
				if match < 0 {
					break
				}
				position := offset + match
				runeStart := utf8.RuneCountInString(lower[:position])
				runeLength := utf8.RuneCountInString(lower[position : position+len(needle)])
				textRunes := []rune(block.Text)
				start := max(0, runeStart-35)
				end := min(len(textRunes), runeStart+runeLength+55)
				items = append(items, object{"spine_index": spine, "block_index": block.BlockIndex, "char_offset": runeStart, "excerpt": string(textRunes[start:end]), "match_kind": "exact"})
				if len(items) >= 50 {
					break search
				}
				offset = position + len(needle)
			}
		}
	}
	items = fuseBookMatches(items, semantic, func(hit object) string {
		return fmt.Sprint(hit["spine_index"], ":", hit["block_index"])
	})
	writeJSON(w, 200, object{"items": items[:min(len(items), 50)], "semantic_available": available})
	return nil
}
func (s *server) removeUnusedBookCover(r *http.Request, library, name string) {
	var exists bool
	if err := s.db.QueryRow(r.Context(), `SELECT EXISTS(SELECT 1 FROM books WHERE cover_path=$1)
 OR EXISTS(SELECT FROM go_agent_cover_drafts WHERE status='applied' AND revert_values#>>'{targets,0,cover_path}'=$1)`, name).Scan(&exists); err == nil && !exists {
		storage, closeStorage, e := s.bookStorageRoot(r.Context(), library)
		if e == nil {
			defer closeStorage()
			_ = storage.Remove(name)
		}
	}
}
func (s *server) bookCover(w http.ResponseWriter, r *http.Request, u user) error {
	var cover *string
	var library string
	err := s.db.QueryRow(r.Context(), `SELECT b.cover_path,b.library_id FROM books b
		JOIN book_libraries l ON l.id=b.library_id WHERE b.id=$3 AND `+visibleBook,
		u.ID, u.Profile, r.PathValue("book")).Scan(&cover, &library)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(404, "book_not_found")
	}
	if err != nil {
		return err
	}
	bearer := r.Header.Get("Authorization") != ""
	if bearer {
		if target := selectedLibrary(r); target != "" && target != library {
			return failure(404, "book_not_found")
		}
		if err := s.requireBookAccess(r, u, "edit"); err != nil {
			return err
		}
	}
	if cover == nil {
		return failure(404, "book_cover_not_found")
	}
	storage, closeStorage, err := s.bookStorageRoot(r.Context(), library)
	if err != nil {
		return err
	}
	defer closeStorage()
	f, err := storage.Open(*cover)
	if err != nil {
		return failure(404, "book_cover_not_found")
	}
	defer f.Close()
	info, err := f.Stat()
	if err != nil || !info.Mode().IsRegular() {
		return failure(404, "book_cover_not_found")
	}
	if bearer {
		imageBytes, err := s.coverThumbnail(r.Context(), f, coverFileKey(f.Name(), info, 320), 320)
		if err != nil {
			return err
		}
		w.Header().Set("Content-Type", "image/jpeg")
		_, err = w.Write(imageBytes)
		return err
	}
	setPrivateJPEGHeaders(w, `W/"`+coverFileKey(f.Name(), info, 0)+`"`, coverCacheControl)
	http.ServeContent(w, r, info.Name(), info.ModTime(), f)
	return nil
}
func importBookCover(root, storage *os.Root, library, group string, titles ...string) (string, error) {
	dir := group
	if strings.HasPrefix(group, "./") {
		dir = "."
	}
	entries, err := fs.ReadDir(root.FS(), dir)
	if err != nil {
		return "", err
	}
	bases := append([]string{"cover", "folder", "front", filepath.Base(filepath.Join(root.Name(), dir))}, titles...)
	for _, base := range bases {
		for _, entry := range entries {
			if !entry.Type().IsRegular() || strings.HasPrefix(entry.Name(), ".") {
				continue
			}
			ext := strings.ToLower(filepath.Ext(entry.Name()))
			if ext != ".jpg" && ext != ".jpeg" && ext != ".png" && ext != ".webp" {
				continue
			}
			if !strings.EqualFold(strings.TrimSuffix(entry.Name(), filepath.Ext(entry.Name())), base) {
				continue
			}
			file, err := root.Open(filepath.Join(dir, entry.Name()))
			if err != nil {
				continue
			}
			info, err := file.Stat()
			if err != nil || !info.Mode().IsRegular() || info.Size() > 64<<20 {
				file.Close()
				continue
			}
			normalized, err := normalizeBookImageReader(file, info.Size(), 80_000_000, false)
			file.Close()
			if err != nil {
				continue
			}
			return writeBookCover(storage, library, normalized)
		}
	}
	return "", nil
}
func writeBookCover(storage *os.Root, library string, normalized []byte) (string, error) {
	sum := sha256.Sum256(normalized)
	coverDir := "books/" + library + "/covers"
	if err := storage.MkdirAll(coverDir, 0700); err != nil {
		return "", err
	}
	name := coverDir + "/" + hex.EncodeToString(sum[:]) + ".jpg"
	out, err := storage.OpenFile(name, os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0600)
	if errors.Is(err, fs.ErrExist) {
		return name, nil
	}
	if err != nil {
		return "", err
	}
	_, writeErr := out.Write(normalized)
	closeErr := out.Close()
	if err = errors.Join(writeErr, closeErr); err != nil {
		_ = storage.Remove(name)
		return "", err
	}
	return name, nil
}

func bookImageOrientation(data io.ReaderAt) int {
	var header [4]byte
	if _, err := data.ReadAt(header[:2], 0); err != nil || header[0] != 0xff || header[1] != 0xd8 {
		return 1
	}
	for offset := int64(2); ; {
		if _, err := data.ReadAt(header[:], offset); err != nil || header[0] != 0xff {
			return 1
		}
		marker := header[1]
		length := int(binary.BigEndian.Uint16(header[2:]))
		if marker == 0xda || marker == 0xd9 || length < 2 {
			return 1
		}
		payload := offset + 4
		offset += int64(length) + 2
		if marker != 0xe1 || length < 16 {
			continue
		}
		// JPEG segment lengths are 16-bit. Only buffer the APP1 metadata.
		segment := make([]byte, length-2)
		if _, err := data.ReadAt(segment, payload); err != nil {
			return 1
		}
		if string(segment[:6]) != "Exif\x00\x00" {
			continue
		}
		tiff := segment[6:]
		var order binary.ByteOrder
		switch string(tiff[:2]) {
		case "II":
			order = binary.LittleEndian
		case "MM":
			order = binary.BigEndian
		default:
			return 1
		}
		if order.Uint16(tiff[2:4]) != 42 {
			return 1
		}
		start := int(order.Uint32(tiff[4:8]))
		if start < 0 || start+2 > len(tiff) {
			return 1
		}
		count := int(order.Uint16(tiff[start:]))
		start += 2
		for i := 0; i < count && start+12 <= len(tiff); i++ {
			entry := tiff[start : start+12]
			start += 12
			if order.Uint16(entry[:2]) == 0x0112 && order.Uint16(entry[2:4]) == 3 && order.Uint32(entry[4:8]) == 1 {
				value := int(order.Uint16(entry[8:10]))
				if value >= 1 && value <= 8 {
					return value
				}
				return 1
			}
		}
		return 1
	}
}
func normalizeBookImage(data []byte, maxPixels int64) ([]byte, error) {
	return normalizeBookImageReader(bytes.NewReader(data), int64(len(data)), maxPixels, false)
}

func normalizeBookImageReader(ra io.ReaderAt, size, maxPixels int64, allowGIF bool) ([]byte, error) {
	reader := io.NewSectionReader(ra, 0, size)
	cfg, kind, err := image.DecodeConfig(reader)
	if err != nil || cfg.Width < 1 || cfg.Height < 1 || int64(cfg.Width)*int64(cfg.Height) > maxPixels || (kind != "jpeg" && kind != "png" && kind != "webp" && !(allowGIF && kind == "gif")) {
		return nil, errors.New("invalid image")
	}
	src, _, err := image.Decode(io.NewSectionReader(ra, 0, size))
	if err != nil {
		return nil, err
	}
	bounds := src.Bounds()
	width, height := bounds.Dx(), bounds.Dy()
	orientation := bookImageOrientation(reader)
	if orientation != 1 {
		newWidth, newHeight := width, height
		if orientation >= 5 {
			newWidth, newHeight = height, width
		}
		rotated := image.NewRGBA(image.Rect(0, 0, newWidth, newHeight))
		for y := 0; y < height; y++ {
			for x := 0; x < width; x++ {
				dx, dy := x, y
				switch orientation {
				case 2:
					dx = width - 1 - x
				case 3:
					dx, dy = width-1-x, height-1-y
				case 4:
					dy = height - 1 - y
				case 5:
					dx, dy = y, x
				case 6:
					dx, dy = height-1-y, x
				case 7:
					dx, dy = height-1-y, width-1-x
				case 8:
					dx, dy = y, width-1-x
				}
				rotated.Set(dx, dy, src.At(bounds.Min.X+x, bounds.Min.Y+y))
			}
		}
		src = rotated
		bounds = rotated.Bounds()
		width, height = newWidth, newHeight
	}
	if max(width, height) > 1600 {
		longest := max(width, height)
		width, height = max(1, width*1600/longest), max(1, height*1600/longest)
	}
	dest := image.NewRGBA(image.Rect(0, 0, width, height))
	draw.Draw(dest, dest.Bounds(), image.NewUniform(color.White), image.Point{}, draw.Src)
	draw.CatmullRom.Scale(dest, dest.Bounds(), src, bounds, draw.Over, nil)
	var out bytes.Buffer
	if err = jpeg.Encode(&out, dest, &jpeg.Options{Quality: 90}); err != nil {
		return nil, err
	}
	return out.Bytes(), nil
}
