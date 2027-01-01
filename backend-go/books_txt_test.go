package main

import (
	"bytes"
	"image"
	"image/color"
	"image/jpeg"
	"io"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"golang.org/x/text/encoding"
	"golang.org/x/text/encoding/simplifiedchinese"
	"golang.org/x/text/encoding/traditionalchinese"
	"golang.org/x/text/encoding/unicode"
)

func TestBookTXTChaptersAndEncodings(t *testing.T) {
	raw := "前言说明\n第一卷 开始\n正文第一行\nChapter 2: Next\nsecond line\n"
	gb, err := simplifiedchinese.GB18030.NewEncoder().Bytes([]byte(raw))
	if err != nil {
		t.Fatal(err)
	}
	utf16, err := unicode.UTF16(unicode.LittleEndian, unicode.UseBOM).NewEncoder().Bytes([]byte(raw))
	if err != nil {
		t.Fatal(err)
	}
	for _, input := range [][]byte{[]byte(raw), gb, utf16} {
		chapters, err := parseBookTXT(input)
		if err != nil {
			t.Fatal(err)
		}
		if len(chapters) != 3 || chapters[0].Level != 0 || chapters[1].Level != 2 || chapters[2].Level != 3 || chapters[1].Blocks[1].Text != "正文第一行" {
			t.Fatalf("chapters: %+v", chapters)
		}
	}
	chunks, err := parseBookTXT([]byte(strings.Repeat("字", 12001)))
	if err != nil || len(chunks) != 2 || chunks[0].Blocks[0].CharLen != 12000 || chunks[1].Blocks[0].CharLen != 1 {
		t.Fatalf("split: %+v %v", chunks, err)
	}
	if _, err := parseBookTXT([]byte(" \n")); err == nil {
		t.Fatal("empty text accepted")
	}
	if _, err := parseBookTXT(append([]byte("ID3"), bytes.Repeat([]byte{0}, 10)...)); err == nil {
		t.Fatal("audio accepted")
	}
}
func TestBookCoverEXIFOrientation(t *testing.T) {
	source := image.NewRGBA(image.Rect(0, 0, 3, 2))
	source.Set(0, 0, color.RGBA{R: 255, A: 255})
	var encoded bytes.Buffer
	if err := jpeg.Encode(&encoded, source, nil); err != nil {
		t.Fatal(err)
	}
	tiff := []byte{'I', 'I', 42, 0, 8, 0, 0, 0, 1, 0, 0x12, 1, 3, 0, 1, 0, 0, 0, 6, 0, 0, 0, 0, 0, 0, 0}
	payload := append([]byte("Exif\x00\x00"), tiff...)
	segment := []byte{0xff, 0xe1, 0, byte(len(payload) + 2)}
	segment = append(segment, payload...)
	raw := encoded.Bytes()
	rotated := append(append(append([]byte{}, raw[:2]...), segment...), raw[2:]...)
	got, err := normalizeBookImage(rotated, 24_000_000)
	if err != nil {
		t.Fatal(err)
	}
	cfg, _, err := image.DecodeConfig(bytes.NewReader(got))
	if err != nil || cfg.Width != 2 || cfg.Height != 3 {
		t.Fatalf("orientation: %+v %v", cfg, err)
	}
}

type bookReadStats struct {
	io.ReaderAt
	largest int
	total   int
}

func (r *bookReadStats) ReadAt(p []byte, off int64) (int, error) {
	r.largest = max(r.largest, len(p))
	n, err := r.ReaderAt.ReadAt(p, off)
	r.total += n
	return n, err
}

func TestBookTXTStreamEncodingBoundaries(t *testing.T) {
	// Split multibyte characters or a UTF-16 surrogate pair across a 4 KiB read.
	for _, tc := range []struct {
		name    string
		enc     encoding.Encoding
		padding int
		body    string
	}{
		{"UTF8", encoding.Nop, 4095, "😀新書"},
		{"UTF16LE", unicode.UTF16(unicode.LittleEndian, unicode.UseBOM), 2046, "😀新書"},
		{"UTF16BE", unicode.UTF16(unicode.BigEndian, unicode.UseBOM), 2046, "😀新書"},
		{"GB18030", simplifiedchinese.GB18030, 4095, "😀新書"},
		// The Big5 comma (A1 41) forces fallback from GB18030.
		{"Big5", traditionalchinese.Big5, 4095, "，新書。"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			text := strings.Repeat(" ", tc.padding) + tc.body + "\r\n第一卷\r\n新書"
			data, err := tc.enc.NewEncoder().Bytes([]byte(text))
			if err != nil {
				t.Fatal(err)
			}
			chapters, err := parseBookTXTReader(bytes.NewReader(data), int64(len(data)))
			if err != nil || len(chapters) != 2 || chapters[0].Blocks[0].Text != tc.body ||
				chapters[1].Level != 2 || chapters[1].Title != "第一卷" || chapters[1].Blocks[1].Text != "新書" {
				t.Fatalf("chapters: %+v %v", chapters, err)
			}
			if preview, err := decodeBookTXT(data); err != nil || preview != text {
				t.Fatalf("preview mismatch: %v", err)
			}
		})
	}
}

