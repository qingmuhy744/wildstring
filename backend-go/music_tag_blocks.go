package main

import (
	"bytes"
	"encoding/binary"
	"errors"
	"io"
	"strings"

	"golang.org/x/text/encoding/charmap"
	"golang.org/x/text/encoding/unicode"
)

const musicTagBlockLimit = 16 << 20

// readFLACBlocks retains the selected metadata blocks with their type byte.
func readFLACBlocks(file io.ReaderAt, keep func(byte) bool) ([][]byte, error) {
	var header [4]byte
	if _, err := file.ReadAt(header[:], 0); err != nil || string(header[:]) != "fLaC" {
		return nil, errors.New("invalid flac")
	}
	blocks := [][]byte{}
	for offset := int64(4); ; {
		if _, err := file.ReadAt(header[:], offset); err != nil {
			return nil, err
		}
		kind := header[0] & 0x7f
		length := int(header[1])<<16 | int(header[2])<<8 | int(header[3])
		offset += int64(len(header))
		if offset+int64(length) > musicTagBlockLimit {
			return nil, errors.New("flac metadata too large")
		}
		if keep(kind) {
			block := make([]byte, length+1)
			block[0] = kind
			if _, err := file.ReadAt(block[1:], offset); err != nil {
				return nil, err
			}
			blocks = append(blocks, block)
		} else if length > 0 {
			var end [1]byte
			if _, err := file.ReadAt(end[:], offset+int64(length)-1); err != nil {
				return nil, err
			}
		}
		offset += int64(length)
		if header[0]&0x80 != 0 {
			return blocks, nil
		}
	}
}

func flacMusicTags(file io.ReaderAt) map[string][]string {
	blocks, err := readFLACBlocks(file, func(kind byte) bool { return kind == 4 })
	if err != nil || len(blocks) == 0 {
		return nil
	}
	data := blocks[0][1:]
	if len(data) < 4 {
		return nil
	}
	vendorSize := binary.LittleEndian.Uint32(data)
	data = data[4:]
	if len(data) < 4 || vendorSize > uint32(len(data)-4) {
		return nil
	}
	data = data[vendorSize:]
	count := binary.LittleEndian.Uint32(data)
	data = data[4:]
	tags := map[string][]string{}
	for range count {
		if len(data) < 4 {
			return nil
		}
		size := binary.LittleEndian.Uint32(data)
		data = data[4:]
		if size > uint32(len(data)) {
			return nil
		}
		key, value, ok := strings.Cut(string(data[:size]), "=")
		if ok {
			key = strings.ToLower(key)
			switch key {
			case "albumartist":
				key = "album_artist"
			case "tracknumber":
				key = "track"
			case "discnumber":
				key = "disc"
			}
			tags[key] = append(tags[key], value)
		}
		data = data[size:]
	}
	return tags
}

var id3MusicTextKeys = map[string]string{
	"TIT3": "subtitle",
	"TIT2": "title", "TPE1": "artist", "TPE2": "album_artist", "TALB": "album", "TRCK": "track", "TPOS": "disc",
	"TCOM": "composer", "TEXT": "lyricist", "TCON": "genre", "TDRL": "releasedate", "TDRC": "date",
	"TYER": "year", "TDOR": "originaldate", "TORY": "originalyear", "TPUB": "label", "TCMP": "compilation",
}

func synchsafeMusicSize(data []byte) int {
	if data[0]|data[1]|data[2]|data[3] >= 0x80 {
		return -1
	}
	return int(data[0])<<21 | int(data[1])<<14 | int(data[2])<<7 | int(data[3])
}

// Scans may skip unsupported frames. A rewrite must account for the entire tag
// before replacing it, including the padding before the first MPEG frame.
func walkID3Frames(file io.ReaderAt, rewrite bool, visit func(string, []byte) error) (int64, error) {
	var header [10]byte
	if _, err := file.ReadAt(header[:], 0); err != nil {
		return 0, err
	}
	if string(header[:3]) != "ID3" {
		return 0, nil
	}
	version := header[3]
	if (version != 3 && version != 4) || (rewrite && (header[4] != 0 || header[5] != 0)) {
		return 0, errUnsupportedTagLayout
	}
	size := synchsafeMusicSize(header[6:])
	if size < 0 || size > musicTagBlockLimit {
		return 0, errors.New("invalid ID3 size")
	}
	audioStart := int64(len(header) + size)
	data := make([]byte, size)
	if _, err := file.ReadAt(data, int64(len(header))); err != nil {
		return 0, err
	}
	if version == 3 && header[5]&0x80 != 0 {
		data = bytes.ReplaceAll(data, []byte{0xff, 0}, []byte{0xff})
	}
	if header[5]&0x40 != 0 {
		if len(data) < 4 {
			return 0, errors.New("missing ID3 extended header")
		}
		if version == 3 {
			size = int(binary.BigEndian.Uint32(data)) + 4
		} else {
			size = synchsafeMusicSize(data)
		}
		if size < 4 || size > len(data) {
			return 0, errors.New("invalid ID3 extended header")
		}
		data = data[size:]
	}
	for len(data) >= 10 && data[0] != 0 {
		frame := string(data[:4])
		if rewrite {
			if data[8] != 0 || data[9] != 0 {
				return 0, errUnsupportedTagLayout
			}
			for _, c := range frame {
				if (c < 'A' || c > 'Z') && (c < '0' || c > '9') {
					return 0, errors.New("invalid ID3 frame name")
				}
			}
		}
		size = int(binary.BigEndian.Uint32(data[4:8]))
		flags := data[9]
		if version == 4 {
			size = synchsafeMusicSize(data[4:8])
		}
		data = data[10:]
		if size < 0 || size > len(data) || (rewrite && size == 0) {
			return 0, errors.New("invalid ID3 frame size")
		}
		payload := data[:size]
		data = data[size:]
		if !rewrite && id3MusicTextKeys[frame] == "" && frame != "TXXX" && frame != "TIPL" && frame != "IPLS" && frame != "USLT" {
			continue
		}
		// Retain the probe's fallback for compressed, encrypted, or grouped frames.
		if (version == 3 && flags&0xe0 != 0) || (version == 4 && flags&0x4c != 0) {
			continue
		}
		if version == 4 {
			if flags&0x01 != 0 {
				if len(payload) < 6 {
					continue
				}
				payload = payload[4:]
			}
			if header[5]&0x80 != 0 || flags&0x02 != 0 {
				payload = bytes.ReplaceAll(payload, []byte{0xff, 0}, []byte{0xff})
			}
		}
		if err := visit(frame, payload); err != nil {
			return 0, err
		}
	}
	if rewrite && len(bytes.Trim(data, "\x00")) != 0 {
		return 0, errors.New("invalid ID3 padding")
	}
	return audioStart, nil
}

