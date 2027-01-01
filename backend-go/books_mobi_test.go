package main

import (
	"bytes"
	"context"
	"encoding/binary"
	"encoding/json"
	"fmt"
	"image"
	"image/color"
	"image/gif"
	"image/jpeg"
	"image/png"
	"mime/multipart"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"sync/atomic"
	"testing"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
)

func palmFixture(records ...[]byte) []byte {
	data := make([]byte, 80+8*len(records))
	copy(data[60:], "BOOKMOBI")
	binary.BigEndian.PutUint16(data[76:], uint16(len(records)))
	for i, record := range records {
		binary.BigEndian.PutUint32(data[78+i*8:], uint32(len(data)))
		data = append(data, record...)
	}
	return data
}

func mobiFixtureHeader(version, compression, size, firstImage int) []byte {
	header := make([]byte, 280)
	binary.BigEndian.PutUint16(header, uint16(compression))
	binary.BigEndian.PutUint16(header[8:], 1)
	binary.BigEndian.PutUint16(header[10:], 4096)
	copy(header[16:], "MOBI")
	for off, val := range map[int]int{4: size, 20: 264, 24: 2, 28: 65001, 36: version, 108: firstImage, 128: 64, 192: -1, 244: -1, 248: -1, 252: -1} {
		binary.BigEndian.PutUint32(header[off:], uint32(val))
	}
	exth := make([]byte, 12)
	copy(exth, "EXTH")
	fields := []struct {
		id    uint32
		value string
	}{
		{503, "云上书"}, {100, "阿清"}, {100, "季元"}, {101, "朝夕社"}, {103, "<p>简介</p><script>hidden</script>"}, {104, "978-1234567890"}, {106, "2024-03-01"}, {524, "zh-CN"}, {201, "\x00\x00\x00\x01"},
	}
	for _, field := range fields {
		exth = binary.BigEndian.AppendUint32(exth, field.id)
		exth = binary.BigEndian.AppendUint32(exth, uint32(8+len(field.value)))
		exth = append(exth, field.value...)
	}
	binary.BigEndian.PutUint32(exth[4:], uint32(len(exth)))
	binary.BigEndian.PutUint32(exth[8:], uint32(len(fields)))
	return append(header, exth...)
}

func mobiFixtureIndex(tags []byte, entries ...[]byte) ([]byte, []byte) {
	meta, rows := make([]byte, 192+12), make([]byte, 192)
	for _, b := range [][]byte{meta, rows} {
		copy(b, "INDX")
		binary.BigEndian.PutUint32(b[4:], 192)
	}
	binary.BigEndian.PutUint32(meta[24:], 1)
	copy(meta[192:], "TAGX")
	binary.BigEndian.PutUint32(meta[196:], uint32(12+len(tags)))
	binary.BigEndian.PutUint32(meta[200:], 1)
	meta = append(meta, tags...)
	offsets := []byte("IDXT")
	for _, entry := range entries {
		offsets = binary.BigEndian.AppendUint16(offsets, uint16(len(rows)))
		rows = append(rows, entry...)
	}
	binary.BigEndian.PutUint32(rows[20:], uint32(len(rows)))
	binary.BigEndian.PutUint32(rows[24:], uint32(len(entries)))
	return meta, append(rows, offsets...)
}

func syntheticMOBI(t testing.TB, kf8 bool) []byte {
	t.Helper()
	return palmFixture(syntheticMOBIRecords(t, kf8)...)
}

