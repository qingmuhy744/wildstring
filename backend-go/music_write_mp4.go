package main

import (
	"bytes"
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"maps"
	"os"
	"slices"
	"strconv"
	"strings"
)

// iTunes item types are four bytes. Longer names identify freeform items
// under ----:com.apple.iTunes.
var mp4MusicAtoms = map[string]string{
	"title": "\xa9nam", "artist": "\xa9ART", "album": "\xa9alb", "album_artist": "aART",
	"composer": "\xa9wrt", "genre": "\xa9gen", "date": "\xa9day", "track": "trkn",
	"disc": "disk", "compilation": "cpil", "lyrics": "\xa9lyr", "cover": "covr",
	"artists": "ARTISTS", "albumartists": "ALBUMARTISTS", "lyricist": "LYRICIST",
	"subtitle": "SUBTITLE", "partnumber": "PARTNUMBER",
}

type mp4Box struct {
	kind             string
	start, body, end int64
}

// The probe walker tolerates truncated inputs. A rewrite must account for
// every byte of each container it edits, including extended-size headers.
func mp4Boxes(r io.ReaderAt, start, end int64) ([]mp4Box, error) {
	var boxes []mp4Box
	walkMP4Boxes(r, start, end, func(kind string, body, next int64) bool {
		if next < body {
			return false
		}
		boxes = append(boxes, mp4Box{kind, start, body, next})
		start = next
		return true
	})
	if start != end {
		return nil, errors.New("invalid MP4 box size")
	}
	return boxes, nil
}

type mp4MusicItem struct {
	key string
	raw []byte
}

type mp4MusicFile struct {
	size, freeEnd, lastStart int64
	moov, udta, meta, ilst   mp4Box
	fragmented               bool
	values                   map[string][]string
	cover                    []byte
	items                    []mp4MusicItem
	extras                   map[string][][]byte
}

// Read only the box headers along moov/udta/meta/ilst and the item list.
// A missing container is inserted at the end of its parent on write.
func readMP4MusicFile(r io.ReaderAt) (*mp4MusicFile, error) {
	m := &mp4MusicFile{values: map[string][]string{}, extras: map[string][][]byte{}}
	switch f := r.(type) {
	case *os.File:
		stat, err := f.Stat()
		if err != nil {
			return nil, err
		}
		m.size = stat.Size()
	case interface{ Size() int64 }:
		m.size = f.Size()
	default:
		return nil, errors.New("missing MP4 size")
	}

	if err := m.locateTags(r); err != nil {
		return nil, err
	}
	if m.ilst.end-m.ilst.body > musicTagBlockLimit {
		return nil, errors.New("MP4 metadata too large")
	}
	data := make([]byte, m.ilst.end-m.ilst.body)
	if _, err := r.ReadAt(data, m.ilst.body); err != nil {
		return nil, err
	}
	buf := bytes.NewReader(data)
	items, err := mp4Boxes(buf, 0, int64(len(data)))
	if err != nil {
		return nil, err
	}
	for _, item := range items {
		key, err := m.parseItem(buf, data, item)
		if err != nil {
			return nil, err
		}
		m.items = append(m.items, mp4MusicItem{key, data[item.start:item.end]})
	}
	return m, nil
}

func (m *mp4MusicFile) locateTags(r io.ReaderAt) error {
	var media, track bool
	parent := mp4Box{end: m.size}
	for _, level := range []struct {
		name  string
		child *mp4Box
	}{{"moov", &m.moov}, {"udta", &m.udta}, {"meta", &m.meta}, {"ilst", &m.ilst}} {
		start := parent.body
		if parent.kind == "meta" && parent.start != parent.end {
			start += 4 // version and flags
		}
		boxes, err := mp4Boxes(r, start, parent.end)
		if err != nil {
			return err
		}
		child := mp4Box{level.name, parent.end, parent.end, parent.end}
		for _, box := range boxes {
			if box.kind == level.name {
				if child.start != child.end {
					return fmt.Errorf("multiple MP4 %s boxes", level.name)
				}
				child = box
			}
			switch parent.kind {
			case "":
				m.lastStart = box.start
				switch box.kind {
				case "moov":
					m.freeEnd = box.end
				case "free":
					if box.start == m.freeEnd && box.end-child.start <= musicTagBlockLimit {
						m.freeEnd = box.end
					}
				case "mdat":
					media = media || box.end > box.body
				case "moof":
					m.fragmented = true
				}
			case "moov":
				track = track || box.kind == "trak"
				m.fragmented = m.fragmented || box.kind == "mvex"
			case "meta":
				if box.kind == "hdlr" {
					var handler [4]byte
					if box.end-box.body < 12 {
						return errors.New("truncated MP4 metadata handler")
					}
					if _, err := r.ReadAt(handler[:], box.body+8); err != nil {
						return err
					}
					if string(handler[:]) != "mdir" {
						return errUnsupportedTagLayout
					}
				}
			}
		}
		*level.child, parent = child, child
	}
	if !media || !track {
		return errors.New("missing MP4 media or track")
	}
	return nil
}

