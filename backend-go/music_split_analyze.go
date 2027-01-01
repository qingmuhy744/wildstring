package main

import (
	"bufio"
	"context"
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"math"
	"os"
	"os/exec"
	"regexp"
	"slices"
	"strings"
	"time"
)

type splitSegment struct {
	Index       int    `json:"index"`
	Title       string `json:"title"`
	Version     string `json:"version"`
	StartMS     int64  `json:"start_ms"`
	EndMS       int64  `json:"end_ms"`
	FadeInMS    int64  `json:"fade_in_ms,omitempty"`
	FadeOutMS   int64  `json:"fade_out_ms,omitempty"`
	TrackNumber int    `json:"track_number"`
	PartNumber  *int   `json:"part_number"`
}

type splitSilence struct {
	StartMS    int64 `json:"start_ms"`
	EndMS      int64 `json:"end_ms"`
	DurationMS int64 `json:"duration_ms"`
}

type splitAnalysis struct {
	TrackID          string         `json:"track_id"`
	Title            string         `json:"title"`
	DurationMS       int64          `json:"duration_ms"`
	Waveform         []float64      `json:"waveform"`
	Mode             string         `json:"mode"`
	Segments         []splitSegment `json:"segments"`
	TrimmedSilences  []splitSilence `json:"trimmed_silences"`
	NumberingDefault string         `json:"numbering_default"`
}

const splitFrameMS = 20

func analyzeSplit(ctx context.Context, file *os.File, title, version string, expected int) (splitAnalysis, error) {
	ctx, cancel := context.WithTimeout(ctx, 30*time.Second)
	defer cancel()
	cmd := exec.CommandContext(ctx, "ffmpeg", "-nostdin", "-v", "error", "-xerror", "-protocol_whitelist", "file,pipe",
		"-i", "/dev/fd/3", "-map", "0:a:0", "-ac", "1", "-af", "aresample=2000:filter_size=8", "-f", "s16le", "pipe:1")
	cmd.ExtraFiles = []*os.File{file}
	out, err := cmd.StdoutPipe()
	if err != nil {
		return splitAnalysis{}, err
	}
	if err := cmd.Start(); err != nil {
		return splitAnalysis{}, err
	}

	// At 2 kHz mono we need only four bytes per ms. Keep per-frame mean
	// squares, so a long recording never requires storing the entire PCM.
	const maxBytes = 4 * 60 * 60 * 2000 * 2 // four hours of mono s16le
	reader := bufio.NewReader(out)
	var frame [4 * splitFrameMS]byte
	var bytesRead int64
	var power []float64
	for {
		n, err := io.ReadFull(reader, frame[:])
		if err == io.EOF {
			break
		}
		bytesRead += int64(n)
		if (err != nil && err != io.ErrUnexpectedEOF) || n%2 != 0 || bytesRead > maxBytes {
			cancel()
			_ = cmd.Wait()
			return splitAnalysis{}, errors.New("invalid or oversized split audio")
		}
		var sum int64
		for i := 0; i < n; i += 2 {
			sample := int64(int16(binary.LittleEndian.Uint16(frame[i:])))
			sum += sample * sample
		}
		power = append(power, float64(sum)/float64(n/2)/(32768*32768))
	}
	if err := cmd.Wait(); err != nil {
		return splitAnalysis{}, err
	}
	if len(power) == 0 {
		return splitAnalysis{}, errors.New("empty split audio")
	}
	return suggestSplit(power, (bytesRead+2)/4, title, version, expected), nil
}

