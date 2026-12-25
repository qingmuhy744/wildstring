package main

import (
	"bufio"
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
	"strconv"
	"strings"
	"time"
	"unicode/utf8"

	"golang.org/x/text/encoding/simplifiedchinese"
	unicodeenc "golang.org/x/text/encoding/unicode"
)

type cueSong struct {
	File, Title, Artist string
	Number              int
	Start, Gap          int64
}
type musicCue struct {
	Title, Artist string
	Songs         []cueSong
	Raw           []byte
}

var cueWords = regexp.MustCompile(`"[^"]*"|[^[:space:]"']+`)
var cuePosition = regexp.MustCompile(`^(\d{1,4}):([0-5]\d):([0-7]\d)$`)

func parseMusicCue(data []byte) (musicCue, error) {
	sheet := musicCue{Raw: data}
	text := data
	if bytes.HasPrefix(data, []byte{0xff, 0xfe}) || bytes.HasPrefix(data, []byte{0xfe, 0xff}) {
		var err error
		text, err = unicodeenc.UTF16(unicodeenc.LittleEndian, unicodeenc.UseBOM).NewDecoder().Bytes(data)
		if err != nil {
			return sheet, errors.New("cue_encoding")
		}
	} else if !utf8.Valid(data) {
		var err error
		text, err = simplifiedchinese.GB18030.NewDecoder().Bytes(data)
		if err != nil {
			return sheet, errors.New("cue_encoding")
		}
	}
	scanner := bufio.NewScanner(bytes.NewReader(bytes.TrimPrefix(text, []byte{0xef, 0xbb, 0xbf})))
	current := -1
	var file string
	for scanner.Scan() {
		line := strings.TrimSpace(scanner.Text())
		if strings.Count(line, `"`)%2 != 0 {
			return sheet, errors.New("cue_invalid")
		}
		words := cueWords.FindAllString(line, -1)
		if len(words) == 0 {
			continue
		}
		for i := 1; i < len(words); i++ {
			words[i] = strings.Trim(words[i], `"`)
		}
		switch strings.ToUpper(words[0]) {
		case "FILE":
			if len(words) != 3 {
				return sheet, errors.New("cue_file")
			}
			raw := strings.ReplaceAll(words[1], "\\", "/")
			if !filepath.IsLocal(raw) || strings.Contains(raw, ":") || strings.Contains("/"+raw+"/", "/../") {
				return sheet, errors.New("cue_path")
			}
			file = filepath.Clean(filepath.FromSlash(raw))
			current = -1
		case "TRACK":
			if len(words) != 3 || !strings.EqualFold(words[2], "AUDIO") || file == "" {
				return sheet, errors.New("cue_track")
			}
			number, err := strconv.Atoi(words[1])
			if err != nil || number < 1 || number > 999 || (len(sheet.Songs) > 0 && sheet.Songs[len(sheet.Songs)-1].Number >= number) {
				return sheet, errors.New("cue_track_order")
			}
			sheet.Songs = append(sheet.Songs, cueSong{File: file, Number: number, Start: -1, Gap: -1})
			current = len(sheet.Songs) - 1
			if len(sheet.Songs) > 99 {
				return sheet, errors.New("cue_track_count")
			}
		case "TITLE", "PERFORMER":
			if len(words) != 2 || utf8.RuneCountInString(words[1]) > 1000 {
				return sheet, errors.New("cue_text")
			}
			if strings.EqualFold(words[0], "title") {
				if current < 0 {
					sheet.Title = words[1]
				} else {
					sheet.Songs[current].Title = words[1]
				}
			} else if current < 0 {
				sheet.Artist = words[1]
			} else {
				sheet.Songs[current].Artist = words[1]
			}
		case "INDEX":
			if current < 0 || len(words) != 3 {
				return sheet, errors.New("cue_index")
			}
			index, err := strconv.Atoi(words[1])
			groups := cuePosition.FindStringSubmatch(words[2])
			if err != nil || len(groups) != 4 || (index != 0 && index != 1) {
				return sheet, errors.New("cue_index")
			}
			minute, _ := strconv.ParseInt(groups[1], 10, 64)
			second, _ := strconv.ParseInt(groups[2], 10, 64)
			frame, _ := strconv.ParseInt(groups[3], 10, 64)
			if frame >= 75 {
				return sheet, errors.New("cue_index")
			}
			position := (minute*60+second)*75 + frame
			target := &sheet.Songs[current].Start
			if index == 0 {
				target = &sheet.Songs[current].Gap
			}
			if *target >= 0 {
				return sheet, errors.New("cue_duplicate_index")
			}
			*target = position
		case "PREGAP", "POSTGAP":
			return sheet, errors.New("cue_synthetic_gap")
		}
	}
	if err := scanner.Err(); err != nil {
		return sheet, errors.New("cue_invalid")
	}
	if len(sheet.Songs) == 0 {
		return sheet, errors.New("cue_track_count")
	}
	for _, song := range sheet.Songs {
		if song.Start < 0 || song.Gap > song.Start {
			return sheet, errors.New("cue_missing_index")
		}
	}
	return sheet, nil
}
func findMusicCue(root *os.Root, name string) (*musicCue, error) {
	folder := filepath.Dir(name)
	files, err := fs.ReadDir(root.FS(), folder)
	if err != nil {
		return nil, err
	}
	var result *musicCue
	for _, file := range files {
		if !file.Type().IsRegular() || !strings.EqualFold(filepath.Ext(file.Name()), ".cue") {
			continue
		}
		data, err := readPortableAsset(root, filepath.Join(folder, file.Name()), 512<<10)
		if err != nil {
			return nil, err
		}
		sheet, err := parseMusicCue(data)
		if err != nil {
			if strings.Contains(strings.ToLower(string(data)), strings.ToLower(filepath.Base(name))) ||
				strings.EqualFold(strings.TrimSuffix(file.Name(), filepath.Ext(file.Name())), strings.TrimSuffix(filepath.Base(name), filepath.Ext(name))) {
				return nil, err
			}
			continue
		}
		matching := []cueSong{}
		for _, track := range sheet.Songs {
			if strings.EqualFold(filepath.Join(folder, track.File), name) {
				matching = append(matching, track)
			}
		}
		if len(matching) == 0 {
			continue
		}
		if result != nil {
			return nil, errors.New("cue_conflicting_sheets")
		}
		if len(matching) > 1 && len(matching) != len(sheet.Songs) {
			return nil, errors.New("cue_multiple_images")
		}
		sheet.Songs = matching
		result = &sheet
	}
	return result, nil
}

