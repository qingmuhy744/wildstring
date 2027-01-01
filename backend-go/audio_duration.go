package main

import (
	"bufio"
	"bytes"
	"context"
	"encoding/base64"
	"encoding/binary"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"os/exec"
	"strconv"
	"strings"
	"time"

	"golang.org/x/text/encoding/charmap"
	"golang.org/x/text/encoding/unicode"
)

const (
	nativeAudioMaxCoverBytes = 8 << 20
	nativeMaxDurationSeconds = 86_400.0
	nativeID3Limit           = 16 << 20
)

type nativeAudioInfo struct {
	Duration   float64
	SampleRate int
	Channels   int
	BitRate    int // bits per second
	BitDepth   int
	Codec      string
	CoverData  []byte
	CoverExt   string
	Tags       map[string][]string
	Lyrics     string
}

func (info nativeAudioInfo) probeTags() map[string]string {
	out := map[string]string{}
	if info.Lyrics != "" {
		out["lyrics"] = info.Lyrics
	}
	for _, key := range []string{"syncedlyrics", "lyrics", "unsyncedlyrics", "unsynced lyrics"} {
		if vals := info.Tags[key]; len(vals) > 0 && strings.TrimSpace(vals[0]) != "" {
			out[key] = strings.TrimSpace(vals[0])
		}
	}
	return out
}

func (info nativeAudioInfo) toProbeResult() probeResult {
	var p probeResult
	p.Format.Duration = strconv.FormatFloat(info.Duration, 'f', 6, 64)
	if info.BitRate > 0 {
		p.Format.BitRate = strconv.Itoa(info.BitRate)
	}
	p.Format.Tags = info.probeTags()
	stream := struct {
		Type        string `json:"codec_type"`
		Codec       string `json:"codec_name"`
		Channels    int    `json:"channels"`
		SampleRate  string `json:"sample_rate"`
		Index       int    `json:"index"`
		Disposition struct {
			AttachedPic int `json:"attached_pic"`
		} `json:"disposition"`
	}{
		Type:       "audio",
		Codec:      info.Codec,
		Channels:   info.Channels,
		SampleRate: strconv.Itoa(info.SampleRate),
		Index:      0,
	}
	p.Streams = append(p.Streams, stream)
	return p
}

// probeAudioNative extracts duration, sample rate, channels, bitrate, codec, and
// (when available) embedded cover/tags directly in pure Go without shelling out
// to ffprobe or ffmpeg.
func probeAudioNative(r io.ReaderAt, size int64, format string) (nativeAudioInfo, error) {
	if r == nil || size <= 0 {
		return nativeAudioInfo{}, errors.New("empty audio")
	}
	var info nativeAudioInfo
	var err error
	switch strings.ToLower(format) {
	case "flac":
		info, err = probeFLACNative(r, size)
	case "mp3":
		info, err = probeMP3Native(r, size)
	case "m4a", "mp4":
		info, err = probeMP4Native(r, size)
	case "ogg", "opus":
		info, err = probeOggNative(r, size)
	case "wav":
		info, err = probeWAVNative(r, size)
	default:
		return nativeAudioInfo{}, errors.New("unsupported native format")
	}
	if err != nil {
		return nativeAudioInfo{}, err
	}
	if !(info.Duration > 0 && info.Duration <= nativeMaxDurationSeconds) {
		return nativeAudioInfo{}, errors.New("invalid audio duration")
	}
	if info.Channels <= 0 || info.SampleRate <= 0 {
		return nativeAudioInfo{}, errors.New("invalid audio stream parameters")
	}
	if info.BitRate <= 0 && size > 0 {
		info.BitRate = int(float64(size) * 8 / info.Duration)
	}
	return info, nil
}

// A native FLAC starts with its 4-byte signature and a 4-byte block header
// followed by the 34-byte STREAMINFO. Leave PICTURE blocks to the importer.
func playbackBitDepth(r io.ReaderAt, size int64, format string) any {
	switch format {
	case "flac":
		size = min(size, 4+4+34)
	case "wav":
	default:
		return nil
	}
	info, err := probeAudioNative(r, size, format)
	if err != nil || info.BitDepth == 0 {
		return nil
	}
	return info.BitDepth
}

// probeAudioWithFallback tries pure-Go parsing first and falls back to ffprobe
// only for unknown formats or files whose native metadata cannot be parsed.
func probeAudioWithFallback(ctx context.Context, r *os.File, size int64, format string) (nativeAudioInfo, probeResult, bool, error) {
	if info, err := probeAudioNative(r, size, format); err == nil {
		return info, info.toProbeResult(), true, nil
	}
	if _, err := r.Seek(0, io.SeekStart); err != nil {
		return nativeAudioInfo{}, probeResult{}, false, err
	}
	probeCtx, cancel := context.WithTimeout(ctx, 15*time.Second)
	defer cancel()
	cmd := exec.CommandContext(probeCtx, "ffprobe", "-v", "error", "-show_format", "-show_streams", "-of", "json", "/dev/fd/3")
	cmd.ExtraFiles = []*os.File{r}
	output, err := cmd.Output()
	if err != nil {
		return nativeAudioInfo{}, probeResult{}, false, fmt.Errorf("read audio metadata: %w", err)
	}
	var p probeResult
	if err := json.Unmarshal(output, &p); err != nil {
		return nativeAudioInfo{}, probeResult{}, false, err
	}
	duration, err := strconv.ParseFloat(p.Format.Duration, 64)
	if err != nil || !(duration > 0 && duration <= nativeMaxDurationSeconds) {
		return nativeAudioInfo{}, probeResult{}, false, errors.New("invalid audio duration")
	}
	var info nativeAudioInfo
	info.Duration = duration
	info.BitRate, _ = strconv.Atoi(p.Format.BitRate)
	for _, stream := range p.Streams {
		if stream.Type == "audio" {
			info.Channels = stream.Channels
			info.Codec = stream.Codec
			info.SampleRate, _ = strconv.Atoi(stream.SampleRate)
			break
		}
	}
	if info.Channels <= 0 {
		return nativeAudioInfo{}, probeResult{}, false, errors.New("no valid audio stream")
	}
	return info, p, false, nil
}

func coverExt(data []byte) string {
	if bytes.HasPrefix(data, []byte("\x89PNG\r\n\x1a\n")) {
		return ".png"
	}
	return ".jpg"
}

// --- FLAC ---