func suggestSplit(power []float64, duration int64, title, version string, expected int) splitAnalysis {
	result := splitAnalysis{
		DurationMS: duration, Waveform: make([]float64, 120), Mode: "manual",
		Segments: splitAtSilences(power, duration), TrimmedSilences: []splitSilence{},
	}
	var peak float64
	for i := range result.Waveform {
		lo := i * len(power) / len(result.Waveform)
		hi := max(lo+1, (i+1)*len(power)/len(result.Waveform))
		var sum float64
		for _, p := range power[lo:hi] {
			sum += p
		}
		result.Waveform[i] = math.Sqrt(sum / float64(hi-lo))
		peak = max(peak, result.Waveform[i])
	}
	if peak > 0 {
		for i := range result.Waveform {
			result.Waveform[i] /= peak
		}
	}

	var prev int64
	for _, part := range result.Segments {
		if part.StartMS > prev {
			result.TrimmedSilences = append(result.TrimmedSilences, splitSilence{prev, part.StartMS, part.StartMS - prev})
		}
		prev = part.EndMS
	}
	if prev < duration {
		result.TrimmedSilences = append(result.TrimmedSilences, splitSilence{prev, duration, duration - prev})
	}
	if len(result.TrimmedSilences) > 0 {
		result.Mode = "silence"
	}

	names, suffix := splitMedleyNames(title)
	if expected == 0 {
		expected = len(names)
	}
	if len(result.Segments) < expected {
		parts := splitAtValleys(power, result.Segments, expected)
		if len(parts) > len(result.Segments) {
			result.Segments, result.Mode = parts, "medley"
		}
	}
	for i := range result.Segments {
		part := &result.Segments[i]
		part.Index, part.Title, part.Version = i+1, title, version
		if len(names) == len(result.Segments) {
			part.Title = names[i]
			if version == "" {
				part.Version = suffix
			}
		} else if len(result.Segments) > 1 {
			part.Title = fmt.Sprintf("%s %d", title, i+1)
		}
	}
	return result
}

func splitAtSilences(power []float64, duration int64) []splitSegment {
	threshold := math.Pow(10, -45.0/10)
	parts := []splitSegment{{EndMS: duration}}
	for i := 0; i < len(power); {
		if power[i] >= threshold {
			i++
			continue
		}
		start := int64(i) * splitFrameMS
		for i < len(power) && power[i] < threshold {
			i++
		}
		end := min(duration, int64(i)*splitFrameMS)
		if end-start < 2500 || ((start == 0 || end == duration) && end-start < 15000) {
			continue
		}
		last := &parts[len(parts)-1]
		switch {
		case start == 0 && duration-end >= 5000:
			last.StartMS = end
		case start-last.StartMS < 5000:
			continue
		case end == duration:
			last.EndMS = start
		case duration-end >= 5000 && len(parts) < 12:
			last.EndMS = start
			parts = append(parts, splitSegment{StartMS: end, EndMS: duration})
		}
	}
	return parts
}

// Compare a sustained two-second dip to both eight-second shoulders.
// Prefix sums keep each candidate constant-time even for long recordings.
func splitAtValleys(power []float64, parts []splitSegment, expected int) []splitSegment {
	total := make([]float64, len(power)+1)
	for i, p := range power {
		total[i+1] = total[i] + p
	}
	const half = 1000 / splitFrameMS
	const side = 8000 / splitFrameMS
	for len(parts) < expected {
		best, at, score := -1, 0, 4.0 // at least 6 dB below the quieter shoulder
		for i, part := range parts {
			start := int(part.StartMS+35000) / splitFrameMS
			end := int(part.EndMS-35000) / splitFrameMS
			for j := start; j <= end; j++ {
				left := (total[j-half] - total[j-half-side]) / side
				right := (total[j+half+side] - total[j+half]) / side
				middle := (total[j+half] - total[j-half]) / (2 * half)
				if ratio := min(left, right) / max(middle, 1e-9); ratio > score {
					best, at, score = i, j, ratio
				}
			}
		}
		if best < 0 {
			break
		}
		cut := int64(at) * splitFrameMS
		tail := splitSegment{StartMS: cut, EndMS: parts[best].EndMS}
		parts[best].EndMS = cut
		parts = slices.Insert(parts, best+1, tail)
	}
	return parts
}

var (
	splitVersionLabel   = regexp.MustCompile(`(?i)\b(live|edit|version|remix|remaster(ed)?|acoustic|instrumental|demo)\b|现场|演唱会|剪辑|纯享版|混音|伴奏`)
	splitTitleSeparator = regexp.MustCompile(`[+/＋／]`)
)

func splitMedleyNames(title string) ([]string, string) {
	body, version := musicBracketSuffix(title)
	if splitVersionLabel.MatchString(version) {
		title = body
	} else {
		version = ""
	}
	names := splitTitleSeparator.Split(title, 9)
	if len(names) < 2 || len(names) > 8 {
		return nil, ""
	}
	for i, name := range names {
		names[i] = strings.TrimSpace(name)
		if names[i] == "" {
			return nil, ""
		}
	}
	return names, version
}