func syntheticMOBIRecords(t testing.TB, kf8 bool) [][]byte {
	t.Helper()
	img := image.NewRGBA(image.Rect(0, 0, 4, 2))
	img.Set(1, 1, color.White)
	var cover bytes.Buffer
	if err := png.Encode(&cover, img); err != nil {
		t.Fatal(err)
	}
	resources := [][]byte{[]byte("FONT"), cover.Bytes(), []byte("RESC"), []byte("FLIS"), []byte("FCIS"), {0xe9, 0x8e, 0x0d, 0x0a}}
	const first = `<h1>章一</h1><p>EchoEcho <b>云雀</b>。</p>`
	const second = `<h2>章二</h2><p>云雀来信</p>`
	if !kf8 {
		src := []byte(`<html><head><title>hidden</title></head><body>` + first + `<img recindex="00002"><img recindex="1"><img src="https://example.invalid/trap"><mbp:pagebreak/>` + second + `<script>hidden()</script></body></html>`)
		// Encode multibyte literals and a real distance-4 length-4 back-reference.
		var compressed []byte
		for i := 0; i < len(src); {
			if bytes.HasPrefix(src[i:], []byte("EchoEcho")) {
				compressed = append(compressed, 'E', 'c', 'h', 'o', 0x80, 0x21)
				i += 8
				continue
			}
			if src[i] >= 128 {
				compressed = append(compressed, 1)
			}
			compressed = append(compressed, src[i])
			i++
		}
		return append([][]byte{mobiFixtureHeader(6, 2, len(src), 2), compressed}, resources...)
	}
	// KF8 stores the empty DOM skeletons first, with each document's body
	// following its skeleton. The extra CSS flow must never enter the index.
	const skeleton = "<html><body></body></html>"
	part1 := first + `<img src="kindle:embed:0002?mime=image/png"/>`
	part2 := second
	secondStart := len(skeleton) + len(part1)
	src := []byte(skeleton + part1 + skeleton + part2)
	flow := make([]byte, 28)
	copy(flow, "FDST")
	for off, val := range map[int]int{4: 12, 8: 2, 16: len(src), 20: len(src), 24: len(src) + 6} {
		binary.BigEndian.PutUint32(flow[off:], uint32(val))
	}
	src = append(src, "hidden"...)
	h := mobiFixtureHeader(8, 1, len(src), 7)
	for off, val := range map[int]int{192: 2, 196: 2, 248: 5, 252: 3} {
		binary.BigEndian.PutUint32(h[off:], uint32(val))
	}
	skel, rows := mobiFixtureIndex([]byte{1, 1, 1, 0, 6, 2, 2, 0, 0, 0, 0, 1},
		[]byte{1, 'a', 3, 129, 128, byte(128 + len(skeleton))}, []byte{1, 'b', 3, 129, byte(128 + secondStart), byte(128 + len(skeleton))})
	frag := func(pos, n int) []byte {
		key := strconv.Itoa(pos)
		entry := append([]byte{byte(len(key))}, key...)
		return append(entry, 1, 128, byte(n+128))
	}
	fragIndex, fragRows := mobiFixtureIndex([]byte{6, 2, 1, 0, 0, 0, 0, 1}, frag(12, len(part1)), frag(secondStart+12, len(part2)))
	return append([][]byte{h, src, flow, skel, rows, fragIndex, fragRows}, resources...)
}

func TestBookMOBISpine(t *testing.T) {
	for _, ext := range []string{".mobi", ".azw3"} {
		fixture := syntheticMOBI(t, ext == ".azw3")
		p, err := parseUploadedBook(t.Context(), ext, fixture)
		if err != nil {
			t.Fatal(ext, err)
		}
		if p.title != "云上书" || strings.Join(p.authors, "/") != "阿清/季元" || p.extra["isbn13"] != "9781234567890" || p.extra["publisher"] != "朝夕社" || p.extra["language"] != "zh-CN" || p.extra["published_year"] != 2024.0 || p.extra["description"] != "简介" {
			t.Fatalf("%s %v %v %v", ext, p.title, p.authors, p.extra)
		}
		if len(p.chapters) != 2 || p.chapters[0].Title != "章一" || p.chapters[1].Title != "章二" || len(p.chapters[0].Blocks) != 3 || len(p.chapters[1].Blocks) != 2 {
			t.Fatal(ext, p.chapters)
		}
		blocks := p.chapters[0].Blocks
		if blocks[1].Text != "EchoEcho 云雀。" || blocks[1].Runs[1]["bold"] != true || blocks[1].CharLen != 12 || blocks[2].ImageKey == nil || !bytes.Equal(p.assets[*blocks[2].ImageKey], p.cover) || len(p.assets) != 1 {
			t.Fatal(ext, blocks)
		}
		if _, err := jpeg.Decode(bytes.NewReader(p.cover)); err != nil {
			t.Fatal(err)
		}
	}
}

