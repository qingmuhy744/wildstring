package main

import (
	"bytes"
	"context"
	"encoding/json"
	"maps"
	"net/http"
	"path/filepath"
	"sort"
	"strconv"
	"strings"
	"time"

	"github.com/jackc/pgx/v5"
)

func (s *server) registerMusicEdits(mux *http.ServeMux) {
	mux.HandleFunc("GET /api/v1/manage/tracks/{track}/metadata", s.protected(s.musicMetadata))
	mux.HandleFunc("PUT /api/v1/manage/tracks/{track}/metadata", s.protected(s.saveMusicMetadata))
	mux.HandleFunc("GET /api/v1/manage/tracks/{track}/lyrics", s.protected(s.musicLyricsEditor))
	mux.HandleFunc("POST /api/v1/manage/tracks/{track}/lyrics/preview", s.protected(s.previewMusicLyrics))
	mux.HandleFunc("PUT /api/v1/manage/tracks/{track}/lyrics", s.protected(s.saveMusicLyrics))
}
func musicEditor(u user) error {
	if !u.editsMusic {
		return failure(403, "metadata_write_required")
	}
	return nil
}

var metadataArrays = map[string]string{"artists": "artist", "album_artists": "album_artist", "composers": "composer", "lyricists": "lyricist", "arrangers": "arranger", "vocalists": "vocalist", "genres": "", "tags": ""}
var metadataStrings = map[string]bool{"title": true, "version": true, "album": true, "artist_credit": true, "album_artist_credit": true, "release_date": true, "original_date": true, "label": true, "catalog_number": true, "description": true}
var metadataNumbers = map[string]bool{"track_number": true, "part_number": true, "disc_number": true, "track_total": true, "disc_total": true}

const (
	musicVersionLimit = 80
	musicPartLimit    = 999
)

func validateMusicOverrides(values map[string]any) error {
	for key, value := range values {
		if key == "external_ids" {
			ids, ok := value.(map[string]any)
			if !ok || len(ids) > 50 {
				return failure(422, "invalid_metadata")
			}
			for name, item := range ids {
				if strings.TrimSpace(name) == "" || len(name) > 100 || strings.ContainsRune(name, 0) {
					return failure(422, "invalid_metadata")
				}
				items, list := item.([]any)
				if !list {
					items = []any{item}
				}
				if len(items) > 50 {
					return failure(422, "invalid_metadata")
				}
				for _, entry := range items {
					text, ok := entry.(string)
					if !ok || len(text) > 1000 || strings.ContainsRune(text, 0) {
						return failure(422, "invalid_metadata")
					}
				}
			}
			continue
		}
		if _, ok := metadataArrays[key]; ok {
			arr, ok := value.([]any)
			if !ok || len(arr) > 50 {
				return failure(422, "invalid_metadata")
			}
			clean := []string{}
			seen := map[string]bool{}
			for _, v := range arr {
				s, ok := v.(string)
				s = strings.TrimSpace(s)
				if !ok || s == "" || len([]rune(s)) > 1000 || strings.ContainsRune(s, 0) {
					return failure(422, "invalid_metadata")
				}
				if !seen[s] {
					seen[s] = true
					clean = append(clean, s)
				}
			}
			values[key] = clean
			continue
		}
		if metadataStrings[key] {
			if value == nil && (key == "version" || key == "album" || key == "release_date" || key == "original_date" || key == "label" || key == "catalog_number") {
				continue
			}
			str, ok := value.(string)
			if !ok {
				return failure(422, "invalid_metadata")
			}
			str = strings.TrimSpace(str)
			max := 1000
			switch key {
			case "version":
				if str == "" {
					values[key] = nil
					continue
				}
				max = musicVersionLimit
			case "description":
				max = 4096
			case "label", "catalog_number":
				max = 500
			}
			if (str == "" && key != "artist_credit" && key != "album_artist_credit" && key != "description") || len([]rune(str)) > max || strings.ContainsRune(str, 0) {
				return failure(422, "invalid_metadata")
			}
			if key == "release_date" || key == "original_date" {
				layout := "2006-01-02"
				date := str
				if len(date) == 4 {
					date += "-01-01"
				} else if len(date) == 7 {
					date += "-01"
				}
				if len(date) != 10 {
					return failure(422, "invalid_metadata")
				}
				if _, err := time.Parse(layout, date); err != nil {
					return failure(422, "invalid_metadata")
				}
			}
			values[key] = str
			continue
		}
		if metadataNumbers[key] {
			if value == nil {
				continue
			}
			num, ok := value.(json.Number)
			if !ok {
				return failure(422, "invalid_metadata")
			}
			n, err := strconv.Atoi(string(num))
			if err != nil || n < 1 || n > 99999 || (key == "part_number" && n > musicPartLimit) {
				return failure(422, "invalid_metadata")
			}
			values[key] = n
			continue
		}
		return failure(422, "invalid_metadata")
	}
	return nil
}
func loadMetadataEdit(ctx context.Context, db queryable, id string) (int, map[string]any, map[string]any, error) {
	var version int
	var observed, overrides []byte
	err := db.QueryRow(ctx, `SELECT coalesce(m.version,1),coalesce(m.observed,t.metadata),coalesce(m.overrides,'{}'::jsonb) FROM tracks t LEFT JOIN music_metadata m ON m.track_id=t.id WHERE t.id=$1`, id).Scan(&version, &observed, &overrides)
	if err != nil {
		return 0, nil, nil, err
	}
	var obs, over map[string]any
	if err := json.Unmarshal(observed, &obs); err != nil {
		return 0, nil, nil, err
	}
	if err := json.Unmarshal(overrides, &over); err != nil {
		return 0, nil, nil, err
	}
	return version, obs, over, nil
}

