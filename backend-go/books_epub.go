package main

import (
	"archive/zip"
	"bytes"
	"context"
	"encoding/xml"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"path"
	"strconv"
	"strings"
	"time"
	"unicode"
	"unicode/utf8"

	"github.com/jackc/pgx/v5"
)

const maxBookBlocksPerChapter = 200_000

type bookTextBlock struct {
	content            strings.Builder
	runs               []object
	bold, italic, code int
}

func (block *bookTextBlock) appendText(value string) {
	if value == "" {
		return
	}
	block.content.WriteString(value)
	run := object{"text": value}
	if block.bold > 0 {
		run["bold"] = true
	}
	if block.italic > 0 {
		run["italic"] = true
	}
	if block.code > 0 {
		run["code"] = true
	}
	block.runs = append(block.runs, run)
}

func (block *bookTextBlock) style(name string, closing bool) {
	var depth *int
	switch name {
	case "b", "strong":
		depth = &block.bold
	case "i", "em":
		depth = &block.italic
	case "code", "kbd", "samp":
		depth = &block.code
	default:
		return
	}
	if closing {
		*depth = max(0, *depth-1)
	} else {
		*depth++
	}
}

func (block *bookTextBlock) flush(chapter *bookChapter, tag string) string {
	text := strings.TrimSpace(block.content.String())
	if text != "" {
		for len(block.runs) > 0 {
			value := strings.TrimLeftFunc(block.runs[0]["text"].(string), unicode.IsSpace)
			if value == "" {
				block.runs = block.runs[1:]
			} else {
				block.runs[0]["text"] = value
				break
			}
		}
		for len(block.runs) > 0 {
			last := len(block.runs) - 1
			value := strings.TrimRightFunc(block.runs[last]["text"].(string), unicode.IsSpace)
			if value == "" {
				block.runs = block.runs[:last]
			} else {
				block.runs[last]["text"] = value
				break
			}
		}

		chapter.Blocks = append(chapter.Blocks, bookBlock{BlockIndex: len(chapter.Blocks), Tag: tag, Runs: block.runs, Text: text, CharLen: utf8.RuneCountInString(text)})
	}
	block.content.Reset()
	block.runs = nil
	return text
}

