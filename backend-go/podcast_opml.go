package main

import (
	"context"
	"encoding/xml"
	"errors"
	"io"
	"net/http"
	"strings"

	"github.com/jackc/pgx/v5"
)

type opmlOutline struct {
	Title string `xml:"title,attr"`
	Text  string `xml:"text,attr"`
	Type  string `xml:"type,attr"`
	Feed  string `xml:"xmlUrl,attr"`
}

type opmlFeed struct {
	FeedURL string `json:"feed_url"`
}

func (s *server) registerOPML(mux *http.ServeMux) {
	mux.HandleFunc("POST /api/v1/podcasts/opml/parse", s.protected(s.parseOPML))
	mux.HandleFunc("POST /api/v1/podcasts/opml/import", s.protected(s.importOPML))
	mux.HandleFunc("GET /api/v1/podcasts/opml/export", s.protected(s.exportOPML))
}

type opmlPreview struct {
	key       string
	Title     string  `json:"title"`
	FeedURL   string  `json:"feed_url"`
	HTMLURL   string  `json:"html_url"`
	InCatalog bool    `json:"in_catalog"`
	CatalogID *string `json:"catalog_podcast_id"`
	Followed  bool    `json:"followed"`
}

func readOPML(content string) ([]opmlPreview, int, int, error) {
	if len(content) > 1_000_000 {
		return nil, 0, 0, failure(413, "podcast_opml_too_large")
	}
	decoder := xml.NewDecoder(strings.NewReader(content))
	seen := map[string]bool{}
	result := []opmlPreview{}
	root := false
	invalid, duplicate := 0, 0
	for {
		token, err := decoder.Token()
		if errors.Is(err, io.EOF) {
			break
		}
		if err != nil {
			return nil, 0, 0, failure(422, "podcast_opml_invalid")
		}
		switch value := token.(type) {
		case xml.Directive:
			return nil, 0, 0, failure(422, "podcast_opml_invalid")
		case xml.StartElement:
			name := strings.ToLower(value.Name.Local)
			if !root {
				if name != "opml" {
					return nil, 0, 0, failure(422, "podcast_opml_invalid")
				}
				root = true
			}
			if name != "outline" {
				continue
			}
			attrs := map[string]string{}
			for _, attr := range value.Attr {
				attrs[strings.ToLower(attr.Name.Local)] = strings.TrimSpace(attr.Value)
			}
			raw := attrs["xmlurl"]
			if raw == "" && strings.EqualFold(attrs["type"], "rss") {
				raw = attrs["url"]
			}
			if raw == "" {
				continue
			}
			u, err := feedURL(raw)
			if err != nil {
				invalid++
				continue
			}
			key := podcastFeedIdentity(u)
			if seen[key] {
				duplicate++
				continue
			}
			if len(result) >= 1000 {
				return nil, 0, 0, failure(413, "podcast_opml_too_many")
			}
			seen[key] = true
			title := attrs["text"]
			if title == "" {
				title = attrs["title"]
			}
			if title == "" {
				title = u.String()
			}
			result = append(result, opmlPreview{key: key, Title: trimText(title, 500), FeedURL: u.String(), HTMLURL: trimText(attrs["htmlurl"], 2048)})
		}
	}
	if !root {
		return nil, 0, 0, failure(422, "podcast_opml_invalid")
	}
	if len(result) == 0 {
		return nil, 0, 0, failure(422, "podcast_opml_empty")
	}
	return result, invalid, duplicate, nil
}

