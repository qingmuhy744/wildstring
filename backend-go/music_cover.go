package main

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"image"
	_ "image/jpeg"
	_ "image/png"
	"io"
	"io/fs"
	"os"
	"os/exec"
	"path/filepath"
	"strconv"
	"strings"
	"time"
)

func importMusicCover(ctx context.Context, source *os.Root, audio *os.File, managed, media, name string, probe probeResult) (string, string, error) {
	data := readEmbeddedMusicCover(ctx, audio, probe)
	origin := "embedded"
	if len(data) == 0 {
		origin = "sidecar"
	}
	if len(data) == 0 {
		dir := filepath.Dir(name)
		entries, err := fs.ReadDir(source.FS(), dir)
		if err != nil {
			return "", "", err
		}
		stem := strings.TrimSuffix(filepath.Base(name), filepath.Ext(name))
		for _, base := range []string{stem, "cover", "folder", "front"} {
			for _, ext := range []string{".jpg", ".jpeg", ".png"} {
				for _, entry := range entries {
					if !entry.Type().IsRegular() || !strings.EqualFold(entry.Name(), base+ext) {
						continue
					}
					f, err := source.Open(filepath.Join(dir, entry.Name()))
					if err != nil {
						continue
					}
					data, err = io.ReadAll(io.LimitReader(f, (8<<20)+1))
					f.Close()
					if err == nil && validMusicCover(data) {
						break
					}
					data = nil
				}
				if len(data) > 0 {
					break
				}
			}
			if len(data) > 0 {
				break
			}
		}
	}
	if len(data) == 0 {
		return "", "", nil
	}
	sum := sha256.Sum256(data)
	ext := ".jpg"
	if bytes.HasPrefix(data, []byte("\x89PNG\r\n\x1a\n")) {
		ext = ".png"
	}
	filename := filepath.Join(managed, "cover-"+hex.EncodeToString(sum[:])+ext)
	temp, err := os.CreateTemp(managed, ".cover-*")
	if err != nil {
		return "", "", err
	}
	defer os.Remove(temp.Name())
	_, writeErr := temp.Write(data)
	closeErr := temp.Close()
	if err := errors.Join(writeErr, closeErr); err != nil {
		return "", "", err
	}
	if err := os.Link(temp.Name(), filename); err != nil && !errors.Is(err, fs.ErrExist) {
		return "", "", err
	}
	rel, err := filepath.Rel(media, filename)
	return rel, origin, err
}
func readEmbeddedMusicCover(ctx context.Context, audio *os.File, probe probeResult) []byte {
	var data []byte
	for _, stream := range probe.Streams {
		if stream.Disposition.AttachedPic != 1 {
			continue
		}
		probeCtx, cancel := context.WithTimeout(ctx, 15*time.Second)
		cmd := exec.CommandContext(probeCtx, "ffmpeg", "-v", "error", "-i", "/dev/fd/3", "-map", "0:"+strconv.Itoa(stream.Index), "-frames:v", "1", "-c:v", "mjpeg", "-f", "image2pipe", "pipe:1")
		cmd.ExtraFiles = []*os.File{audio}
		pipe, err := cmd.StdoutPipe()
		if err == nil {
			err = cmd.Start()
		}
		if err == nil {
			data, err = io.ReadAll(io.LimitReader(pipe, (8<<20)+1))
			if len(data) > 8<<20 {
				_ = cmd.Process.Kill()
				data = nil
			}
			if waitErr := cmd.Wait(); err != nil || waitErr != nil {
				data = nil
			}
		}
		cancel()
		if validMusicCover(data) {
			return data
		}
		data = nil
	}
	return nil
}

func validMusicCover(data []byte) bool {
	if len(data) == 0 || len(data) > 8<<20 {
		return false
	}
	info, kind, err := image.DecodeConfig(bytes.NewReader(data))
	return err == nil && (kind == "jpeg" || kind == "png") && info.Width > 0 && info.Height > 0 && int64(info.Width)*int64(info.Height) <= 20_000_000
}

func copyMusicSidecars(source *os.Root, managed, audio, name string, copied *int) error {
	dir := filepath.Dir(name)
	stem := strings.TrimSuffix(filepath.Base(name), filepath.Ext(name))
	targetStem := strings.TrimSuffix(filepath.Base(audio), filepath.Ext(audio))
	target, err := os.OpenRoot(managed)
	if err != nil {
		return err
	}
	defer target.Close()
	entries, err := fs.ReadDir(source.FS(), dir)
	if err != nil {
		return err
	}
	for _, ext := range []string{".lrc", ".lryc", ".txt"} {
		for _, entry := range entries {
			if !entry.Type().IsRegular() || !strings.EqualFold(entry.Name(), stem+ext) {
				continue
			}
			in, err := source.Open(filepath.Join(dir, entry.Name()))
			if err != nil {
				return err
			}
			data, err := io.ReadAll(io.LimitReader(in, 512*1024+1))
			in.Close()
			if err != nil {
				return err
			}
			if len(data) > 512*1024 {
				return errors.New("lyric_sidecar_too_large")
			}
			dest := targetStem + ext
			existing, err := target.ReadFile(dest)
			if err == nil {
				if !bytes.Equal(existing, data) {
					return errors.New("sidecar_content_conflict")
				}
				break
			}
			if !errors.Is(err, os.ErrNotExist) {
				return err
			}
			stage := newID(".sidecar-")
			temp, err := target.OpenFile(stage, os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0600)
			if err != nil {
				return err
			}
			_, writeErr := temp.Write(data)
			syncErr := temp.Sync()
			closeErr := temp.Close()
			if err = errors.Join(writeErr, syncErr, closeErr); err == nil {
				err = target.Link(stage, dest)
			}
			target.Remove(stage)
			if err != nil {
				return err
			}
			if copied != nil {
				*copied++
			}
			break
		}
	}
	return nil
}
