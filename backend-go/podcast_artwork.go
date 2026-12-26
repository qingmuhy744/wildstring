package main

import (
	"bytes"
	"context"
	"errors"
	"image"
	"image/color"
	"image/jpeg"
	_ "image/png"
	"io"
	"net/http"
	"strings"
	"time"

	"github.com/jackc/pgx/v5"
	"golang.org/x/image/draw"
	_ "golang.org/x/image/webp"
)

func normalizedPicture(content []byte, longest int, square bool) ([]byte, error) {
	cfg, _, err := image.DecodeConfig(bytes.NewReader(content))
	if err != nil || cfg.Width < 1 || cfg.Height < 1 || int64(cfg.Width)*int64(cfg.Height) > 25_000_000 {
		return nil, errors.New("invalid picture")
	}
	src, _, err := image.Decode(bytes.NewReader(content))
	if err != nil {
		return nil, err
	}
	bounds := src.Bounds()
	width, height := bounds.Dx(), bounds.Dy()
	if square {
		size := min(width, height)
		crop := bounds.Min.Add(image.Pt((width-size)/2, (height-size)/2))
		bounds = image.Rectangle{Min: crop, Max: crop.Add(image.Pt(size, size))}
		width, height = longest, longest
	} else if max(width, height) > longest {
		length := max(width, height)
		width, height = max(1, width*longest/length), max(1, height*longest/length)
	}
	out := image.NewRGBA(image.Rect(0, 0, width, height))
	draw.Draw(out, out.Bounds(), image.NewUniform(color.White), image.Point{}, draw.Src)
	draw.CatmullRom.Scale(out, out.Bounds(), src, bounds, draw.Over, nil)
	var encoded bytes.Buffer
	if err := jpeg.Encode(&encoded, out, &jpeg.Options{Quality: 90}); err != nil {
		return nil, err
	}
	return encoded.Bytes(), nil
}

func (s *server) registerPodcastArtwork(ctx context.Context, raw string) (string, error) {
	key := tokenHash(raw)
	_, err := s.db.Exec(ctx, `INSERT INTO podcast_artwork_sources(key,url,expires_at) VALUES($1,$2,now()+interval '1 hour')
		ON CONFLICT(key) DO UPDATE SET expires_at=excluded.expires_at`, key, raw)
	if err != nil {
		return "", err
	}
	return key, nil
}

func (s *server) loadPodcastArtwork(ctx context.Context, key string) ([]byte, error) {
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return nil, err
	}
	defer tx.Rollback(ctx)
	var raw string
	var imageBytes []byte
	err = tx.QueryRow(ctx, `SELECT url,image FROM podcast_artwork_sources WHERE key=$1 AND expires_at>now()
		FOR UPDATE`, key).Scan(&raw, &imageBytes)
	if errors.Is(err, pgx.ErrNoRows) {
		return nil, failure(404, "podcast_artwork_not_found")
	}
	if err != nil {
		return nil, err
	}
	if len(imageBytes) == 0 {
		u, err := feedURL(raw)
		if err != nil {
			return nil, failure(422, "invalid_podcast_cover_url")
		}
		fetchCtx, cancel := context.WithTimeout(ctx, 12*time.Second)
		defer cancel()
		req, err := http.NewRequestWithContext(fetchCtx, http.MethodGet, u.String(), nil)
		if err != nil {
			return nil, err
		}
		req.Header.Set("Accept", "image/jpeg,image/png,image/webp")
		res, err := s.podcastHTTP.Do(req)
		if errors.Is(err, invalidPodcastURL) {
			return nil, failure(422, "invalid_podcast_cover_url")
		}
		if err != nil {
			return nil, failure(502, "podcast_cover_upstream_failed")
		}
		defer res.Body.Close()
		if res.StatusCode != 200 {
			return nil, failure(502, "podcast_cover_upstream_failed")
		}
		data, err := io.ReadAll(io.LimitReader(res.Body, (8<<20)+1))
		if err != nil {
			return nil, failure(502, "podcast_cover_upstream_failed")
		}
		if len(data) > 8<<20 {
			return nil, failure(413, "podcast_cover_too_large")
		}
		imageBytes, err = normalizedPicture(data, 768, false)
		if err != nil {
			return nil, failure(502, "podcast_cover_invalid_image")
		}
		if _, err := tx.Exec(ctx, "UPDATE podcast_artwork_sources SET image=$2 WHERE key=$1", key, imageBytes); err != nil {
			return nil, err
		}
	}
	if err := tx.Commit(ctx); err != nil {
		return nil, err
	}
	return imageBytes, nil
}

