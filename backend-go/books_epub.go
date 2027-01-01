package main

import (
	"bytes"
	"context"
	"encoding/xml"
	"errors"
	"fmt"
	"io"
	"net/http"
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

func parseBookXHTMLWithAssets(data []byte, resolve func(string) (*string, error)) (bookChapter, error) {
	chapter := bookChapter{Blocks: []bookBlock{}}
	decoder := xml.NewDecoder(bytes.NewReader(data))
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