func TestBookMOBIMalformed(t *testing.T) {
	fixture := syntheticMOBI(t, false)
	header := mobiUint(fixture, 78)
	for _, tc := range []struct {
		off   int
		value uint16
		code  string
	}{
		{header + 12, 2, "drm_protected_ebook"}, {header, 17480, "unsupported_mobi_huff_cdic"}, {header, 33, "unsupported_mobi_compression"}, {header + 30, 850, "ebook_encoding_unsupported"},
		{76, 65535, "invalid_mobi"}, {78, 65535, "invalid_mobi"}, {header + 8, 65535, "invalid_mobi"}, {header + 22, 65535, "invalid_mobi"}, {header + 286, 65535, "invalid_mobi"}, {header + 242, 65535, "invalid_mobi"}, {mobiUint(fixture, 86), 0x8000, "invalid_mobi"},
	} {
		b := bytes.Clone(fixture)
		binary.BigEndian.PutUint16(b[tc.off:], tc.value)
		if _, err := parseUploadedBook(t.Context(), ".mobi", b); err != failure(422, tc.code) {
			t.Fatalf("at %d want %s, got %v", tc.off, tc.code, err)
		}
	}
	// The optional EOF trailer has no prescribed record length.
	for i := range len(fixture) - 3 {
		if _, err := parseUploadedBook(t.Context(), ".mobi", fixture[:i]); err == nil {
			t.Fatalf("accepted %d bytes", i)
		}
	}
}

func TestBookMOBIReaderLimits(t *testing.T) {
	if err := parseBookMOBIReader(bytes.NewReader(nil), maxMOBIBytes+1, &parsedEbook{}); err != failure(413, "ebook_too_large") {
		t.Fatalf("oversized file: %v", err)
	}
	for _, version := range []int{6, 8} {
		data := palmFixture(mobiFixtureHeader(version, 2, maxMOBIBytes+1, 0), []byte("a"))
		if err := parseBookMOBIReader(bytes.NewReader(data), int64(len(data)), &parsedEbook{}); err != failure(413, "ebook_too_large") {
			t.Fatalf("version %d oversized PalmDOC text: %v", version, err)
		}
	}

	// End at the PNG cover. The decoder should not need to read padding
	// beyond the PNG itself, but the record size still limits admission.
	records := syntheticMOBIRecords(t, false)[:4]
	data := palmFixture(records...)
	atLimit := int64(len(data)-len(records[3])) + 8<<20
	var p parsedEbook
	if err := parseBookMOBIReader(bytes.NewReader(data), atLimit, &p); err != nil || len(p.cover) == 0 {
		t.Fatalf("8 MiB cover: %v", err)
	}
	if err := parseBookMOBIReader(bytes.NewReader(data), atLimit+1, &parsedEbook{}); err != failure(422, "book_image_invalid") {
		t.Fatalf("oversized cover: %v", err)
	}
}

func TestBookMOBIReaderSkipsUnusedResources(t *testing.T) {
	// The last record extends to 64 MiB but only its signature is readable.
	// Loading the entire book or any unreferenced resource would hit EOF.
	for _, kf8 := range []bool{false, true} {
		records := syntheticMOBIRecords(t, kf8)
		tail := make([]byte, 40)
		data := palmFixture(append(records, tail)...)
		for _, sig := range []string{"FONT", "\xff\xd8\xff", "AUDI", "VIDE"} {
			copy(data[len(data)-len(tail):], sig)
			var p parsedEbook
			err := parseBookMOBIReader(bytes.NewReader(data), maxMOBIBytes, &p)
			if sig == "AUDI" || sig == "VIDE" {
				if err != failure(422, "audio_upload_forbidden") {
					t.Fatalf("KF8=%t %q: %v", kf8, sig, err)
				}
			} else if err != nil || len(p.chapters) != 2 || len(p.assets) != 1 || len(p.cover) == 0 {
				t.Fatalf("KF8=%t %q: %v, chapters=%d assets=%d", kf8, sig, err, len(p.chapters), len(p.assets))
			}
		}
	}
}

