package main

import (
	"encoding/xml"
	"os"
	"path/filepath"
	"reflect"
	"strings"
	"sync"
	"testing"
)

func TestPDFBBoxRangeSearchAndCache(t *testing.T) {
	// Each page has different dimensions. The command log also catches
	// regressions to per-page extraction or re-extracting cached pages.
	dir := t.TempDir()
	t.Setenv("PATH", dir)
	command := filepath.Join(dir, "pdftotext")
	const script = `#!/bin/sh
printf '%s\n' "$*" >> "$0.calls"
printf '<doc>'
i=$4
while [ "$i" -le "$6" ]; do
  printf '<page width="%d" height="%d"><word xMin="10" yMin="40" xMax="30" yMax="80">Needle</word><word xMin="30" yMin="40" xMax="50" yMax="80">%d</word></page>' "$((i*100))" "$((i*200))" "$i"
  i=$((i+1))
done
printf '</doc>'
`
	if err := os.WriteFile(command, []byte(script), 0700); err != nil {
		t.Fatal(err)
	}
	input, err := os.Open(os.DevNull)
	if err != nil {
		t.Fatal(err)
	}
	defer input.Close()
	cache := newPDFBBoxCache(32, 1<<20)
	pages := make([]string, 11)
	for _, i := range []int{2, 3, 4, 8, 9} {
		pages[i] = "Needle"
	}
	search := func() []object {
		return cache.search(t.Context(), input, "edition", pages, "needle")
	}
	checkCalls := func(want string) {
		t.Helper()
		got, err := os.ReadFile(command + ".calls")
		if err != nil || string(got) != want {
			t.Fatalf("pdftotext calls %q, want %q, err %v", got, want, err)
		}
	}
	const calls = "-q -bbox -f 3 -l 5 /dev/fd/3 -\n-q -bbox -f 9 -l 10 /dev/fd/3 -\n"
	hits := search()
	checkCalls(calls)
	if len(hits) != 5 || hits[0]["page"] != 2 || hits[2]["page"] != 4 || hits[3]["page"] != 8 || hits[4]["page"] != 9 {
		t.Fatalf("unexpected hits: %+v", hits)
	}
	for i, want := range []object{
		{"match_kind": "exact", "page": 2, "excerpt": "Needle 3", "rects": [][4]float64{{0.03333, 0.06667, 0.1, 0.13333}}},
		{"match_kind": "exact", "page": 3, "excerpt": "Needle 4", "rects": [][4]float64{{0.025, 0.05, 0.075, 0.1}}},
	} {
		if !reflect.DeepEqual(hits[i], want) {
			t.Errorf("hit %d: got %+v, want %+v", i, hits[i], want)
		}
	}
	if again := search(); !reflect.DeepEqual(hits, again) {
		t.Fatalf("cached hits changed: %+v", again)
	}
	checkCalls(calls)
	for i := range pages {
		pages[i] = "Needle"
	}
	if got := search(); len(got) != len(pages) || got[5]["excerpt"] != "Needle 6" {
		t.Fatalf("mixed cached and missing pages: %+v", got)
	}
	checkCalls(calls + "-q -bbox -f 1 -l 2 /dev/fd/3 -\n-q -bbox -f 6 -l 8 /dev/fd/3 -\n-q -bbox -f 11 -l 11 /dev/fd/3 -\n")
}

func TestPDFBBoxCacheEviction(t *testing.T) {
	a, b, c := pdfBBoxKey{"edition", 1}, pdfBBoxKey{"edition", 2}, pdfBBoxKey{"other", 1}
	for _, cache := range []*pdfBBoxCache{newPDFBBoxCache(2, 4096), newPDFBBoxCache(10, 120)} {
		page, err := readPDFBBoxPage(xml.NewDecoder(strings.NewReader("<page><word>sample</word></page>")))
		if err != nil {
			t.Fatal(err)
		}
		var readers sync.WaitGroup
		for range 4 {
			readers.Go(func() {
				cache.put(a, page)
				cache.put(b, page)
				if cache.get(a) != page || cache.get(c) != nil {
					t.Error("cache hit crossed editions or duplicate insert displaced a page")
				}
			})
		}
		readers.Wait()
		if cache.bytes != 2*page.bytes {
			t.Fatal("duplicate inserts changed the byte budget")
		}
		cache.put(c, page)
		if cache.get(b) != nil || cache.get(a) == nil || cache.get(c) == nil {
			t.Fatal("expected least recently used page to be evicted")
		}
		cache.put(b, &pdfBBoxPage{bytes: 5000})
		if cache.get(b) != nil || cache.get(a) == nil || cache.get(c) == nil {
			t.Fatal("oversized page displaced cached pages")
		}
	}
}