func probeFLACNative(r io.ReaderAt, size int64) (nativeAudioInfo, error) {
	var magic [4]byte
	if _, err := r.ReadAt(magic[:], 0); err != nil || string(magic[:]) != "fLaC" {
		return nativeAudioInfo{}, errors.New("invalid flac header")
	}
	var info nativeAudioInfo
	info.Codec = "flac"
	var seenStreamInfo bool
	var picType uint32 = 999

	for offset := int64(4); offset+4 <= size; {
		var hdr [4]byte
		if _, err := r.ReadAt(hdr[:], offset); err != nil {
			break
		}
		last := hdr[0]&0x80 != 0
		kind := hdr[0] & 0x7f
		length := int64(hdr[1])<<16 | int64(hdr[2])<<8 | int64(hdr[3])
		offset += 4
		if length < 0 || offset+length > size {
			break
		}
		switch kind {
		case 0: // STREAMINFO
			if length < 34 {
				return nativeAudioInfo{}, errors.New("truncated flac streaminfo")
			}
			var si [34]byte
			if _, err := r.ReadAt(si[:], offset); err != nil {
				return nativeAudioInfo{}, err
			}
			packed := binary.BigEndian.Uint64(si[10:18])
			sampleRate := int(packed >> 44)
			channels := int((packed>>41)&0x7) + 1
			bitDepth := int((packed>>36)&0x1F) + 1
			totalSamples := packed & ((1 << 36) - 1)
			if sampleRate <= 0 || totalSamples == 0 {
				return nativeAudioInfo{}, errors.New("missing flac duration")
			}
			info.SampleRate = sampleRate
			info.Channels = channels
			info.BitDepth = bitDepth
			info.Duration = float64(totalSamples) / float64(sampleRate)
			seenStreamInfo = true
		case 6: // PICTURE
			if length > 32 && length <= nativeAudioMaxCoverBytes+4096 && (picType != 3) {
				payload := make([]byte, length)
				if _, err := r.ReadAt(payload, offset); err == nil {
					if data, ext, pt := parseFLACPicture(payload); len(data) > 0 {
						if len(info.CoverData) == 0 || pt == 3 {
							info.CoverData = data
							info.CoverExt = ext
							picType = pt
						}
					}
				}
			}
		}
		offset += length
		if last {
			break
		}
	}
	if !seenStreamInfo {
		return nativeAudioInfo{}, errors.New("missing flac streaminfo")
	}
	info.BitRate = int(float64(size) * 8 / info.Duration)
	return info, nil
}

func parseFLACPicture(payload []byte) ([]byte, string, uint32) {
	if len(payload) < 32 {
		return nil, "", 0
	}
	picType := binary.BigEndian.Uint32(payload[0:4])
	pos := 4
	mimeLen := int(binary.BigEndian.Uint32(payload[pos : pos+4]))
	pos += 4
	if mimeLen < 0 || pos+mimeLen+4 > len(payload) {
		return nil, "", 0
	}
	pos += mimeLen
	descLen := int(binary.BigEndian.Uint32(payload[pos : pos+4]))
	pos += 4
	if descLen < 0 || pos+descLen+20 > len(payload) {
		return nil, "", 0
	}
	pos += descLen + 16 // skip desc + width, height, depth, colors
	dataLen := int(binary.BigEndian.Uint32(payload[pos : pos+4]))
	pos += 4
	if dataLen <= 0 || dataLen > nativeAudioMaxCoverBytes || pos+dataLen > len(payload) {
		return nil, "", 0
	}
	img := payload[pos : pos+dataLen]
	if !validMusicCover(img) {
		return nil, "", 0
	}
	return img, coverExt(img), picType
}

// --- WAV ---

func probeWAVNative(r io.ReaderAt, size int64) (nativeAudioInfo, error) {
	var hdr [12]byte
	if _, err := r.ReadAt(hdr[:], 0); err != nil {
		return nativeAudioInfo{}, err
	}
	if string(hdr[0:4]) != "RIFF" || string(hdr[8:12]) != "WAVE" {
		return nativeAudioInfo{}, errors.New("invalid wav header")
	}
	var (
		hasFmt     bool
		hasData    bool
		byteRate   uint32
		blockAlign uint16
		dataSize   uint64
		info       nativeAudioInfo
	)
	for offset := int64(12); offset+8 <= size; {
		var chdr [8]byte
		if _, err := r.ReadAt(chdr[:], offset); err != nil {
			break
		}
		id := string(chdr[0:4])
		csize := int64(binary.LittleEndian.Uint32(chdr[4:8]))
		offset += 8
		if csize < 0 {
			break
		}
		switch id {
		case "fmt ":
			if csize < 16 || offset+csize > size {
				return nativeAudioInfo{}, errors.New("invalid wav fmt chunk")
			}
			readLen := min(csize, int64(40))
			buf := make([]byte, readLen)
			if _, err := r.ReadAt(buf, offset); err != nil {
				return nativeAudioInfo{}, err
			}
			audioFormat := binary.LittleEndian.Uint16(buf[0:2])
			info.Channels = int(binary.LittleEndian.Uint16(buf[2:4]))
			info.SampleRate = int(binary.LittleEndian.Uint32(buf[4:8]))
			byteRate = binary.LittleEndian.Uint32(buf[8:12])
			blockAlign = binary.LittleEndian.Uint16(buf[12:14])
			bitsPerSample := binary.LittleEndian.Uint16(buf[14:16])
			info.BitDepth = int(bitsPerSample)
			if audioFormat == 0xFFFE && len(buf) >= 26 {
				audioFormat = binary.LittleEndian.Uint16(buf[24:26])
			}
			info.Codec = wavCodecName(audioFormat, bitsPerSample)
			hasFmt = true
		case "data":
			if offset+csize > size {
				dataSize = uint64(size - offset)
			} else {
				dataSize = uint64(csize)
			}
			hasData = true
		}
		if hasFmt && hasData {
			break
		}
		offset += csize
		if csize&1 == 1 {
			offset++
		}
	}
	if !hasFmt || !hasData || info.SampleRate <= 0 || info.Channels <= 0 {
		return nativeAudioInfo{}, errors.New("incomplete wav metadata")
	}
	bps := float64(byteRate)
	if bps <= 0 && blockAlign > 0 {
		bps = float64(info.SampleRate) * float64(blockAlign)
	}
	if bps <= 0 {
		return nativeAudioInfo{}, errors.New("invalid wav bitrate")
	}
	info.Duration = float64(dataSize) / bps
	info.BitRate = int(bps * 8)
	return info, nil
}

func wavCodecName(audioFormat, bits uint16) string {
	switch audioFormat {
	case 1:
		switch bits {
		case 8:
			return "pcm_u8"
		case 16:
			return "pcm_s16le"
		case 24:
			return "pcm_s24le"
		case 32:
			return "pcm_s32le"
		case 64:
			return "pcm_s64le"
		}
	case 3:
		switch bits {
		case 32:
			return "pcm_f32le"
		case 64:
			return "pcm_f64le"
		}
	}
	return "pcm"
}

// --- MP3 ---

var mp3BitratesMPEG1 = [4][16]int{
	{}, // reserved
	{0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 0},     // Layer III
	{0, 32, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 384, 0},    // Layer II
	{0, 32, 64, 96, 128, 160, 192, 224, 256, 288, 320, 352, 384, 416, 448, 0}, // Layer I
}