// parseBookEPUBReader returns sanitized semantic blocks and normalized embedded images.
func parseBookEPUBReader(input io.ReaderAt, size int64) (string, []string, []bookChapter, map[string][]byte, error) {
	zr, err := zip.NewReader(input, size)
	if err != nil {
		return "", nil, nil, nil, failure(422, "invalid_epub")
	}
	if len(zr.File) > 5000 {
		return "", nil, nil, nil, failure(422, "invalid_epub")
	}
	files := map[string]*zip.File{}
	var unpacked uint64
	for _, f := range zr.File {
		n := path.Clean(f.Name)
		if strings.HasPrefix(n, "../") || strings.HasPrefix(n, "/") || (n != f.Name && !(f.FileInfo().IsDir() && n+"/" == f.Name)) {
			return "", nil, nil, nil, failure(422, "invalid_epub")
		}
		if f.FileInfo().IsDir() {
			continue
		}
		if f.UncompressedSize64 > 512<<20-unpacked {
			return "", nil, nil, nil, failure(422, "invalid_epub")
		}
		unpacked += f.UncompressedSize64
		ext := strings.ToLower(path.Ext(n))
		switch ext {
		case ".mp3", ".m4a", ".m4b", ".wav", ".ogg", ".opus", ".flac", ".mp4", ".webm", ".aac":
			return "", nil, nil, nil, failure(422, "audio_upload_forbidden")
		}
		if _, exists := files[n]; exists {
			return "", nil, nil, nil, failure(422, "invalid_epub")
		}
		files[n] = f
	}
	open := func(name string, limit uint64) (io.ReadCloser, error) {
		f := files[name]
		if f == nil || f.UncompressedSize64 > limit {
			return nil, failure(422, "invalid_epub")
		}
		h, e := f.Open()
		if e != nil {
			return nil, failure(422, "invalid_epub")
		}
		return h, nil
	}
	read := func(name string, limit int64) ([]byte, error) {
		h, e := open(name, uint64(limit))
		if e != nil {
			return nil, e
		}
		defer h.Close()
		b, e := io.ReadAll(io.LimitReader(h, limit+1))
		if e != nil || int64(len(b)) > limit {
			return nil, failure(422, "invalid_epub")
		}
		return b, nil
	}
	container, err := read("META-INF/container.xml", 16<<20)
	if err != nil {
		return "", nil, nil, nil, err
	}
	var c struct {
		Rootfiles []struct {
			FullPath string `xml:"full-path,attr"`
		} `xml:"rootfiles>rootfile"`
	}
	if xml.Unmarshal(container, &c) != nil || len(c.Rootfiles) == 0 {
		return "", nil, nil, nil, failure(422, "invalid_epub")
	}
	opfPath := c.Rootfiles[0].FullPath
	opf, err := read(opfPath, 16<<20)
	if err != nil {
		return "", nil, nil, nil, err
	}
	var p struct {
		Metadata struct {
			Title    string   `xml:"title"`
			Creators []string `xml:"creator"`
		} `xml:"metadata"`
		Manifest []struct {
			ID        string `xml:"id,attr"`
			Href      string `xml:"href,attr"`
			MediaType string `xml:"media-type,attr"`
		} `xml:"manifest>item"`
		Spine []struct {
			IDRef string `xml:"idref,attr"`
		} `xml:"spine>itemref"`
	}
	if xml.Unmarshal(opf, &p) != nil || len(p.Spine) == 0 || len(p.Spine) > 1000 {
		return "", nil, nil, nil, failure(422, "invalid_epub")
	}
	entries := map[string]string{}
	for _, v := range p.Manifest {
		if strings.HasPrefix(v.MediaType, "audio/") || strings.HasPrefix(v.MediaType, "video/") {
			return "", nil, nil, nil, failure(422, "audio_upload_forbidden")
		}
		if v.MediaType == "application/xhtml+xml" || v.MediaType == "text/html" {
			reference, err := url.Parse(v.Href)
			if err != nil || reference.IsAbs() || reference.Host != "" {
				return "", nil, nil, nil, failure(422, "invalid_epub")
			}
			entries[v.ID] = path.Join(path.Dir(opfPath), reference.Path)
		}
	}
	chapters := []bookChapter{}
	assets := map[string][]byte{}
	assetKeys := map[string]string{}
	parsedDocs := map[string]bool{}
	totalBlocks := 0
	for _, ref := range p.Spine {
		docPath := entries[ref.IDRef]
		if docPath == "" || parsedDocs[docPath] {
			continue
		}
		parsedDocs[docPath] = true
		doc, err := open(docPath, 16<<20)
		if err != nil {
			return "", nil, nil, nil, err
		}
		resolver := func(raw string) (*string, error) {
			reference, e := url.Parse(raw)
			if e != nil || reference.IsAbs() || reference.Host != "" || reference.RawQuery != "" || strings.HasPrefix(reference.Path, "/") || strings.Contains(reference.Path, "\\") {
				return nil, nil
			}
			name := path.Clean(path.Join(path.Dir(docPath), reference.Path))
			if name == ".." || strings.HasPrefix(name, "../") {
				return nil, nil
			}
			if key, ok := assetKeys[name]; ok {
				return &key, nil
			}
			if files[name] == nil {
				return nil, nil
			}
			imageBytes, e := read(name, 8<<20)
			if e != nil {
				return nil, failure(422, "book_image_invalid")
			}
			normalized, e := normalizeBookImage(imageBytes, 24_000_000)
			if e != nil {
				return nil, failure(422, "book_image_invalid")
			}
			key := fmt.Sprintf("%d.jpg", len(assets))
			assets[key] = normalized
			assetKeys[name] = key
			return &key, nil
		}
		chapter, err := parseBookXHTMLWithAssets(doc, resolver)
		doc.Close()
		if err != nil {
			return "", nil, nil, nil, err
		}
		totalBlocks += len(chapter.Blocks)
		if totalBlocks > maxBookBlocksPerChapter {
			return "", nil, nil, nil, failure(422, "epub_too_large")
		}
		if chapter.Title == "" {
			chapter.Title = fmt.Sprintf("第 %d 段", len(chapters)+1)
		}
		chapters = append(chapters, chapter)
	}
	authors := []string{}
	for _, a := range p.Metadata.Creators {
		if a = strings.TrimSpace(a); a != "" {
			authors = append(authors, a)
		}
	}
	return strings.TrimSpace(p.Metadata.Title), authors, chapters, assets, nil
}

