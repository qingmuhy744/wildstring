package main

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"net/url"
	"regexp"
	"slices"
	"strings"
	"time"
)

const (
	appleFeed             = "https://rss.marketingtools.apple.com/api/v2/"
	listenBrainzSimilar   = "https://labs.api.listenbrainz.org/similar-artists/json"
	listenBrainzAlgorithm = "session_based_days_9000_session_300_contribution_5_threshold_15_limit_50_skip_30"
)

type suggestedSong struct {
	ID, Name, Artist, Album, URL, Source string
	Aliases, Evidence                    []object
}

func recordingDigest(artist, name string) string {
	h := sha256.Sum256([]byte(normalize(artist) + "\n" + normalize(name)))
	return hex.EncodeToString(h[:])
}

var decimalID = regexp.MustCompile(`^[0-9]+$`)

func appleSongURL(raw, region string) string {
	u, err := url.Parse(raw)
	if len(raw) > 2048 || err != nil || u.Scheme != "https" || u.Host != "music.apple.com" || u.User != nil ||
		(!strings.HasPrefix(u.Path, "/"+region+"/album/") && !strings.HasPrefix(u.Path, "/"+region+"/song/")) {
		return ""
	}
	link := "https://music.apple.com" + u.EscapedPath()
	if song := u.Query().Get("i"); decimalID.MatchString(song) {
		link += "?i=" + song
	}
	return link
}

func (s *server) recommendationRequest(ctx context.Context, cfg providerSettings, creds providerCredentials, endpoint string, values url.Values, budget *recommendationBudget) (object, error) {
	requestCtx, cancel := context.WithTimeout(ctx, 5*time.Second)
	defer cancel()
	return s.cachedProvider(requestCtx, cfg, creds, endpoint, values, false, budget)
}

// Choose the first storefront spelling for stable feedback IDs, then interleave by rank.
func (s *server) collectAppleCharts(ctx context.Context, budget *recommendationBudget) ([]suggestedSong, []object, error) {
	cfg, creds, _, err := s.loadProviders(ctx, s.db, false)
	if err != nil {
		return nil, nil, err
	}
	if !cfg.recommendationEnabled(appleCharts, creds) {
		return nil, nil, failure(409, "provider_disabled")
	}
	var charts [][]string
	songs := map[string]*suggestedSong{}
	byID := map[string]string{}
	var warnings []object
	var firstErr error
	for _, region := range []struct{ code, label string }{{"cn", "中国大陆"}, {"hk", "香港"}, {"tw", "台湾"}} {
		data, e := s.recommendationRequest(ctx, cfg, creds, appleFeed+region.code+"/music/most-played/100/songs.json", nil, budget)
		if e != nil {
			if firstErr == nil {
				firstErr = e
			}
			warnings = append(warnings, object{"source": appleCharts, "code": recError(e), "region": region.code})
			continue
		}
		rows := recList(recMap(data["feed"])["results"])
		var chart []string
		for _, raw := range rows[:min(100, len(rows))] {
			row := recMap(raw)
			name, _ := row["name"].(string)
			artist, _ := row["artistName"].(string)
			name, artist = trimText(name, 300), trimText(artist, 200)
			if name == "" || artist == "" {
				continue
			}
			id := "apple_music:" + recordingDigest(artist, name)
			if trackID, _ := row["id"].(string); decimalID.MatchString(trackID) {
				if known, ok := byID[trackID]; ok {
					id = known
				} else {
					byID[trackID] = id
				}
			}
			link, _ := row["url"].(string)
			link = appleSongURL(link, region.code)
			song := songs[id]
			if song == nil {
				album, _ := row["album"].(string)
				song = &suggestedSong{ID: id, Name: name, Artist: artist, Album: trimText(album, 300), Source: appleCharts}
				songs[id] = song
			} else if song.Name != name || song.Artist != artist {
				song.Aliases = append(song.Aliases, object{"name": name, "artists": []string{artist}})
			}
			if song.URL == "" {
				song.URL = link
			}
			if slices.Contains(chart, id) {
				continue
			}
			chart = append(chart, id)
			evidence := object{"source": appleCharts, "summary": "Apple Music " + region.label + "榜", "url": nil}
			if link != "" {
				evidence["url"] = link
			}
			song.Evidence = append(song.Evidence, evidence)
		}
		charts = append(charts, chart)
	}
	if len(songs) == 0 && firstErr != nil {
		return nil, nil, firstErr
	}
	result := make([]suggestedSong, 0, len(songs))
	for rank := 0; len(songs) > 0; rank++ {
		for _, chart := range charts {
			if rank < len(chart) {
				if song := songs[chart[rank]]; song != nil {
					result = append(result, *song)
					delete(songs, song.ID)
				}
			}
		}
	}
	return result, warnings, nil
}

func (s *server) collectSuggestedSongs(ctx context.Context, source string, tags []string, seeds []recommendationCandidate, budget *recommendationBudget) ([]suggestedSong, []object, error) {
	if source == appleCharts {
		return s.collectAppleCharts(ctx, budget)
	}
	rows, err := s.collectLastFM(ctx, source, tags, seeds, budget)
	return rows, nil, err
}

