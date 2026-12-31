package main

import (
	"context"
	"regexp"
	"strings"
	"unicode"
	"unicode/utf8"
)

const maxPodcastHotwords = 80

func mergePodcastHotwords(sources ...[]string) []string {
	result := []string{}
	seen := map[string]bool{}
	for _, words := range sources {
		for _, raw := range words {
			word := strings.Join(strings.Fields(raw), " ")
			key := strings.ToLower(word)
			if word == "" || seen[key] || utf8.RuneCountInString(word) > 80 || strings.IndexFunc(word, unicode.IsControl) >= 0 {
				continue
			}
			seen[key] = true
			result = append(result, word)
			if len(result) == maxPodcastHotwords {
				return result
			}
		}
	}
	return result
}

var (
	podcastNoteLabel     = regexp.MustCompile(`(?im)^[ \t•*-]*[【\[]?(?:本期|特邀)?(?:主播|主持人?|嘉宾|嘉賓|主讲人?|关键词|关键字|關鍵詞|专有名词|热词|hosts?|guests?|keywords?)[ \t]*(?:[】\]][：:]?|[：:])[ \t]*\n?([^\n]+)`)
	podcastNoteSeparator = regexp.MustCompile(`[、,，;；|｜/]`)
	podcastWorkTitle     = regexp.MustCompile(`《([^《》\n]{1,80})》`)
)

func podcastNoteTerms(text string) []string {
	plain := bookDescription(text)
	var terms []string
	for _, match := range podcastNoteLabel.FindAllStringSubmatch(plain, maxPodcastHotwords) {
		for _, entry := range podcastNoteSeparator.Split(match[1], -1) {
			if i := strings.IndexAny(entry, "（("); i >= 0 {
				entry = entry[:i]
			}
			if !strings.ContainsAny(entry, "《》:：。！？!?@") {
				terms = append(terms, strings.TrimSpace(entry))
			}
		}
	}
	for _, match := range podcastWorkTitle.FindAllStringSubmatch(plain, maxPodcastHotwords) {
		terms = append(terms, match[1])
	}
	return terms
}

// Both entry points select episodes from one show. Read the confirmed names
// once per batch and keep the individual episode notes separate.
func podcastGlossaries(ctx context.Context, db mediaQuery, ids, supplied []string) (map[string][]string, error) {
	var confirmed []string
	err := db.QueryRow(ctx, `SELECT ARRAY(
 SELECT a.name FROM podcast_episode_people a JOIN podcast_episodes e ON e.id=a.episode_id
 JOIN podcast_episode_transcripts t ON t.episode_id=e.id
 WHERE e.show_id=(SELECT show_id FROM podcast_episodes WHERE id=$1) AND `+confirmedPodcastSpeaker+`
 GROUP BY a.name ORDER BY count(DISTINCT e.id) DESC,a.name COLLATE "C" LIMIT $2)`, ids[0], maxPodcastHotwords).Scan(&confirmed)
	if err != nil {
		return nil, err
	}
	rows, err := db.Query(ctx, `SELECT e.id,e.metadata->'rss_hotwords',s.metadata->'rss_people',
 concat_ws(E'\n',e.metadata->>'title',e.metadata->>'description')
 FROM podcast_episodes e JOIN podcast_shows s ON s.id=e.show_id WHERE e.id=ANY($1)`, ids)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	result := make(map[string][]string, len(ids))
	for rows.Next() {
		var id, notes string
		var episode, show []string
		if err := rows.Scan(&id, &episode, &show, &notes); err != nil {
			return nil, err
		}
		result[id] = mergePodcastHotwords(supplied, episode, show, podcastNoteTerms(notes), confirmed)
	}
	return result, rows.Err()
}
