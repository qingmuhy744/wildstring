package main

import "encoding/json"

// The SQLite selection points at a normalized candidate before any manual offset.
// Its portable copy, if present, already includes the offset.
type sqliteLyrics struct {
	Text                                   *string `json:"text"`
	Selection                              *string `json:"selected_candidate"`
	Bundle                                 *string `json:"portable_bundle"`
	Remote, Candidate, SourceID, SourceURL *string `json:"-"`
}

func (row *sqliteLyrics) resolve() (*lyricsValue, lyricsValue, error) {
	observed := noneMusicLyrics()
	if row.Remote != nil {
		parsed, err := parseMusicLyricsMode(*row.Remote, false)
		if err != nil {
			return nil, observed, err
		}
		if parsed.Kind != "none" {
			source := "embedded"
			parsed.Source = &source
		}
		observed = parsed
	}
	var selection struct {
		Offset int `json:"offset_ms"`
	}
	var effective lyricsValue
	if row.Candidate != nil && row.Selection != nil && json.Unmarshal([]byte(*row.Selection), &selection) == nil {
		if err := json.Unmarshal([]byte(*row.Candidate), &effective); err != nil {
			return nil, observed, err
		}
		if row.SourceID != nil {
			effective.SourceID = *row.SourceID
		}
		if row.SourceURL != nil {
			effective.SourceURL = *row.SourceURL
		}
		effective.Offset = &selection.Offset
	} else if row.Bundle != nil {
		if err := json.Unmarshal([]byte(*row.Bundle), &effective); err != nil {
			return nil, observed, err
		}
	} else if row.Text != nil {
		parsed, err := parseMusicLyricsMode(*row.Text, false)
		return &parsed, observed, err
	} else {
		return &observed, observed, nil
	}
	if effective.Lines == nil {
		return nil, observed, failure(422, "invalid_lyrics_bundle")
	}
	if err := moveLyricLayers(effective.Lines, effective.Lines, effective.Layers); err != nil {
		return nil, observed, err
	}
	if offset := selection.Offset; offset != 0 {
		shift := func(lines []lyricLine) {
			for i := range lines {
				line := &lines[i]
				if line.TimeMS != nil {
					*line.TimeMS = max(0, *line.TimeMS+offset)
				}
				if line.EndMS != nil {
					*line.EndMS = max(0, *line.EndMS+offset)
				}
				for j := range line.Words {
					word := &line.Words[j]
					word.Start = max(0, word.Start+int64(offset))
					word.End = max(0, word.End+int64(offset))
				}
			}
		}
		shift(effective.Lines)
		for _, layer := range effective.Layers {
			shift(layer)
		}
	}
	if row.Text == nil {
		text := musicLyricsText(effective)
		row.Text = &text
	}
	return &effective, observed, nil
}

// SQLite stores candidate selections and timed layers as JSON strings. Resolve
// those layers while the legacy candidate table is still available.
func (row *sqliteLyrics) historyState(raw string) (string, error) {
	if err := json.Unmarshal([]byte(raw), row); err != nil {
		return "", err
	}
	if row.Bundle == nil && row.Candidate == nil {
		return raw, nil
	}
	lyrics, _, err := row.resolve()
	if err != nil {
		return "", err
	}
	state := lyricEditSnapshot{Text: row.Text, Selection: row.Selection}
	if row.Bundle != nil {
		state.Bundle = json.RawMessage(*row.Bundle)
	}
	state.Lyrics, err = json.Marshal(lyrics)
	if err != nil {
		return "", err
	}
	data, err := json.Marshal(state)
	return string(data), err
}