func TestBookMOBITextRecords(t *testing.T) {
	// The second record is shorter. Reused scratch space must not contribute
	// stale bytes, and a PalmDOC back-reference cannot cross the boundary.
	for _, compression := range []int{1, 2} {
		first := []byte("abcabcabc")
		h := mobiFixtureHeader(6, compression, len(first)+3, 0)
		binary.BigEndian.PutUint16(h[8:], 2)
		if compression == 2 {
			first = []byte{'a', 'b', 'c', 0x80, 0x1b}
		}
		data := palmFixture(h, first, []byte("xyz"))
		var p parsedEbook
		if err := parseBookMOBIReader(bytes.NewReader(data), int64(len(data)), &p); err != nil || len(p.chapters) != 1 || p.chapters[0].Blocks[0].Text != "abcabcabcxyz" {
			t.Fatalf("compression %d: %v %v", compression, err, p.chapters)
		}
		if compression == 2 {
			data = palmFixture(h, first, []byte{0x80, 0x18})
			if err := parseBookMOBIReader(bytes.NewReader(data), int64(len(data)), &parsedEbook{}); err != errInvalidMOBI {
				t.Fatalf("cross-record back-reference: %v", err)
			}
		}
	}
}

func TestBookMOBIHybridAndPalmDOC(t *testing.T) {
	a := syntheticMOBIRecords(t, false)
	b := syntheticMOBIRecords(t, true)
	a[1] = []byte("not selected")
	img := image.NewPaletted(image.Rect(0, 0, 2, 2), color.Palette{color.White, color.Black})
	var buf bytes.Buffer
	if err := gif.Encode(&buf, img, nil); err != nil {
		t.Fatal(err)
	}
	a[3] = buf.Bytes()
	hybrid := palmFixture(append(append(a, []byte("BOUNDARY")), b[:7]...)...)
	p, err := parseUploadedBook(t.Context(), ".mobi", hybrid)
	if err != nil || len(p.chapters) != 2 || len(p.cover) == 0 {
		t.Fatal(err, p.chapters)
	}
	for _, compression := range []int{1, 2} {
		hdr := mobiFixtureHeader(6, compression, 9, 0)[:16]
		text := []byte("abcabcabc")
		if compression == 2 {
			text = []byte{'a', 'b', 'c', 0x80, 0x1b}
		}
		pdb := palmFixture(hdr, text)
		copy(pdb[60:], "TEXtREAd")
		copy(pdb, "Palm Book")
		p, err = parseUploadedBook(t.Context(), ".mobi", pdb)
		if err != nil || p.title != "Palm Book" || p.chapters[0].Blocks[0].Text != "abcabcabc" {
			t.Fatal(err, p.chapters)
		}
	}
}

func TestBookMOBINCXAndEncoding(t *testing.T) {
	text := []byte("<p>caf\xe9</p><p>fin</p>")
	h := mobiFixtureHeader(6, 1, len(text), -1)[:280]
	binary.BigEndian.PutUint32(h[28:], 1252)
	binary.BigEndian.PutUint32(h[128:], 0)
	binary.BigEndian.PutUint32(h[244:], 2)
	binary.BigEndian.PutUint16(h[242:], 3)
	meta, rows := mobiFixtureIndex([]byte{1, 1, 1, 0, 3, 1, 2, 0, 0, 0, 0, 1}, []byte{1, 'a', 3, 128, 128}, []byte{1, 'b', 3, 139, 132})
	binary.BigEndian.PutUint32(meta[52:], 1)
	fixture := palmFixture(h, append(text, 0, 0x82, 0x82), meta, rows, []byte("\x83One\x83Two"))
	copy(fixture, "Sommaire")
	p, err := parseUploadedBook(t.Context(), ".mobi", fixture)
	if err != nil || p.title != "Sommaire" || len(p.chapters) != 2 || p.chapters[0].Title != "One" || p.chapters[1].Title != "Two" || p.chapters[0].Blocks[0].Text != "café" {
		t.Fatal(err, p.chapters)
	}
}