func id3MusicTags(file io.ReaderAt) map[string][]string {
	tags := map[string][]string{}
	custom := map[string][]string{}
	var lyrics string
	_, err := walkID3Frames(file, false, func(frame string, payload []byte) error {
		if len(payload) < 2 {
			return nil
		}
		if frame == "USLT" {
			if lyrics == "" {
				lyrics, _, _ = id3Lyrics(payload)
			}
			return nil
		}
		key := id3MusicTextKeys[frame]
		values := id3MusicText(payload)
		if frame == "TIPL" || frame == "IPLS" {
			key = "arranger"
			values, _, _ = id3People(values)
		}
		if frame == "TXXX" && len(values) > 1 {
			key = strings.ToLower(strings.TrimSpace(strings.TrimPrefix(values[0], "\ufeff")))
			customKeys := map[string]string{
				"musicbrainz track id": "musicbrainz_trackid", "musicbrainz release track id": "musicbrainz_releasetrackid",
				"musicbrainz album id": "musicbrainz_albumid", "musicbrainz release group id": "musicbrainz_releasegroupid",
				"musicbrainz artist id": "musicbrainz_artistid", "musicbrainz album artist id": "musicbrainz_albumartistid",
				"musicbrainz work id": "musicbrainz_workid",
			}
			if canonical := customKeys[key]; canonical != "" {
				key = canonical
			}
			custom[key] = append(custom[key], values[1:]...)
			return nil
		}
		if key != "" {
			tags[key] = append(tags[key], values...)
		}
		return nil
	})
	if err != nil {
		return nil
	}
	if lyrics != "" {
		tags["lyrics"] = []string{lyrics}
	}
	// Keep legacy TXXX values as a fallback. For example, a preserved
	// TXXX:Arranger must not add stale credits to a replacement TIPL.
	for key, values := range custom {
		if key != "" && len(tags[key]) == 0 {
			tags[key] = values
		}
	}
	return tags
}

// As in parseID3Extras, the first nonempty USLT supplies the displayed text.
// Replace only undetermined-language lyrics without a description.
func id3Lyrics(data []byte) (text string, replaceable bool, err error) {
	if len(data) < 5 || data[0] > 3 {
		return "", false, errors.New("invalid ID3 lyrics")
	}
	body := skipID3TextTerminator(data[4:], data[0])
	if body == nil {
		return "", false, errors.New("invalid ID3 lyrics description")
	}
	description := data[4 : len(data)-len(body)]
	return decodeID3String(data[0], body), string(data[1:4]) == "und" && decodeID3String(data[0], description) == "", nil
}

// TIPL (IPLS in v2.3) alternates roles and names in one text frame.
func id3People(values []string) (arrangers, others []string, err error) {
	if len(values) > 0 && values[len(values)-1] == "" {
		values = values[:len(values)-1]
	}
	if len(values) == 0 || len(values)%2 != 0 {
		return nil, nil, errors.New("invalid ID3 people list")
	}
	for i := 0; i < len(values); i += 2 {
		role, name := strings.TrimPrefix(values[i], "\ufeff"), strings.TrimPrefix(values[i+1], "\ufeff")
		if strings.EqualFold(role, "arranger") {
			arrangers = append(arrangers, name)
		} else {
			others = append(others, role, name)
		}
	}
	return arrangers, others, nil
}

func id3MusicText(data []byte) []string {
	var raw []byte
	var err error
	switch data[0] {
	case 0:
		raw, err = charmap.ISO8859_1.NewDecoder().Bytes(data[1:])
	case 1:
		raw, err = unicode.UTF16(unicode.BigEndian, unicode.UseBOM).NewDecoder().Bytes(data[1:])
	case 2:
		raw, err = unicode.UTF16(unicode.BigEndian, unicode.IgnoreBOM).NewDecoder().Bytes(data[1:])
	case 3:
		raw = data[1:]
	default:
		return nil
	}
	if err != nil {
		return nil
	}
	return strings.Split(string(raw), "\x00")
}
