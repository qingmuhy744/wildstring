package main

import (
	"bytes"
	"encoding/binary"
	"fmt"
	_ "image/gif"
	"io"
	"maps"
	"strconv"
	"strings"
	"unicode/utf8"

	"golang.org/x/net/html"
	"golang.org/x/text/encoding/charmap"
)

const maxMOBIBytes = 64 << 20

var errInvalidMOBI = failure(422, "invalid_mobi")

// MOBI offsets are big-endian and relative to the PalmDOC record. Optional
// indices use 0xffffffff for absent records, including on short MOBI6 headers.
func mobiUint(data []byte, offset int) int {
	if offset < 0 || offset > len(data)-4 {
		return -1
	}
	v := binary.BigEndian.Uint32(data[offset:])
	if v == 0xffffffff {
		return -1
	}
	return int(v)
}

type mobiRecord struct {
	ra     io.ReaderAt
	offset int64
	size   int
}

// A nil buffer requests the complete record. Scans reuse a small buffer to
// inspect signatures without loading unreferenced images or control records.
func (r mobiRecord) read(buf []byte) ([]byte, error) {
	if buf == nil {
		buf = make([]byte, r.size)
	}
	buf = buf[:min(len(buf), r.size)]
	if n, _ := r.ra.ReadAt(buf, r.offset); n != len(buf) {
		return nil, errInvalidMOBI
	}
	return buf, nil
}

func mobiRecords(ra io.ReaderAt, size int64, count int) ([]mobiRecord, error) {
	end := 78 + count*8
	if count < 2 || int64(end) > size {
		return nil, errInvalidMOBI
	}
	// PalmDB uses a 16-bit count, so the offset table fits in 512 KiB.
	table := make([]byte, count*8)
	if n, _ := ra.ReadAt(table, 78); n != len(table) {
		return nil, errInvalidMOBI
	}
	records := make([]mobiRecord, count)
	next := int(size)
	for i := count - 1; i >= 0; i-- {
		start := mobiUint(table, 8*i)
		if start < end || start >= next {
			return nil, errInvalidMOBI
		}
		records[i] = mobiRecord{ra, int64(start), next - start}
		next = start
	}
	return records, nil
}

type mobiHeader struct {
	raw                                         []byte
	count, compression, size, codepage, version int
	title                                       string
	authors                                     []string
	extra                                       object
	firstImage, coverOffset, kf8                int
}

func (h mobiHeader) decode(data []byte) ([]byte, error) {
	switch h.codepage {
	case 65001:
		if !utf8.Valid(data) {
			return nil, failure(422, "ebook_encoding_unsupported")
		}
		return data, nil
	case 1252:
		decoded, err := charmap.Windows1252.NewDecoder().Bytes(data)
		if err != nil || bytes.ContainsRune(decoded, utf8.RuneError) {
			return nil, failure(422, "ebook_encoding_unsupported")
		}
		return decoded, nil
	default:
		return nil, failure(422, "ebook_encoding_unsupported")
	}
}