type musicPCM struct{ Rate, Channels, Bits int }

func probeMusicPCM(ctx context.Context, file *os.File, format string) (musicPCM, error) {
	cmd := exec.CommandContext(ctx, "ffprobe", "-v", "error", "-show_entries", "stream=codec_name,sample_rate,channels,bits_per_sample,bits_per_raw_sample", "-select_streams", "a:0", "-of", "json", "/dev/fd/3")
	cmd.ExtraFiles = []*os.File{file}
	data, err := cmd.Output()
	if err != nil {
		return musicPCM{}, errors.New("audio_probe_failed")
	}
	var probe struct {
		Streams []struct {
			Codec    string `json:"codec_name"`
			Rate     string `json:"sample_rate"`
			Channels int    `json:"channels"`
			Bits     int    `json:"bits_per_sample"`
			RawBits  string `json:"bits_per_raw_sample"`
		}
	}
	if json.Unmarshal(data, &probe) != nil || len(probe.Streams) != 1 {
		return musicPCM{}, errors.New("audio_probe_failed")
	}
	stream := probe.Streams[0]
	rate, _ := strconv.Atoi(stream.Rate)
	bits := stream.Bits
	if format == "wav" && stream.Codec != "pcm_s16le" && stream.Codec != "pcm_s24le" {
		return musicPCM{}, errors.New("wav_not_integer_pcm")
	}
	if format == "flac" {
		if stream.Codec != "flac" {
			return musicPCM{}, errors.New("flac_verification_failed")
		}
		bits, _ = strconv.Atoi(stream.RawBits)
	}
	if (bits != 16 && bits != 24) || stream.Channels < 1 || stream.Channels > 8 || rate <= 0 {
		return musicPCM{}, errors.New(format + "_precision_unsupported")
	}
	return musicPCM{Rate: rate, Channels: stream.Channels, Bits: bits}, nil
}
func decodePCMMusic(ctx context.Context, file *os.File, spec musicPCM, writer io.Writer) (int64, error) {
	if _, err := file.Seek(0, io.SeekStart); err != nil {
		return 0, err
	}
	format := "s" + strconv.Itoa(spec.Bits) + "le"
	cmd := exec.CommandContext(ctx, "ffmpeg", "-nostdin", "-v", "error", "-xerror", "-protocol_whitelist", "file,pipe", "-i", "/dev/fd/3", "-map", "0:a:0",
		"-c:a", "pcm_"+format, "-f", format, "pipe:1")
	cmd.ExtraFiles = []*os.File{file}
	output, err := cmd.StdoutPipe()
	if err != nil {
		return 0, err
	}
	if err = cmd.Start(); err != nil {
		return 0, err
	}
	count, readErr := io.Copy(writer, output)
	return count, errors.Join(readErr, cmd.Wait())
}