var mp3BitratesMPEG2 = [4][16]int{
	{}, // reserved
	{0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160, 0},      // Layer III
	{0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160, 0},      // Layer II
	{0, 32, 48, 56, 64, 80, 96, 112, 128, 144, 160, 176, 192, 224, 256, 0}, // Layer I
}

var mp3SampleRates = [4][4]int{
	{11025, 12000, 8000, 0},  // MPEG 2.5
	{0, 0, 0, 0},             // reserved
	{22050, 24000, 16000, 0}, // MPEG 2
	{44100, 48000, 32000, 0}, // MPEG 1
}

type mpegFrame struct {
	version    int
	layer      int // 1=LIII, 2=LII, 3=LI
	bitrate    int // kbps
	sampleRate int
	channels   int
	padding    int
	samples    int
	frameSize  int
	sideInfo   int
}

func parseMPEGFrameHeader(h []byte) (mpegFrame, bool) {
	if len(h) < 4 || h[0] != 0xFF || h[1]&0xE0 != 0xE0 {
		return mpegFrame{}, false
	}
	ver := int((h[1] >> 3) & 0x03)
	layer := int((h[1] >> 1) & 0x03)
	if ver == 1 || layer == 0 {
		return mpegFrame{}, false
	}
	brIdx := int((h[2] >> 4) & 0x0F)
	srIdx := int((h[2] >> 2) & 0x03)
	if brIdx == 0 || brIdx == 15 || srIdx == 3 {
		return mpegFrame{}, false
	}
	sr := mp3SampleRates[ver][srIdx]
	if sr == 0 {
		return mpegFrame{}, false
	}
	var br int
	if ver == 3 {
		br = mp3BitratesMPEG1[layer][brIdx]
	} else {
		br = mp3BitratesMPEG2[layer][brIdx]
	}
	if br <= 0 {
		return mpegFrame{}, false
	}
	padding := int((h[2] >> 1) & 0x01)
	channels := 2
	if (h[3]>>6)&0x03 == 3 {
		channels = 1
	}
	var samples, frameSize, sideInfo int
	switch layer {
	case 3: // Layer I
		samples = 384
		frameSize = (12*br*1000/sr + padding) * 4
	case 2: // Layer II
		samples = 1152
		frameSize = 144*br*1000/sr + padding
	case 1: // Layer III
		if ver == 3 {
			samples = 1152
			frameSize = 144*br*1000/sr + padding
			if channels == 1 {
				sideInfo = 17
			} else {
				sideInfo = 32
			}
		} else {
			samples = 576
			frameSize = 72*br*1000/sr + padding
			if channels == 1 {
				sideInfo = 9
			} else {
				sideInfo = 17
			}
		}
	}
	if frameSize < 24 {
		return mpegFrame{}, false
	}
	return mpegFrame{
		version:    ver,
		layer:      layer,
		bitrate:    br,
		sampleRate: sr,
		channels:   channels,
		padding:    padding,
		samples:    samples,
		frameSize:  frameSize,
		sideInfo:   sideInfo,
	}, true
}

func probeMP3Native(r io.ReaderAt, size int64) (nativeAudioInfo, error) {
	var info nativeAudioInfo
	audioStart := int64(0)

	// Parse ID3v2 header (skip past tag, extract APIC cover & USLT lyrics).
	var id3Hdr [10]byte
	if n, _ := r.ReadAt(id3Hdr[:], 0); n == 10 && string(id3Hdr[:3]) == "ID3" {
		tagSize := synchsafeMusicSize(id3Hdr[6:10])
		if tagSize >= 0 {
			ver := id3Hdr[3]
			flags := id3Hdr[5]
			audioStart = 10 + int64(tagSize)
			if flags&0x10 != 0 {
				audioStart += 10 // footer
			}
			if tagSize > 0 && tagSize <= nativeID3Limit && 10+int64(tagSize) <= size {
				cover, ext, lyrics := parseID3Extras(r, ver, flags, tagSize)
				info.CoverData = cover
				info.CoverExt = ext
				info.Lyrics = lyrics
			}
		}
	}

	audioEnd := size
	if audioEnd-audioStart >= 128 {
		var tail [3]byte
		if _, err := r.ReadAt(tail[:], size-128); err == nil && string(tail[:]) == "TAG" {
			audioEnd -= 128
		}
	}
	if audioEnd <= audioStart+4 {
		return nativeAudioInfo{}, errors.New("no mp3 audio data")
	}

	// Scan up to 128 KiB for first valid MPEG audio frame.
	scanLen := min(audioEnd-audioStart, int64(128*1024))
	buf := make([]byte, scanLen)
	n, _ := r.ReadAt(buf, audioStart)
	buf = buf[:n]

	firstIdx := -1
	var first mpegFrame
	for i := 0; i+4 <= len(buf); i++ {
		f, ok := parseMPEGFrameHeader(buf[i : i+4])
		if !ok {
			continue
		}
		// Check Xing/VBRI header or confirm next frame sync.
		nextPos := i + f.frameSize
		if nextPos+4 <= len(buf) {
			if _, nextOK := parseMPEGFrameHeader(buf[nextPos : nextPos+4]); !nextOK {
				continue
			}
		} else if audioStart+int64(nextPos)+4 <= audioEnd {
			var nh [4]byte
			if _, err := r.ReadAt(nh[:], audioStart+int64(nextPos)); err != nil {
				continue
			}
			if _, nextOK := parseMPEGFrameHeader(nh[:]); !nextOK {
				continue
			}
		}
		firstIdx = i
		first = f
		break
	}
	if firstIdx < 0 {
		return nativeAudioInfo{}, errors.New("no valid mp3 frame found")
	}

	frameOffset := audioStart + int64(firstIdx)
	info.SampleRate = first.sampleRate
	info.Channels = first.channels
	switch first.layer {
	case 1:
		info.Codec = "mp3"
	case 2:
		info.Codec = "mp2"
	case 3:
		info.Codec = "mp1"
	}

	// Check Xing / Info / VBRI headers inside first frame.
	frameBytes := make([]byte, min(int64(first.frameSize), audioEnd-frameOffset))
	if _, err := r.ReadAt(frameBytes, frameOffset); err == nil {
		// Xing / Info
		xingOff := 4 + first.sideInfo
		if xingOff+12 <= len(frameBytes) {
			marker := string(frameBytes[xingOff : xingOff+4])
			if marker == "Xing" || marker == "Info" {
				flags := binary.BigEndian.Uint32(frameBytes[xingOff+4 : xingOff+8])
				pos := xingOff + 8
				if flags&0x01 != 0 && pos+4 <= len(frameBytes) {
					frames := binary.BigEndian.Uint32(frameBytes[pos : pos+4])
					if frames > 0 {
						info.Duration = float64(frames) * float64(first.samples) / float64(first.sampleRate)
						if flags&0x02 != 0 && pos+8 <= len(frameBytes) {
							b := binary.BigEndian.Uint32(frameBytes[pos+4 : pos+8])
							if b > 0 {
								info.BitRate = int(float64(b) * 8 / info.Duration)
							}
						}
						if info.BitRate <= 0 {
							info.BitRate = int(float64(size) * 8 / info.Duration)
						}
						return info, nil
					}
				}
			}
		}
		// VBRI
		vbriOff := 4 + 32
		if vbriOff+18 <= len(frameBytes) && string(frameBytes[vbriOff:vbriOff+4]) == "VBRI" {
			totalBytes := binary.BigEndian.Uint32(frameBytes[vbriOff+10 : vbriOff+14])
			totalFrames := binary.BigEndian.Uint32(frameBytes[vbriOff+14 : vbriOff+18])
			if totalFrames > 0 {
				info.Duration = float64(totalFrames) * float64(first.samples) / float64(first.sampleRate)
				if totalBytes > 0 {
					info.BitRate = int(float64(totalBytes) * 8 / info.Duration)
				} else {
					info.BitRate = int(float64(size) * 8 / info.Duration)
				}
				return info, nil
			}
		}
	}

	// Check first 16 frames to distinguish CBR from headerless VBR.
	audioBytes := audioEnd - frameOffset
	isCBR := true
	pos := frameOffset + int64(first.frameSize)
	for checked := 0; checked < 16 && pos+4 <= audioEnd; checked++ {
		var h [4]byte
		if _, err := r.ReadAt(h[:], pos); err != nil {
			break
		}
		f, ok := parseMPEGFrameHeader(h[:])
		if !ok {
			break
		}
		if f.bitrate != first.bitrate || f.version != first.version || f.layer != first.layer {
			isCBR = false
			break
		}
		pos += int64(f.frameSize)
	}
	if isCBR {
		info.Duration = float64(audioBytes) * 8.0 / float64(first.bitrate*1000)
		info.BitRate = first.bitrate * 1000
		return info, nil
	}

	// Headerless VBR: walk frames sequentially via buffered reader.
	sr := io.NewSectionReader(r, frameOffset, audioEnd-frameOffset)
	br := bufio.NewReaderSize(sr, 64*1024)
	var totalSamples int64
	var rem = audioEnd - frameOffset
	for rem >= 4 {
		h, err := br.Peek(4)
		if err != nil {
			break
		}
		f, ok := parseMPEGFrameHeader(h)
		if !ok {
			if _, err := br.Discard(1); err != nil {
				break
			}
			rem--
			continue
		}
		if int64(f.frameSize) > rem {
			break
		}
		totalSamples += int64(f.samples)
		if _, err := br.Discard(f.frameSize); err != nil {
			break
		}
		rem -= int64(f.frameSize)
	}
	if totalSamples == 0 {
		return nativeAudioInfo{}, errors.New("no playable mp3 frames")
	}
	info.Duration = float64(totalSamples) / float64(first.sampleRate)
	info.BitRate = int(float64(audioBytes) * 8 / info.Duration)
	return info, nil
}

