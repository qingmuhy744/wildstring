package main

import (
	"bufio"
	"bytes"
	"fmt"
	"io"
	"regexp"
	"strings"
	"unicode"
	"unicode/utf8"

	"golang.org/x/text/encoding"
	"golang.org/x/text/encoding/simplifiedchinese"
	"golang.org/x/text/encoding/traditionalchinese"
	textunicode "golang.org/x/text/encoding/unicode"
)

const bookTXTOrdinal = `第[〇零一二三四五六七八九十百千万两0-9０-９]+`

// The two capture groups mark levels 1 and 2. Other headings are level 3.
var bookTXTHeading = regexp.MustCompile(`(?i)^(?:` +
	`(` + bookTXTOrdinal + `[季部篇]|(?:season|part)\s+[0-9]+)|` +
	`(` + bookTXTOrdinal + `[卷册]|(?:volume|book)\s+[0-9]+)|` +
	bookTXTOrdinal + `[章节回话幕]|chapter\s+[0-9]+)(?:[\s:：、.．—-]*[^。！？!?]{0,60})?$`)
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

func bookTXTLevel(line string, rest ...string) int {
	var match []int
	if len(rest) == 0 {
		if bookTXTSpecial.MatchString(line) {
			return 3
		}
		match = bookTXTHeading.FindStringSubmatchIndex(line)
	} else {
		// A single line can span many blocks. Match it without joining the book
		// back into one string, including headings with long numeric prefixes.
		readers := []io.Reader{strings.NewReader(line)}
		for _, part := range rest {
			readers = append(readers, strings.NewReader(part))
		}
		match = bookTXTHeading.FindReaderSubmatchIndex(bufio.NewReader(io.MultiReader(readers...)))
	}
	if match == nil {
		return 0
	}
	if match[2] >= 0 {
		return 1
	}
	if match[4] >= 0 {
		return 2
	}
	return 3
}

// Select the encoding before building any chapters. A late invalid sequence
// may require retrying the entire stream with a different decoder.
func bookTXTReader(ra io.ReaderAt, size int64) (io.Reader, error) {
	source := io.NewSectionReader(ra, 0, size)
	header := make([]byte, min(12, size))
	if _, err := io.ReadFull(source, header); err != nil {
		return nil, err
	}
	if bookAudioHeader(header) {
		return nil, failure(422, "audio_upload_forbidden")
	}
	candidates := []encoding.Encoding{nil, simplifiedchinese.GB18030, traditionalchinese.Big5}
	if bytes.HasPrefix(header, []byte{0xff, 0xfe}) || bytes.HasPrefix(header, []byte{0xfe, 0xff}) {
		candidates = []encoding.Encoding{textunicode.UTF16(textunicode.LittleEndian, textunicode.ExpectBOM)}
	}
	for _, enc := range candidates {
		var start int64
		if enc == nil && bytes.HasPrefix(header, []byte("\ufeff")) {
			start = 3
		}
		open := func() io.Reader {
			_, _ = source.Seek(start, io.SeekStart)
			if enc == nil {
				return source
			}
			return enc.NewDecoder().Reader(source)
		}
		reader := bufio.NewReader(open())
		replacement := false
		for {
			ch, width, err := reader.ReadRune()
			if err == io.EOF {
				if n, _ := source.Seek(0, io.SeekCurrent); n != size {
					return nil, io.ErrUnexpectedEOF
				}
				if replacement {
					return nil, failure(422, "ebook_encoding_unsupported")
				}
				return open(), nil
			}
			if err != nil {
				return nil, err
			}
			if ch == 0 {
				return nil, failure(422, "ebook_encoding_unsupported")
			}
			if ch == utf8.RuneError {
				if enc != nil || width == 1 {
					break
				}
				// Literal U+FFFD is forbidden only if the whole file is UTF-8.
				replacement = true
			}
		}
	}
	return nil, failure(422, "ebook_encoding_unsupported")
}

func decodeBookTXT(data []byte) (string, error) {
	return decodeSmallBookTXT(bytes.NewReader(data), int64(len(data)))
}

// Only small TXT previews and folder metadata require a single string.
func decodeSmallBookTXT(ra io.ReaderAt, size int64) (string, error) {
	reader, err := bookTXTReader(ra, size)
	if err != nil {
		return "", err
	}
	var text strings.Builder
	_, err = io.Copy(&text, reader)
	return text.String(), err
}

func parseBookTXT(data []byte) ([]bookChapter, error) {
	return parseBookTXTReader(bytes.NewReader(data), int64(len(data)))
}

func parseBookTXTReader(ra io.ReaderAt, size int64) ([]bookChapter, error) {
	text, err := bookTXTReader(ra, size)
	if err != nil {
		return nil, err
	}
	const blockSize = 12000
	chapters := []bookChapter{}
	current := bookChapter{}
	chars := 0
	flush := func() {
		if len(current.Blocks) == 0 {
			return
		}
		if current.Title == "" {
			current.Title = fmt.Sprintf("第 %d 段", len(chapters)+1)
		}
		chapters = append(chapters, current)
		current = bookChapter{}
		chars = 0
	}

	reader := bufio.NewReader(text)
	var parts []string
	runes := make([]rune, 0, blockSize)
	for {
		ch, _, err := reader.ReadRune()
		if err != nil && err != io.EOF {
			return nil, err
		}
		if err == nil && ch != '\n' {
			if len(parts) == 0 && len(runes) == 0 && unicode.IsSpace(ch) {
				continue
			}
			runes = append(runes, ch)
			if len(runes) == blockSize {
				parts = append(parts, string(runes))
				runes = runes[:0]
			}
			continue
		}
		if len(runes) > 0 {
			parts = append(parts, string(runes))
			runes = runes[:0]
		}
		// Trim at the real line boundary, preserving whitespace inside the line.
		for i := len(parts) - 1; i >= 0; i-- {
			parts[i] = strings.TrimRightFunc(parts[i], unicode.IsSpace)
			if parts[i] != "" {
				break
			}
			parts = parts[:i]
		}
		for i, part := range parts {
			level := 0
			if i == 0 {
				level = bookTXTLevel(part, parts[1:]...)
			}
			n := utf8.RuneCountInString(part)
			if len(current.Blocks) > 0 && (level > 0 || chars+n > blockSize) {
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
		}
		parts = parts[:0]
		if err == io.EOF {
			break
		}
	}
	flush()
	if len(chapters) == 0 {
		return nil, failure(422, "ebook_empty")
	}
	return chapters, nil
}
