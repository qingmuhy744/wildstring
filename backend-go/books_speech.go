package main

import (
	"context"
	"errors"
	"log"
	"net/http"
	"net/url"
	"os"
	"slices"
	"strings"
	"time"
	"unicode"
	"unicode/utf8"

	"github.com/jackc/pgx/v5"
)

const maxEbookParagraphRunes = 4000

var ebookVoices = []string{
	"warm_narrator", "calm_narrator", "bright_narrator", "deep_narrator",
	"gentle_storyteller", "lively_storyteller", "clear_reader", "soft_reader",
	"zh_male_1", "zh_male_2", "zh_female_1", "zh_female_2",
}

type ttsPreferences struct {
	Voice  string  `json:"voice_id"`
	Speed  float64 `json:"speed"`
	Target *string `json:"target_lang"`
}

func (s *server) ebookPreferences(w http.ResponseWriter, r *http.Request, u user) error {
	ctx, book := r.Context(), r.PathValue("book")
	var p ttsPreferences
	err := s.db.QueryRow(ctx, `SELECT coalesce(p.voice_id,'warm_narrator'),coalesce(p.speed,1),
      p.target_lang FROM books b JOIN book_libraries l ON b.library_id=l.id
      LEFT JOIN book_tts_preferences p ON p.user_id=$1 AND p.book_id=b.id
      WHERE b.id=$3 AND b.path<>'' AND `+visibleBook, u.ID, u.Profile, book).Scan(&p.Voice, &p.Speed, &p.Target)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(404, "book_not_found")
	}
	if err != nil {
		return err
	}
	if r.Method == http.MethodPut {
		if err = readJSON(w, r, &p); err != nil {
			return err
		}
		if !slices.Contains(ebookVoices, p.Voice) || p.Speed < 0.5 || p.Speed > 2 ||
			(p.Target != nil && *p.Target != "zh-CN" && *p.Target != "en") {
			return failure(422, "invalid_request")
		}
		_, err = s.db.Exec(ctx, `INSERT INTO book_tts_preferences(user_id,book_id,voice_id,speed,target_lang)
        VALUES($1,$2,$3,$4,$5) ON CONFLICT(user_id,book_id) DO UPDATE SET
        voice_id=excluded.voice_id,speed=excluded.speed,target_lang=excluded.target_lang`,
			u.ID, book, p.Voice, p.Speed, p.Target)
		if err != nil {
			return err
		}
	}
	writeJSON(w, 200, p)
	return nil
}

// Keep punctuation intact, including English contractions and Chinese pauses.
func cleanEbookText(text string) string {
	text = strings.Map(func(r rune) rune {
		if !unicode.IsSpace(r) && (unicode.IsControl(r) || unicode.Is(unicode.Cf, r)) {
			return -1
		}
		return r
	}, text)
	return strings.Join(strings.Fields(text), " ")
}

type ebookPosition struct {
	Spine *int32 `json:"spine_index"`
	Block *int32 `json:"block_index"`
}

// Only the server resolves the reader's position into text. Read one block
// rather than transferring all chapters for every paragraph during playback.
func (s *server) ebookParagraph(r *http.Request, u user, pos ebookPosition) (ebookWorkerRequest, bool, error) {
	var req ebookWorkerRequest
	if pos.Spine == nil || pos.Block == nil || *pos.Spine < 0 || *pos.Block < 0 {
		return req, false, failure(422, "invalid_request")
	}
	req.Spine, req.Block = int(*pos.Spine), int(*pos.Block)
	var block *struct{ Text string }
	var canEdit bool
	err := s.db.QueryRow(r.Context(), `SELECT b.library_id,b.sha256,b.chapters->$4::int->'blocks'->$5::int,
      coalesce(p.voice_id,'warm_narrator'),g.role IN ('editor','manager')
      FROM books b JOIN book_libraries l ON b.library_id=l.id
      JOIN book_library_grants g ON g.library_id=l.id AND g.user_id=$1
      JOIN users member ON member.id=g.user_id AND member.profile=$2 AND member.enabled
      LEFT JOIN book_tts_preferences p ON p.user_id=$1 AND p.book_id=b.id
      WHERE b.id=$3 AND b.path<>'' AND b.trashed_at IS NULL`, u.ID, u.Profile, r.PathValue("book"), req.Spine, req.Block).
		Scan(&req.Library, &req.Revision, &block, &req.Voice, &canEdit)
	if errors.Is(err, pgx.ErrNoRows) {
		return req, false, failure(404, "book_not_found")
	}
	if err != nil {
		return req, false, err
	}
	if block == nil {
		return req, false, failure(404, "book_block_not_found")
	}
	req.Text = cleanEbookText(block.Text)
	return req, canEdit, nil
}

