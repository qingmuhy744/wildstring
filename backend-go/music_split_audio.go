package main

import (
	"context"
	"encoding/binary"
	"fmt"
	"io"
	"maps"
	"math"
	"os"
	"os/exec"
	"slices"
	"strconv"
	"strings"
)

var splitLossyEncoders = map[string]string{
	"mp3": "libmp3lame", "aac": "aac", "vorbis": "libvorbis", "opus": "libopus",
}

// Read the audio stream alone. Container bitrate can include large covers,
// and the native MP4 probe does not report ALAC bit depth.
func splitStreamValue(ctx context.Context, file *os.File, field string) int {
	cmd := exec.CommandContext(ctx, "ffprobe", "-v", "error", "-protocol_whitelist", "file,pipe",
		"-select_streams", "a:0", "-show_entries", "stream="+field, "-of", "default=nw=1:nk=1", "/dev/fd/3")
	cmd.ExtraFiles = []*os.File{file}
	data, err := cmd.Output()
	if err != nil {
		return 0
	}
	value, _ := strconv.Atoi(strings.TrimSpace(string(data)))
	return value
}

func (s splitSegment) hasFade() bool {
	return s.FadeInMS > 0 || s.FadeOutMS > 0
}

func (s splitSegment) outputArgs(format string, source nativeAudioInfo, tags map[string][]string) ([]string, error) {
	codec, mux := "copy", format
	var args []string
	switch format {
	case "flac":
		codec = "flac"
	case "m4a":
		mux = "ipod"
	case "ogg", "opus":
		// Replace the source stream's Vorbis comments even when copying packets.
		args = append(args, "-map_metadata:s:a", "-1")
		for _, key := range slices.Sorted(maps.Keys(tags)) {
			args = append(args, "-metadata:s:a", key+"="+strings.Join(tags[key], ";"))
		}
	case "wav":
		// Avoid an automatic INFO block shadowing the ID3 chunk.
		codec = source.Codec
		args = append(args, "-fflags", "+bitexact")
	}

	if s.hasFade() {
		var filters []string
		if s.FadeInMS > 0 {
			filters = append(filters, fmt.Sprintf("afade=t=in:st=0:d=%.3f:curve=qsin", float64(s.FadeInMS)/1000))
		}
		if s.FadeOutMS > 0 {
			start := s.EndMS - s.StartMS - s.FadeOutMS
			filters = append(filters, fmt.Sprintf("afade=t=out:st=%.3f:d=%.3f:curve=qsin", float64(start)/1000, float64(s.FadeOutMS)/1000))
		}
		args = append(args, "-af", strings.Join(filters, ","))
		if encoder := splitLossyEncoders[source.Codec]; encoder != "" {
			codec = encoder
			args = append(args, "-b:a", strconv.Itoa(source.BitRate))
		} else if source.Codec == "flac" || source.Codec == "alac" || strings.HasPrefix(source.Codec, "pcm_") {
			codec = source.Codec
		} else {
			return nil, failure(409, "split_format_unsupported")
		}
	}
	return append(args, "-c:a", codec, "-f", mux, "/dev/fd/4"), nil
}

// RIFF INFO cannot represent subtitle and part number. Append a word-aligned
// ID3v2.4 chunk to the freshly muxed WAV, using the same frames as MP3.
func tagSplitWAV(file *os.File, tags map[string][]string) error {
	var frames []byte
	for _, key := range slices.Sorted(maps.Keys(tags)) {
		if len(tags[key]) == 0 {
			continue
		}
		id, data := id3WriteText(key, tags[key], nil)
		frames = append(frames, id...)
		frames = append(frames, id3Size(len(data))...)
		frames = append(frames, 0, 0)
		frames = append(frames, data...)
	}
	chunk := binary.LittleEndian.AppendUint32([]byte("id3 "), uint32(10+len(frames)))
	chunk = append(chunk, "ID3\x04\x00\x00"...)
	chunk = append(chunk, id3Size(len(frames))...)
	chunk = append(chunk, frames...)
	if len(chunk)%2 != 0 {
		chunk = append(chunk, 0)
	}
	end, err := file.Seek(0, io.SeekEnd)
	if err != nil {
		return err
	}
	size := end + int64(len(chunk)) - 8
	if size > math.MaxUint32 {
		return errUnsupportedTagLayout
	}
	if _, err = file.Write(chunk); err != nil {
		return err
	}
	_, err = file.WriteAt(binary.LittleEndian.AppendUint32(nil, uint32(size)), 4)
	return err
}
