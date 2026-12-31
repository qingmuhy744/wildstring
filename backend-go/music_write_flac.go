package main

import (
	"bytes"
	"encoding/binary"
	"errors"
	"image"
	"io"
	"maps"
	"os"
	"slices"
	"strings"
)

// Keep the vendor and unedited comments byte for byte, including their spelling,
// order and multiplicity. A nil destination only measures the requested edits.
func writeFLACTags(src *os.File, dst io.Writer, tags map[string][]string, cover []byte) ([]string, error) {
	blocks, err := readFLACBlocks(src, func(byte) bool { return true })
	if err != nil {
		return nil, err
	}
	if len(blocks) == 0 || len(blocks[0]) != 35 || blocks[0][0] != 0 {
		return nil, errors.New("missing FLAC streaminfo")
	}
	offset := int64(4)
	comments, front := -1, -1
	for i, b := range blocks {
		offset += int64(len(b) + 3)
		switch b[0] {
		case 4:
			if comments >= 0 {
				return nil, errors.New("multiple FLAC comments")
			}
			comments = i
		case 6:
			if cover != nil && len(b) >= 5 && binary.BigEndian.Uint32(b[1:]) == 3 && front < 0 {
				front = i
			}
		}
	}
	if comments < 0 {
		comments = len(blocks)
		blocks = append(blocks, []byte{4, 0, 0, 0, 0, 0, 0, 0, 0})
	}
	var changes []string
	if len(tags) > 0 {
		blocks[comments], changes, err = editFLACComments(blocks[comments], tags)
		if err != nil {
			return nil, err
		}
	}
	if len(cover) > 0 {
		var old []byte
		if front >= 0 {
			old, _, _ = parseFLACPicture(blocks[front][1:])
		}
		if !bytes.Equal(old, cover) {
			changes = append(changes, "cover")
			if dst != nil {
				info, kind, err := image.DecodeConfig(bytes.NewReader(cover))
				if err != nil {
					return nil, err
				}
				mime := "image/" + kind
				b := binary.BigEndian.AppendUint32([]byte{6}, 3)
				b = binary.BigEndian.AppendUint32(b, uint32(len(mime)))
				b = append(b, mime...)
				for _, v := range []int{0, info.Width, info.Height, 24, 0, len(cover)} {
					b = binary.BigEndian.AppendUint32(b, uint32(v))
				}
				b = append(b, cover...)
				if front < 0 {
					blocks = append(blocks, b)
				} else {
					blocks[front] = b
				}
			}
		}
	}
	if dst == nil || len(changes) == 0 {
		return changes, nil
	}
	if _, err = dst.Write([]byte("fLaC")); err != nil {
		return nil, err
	}
	for i, b := range blocks {
		size := len(b) - 1
		if size >= 1<<24 {
			return nil, errors.New("FLAC block too large")
		}
		kind := b[0]
		if i == len(blocks)-1 {
			kind |= 128
		}
		if _, err = dst.Write([]byte{kind, byte(size >> 16), byte(size >> 8), byte(size)}); err != nil {
			return nil, err
		}
		if _, err = dst.Write(b[1:]); err != nil {
			return nil, err
		}
	}
	if _, err = src.Seek(offset, io.SeekStart); err != nil {
		return nil, err
	}
	_, err = io.Copy(dst, src)
	return changes, err
}

func editFLACComments(block []byte, tags map[string][]string) ([]byte, []string, error) {
	le := binary.LittleEndian
	invalid := errors.New("invalid FLAC comment")
	if len(block) < 9 || le.Uint32(block[1:]) > uint32(len(block)-9) {
		return nil, nil, invalid
	}
	start := 5 + int(le.Uint32(block[1:]))
	data := block[start+4:]
	keep := bytes.Clone(block[:start+4])
	var count uint32
	wanted := map[string][]string{}
	for key, values := range tags {
		switch key {
		case "track", "disc":
			n, total, _ := strings.Cut(values[0], "/")
			wanted[key+"number"] = []string{n}
			if total != "" {
				wanted[key+"total"] = []string{total}
			}
		case "album_artist":
			wanted["albumartist"] = values
		default:
			wanted[key] = values
		}
	}
	old := map[string][]string{}
	changed := map[string]bool{}
	for range le.Uint32(block[start:]) {
		if len(data) < 4 || le.Uint32(data) > uint32(len(data)-4) {
			return nil, nil, invalid
		}
		end := 4 + int(le.Uint32(data))
		k, v, _ := strings.Cut(string(data[4:end]), "=")
		k = strings.ToLower(k)
		switch k {
		case "album_artist":
			k = "albumartist"
		case "totaltracks":
			k = "tracktotal"
		case "totaldiscs":
			k = "disctotal"
		case "version", "tit3":
			if wanted["subtitle"] != nil {
				k = "subtitle"
				changed[k] = true
			}
		}
		if wanted[k] != nil {
			if k == "tracknumber" || k == "discnumber" {
				if _, total, ok := strings.Cut(v, "/"); ok && wanted[strings.TrimSuffix(k, "number")+"total"] == nil {
					wanted[k][0] += "/" + total
				}
			}
			old[k] = append(old[k], v)
		} else {
			keep = append(keep, data[:end]...)
			count++
		}
		data = data[end:]
	}
	if len(data) > 0 {
		return nil, nil, invalid
	}
	for _, key := range slices.Sorted(maps.Keys(wanted)) {
		if !slices.Equal(wanted[key], old[key]) {
			field := key
			switch key {
			case "albumartist":
				field = "album_artist"
			case "tracknumber", "tracktotal":
				field = "track"
			case "discnumber", "disctotal":
				field = "disc"
			}
			changed[field] = true
		}
		for _, v := range wanted[key] {
			text := strings.ToUpper(key) + "=" + v
			keep = le.AppendUint32(keep, uint32(len(text)))
			keep = append(keep, text...)
			count++
		}
	}
	le.PutUint32(keep[start:], count)
	return keep, slices.Sorted(maps.Keys(changed)), nil
}
