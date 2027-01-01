package main

import (
	"bytes"
	"encoding/binary"
	"math/bits"
	"strconv"
	"strings"
)

// INDX is shared by the KF8 skeleton and fragment tables and the NCX.
// Each entry starts with a length-prefixed key and TAGX control bytes.
// Only the first two values of tags 1 through 6 are used by these tables.
type mobiIndexEntry struct {
	key  string
	tags [7][]int
}

func mobiVInt(src *[]byte) int {
	n := 0
	for i, b := range *src {
		if i >= 5 {
			break
		}
		n = n<<7 | int(b&127)
		if b&128 != 0 {
			*src = (*src)[i+1:]
			return n
		}
	}
	return -1
}

func readMOBIEntry(data, table []byte, controls int) (mobiIndexEntry, error) {
	var e mobiIndexEntry
	if len(data) == 0 || int(data[0])+1 > len(data)-controls {
		return e, errInvalidMOBI
	}
	start := 1 + int(data[0])
	e.key = string(data[1:start])
	flags := data[start : start+controls]
	data = data[start+controls:]
	type field struct {
		tag         byte
		count, size int
	}
	var fields []field
	for len(table) >= 4 {
		tag, width, mask, end := table[0], table[1], table[2], table[3]
		table = table[4:]
		if len(flags) == 0 {
			return e, errInvalidMOBI
		}
		if end == 1 {
			flags = flags[1:]
			continue
		}
		v := flags[0] & mask
		if v == 0 {
			continue
		}
		f := field{tag: tag, count: int(v>>bits.TrailingZeros8(mask)) * int(width)}
		if v == mask && bits.OnesCount8(mask) > 1 {
			// A saturated multi-bit field carries its byte length before all values.
			f.count, f.size = 0, mobiVInt(&data)
			if f.size < 0 {
				return e, errInvalidMOBI
			}
		}
		fields = append(fields, f)
	}
	for _, f := range fields {
		if f.size > len(data) {
			return e, errInvalidMOBI
		}
		end := len(data) - f.size
		for f.count > 0 || len(data) > end {
			value := mobiVInt(&data)
			if value < 0 || (f.size > 0 && len(data) < end) {
				return e, errInvalidMOBI
			}
			if int(f.tag) < len(e.tags) && len(e.tags[f.tag]) < 2 {
				e.tags[f.tag] = append(e.tags[f.tag], value)
			}
			f.count--
		}
	}
	return e, nil
}

func mobiIndex(records []mobiRecord, index int) ([]mobiIndexEntry, []mobiRecord, error) {
	if index <= 0 {
		return nil, nil, nil
	}
	if index >= len(records) {
		return nil, nil, errInvalidMOBI
	}
	meta, err := records[index].read(nil)
	if err != nil {
		return nil, nil, err
	}
	start, count, stringsCount := mobiUint(meta, 4), mobiUint(meta, 24), mobiUint(meta, 52)
	if !bytes.HasPrefix(meta, []byte("INDX")) || start < 0 || start > len(meta)-12 || count < 1 || count >= len(records)-index {
		return nil, nil, errInvalidMOBI
	}
	tagx := meta[start:]
	length, controls := mobiUint(tagx, 4), mobiUint(tagx, 8)
	if string(tagx[:4]) != "TAGX" || length < 12 || length > len(tagx) || controls < 1 {
		return nil, nil, errInvalidMOBI
	}
	var entries []mobiIndexEntry
	end := index + count + 1
	for _, src := range records[index+1 : end] {
		rec, err := src.read(nil)
		if err != nil {
			return nil, nil, err
		}
		table, n := mobiUint(rec, 20), mobiUint(rec, 24)
		if !bytes.HasPrefix(rec, []byte("INDX")) || table < 0 || table > len(rec)-4 || n < 0 || n > (len(rec)-table-4)/2 || string(rec[table:table+4]) != "IDXT" {
			return nil, nil, errInvalidMOBI
		}
		offsets := rec[table+4:]
		for i := range n {
			start := int(binary.BigEndian.Uint16(offsets[i*2:]))
			stop := table
			if i+1 < n {
				stop = int(binary.BigEndian.Uint16(offsets[i*2+2:]))
			}
			if start >= stop || stop > table || len(entries) >= maxBookBlocksPerChapter {
				return nil, nil, errInvalidMOBI
			}
			entry, err := readMOBIEntry(rec[start:stop], tagx[12:length], controls)
			if err != nil {
				return nil, nil, err
			}
			entries = append(entries, entry)
		}
	}
	if stringsCount < 0 || stringsCount > len(records)-end {
		return nil, nil, errInvalidMOBI
	}
	return entries, records[end : end+stringsCount], nil
}