func parseID3Extras(r io.ReaderAt, version, flags byte, tagSize int) (cover []byte, ext string, lyrics string) {
	if version != 2 && version != 3 && version != 4 {
		return nil, "", ""
	}
	data := make([]byte, tagSize)
	if _, err := r.ReadAt(data, 10); err != nil {
		return nil, "", ""
	}
	if version == 3 && flags&0x80 != 0 {
		data = bytes.ReplaceAll(data, []byte{0xff, 0}, []byte{0xff})
	}
	if (version == 3 || version == 4) && flags&0x40 != 0 {
		if len(data) < 4 {
			return nil, "", ""
		}
		var extSize int
		if version == 3 {
			extSize = int(binary.BigEndian.Uint32(data[:4])) + 4
		} else {
			extSize = synchsafeMusicSize(data[:4])
		}
		if extSize < 4 || extSize > len(data) {
			return nil, "", ""
		}
		data = data[extSize:]
	}
	var picType byte = 255
	if version == 2 {
		for len(data) >= 6 && data[0] != 0 {
			frame := string(data[:3])
			fsize := int(data[3])<<16 | int(data[4])<<8 | int(data[5])
			data = data[6:]
			if fsize < 0 || fsize > len(data) {
				break
			}
			payload := data[:fsize]
			data = data[fsize:]
			if frame == "PIC" && len(payload) > 6 && picType != 3 {
				enc := payload[0]
				pt := payload[4]
				rest := skipID3TextTerminator(payload[5:], enc)
				if validMusicCover(rest) && (len(cover) == 0 || pt == 3) {
					cover, ext, picType = rest, coverExt(rest), pt
				}
			}
		}
		return cover, ext, lyrics
	}

	for len(data) >= 10 && data[0] != 0 {
		frame := string(data[:4])
		var fsize int
		if version == 4 {
			fsize = synchsafeMusicSize(data[4:8])
		} else {
			fsize = int(binary.BigEndian.Uint32(data[4:8]))
		}
		frameFlags := data[9]
		data = data[10:]
		if fsize < 0 || fsize > len(data) {
			break
		}
		payload := data[:fsize]
		data = data[fsize:]
		if (version == 3 && frameFlags&0xe0 != 0) || (version == 4 && frameFlags&0x4c != 0) {
			continue
		}
		if version == 4 {
			if frameFlags&0x01 != 0 {
				if len(payload) < 4 {
					continue
				}
				payload = payload[4:]
			}
			if flags&0x80 != 0 || frameFlags&0x02 != 0 {
				payload = bytes.ReplaceAll(payload, []byte{0xff, 0}, []byte{0xff})
			}
		}
		switch frame {
		case "APIC":
			if len(payload) < 4 || picType == 3 {
				continue
			}
			enc := payload[0]
			mimeEnd := bytes.IndexByte(payload[1:], 0)
			if mimeEnd < 0 {
				continue
			}
			afterMime := payload[1+mimeEnd+1:]
			if len(afterMime) < 2 {
				continue
			}
			pt := afterMime[0]
			img := skipID3TextTerminator(afterMime[1:], enc)
			if validMusicCover(img) && (len(cover) == 0 || pt == 3) {
				cover, ext, picType = img, coverExt(img), pt
			}
		case "USLT":
			if lyrics != "" || len(payload) < 5 {
				continue
			}
			enc := payload[0]
			textBytes := skipID3TextTerminator(payload[4:], enc)
			if decoded := decodeID3String(enc, textBytes); strings.TrimSpace(decoded) != "" {
				lyrics = strings.TrimSpace(decoded)
			}
		}
	}
	return cover, ext, lyrics
}

func skipID3TextTerminator(b []byte, enc byte) []byte {
	if enc == 1 || enc == 2 {
		for i := 0; i+1 < len(b); i += 2 {
			if b[i] == 0 && b[i+1] == 0 {
				return b[i+2:]
			}
		}
		return nil
	}
	idx := bytes.IndexByte(b, 0)
	if idx < 0 {
		return nil
	}
	return b[idx+1:]
}