// Exercise both ebook carriers through the same publication, reader and
// assistant contracts. A private caller must never see even the cached asset.
func TestBookMOBIReaderAndArchive(t *testing.T) {
	for _, ext := range []string{".mobi", ".azw3"} {
		t.Run(ext, func(t *testing.T) {
			s, mux := readerTestServer(t)
			ctx := t.Context()
			if _, err := s.db.Exec(ctx, `INSERT INTO book_libraries(id,name) VALUES('lib','Library');
   INSERT INTO book_library_grants(library_id,user_id,role) VALUES('lib','owner','manager')`); err != nil {
				t.Fatal(err)
			}
			upload := func(data []byte, status int) object {
				t.Helper()
				var payload bytes.Buffer
				form := multipart.NewWriter(&payload)
				if err := form.WriteField("library_id", "lib"); err != nil {
					t.Fatal(err)
				}
				file, err := form.CreateFormFile("file", "book"+ext)
				if err != nil {
					t.Fatal(err)
				}
				if _, err = file.Write(data); err != nil {
					t.Fatal(err)
				}
				if err = form.Close(); err != nil {
					t.Fatal(err)
				}
				req := httptest.NewRequest("POST", "/api/v1/books", &payload)
				req.Header.Set("Content-Type", form.FormDataContentType())
				req.Header.Set("X-Wildstring-Client", "web")
				req.AddCookie(&http.Cookie{Name: cookieName, Value: "owner"})
				w := httptest.NewRecorder()
				mux.ServeHTTP(w, req)
				return bookResponse(t, w, status)
			}
			fixture := syntheticMOBI(t, ext == ".azw3")
			drm := bytes.Clone(fixture)
			binary.BigEndian.PutUint16(drm[mobiUint(drm, 78)+12:], 1)
			if doc := upload(drm, 422); doc["detail"] != "drm_protected_ebook" {
				t.Fatal(doc)
			}
			id := upload(fixture, 201)["id"].(string)
			path := "books/" + id
			get := func(suffix string) object {
				t.Helper()
				return bookResponse(t, bookAPI(mux, "owner", "GET", path+suffix, nil), 200)
			}
			if doc := get("/metadata"); doc["has_cover"] != true || doc["description"] != "简介" || doc["published_year"] != 2024.0 || doc["source_published_date"] != "2024-03-01" || doc["isbn13"] != "9781234567890" || len(remoteItems(doc["authors"])) != 2 {
				t.Fatal(doc)
			}
			manifest := get("/ebook/manifest")
			if manifest["format"] != ext[1:] || len(remoteItems(manifest["chapters"])) != 2 {
				t.Fatal(manifest)
			}
			blocks := remoteItems(get("/ebook/chapters/0")["blocks"])
			if len(blocks) != 3 || remoteObject(blocks[1])["text"] != "EchoEcho 云雀。" {
				t.Fatal(blocks)
			}
			imagePath := "/ebook/assets/" + remoteObject(blocks[2])["image_key"].(string)
			for _, suffix := range []string{"/cover", imagePath} {
				w := bookAPI(mux, "owner", "GET", path+suffix, nil)
				if _, err := jpeg.Decode(w.Body); w.Code != 200 || err != nil {
					t.Fatal(suffix, w.Code, err)
				}
				bookResponse(t, bookAPI(mux, "listener", "GET", path+suffix, nil), 404)
			}
			download := bookAPI(mux, "owner", "GET", path+"/ebook/download", nil)
			if download.Code != 200 || !bytes.Equal(download.Body.Bytes(), fixture) || download.Header().Get("Content-Type") != bookContentType(ext) {
				t.Fatal(download.Code, download.Header())
			}
			if hits := remoteItems(get("/ebook/search?q=云雀")["items"]); len(hits) != 2 || remoteObject(hits[0])["char_offset"] != 9.0 {
				t.Fatal(hits)
			}
			if recall := get("/ebook/recall?q=云雀&spine_index=1&block_index=1&char_offset=0"); recall["total_before"] != 1.0 || remoteObject(recall["first_mention"])["chapter_title"] != "章一" {
				t.Fatal(recall)
			}
			req := httptest.NewRequestWithContext(ctx, "GET", "/", nil)
			owner := user{ID: "owner", Profile: "owner"}
			listener := user{ID: "listener", Profile: "user"}
			query := json.RawMessage(`{"q":"云雀","kinds":["ebook"]}`)
			if _, err := s.agentSearchArchive(req, owner, query, []string{"library:read"}); err != failure(403, "permission_required") {
				t.Fatal(err)
			}
			for _, u := range []user{owner, listener} {
				hits, err := s.agentSearchArchive(req, u, query, []string{"library:read", "books:text"})
				if err != nil {
					t.Fatal(err)
				}
				doc, err := s.agentBookText(req, u, json.RawMessage(fmt.Sprintf(`{"book_id":%q,"kind":"ebook","index":0}`, id)))
				if u.ID == "owner" {
					if len(hits.Items) != 2 || hits.Items[0]["book_id"] != id || err != nil || !strings.Contains(fmt.Sprint(doc), "EchoEcho 云雀。") {
						t.Fatal(hits, doc, err)
					}
				} else if len(hits.Items) != 0 || err != failure(404, "book_not_found") {
					t.Fatal(hits, doc, err)
				}
			}
			var bookPath, bookSHA string
			if err := s.db.QueryRow(ctx, `SELECT path, sha256 FROM books WHERE id=$1`, id).Scan(&bookPath, &bookSHA); err != nil {
				t.Fatal(err)
			}
			tx, err := s.db.Begin(ctx)
			if err != nil {
				t.Fatal(err)
			}
			defer tx.Rollback(ctx)
			if err = (embeddingBook{id: id, library: "lib", path: bookPath, sha: bookSHA}).stage(ctx, tx, nil); err != nil {
				t.Fatal(err)
			}
			var count int
			if err = tx.QueryRow(ctx, `SELECT count(*) FROM book_embeddings WHERE book_id=$1 AND kind='text' AND content LIKE '%云雀%'`, id).Scan(&count); err != nil || count != 2 {
				t.Fatal(count, err)
			}
		})
	}
}