func (m *mp4MusicFile) parseItem(r io.ReaderAt, data []byte, item mp4Box) (string, error) {
	kind := item.kind
	if kind == "\xa9art" {
		kind = "\xa9ART"
	}
	var key string
	for field, name := range mp4MusicAtoms {
		if name == kind {
			key = field
			break
		}
	}
	if kind == "gnre" {
		return "genre", nil // legacy numeric genre, superseded by ©gen on edit
	}
	if key == "" && kind != "----" {
		switch kind {
		case "\xa9cmt":
			key = "comment"
		case "\xa9too", "\xa9grp", "cprt", "keyw":
			key = kind
		default:
			return "", nil
		}
	}
	parts, err := mp4Boxes(r, item.body, item.end)
	if err != nil {
		return "", err
	}
	if kind == "----" {
		var mean, name string
		for _, part := range parts {
			if part.end-part.body >= 4 {
				switch part.kind {
				case "mean":
					mean = string(data[part.body+4 : part.end])
				case "name":
					name = strings.ToLower(string(data[part.body+4 : part.end]))
				}
			}
		}
		if mean != "com.apple.iTunes" && mean != "com.mixedinkey.mixedinkey" && mean != "com.serato.dj" {
			return "", nil
		}
		if name == "" || (mp4MusicAtoms[name] != "" && (mean != "com.apple.iTunes" || len(mp4MusicAtoms[name]) == 4)) {
			return "", nil
		}
		if (name == "version" || name == "tit3") && mean != "com.apple.iTunes" {
			return "", nil
		}
		key = name
	}
	for _, part := range parts {
		if kind == "----" && (part.kind == "mean" || part.kind == "name") {
			continue
		}
		// Only the first cover and default lyric are replaced. Keep other
		// pictures, translations and unknown sub-boxes with the new item.
		keep := true
		if part.kind == "data" {
			if part.end-part.body < 8 {
				return "", errors.New("truncated MP4 tag")
			}
			keep = binary.BigEndian.Uint32(data[part.body+4:]) != 0 // locale
			switch key {
			case "cover":
				class := binary.BigEndian.Uint32(data[part.body:])
				keep = keep || m.cover != nil || (class != 0 && class != 13 && class != 14)
			case "lyrics":
				keep = keep || len(m.values[key]) > 0
			}
		}
		if keep {
			m.extras[key] = append(m.extras[key], data[part.start:part.end])
			continue
		}
		payload := data[part.body+8 : part.end]
		var value string
		switch key {
		case "cover":
			m.cover = payload
			continue
		case "track", "disc":
			if len(payload) < 6 {
				return "", errors.New("truncated MP4 number")
			}
			value = strconv.Itoa(int(binary.BigEndian.Uint16(payload[2:])))
			if total := binary.BigEndian.Uint16(payload[4:]); total > 0 {
				value += "/" + strconv.Itoa(int(total))
			}
		case "compilation":
			value = "0"
			if len(bytes.Trim(payload, "\x00")) > 0 {
				value = "1"
			}
		default:
			value = string(payload)
		}
		m.values[key] = append(m.values[key], value)
	}
	return key, nil
}

func mp4Atom(kind string, parts ...[]byte) []byte {
	n := 8
	for _, part := range parts {
		n += len(part)
	}
	out := make([]byte, 8, n)
	binary.BigEndian.PutUint32(out, uint32(n))
	copy(out[4:], kind)
	for _, part := range parts {
		out = append(out, part...)
	}
	return out
}

func mp4EncodeItem(key string, values []string, cover []byte, extras [][]byte) ([]byte, error) {
	kind := mp4MusicAtoms[key]
	var parts [][]byte
	if len(kind) > 4 {
		parts = append(parts, mp4Atom("mean", []byte("\x00\x00\x00\x00com.apple.iTunes")), mp4Atom("name", make([]byte, 4), []byte(kind)))
		kind = "----"
	}
	if key == "cover" {
		class := byte(13)
		if coverExt(cover) == ".png" {
			class = 14
		}
		parts = append(parts, mp4Atom("data", []byte{3: class, 7: 0}, cover))
	}
	for _, value := range values {
		class := byte(1) // UTF-8
		payload := []byte(value)
		switch key {
		case "track", "disc":
			class = 0
			payload = make([]byte, 8)
			if key == "disc" {
				payload = payload[:6]
			}
			for i, part := range strings.SplitN(value, "/", 2) {
				n, err := strconv.ParseUint(part, 10, 16)
				if err != nil {
					return nil, fmt.Errorf("invalid MP4 %s number: %w", key, err)
				}
				binary.BigEndian.PutUint16(payload[2+i*2:], uint16(n))
			}
		case "compilation":
			class = 21
			payload = []byte{value[0] - '0'}
		}
		parts = append(parts, mp4Atom("data", []byte{3: class, 7: 0}, payload))
	}
	return mp4Atom(kind, append(parts, extras...)...), nil
}