func readMOBIHeader(src mobiRecord, palmDOC bool) (mobiHeader, error) {
	h := mobiHeader{extra: object{}, coverOffset: -1}
	record, err := src.read(nil)
	if err != nil || len(record) < 16 {
		return h, errInvalidMOBI
	}
	if !palmDOC && binary.BigEndian.Uint16(record[12:]) != 0 {
		return h, failure(422, "drm_protected_ebook")
	}
	h.compression = int(binary.BigEndian.Uint16(record))
	h.size = int(binary.BigEndian.Uint32(record[4:]))
	h.count = int(binary.BigEndian.Uint16(record[8:]))
	if palmDOC {
		if len(record) != 16 {
			return h, errInvalidMOBI
		}
		return h, nil
	}
	length := mobiUint(record, 20)
	if length < 96 || length > len(record)-16 || string(record[16:20]) != "MOBI" {
		return h, errInvalidMOBI
	}
	h.raw = record[:16+length]
	h.codepage = mobiUint(h.raw, 28)
	h.version = mobiUint(h.raw, 36)
	h.firstImage = mobiUint(h.raw, 108)
	start, n := mobiUint(h.raw, 84), mobiUint(h.raw, 88)
	if n > 0 {
		if start < 0 || start > len(record)-n {
			return h, errInvalidMOBI
		}
		title, err := h.decode(record[start : start+n])
		if err != nil {
			return h, err
		}
		h.title = strings.TrimSpace(strings.ReplaceAll(string(title), "\x00", ""))
	}
	if len(h.raw) < 132 || mobiUint(h.raw, 128)&0x40 == 0 {
		return h, nil
	}
	exth := record[len(h.raw):]
	size, count := mobiUint(exth, 4), mobiUint(exth, 8)
	if size < 12 || size > len(exth) || count < 0 || string(exth[:4]) != "EXTH" {
		return h, errInvalidMOBI
	}
	fields := exth[12:size]
	for range count {
		id, size := mobiUint(fields, 0), mobiUint(fields, 4)
		if size < 8 || size > len(fields) {
			return h, errInvalidMOBI
		}
		raw := fields[8:size]
		fields = fields[size:]
		switch id {
		case 201:
			h.coverOffset = mobiUint(raw, 0)
			continue
		case 121:
			h.kf8 = mobiUint(raw, 0)
			continue
		case 503, 100, 101, 103, 104, 106, 524:
		default:
			continue
		}
		data, err := h.decode(raw)
		if err != nil {
			return h, err
		}
		value := strings.TrimSpace(strings.ReplaceAll(string(data), "\x00", ""))
		if value == "" {
			continue
		}
		switch id {
		case 503:
			h.title = value
		case 100:
			h.authors = append(h.authors, value)
		case 101:
			h.extra["publisher"] = value
		case 103:
			if desc := bookDescription(value); desc != "" {
				h.extra["description"] = desc
			}
		case 104:
			isbn := strings.NewReplacer("-", "", " ", "").Replace(value)
			if len(isbn) == 10 || len(isbn) == 13 {
				h.extra["isbn"+strconv.Itoa(len(isbn))] = isbn
			}
		case 106:
			if len(value) >= 10 {
				h.extra["source_published_date"] = value[:10]
			}
			if len(value) >= 4 {
				if year, err := strconv.Atoi(value[:4]); err == nil && year > 0 {
					h.extra["published_year"] = float64(year)
				}
			}
		case 524:
			h.extra["language"] = value
		}
	}
	return h, nil
}

// PalmDOC LZ77 uses a per-record dictionary. Copy one byte at a time since
// a back-reference can overlap its destination.
func appendPalmDOC(dst, src []byte, maxSize int) ([]byte, error) {
	start := len(dst)
	for len(src) > 0 {
		c := src[0]
		src = src[1:]
		switch {
		case c >= 1 && c <= 8:
			if int(c) > len(src) {
				return nil, errInvalidMOBI
			}
			dst = append(dst, src[:c]...)
			src = src[c:]
		case c < 128:
			dst = append(dst, c)
		case c < 192:
			if len(src) == 0 {
				return nil, errInvalidMOBI
			}
			pair := int(c&63)<<8 | int(src[0])
			src = src[1:]
			distance := pair >> 3
			if distance == 0 || distance > len(dst)-start {
				return nil, errInvalidMOBI
			}
			for range (pair & 7) + 3 {
				dst = append(dst, dst[len(dst)-distance])
			}
		default:
			dst = append(dst, ' ', c^0x80)
		}
		if len(dst) > maxSize {
			if len(dst) > maxMOBIBytes {
				return nil, failure(413, "ebook_too_large")
			}
			return nil, errInvalidMOBI
		}
	}
	return dst, nil
}

