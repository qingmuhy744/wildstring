package main

import (
	_ "embed"
	"net/http"
)

//go:embed main_parity_schema.sql
var mainParitySchema string

// registerMainParity registers routes owned by go-features without colliding
// with patterns already registered in existing Go handlers (e.g. bookmarks,
// annotations, and podcastSection sub-paths for cover/download-settings/storage).
func (s *server) registerMainParity(mux *http.ServeMux) {
	// Cast Hub & SSE live events
	mux.HandleFunc("GET /api/v1/events", s.protected(s.sseEvents))
	mux.HandleFunc("GET /api/v1/cast/devices", s.protected(s.castDevices))
	mux.HandleFunc("GET /api/v1/cast/nodes", s.protected(s.castListNodes))
	mux.HandleFunc("POST /api/v1/cast/nodes", s.protected(s.castCreateNode))
	mux.HandleFunc("DELETE /api/v1/cast/nodes/{node_id}", s.protected(s.castDeleteNode))
	mux.HandleFunc("POST /api/v1/cast/commands", s.protected(s.castCommand))
	mux.HandleFunc("GET /api/cast/ws", s.castWS)

	// Shared compute queue
	mux.HandleFunc("GET /api/v1/compute/workers", s.protected(s.computeWorkers))
	mux.HandleFunc("GET /api/v1/compute/batches", s.protected(s.computeBatches))
	mux.HandleFunc("GET /api/v1/compute/batches/{batch_id}", s.protected(s.computeBatch))
	mux.HandleFunc("POST /api/v1/compute/batches/{batch_id}/actions", s.protected(s.computeBatchAction))
	mux.HandleFunc("GET /api/v1/compute/jobs/{job_id}", s.protected(s.computeJob))
	mux.HandleFunc("POST /api/v1/compute/jobs/{job_id}/cancel", s.protected(s.computeCancelJob))
	mux.HandleFunc("PATCH /api/v1/compute/jobs/{job_id}/schedule", s.protected(s.computeRescheduleJob))

	// Podcast transcription workers, jobs & transcripts
	mux.HandleFunc("GET /api/v1/podcasts/transcription-workers", s.protected(s.listTranscriptionWorkers))
	mux.HandleFunc("POST /api/v1/podcasts/transcription-workers", s.protected(s.createTranscriptionWorker))
	mux.HandleFunc("DELETE /api/v1/podcasts/transcription-workers/{worker_id}", s.protected(s.revokeTranscriptionWorker))
	mux.HandleFunc("PUT /api/v1/podcasts/transcription-workers/{worker_id}/book-libraries", s.protected(s.setWorkerBookLibraries))
	mux.HandleFunc("PUT /api/v1/podcasts/transcription-workers/{worker_id}/libraries", s.protected(s.setWorkerLibraries))
	mux.HandleFunc("PUT /api/v1/podcasts/transcription-workers/{worker_id}/podcast-libraries", s.protected(s.setWorkerPodcastLibraries))
	mux.HandleFunc("POST /api/v1/transcription/worker/claim", s.workerEndpoint(s.claimTranscriptionJob))
	mux.HandleFunc("POST /api/v1/podcasts/transcription-jobs/claim", s.workerEndpoint(s.claimTranscriptionJob))
	mux.HandleFunc("GET /api/v1/podcasts/transcription-jobs/{job_id}/audio", s.workerEndpoint(s.transcriptionJobAudio))
	mux.HandleFunc("POST /api/v1/podcasts/transcription-jobs/{job_id}/progress", s.workerEndpoint(s.transcriptionJobProgress))
	mux.HandleFunc("POST /api/v1/podcasts/transcription-jobs/{job_id}/complete", s.workerEndpoint(s.transcriptionJobComplete))
	mux.HandleFunc("POST /api/v1/podcasts/transcription-jobs/{job_id}/fail", s.workerEndpoint(s.transcriptionJobFail))
	mux.HandleFunc("PATCH /api/v1/podcasts/episodes/{episode_id}/transcript", s.protected(s.correctEpisodeTranscript))
	mux.HandleFunc("GET /api/v1/podcasts/episodes/{episode_id}/transcript", s.protected(s.getEpisodeTranscript))
	mux.HandleFunc("POST /api/v1/podcasts/episodes/{episode_id}/transcribe", s.protected(s.enqueueEpisodeTranscribe))
	mux.HandleFunc("DELETE /api/v1/podcasts/episodes/{episode_id}/transcribe", s.protected(s.cancelEpisodeTranscribe))
	mux.HandleFunc("POST /api/v1/podcasts/{podcast_id}/transcription-batch", s.protected(s.createTranscriptionBatch))
	mux.HandleFunc("POST /api/v1/podcasts/{podcast_id}/transcription-batch/preview", s.protected(s.previewTranscriptionBatch))

	// Podcast people & speakers
	mux.HandleFunc("GET /api/v1/podcasts/episodes/{episode_id}/speakers", s.protected(s.getEpisodeSpeakers))
	mux.HandleFunc("PATCH /api/v1/podcasts/episodes/{episode_id}/speakers", s.protected(s.patchEpisodeSpeakers))
	mux.HandleFunc("GET /api/v1/podcasts/people/{person_id}", s.protected(s.getPodcastPerson))
	mux.HandleFunc("POST /api/v1/podcasts/people/{person_id}/matches/preview", s.protected(s.previewPersonMatches))
	mux.HandleFunc("POST /api/v1/podcasts/people/{person_id}/matches/apply", s.protected(s.applyPersonMatches))
	mux.HandleFunc("POST /api/v1/podcasts/people/{person_id}/matches/{batch_id}/undo", s.protected(s.undoPersonMatchBatch))
	// GET /api/v1/podcasts/{podcast_id}/people conflicts with GET /api/v1/podcasts/people/{person_id}
	// in Go ServeMux; it is dispatched via podcast.go's podcastSection (section == "people").
	mux.HandleFunc("GET /api/v1/podcasts/{podcast_id}/people/discovery", s.protected(s.podcastPeopleDiscovery))

	// Missing podcast routes (GET episode, cover, download-settings, storage, people,
	// episode-selection, episodes, playback are dispatched via podcast.go's podcastSection
	// to avoid ServeMux conflicts with /api/v1/podcasts/publishers/{publisher} and /people/{person_id}).
	mux.HandleFunc("POST /api/v1/podcasts/queue/resolve", s.protected(s.resolvePodcastQueue))
	mux.HandleFunc("HEAD /api/v1/podcasts/episodes/{episode}/stream", s.protected(s.episodeStream))
	mux.HandleFunc("POST /api/v1/podcasts/{show}/episode-actions", s.protected(s.podcastEpisodeActions))

	// Bookshelf chapter progress & HEAD streams (bookmarks/annotations are already in books.go)
	mux.HandleFunc("GET /api/v1/books/{book}/chapter-progress", s.protected(s.bookChapterProgress))
	mux.HandleFunc("HEAD /api/v1/books/{book}/audiobook/files/{file}/stream", s.protected(s.audioStream))
	mux.HandleFunc("HEAD /api/v1/books/{book}/ebook/download", s.protected(s.bookDownload))

	// Bookshelf audiobook transcripts & recap
	mux.HandleFunc("POST /api/v1/books/{book}/audiobook/transcribe", s.protected(s.transcribeBookAudiobook))
	mux.HandleFunc("POST /api/v1/books/{book}/audiobook/recap", s.protected(s.recapBookAudiobook))
	mux.HandleFunc("GET /api/v1/books/{book}/audiobook/transcripts/{chapter_index}", s.protected(s.getBookChapterTranscript))
	mux.HandleFunc("GET /api/v1/books/{book}/audiobook/transcripts/{chapter_index}/reference", s.protected(s.getBookChapterTranscriptReference))

	// Bookshelf personal note settings & cross-book search
	mux.HandleFunc("GET /api/v1/books/note-settings", s.protected(s.getNoteSettings))
	mux.HandleFunc("PUT /api/v1/books/note-settings", s.protected(s.putNoteSettings))
	mux.HandleFunc("GET /api/v1/books/notes/search", s.protected(s.searchBookNotes))

	// Bookshelf PDF rendering, text & ink annotations
	mux.HandleFunc("POST /api/v1/books/{book}/ebook/pdf/{sha256}/{page}/excerpt", s.protected(s.bookPDFExcerpt))
	mux.HandleFunc("GET /api/v1/books/{book}/ebook/pdf/{sha256}/stickies", s.protected(s.bookPDFStickies))
	for _, method := range []string{"GET", "PUT", "DELETE"} {
		mux.HandleFunc(method+" /api/v1/books/{book}/ebook/pdf/{sha256}/{page}/stickies/{sticky}", s.protected(s.bookPDFSticky))
	}
	mux.HandleFunc("GET /api/v1/books/{book}/ebook/pdf/{sha256}/outline", s.protected(s.bookPDFOutline))
	mux.HandleFunc("GET /api/v1/books/{book}/ebook/pdf/{sha256}/search", s.protected(s.bookPDFSearch))
	mux.HandleFunc("GET /api/v1/books/{book}/ebook/pdf/{sha256}/ink-pages", s.protected(s.bookPDFInkPages))
	mux.HandleFunc("GET /api/v1/books/{book}/ebook/pdf/{sha256}/ink-notes", s.protected(s.bookPDFInkNotes))
	mux.HandleFunc("GET /api/v1/books/{book}/ebook/pdf/{sha256}/{page}/lines", s.protected(s.bookPDFLines))
	mux.HandleFunc("GET /api/v1/books/{book}/ebook/pdf/{sha256}/{page}/page.jpg", s.protected(s.bookPDFPageImage))
	mux.HandleFunc("GET /api/v1/books/{book}/ebook/pdf/{sha256}/{page}/detail.png", s.protected(s.bookPDFDetailImage))
	mux.HandleFunc("GET /api/v1/books/{book}/ebook/pdf/{sha256}/{page}/ink", s.protected(s.bookPDFGetInk))
	mux.HandleFunc("PUT /api/v1/books/{book}/ebook/pdf/{sha256}/{page}/ink", s.protected(s.bookPDFPutInk))
	mux.HandleFunc("PUT /api/v1/books/{book}/ebook/pdf/{sha256}/{page}/ink-note", s.protected(s.bookPDFPutInkNote))
	mux.HandleFunc("DELETE /api/v1/books/{book}/ebook/pdf/{sha256}/{page}/ink-note", s.protected(s.bookPDFDeleteInkNote))
}