func TestBookTXTStreamLongLines(t *testing.T) {
	first := strings.Repeat("字", 11999) + "\t"
	second := "　" + strings.Repeat("😀", 11999)
	// A continuation starting like a heading is still part of the same paragraph.
	text := "\ufeff　" + first + second + "第二卷" + strings.Repeat(" ", 24000) + "\r\n下行\r\n第一部"
	src := &bookReadStats{ReaderAt: strings.NewReader(text)}
	chapters, err := parseBookTXTReader(src, int64(len(text)))
	if err != nil || len(chapters) != 4 {
		t.Fatalf("chapters: %d, err: %v", len(chapters), err)
	}
	if src.largest > 64<<10 {
		t.Fatalf("large TXT read: %d", src.largest)
	}
	for i, want := range []string{first, second, "第二卷"} {
		got := chapters[i].Blocks[0]
		if got.Text != want || got.CharLen != len([]rune(want)) || got.Tag != "p" || chapters[i].Level != 0 {
			t.Fatalf("bad continuation at %d: %s (%d chars)", i, got.Tag, got.CharLen)
		}
	}
	if chapters[2].Blocks[1].Text != "下行" || chapters[2].Blocks[1].BlockIndex != 1 ||
		chapters[3].Title != "第一部" || chapters[3].Level != 1 {
		t.Fatalf("bad line boundary: %+v", chapters[2:])
	}
}

func TestBookTXTStreamHeadingLevels(t *testing.T) {
	input := "第" + strings.Repeat("一", 12000) + "部\nVolume 2\nPART 3\n尾声"
	chapters, err := parseBookTXTReader(strings.NewReader(input), int64(len(input)))
	if err != nil || len(chapters) != 5 {
		t.Fatalf("chapters: %d, err: %v", len(chapters), err)
	}
	for i, level := range []int{1, 0, 2, 1, 3} {
		if chapters[i].Level != level {
			t.Fatalf("level %d at chapter %d, want %d", chapters[i].Level, i, level)
		}
	}
}

func TestBookTXTStreamRejectsInvalid(t *testing.T) {
	if _, err := parseBookTXTReader(strings.NewReader("short source"), 100); err != io.ErrUnexpectedEOF {
		t.Fatalf("truncated source: %v", err)
	}
	for _, tc := range []struct{ input, code string }{
		{"RIFF1234WAVE", "audio_upload_forbidden"},
		{"1234ftypxxxx", "audio_upload_forbidden"},
		{"\xff\xfeA\x00B", "ebook_encoding_unsupported"},
		{"\ufeff\r\n", "ebook_empty"},
		{"有效的文字\x00", "ebook_encoding_unsupported"},
		{"x\ufffd", "ebook_encoding_unsupported"},
		{strings.Repeat("a", 65536) + "\x81", "ebook_encoding_unsupported"},
	} {
		chapters, err := parseBookTXTReader(strings.NewReader(tc.input), int64(len(tc.input)))
		if err != failure(422, tc.code) || len(chapters) != 0 {
			t.Errorf("expected %s, got %v and %d chapters", tc.code, err, len(chapters))
		}
	}
}

func TestBookCoverStreamLimits(t *testing.T) {
	var buf bytes.Buffer
	if err := jpeg.Encode(&buf, image.NewRGBA(image.Rect(0, 0, 3, 2)), nil); err != nil {
		t.Fatal(err)
	}
	root, err := os.OpenRoot(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	defer root.Close()
	path := filepath.Join(root.Name(), "cover.jpg")
	if err := os.WriteFile(path, buf.Bytes(), 0600); err != nil {
		t.Fatal(err)
	}
	if err := os.Truncate(path, 64<<20+1); err != nil {
		t.Fatal(err)
	}
	if name, err := importBookCover(root, root, "lib", "."); err != nil || name != "" {
		t.Fatalf("oversized cover accepted: %q %v", name, err)
	}
	if err := os.Truncate(path, 64<<20); err != nil {
		t.Fatal(err)
	}
	if name, err := importBookCover(root, root, "lib", "."); err != nil || name == "" {
		t.Fatalf("cover at limit rejected: %q %v", name, err)
	}
	file, err := os.Open(path)
	if err != nil {
		t.Fatal(err)
	}
	defer file.Close()
	src := &bookReadStats{ReaderAt: file}
	if _, err := normalizeBookImageReader(src, 64<<20, 5, false); err == nil {
		t.Fatal("pixel limit ignored")
	}
	if _, err := normalizeBookImageReader(src, 64<<20, 6, false); err != nil {
		t.Fatal(err)
	}
	if src.total > 64<<10 {
		t.Fatalf("unnecessary bytes read after the JPEG: %d", src.total)
	}
}

func TestBookTXTIntakePreview(t *testing.T) {
	root, err := os.OpenRoot(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	defer root.Close()
	preview := "簡介\n" + strings.Repeat("字", 797)
	for _, suffix := range []string{"更多", "更多\r\n第一章"} {
		data, err := unicode.UTF16(unicode.BigEndian, unicode.UseBOM).NewEncoder().Bytes([]byte("　簡介\r\n" + strings.Repeat("字", 797) + suffix))
		if err != nil {
			t.Fatal(err)
		}
		if err = root.WriteFile("preview.txt", data, 0600); err != nil {
			t.Fatal(err)
		}
		item := bookScanFile{name: "preview.txt", size: int64(len(data))}
		want := preview
		if suffix != "更多" {
			want = "" // Headings past the preview limit still admit the file.
		}
		if got := skippedBookText(root, item, true); got != want {
			t.Fatalf("preview for suffix %q: %q", suffix, got)
		}
	}
	if err := root.WriteFile("source.txt", []byte("note"), 0600); err != nil {
		t.Fatal(err)
	}
	if err := root.Symlink("source.txt", "link.txt"); err != nil {
		t.Fatal(err)
	}
	if got := skippedBookText(root, bookScanFile{name: "link.txt", size: 4}, true); got != "" {
		t.Fatalf("read linked TXT: %q", got)
	}
}