func artistMBIDs(track map[string]any) []string {
	return recArtists(recMap(track["external_ids"]))
}

func (s *server) searchArtistID(ctx context.Context, cfg providerSettings, creds providerCredentials, name string, budget *recommendationBudget) (string, error) {
	if !cfg.MusicBrainz {
		return "", failure(409, "musicbrainz_disabled")
	}
	name = trimText(name, 200)
	escaped := strings.NewReplacer(`\`, `\\`, `"`, `\"`).Replace(name)
	result, err := s.recommendationRequest(ctx, cfg, creds, musicBrainzAPI+"artist", url.Values{"query": {`artist:"` + escaped + `"`}, "fmt": {"json"}, "limit": {"5"}}, budget)
	if err != nil {
		return "", err
	}
	var match string
	rows := recList(result["artists"])
	for _, raw := range rows[:min(5, len(rows))] {
		row := recMap(raw)
		id, _ := row["id"].(string)
		if !recommendationUUID.MatchString(id) {
			continue
		}
		id = strings.ToLower(id)
		for _, v := range append(recList(row["aliases"]), row) {
			alias, _ := recMap(v)["name"].(string)
			if normalize(alias) != normalize(name) {
				continue
			}
			if match != "" && match != id {
				return "", failure(404, "musicbrainz_no_match")
			}
			match = id
			break
		}
	}
	if match == "" {
		return "", failure(404, "musicbrainz_no_match")
	}
	return match, nil
}

// Use only a personal seed. Artist tags take precedence over a name shared by multiple artists.
func (s *server) similarArtistMatches(ctx context.Context, candidates []recommendationCandidate, budget *recommendationBudget) ([]int, error) {
	cfg, creds, _, err := s.loadProviders(ctx, s.db, false)
	if err != nil {
		return nil, err
	}
	if !cfg.recommendationEnabled(similarArtists, creds) {
		return nil, failure(409, "provider_disabled")
	}
	var seed map[string]any
	var mostPlayed float64
	for _, candidate := range candidates {
		t := candidate.Track
		plays, _ := t["play_count"].(float64)
		names := recArtists(t)
		if (t["loved"] != true && plays == 0) || len(names) == 0 || strings.TrimSpace(names[0]) == "" {
			continue
		}
		if seed == nil || (t["loved"] == true && seed["loved"] != true) || (t["loved"] == seed["loved"] && plays > mostPlayed) {
			seed, mostPlayed = t, plays
		}
	}
	if seed == nil {
		return nil, failure(409, "listenbrainz_empty_seed")
	}
	var mbid string
	if ids := artistMBIDs(seed); len(ids) > 0 && recommendationUUID.MatchString(ids[0]) {
		mbid = strings.ToLower(ids[0])
	} else {
		mbid, err = s.searchArtistID(ctx, cfg, creds, recArtists(seed)[0], budget)
		if err != nil {
			return nil, err
		}
	}
	response, err := s.recommendationRequest(ctx, cfg, creds, listenBrainzSimilar, url.Values{"artist_mbids": {mbid}, "algorithm": {listenBrainzAlgorithm}}, budget)
	if err != nil {
		return nil, err
	}
	ids, names := map[string]bool{}, map[string]bool{}
	rows := recList(response["artists"])
	for _, raw := range rows[:min(100, len(rows))] {
		row := recMap(raw)
		id, _ := row["artist_mbid"].(string)
		name, _ := row["name"].(string)
		id = strings.ToLower(id)
		if row["reference_mbid"] != mbid || id == mbid || !recommendationUUID.MatchString(id) || strings.TrimSpace(name) == "" {
			continue
		}
		ids[id] = true
		names[normalize(trimText(name, 200))] = true
	}
	var matches []int
	for i, candidate := range candidates {
		tagged := artistMBIDs(candidate.Track)
		matched := slices.ContainsFunc(tagged, func(id string) bool { return ids[strings.ToLower(id)] })
		if len(tagged) == 0 {
			matched = slices.ContainsFunc(recArtists(candidate.Track), func(name string) bool { return names[normalize(name)] })
		}
		if matched {
			matches = append(matches, i)
		}
	}
	return matches, nil
}

// Daily picks require one unambiguous recording. The external list excludes any
// song already present, and keeps all matching editions for saved entries.
type recordingRef struct {
	index int
	album string
}
type recordingIndex map[[2]string][]recordingRef

func (idx recordingIndex) add(i int, track map[string]any) {
	title := normalize(remoteText(track["title"]))
	album := normalize(remoteText(track["album"]))
	for _, artist := range recArtists(track) {
		key := [2]string{title, normalize(artist)}
		idx[key] = append(idx[key], recordingRef{i, album})
	}
}

func (idx recordingIndex) match(song object) []int {
	var result []int
	album := normalize(remoteText(song["album"]))
	for _, raw := range append(recList(song["aliases"]), song) {
		variant := recMap(raw)
		title := normalize(remoteText(variant["name"]))
		for _, artist := range recArtists(variant) {
			for _, ref := range idx[[2]string{title, normalize(artist)}] {
				if (album == "" || ref.album == album) && !slices.Contains(result, ref.index) {
					result = append(result, ref.index)
				}
			}
		}
	}
	return result
}