func TestBookMOBIScanAndRepair(t *testing.T) {
	s, mux := readerTestServer(t)
	for _, mode := range []string{"copy", "hardlink"} {
		src := t.TempDir()
		ctx := t.Context()
		for _, stmt := range []string{
			`INSERT INTO book_libraries(id,name,storage_mode) VALUES ($1,$1,$1)`,
			`INSERT INTO book_library_grants(library_id,user_id,role) VALUES ($1,'owner','manager')`,
		} {
			if _, err := s.db.Exec(ctx, stmt, mode); err != nil {
				t.Fatal(err)
			}
		}
		if _, err := s.db.Exec(ctx, `INSERT INTO book_sources(id,library_id,root) VALUES($1,$1,$2)`, mode, src); err != nil {
			t.Fatal(err)
		}
		for _, ext := range []string{".MOBI", ".AZW3"} {
			if err := os.WriteFile(filepath.Join(src, "sample"+ext), syntheticMOBI(t, ext == ".AZW3"), 0600); err != nil {
				t.Fatal(err)
			}
		}
		for _, action := range []string{"scan", "repair"} {
			doc := bookResponse(t, bookAPI(mux, "owner", "POST", "book-libraries/"+mode+"/"+action, nil), 200)
			if doc["errors"] != 0.0 || doc["scanned_files"] != 2.0 || action == "scan" && doc["added_books"] != 2.0 {
				t.Fatal(doc)
			}
		}
		for _, ext := range []string{".MOBI", ".AZW3"} {
			var path string
			if err := s.db.QueryRow(ctx, `SELECT path FROM books WHERE library_id=$1 AND path LIKE $2 AND cover_path IS NOT NULL AND spine_count=2`, mode, "%"+strings.ToLower(ext)).Scan(&path); err != nil {
				t.Fatal(err)
			}
			original, err := os.Stat(filepath.Join(src, "sample"+ext))
			if err != nil {
				t.Fatal(err)
			}
			managed, err := s.media.Stat(path)
			if err != nil || os.SameFile(original, managed) != (mode == "hardlink") {
				t.Fatal(mode, ext, path, err)
			}
		}
	}
}