func decodeID3String(enc byte, raw []byte) string {
	var out []byte
	var err error
	switch enc {
	case 0:
		out, err = charmap.ISO8859_1.NewDecoder().Bytes(raw)
	case 1:
		out, err = unicode.UTF16(unicode.BigEndian, unicode.UseBOM).NewDecoder().Bytes(raw)
	case 2:
		out, err = unicode.UTF16(unicode.BigEndian, unicode.IgnoreBOM).NewDecoder().Bytes(raw)
	case 3:
		out = raw
	default:
		return ""
	}
	if err != nil {
		return ""
	}
	return strings.TrimSpace(strings.ReplaceAll(string(out), "\x00", ""))
}

// --- MP4 / M4A ---

func probeMP4Native(r io.ReaderAt, size int64) (nativeAudioInfo, error) {
	var info nativeAudioInfo
	var mvhdDuration float64
	var audioTrackID uint32
	var audioTimescale uint32
	var defaultSampleDur = map[uint32]uint32{}
	var fragDurationTicks uint64
	foundAudio := false

	walkMP4Boxes(r, 0, size, func(boxType string, payloadStart, payloadEnd int64) bool {
		switch boxType {
		case "moov":
			walkMP4Boxes(r, payloadStart, payloadEnd, func(mt string, ms, me int64) bool {
				switch mt {
				case "mvhd":
					if d := parseMP4MVHD(r, ms, me); d > 0 {
						mvhdDuration = d
					}
				case "trak":
					if !foundAudio {
						if ti, tid, ts, ok := parseMP4AudioTrack(r, ms, me); ok {
							info.Duration = ti.Duration
							info.SampleRate = ti.SampleRate
							info.Channels = ti.Channels
							info.Codec = ti.Codec
							info.BitRate = ti.BitRate
							audioTrackID = tid
							audioTimescale = ts
							foundAudio = true
						}
					}
				case "mvex":
					walkMP4Boxes(r, ms, me, func(xt string, xs, xe int64) bool {
						if xt == "trex" && xe-xs >= 24 {
							var b [24]byte
							if _, err := r.ReadAt(b[:], xs); err == nil {
								tid := binary.BigEndian.Uint32(b[4:8])
								dur := binary.BigEndian.Uint32(b[12:16])
								if dur > 0 {
									defaultSampleDur[tid] = dur
								}
							}
						}
						return true
					})
				case "udta":
					walkMP4Boxes(r, ms, me, func(ut string, us, ue int64) bool {
						if ut == "meta" && us+4 <= ue {
							walkMP4Boxes(r, us+4, ue, func(it string, is, ie int64) bool {
								if it == "ilst" {
									parseMP4IlstExtras(r, is, ie, &info)
								}
								return true
							})
						}
						return true
					})
				}
				return true
			})
		case "moof":
			if foundAudio && info.Duration <= 0 && audioTimescale > 0 {
				fragDurationTicks += parseMP4MoofDurationTicks(r, payloadStart, payloadEnd, audioTrackID, defaultSampleDur[audioTrackID])
			}
		}
		return true
	})

	if !foundAudio {
		return nativeAudioInfo{}, errors.New("no audio track in mp4")
	}
	if info.Duration <= 0 {
		info.Duration = mvhdDuration
	}
	if info.Duration <= 0 && fragDurationTicks > 0 && audioTimescale > 0 {
		info.Duration = float64(fragDurationTicks) / float64(audioTimescale)
	}
	if info.Duration <= 0 {
		return nativeAudioInfo{}, errors.New("missing mp4 duration")
	}
	if info.BitRate <= 0 {
		info.BitRate = int(float64(size) * 8 / info.Duration)
	}
	return info, nil
}

func parseMP4MoofDurationTicks(r io.ReaderAt, start, end int64, audioTrackID uint32, trexDefaultDur uint32) uint64 {
	var total uint64
	walkMP4Boxes(r, start, end, func(bt string, s, e int64) bool {
		if bt != "traf" {
			return true
		}
		var (
			trackID    uint32
			defaultDur = trexDefaultDur
			trafTicks  uint64
		)
		walkMP4Boxes(r, s, e, func(tt string, ts, te int64) bool {
			switch tt {
			case "tfhd":
				if te-ts < 8 {
					return true
				}
				buf := make([]byte, min(te-ts, int64(32)))
				if _, err := r.ReadAt(buf, ts); err != nil {
					return true
				}
				flags := uint32(buf[1])<<16 | uint32(buf[2])<<8 | uint32(buf[3])
				trackID = binary.BigEndian.Uint32(buf[4:8])
				pos := 8
				if flags&0x000001 != 0 { // base_data_offset
					pos += 8
				}
				if flags&0x000002 != 0 { // sample_description_index
					pos += 4
				}
				if flags&0x000008 != 0 && pos+4 <= len(buf) { // default_sample_duration
					defaultDur = binary.BigEndian.Uint32(buf[pos : pos+4])
				}
			case "trun":
				if audioTrackID != 0 && trackID != 0 && trackID != audioTrackID {
					return true
				}
				if te-ts < 8 {
					return true
				}
				var hdr [8]byte
				if _, err := r.ReadAt(hdr[:], ts); err != nil {
					return true
				}
				flags := uint32(hdr[1])<<16 | uint32(hdr[2])<<8 | uint32(hdr[3])
				count := uint64(binary.BigEndian.Uint32(hdr[4:8]))
				if flags&0x000100 == 0 { // no per-sample duration
					trafTicks += count * uint64(defaultDur)
					return true
				}
				pos := ts + 8
				if flags&0x000001 != 0 { // data_offset
					pos += 4
				}
				if flags&0x000004 != 0 { // first_sample_flags
					pos += 4
				}
				entrySize := int64(4)
				if flags&0x000200 != 0 {
					entrySize += 4
				}
				if flags&0x000400 != 0 {
					entrySize += 4
				}
				if flags&0x000800 != 0 {
					entrySize += 4
				}
				if pos >= te {
					return true
				}
				rem := te - pos
				maxEntries := uint64(rem / entrySize)
				if count > maxEntries {
					count = maxEntries
				}
				if rem <= 1<<20 {
					buf := make([]byte, rem)
					if _, err := r.ReadAt(buf, pos); err == nil {
						for i := uint64(0); i < count; i++ {
							off := int64(i) * entrySize
							trafTicks += uint64(binary.BigEndian.Uint32(buf[off : off+4]))
						}
					}
				}
			}
			return true
		})
		if audioTrackID == 0 || trackID == audioTrackID {
			total += trafTicks
		}
		return true
	})
	return total
}