func (s *server) waitEbookJob(w http.ResponseWriter, r *http.Request, job string, waitMS int) (bool, error) {
	ctx := r.Context()
	deadline := time.Now().Add(time.Duration(waitMS) * time.Millisecond)
	for {
		// Subscribe before reading status so no completion signal is missed.
		changed := s.ebookDone.subscribe()
		var status string
		if err := s.db.QueryRow(ctx, `SELECT status FROM compute_jobs WHERE id=$1`, job).Scan(&status); err != nil {
			return false, err
		}
		switch status {
		case "completed":
			return true, nil
		case "queued", "running":
		default:
			return false, failure(502, "ebook_worker_failed")
		}
		remaining := time.Until(deadline)
		if waitMS <= 0 || remaining <= 0 {
			expired, err := s.expireStaleEbookJobs(ctx, s.db, time.Now())
			if err != nil {
				return false, err
			}
			if expired > 0 {
				s.ebookDone.notify()
				if err := s.db.QueryRow(ctx, `SELECT status FROM compute_jobs WHERE id=$1`, job).Scan(&status); err != nil {
					return false, err
				}
				if status != "queued" && status != "running" {
					return false, failure(502, "ebook_worker_failed")
				}
			}
			writeJSON(w, 202, object{"status": "queued", "job_id": job})
			return false, nil
		}
		timer := time.NewTimer(min(time.Second, remaining))
		select {
		case <-ctx.Done():
			timer.Stop()
			return false, ctx.Err()
		case <-changed:
			timer.Stop()
		case <-timer.C:
			if expired, err := s.expireStaleEbookJobs(ctx, s.db, time.Now()); err == nil && expired > 0 {
				s.ebookDone.notify()
			}
		}
	}
}

func (s *server) cachedSpeech(ctx context.Context, book string, req ebookWorkerRequest) (object, error) {
	var key, format string
	var duration int
	err := s.db.QueryRow(ctx, `UPDATE book_paragraph_tts SET last_accessed_at=now()
        WHERE book_id=$1 AND block_text_sha256=$2 AND voice_id=$3
        RETURNING cache_key,format,duration_ms`, book, ebookTextSHA(req.Text), req.Voice).
		Scan(&key, &format, &duration)
	if errors.Is(err, pgx.ErrNoRows) {
		return nil, nil
	}
	if err != nil {
		return nil, err
	}
	if _, err = s.media.Stat(ebookTTSPath(key, format)); errors.Is(err, os.ErrNotExist) {
		_, _ = s.db.Exec(ctx, `DELETE FROM book_paragraph_tts WHERE cache_key=$1`, key)
		return nil, nil
	}
	if err != nil {
		return nil, err
	}
	return object{"status": "ready", "cache_key": key, "format": format, "duration_ms": duration,
		"audio_url": "/api/v1/books/" + url.PathEscape(book) + "/ebook/tts/audio/" + key, "source": "cache"}, nil
}

func (s *server) startSpeechPrefetch(u user, book string, req ebookWorkerRequest, count int) {
	key := book + "\x00" + req.Voice
	s.ebookPrefetchMu.Lock()
	if s.ebookPrefetchActive == nil {
		s.ebookPrefetchActive = make(map[string]struct{})
	}
	if _, running := s.ebookPrefetchActive[key]; running {
		s.ebookPrefetchMu.Unlock()
		return
	}
	s.ebookPrefetchActive[key] = struct{}{}
	s.ebookPrefetchMu.Unlock()
	s.spawn(func(ctx context.Context) {
		defer func() {
			s.ebookPrefetchMu.Lock()
			delete(s.ebookPrefetchActive, key)
			s.ebookPrefetchMu.Unlock()
		}()
		if err := s.prefetchSpeech(ctx, u, book, req, count); err != nil && ctx.Err() == nil {
			log.Printf("ebook speech prefetch failed: %v", err)
		}
	})
}