var metadataDetailDefaults = map[string]any{
	"version":             nil,
	"part_number":         nil,
	"artist_credit":       "",
	"album_artist_credit": "",
	"composers":           []string{},
	"lyricists":           []string{},
	"arrangers":           []string{},
	"vocalists":           []string{},
	"genres":              []string{},
	"track_total":         nil,
	"disc_total":          nil,
	"release_date":        nil,
	"original_date":       nil,
	"label":               "",
	"catalog_number":      "",
	"external_ids":        map[string]any{},
	"description":         "",
	"tags":                []string{},
}

func cloneMetadataField(v any) any {
	if v == nil {
		return nil
	}
	b, err := json.Marshal(v)
	if err != nil {
		return v
	}
	var out any
	dec := json.NewDecoder(bytes.NewReader(b))
	dec.UseNumber()
	if err := dec.Decode(&out); err != nil {
		return v
	}
	return out
}

func filterEditableMetadata(m map[string]any) map[string]any {
	out := map[string]any{}
	for k, def := range metadataDetailDefaults {
		if v, ok := m[k]; ok {
			out[k] = v
		} else {
			out[k] = cloneMetadataField(def)
		}
	}
	for _, k := range []string{"title", "title_source", "artists", "album", "album_artists", "track_number", "disc_number"} {
		if v, ok := m[k]; ok {
			out[k] = v
		} else {
			switch k {
			case "artists", "album_artists":
				out[k] = []string{}
			case "title", "title_source":
				out[k] = ""
			default:
				out[k] = nil
			}
		}
	}
	return out
}

func loadMetadataOrigins(ctx context.Context, db queryable, id string, over map[string]any) (object, error) {
	origins := object{}
	if len(over) == 0 {
		return origins, nil
	}
	if err := db.QueryRow(ctx, "SELECT origins FROM music_metadata WHERE track_id=$1", id).Scan(&origins); err != nil {
		return nil, err
	}
	for k := range origins {
		if _, ok := over[k]; !ok {
			delete(origins, k)
		}
	}
	for k := range over {
		if origins[k] == nil {
			origins[k] = "manual"
		}
	}
	return origins, nil
}

func metadataDoc(id string, t trackRecord, version int, obs, over map[string]any) object {
	filteredObs := filterEditableMetadata(obs)
	effective := map[string]any{}
	for k, v := range filteredObs {
		effective[k] = v
	}
	origins := object{}
	for k, v := range over {
		effective[k] = v
		origins[k] = "manual"
	}
	name := filepath.Base(t.RelativePath)
	if s, ok := obs["relative_path"].(string); ok && s != "" {
		name = filepath.Base(s)
	}
	var sourcePath any = t.RelativePath
	if t.RelativePath == "" {
		sourcePath = nil
	}
	sourceStem := strings.TrimSuffix(name, filepath.Ext(name))
	return object{"track_id": id, "path": t.RelativePath, "source_path": sourcePath, "source_filename": name, "source_stem": sourceStem, "album_id": obs["album_id"], "version": version, "observed": filteredObs, "overrides": over, "effective": effective, "origins": origins}
}
func (s *server) lookupTrackSourcePath(ctx context.Context, id string) string {
	var root, rel string
	err := s.db.QueryRow(ctx, `SELECT ms.root, sf.path FROM music_source_files sf JOIN music_sources ms ON ms.id=sf.source_id WHERE sf.track_id=$1 ORDER BY (sf.status='imported') DESC,sf.observed_at DESC,sf.path LIMIT 1`, id).Scan(&root, &rel)
	if err != nil || root == "" {
		return ""
	}
	return filepath.Join(root, rel)
}
func (s *server) addOwnerSourcePath(ctx context.Context, u user, id string, doc object) {
	if u.Profile == "owner" {
		if path := s.lookupTrackSourcePath(ctx, id); path != "" {
			doc["source_path"] = path
		}
	}
}

