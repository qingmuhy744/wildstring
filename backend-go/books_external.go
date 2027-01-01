package main

import (
	"encoding/json"
	"encoding/xml"
	"io/fs"
	"net/http"
	"os"
	"path/filepath"
	"regexp"
	"strconv"
	"strings"

	"golang.org/x/net/html"
)

var bookTranscoder = regexp.MustCompile(`(?i)^(?:bilibili vxcode swarm transcoder.*|lav[fc]\d+(?:\.\d+)+(?:\s+[-\w.]+)?)$`)

func bookDescription(raw string) string {
	parser := html.NewTokenizer(strings.NewReader(raw))
	var plain strings.Builder
	skip := ""
	for {
		token := parser.Next()
		if token == html.ErrorToken {
			break
		}
		if token == html.TextToken && skip == "" {
			plain.Write(parser.Text())
			continue
		}
		tag, _ := parser.TagName()
		if skip != "" {
			if token == html.EndTagToken && string(tag) == skip {
				skip = ""
			}
			continue
		}
		if token == html.StartTagToken || token == html.SelfClosingTagToken {
			switch string(tag) {
			case "script", "style", "iframe", "object", "svg", "template":
				skip = string(tag)
			case "p", "div", "br", "li", "blockquote", "h1", "h2", "h3":
				plain.WriteByte('\n')
			}
		}
	}
	lines := strings.Split(plain.String(), "\n")
	useful := false
	for i, line := range lines {
		lines[i] = strings.Join(strings.Fields(line), " ")
		if lines[i] != "" && !bookTranscoder.MatchString(lines[i]) {
			useful = true
		}
	}
	if !useful {
		return ""
	}
	return strings.TrimSpace(strings.Join(lines, "\n"))
}

// Only public metadata is imported. Local overrides and locked fields are
// enforced in mergeBookSidecar, also used by portable WildString manifests.
func readBookFolderMetadata(root *os.Root, folder string, external bool, patterns []string) object {
	entries, _ := fs.ReadDir(root.FS(), folder)
	names := map[string]string{}
	for _, entry := range entries {
		if entry.Type().IsRegular() {
			names[strings.ToLower(entry.Name())] = filepath.Join(folder, entry.Name())
		}
	}
	read := func(name string, limit int64) []byte {
		path := names[name]
		if path == "" || bookPatternMatches(path, patterns) {
			return nil
		}
		data, _ := readPortableAsset(root, path, limit)
		return data
	}
	fields := object{}
	if external {
		var opf struct {
			Title       string   `xml:"metadata>title"`
			Creators    []string `xml:"metadata>creator"`
			Publisher   string   `xml:"metadata>publisher"`
			Language    string   `xml:"metadata>language"`
			Description string   `xml:"metadata>description"`
			Date        string   `xml:"metadata>date"`
			Metadata    []struct {
				Name    string `xml:"name,attr"`
				Content string `xml:"content,attr"`
			} `xml:"metadata>meta"`
		}
		if raw := read("metadata.opf", 1<<20); len(raw) > 0 && xml.Unmarshal(raw, &opf) == nil {
			for key, value := range map[string]string{"title": opf.Title, "publisher": opf.Publisher, "language": opf.Language, "description": opf.Description} {
				if value = strings.TrimSpace(value); value != "" {
					fields[key] = value
				}
			}
			var authors []any
			for _, author := range opf.Creators {
				if v := strings.TrimSpace(author); v != "" {
					authors = append(authors, v)
				}
			}
			if len(authors) > 0 {
				fields["authors"] = authors
			}
			if len(opf.Date) >= 4 {
				if year, err := strconv.Atoi(opf.Date[:4]); err == nil {
					fields["published_year"] = float64(year)
				}
			}
			for _, entry := range opf.Metadata {
				switch entry.Name {
				case "calibre:series":
					fields["series_name"] = entry.Content
				case "calibre:series_index":
					if v, err := strconv.ParseFloat(entry.Content, 64); err == nil {
						fields["series_index"] = v
					}
				}
			}
		}
		var abs object
		if raw := read("metadata.json", 1<<20); len(raw) > 0 && json.Unmarshal(raw, &abs) == nil {
			for key := range bookMetadataFields {
				if value, ok := abs[key]; ok && value != nil {
					fields[key] = value
				}
			}
			if series, ok := abs["series"].([]any); ok && abs["series_name"] == nil {
				for _, entry := range series {
					val, ok := entry.(string)
					if !ok || strings.TrimSpace(val) == "" {
						continue
					}
					name, index := strings.TrimSpace(val), any(nil)
					if match := bookSeriesNumber.FindStringSubmatch(name); match != nil {
						name = strings.TrimSpace(match[1])
						index, _ = strconv.ParseFloat(match[2], 64)
					}
					fields["series_name"], fields["series_index"] = name, index
					break
				}
			}
			if year := abs["publishedYear"]; year != nil && abs["published_year"] == nil {
				if text, ok := year.(string); ok {
					if number, err := strconv.Atoi(strings.TrimSpace(text)); err == nil {
						year = float64(number)
					}
				}
				fields["published_year"] = year
			}
		}
		if raw, ok := fields["description"].(string); ok {
			if text := bookDescription(raw); text != "" {
				fields["description"] = text
			} else {
				delete(fields, "description")
			}
		}
	}
	for _, name := range []string{"desc.txt", "reader.txt"} {
		data := read(name, 64<<10)
		if len(data) == 0 {
			continue
		}
		value, err := decodeBookTXT(data)
		value = strings.TrimSpace(value)
		if err != nil || value == "" {
			continue
		}
		if name == "desc.txt" && fields["description"] == nil {
			fields["description"] = value
		}
		if name == "reader.txt" && fields["narrators"] == nil {
			fields["narrators"] = []any{value}
		}
	}
	return fields
}

func (s *server) importBookFolderMetadata(r *http.Request, id string, fields object) error {
	if len(fields) == 0 {
		return nil
	}
	tx, err := s.db.Begin(r.Context())
	if err != nil {
		return err
	}
	defer tx.Rollback(r.Context())
	if err = mergeBookSidecar(r.Context(), tx, id, fields); err != nil {
		return err
	}
	return tx.Commit(r.Context())
}
