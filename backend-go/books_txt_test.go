package main

import (
	"bytes"
	"image"
	"image/color"
	"image/jpeg"
	"strings"
	"testing"

	"golang.org/x/text/encoding/simplifiedchinese"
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