func (s *server) ebookTTS(w http.ResponseWriter, r *http.Request, u user) error {
	var input struct {
		ebookPosition
		Voice    *string  `json:"voice_id"`
		Speed    *float64 `json:"speed"`
		Prefetch int      `json:"prefetch"`
		Wait     int      `json:"wait_ms"`
	}
	input.Wait = 8000
	if err := readJSON(w, r, &input); err != nil {
		return err
	}
	if input.Voice != nil && !slices.Contains(ebookVoices, *input.Voice) ||
		input.Speed != nil && (*input.Speed < 0.5 || *input.Speed > 2) ||
		input.Prefetch < 0 || input.Prefetch > 3 || input.Wait < 0 || input.Wait > 15000 {
		return failure(422, "invalid_request")
	}
	ctx, book := r.Context(), r.PathValue("book")
	req, canEdit, err := s.ebookParagraph(r, u, input.ebookPosition)
	if err != nil {
		return err
	}
	if req.Text == "" {
		return failure(422, "empty_tts_block")
	}
	if utf8.RuneCountInString(req.Text) > maxEbookParagraphRunes {
		return failure(422, "ebook_block_too_large")
	}
	if input.Voice != nil {
		req.Voice = *input.Voice
	}
	hit, err := s.cachedSpeech(ctx, book, req)
	if err != nil {
		return err
	}
	var job string
	if hit == nil {
		if !canEdit {
			return failure(403, "permission_denied")
		}
		req.Model, err = ebookWorkerModel(ctx, s.db, req.Library, "ebook_tts")
		if err != nil {
			return err
		}
		if req.Model == "" {
			return failure(503, "tts_worker_unavailable")
		}
		failed, err := s.hasRecentEbookFailure(ctx, book, "ebook_tts", ebookTextSHA(req.Text), req.Voice)
		if err != nil {
			return err
		}
		if failed {
			return failure(502, "ebook_worker_failed")
		}
		job, err = s.queueEbookJob(ctx, u.ID, book, "ebook_tts", req)
		if err != nil {
			return err
		}
	}
	if input.Prefetch > 0 && canEdit {
		s.startSpeechPrefetch(u, book, req, input.Prefetch)
	}
	if hit == nil {
		ready, err := s.waitEbookJob(w, r, job, input.Wait)
		if !ready {
			return err
		}
		hit, err = s.cachedSpeech(ctx, book, req)
		if err != nil {
			return err
		}
		if hit == nil {
			return failure(502, "ebook_worker_failed")
		}
		hit["source"] = "worker"
	}
	writeJSON(w, 200, hit)
	return nil
}

// Prefetch crosses chapter boundaries, but counts only readable paragraphs.
// Keep this work off the cache-hit path.
func (s *server) prefetchSpeech(ctx context.Context, u user, book string, req ebookWorkerRequest, count int) error {
	model, err := ebookWorkerModel(ctx, s.db, req.Library, "ebook_tts")
	if err != nil || model == "" {
		return err
	}
	req.Prefetch, req.Model = true, model
	req.Block++
	for count > 0 {
		var blocks []struct{ Text string }
		err = s.db.QueryRow(ctx, `SELECT b.chapters->$5::int->'blocks'
 FROM books b JOIN book_libraries l ON b.library_id=l.id
 WHERE b.id=$3 AND b.sha256=$4 AND `+visibleBook+` AND `+canEditBook, u.ID, u.Profile, book, req.Revision, req.Spine).Scan(&blocks)
		if errors.Is(err, pgx.ErrNoRows) {
			return nil
		}
		if err != nil {
			return err
		}
		if blocks == nil {
			break
		}
		for ; req.Block < len(blocks) && count > 0; req.Block++ {
			req.Text = cleanEbookText(blocks[req.Block].Text)
			if req.Text == "" || utf8.RuneCountInString(req.Text) > maxEbookParagraphRunes {
				continue
			}
			count--
			found, err := s.cachedSpeech(ctx, book, req)
			if err != nil {
				return err
			}
			if found != nil {
				continue
			}
			failed, err := s.hasRecentEbookFailure(ctx, book, "ebook_tts", ebookTextSHA(req.Text), req.Voice)
			if err != nil {
				return err
			}
			if failed {
				continue
			}
			if _, err = s.queueEbookJob(ctx, u.ID, book, "ebook_tts", req); err != nil {
				return err
			}
		}
		req.Spine++
		req.Block = 0
	}
	return nil
}

func (s *server) ebookTTSAudio(w http.ResponseWriter, r *http.Request, u user) error {
	var format, key string
	err := s.db.QueryRow(r.Context(), `UPDATE book_paragraph_tts a SET last_accessed_at=now()
      FROM books b JOIN book_libraries l ON l.id=b.library_id
      WHERE a.book_id=b.id AND b.id=$3 AND a.cache_key=$4 AND b.path<>'' AND `+visibleBook+`
      RETURNING a.format,a.cache_key`,
		u.ID, u.Profile, r.PathValue("book"), r.PathValue("cache_key")).Scan(&format, &key)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(404, "tts_audio_not_found")
	}
	if err != nil {
		return err
	}
	file, err := s.media.Open(ebookTTSPath(key, format))
	if errors.Is(err, os.ErrNotExist) {
		_, _ = s.db.Exec(r.Context(), `DELETE FROM book_paragraph_tts WHERE cache_key=$1`, key)
		return failure(404, "tts_audio_not_found")
	}
	if err != nil {
		return err
	}
	defer file.Close()
	mime := "audio/ogg"
	if format == "wav" {
		mime = "audio/wav"
	}
	w.Header().Set("Content-Type", mime)
	http.ServeContent(w, r, key+"."+format, time.Time{}, file)
	return nil
}
