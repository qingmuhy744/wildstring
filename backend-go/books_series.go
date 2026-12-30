package main

import (
	"sort"
	"strings"
)

func bookTime(item object) float64 {
	latest := 0.0
	for _, key := range []string{"reading_progress", "listening_progress"} {
		if progress, ok := item[key].(object); ok {
			if stamp, ok := progress["updated_at"].(float64); ok && stamp > latest {
				latest = stamp
			}
		}
	}
	return latest
}
func sortBookItems(items []object, series bool) {
	sort.SliceStable(items, func(i, j int) bool {
		a, b := items[i], items[j]
		if series {
			x, xok := a["series_index"].(float64)
			y, yok := b["series_index"].(float64)
			if xok != yok {
				return !xok
			}
			if xok && x != y {
				return x < y
			}
		} else if bookTime(a) != bookTime(b) {
			return bookTime(a) > bookTime(b)
		}
		x, y := normalize(a["title"].(string)), normalize(b["title"].(string))
		if x != y {
			return x < y
		}
		return a["id"].(string) < b["id"].(string)
	})
}
func groupBookSeries(items []object, only bool) ([]object, object) {
	var resume object
	var resumeAt float64
	groups := map[string][]object{}
	for _, item := range items {
		name, _ := item["series_name"].(string)
		if strings.TrimSpace(name) != "" {
			key := normalize(name)
			groups[key] = append(groups[key], item)
		}
	}
	out := []object{}
	seen := map[string]bool{}
	for _, item := range items {
		name, _ := item["series_name"].(string)
		key := normalize(name)
		members := groups[key]
		if len(members) == 0 || (!only && len(members) < 2) {
			if !only {
				out = append(out, object{"entry_kind": "book", "book": item})
			}
			continue
		}
		if seen[key] {
			continue
		}
		seen[key] = true
		ordered := append([]object(nil), members...)
		sortBookItems(ordered, true)
		titles := []string{}
		authors := []string{}
		narrators := []string{}
		seenAuthors := map[string]bool{}
		seenNarrators := map[string]bool{}
		hasEbook, hasAudio := false, false
		var coverID any
		status := "unread"
		var latest any
		stamp := 0.0
		for _, v := range ordered {
			if len(titles) < 3 {
				titles = append(titles, v["title"].(string))
			}
			hasEbook = hasEbook || v["has_ebook"] == true
			hasAudio = hasAudio || v["has_audiobook"] == true
			if coverID == nil && v["has_cover"] == true {
				coverID = v["id"]
			}
			if v["progress_status"] == "in_progress" {
				status = "in_progress"
				// Only the active medium counts. A later finished read must not
				// move an older listening position ahead of another book.
				if !only {
					kind := v["resume_kind"].(string)
					progress := v[kind+"_progress"].(object)
					updated, _ := progress["updated_at"].(float64)
					if resume == nil || updated > resumeAt {
						resume, resumeAt = v, updated
					}
				}
			} else if v["progress_status"] == "finished" && status == "unread" {
				status = "finished"
			}
			if t := bookTime(v); t > stamp {
				stamp = t
				latest = t
			}
			for _, field := range []struct {
				key  string
				list *[]string
				seen map[string]bool
			}{{"authors", &authors, seenAuthors}, {"narrators", &narrators, seenNarrators}} {
				switch names := v[field.key].(type) {
				case []string:
					for _, name := range names {
						if !field.seen[name] {
							*field.list = append(*field.list, name)
							field.seen[name] = true
						}
					}
				case []any:
					for _, entry := range names {
						if name, ok := entry.(string); ok && !field.seen[name] {
							*field.list = append(*field.list, name)
							field.seen[name] = true
						}
					}
				}
			}
		}
		out = append(out, object{"entry_kind": "series", "series_name": name, "book_count": len(members), "has_cover": coverID != nil, "cover_book_id": coverID, "has_ebook": hasEbook, "has_audiobook": hasAudio, "authors": authors, "narrators": narrators, "progress_status": status, "latest_progress_at": latest, "sample_titles": titles})
	}
	if only {
		sort.SliceStable(out, func(i, j int) bool {
			a, aok := out[i]["latest_progress_at"].(float64)
			b, bok := out[j]["latest_progress_at"].(float64)
			if aok != bok {
				return aok
			}
			if a != b {
				return a > b
			}
			return normalize(out[i]["series_name"].(string)) < normalize(out[j]["series_name"].(string))
		})
	}
	return out, resume
}