type cueSample struct{ Start, End int64 }

func cueMusicSamples(cue *musicCue, spec musicPCM, total int64) ([]cueSample, error) {
	if total < 1 {
		return nil, errors.New("flac_verification_failed")
	}
	if cue == nil || len(cue.Songs) == 1 {
		return []cueSample{{0, total}}, nil
	}
	result := make([]cueSample, len(cue.Songs))
	for i, track := range cue.Songs {
		entry := track.Start * int64(spec.Rate)
		if entry%75 != 0 {
			return nil, errors.New("cue_inexact_sample")
		}
		sample := entry / 75
		if i == 0 && sample != 0 {
			return nil, errors.New("cue_hidden_pregap")
		}
		if sample >= total || (i > 0 && sample <= result[i-1].Start) {
			return nil, errors.New("cue_out_of_bounds")
		}
		if i > 0 && track.Gap >= 0 && track.Gap*int64(spec.Rate) < result[i-1].Start*75 {
			return nil, errors.New("cue_index_order")
		}
		if i > 0 {
			result[i-1].End = sample
		}
		result[i] = cueSample{sample, total}
	}
	return result, nil
}

func convertMusicPCM(ctx context.Context, source *os.File, format, directory string, cue *musicCue, cueFields map[string]any, overrides importOverrides) ([]string, error) {
	info, err := source.Stat()
	if err != nil {
		return nil, err
	}
	spec, err := probeMusicPCM(ctx, source, format)
	if err != nil {
		return nil, err
	}
	inputHash := sha256.New()
	count, err := decodePCMMusic(ctx, source, spec, inputHash)
	if err != nil {
		return nil, errors.New("flac_verification_failed")
	}
	frameSize := int64(spec.Channels * spec.Bits / 8)
	if count%frameSize != 0 {
		return nil, errors.New("flac_verification_failed")
	}
	ranges, err := cueMusicSamples(cue, spec, count/frameSize)
	if err != nil {
		return nil, err
	}
	args := []string{"-nostdin", "-v", "error", "-xerror", "-n", "-protocol_whitelist", "file,pipe", "-i", "/dev/fd/3"}
	if len(ranges) > 1 {
		filters := []string{}
		labels := strings.Builder{}
		for i, window := range ranges {
			fmt.Fprintf(&labels, "[s%d]", i)
			filters = append(filters, fmt.Sprintf("[s%d]atrim=start_sample=%d:end_sample=%d,asetpts=PTS-STARTPTS[a%d]", i, window.Start, window.End, i))
		}
		args = append(args, "-filter_complex", fmt.Sprintf("[0:a:0]asplit=%d%s;%s", len(ranges), labels.String(), strings.Join(filters, ";")))
	}
	paths := make([]string, 0, len(ranges))
	for i := range ranges {
		audioMap, metadata := "0:a:0", "0"
		if len(ranges) > 1 {
			audioMap, metadata = fmt.Sprintf("[a%d]", i), "-1"
		}
		samples := "s16"
		if spec.Bits == 24 {
			samples = "s32"
		}
		args = append(args, "-map", audioMap, "-map_metadata", metadata, "-c:a", "flac", "-sample_fmt", samples, "-compression_level", "5")
		if cue != nil {
			track := cue.Songs[i]
			artist := track.Artist
			if artist == "" {
				artist = cue.Artist
			}
			for _, tag := range []struct{ Key, Field, Value string }{{"title", "title", track.Title}, {"artist", "artist_credit", artist}, {"album", "album", cue.Title},
				{"album_artist", "album_artist_credit", cue.Artist}, {"track", "track_number", strconv.Itoa(track.Number)}} {
				if tag.Value != "" && (len(ranges) > 1 || cueFields[tag.Field] != nil) {
					args = append(args, "-metadata", tag.Key+"="+tag.Value)
				}
			}
		}
		for field, key := range map[string]string{"title": "title", "album": "album", "track_number": "track", "disc_number": "disc"} {
			if cue != nil && len(ranges) > 1 && (field == "title" || field == "track_number") {
				continue
			}
			if value := overrides.review[field]; value != nil {
				args = append(args, "-metadata", key+"="+fmt.Sprint(value))
			}
		}
		filename := fmt.Sprintf("%03d.flac", i+1)
		paths = append(paths, filename)
		args = append(args, filepath.Join(directory, filename))
	}
	if _, err = source.Seek(0, io.SeekStart); err != nil {
		return nil, err
	}
	encode := exec.CommandContext(ctx, "ffmpeg", args...)
	encode.ExtraFiles = []*os.File{source}
	if err = encode.Run(); err != nil {
		return nil, errors.New("conversion_publish_failed")
	}
	combined := sha256.New()
	for i, name := range paths {
		file, err := os.Open(filepath.Join(directory, name))
		if err != nil {
			return nil, err
		}
		converted, err := probeMusicPCM(ctx, file, "flac")
		if err == nil && converted != spec {
			err = errors.New("flac_parameters_changed")
		}
		if err == nil {
			amount, readErr := decodePCMMusic(ctx, file, converted, combined)
			if readErr != nil || amount != (ranges[i].End-ranges[i].Start)*frameSize {
				err = errors.New("flac_verification_failed")
			}
		}
		file.Close()
		if err != nil {
			return nil, err
		}
	}
	if !bytes.Equal(inputHash.Sum(nil), combined.Sum(nil)) {
		return nil, errors.New("flac_verification_failed")
	}
	after, err := source.Stat()
	if err != nil || after.Size() != info.Size() || !after.ModTime().Equal(info.ModTime()) {
		return nil, errors.New("source_content_conflict")
	}
	return paths, nil
}