func (s *server) parseOPML(w http.ResponseWriter, r *http.Request, u user) error {
	a, err := s.podcastAddTarget(r, u)
	if err != nil {
		return err
	}
	var body struct {
		Content string `json:"content"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	items, invalid, duplicates, err := readOPML(body.Content)
	if err != nil {
		return err
	}
	feeds, keys := make([]string, len(items)), make([]string, len(items))
	for i, item := range items {
		feeds[i], keys[i] = item.FeedURL, item.key
	}
	rows, err := s.db.Query(r.Context(), `SELECT input.pos,s.id,EXISTS(
        SELECT 1 FROM podcast_follows WHERE show_id=s.id AND user_id=$1)
        FROM unnest($2::text[],$3::text[]) WITH ORDINALITY AS input(feed,key,pos)
        LEFT JOIN podcast_feed_keys k ON k.key=input.key
        LEFT JOIN podcast_shows exact ON exact.feed_url=input.feed
        JOIN podcast_shows s ON s.id=coalesce(exact.id,k.show_id)
        WHERE EXISTS(SELECT 1 FROM podcast_library_shows a WHERE a.show_id=s.id AND a.library_id=$4)`,
		u.ID, feeds, keys, a.ID)
	if err != nil {
		return err
	}
	defer rows.Close()
	for rows.Next() {
		var pos int
		var id string
		var followed bool
		if err := rows.Scan(&pos, &id, &followed); err != nil {
			return err
		}
		item := &items[pos-1]
		item.InCatalog, item.CatalogID, item.Followed = true, &id, followed
	}
	if err := rows.Err(); err != nil {
		return err
	}
	writeJSON(w, 200, object{"feeds": items, "invalid": invalid, "duplicates": duplicates})
	return nil
}

func (s *server) importOPML(w http.ResponseWriter, r *http.Request, u user) error {
	var body struct {
		Feeds []opmlFeed `json:"feeds"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	if len(body.Feeds) < 1 || len(body.Feeds) > 10 {
		return failure(422, "invalid_request")
	}
	a, err := s.podcastAddTarget(r, u)
	if err != nil {
		return err
	}
	result := make([]object, 0, len(body.Feeds))
	for _, item := range body.Feeds {
		v := object{"feed_url": item.FeedURL}
		id, title, status, err := s.subscribeRSSAddress(r.Context(), u, a, feedInput{FeedURL: item.FeedURL})
		if err != nil {
			var problem apiError
			if !errors.As(err, &problem) {
				return err
			}
			v["status"], v["code"] = "failed", problem.code
		} else if status == "pending" {
			v["status"], v["submission_id"], v["title"] = status, id, title
		} else {
			v["status"], v["podcast_id"], v["title"] = status, id, title
		}
		result = append(result, v)
	}
	writeJSON(w, 200, object{"results": result})
	return nil
}

func (s *server) exportOPML(w http.ResponseWriter, r *http.Request, u user) error {
	rows, err := s.db.Query(r.Context(), `SELECT s.title,s.feed_url FROM podcast_shows s
		JOIN podcast_active_follows f ON f.show_id=s.id WHERE f.user_id=$1 AND s.feed_url<>'' ORDER BY s.title,s.id`, u.ID)
	if err != nil {
		return err
	}
	defer rows.Close()
	var doc struct {
		XMLName  xml.Name      `xml:"opml"`
		Version  string        `xml:"version,attr"`
		Title    string        `xml:"head>title"`
		Outlines []opmlOutline `xml:"body>outline"`
	}
	doc.Version, doc.Title = "2.0", "WildString 播客关注"
	for rows.Next() {
		var outline opmlOutline
		if err := rows.Scan(&outline.Title, &outline.Feed); err != nil {
			return err
		}
		outline.Text, outline.Type = outline.Title, "rss"
		doc.Outlines = append(doc.Outlines, outline)
	}
	if err := rows.Err(); err != nil {
		return err
	}
	data, err := xml.MarshalIndent(doc, "", "  ")
	if err != nil {
		return err
	}
	w.Header().Set("Content-Type", "text/x-opml; charset=utf-8")
	w.Header().Set("Content-Disposition", `attachment; filename="wildstring-podcasts.opml"`)
	_, err = w.Write(append([]byte(xml.Header), data...))
	return err
}

// Check the viewer's distinct catalog memberships without leaking another
// account's follows through OPML preview or subscription status.
func feedIdentityOf(address string) string {
	u, err := feedURL(address)
	if err != nil {
		return ""
	}
	return podcastFeedIdentity(u)
}

func findSubscribedFeed(ctx context.Context, db queryable, address, itunes, actor string) (id, title string, followed bool, err error) {
	err = db.QueryRow(ctx, `SELECT s.id,s.title,EXISTS(SELECT 1 FROM podcast_follows f WHERE f.show_id=s.id AND f.user_id=$2)
		FROM podcast_shows s WHERE s.feed_url=$1 OR s.itunes_id=nullif($3,'') OR EXISTS(
			SELECT 1 FROM podcast_feed_keys k WHERE k.show_id=s.id AND k.key=$4) ORDER BY s.id LIMIT 1`,
		address, actor, itunes, feedIdentityOf(address)).Scan(&id, &title, &followed)
	if errors.Is(err, pgx.ErrNoRows) {
		err = nil
	}
	return
}