type mobiDocument struct {
	title string
	data  []byte
}

func (h mobiHeader) documents(records []mobiRecord, raw []byte) ([]mobiDocument, error) {
	if h.version == 8 {
		// Flow zero is HTML. Additional flows can contain CSS, SVG and fonts.
		var flow []byte
		if index := mobiUint(h.raw, 192); index > 0 && index < len(records) {
			var err error
			flow, err = records[index].read(make([]byte, 20))
			if err != nil {
				return nil, err
			}
		}
		if bytes.HasPrefix(flow, []byte("FDST")) {
			start, end := mobiUint(flow, 12), mobiUint(flow, 16)
			if start != 0 || end <= 0 || end > len(raw) {
				return nil, errInvalidMOBI
			}
			raw = raw[:end]
		} else if mobiUint(h.raw, 196) > 1 {
			return nil, errInvalidMOBI
		}
		if index := mobiUint(h.raw, 252); index > 0 {
			skeletons, _, err := mobiIndex(records, index)
			if err != nil {
				return nil, err
			}
			fragments, _, err := mobiIndex(records, mobiUint(h.raw, 248))
			if err != nil {
				return nil, err
			}
			return assembleKF8(raw, skeletons, fragments)
		}
	}

	// NCX entries are ordered by source byte offsets. A missing or unusable
	// optional TOC leaves pagebreaks and headings as chapter boundaries.
	entries, labels, err := mobiIndex(records, mobiUint(h.raw, 244))
	var docs []mobiDocument
	current := mobiDocument{data: raw}
	if err == nil {
		start := 0
		labelPage := -1
		var labelData []byte
		for _, e := range entries {
			if len(e.tags[1]) == 0 {
				continue
			}
			pos := e.tags[1][0]
			if pos < start || pos >= len(raw) {
				continue
			}
			if pos > start {
				current.data = raw[start:pos]
				docs = append(docs, current)
				start = pos
			}
			current = mobiDocument{data: raw[start:]}
			if len(e.tags[3]) > 0 {
				offset := e.tags[3][0]
				page, at := offset>>16, offset&65535
				if page < len(labels) && at < labels[page].size {
					if page != labelPage {
						labelData, err = labels[page].read(nil)
						if err != nil {
							return nil, err
						}
						labelPage = page
					}
					label := labelData[at:]
					if n := mobiVInt(&label); n > 0 && n <= len(label) {
						if decoded, err := h.decode(label[:n]); err == nil {
							current.title = strings.TrimSpace(strings.ReplaceAll(string(decoded), "\x00", ""))
						}
					}
				}
			}
		}
	}
	return append(docs, current), nil
}

func assembleKF8(raw []byte, skeletons, fragments []mobiIndexEntry) ([]mobiDocument, error) {
	var docs []mobiDocument
	cursor := 0
	for _, skel := range skeletons {
		if len(skel.tags[1]) == 0 || len(skel.tags[6]) < 2 {
			return nil, errInvalidMOBI
		}
		count, start, size := skel.tags[1][0], skel.tags[6][0], skel.tags[6][1]
		if count > len(fragments) || start < cursor || start > len(raw)-size {
			return nil, errInvalidMOBI
		}
		skeleton := raw[start : start+size]
		cursor = start + size
		// Fragments follow their skeleton in source order. Their insertion
		// positions refer to the progressively reconstructed HTML.
		var doc bytes.Buffer
		for _, frag := range fragments[:count] {
			if len(frag.tags[6]) < 2 {
				return nil, errInvalidMOBI
			}
			n := frag.tags[6][1]
			pos, err := strconv.Atoi(frag.key)
			if err != nil || pos < start+doc.Len() || pos > start+doc.Len()+len(skeleton) || n > len(raw)-cursor {
				return nil, errInvalidMOBI
			}
			cut := pos - start - doc.Len()
			doc.Write(skeleton[:cut])
			skeleton = skeleton[cut:]
			doc.Write(raw[cursor : cursor+n])
			cursor += n
		}
		fragments = fragments[count:]
		doc.Write(skeleton)
		docs = append(docs, mobiDocument{data: doc.Bytes()})
	}
	if len(fragments) != 0 {
		return nil, errInvalidMOBI
	}
	return docs, nil
}
