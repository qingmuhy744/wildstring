package main

import (
	"bytes"
	"cmp"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"image"
	"image/color"
	"image/jpeg"
	_ "image/png"
	"io"
	"log"
	"net/http"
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
		ON CONFLICT(key) DO UPDATE SET expires_at=excluded.expires_at,
        image=CASE WHEN podcast_artwork_sources.expires_at>now() THEN podcast_artwork_sources.image END`, key, raw)
	if err != nil {
		return "", err
	}
	return key, nil
}

var podcastArtworkSlots = make(chan struct{}, 4)

func (s *server) podcastArtworkSource(ctx context.Context, key string) (string, []byte, error) {
	var raw string
	var imageBytes []byte
	err := s.db.QueryRow(ctx, `SELECT url,image FROM podcast_artwork_sources
		WHERE key=$1 AND expires_at>now()`, key).Scan(&raw, &imageBytes)
	if errors.Is(err, pgx.ErrNoRows) {
		err = failure(404, "podcast_artwork_not_found")
	}
	return raw, imageBytes, err
}

func (s *server) loadPodcastArtwork(ctx context.Context, key string) ([]byte, error) {
	_, imageBytes, err := s.podcastArtworkSource(ctx, key)
	if err != nil || len(imageBytes) != 0 {
		return imageBytes, err
	}
	result := s.artworkDownloads.DoChan(key, func() (any, error) {
		// One request may disconnect while others still need this cover.
		shared, cancel := context.WithTimeout(cmp.Or(s.baseCtx, ctx), 12*time.Second)
		defer cancel()
		select {
		case podcastArtworkSlots <- struct{}{}:
			defer func() { <-podcastArtworkSlots }()
		case <-shared.Done():
			return nil, failure(502, "podcast_cover_upstream_failed")
		}
		return s.downloadPodcastArtwork(shared, key)
	})
	select {
	case <-ctx.Done():
		return nil, ctx.Err()
	case res := <-result:
		if res.Err != nil {
			return nil, res.Err
		}
		return res.Val.([]byte), nil
	}
}

func (s *server) downloadPodcastArtwork(ctx context.Context, key string) ([]byte, error) {
	// Another flight may have filled the cache since our first lookup.
	raw, imageBytes, err := s.podcastArtworkSource(ctx, key)
	if err != nil || len(imageBytes) != 0 {
		return imageBytes, err
	}
	u, err := feedURL(raw)
	if err != nil {
		return nil, failure(422, "invalid_podcast_cover_url")
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, u.String(), nil)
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
	_, err = s.db.Exec(ctx, `UPDATE podcast_artwork_sources SET image=$3
		WHERE key=$1 AND url=$2 AND expires_at>now() AND coalesce(octet_length(image),0)=0`, key, raw, imageBytes)
	return imageBytes, err
}

func privateJPEG(w http.ResponseWriter, r *http.Request, data []byte, cacheControl string) {
	digest := sha256.Sum256(data)
	setPrivateJPEGHeaders(w, `"`+hex.EncodeToString(digest[:])+`"`, cacheControl)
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
	privateJPEG(w, r, data, coverCacheControl)
	return nil
}

type showArtworkSource struct {
	id, cover, feed, itunes string
}

const showArtworkQuery = `SELECT p.id,coalesce(p.metadata->>'upstream_cover',''),p.feed_url,coalesce(p.itunes_id,'')`

func (s *server) programmeCover(w http.ResponseWriter, r *http.Request, u user) error {
	var source showArtworkSource
	var saved []byte
	var custom *string
	err := s.db.QueryRow(r.Context(), showArtworkQuery+`,c.image,
        (SELECT m.cover_path FROM podcast_library_shows m JOIN podcast_library_members g USING(library_id)
        WHERE m.show_id=p.id AND g.user_id=$2 AND m.cover_path IS NOT NULL AND ($3='' OR m.library_id=$3)
        ORDER BY g.displayed DESC,m.library_id LIMIT 1)
        FROM podcast_shows p LEFT JOIN podcast_show_artwork c ON c.show_id=p.id WHERE p.id=$1
        AND EXISTS(SELECT FROM podcast_library_shows m JOIN podcast_library_members g USING(library_id)
         WHERE m.show_id=p.id AND g.user_id=$2 AND ($3='' OR m.library_id=$3))`,
		r.PathValue("show"), u.ID, r.URL.Query().Get("library_id")).Scan(&source.id, &source.cover, &source.feed, &source.itunes, &saved, &custom)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(404, "podcast_artwork_not_found")
	}
	if err != nil {
		return err
	}
	if custom != nil {
		saved, err = s.media.ReadFile(*custom)
		if err != nil {
			return failure(404, "podcast_artwork_not_found")
		}
	}
	// Even an out-of-date image is immediately usable without internet.
	if len(saved) == 0 {
		saved, err = s.fetchShowArtwork(r.Context(), source)
		if err != nil {
			return err
		}
	}
	privateJPEG(w, r, saved, coverCacheControl)
	return nil
}

func (s *server) fetchShowArtwork(ctx context.Context, source showArtworkSource) ([]byte, error) {
	fetch := func(address string) ([]byte, error) {
		key, err := s.registerPodcastArtwork(ctx, address)
		if err != nil {
			return nil, err
		}
		return s.loadPodcastArtwork(ctx, key)
	}
	var image []byte
	err := failure(404, "podcast_artwork_not_found")
	address := source.cover
	if address != "" {
		image, err = fetch(address)
	}
	if err != nil && source.itunes != "" && ctx.Err() == nil {
		_, alternate := s.verifiedDirectoryItem(ctx, source.itunes, source.feed)
		if alternate != "" && alternate != address {
			address = alternate
			image, err = fetch(address)
		}
	}
	if err != nil {
		return nil, err
	}
	_, err = s.db.Exec(ctx, `INSERT INTO podcast_show_artwork(show_id,source_url,image)
        SELECT id,$2,$3 FROM podcast_shows WHERE id=$1 AND coalesce(metadata->>'upstream_cover','')=$4
        ON CONFLICT(show_id) DO UPDATE SET source_url=excluded.source_url,image=excluded.image,fetched_at=now()`,
		source.id, address, image, source.cover)
	return image, err
}

// Queue after commit. An hourly pass also covers imports, missed notifications
// and failures while offline. The HTTP handler never waits for a refresh.
func (s *server) schedulePodcastArtwork(id string) {
	select {
	case s.artworkJobs <- id:
	default:
	}
}

func (s *server) runPodcastArtwork(ctx context.Context) {
	tick := time.NewTicker(time.Hour)
	defer tick.Stop()
	id := ""
	for {
		if err := s.refreshPodcastArtwork(ctx, id); err != nil && ctx.Err() == nil {
			log.Printf("podcast artwork refresh: %v", err)
		}
		select {
		case <-ctx.Done():
			return
		case <-tick.C:
			id = ""
		case id = <-s.artworkJobs:
		}
	}
}

func (s *server) refreshPodcastArtwork(ctx context.Context, id string) error {
	rows, err := s.db.Query(ctx, showArtworkQuery+`
        FROM podcast_shows p LEFT JOIN podcast_show_artwork c ON c.show_id=p.id
        WHERE ($1='' OR p.id=$1) AND EXISTS(SELECT FROM podcast_library_shows WHERE show_id=p.id)
        AND (coalesce(p.metadata->>'upstream_cover','')<>'' OR p.itunes_id IS NOT NULL)
        AND (c.show_id IS NULL OR c.fetched_at<=now()-interval '7 days'
            OR ($1<>'' AND coalesce(p.metadata->>'upstream_cover','')<>'' AND c.source_url<>p.metadata->>'upstream_cover'))`, id)
	if err != nil {
		return err
	}
	sources, err := pgx.CollectRows(rows, func(row pgx.CollectableRow) (showArtworkSource, error) {
		var a showArtworkSource
		err := row.Scan(&a.id, &a.cover, &a.feed, &a.itunes)
		return a, err
	})
	if err != nil {
		return err
	}
	for _, source := range sources {
		if ctx.Err() != nil {
			return ctx.Err()
		}
		// Failed upstream requests leave the last good copy untouched.
		_, _ = s.fetchShowArtwork(ctx, source)
	}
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
