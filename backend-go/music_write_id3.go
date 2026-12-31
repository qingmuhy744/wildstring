package main

import (
	"bytes"
	"errors"
	"io"
	"maps"
	"os"
	"slices"
	"strings"
)

type id3WriteFrame struct {
	id, key string
	data    []byte
}

func id3Size(n int) []byte {
	return []byte{byte(n >> 21), byte(n >> 14 & 127), byte(n >> 7 & 127), byte(n & 127)}
}

// Only the selected physical frames participate in a replacement. In particular,
// a custom TXXX with the same name as a standard field is independent of it.
func writeID3Tags(src *os.File, dst io.Writer, tags map[string][]string, cover []byte) ([]string, error) {
	var frames []id3WriteFrame
	var otherPeople []string
	var front []byte
	old := map[string][]string{}
	changed := map[string][]string{}
	offset, err := walkID3Frames(src, true, func(id string, data []byte) error {
		key := id3MusicTextKeys[id]
		if id == "TYER" {
			key = "date"
		}
		switch {
		case id == "CHAP" || id == "CTOC" || id == "ASPI" || id == "SEEK":
			return errUnsupportedTagLayout
		case id == "TXXX" && (tags["artists"] != nil || tags["albumartists"] != nil || tags["partnumber"] != nil || tags["subtitle"] != nil):
			fields := id3MusicText(data)
			if len(fields) < 2 {
				return errors.New("invalid ID3 custom text")
			}
			name := strings.ToLower(strings.TrimSpace(strings.TrimPrefix(fields[0], "\ufeff")))
			switch name {
			case "artists", "albumartists", "partnumber":
				key = name
				old[key] = append(old[key], fields[1:]...)
			case "version", "subtitle", "tit3":
				if tags["subtitle"] != nil {
					key = "subtitle"
					changed[key] = tags[key]
				}
			}
		case (id == "TIPL" || id == "IPLS") && tags["arranger"] != nil:
			key = "arranger"
			arrangers, others, err := id3People(id3MusicText(data))
			if err != nil {
				return err
			}
			old[key] = append(old[key], arrangers...)
			otherPeople = append(otherPeople, others...)
		case id == "APIC" && len(cover) > 0 && front == nil:
			_, picture, ok := bytes.Cut(data[1:], []byte{0})
			if !ok || len(picture) < 2 {
				return errors.New("invalid ID3 picture")
			}
			if picture[0] == 3 {
				key = "cover"
				front = skipID3TextTerminator(picture[1:], data[0])
				if front == nil {
					return errors.New("invalid ID3 picture description")
				}
			}
		case id == "USLT" && tags["lyrics"] != nil:
			text, replace, err := id3Lyrics(data)
			if err != nil {
				return err
			}
			if text != "" && old["lyrics"] == nil {
				old["lyrics"] = []string{text}
			}
			if replace {
				key = "lyrics"
			}
		case tags[key] != nil:
			old[key] = append(old[key], id3MusicText(data)...)
		}
		frames = append(frames, id3WriteFrame{id, key, data})
		return nil
	})
	if err != nil {
		return nil, err
	}
	var header [4]byte
	if _, err := src.ReadAt(header[:], offset); err != nil {
		return nil, err
	}
	if frame, ok := parseMPEGFrameHeader(header[:]); !ok || frame.layer != 1 {
		return nil, errors.New("missing MP3 frame after ID3 tag")
	}

	for key, values := range tags {
		current := uniqueMusicTagValues(old[key])
		// TRCK and TPOS encode the number and optional total in one frame.
		if (key == "track" || key == "disc") && len(current) > 0 && !strings.Contains(values[0], "/") {
			if _, total, _ := strings.Cut(current[0], "/"); total != "" {
				values = []string{values[0] + "/" + total}
			}
		}
		if !slices.Equal(current, uniqueMusicTagValues(values)) {
			changed[key] = values
		}
	}
	if len(cover) > 0 && !bytes.Equal(cover, front) {
		changed["cover"] = nil
	}
	if len(changed) == 0 {
		return nil, nil
	}
	keys := slices.Sorted(maps.Keys(changed))
	// Put the new USLT and APIC ahead of retained translations and artwork.
	var out []byte
	size := 0
	add := func(id string, parts ...[]byte) {
		n := 0
		for _, data := range parts {
			n += len(data)
		}
		size += 10 + n
		if dst != nil {
			out = append(out, id...)
			out = append(out, id3Size(n)...)
			out = append(out, 0, 0)
			for _, data := range parts {
				out = append(out, data...)
			}
		}
	}
	for _, key := range keys {
		if key == "cover" {
			mime := "image/jpeg"
			if coverExt(cover) == ".png" {
				mime = "image/png"
			}
			add("APIC", []byte("\x03"+mime+"\x00\x03\x00"), cover)
			continue
		}
		if len(changed[key]) > 0 {
			id, data := id3WriteText(key, changed[key], otherPeople)
			add(id, data)
		}
	}
	for _, frame := range frames {
		if _, replace := changed[frame.key]; !replace {
			add(frame.id, frame.data)
		}
	}
	if size > musicTagBlockLimit {
		return nil, errors.New("ID3 tag too large")
	}
	if dst == nil {
		return keys, nil
	}
	if _, err := dst.Write(append([]byte("ID3\x04\x00\x00"), id3Size(size)...)); err != nil {
		return nil, err
	}
	if _, err := dst.Write(out); err != nil {
		return nil, err
	}
	if _, err := src.Seek(offset, io.SeekStart); err != nil {
		return nil, err
	}
	_, err = io.Copy(dst, src)
	return keys, err
}

func id3WriteText(key string, values, otherPeople []string) (string, []byte) {
	var id string
	switch key {
	case "artists":
		id, values = "TXXX", append([]string{"Artists"}, values...)
	case "albumartists":
		id, values = "TXXX", append([]string{"AlbumArtists"}, values...)
	case "partnumber":
		id, values = "TXXX", append([]string{"PARTNUMBER"}, values...)
	case "lyrics":
		return "USLT", []byte("\x03und\x00" + values[0])
	case "arranger":
		id = "TIPL"
		for _, name := range values {
			otherPeople = append(otherPeople, "arranger", name)
		}
		values = otherPeople
	default:
		for frame, name := range id3MusicTextKeys {
			if name == key {
				id = frame
				break
			}
		}
	}
	return id, []byte("\x03" + strings.Join(values, "\x00"))
}