func (s *server) importIntakeTrack(ctx context.Context, source *os.Root, storage, managed, library, sourceDir, name, format string, options importOverrides, cue *musicCue) (int, error) {
	if cue != nil && len(cue.Songs) > 1 && format != "wav" && format != "flac" {
		return 0, errors.New("cue_lossy_image_unsupported")
	}
	var fields map[string]any
	if cue != nil && len(cue.Songs) == 1 {
		var err error
		fields, err = readIntakeCueFields(ctx, source, name, cue)
		if err != nil {
			return 0, err
		}
	}
	if format != "wav" && (cue == nil || len(cue.Songs) <= 1) {
		if fields != nil {
			for key, value := range options.review {
				fields[key] = value
			}
			options.review = fields
		}
		return 1, importTrack(ctx, s.db, source, storage, managed, library, sourceDir, name, format, options)
	}
	task, cancel := context.WithTimeout(ctx, 30*time.Minute)
	defer cancel()
	sourceFile, err := source.Open(name)
	if err != nil {
		return 0, err
	}
	defer sourceFile.Close()
	if err := s.media.MkdirAll("converted-sources", 0700); err != nil {
		return 0, err
	}
	dir, err := os.MkdirTemp(filepath.Join(s.media.Name(), "converted-sources"), ".conversion-")
	if err != nil {
		return 0, err
	}
	defer os.RemoveAll(dir)
	archiveDigest, err := s.archiveConversionInput(sourceFile, dir, format, cue)
	if err != nil {
		return 0, err
	}
	archive, err := os.Open(filepath.Join(s.media.Name(), "converted-sources", archiveDigest, "original."+format))
	if err != nil {
		return 0, err
	}
	defer archive.Close()
	encoded, err := convertMusicPCM(task, archive, format, dir, cue, fields, options)
	if err != nil {
		return 0, err
	}
	if err := copyConversionCover(task, source, archive, name, dir); err != nil {
		return 0, err
	}
	if len(encoded) == 1 {
		if err := copyMusicSidecars(source, dir, filepath.Join(dir, encoded[0]), name, nil); err != nil {
			return 0, err
		}
	}
	root, err := os.OpenRoot(dir)
	if err != nil {
		return 0, err
	}
	defer root.Close()
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return 0, err
	}
	defer tx.Rollback(ctx)
	for index, filename := range encoded {
		selected := options
		selected.hardlinkSource = nil
		selected.identityName, selected.sourceName = name, name
		if index > 0 {
			selected.identityName = fmt.Sprintf("%s#cue:%d", name, cue.Songs[index].Number)
			selected.identityID = ""
		}
		if len(encoded) > 1 {
			selected.review = map[string]any{}
			for key, value := range options.review {
				if key != "title" && key != "track_number" {
					selected.review[key] = value
				}
			}
		}
		if err := importTrack(ctx, tx, root, storage, managed, library, sourceDir, filename, "flac", selected); err != nil {
			return 0, err
		}
	}
	if err = tx.Commit(ctx); err != nil {
		return 0, err
	}
	return len(encoded), nil
}