func walkMP4Boxes(r io.ReaderAt, start, end int64, fn func(boxType string, payloadStart, payloadEnd int64) bool) {
	for pos := start; pos+8 <= end; {
		var hdr [8]byte
		if _, err := r.ReadAt(hdr[:], pos); err != nil {
			return
		}
		boxSize := int64(binary.BigEndian.Uint32(hdr[0:4]))
		boxType := string(hdr[4:8])
		headerSize := int64(8)
		if boxSize == 1 {
			if pos+16 > end {
				return
			}
			var ext [8]byte
			if _, err := r.ReadAt(ext[:], pos+8); err != nil {
				return
			}
			boxSize = int64(binary.BigEndian.Uint64(ext[:]))
			headerSize = 16
		} else if boxSize == 0 {
			boxSize = end - pos
		}
		if boxSize < headerSize || pos+boxSize > end {
			return
		}
		if !fn(boxType, pos+headerSize, pos+boxSize) {
			return
		}
		pos += boxSize
	}
}

func parseMP4MVHD(r io.ReaderAt, start, end int64) float64 {
	n := end - start
	if n < 24 {
		return 0
	}
	buf := make([]byte, min(n, int64(36)))
	if _, err := r.ReadAt(buf, start); err != nil {
		return 0
	}
	ver := buf[0]
	if ver == 0 && len(buf) >= 20 {
		timescale := binary.BigEndian.Uint32(buf[12:16])
		duration := binary.BigEndian.Uint32(buf[16:20])
		if timescale > 0 {
			return float64(duration) / float64(timescale)
		}
	} else if ver == 1 && len(buf) >= 32 {
		timescale := binary.BigEndian.Uint32(buf[20:24])
		duration := binary.BigEndian.Uint64(buf[24:32])
		if timescale > 0 {
			return float64(duration) / float64(timescale)
		}
	}
	return 0
}

func parseMP4AudioTrack(r io.ReaderAt, start, end int64) (nativeAudioInfo, uint32, uint32, bool) {
	var isAudio bool
	var trackID uint32
	var timescale uint32
	var ti nativeAudioInfo
	walkMP4Boxes(r, start, end, func(bt string, s, e int64) bool {
		switch bt {
		case "tkhd":
			if e-s >= 20 {
				var b [28]byte
				n := min(e-s, int64(28))
				if _, err := r.ReadAt(b[:n], s); err == nil {
					if b[0] == 0 {
						trackID = binary.BigEndian.Uint32(b[12:16])
					} else if b[0] == 1 && n >= 24 {
						trackID = binary.BigEndian.Uint32(b[20:24])
					}
				}
			}
		case "mdia":
			walkMP4Boxes(r, s, e, func(mt string, ms, me int64) bool {
				switch mt {
				case "hdlr":
					if me-ms >= 12 {
						var b [12]byte
						if _, err := r.ReadAt(b[:], ms); err == nil && string(b[8:12]) == "soun" {
							isAudio = true
						}
					}
				case "mdhd":
					if me-ms >= 24 {
						buf := make([]byte, min(me-ms, int64(36)))
						if _, err := r.ReadAt(buf, ms); err == nil {
							if buf[0] == 0 && len(buf) >= 20 {
								timescale = binary.BigEndian.Uint32(buf[12:16])
								dur := binary.BigEndian.Uint32(buf[16:20])
								if timescale > 0 && dur > 0 {
									ti.Duration = float64(dur) / float64(timescale)
								}
							} else if buf[0] == 1 && len(buf) >= 32 {
								timescale = binary.BigEndian.Uint32(buf[20:24])
								dur := binary.BigEndian.Uint64(buf[24:32])
								if timescale > 0 && dur > 0 {
									ti.Duration = float64(dur) / float64(timescale)
								}
							}
						}
					}
				case "minf":
					walkMP4Boxes(r, ms, me, func(nt string, ns, ne int64) bool {
						if nt == "stbl" {
							walkMP4Boxes(r, ns, ne, func(st string, ss, se int64) bool {
								if st == "stsd" {
									parseMP4STSD(r, ss, se, &ti)
								}
								return true
							})
						}
						return true
					})
				}
				return true
			})
		}
		return true
	})
	if !isAudio || ti.Channels <= 0 || ti.SampleRate <= 0 {
		return nativeAudioInfo{}, 0, 0, false
	}
	return ti, trackID, timescale, true
}

func parseMP4STSD(r io.ReaderAt, start, end int64, ti *nativeAudioInfo) {
	if end-start < 8 {
		return
	}
	walkMP4Boxes(r, start+8, end, func(entryType string, s, e int64) bool {
		if e-s < 28 {
			return true
		}
		var codec string
		switch entryType {
		case "mp4a":
			codec = "aac"
		case "alac":
			codec = "alac"
		case "fLaC":
			codec = "flac"
		case "Opus":
			codec = "opus"
		case "ac-3":
			codec = "ac3"
		case "ec-3":
			codec = "eac3"
		default:
			return true
		}
		var hdr [28]byte
		if _, err := r.ReadAt(hdr[:], s); err != nil {
			return true
		}
		channels := int(binary.BigEndian.Uint16(hdr[16:18]))
		sampleRate := int(binary.BigEndian.Uint32(hdr[24:28]) >> 16)
		ti.Codec = codec
		ti.Channels = channels
		ti.SampleRate = sampleRate
		// Inspect codec-specific sub-boxes (esds / alac / dOps) for accurate params & bitrate.
		walkMP4Boxes(r, s+28, e, func(st string, ss, se int64) bool {
			switch st {
			case "esds":
				if sr, ch, br := parseMP4ESDS(r, ss, se); sr > 0 {
					ti.SampleRate = sr
					if ch > 0 {
						ti.Channels = ch
					}
					if br > 0 {
						ti.BitRate = br
					}
				} else if br > 0 {
					ti.BitRate = br
				}
			case "alac":
				if se-ss >= 28 {
					var buf [28]byte
					if _, err := r.ReadAt(buf[:], ss); err == nil {
						ch := int(buf[13])
						sr := int(binary.BigEndian.Uint32(buf[24:28]))
						if ch > 0 {
							ti.Channels = ch
						}
						if sr > 0 {
							ti.SampleRate = sr
						}
					}
				}
			case "dOps":
				if se-ss >= 11 {
					var buf [11]byte
					if _, err := r.ReadAt(buf[:], ss); err == nil {
						if buf[1] > 0 {
							ti.Channels = int(buf[1])
						}
						ti.SampleRate = 48000
					}
				}
			}
			return true
		})
		return false
	})
}

func readMP4DescrLen(data []byte, pos int) (int, int) {
	length := 0
	for i := 0; i < 4 && pos < len(data); i++ {
		b := data[pos]
		pos++
		length = (length << 7) | int(b&0x7f)
		if b&0x80 == 0 {
			return length, pos
		}
	}
	return length, pos
}

var aacSampleRates = [13]int{
	96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350,
}