func (h mobiHeader) text(records []mobiRecord) ([]byte, error) {
	switch h.compression {
	case 1, 2:
	case 17480:
		return nil, failure(422, "unsupported_mobi_huff_cdic")
	default:
		return nil, failure(422, "unsupported_mobi_compression")
	}
	if h.size > maxMOBIBytes {
		return nil, failure(413, "ebook_too_large")
	}
	if h.size < 1 || h.count < 1 || h.count >= len(records) {
		return nil, errInvalidMOBI
	}
	var flags uint16
	if len(h.raw) >= 244 {
		flags = binary.BigEndian.Uint16(h.raw[242:])
	}
	text := make([]byte, 0, h.size)
	var scratch []byte
	for _, src := range records[1 : 1+h.count] {
		// Uncompressed records without trailers can go straight into the
		// byte-addressed text that KF8 and NCX indices refer to.
		if h.compression == 1 && flags == 0 {
			if src.size > h.size-len(text) {
				return nil, errInvalidMOBI
			}
			if _, err := src.read(text[len(text) : len(text)+src.size]); err != nil {
				return nil, err
			}
			text = text[:len(text)+src.size]
			continue
		}
		if len(scratch) < src.size {
			scratch = make([]byte, src.size)
		}
		record, err := src.read(scratch)
		if err != nil {
			return nil, err
		}
		// Trailing index entries have a reverse variable-width length, followed
		// by a separate flag for UTF-8 overlap at a record boundary.
		for mask := flags >> 1; mask != 0; mask >>= 1 {
			if mask&1 == 0 {
				continue
			}
			n := 0
			for j := 0; j < 4 && j < len(record); j++ {
				b := record[len(record)-1-j]
				n |= int(b&127) << (7 * j)
				if b&128 != 0 {
					break
				}
			}
			if n < 1 || n > len(record) {
				return nil, errInvalidMOBI
			}
			record = record[:len(record)-n]
		}
		if flags&1 != 0 {
			if len(record) == 0 {
				return nil, errInvalidMOBI
			}
			n := int(record[len(record)-1]&3) + 1
			if n > len(record) {
				return nil, errInvalidMOBI
			}
			record = record[:len(record)-n]
		}
		if h.compression == 1 {
			if len(record) > h.size-len(text) {
				return nil, errInvalidMOBI
			}
			text = append(text, record...)
		} else {
			text, err = appendPalmDOC(text, record, h.size)
			if err != nil {
				return nil, err
			}
		}
	}
	if len(text) != h.size {
		return nil, errInvalidMOBI
	}
	return text, nil
}

func (h mobiHeader) databaseName(data []byte) string {
	name, _, _ := bytes.Cut(data[:32], []byte{0})
	// The fixed-size PalmDB name can end in the middle of a UTF-8 character.
	text, _ := h.decode(name)
	return strings.TrimSpace(string(text))
}