func writeMP4Tags(src *os.File, dst io.Writer, tags map[string][]string, cover []byte) ([]string, error) {
	m, err := readMP4MusicFile(src)
	if err != nil {
		return nil, err
	}
	if m.fragmented {
		return nil, errUnsupportedTagLayout
	}
	changed := map[string][]string{}
	for key, values := range tags {
		old := uniqueMusicTagValues(m.values[key])
		if key == "subtitle" && (len(m.values["version"]) > 0 || len(m.values["tit3"]) > 0) {
			changed[key] = values
			m.extras[key] = append(m.extras[key], m.extras["version"]...)
			m.extras[key] = append(m.extras[key], m.extras["tit3"]...)
		}
		if (key == "track" || key == "disc") && len(old) > 0 && !strings.Contains(values[0], "/") {
			if _, total, ok := strings.Cut(old[0], "/"); ok {
				values = []string{values[0] + "/" + total}
			}
		}
		if mp4MusicAtoms[key] != "" && !slices.Equal(old, values) {
			changed[key] = values
		}
	}
	if len(cover) > 0 && !bytes.Equal(cover, m.cover) {
		changed["cover"] = nil
	}
	if len(changed) == 0 {
		return nil, nil
	}
	keys := slices.Sorted(maps.Keys(changed))
	var items [][]byte
	for _, item := range m.items {
		if item.key == "version" || item.key == "tit3" {
			item.key = "subtitle"
		}
		if _, edited := changed[item.key]; !edited {
			items = append(items, item.raw)
		}
	}
	for _, key := range keys {
		if len(changed[key]) == 0 && key != "cover" && len(m.extras[key]) == 0 {
			continue
		}
		item, err := mp4EncodeItem(key, changed[key], cover, m.extras[key])
		if err != nil {
			return nil, err
		}
		items = append(items, item)
	}
	if err := m.write(src, dst, mp4Atom("ilst", items...)); err != nil {
		return nil, err
	}
	return keys, nil
}

func (m *mp4MusicFile) write(src *os.File, dst io.Writer, ilst []byte) error {
	section := func(start, end int64) io.Reader { return io.NewSectionReader(src, start, end-start) }
	child := m.ilst
	var movie io.Reader = bytes.NewReader(ilst)
	size := int64(len(ilst))
	for _, parent := range []mp4Box{m.meta, m.udta, m.moov} {
		header := mp4Atom(parent.kind)
		if parent.kind == "meta" && parent.start == parent.end {
			header = append(header, 0, 0, 0, 0)
			handler := mp4Atom("hdlr", make([]byte, 8), []byte("mdirappl"), make([]byte, 9))
			header = append(header, handler...)
		}
		size += int64(len(header)) + (child.start - parent.body) + (parent.end - child.end)
		if size > musicTagBlockLimit {
			return errors.New("MP4 movie box too large")
		}
		binary.BigEndian.PutUint32(header, uint32(size))
		movie = io.MultiReader(bytes.NewReader(header), section(parent.body, child.start), movie, section(child.end, parent.end))
		child = parent
	}

	// Never move media bytes or invalidate stco/co64 offsets. Reuse space
	// following a fast-start moov when possible. If it no longer fits, leave
	// a same-size free box and put the replacement last, where future edits
	// can resize it without accumulating more padding.
	room := m.freeEnd - m.moov.start
	remaining := room - size
	move := m.freeEnd != m.size && remaining != 0 && remaining < 8
	if move {
		var length [4]byte
		if _, err := src.ReadAt(length[:], m.lastStart); err != nil {
			return err
		}
		if binary.BigEndian.Uint32(length[:]) == 0 {
			return errUnsupportedTagLayout
		}
	}
	if dst == nil {
		return nil
	}
	before, after := section(0, m.moov.start), section(m.freeEnd, m.size)
	padding := func(n int64) io.Reader {
		free := make([]byte, n)
		binary.BigEndian.PutUint32(free, uint32(n))
		copy(free[4:], "free")
		return bytes.NewReader(free)
	}
	var output io.Reader
	switch {
	case move:
		output = io.MultiReader(before, padding(room), after, movie)
	case m.freeEnd != m.size && remaining >= 8:
		output = io.MultiReader(before, movie, padding(remaining), after)
	default:
		output = io.MultiReader(before, movie, after)
	}
	_, err := io.Copy(dst, output)
	return err
}