func TestPDFBBoxMatchLimitsAndExcerpt(t *testing.T) {
	const word = `<word xMin="10" yMin="20" xMax="30" yMax="40">文</word>`
	needle := strings.TrimSpace(strings.Repeat("文 ", 35))
	data := `<page width="100" height="200"><word>` + strings.Repeat("前", 20) + `</word>` + strings.Repeat(word, 35) + `<word>` + strings.Repeat("后", 30) + `</word></page>`
	page, err := readPDFBBoxPage(xml.NewDecoder(strings.NewReader(data)))
	if err != nil {
		t.Fatal(err)
	}
	items := appendPDFPageMatches(nil, 1, "", needle, page)
	want := strings.Repeat("前", 12) + " " + needle + " " + strings.Repeat("后", 18)
	if len(items) != 1 || items[0]["excerpt"] != want || len(items[0]["rects"].([][4]float64)) != 32 {
		t.Fatalf("UTF-8 excerpt or rectangle cap changed: %+v", items)
	}
	cache := newPDFBBoxCache(100, 1<<20)
	pages := make([]string, 51)
	for i := range pages {
		pages[i] = page.text
		cache.put(pdfBBoxKey{"edition", i}, page)
	}
	if hits := cache.search(t.Context(), nil, "edition", pages, needle); len(hits) != 50 || hits[49]["page"] != 49 {
		t.Fatalf("wrong matching page limit: %d", len(hits))
	}
	if hits := cache.search(t.Context(), nil, "edition", pages, "文"); len(hits) != 100 || hits[99]["page"] != 2 {
		t.Fatalf("wrong search hit limit: %d", len(hits))
	}
}

func TestPDFBBoxFallback(t *testing.T) {
	dir := t.TempDir()
	t.Setenv("PATH", dir)
	script := `#!/bin/sh
printf '<doc><page width="100" height="200"/><page width="100" height="200"><word>other</word></page><page><word>partial'
`
	if err := os.WriteFile(filepath.Join(dir, "pdftotext"), []byte(script), 0700); err != nil {
		t.Fatal(err)
	}
	input, err := os.Open(os.DevNull)
	if err != nil {
		t.Fatal(err)
	}
	defer input.Close()
	cache := newPDFBBoxCache(10, 4096)
	pages := []string{"empty Layer", "different  layer", "partial\nlayer layer"}
	items := cache.search(t.Context(), input, "edition", pages, "layer")
	if len(items) != len(pages) || cache.get(pdfBBoxKey{"edition", 2}) != nil {
		t.Fatalf("bad truncated XML fallback: %+v", items)
	}
	for i, want := range []string{"empty Layer", "different layer", "partial layer layer"} {
		if items[i]["page"] != i || items[i]["excerpt"] != want || len(items[i]["rects"].([][4]float64)) != 0 {
			t.Errorf("page %d fallback: %+v", i, items[i])
		}
	}
}

func TestPDFBBoxCaseFoldByteOffsets(t *testing.T) {
	// Unicode lowercasing expands Ⱥ and shrinks İ in UTF-8. Offsets in the
	// folded string cannot directly index the original text and word boxes.
	for _, ch := range []string{"İ", "Ⱥ"} {
		prefix := strings.Repeat(ch, 40)
		data := `<page width="100" height="100"><word>` + prefix + `</word><word xMin="10" yMin="20" xMax="30" yMax="40">Needle</word></page>`
		page, err := readPDFBBoxPage(xml.NewDecoder(strings.NewReader(data)))
		if err != nil {
			t.Fatal(err)
		}
		items := appendPDFPageMatches(nil, 0, "", "needle", page)
		if len(items) != 1 || items[0]["excerpt"] != strings.Repeat(ch, 17)+" Needle" || len(items[0]["rects"].([][4]float64)) != 1 {
			t.Errorf("wrong offsets after folding %q: %+v", ch, items)
		}
	}
}
