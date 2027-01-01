package main

import (
	"bytes"
	"context"
	"crypto/sha256"
	"errors"
	"fmt"
	"io"
	"mime/multipart"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"testing"
)

// A multipart file may be backed by memory or by a section of a temporary
// file. Parsing must not affect the bytes subsequently published and hashed.
func TestStreamedBookUpload(t *testing.T) {
	s, mux := readerTestServer(t)
	if _, err := s.db.Exec(t.Context(), `INSERT INTO book_libraries(id,name) VALUES('lib','Books');
 INSERT INTO book_library_grants(library_id,user_id,role) VALUES('lib','owner','manager')`); err != nil {
		t.Fatal(err)
	}
	temp := t.TempDir()
	t.Setenv("TMPDIR", temp)
	for _, tc := range []struct {
		ext   string
		data  []byte
		title string
		cover bool
	}{
		{".epub", syntheticEPUB(t, nil), "第一章", false},
		{".mobi", syntheticMOBI(t, false), "章一", true},
		{".azw3", syntheticMOBI(t, true), "章一", true},
		{".txt", append(bytes.Repeat([]byte(" "), 8<<20), []byte("第一章\r\n春风")...), "第一章", false},
	} {
		t.Run(tc.ext, func(t *testing.T) {
			var buf bytes.Buffer
			form := multipart.NewWriter(&buf)
			part, err := form.CreateFormFile("file", "sample"+tc.ext)
			if err != nil {
				t.Fatal(err)
			}
			if _, err = part.Write(tc.data); err != nil {
				t.Fatal(err)
			}
			if err = form.Close(); err != nil {
				t.Fatal(err)
			}
			req := httptest.NewRequest("POST", "/api/v1/books?library_id=lib", &buf)
			req.Header.Set("Content-Type", form.FormDataContentType())
			req.Header.Set("X-Wildstring-Client", "web")
			req.AddCookie(&http.Cookie{Name: cookieName, Value: "owner"})
			w := httptest.NewRecorder()
			mux.ServeHTTP(w, req)
			id := bookResponse(t, w, 201)["id"]
			var name, digest, title string
			var size int
			var cover bool
			if err := s.db.QueryRow(t.Context(), `SELECT path,sha256,ebook_bytes,chapters->0->>'title',cover_path IS NOT NULL FROM books WHERE id=$1`, id).Scan(&name, &digest, &size, &title, &cover); err != nil {
				t.Fatal(err)
			}
			if digest != fmt.Sprintf("%x", sha256.Sum256(tc.data)) || size != len(tc.data) || title != tc.title || cover != tc.cover {
				t.Fatalf("stored %s %d %q cover=%v", digest, size, title, cover)
			}
			file, err := s.media.Open(name)
			if err != nil {
				t.Fatal(err)
			}
			defer file.Close()
			h := sha256.New()
			if _, err := io.Copy(h, file); err != nil || fmt.Sprintf("%x", h.Sum(nil)) != digest {
				t.Fatalf("published hash mismatch: %v", err)
			}
			if entries, err := os.ReadDir(temp); err != nil || len(entries) != 0 {
				t.Fatalf("temporary files %v: %v", entries, err)
			}
		})
	}
}

func TestEbookCopyLimitsAndCleanup(t *testing.T) {
	for _, ext := range []string{".mobi", ".azw3", ".txt", ".epub", ".pdf"} {
		want := int64(256 << 20)
		if ext == ".mobi" || ext == ".azw3" {
			want = 64 << 20
		}
		if ebookLimit(ext) != want {
			t.Fatalf("%s limit %d", ext, ebookLimit(ext))
		}
	}
	ctx, cancel := context.WithCancel(t.Context())
	cancel()
	if _, _, err := copyEbook(ctx, ".epub", io.Discard, bytes.NewReader(nil)); !errors.Is(err, context.Canceled) {
		t.Fatal(err)
	}

	// A rejected scan must remove its snapshot, including on copy fallback.
	_, s := isolatedContractServer(t)
	if _, err := s.db.Exec(t.Context(), `INSERT INTO book_libraries(id,name) VALUES('shelf','Shelf')`); err != nil {
		t.Fatal(err)
	}
	source, err := os.OpenRoot(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	defer source.Close()
	if err = source.WriteFile("bad.epub", []byte("bad"), 0600); err != nil {
		t.Fatal(err)
	}
	req := httptest.NewRequest("POST", "/", nil)
	_, _, err = s.scanBookEbook(req, "shelf", bookSource{}, source, ".", bookScanFile{name: "bad.epub", size: 3}, false, false, "")
	if err != failure(422, "invalid_epub") {
		t.Fatal(err)
	}
	if entries, err := os.ReadDir(filepath.Join(s.media.Name(), "books", "shelf")); err != nil || len(entries) != 0 {
		t.Fatalf("scan leaked %v: %v", entries, err)
	}
}

// A padded ZIP keeps the decoded chapter tree constant as the original grows.
func BenchmarkEbookSnapshot(b *testing.B) {
	archive := syntheticEPUB(b, nil)
	for _, mb := range []int64{1, 64, 256} {
		b.Run(fmt.Sprintf("%dMiB", mb), func(b *testing.B) {
			f, err := os.CreateTemp(b.TempDir(), "*.epub")
			if err != nil {
				b.Fatal(err)
			}
			defer f.Close()
			size := mb << 20
			if _, err = f.WriteAt(archive, size-int64(len(archive))); err != nil {
				b.Fatal(err)
			}
			b.ReportAllocs()
			b.SetBytes(size)
			for b.Loop() {
				n, _, err := copyEbook(b.Context(), ".epub", nil, io.NewSectionReader(f, 0, size))
				if err != nil {
					b.Fatal(err)
				}
				if _, err = parseEbookContent(b.Context(), ".epub", f, n); err != nil {
					b.Fatal(err)
				}
			}
		})
	}
}