func parseBookMOBIReader(ra io.ReaderAt, size int64, p *parsedEbook) error {
	if size > maxMOBIBytes {
		return failure(413, "ebook_too_large")
	}
	var header [78]byte
	if size < int64(len(header)) {
		return errInvalidMOBI
	}
	if n, _ := ra.ReadAt(header[:], 0); n != len(header) {
		return errInvalidMOBI
	}
	palmDOC := string(header[60:68]) == "TEXtREAd"
	if !palmDOC && string(header[60:68]) != "BOOKMOBI" {
		return errInvalidMOBI
	}
	records, err := mobiRecords(ra, size, int(binary.BigEndian.Uint16(header[76:])))
	if err != nil {
		return err
	}
	h, err := readMOBIHeader(records[0], palmDOC)
	if err != nil {
		return err
	}
	// Standalone PalmDOC uses a 16-byte header and no declared encoding.
	if palmDOC {
		raw, err := h.text(records)
		if err != nil {
			return err
		}
		h.codepage = 65001
		if !utf8.Valid(raw) {
			h.codepage = 1252
		}
		raw, err = h.decode(raw)
		if err != nil {
			return err
		}
		p.title = h.databaseName(header[:])
		p.chapters, err = parseBookTXT(raw)
		return err
	}
	base, firstImage := 0, h.firstImage
	// Hybrid books share the original image records. KF8 text and index
	// numbers, by contrast, start at the second PalmDOC header.
	if h.version < 8 {
		var prefix [40]byte
		for i := h.count + 1; i < len(records); i++ {
			rec, err := records[i].read(prefix[:])
			if err != nil {
				return err
			}
			if bytes.Equal(rec, []byte("BOUNDARY")) {
				base = i + 1
				break
			}
			if len(rec) >= 40 && string(rec[16:20]) == "MOBI" && mobiUint(rec, 36) == 8 {
				base = i
				break
			}
		}
		if base == 0 && h.kf8 > 0 {
			base = h.kf8
		}
		if base >= len(records) {
			return errInvalidMOBI
		}
		if base > 0 {
			kf8, err := readMOBIHeader(records[base], false)
			if err != nil {
				return err
			}
			if kf8.version != 8 {
				return errInvalidMOBI
			}
			if kf8.title == "" {
				kf8.title = h.title
			}
			if len(kf8.authors) == 0 {
				kf8.authors = h.authors
			}
			maps.Copy(h.extra, kf8.extra)
			kf8.extra = h.extra
			if kf8.coverOffset < 0 {
				kf8.coverOffset = h.coverOffset
			}
			if firstImage <= 0 && kf8.firstImage > 0 {
				firstImage = base + kf8.firstImage
			}
			h = kf8
		}
	}
	if h.version != 6 && h.version != 7 && h.version != 8 {
		return failure(422, "unsupported_mobi_version")
	}
	raw, err := h.text(records[base:])
	if err != nil {
		return err
	}
	docs, err := h.documents(records[base:], raw)
	if err != nil {
		return err
	}
	p.title, p.extra = h.title, h.extra
	if p.title == "" {
		p.title = h.databaseName(header[:])
	}
	if len(h.authors) > 0 {
		p.authors = h.authors
	}
	p.assets = map[string][]byte{}
	keys := map[int]string{}
	images := map[int]mobiRecord{}
	if firstImage > 0 {
		var prefix [12]byte
		for i := firstImage; i < len(records); i++ {
			sig, err := records[i].read(prefix[:])
			if err != nil {
				return err
			}
			if bytes.HasPrefix(sig, []byte("AUDI")) || bytes.HasPrefix(sig, []byte("VIDE")) {
				return failure(422, "audio_upload_forbidden")
			}
			if mobiImage(sig) {
				images[i-firstImage] = records[i]
				if h.coverOffset < 0 {
					h.coverOffset = i - firstImage
				}
			}
		}
	}
	imageAt := func(offset int) (*string, error) {
		if key, ok := keys[offset]; ok {
			return &key, nil
		}
		img, ok := images[offset]
		if !ok {
			return nil, nil
		}
		if img.size > 8<<20 {
			return nil, failure(422, "book_image_invalid")
		}
		input := io.NewSectionReader(img.ra, img.offset, int64(img.size))
		normalized, err := normalizeBookImageReader(input, input.Size(), 24_000_000, true)
		if err != nil {
			return nil, failure(422, "book_image_invalid")
		}
		key := fmt.Sprintf("%d.jpg", len(p.assets))
		p.assets[key], keys[offset] = normalized, key
		return &key, nil
	}
	key, err := imageAt(h.coverOffset)
	if err != nil {
		return err
	}
	if key != nil {
		p.cover = p.assets[*key]
	}
	blocks := 0
	for _, doc := range docs {
		source, err := h.decode(doc.data)
		if err != nil {
			return err
		}
		if err = parseMOBIHTML(p, source, doc.title, imageAt, &blocks); err != nil {
			return err
		}
	}
	if blocks == 0 {
		return errInvalidMOBI
	}
	return nil
}

// Keep record numbers stable across FONT, RESC, FLIS, FCIS and EOF records.
func mobiImage(b []byte) bool {
	return bytes.HasPrefix(b, []byte{0xff, 0xd8, 0xff}) || bytes.HasPrefix(b, []byte("\x89PNG\r\n\x1a\n")) || bytes.HasPrefix(b, []byte("GIF87a")) || bytes.HasPrefix(b, []byte("GIF89a")) || len(b) >= 12 && string(b[:4]) == "RIFF" && string(b[8:12]) == "WEBP"
}