func TestBookMOBIHardeningAndSinglePool(t *testing.T) {
	// Single-connection pool trace: upload, scan, share publish with embedded cover,
	// asset fetch without reading chapters, and stageNextEmbeddingBook indexing MOBI text.
	ctx, fixture := isolatedContractServer(t)
	poolTrace := &serialPoolTrace{t: t}
	var chapterReads atomic.Int64
	config := fixture.db.Config()
	config.MaxConns = 1
	config.ConnConfig.Tracer = &mobiCombinedTracer{pool: poolTrace, chapterReads: &chapterReads}
	db, err := pgxpool.NewWithConfig(ctx, config)
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	s := &server{db: db, media: fixture.media}
	mux := http.NewServeMux()
	s.registerBooks(mux)

	if _, err := db.Exec(ctx, `INSERT INTO users(id,username,password_hash,profile) VALUES('owner','owner','x','owner');
		INSERT INTO sessions(token_hash,user_id,expires_at) VALUES($1,'owner',now()+interval '1 hour');
		INSERT INTO book_libraries(id,name,storage_mode) VALUES('lib','Books','copy'),('scanlib','Scan','copy');
		INSERT INTO book_library_grants(library_id,user_id,role) VALUES('lib','owner','manager'),('scanlib','owner','manager');
		INSERT INTO transcription_workers(id,owner_user_id,name,token_prefix,token_hash) VALUES('node','owner','Unit','mock','mock');
		INSERT INTO worker_book_libraries VALUES('node','lib')`,
		pgx.QueryExecModeSimpleProtocol, tokenHash("owner")); err != nil {
		t.Fatal(err)
	}

	mobiBytes := syntheticMOBI(t, false)
	var body bytes.Buffer
	mw := multipart.NewWriter(&body)
	_ = mw.WriteField("library_id", "lib")
	part, err := mw.CreateFormFile("file", "single-pool.mobi")
	if err != nil {
		t.Fatal(err)
	}
	if _, err := part.Write(mobiBytes); err != nil {
		t.Fatal(err)
	}
	_ = mw.Close()
	req := httptest.NewRequest("POST", "/api/v1/books", &body)
	req.Header.Set("Content-Type", mw.FormDataContentType())
	req.Header.Set("X-Wildstring-Client", "web")
	req.AddCookie(&http.Cookie{Name: cookieName, Value: "owner"})
	rec := httptest.NewRecorder()
	mux.ServeHTTP(rec, req)
	uploaded := bookResponse(t, rec, 201)
	bookID := stringField(uploaded, "id")

	// Asset fetch must return 200 JPEG and must NOT query the chapters column.
	chapterReads.Store(0)
	assetReq := httptest.NewRequest("GET", "/api/v1/books/"+bookID+"/ebook/assets/0.jpg", nil)
	assetReq.Header.Set("X-Wildstring-Client", "web")
	assetReq.AddCookie(&http.Cookie{Name: cookieName, Value: "owner"})
	assetRec := httptest.NewRecorder()
	mux.ServeHTTP(assetRec, assetReq)
	if assetRec.Code != 200 || assetRec.Header().Get("Content-Type") != "image/jpeg" {
		t.Fatalf("expected 200 JPEG asset, got %d %s", assetRec.Code, assetRec.Header().Get("Content-Type"))
	}
	if got := chapterReads.Load(); got != 0 {
		t.Fatalf("bookEbookAsset must not read chapters column, saw %d queries referencing chapters", got)
	}

	// Scan with embedded cover on MaxConns=1.
	srcDir := t.TempDir()
	if err := os.WriteFile(filepath.Join(srcDir, "scanned.azw3"), syntheticMOBI(t, true), 0600); err != nil {
		t.Fatal(err)
	}
	if _, err := db.Exec(ctx, `INSERT INTO book_sources(id,library_id,root) VALUES('src','scanlib',$1)`, srcDir); err != nil {
		t.Fatal(err)
	}
	scanDoc := bookResponse(t, bookAPI(mux, "owner", "POST", "book-libraries/scanlib/scan", nil), 200)
	if scanDoc["errors"] != 0.0 || scanDoc["added_books"] != 1.0 {
		t.Fatalf("unexpected scan result: %v", scanDoc)
	}

	// Share publish with embedded cover on MaxConns=1.
	parsed, err := parseUploadedBook(ctx, ".mobi", mobiBytes)
	if err != nil {
		t.Fatal(err)
	}
	rel := "books/lib/shared-mobi.mobi"
	if err := s.media.MkdirAll(filepath.Dir(rel), 0700); err != nil {
		t.Fatal(err)
	}
	if err := s.media.WriteFile(rel, mobiBytes, 0600); err != nil {
		t.Fatal(err)
	}
	tx, err := db.Begin(ctx)
	if err != nil {
		t.Fatal(err)
	}
	sub := mediaSubmission{
		Kind: "book", LibraryID: "lib", SubmitterID: "owner", Title: parsed.title,
		Path: rel, Data: object{"authors": parsed.authors, "sha256": parsed.digest},
	}
	if _, err := s.publishSharedBook(ctx, tx, sub); err != nil {
		_ = tx.Rollback(ctx)
		t.Fatalf("publishSharedBook failed on MaxConns=1: %v", err)
	}
	if err := tx.Commit(ctx); err != nil {
		t.Fatal(err)
	}

	// End-to-end semantic indexing via stageNextEmbeddingBook must index MOBI text and flip content_indexed.
	if staged, err := s.stageNextEmbeddingBook(ctx, "node"); err != nil || !staged {
		t.Fatalf("stageNextEmbeddingBook failed: staged=%v err=%v", staged, err)
	}
	var count int
	var contentIndexed bool
	if err := db.QueryRow(ctx, `SELECT (SELECT count(*) FROM book_embeddings WHERE book_id=$1 AND kind='text' AND content LIKE '%云雀%'), content_indexed FROM books WHERE id=$1`, bookID).Scan(&count, &contentIndexed); err != nil {
		t.Fatal(err)
	}
	if count != 2 || !contentIndexed {
		t.Fatalf("expected 2 MOBI text chunks and content_indexed=true, got count=%d indexed=%v", count, contentIndexed)
	}
}