func parseBookXHTMLWithAssets(data io.Reader, resolve func(string) (*string, error)) (bookChapter, error) {
	chapter := bookChapter{Blocks: []bookBlock{}}
	decoder := xml.NewDecoder(data)
	decoder.Entity = map[string]string{"nbsp": "\u00a0", "mdash": "—", "ndash": "–", "hellip": "…", "ldquo": "“", "rdquo": "”", "lsquo": "‘", "rsquo": "’", "copy": "©", "reg": "®"}
	depth, skip, blockDepth := 0, 0, 0
	tag := ""
	var block bookTextBlock
	var blockLimitErr error
	flush := func() {
		text := block.flush(&chapter, tag)
		if text != "" && chapter.Title == "" && strings.HasPrefix(tag, "h") {
			chapter.Title = text
			chapter.Level = 3
		}
		if len(chapter.Blocks) > maxBookBlocksPerChapter {
			blockLimitErr = failure(422, "epub_too_large")
		}
	}
	for {
		token, err := decoder.Token()
		if errors.Is(err, io.EOF) {
			break
		}
		if err != nil {
			return chapter, failure(422, "invalid_epub")
		}
		switch t := token.(type) {
		case xml.StartElement:
			depth++
			name := strings.ToLower(t.Name.Local)
			if skip > 0 {
				continue
			}
			switch name {
			case "head", "script", "style", "iframe", "object", "embed", "svg", "audio", "video":
				skip = depth
				continue
			}
			if name == "img" {
				var src string
				for _, attr := range t.Attr {
					if strings.EqualFold(attr.Name.Local, "src") {
						src = attr.Value
					}
				}
				if src != "" {
					key, err := resolve(src)
					if err != nil {
						return chapter, err
					}
					if key != nil {
						if blockDepth > 0 {
							flush()
						}
						if len(chapter.Blocks) >= maxBookBlocksPerChapter {
							return chapter, failure(422, "epub_too_large")
						}
						chapter.Blocks = append(chapter.Blocks, bookBlock{BlockIndex: len(chapter.Blocks), Tag: "img", Runs: []object{}, ImageKey: key})
					}
				}
				continue
			}
			if blockDepth == 0 {
				switch name {
				case "p", "h1", "h2", "h3", "h4", "h5", "h6", "li", "pre", "dt", "dd", "figcaption":
					tag = name
					blockDepth = depth
					block.content.Reset()
					block.runs = []object{}
				}
			} else {
				if name == "br" {
					block.appendText("\n")
				} else {
					block.style(name, false)
				}
			}
		case xml.CharData:
			if skip == 0 && blockDepth > 0 {
				block.appendText(string(t))
			}
		case xml.EndElement:
			if skip > 0 {
				if skip == depth {
					skip = 0
				}
				depth--
				continue
			}
			name := strings.ToLower(t.Name.Local)
			if blockDepth == depth {
				flush()
				if blockLimitErr != nil {
					return chapter, blockLimitErr
				}
				blockDepth = 0
			} else if blockDepth > 0 {
				block.style(name, true)
			}
			depth--
		}
	}
	if chapter.Title == "" && len(chapter.Blocks) > 0 {
		onlyImages := true
		for _, block := range chapter.Blocks {
			if block.Tag != "img" {
				onlyImages = false
				break
			}
		}
		if onlyImages {
			chapter.Title = "封面"
		}
	}
	return chapter, nil
}
func (s *server) storeEbookResources(ctx context.Context, tx pgx.Tx, bookID, library string, parsed parsedEbook) error {
	if len(parsed.extra) > 0 {
		if err := mergeBookSidecar(ctx, tx, bookID, parsed.extra); err != nil {
			return err
		}
	}
	if len(parsed.cover) > 0 {
		storage, closeStorage, err := s.bookStorageRootWith(ctx, tx, library)
		if err != nil {
			return err
		}
		defer closeStorage()
		cover, err := writeBookCover(storage, library, parsed.cover)
		if err != nil {
			return err
		}
		if _, err = tx.Exec(ctx, `UPDATE books SET cover_path=$2 WHERE id=$1 AND cover_path IS NULL`, bookID, cover); err != nil {
			return err
		}
	}
	for key, data := range parsed.assets {
		if _, err := tx.Exec(ctx, `INSERT INTO book_ebook_assets(book_id,asset_key,data) VALUES($1,$2,$3)`, bookID, key, data); err != nil {
			return err
		}
	}
	return nil
}
func (s *server) bookEbookAsset(w http.ResponseWriter, r *http.Request, u user) error {
	book, err := s.bookHeader(r, u)
	if err != nil {
		return err
	}
	if book.Path == "" {
		return failure(404, "ebook_not_found")
	}
	key := r.PathValue("asset")
	number, ok := strings.CutSuffix(key, ".jpg")
	n, err := strconv.Atoi(number)
	if !ok || err != nil || n < 0 || n > 999999 || fmt.Sprint(n) != number {
		return failure(404, "book_asset_not_found")
	}
	var data []byte
	err = s.db.QueryRow(r.Context(), `SELECT data FROM book_ebook_assets WHERE book_id=$1 AND asset_key=$2`, book.ID, key).Scan(&data)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(404, "book_asset_not_found")
	}
	if err != nil {
		return err
	}
	w.Header().Set("Content-Type", "image/jpeg")
	w.Header().Set("X-Content-Type-Options", "nosniff")
	http.ServeContent(w, r, key, time.Time{}, bytes.NewReader(data))
	return nil
}
