package main

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"io"
	"io/fs"
	"strings"
	"sync"
	"time"
)

var errProviderCoverGone = failure(410, "cover_unavailable")

type providerImage struct {
	original, thumbnail []byte
	sha, sourceSHA      string
}

type providerPreviewCache struct {
	mu      sync.Mutex
	entries map[string]*providerPreviewEntry
}

type providerPreviewEntry struct {
	expires time.Time
	ready   chan struct{}
	image   *providerImage
	err     error
}

// Multiple suggestions can point to the same album art. Share downloads and
// decoded previews, but always check access and the current cover per track.
func (s *server) cachedProviderPreview(ctx context.Context, raw string, load func(context.Context) (*providerImage, error)) (*providerImage, error) {
	cache := &s.providerPreviews
	key := tokenHash(raw)
	cache.mu.Lock()
	entry := cache.entries[key]
	now := time.Now()
	if entry == nil || !now.Before(entry.expires) {
		if cache.entries == nil {
			cache.entries = make(map[string]*providerPreviewEntry)
		}
		if len(cache.entries) >= 32 {
			oldest := ""
			for k, v := range cache.entries {
				if oldest == "" || v.expires.Before(cache.entries[oldest].expires) {
					oldest = k
				}
			}
			delete(cache.entries, oldest)
		}
		entry = &providerPreviewEntry{expires: now.Add(5 * time.Minute), ready: make(chan struct{})}
		cache.entries[key] = entry
		s.spawn(func(base context.Context) {
			// A caller may leave while other requests still need this download.
			shared, cancel := context.WithTimeout(context.WithoutCancel(ctx), 20*time.Second)
			defer cancel()
			stop := context.AfterFunc(base, cancel)
			defer stop()
			entry.image, entry.err = load(shared)
			if entry.err != nil && !errors.Is(entry.err, errProviderCoverGone) {
				cache.mu.Lock()
				if cache.entries[key] == entry {
					delete(cache.entries, key)
				}
				cache.mu.Unlock()
			}
			close(entry.ready)
		})
	}
	cache.mu.Unlock()

	select {
	case <-ctx.Done():
		return nil, ctx.Err()
	case <-entry.ready:
		return entry.image, entry.err
	}
}

func (s *server) fetchProviderPreview(ctx context.Context, raw string) (*providerImage, error) {
	cfg, creds, _, err := s.loadProviders(ctx, s.db, false)
	if err != nil {
		return nil, err
	}
	source, err := s.downloadProviderCover(ctx, cfg, creds, raw)
	if err != nil {
		remote := providerRequestError(err)
		if remote.Status == 404 || remote.Status == 410 {
			return nil, errProviderCoverGone
		}
		return nil, failure(502, remote.Code)
	}
	original, err := normalizedPicture(source, 1200, false)
	if err != nil {
		return nil, failure(502, "image_decode_failed")
	}
	thumbnail, err := resizeCoverPureGo(original, 350)
	if err != nil {
		return nil, err
	}
	src, saved := sha256.Sum256(source), sha256.Sum256(original)
	return &providerImage{
		original: original, thumbnail: thumbnail,
		sha: hex.EncodeToString(saved[:]), sourceSHA: hex.EncodeToString(src[:]),
	}, nil
}

func (s *server) providerPreview(ctx context.Context, candidate providerCoverSuggestion) (*providerImage, error) {
	image, err := s.cachedProviderPreview(ctx, candidate.URL, func(shared context.Context) (*providerImage, error) {
		return s.fetchProviderPreview(shared, candidate.URL)
	})
	if err == nil {
		same, err := s.matchesProviderCover(ctx, candidate, image)
		if err != nil || !same {
			return image, err
		}
	} else if !errors.Is(err, errProviderCoverGone) {
		return nil, err
	}
	// A previously prepared draft can still use its private snapshot.
	_, err = s.db.Exec(ctx, `UPDATE music_provider_suggestions SET cover_invalid=true
	 WHERE id=$1 AND cover_url=$2 AND status='pending' AND NOT cover_invalid`, candidate.ID, candidate.URL)
	if err != nil {
		return nil, err
	}
	return nil, errProviderCoverGone
}

func (s *server) matchesProviderCover(ctx context.Context, candidate providerCoverSuggestion, image *providerImage) (bool, error) {
	if candidate.CoverPath == nil {
		return false, nil
	}
	path := *candidate.CoverPath
	root := s.media
	if !strings.HasPrefix(path, "provider-covers/") {
		storage, release, _, err := s.musicStorageRoot(ctx, candidate.Library)
		if err != nil {
			return false, err
		}
		defer release()
		root = storage
	}
	f, err := root.Open(path)
	if errors.Is(err, fs.ErrNotExist) {
		return false, nil
	}
	if err != nil {
		return false, err
	}
	defer f.Close()
	sum := sha256.New()
	if _, err := io.Copy(sum, io.LimitReader(f, (8<<20)+1)); err != nil {
		return false, err
	}
	// Imported art keeps the source bytes, online art uses the normalized JPEG.
	current := hex.EncodeToString(sum.Sum(nil))
	return current == image.sourceSHA || current == image.sha, nil
}

func (s *server) prepareReviewedCover(ctx context.Context, candidate providerCoverSuggestion, expectedSHA string) (string, error) {
	image, err := s.providerPreview(ctx, candidate)
	if err != nil {
		return "", err
	}
	if image.sha != expectedSHA {
		return "", failure(409, "cover_candidate_changed")
	}
	return s.saveProviderCover(image.original)
}