func privateJPEG(w http.ResponseWriter, r *http.Request, data []byte) {
	w.Header().Set("Cache-Control", "private, no-cache")
	w.Header().Set("Content-Type", "image/jpeg")
	w.Header().Set("X-Content-Type-Options", "nosniff")
	w.Header().Set("Vary", "Cookie, Authorization, X-Wildstring-Library")
	w.Header().Set("ETag", `"`+tokenHash(string(data))+`"`)
	http.ServeContent(w, r, "cover.jpg", time.Time{}, bytes.NewReader(data))
}

func (s *server) directoryCover(w http.ResponseWriter, r *http.Request, u user) error {
	if err := s.reservePodcastDirectory(r.Context(), "artwork:"+u.ID, 120, "podcast_search_rate_limited"); err != nil {
		return directoryResponseError(w, err)
	}
	key := r.PathValue("key")
	if len(key) != 64 {
		return failure(404, "podcast_artwork_not_found")
	}
	data, err := s.loadPodcastArtwork(r.Context(), key)
	if err != nil {
		return err
	}
	privateJPEG(w, r, data)
	return nil
}

func (s *server) programmeCover(w http.ResponseWriter, r *http.Request, u user) error {
	id := r.PathValue("show")
	ctx := r.Context()
	var imageURL string
	var saved []byte
	var current bool
	err := s.db.QueryRow(ctx, `SELECT coalesce(p.metadata->>'upstream_cover',''),c.image,
        coalesce(c.source_url=p.metadata->>'upstream_cover' AND c.fetched_at>now()-interval '7 days',false)
        FROM podcast_shows p LEFT JOIN podcast_show_artwork c ON c.show_id=p.id WHERE p.id=$1
        AND ($3 OR EXISTS(SELECT 1 FROM podcast_catalog_access a WHERE a.show_id=p.id AND a.user_id=$2))`,
		id, u.ID, managesPodcasts(u)).Scan(&imageURL, &saved, &current)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(404, "podcast_artwork_not_found")
	}
	if err != nil {
		return err
	}
	if !current && strings.TrimSpace(imageURL) != "" {
		key, err := s.registerPodcastArtwork(ctx, imageURL)
		if err != nil {
			return err
		}
		fresh, err := s.loadPodcastArtwork(ctx, key)
		if err == nil {
			_, err = s.db.Exec(ctx, `INSERT INTO podcast_show_artwork(show_id,source_url,image) VALUES ($1,$2,$3)
                ON CONFLICT(show_id) DO UPDATE SET source_url=excluded.source_url,image=excluded.image,fetched_at=now()`, id, imageURL, fresh)
			if err != nil {
				return err
			}
			saved = fresh
		} else if len(saved) == 0 {
			return err
		}
	}
	if len(saved) == 0 {
		return failure(404, "podcast_artwork_not_found")
	}
	privateJPEG(w, r, saved)
	return nil
}

func (s *server) prunePodcastDirectory(ctx context.Context) error {
	_, err := s.db.Exec(ctx, `DELETE FROM podcast_directory_usage WHERE requested_at<=now()-interval '1 minute';
		DELETE FROM podcast_directory_cache WHERE expires_at<=now();
		DELETE FROM podcast_directory_cache WHERE key IN (
			SELECT key FROM podcast_directory_cache ORDER BY expires_at DESC,key OFFSET 512
		);
		DELETE FROM podcast_artwork_sources WHERE expires_at<=now();
		DELETE FROM podcast_artwork_sources WHERE key IN (
			SELECT key FROM podcast_artwork_sources ORDER BY expires_at DESC,key OFFSET 512
		);
		UPDATE podcast_artwork_sources SET image=NULL WHERE key IN (
			SELECT key FROM podcast_artwork_sources WHERE image IS NOT NULL ORDER BY expires_at DESC,key OFFSET 64
		)`)
	return err
}
