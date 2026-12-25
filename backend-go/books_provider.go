package main

import (
	"fmt"
	"net/http"
	"net/url"
	"slices"
	"strconv"
	"strings"
	"unicode/utf8"
)

var bookProviderIDs = []string{"itunes", "openlibrary", "google_books"}
var bookProviderNames = map[string]string{"itunes": "Apple iTunes", "openlibrary": "Open Library", "google_books": "Google Books"}

func (s *server) bookMetadataSourceState(r *http.Request) (object, error) {
	var apple, open, google bool
	if err := s.db.QueryRow(r.Context(), `SELECT itunes,openlibrary,google_books FROM book_metadata_settings WHERE id=1`).Scan(&apple, &open, &google); err != nil {
		return nil, err
	}
	enabled := []bool{apple, open, google}
	all := []object{}
	items := []object{}
	for i, id := range bookProviderIDs {
		item := object{"id": id, "name": bookProviderNames[id], "kind": "builtin", "enabled": enabled[i]}
		all = append(all, item)
		if enabled[i] {
			items = append(items, item)
		}
	}
	return object{"items": items, "all_sources": all}, nil
}
func (s *server) bookMetadataSources(w http.ResponseWriter, r *http.Request, u user) error {
	if u.Profile != "owner" && u.Profile != "librarian" && u.Profile != "editor" {
		return failure(403, "permission_denied")
	}
	state, err := s.bookMetadataSourceState(r)
	if err != nil {
		return err
	}
	writeJSON(w, 200, state)
	return nil
}
func (s *server) updateBookMetadataSources(w http.ResponseWriter, r *http.Request, u user) error {
	if err := requireClient(r); err != nil {
		return err
	}
	if u.Profile != "owner" && u.Profile != "librarian" {
		return failure(403, "permission_denied")
	}
	var body struct {
		Itunes *bool `json:"itunes"`
		Open   *bool `json:"openlibrary"`
		Google *bool `json:"google_books"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	if _, err := s.db.Exec(r.Context(), `UPDATE book_metadata_settings SET itunes=COALESCE($1,itunes),openlibrary=COALESCE($2,openlibrary),google_books=COALESCE($3,google_books) WHERE id=1`, body.Itunes, body.Open, body.Google); err != nil {
		return err
	}
	return s.bookMetadataSources(w, r, u)
}
func bookCatalogEntry(provider string, row object) object {
	fields := object{}
	id := any("")
	switch provider {
	case "itunes":
		fields["title"] = row["trackName"]
		if fields["title"] == nil {
			fields["title"] = row["collectionName"]
		}
		if name, ok := row["artistName"].(string); ok {
			fields["authors"] = []string{name}
		}
		fields["description"] = row["description"]
		id = row["trackId"]
		if id == nil {
			id = row["collectionId"]
		}
		if year := bookProviderYear(row["releaseDate"]); year != nil {
			fields["published_year"] = year
		}
	case "openlibrary":
		fields["title"] = row["title"]
		fields["authors"] = row["author_name"]
		for source, target := range map[string]string{"publisher": "publisher", "language": "language"} {
			if values, ok := row[source].([]any); ok && len(values) > 0 {
				fields[target] = values[0]
			}
		}
		fields["published_year"] = row["first_publish_year"]
		if values, ok := row["isbn"].([]any); ok {
			for _, v := range values {
				if x, ok := v.(string); ok {
					if len(x) == 10 {
						fields["isbn10"] = x
					}
					if len(x) == 13 {
						fields["isbn13"] = x
					}
				}
			}
		}
		id = row["key"]
	case "google_books":
		info, ok := row["volumeInfo"].(map[string]any)
		if !ok {
			return nil
		}
		for _, k := range []string{"title", "subtitle", "authors", "publisher", "description", "language"} {
			fields[k] = info[k]
		}
		if year := bookProviderYear(info["publishedDate"]); year != nil {
			fields["published_year"] = year
		}
		if values, ok := info["industryIdentifiers"].([]any); ok {
			for _, v := range values {
				if x, ok := v.(map[string]any); ok {
					if x["type"] == "ISBN_10" {
						fields["isbn10"] = x["identifier"]
					}
					if x["type"] == "ISBN_13" {
						fields["isbn13"] = x["identifier"]
					}
				}
			}
		}
		id = row["id"]
	}
	title, ok := fields["title"].(string)
	if !ok || strings.TrimSpace(title) == "" || !portableValueSafe(title) {
		return nil
	}
	for key, v := range fields {
		if v == nil || !portableValueSafe(v) {
			delete(fields, key)
		}
	}
	if id == nil {
		id = ""
	}
	return object{"provider": provider, "provider_name": bookProviderNames[provider], "external_id": fmt.Sprint(id), "fields": fields}
}
func bookProviderYear(v any) any {
	value, ok := v.(string)
	if !ok || len(value) < 4 {
		return nil
	}
	n, err := strconv.Atoi(value[:4])
	if err != nil {
		return nil
	}
	return n
}
func (s *server) searchBookMetadata(w http.ResponseWriter, r *http.Request, u user) error {
	if u.Profile != "owner" && u.Profile != "librarian" && u.Profile != "editor" {
		return failure(403, "permission_denied")
	}
	_, title, _, _, _, _, err := s.bookRecord(r, u)
	if err != nil {
		return err
	}
	query := strings.TrimSpace(r.URL.Query().Get("q"))
	if utf8.RuneCountInString(query) > 256 {
		return failure(422, "invalid_request")
	}
	if query == "" {
		query = title
	}
	state, err := s.bookMetadataSourceState(r)
	if err != nil {
		return err
	}
	enabled := map[string]bool{}
	for _, v := range state["items"].([]object) {
		enabled[v["id"].(string)] = true
	}
	chosen := []string{}
	if provider := r.URL.Query().Get("provider"); provider != "" {
		if !slices.Contains(bookProviderIDs, provider) {
			return failure(422, "invalid_request")
		}
		chosen = append(chosen, provider)
	} else if raw, ok := r.URL.Query()["sources"]; ok {
		if len(raw) != 1 || len(raw[0]) > 256 {
			return failure(422, "invalid_provider_sources")
		}
		for _, v := range strings.Split(raw[0], ",") {
			v = strings.TrimSpace(v)
			if v == "" {
				continue
			}
			if !enabled[v] {
				return failure(422, "invalid_provider_sources")
			}
			if !slices.Contains(chosen, v) {
				chosen = append(chosen, v)
			}
		}
		if len(chosen) == 0 {
			return failure(422, "invalid_provider_sources")
		}
	} else {
		for _, id := range bookProviderIDs {
			if enabled[id] {
				chosen = append(chosen, id)
			}
		}
	}
	result := []object{}
	success := len(chosen) == 0
	var first error
	for _, provider := range chosen {
		endpoint := ""
		queries := []url.Values{}
		switch provider {
		case "itunes":
			endpoint = "https://itunes.apple.com/search"
			queries = []url.Values{{"term": {query}, "media": {"ebook"}, "entity": {"ebook"}, "limit": {"10"}}, {"term": {query}, "media": {"audiobook"}, "limit": {"10"}}}
		case "openlibrary":
			endpoint = "https://openlibrary.org/search.json"
			key := "q"
			if utf8.RuneCountInString(query) < 3 {
				key = "title"
			}
			queries = []url.Values{{key: {query}, "fields": {"key,title,author_name,publisher,first_publish_year,language,isbn"}, "limit": {"15"}}}
		case "google_books":
			endpoint = "https://www.googleapis.com/books/v1/volumes"
			queries = []url.Values{{"q": {query}, "maxResults": {"15"}}}
		}
		if e := s.reservePodcastDirectory(r.Context(), "book-metadata:user:"+u.ID+":"+provider, 8, "book_metadata_rate_limited"); e != nil {
			if first == nil {
				first = e
			}
			continue
		}
		allowed := true
		for range queries {
			if e := s.reservePodcastDirectory(r.Context(), "book-metadata:upstream:"+provider, 15, "book_metadata_rate_limited"); e != nil {
				if first == nil {
					first = e
				}
				allowed = false
				break
			}
		}
		if !allowed {
			continue
		}
		seen := map[string]bool{}
		count := 0
		for _, values := range queries {
			payload, e := s.requestProvider(r.Context(), providerSettings{ProxyMode: "environment"}, providerCredentials{}, endpoint, values, false)
			if e != nil {
				if first == nil {
					remote := providerRequestError(e)
					if remote.Status == 429 || remote.Status == 403 {
						first = failure(429, "book_metadata_rate_limited")
					} else {
						first = failure(502, "book_metadata_upstream_failed")
					}
				}
				continue
			}
			key := "results"
			if provider == "openlibrary" {
				key = "docs"
			}
			if provider == "google_books" {
				key = "items"
			}
			rows, ok := payload[key].([]any)
			if !ok && provider == "google_books" && payload["totalItems"] != nil {
				rows = []any{}
				ok = true
			}
			if !ok {
				if first == nil {
					first = failure(502, "book_metadata_upstream_failed")
				}
				continue
			}
			success = true
			for _, raw := range rows {
				row, ok := raw.(map[string]any)
				if !ok {
					continue
				}
				entry := bookCatalogEntry(provider, row)
				if entry == nil {
					continue
				}
				key := fmt.Sprint(entry["external_id"], entry["fields"].(object)["title"])
				if seen[key] {
					continue
				}
				seen[key] = true
				result = append(result, entry)
				count++
				if count >= 15 {
					break
				}
			}
			if count >= 15 {
				break
			}
		}
	}
	if !success && first != nil {
		return first
	}
	writeJSON(w, 200, object{"items": result})
	return nil
}