// MOBI6 frequently omits closing tags and KF8 can contain multiple HTML
// documents. Tokenize tolerantly, retaining only the reader's semantic tags.
func parseMOBIHTML(p *parsedEbook, source []byte, title string, imageAt func(int) (*string, error), total *int) error {
	tokens := html.NewTokenizer(bytes.NewReader(bytes.TrimPrefix(source, []byte("\xef\xbb\xbf"))))
	chapter := bookChapter{Title: title}
	var block bookTextBlock
	tag, skip := "p", ""
	flush := func() {
		text := block.flush(&chapter, tag)
		if text != "" && (tag == "h1" || tag == "h2" || tag == "h3") {
			if chapter.Title == "" {
				chapter.Title = text
			}
			chapter.Level = int(tag[1] - '0')
		}
		tag = "p"
	}
	split := func() {
		flush()
		if len(chapter.Blocks) == 0 {
			return
		}
		if chapter.Title == "" {
			chapter.Title = fmt.Sprintf("第 %d 段", len(p.chapters)+1)
			if len(chapter.Blocks) == 1 && chapter.Blocks[0].Tag == "img" {
				chapter.Title = "封面"
			}
		}
		p.chapters = append(p.chapters, chapter)
		*total += len(chapter.Blocks)
		chapter = bookChapter{}
	}
	for {
		if *total+len(chapter.Blocks) > maxBookBlocksPerChapter {
			return failure(422, "mobi_too_large")
		}
		kind := tokens.Next()
		if kind == html.ErrorToken {
			split()
			if *total > maxBookBlocksPerChapter {
				return failure(422, "mobi_too_large")
			}
			return nil
		}
		if kind == html.TextToken {
			if skip == "" {
				value := strings.ReplaceAll(string(tokens.Text()), "\x00", "")
				if block.content.Len() > 0 || strings.TrimSpace(value) != "" {
					block.appendText(value)
				}
			}
			continue
		}
		if kind != html.StartTagToken && kind != html.EndTagToken && kind != html.SelfClosingTagToken {
			continue
		}
		token := tokens.Token()
		name, closing := token.Data, kind == html.EndTagToken
		if skip != "" {
			if closing && name == skip {
				skip = ""
			}
			continue
		}
		switch name {
		case "head", "title", "script", "style", "iframe", "object", "svg", "template", "audio", "video":
			if kind == html.StartTagToken {
				skip = name
			}
		case "mbp:pagebreak", "body":
			split()
		case "h1", "h2", "h3":
			if closing {
				flush()
			} else {
				split()
				tag = name
			}
		case "p", "li", "dd", "dt", "pre", "figcaption", "h4", "h5", "h6":
			flush()
			if !closing {
				tag = name
			}
		case "div", "blockquote", "section", "article", "tr", "hr":
			flush()
		case "br":
			block.appendText("\n")
		case "b", "strong", "em", "i", "code", "kbd", "samp":
			if kind != html.SelfClosingTagToken {
				block.style(name, closing)
			}
		case "img":
			var index int64
			for _, a := range token.Attr {
				if a.Key == "recindex" {
					index, _ = strconv.ParseInt(a.Val, 10, 32)
					break
				}
				if ref, ok := strings.CutPrefix(a.Val, "kindle:embed:"); a.Key == "src" && ok {
					id, _, _ := strings.Cut(ref, "?")
					index, _ = strconv.ParseInt(id, 32, 32)
				}
			}
			key, err := imageAt(int(index) - 1)
			if err != nil {
				return err
			}
			if key != nil {
				flush()
				chapter.Blocks = append(chapter.Blocks, bookBlock{BlockIndex: len(chapter.Blocks), Tag: "img", Runs: []object{}, ImageKey: key})
			}
		}
	}
}