func parseMP4ESDS(r io.ReaderAt, start, end int64) (sampleRate, channels, bitRate int) {
	n := end - start
	if n < 8 || n > 4096 {
		return 0, 0, 0
	}
	buf := make([]byte, n)
	if _, err := r.ReadAt(buf, start); err != nil {
		return 0, 0, 0
	}
	pos := 4 // version + flags
	for pos < len(buf) {
		tag := buf[pos]
		pos++
		length, next := readMP4DescrLen(buf, pos)
		pos = next
		if length <= 0 || pos+length > len(buf) {
			break
		}
		switch tag {
		case 0x03: // ES_Descriptor
			if length < 3 {
				return
			}
			flags := buf[pos+2]
			pos += 3
			if flags&0x80 != 0 {
				pos += 2
			}
			if flags&0x40 != 0 && pos < len(buf) {
				pos += 1 + int(buf[pos])
			}
			if flags&0x20 != 0 {
				pos += 2
			}
		case 0x04: // DecoderConfigDescriptor
			if length >= 13 {
				avg := binary.BigEndian.Uint32(buf[pos+9 : pos+13])
				if avg > 0 {
					bitRate = int(avg)
				}
				pos += 13
			} else {
				return
			}
		case 0x05: // DecoderSpecificInfo (AudioSpecificConfig)
			if length >= 2 {
				cfg := buf[pos : pos+length]
				srIdx := int(((cfg[0] & 0x07) << 1) | (cfg[1] >> 7))
				if srIdx < len(aacSampleRates) {
					sampleRate = aacSampleRates[srIdx]
				} else if srIdx == 15 && length >= 5 {
					sr := (int(cfg[1]&0x7f) << 17) | (int(cfg[2]) << 9) | (int(cfg[3]) << 1) | int(cfg[4]>>7)
					if sr > 0 {
						sampleRate = sr
					}
					ch := int((cfg[4] >> 3) & 0x0f)
					if ch > 0 {
						channels = ch
					}
					return sampleRate, channels, bitRate
				}
				ch := int((cfg[1] >> 3) & 0x0f)
				if ch > 0 {
					channels = ch
				}
			}
			return sampleRate, channels, bitRate
		default:
			pos += length
		}
	}
	return sampleRate, channels, bitRate
}

func parseMP4IlstExtras(r io.ReaderAt, start, end int64, info *nativeAudioInfo) {
	walkMP4Boxes(r, start, end, func(atom string, s, e int64) bool {
		switch atom {
		case "covr":
			if len(info.CoverData) > 0 {
				return true
			}
			walkMP4Boxes(r, s, e, func(dt string, ds, de int64) bool {
				if dt == "data" && de-ds > 8 && de-ds <= nativeAudioMaxCoverBytes+8 {
					dataLen := de - ds - 8
					img := make([]byte, dataLen)
					if _, err := r.ReadAt(img, ds+8); err == nil && validMusicCover(img) {
						info.CoverData = img
						info.CoverExt = coverExt(img)
						return false
					}
				}
				return true
			})
		case "\xa9lyr":
			if info.Lyrics != "" {
				return true
			}
			walkMP4Boxes(r, s, e, func(dt string, ds, de int64) bool {
				if dt == "data" && de-ds > 8 && de-ds <= 512*1024+8 {
					txt := make([]byte, de-ds-8)
					if _, err := r.ReadAt(txt, ds+8); err == nil {
						if trimmed := strings.TrimSpace(string(txt)); trimmed != "" {
							info.Lyrics = trimmed
							return false
						}
					}
				}
				return true
			})
		}
		return true
	})
}

// --- Ogg Vorbis / Opus ---

type oggPage struct {
	headerType byte
	granule    int64
	serial     uint32
	pageSeq    uint32
	segments   []byte
	bodyOffset int64
	totalSize  int64
}

func readOggPage(r io.ReaderAt, offset, size int64) (oggPage, bool) {
	if offset+27 > size {
		return oggPage{}, false
	}
	var hdr [27]byte
	if _, err := r.ReadAt(hdr[:], offset); err != nil {
		return oggPage{}, false
	}
	if string(hdr[0:4]) != "OggS" || hdr[4] != 0 {
		return oggPage{}, false
	}
	nSeg := int(hdr[26])
	if offset+27+int64(nSeg) > size {
		return oggPage{}, false
	}
	segs := make([]byte, nSeg)
	if nSeg > 0 {
		if _, err := r.ReadAt(segs, offset+27); err != nil {
			return oggPage{}, false
		}
	}
	var bodyLen int64
	for _, s := range segs {
		bodyLen += int64(s)
	}
	total := 27 + int64(nSeg) + bodyLen
	if offset+total > size {
		return oggPage{}, false
	}
	return oggPage{
		headerType: hdr[5],
		granule:    int64(binary.LittleEndian.Uint64(hdr[6:14])),
		serial:     binary.LittleEndian.Uint32(hdr[14:18]),
		pageSeq:    binary.LittleEndian.Uint32(hdr[18:22]),
		segments:   segs,
		bodyOffset: offset + 27 + int64(nSeg),
		totalSize:  total,
	}, true
}

func probeOggNative(r io.ReaderAt, size int64) (nativeAudioInfo, error) {
	first, ok := readOggPage(r, 0, size)
	if !ok {
		return nativeAudioInfo{}, errors.New("invalid ogg header")
	}
	serial := first.serial
	var info nativeAudioInfo
	var preSkip uint16
	var isOpus, isVorbis bool

	// Reassemble the first two packets (ID header + comment header) across pages.
	const maxHeaderBytes = 12 << 20
	var curPacket bytes.Buffer
	packetIdx := 0
	offset := int64(0)
	for offset < size && packetIdx < 2 {
		p, ok := readOggPage(r, offset, size)
		if !ok {
			break
		}
		offset += p.totalSize
		if p.serial != serial {
			continue
		}
		bodyPos := p.bodyOffset
		for _, seg := range p.segments {
			segLen := int64(seg)
			if segLen > 0 && curPacket.Len() < maxHeaderBytes {
				toRead := segLen
				if curPacket.Len()+int(toRead) > maxHeaderBytes {
					toRead = int64(maxHeaderBytes - curPacket.Len())
				}
				chunk := make([]byte, toRead)
				if _, err := r.ReadAt(chunk, bodyPos); err != nil {
					break
				}
				curPacket.Write(chunk)
			}
			bodyPos += segLen
			if seg < 255 {
				pkt := curPacket.Bytes()
				if packetIdx == 0 {
					if len(pkt) >= 19 && string(pkt[0:8]) == "OpusHead" {
						isOpus = true
						info.Codec = "opus"
						info.Channels = int(pkt[9])
						preSkip = binary.LittleEndian.Uint16(pkt[10:12])
						info.SampleRate = 48000
					} else if len(pkt) >= 30 && string(pkt[0:7]) == "\x01vorbis" {
						isVorbis = true
						info.Codec = "vorbis"
						info.Channels = int(pkt[11])
						info.SampleRate = int(binary.LittleEndian.Uint32(pkt[12:16]))
						nom := int32(binary.LittleEndian.Uint32(pkt[20:24]))
						if nom > 0 {
							info.BitRate = int(nom)
						}
					} else {
						return nativeAudioInfo{}, errors.New("unsupported ogg codec")
					}
				} else if packetIdx == 1 {
					if isOpus && len(pkt) >= 8 && string(pkt[0:8]) == "OpusTags" {
						info.Tags, info.CoverData, info.CoverExt = parseVorbisCommentBlock(pkt[8:])
					} else if isVorbis && len(pkt) >= 7 && string(pkt[0:7]) == "\x03vorbis" {
						info.Tags, info.CoverData, info.CoverExt = parseVorbisCommentBlock(pkt[7:])
					}
				}
				curPacket.Reset()
				packetIdx++
				if packetIdx >= 2 {
					break
				}
			}
		}
	}
	if !isOpus && !isVorbis {
		return nativeAudioInfo{}, errors.New("no vorbis or opus stream found")
	}
	if info.SampleRate <= 0 || info.Channels <= 0 {
		return nativeAudioInfo{}, errors.New("invalid ogg stream params")
	}

	// Find last granule position for matching serial by scanning from the tail.
	lastGranule := findLastOggGranule(r, size, serial)
	if lastGranule <= 0 {
		return nativeAudioInfo{}, errors.New("missing ogg granule position")
	}
	if isOpus {
		samples := lastGranule
		if lastGranule > int64(preSkip) {
			samples = lastGranule - int64(preSkip)
		}
		info.Duration = float64(samples) / 48000.0
	} else {
		info.Duration = float64(lastGranule) / float64(info.SampleRate)
	}
	if info.Duration > 0 {
		info.BitRate = int(float64(size) * 8 / info.Duration)
	}
	return info, nil
}