func (s *server) archiveConversionInput(file *os.File, work, format string, cue *musicCue) (string, error) {
	info, err := file.Stat()
	if err != nil {
		return "", err
	}
	inputPath := filepath.Join(work, "archive")
	if err := os.Mkdir(inputPath, 0700); err != nil {
		return "", err
	}
	digest := sha256.New()
	if cue != nil {
		sum := sha256.Sum256(cue.Raw)
		digest.Write(sum[:])
		if err := os.WriteFile(filepath.Join(inputPath, "source.cue"), cue.Raw, 0600); err != nil {
			return "", err
		}
	}
	copyFile, err := os.OpenFile(filepath.Join(inputPath, "original."+format), os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0600)
	if err != nil {
		return "", err
	}
	n, copyErr := io.Copy(io.MultiWriter(copyFile, digest), file)
	err = errors.Join(copyErr, copyFile.Sync(), copyFile.Close())
	if err != nil {
		return "", err
	}
	after, err := file.Stat()
	if err != nil || n != info.Size() || after.Size() != info.Size() || !after.ModTime().Equal(info.ModTime()) {
		return "", errors.New("source_content_conflict")
	}
	hash := hex.EncodeToString(digest.Sum(nil))
	target := filepath.Join(s.media.Name(), "converted-sources", hash)
	if err := os.Rename(inputPath, target); err != nil {
		if existing, statErr := os.Stat(filepath.Join(target, "original."+format)); statErr != nil || existing.Size() != info.Size() {
			return "", err
		}
	}
	return hash, nil
}

