package main

import (
	"encoding/json"
	"net/http/httptest"
	"strings"
	"testing"
)

func TestSmartRulesValidation(t *testing.T) {
	cases := []struct {
		input string
		valid bool
	}{
		{`{"all":[{"is":{"loved":true}}]}`, true},
		{`{"any":[{"inTheRange":{"duration":[1,2]}}],"sort":"lastPlayed","order":"desc","limit":5000}`, true},
		{`{"all":[],"any":[]}`, false},
		{`{"all":[{"is":{"loved":1}}]}`, false},
		{`{"all":[{"inTheRange":{"duration":[2,1]}}]}`, false},
		{`{"all":[{"contains":{"title":"x"}}],"limit":1.0}`, false},
		{`{"all":[{"inTheLast":{"lastPlayed":0}}]}`, false},
		{`{"all":[{"is":{"genre":"x"}},{"is":{"tag":"y"}},{"inTheRange":{"releaseYear":[1,9999]}}]}`, true},
		{`{"all":[{"is":{"genres":"x"}}]}`, false},
		{`{"all":[{"is":{"releaseYear":2024.5}}]}`, false},
		{`{"all":[{"is":{"originalYear":10000}}]}`, false},
		{`{"all":[{"is":{"title":"x"}}],"extra":true}`, false},
		{`{"all":[{"all":[{"all":[{"all":[{"all":[{"all":[{"is":{"title":"x"}}]}]}]}]}]}]}`, false},
	}
	for _, c := range cases {
		_, err := parseSmart(json.RawMessage(c.input))
		if (err == nil) != c.valid {
			t.Errorf("%s: %v", c.input, err)
		}
	}
	rules := strings.TrimSuffix(strings.Repeat(`{"is":{"loved":true}},`, 50), ",")
	if _, err := parseSmart(json.RawMessage(`{"all":[` + rules + `]}`)); err == nil {
		t.Fatal("oversized group accepted")
	}
}

func TestRichMetadataIndexAndYearSemantics(t *testing.T) {
	ctx, s := isolatedContractServer(t)
	s.catalogCache = newCatalogCache()
	u := user{ID: "owner", Profile: "owner"}
	_, err := s.db.Exec(ctx, `INSERT INTO users(id,username,profile,password_hash) VALUES('owner','owner','owner','x');INSERT INTO libraries(id,name) VALUES('lib','Library'); INSERT INTO user_library_access(user_id,library_id,role) VALUES('owner','lib','manager');
 INSERT INTO tracks(id,library_id,relative_path,size_bytes,mtime_ns,sort_key,search_text,metadata) VALUES
 ('a','lib','a.mp3',1,1,'a','a','{"status":"available","tags":["Demo","Studio"],"genres":["Pop"],"release_date":"2024-02-29"}'),
 ('b','lib','b.mp3',1,1,'b','b','{"status":"available","tags":["Demo"],"genres":["Folk"],"release_date":"2023-02-29"}'),
 ('c','lib','c.mp3',1,1,'c','c','{"status":"available","tags":["Studio"],"genres":["Folk"],"release_date":2024}')`)
	if err != nil {
		t.Fatal(err)
	}
	for _, tt := range []struct {
		query string
		total int
	}{{"", 3}, {"&tag=demo&genre=pop", 1}, {"&tag=demo", 2}, {"", 3}} {
		w := httptest.NewRecorder()
		if err := s.browseIndex(w, httptest.NewRequest("GET", "/api/v1/browse-index?kind=tracks"+tt.query, nil), u); err != nil {
			t.Fatal(err)
		}
		var index struct {
			Total int `json:"total"`
		}
		if err := json.Unmarshal(w.Body.Bytes(), &index); err != nil || index.Total != tt.total {
			t.Fatalf("index %q: %s", tt.query, w.Body.String())
		}
	}
	for _, tt := range []struct{ rules, want string }{
		{`{"all":[{"inTheRange":{"releaseYear":[2023,2024]}},{"is":{"tag":"studio"}}]}`, "a"},
		{`{"all":[{"isNot":{"releaseYear":2024}}]}`, "bc"},
	} {
		plan, err := parseSmart(json.RawMessage(tt.rules))
		if err != nil {
			t.Fatal(err)
		}
		sql, args := smartSelection(plan, u)
		var ids string
		if err = s.db.QueryRow(ctx, sql+` SELECT string_agg(id,'' ORDER BY id) FROM selected`, args...).Scan(&ids); err != nil || ids != tt.want {
			t.Fatal(tt.rules, ids, err)
		}
	}
}