func (s *server) musicMetadata(w http.ResponseWriter, r *http.Request, u user) error {
	id := r.PathValue("track")
	t, err := findEditableTrack(r.Context(), s.db, catalogArgs(r, u), id)
	if err != nil {
		return err
	}
	version, obs, over, err := loadMetadataEdit(r.Context(), s.db, id)
	if err != nil {
		return err
	}
	origins, err := loadMetadataOrigins(r.Context(), s.db, id, over)
	if err != nil {
		return err
	}
	doc := metadataDoc(id, t, version, obs, over)
	doc["origins"] = origins
	var metadata map[string]any
	_ = json.Unmarshal(t.Metadata, &metadata)
	doc["album_id"] = metadata["album_id"]
	s.addOwnerSourcePath(r.Context(), u, id, doc)
	writeJSON(w, 200, doc)
	return nil
}
func (s *server) saveMusicMetadata(w http.ResponseWriter, r *http.Request, u user) error {
	id := r.PathValue("track")
	t, err := findEditableTrack(r.Context(), s.db, catalogArgs(r, u), id)
	if err != nil {
		return err
	}
	var body struct {
		Version   int             `json:"version"`
		Overrides json.RawMessage `json:"overrides"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	if body.Version < 1 {
		return failure(422, "invalid_metadata")
	}
	decoder := json.NewDecoder(strings.NewReader(string(body.Overrides)))
	decoder.UseNumber()
	var over map[string]any
	if err := decoder.Decode(&over); err != nil || over == nil {
		return failure(422, "invalid_metadata")
	}
	if err := validateMusicOverrides(over); err != nil {
		return err
	}
	ctx := r.Context()
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	doc, err := saveMetadataWithHistory(ctx, tx, id, body.Version, over, t, u.ID, "manual", "")
	if err != nil {
		return err
	}
	if err := tx.Commit(ctx); err != nil {
		return err
	}
	s.addOwnerSourcePath(ctx, u, id, doc)
	s.refreshMusicPortable(ctx, id)
	writeJSON(w, 200, doc)
	return nil
}

func saveMetadataWithHistory(ctx context.Context, tx pgx.Tx, id string, expected int, overrides map[string]any, t trackRecord, actor, source, ref string) (object, error) {
	_, _, before, err := loadMetadataEdit(ctx, tx, id)
	if err != nil {
		return nil, err
	}
	origins, err := loadMetadataOrigins(ctx, tx, id, before)
	if err != nil {
		return nil, err
	}
	doc, err := saveMetadataEdit(ctx, tx, id, expected, overrides, t)
	if err != nil {
		return nil, err
	}
	changed := changedMetadataFields(before, overrides)
	if len(changed) > 0 {
		for _, field := range changed {
			if _, set := overrides[field]; set {
				origins[field] = source
			} else {
				delete(origins, field)
			}
		}
		if _, err = tx.Exec(ctx, "UPDATE music_metadata SET origins=$2 WHERE track_id=$1", id, origins); err != nil {
			return nil, err
		}
		if strings.Contains(source, ":") {
			source = "provider"
		}
		_, err = insertTrackHistory(ctx, tx, id, t.LibraryID, actor, "track_metadata", object{"overrides": before}, object{"overrides": overrides}, historyNote(source, ref, expected, changed))
	}
	doc["origins"] = origins
	return doc, err
}

func changedMetadataFields(before, after map[string]any) []string {
	keys := map[string]bool{}
	for k := range before {
		keys[k] = true
	}
	for k := range after {
		keys[k] = true
	}
	changed := []string{}
	for k := range keys {
		bv, bok := before[k]
		av, aok := after[k]
		if bok != aok {
			changed = append(changed, k)
			continue
		}
		bb, _ := json.Marshal(bv)
		ab, _ := json.Marshal(av)
		if !bytes.Equal(bb, ab) {
			changed = append(changed, k)
		}
	}
	sort.Strings(changed)
	return changed
}

// Keep references to an imported album when an edit leaves its grouping unchanged.
func sameMusicAlbum(previous, next map[string]any) bool {
	if normalize(stringField(previous, "album")) != normalize(stringField(next, "album")) {
		return false
	}
	left, right := stringList(previous["album_artists"]), stringList(next["album_artists"])
	if len(left) != len(right) {
		return false
	}
	if len(left) == 0 {
		return filepath.Dir(stringField(previous, "relative_path")) == filepath.Dir(stringField(next, "relative_path"))
	}
	for i, v := range left {
		if normalize(v) != normalize(right[i]) {
			return false
		}
	}
	return true
}

func musicAlbumID(library, title string, artists []string, path string) string {
	if title == "" {
		return ""
	}
	if len(artists) == 0 {
		return importID(library, normalize(title), "folder", filepath.Dir(path))
	}
	return importID(library, normalize(title), normalize(strings.Join(artists, " ")))
}

func saveMetadataEdit(ctx context.Context, tx pgx.Tx, id string, expected int, over map[string]any, t trackRecord) (object, error) {
	var library string
	var current []byte
	if err := tx.QueryRow(ctx, "SELECT library_id,metadata FROM tracks WHERE id=$1 FOR UPDATE", id).Scan(&library, &current); err != nil {
		return nil, err
	}
	version, obs, previousOverrides, err := loadMetadataEdit(ctx, tx, id)
	if err != nil {
		return nil, err
	}
	if version != expected {
		return nil, failure(409, "metadata_version_conflict")
	}
	var previous map[string]any
	if err := json.Unmarshal(current, &previous); err != nil {
		return nil, err
	}
	merged := maps.Clone(previous)
	// A provider can fill a field absent from the source tags. Restoring its
	// original absence must also remove it from the effective metadata.
	for key := range previousOverrides {
		if _, exists := obs[key]; !exists {
			delete(merged, key)
		}
	}
	for k := range metadataArrays {
		if v, ok := obs[k]; ok {
			merged[k] = v
		}
	}
	for k := range metadataStrings {
		if v, ok := obs[k]; ok {
			merged[k] = v
		}
	}
	for k := range metadataNumbers {
		if v, ok := obs[k]; ok {
			merged[k] = v
		}
	}
	if observedIDs, ok := obs["external_ids"]; ok {
		merged["external_ids"] = observedIDs
	}
	for k, v := range over {
		merged[k] = v
	}
	title, _ := merged["title"].(string)
	album, _ := merged["album"].(string)
	names := func(key string) []string { return stringList(merged[key]) }
	albumID := stringField(previous, "album_id")
	if albumID == "" || !sameMusicAlbum(previous, merged) {
		albumID = musicAlbumID(library, album, names("album_artists"), stringField(merged, "relative_path"))
	}
	merged["album_id"] = albumID
	merged["album_sort_key"] = browseSortKey(album)
	merged["title_source"] = obs["title_source"]
	if _, ok := over["title"]; ok {
		merged["title_source"] = "user"
	}
	terms := []string{title, album}
	for field := range metadataArrays {
		terms = append(terms, names(field)...)
	}
	search := normalize(strings.Join(terms, " "))
	_, err = tx.Exec(ctx, `UPDATE tracks SET metadata=$2,sort_key=$3,search_text=$4 WHERE id=$1`, id, merged, browseSortKey(title), search)
	if err != nil {
		return nil, err
	}
	_, err = tx.Exec(ctx, `INSERT INTO music_metadata(track_id,version,observed,overrides) VALUES($1,$2,$3,$4) ON CONFLICT(track_id) DO UPDATE SET version=excluded.version,overrides=excluded.overrides`, id, version+1, obs, over)
	if err != nil {
		return nil, err
	}
	if _, err = tx.Exec(ctx, "DELETE FROM track_artists WHERE track_id=$1", id); err != nil {
		return nil, err
	}
	for field, role := range metadataArrays {
		if role == "" {
			continue
		}
		for _, name := range names(field) {
			artistID := importID("artist", normalize(name))
			if _, err = tx.Exec(ctx, "INSERT INTO artists(id,name,sort_key,search_text) VALUES($1,$2,$3,$4) ON CONFLICT DO NOTHING", artistID, name, browseSortKey(name), normalize(name)); err != nil {
				return nil, err
			}
			if _, err = tx.Exec(ctx, "INSERT INTO track_artists(track_id,artist_id,role) VALUES($1,$2,$3) ON CONFLICT DO NOTHING", id, artistID, role); err != nil {
				return nil, err
			}
		}
	}
	doc := metadataDoc(id, t, version+1, obs, over)
	doc["album_id"] = albumID
	return doc, nil
}
