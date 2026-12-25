package main

import (
	"bytes"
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

func parseBookXHTML(data []byte) (bookChapter, error) {
	return parseBookXHTMLWithAssets(data, func(string) (*string, error) { return nil, nil })
}
func parseBookXHTMLWithAssets(data []byte, resolve func(string) (*string, error)) (bookChapter, error) {
	chapter := bookChapter{Blocks: []bookBlock{}}
	decoder := xml.NewDecoder(bytes.NewReader(data))
	decoder.Entity = map[string]string{"nbsp": "\u00a0", "mdash": "—", "ndash": "–", "hellip": "…", "ldquo": "“", "rdquo": "”", "lsquo": "‘", "rsquo": "’", "copy": "©", "reg": "®"}
	depth, skip, blockDepth := 0, 0, 0
	tag := ""
	bold, italic, code := 0, 0, 0
	var content strings.Builder
	runs := []object{}
	var blockLimitErr error
	appendText := func(value string) {
		if value == "" {
			return
		}
		content.WriteString(value)
		run := object{"text": value}
		if bold > 0 {
			run["bold"] = true
		}
		if italic > 0 {
			run["italic"] = true
		}
		if code > 0 {
			run["code"] = true
		}
		runs = append(runs, run)
	}
	flush := func() {
		text := strings.TrimSpace(content.String())
		if text != "" {
			for len(runs) > 0 {
				value := strings.TrimLeftFunc(runs[0]["text"].(string), unicode.IsSpace)
				if value == "" {
					runs = runs[1:]
				} else {
					runs[0]["text"] = value
					break
				}
			}
			for len(runs) > 0 {
				last := len(runs) - 1
				value := strings.TrimRightFunc(runs[last]["text"].(string), unicode.IsSpace)
				if value == "" {
					runs = runs[:last]
				} else {
					runs[last]["text"] = value
					break
				}
			}
			if chapter.Title == "" && strings.HasPrefix(tag, "h") {
				chapter.Title = text
				chapter.Level = 3
			}
			if len(chapter.Blocks) >= maxBookBlocksPerChapter {
				blockLimitErr = failure(422, "epub_too_large")
				return
			}
			chapter.Blocks = append(chapter.Blocks, bookBlock{BlockIndex: len(chapter.Blocks), Tag: tag, Runs: runs, Text: text, CharLen: utf8.RuneCountInString(text)})
		}
		content.Reset()
		runs = []object{}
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
					content.Reset()
					runs = []object{}
				}
			} else {
				switch name {
				case "b", "strong":
					bold++
				case "i", "em":
					italic++
				case "code", "kbd", "samp":
					code++
				case "br":
					appendText("\n")
				}
			}
		case xml.CharData:
			if skip == 0 && blockDepth > 0 {
				appendText(string(t))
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
				switch name {
				case "b", "strong":
					if bold > 0 {
						bold--
					}
				case "i", "em":
					if italic > 0 {
						italic--
					}
				case "code", "kbd", "samp":
					if code > 0 {
						code--
					}
				}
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
func storeBookAssets(r *http.Request, tx pgx.Tx, bookID string, assets map[string][]byte) error {
	for key, data := range assets {
		if _, err := tx.Exec(r.Context(), `INSERT INTO book_ebook_assets(book_id,asset_key,data) VALUES($1,$2,$3)`, bookID, key, data); err != nil {
			return err
		}
	}
	return nil
}
func (s *server) bookEbookAsset(w http.ResponseWriter, r *http.Request, u user) error {
	id, _, _, filename, _, _, err := s.bookRecord(r, u)
	if err != nil {
		return err
	}
	if filename == "" {
		return failure(404, "ebook_not_found")
	}
	key := r.PathValue("asset")
	number, ok := strings.CutSuffix(key, ".jpg")
	n, err := strconv.Atoi(number)
	if !ok || err != nil || n < 0 || n > 999999 || fmt.Sprint(n) != number {
		return failure(404, "book_asset_not_found")
	}
	var data []byte
	err = s.db.QueryRow(r.Context(), `SELECT data FROM book_ebook_assets WHERE book_id=$1 AND asset_key=$2`, id, key).Scan(&data)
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