func findLastOggGranule(r io.ReaderAt, size int64, serial uint32) int64 {
	// Ogg max page size is ~65307 bytes; scan last 64 KiB first, then widen if needed.
	windows := []int64{65536, 512 * 1024, size}
	for _, win := range windows {
		start := max(int64(0), size-win)
		bufLen := size - start
		buf := make([]byte, bufLen)
		if _, err := r.ReadAt(buf, start); err != nil {
			continue
		}
		for i := len(buf) - 27; i >= 0; i-- {
			if buf[i] != 'O' || buf[i+1] != 'g' || buf[i+2] != 'g' || buf[i+3] != 'S' || buf[i+4] != 0 {
				continue
			}
			pSerial := binary.LittleEndian.Uint32(buf[i+14 : i+18])
			if pSerial != serial {
				continue
			}
			nSeg := int(buf[i+26])
			if i+27+nSeg > len(buf) {
				continue
			}
			var bodyLen int
			for _, s := range buf[i+27 : i+27+nSeg] {
				bodyLen += int(s)
			}
			if i+27+nSeg+bodyLen > len(buf) {
				continue
			}
			granule := int64(binary.LittleEndian.Uint64(buf[i+6 : i+14]))
			if granule > 0 {
				return granule
			}
		}
		if start == 0 {
			break
		}
	}
	return 0
}

func parseVorbisCommentBlock(data []byte) (tags map[string][]string, cover []byte, ext string) {
	if len(data) < 4 {
		return nil, nil, ""
	}
	vendorLen := binary.LittleEndian.Uint32(data[:4])
	data = data[4:]
	if len(data) < 4 || uint64(vendorLen) > uint64(len(data)-4) {
		return nil, nil, ""
	}
	data = data[vendorLen:]
	count := binary.LittleEndian.Uint32(data[:4])
	data = data[4:]
	tags = map[string][]string{}
	var picType uint32 = 999
	for range count {
		if len(data) < 4 {
			break
		}
		sz := binary.LittleEndian.Uint32(data[:4])
		data = data[4:]
		if uint64(sz) > uint64(len(data)) {
			break
		}
		entry := string(data[:sz])
		data = data[sz:]
		k, v, ok := strings.Cut(entry, "=")
		if !ok {
			continue
		}
		k = strings.ToLower(strings.TrimSpace(k))
		if k == "metadata_block_picture" {
			if picType != 3 {
				if raw, err := base64.StdEncoding.DecodeString(strings.TrimSpace(v)); err == nil {
					if img, imgExt, pt := parseFLACPicture(raw); len(img) > 0 && (len(cover) == 0 || pt == 3) {
						cover, ext, picType = img, imgExt, pt
					}
				}
			}
			continue
		}
		switch k {
		case "albumartist":
			k = "album_artist"
		case "tracknumber":
			k = "track"
		case "discnumber":
			k = "disc"
		}
		tags[k] = append(tags[k], v)
	}
	return tags, cover, ext
}

// oggMusicTags reads VorbisComment tags directly from Ogg Vorbis/Opus files.
func oggMusicTags(r io.ReaderAt) map[string][]string {
	if r == nil {
		return nil
	}
	var size int64
	if st, ok := r.(interface {
		Seek(int64, int) (int64, error)
	}); ok {
		cur, _ := st.Seek(0, io.SeekCurrent)
		end, err := st.Seek(0, io.SeekEnd)
		_, _ = st.Seek(cur, io.SeekStart)
		if err == nil {
			size = end
		}
	}
	if size <= 0 {
		return nil
	}
	first, ok := readOggPage(r, 0, size)
	if !ok {
		return nil
	}
	serial := first.serial
	var curPacket bytes.Buffer
	packetIdx := 0
	offset := int64(0)
	var isOpus, isVorbis bool
	for offset < size && packetIdx < 2 {
		p, ok := readOggPage(r, offset, size)
		if !ok {
			break
		}
		offset += p.totalSize
		if p.serial != serial {
			continue
		}
		bodyPos := p.bodyOffset
		var segment [255]byte
		for _, seg := range p.segments {
			segLen := int64(seg)
			if segLen > 0 && curPacket.Len() < 12<<20 {
				chunk := segment[:seg]
				if _, err := r.ReadAt(chunk, bodyPos); err != nil {
					break
				}
				curPacket.Write(chunk)
			}
			bodyPos += segLen
			if seg < 255 {
				pkt := curPacket.Bytes()
				if packetIdx == 0 {
					if len(pkt) >= 19 && string(pkt[0:8]) == "OpusHead" {
						isOpus = true
					} else if len(pkt) >= 30 && string(pkt[0:7]) == "\x01vorbis" {
						isVorbis = true
					} else {
						return nil
					}
				} else if packetIdx == 1 {
					if isOpus && len(pkt) >= 8 && string(pkt[0:8]) == "OpusTags" {
						tags, _, _ := parseVorbisCommentBlock(pkt[8:])
						return tags
					}
					if isVorbis && len(pkt) >= 7 && string(pkt[0:7]) == "\x03vorbis" {
						tags, _, _ := parseVorbisCommentBlock(pkt[7:])
						return tags
					}
					return nil
				}
				curPacket.Reset()
				packetIdx++
			}
		}
	}
	return nil
}