func readIntakeCueFields(ctx context.Context, source *os.Root, name string, cue *musicCue) (map[string]any, error) {
	fields := map[string]any{}
	f, err := source.Open(name)
	if err != nil {
		return nil, err
	}
	defer f.Close()
	probe, cancel := context.WithTimeout(ctx, 15*time.Second)
	defer cancel()
	command := exec.CommandContext(probe, "ffprobe", "-v", "error", "-show_format", "-of", "json", "/dev/fd/3")
	command.ExtraFiles = []*os.File{f}
	data, err := command.Output()
	if err != nil {
		return nil, errors.New("audio_probe_failed")
	}
	var info probeResult
	if json.Unmarshal(data, &info) != nil {
		return nil, errors.New("audio_probe_failed")
	}
	tags := map[string]string{}
	for key, value := range info.Format.Tags {
		tags[strings.ToLower(key)] = strings.TrimSpace(value)
	}
	track := cue.Songs[0]
	artist := track.Artist
	if artist == "" {
		artist = cue.Artist
	}
	if tags["title"] == "" && track.Title != "" {
		fields["title"] = track.Title
	}
	if tags["artist"] == "" && artist != "" {
		fields["artists"], fields["artist_credit"] = []string{artist}, artist
	}
	if tags["album"] == "" && cue.Title != "" {
		fields["album"] = cue.Title
	}
	if tags["album_artist"] == "" && tags["albumartist"] == "" && cue.Artist != "" {
		fields["album_artists"], fields["album_artist_credit"] = []string{cue.Artist}, cue.Artist
	}
	if tags["track"] == "" && tags["tracknumber"] == "" {
		fields["track_number"] = track.Number
	}
	return fields, nil
}

func copyConversionCover(ctx context.Context, source *os.Root, archive *os.File, name, destination string) error {
	directory := filepath.Dir(name)
	stem := strings.TrimSuffix(filepath.Base(name), filepath.Ext(name))
	entries, err := fs.ReadDir(source.FS(), directory)
	if err != nil {
		return err
	}
	for _, base := range []string{stem, "cover", "folder", "front"} {
		for _, file := range entries {
			if !file.Type().IsRegular() || !strings.EqualFold(base, strings.TrimSuffix(file.Name(), filepath.Ext(file.Name()))) {
				continue
			}
			ext := strings.ToLower(filepath.Ext(file.Name()))
			if ext != ".jpg" && ext != ".jpeg" && ext != ".png" && ext != ".webp" {
				continue
			}
			raw, err := readPortableAsset(source, filepath.Join(directory, file.Name()), 8<<20)
			if err == nil {
				jpeg, err := normalizedPicture(raw, 1400, false)
				if err == nil {
					return os.WriteFile(filepath.Join(destination, "cover.jpg"), jpeg, 0600)
				}
			}
		}
	}
	if _, err := archive.Seek(0, io.SeekStart); err != nil {
		return err
	}
	imageCtx, cancel := context.WithTimeout(ctx, 15*time.Second)
	defer cancel()
	temp := filepath.Join(destination, "embedded.jpg")
	command := exec.CommandContext(imageCtx, "ffmpeg", "-nostdin", "-v", "error", "-protocol_whitelist", "file,pipe", "-i", "/dev/fd/3",
		"-map", "0:v:0", "-frames:v", "1", "-c:v", "mjpeg", temp)
	command.ExtraFiles = []*os.File{archive}
	if command.Run() == nil {
		if stat, err := os.Stat(temp); err == nil && stat.Size() < 8<<20 {
			return os.Rename(temp, filepath.Join(destination, "cover.jpg"))
		}
	}
	_ = os.Remove(temp)
	return nil
}
