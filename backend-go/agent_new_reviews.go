package main

// Review kinds matching Python origin/main agent_lyrics_review.py,
// agent_podcast_review.py, and agent_book_transcript.py.
const (
	reviewKindLyricsRevision       = "lyrics_revision"
	reviewKindPodcastTranscript    = "podcast_transcript_review"
	reviewKindBookTranscriptReview = "book_transcript_review"
)

// lyricReviewLine represents one bounded line entry returned to review clients.
type lyricReviewLine struct {
	Index         int    `json:"index"`
	LineID        string `json:"line_id"`
	Sung          bool   `json:"sung"`
	TimeMS        int64  `json:"time_ms"`
	Text          string `json:"text"`
	TextTruncated bool   `json:"text_truncated"`
}

// podcastTranscriptReviewPatch represents a single line correction in a draft.
type podcastTranscriptReviewPatch struct {
	Index   int    `json:"index"`
	Text    string `json:"text,omitempty"`
	Speaker string `json:"speaker,omitempty"`
}

// bookTranscriptReviewSegment represents one bounded audiobook transcript segment.
type bookTranscriptReviewSegment struct {
	Index         int     `json:"index"`
	Start         float64 `json:"start"`
	End           float64 `json:"end"`
	Text          string  `json:"text"`
	TextTruncated bool    `json:"text_truncated"`
}

// truncateReviewText clips text to maxRunes and reports whether truncation occurred.
func truncateReviewText(text string, maxRunes int) (string, bool) {
	runes := []rune(text)
	if len(runes) <= maxRunes {
		return text, false
	}
	return string(runes[:maxRunes]), true
}

// isSupportedReviewKind checks whether a draft review kind is supported by main parity.
func isSupportedReviewKind(kind string) bool {
	switch kind {
	case reviewKindLyricsRevision, reviewKindPodcastTranscript, reviewKindBookTranscriptReview:
		return true
	default:
		return false
	}
}
