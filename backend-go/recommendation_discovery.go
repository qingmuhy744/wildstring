package main

import (
	"regexp"
	"strconv"
	"strings"
	"time"
)

var (
	discoveryCount     = regexp.MustCompile(`([0-9]+|[一两二三四五六七八九]?十[一二三四五六七八九]?|[一两二三四五六七八九])\s*(?:首|songs?\b|tracks?\b)`)
	discoveryYear      = regexp.MustCompile(`(?:19|20)[0-9]{2}(?:年代)?|[0-9]{2}年代`)
	discoveryExclusion = regexp.MustCompile(`(?:不要|别放|不想听|排除)[^,。!?；;但]{0,4}$`)
)

func discoveryLimit(query string, limit int) int {
	match := discoveryCount.FindStringSubmatch(query)
	if match == nil {
		return limit
	}
	n, err := strconv.Atoi(match[1])
	if err != nil {
		digits := map[string]int{"一": 1, "两": 2, "二": 2, "三": 3, "四": 4, "五": 5, "六": 6, "七": 7, "八": 8, "九": 9}
		tens, ones, hasTen := strings.Cut(match[1], "十")
		if hasTen {
			n = max(1, digits[tens])*10 + digits[ones]
		} else {
			n = digits[tens]
		}
	}
	return min(limit, max(1, n))
}

// Resolve named metadata against the visible catalog before narrowing the
// result. A genre mentioned alongside an artist still applies if none of that
// artist's tracks have the genre.
func constrainDiscovery(items []recommendationCandidate, query string) []recommendationCandidate {
	has := func(words ...string) bool {
		for _, word := range words {
			if strings.Contains(query, word) {
				return true
			}
		}
		return false
	}
	role := "artists"
	switch {
	case has("作曲", "曲作者"):
		role = "composers"
	case has("作词", "词作者"):
		role = "lyricists"
	case has("编曲"):
		role = "arrangers"
	}
	var start, end int
	if year := discoveryYear.FindString(query); year != "" {
		number := strings.TrimSuffix(year, "年代")
		start, _ = strconv.Atoi(number)
		if len(number) == 2 {
			if start >= 30 {
				start += 1900
			} else {
				start += 2000
			}
		}
		end = start + 1
		if number != year {
			end = start + 10
		}
	}
	favorites := has("收藏", "喜欢的")
	excludeFavorites := has("不要收藏", "排除收藏", "不要喜欢的", "排除喜欢的")
	notRecent := has("最近没听", "久未重听", "好久没听")
	unplayed := has("没听过", "未听过", "从没听") && !notRecent
	cutoff := time.Now().Add(-30 * 24 * time.Hour)
	// Names within one field are alternatives. All named fields must match.
	var required [4]bool
	matches := make([][4]bool, len(items))
	kept := items[:0]
	for _, item := range items {
		t := item.Track
		fields := [...][]string{stringList(t[role]), {stringField(t, "title")}, {stringField(t, "album")}, stringList(t["genres"])}
		var matched [4]bool
		excluded := false
		for i, values := range fields {
			for _, value := range values {
				name := normalize(value)
				if name == "" {
					continue
				}
				if at := strings.Index(query, name); at >= 0 {
					if discoveryExclusion.MatchString(query[:at]) {
						excluded = true
					} else {
						required[i], matched[i] = true, true
					}
				}
			}
		}
		if excluded || favorites && t["loved"] == excludeFavorites {
			continue
		}
		if item.lastPlayed != nil && (unplayed || notRecent && !item.lastPlayed.Before(cutoff)) {
			continue
		}
		if start != 0 {
			date := stringField(t, "release_date")
			y, _ := strconv.Atoi(date[:min(4, len(date))])
			if y < start || y >= end {
				continue
			}
		}
		matches[len(kept)] = matched
		kept = append(kept, item)
	}
	result := kept[:0]
	for i, item := range kept {
		if matches[i] == required {
			result = append(result, item)
		}
	}
	return result
}
