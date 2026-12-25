package main

import (
	"bytes"
	"fmt"
	"regexp"
	"strings"
	"unicode/utf8"

	"golang.org/x/text/encoding/simplifiedchinese"
	"golang.org/x/text/encoding/traditionalchinese"
	"golang.org/x/text/encoding/unicode"
)

var bookTXTHeading = regexp.MustCompile(`(?i)^(?:第[〇零一二三四五六七八九十百千万两0-9０-９]+([季部篇卷册章节回话幕])|(?:season|part|volume|book|chapter)\s+[0-9]+)(?:[\s:：、.．—-]*[^。！？!?]{0,60})?$`)
var bookTXTSpecial = regexp.MustCompile(`^(?:序章|序言|楔子|引子|前言|尾声|后记|番外)(?:[：:、 0-9][^。！？!?]{0,40})?$`)

func isBookAudioSuffix(ext string) bool {
	switch ext {
	case ".mp3", ".m4a", ".m4b", ".flac", ".ogg", ".opus", ".aac", ".wav", ".mp4", ".webm", ".wma", ".aiff", ".aif", ".ape", ".wv", ".caf", ".mka", ".dsf", ".dff":
		return true
	}
	return false
}
func bookAudioHeader(data []byte) bool {
	if bytes.HasPrefix(data, []byte{0xff, 0xfe}) || bytes.HasPrefix(data, []byte{0xfe, 0xff}) {
		return false
	}
	return bytes.HasPrefix(data, []byte("ID3")) || bytes.HasPrefix(data, []byte("fLaC")) || bytes.HasPrefix(data, []byte("OggS")) || (len(data) >= 12 && ((string(data[:4]) == "RIFF" && (string(data[8:12]) == "WAVE" || string(data[8:12]) == "AVI ")) || string(data[4:8]) == "ftyp")) || (len(data) >= 4 && data[0] == 0xff && (data[1]&0xe0) == 0xe0 && (data[2]&0xf0) != 0 && (data[2]&0xf0) != 0xf0)
}
func bookTXTLevel(line string) int {
	m := bookTXTHeading.FindStringSubmatch(line)
	if m != nil {
		if m[1] == "季" || m[1] == "部" || m[1] == "篇" || strings.HasPrefix(strings.ToLower(line), "season") || strings.HasPrefix(strings.ToLower(line), "part") {
			return 1
		}
		if m[1] == "卷" || m[1] == "册" || strings.HasPrefix(strings.ToLower(line), "volume") || strings.HasPrefix(strings.ToLower(line), "book") {
			return 2
		}
		return 3
	}
	if bookTXTSpecial.MatchString(line) {
		return 3
	}
	return 0
}
func decodeBookTXT(data []byte) (string, error) {
	if bookAudioHeader(data) {
		return "", failure(422, "audio_upload_forbidden")
	}
	var text string
	if bytes.HasPrefix(data, []byte{0xff, 0xfe}) || bytes.HasPrefix(data, []byte{0xfe, 0xff}) {
		decoded, err := unicode.UTF16(unicode.LittleEndian, unicode.ExpectBOM).NewDecoder().Bytes(data)
		if err != nil {
			return "", failure(422, "ebook_encoding_unsupported")
		}
		text = string(decoded)
	} else if utf8.Valid(data) {
		text = strings.TrimPrefix(string(data), "\ufeff")
	} else {
		decoded, err := simplifiedchinese.GB18030.NewDecoder().Bytes(data)
		if err != nil || strings.ContainsRune(string(decoded), '�') {
			decoded, err = traditionalchinese.Big5.NewDecoder().Bytes(data)
		}
		if err != nil || strings.ContainsRune(string(decoded), '�') {
			return "", failure(422, "ebook_encoding_unsupported")
		}
		text = string(decoded)
	}
	if strings.ContainsRune(text, 0) || strings.ContainsRune(text, '�') {
		return "", failure(422, "ebook_encoding_unsupported")
	}
	return text, nil
}
func parseBookTXT(data []byte) ([]bookChapter, error) {
	text, err := decodeBookTXT(data)
	if err != nil {
		return nil, err
	}
	chapters := []bookChapter{}
	current := bookChapter{Blocks: []bookBlock{}}
	chars := 0
	flush := func() {
		if len(current.Blocks) == 0 {
			return
		}
		if current.Title == "" {
			current.Title = fmt.Sprintf("第 %d 段", len(chapters)+1)
		}
		chapters = append(chapters, current)
		current = bookChapter{Blocks: []bookBlock{}}
		chars = 0
	}
	for _, line := range strings.Split(strings.ReplaceAll(text, "\r\n", "\n"), "\n") {
		line = strings.TrimSpace(line)
		if line == "" {
			continue
		}
		level := bookTXTLevel(line)
		runes := []rune(line)
		for len(runes) > 0 {
			n := min(12000, len(runes))
			part := string(runes[:n])
			runes = runes[n:]
			if len(current.Blocks) > 0 && (level > 0 || chars+n > 12000) {
				flush()
			}
			tag := "p"
			if level > 0 {
				tag = "h2"
				current.Title = part
				current.Level = level
			}
			current.Blocks = append(current.Blocks, bookBlock{BlockIndex: len(current.Blocks), Tag: tag, Runs: []object{{"text": part}}, Text: part, CharLen: n})
			chars += n
			level = 0
		}
	}
	flush()
	if len(chapters) == 0 {
		return nil, failure(422, "ebook_empty")
	}
	return chapters, nil
}