type mobiCombinedTracer struct {
	pool         *serialPoolTrace
	chapterReads *atomic.Int64
}

func (tr *mobiCombinedTracer) TraceAcquireStart(ctx context.Context, p *pgxpool.Pool, d pgxpool.TraceAcquireStartData) context.Context {
	return tr.pool.TraceAcquireStart(ctx, p, d)
}
func (tr *mobiCombinedTracer) TraceAcquireEnd(ctx context.Context, p *pgxpool.Pool, d pgxpool.TraceAcquireEndData) {
	tr.pool.TraceAcquireEnd(ctx, p, d)
}
func (tr *mobiCombinedTracer) TraceQueryStart(ctx context.Context, c *pgx.Conn, d pgx.TraceQueryStartData) context.Context {
	if strings.Contains(strings.ToLower(d.SQL), "chapters") {
		tr.chapterReads.Add(1)
	}
	return tr.pool.TraceQueryStart(ctx, c, d)
}
func (tr *mobiCombinedTracer) TraceQueryEnd(ctx context.Context, c *pgx.Conn, d pgx.TraceQueryEndData) {
	tr.pool.TraceQueryEnd(ctx, c, d)
}

// Mutating complete books reaches offsets and compressed records that
// arbitrary input rarely reaches past the PalmDB signature.
func FuzzBookMOBI(f *testing.F) {
	f.Add(syntheticMOBI(f, false))
	f.Add(syntheticMOBI(f, true))
	f.Fuzz(func(t *testing.T, data []byte) {
		if _, err := parseUploadedBook(t.Context(), ".mobi", data); err != nil && err != failure(413, "ebook_too_large") {
			if e, ok := err.(apiError); !ok || e.status != 422 {
				t.Fatalf("unstructured rejection: %v", err)
			}
		}
	})
}
