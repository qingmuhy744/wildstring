package main

import (
	"encoding/json"
	"errors"
	"io/fs"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"strconv"
	"strings"

	"github.com/jackc/pgx/v5"
)

type agentMusicSpec struct {
	name, scope, description, method, path string
	readOnly, library, owner               bool
	handler                                func(*server) actorHandler
	props                                  object
	required                               []string
	pathArgs                               map[string]string
	queryArgs                              []string
	bodyArgs                               []string
}

func init() {
	text := object{"type": "string"}
	number := object{"type": "integer"}
	boolType := object{"type": "boolean"}
	decimal := object{"type": "number"}
	values := object{"type": "object"}
	ids := object{"type": "array", "items": text, "minItems": 1, "maxItems": 100}
	page := object{"library_id": text, "limit": number, "offset": number}
	track := object{"library_id": text, "track_id": text}
	library := object{"library_id": text}
	scan := object{"library_id": text, "task_id": text, "limit": number, "offset": number}
	specs := []agentMusicSpec{
		{"get_import_settings", "library:manage", "Read automatic music intake settings.", "GET", "/api/v1/manage/intake/settings", true, true, true, func(s *server) actorHandler { return s.musicIntakeSettings }, library, nil, nil, nil, nil},
		{"set_import_settings", "library:manage", "Update automatic music intake settings.", "PUT", "/api/v1/manage/intake/settings", false, true, true, func(s *server) actorHandler { return s.saveMusicIntakeSettings }, object{"library_id": text, "version": number, "enabled": boolType, "interval_seconds": number, "stable_seconds": number, "download_policy": values}, []string{"version", "enabled", "interval_seconds", "stable_seconds"}, nil, nil, []string{"version", "enabled", "interval_seconds", "stable_seconds", "download_policy"}},
		{"list_intake_items", "library:manage", "List music intake items.", "GET", "/api/v1/manage/intake/items", true, true, true, func(s *server) actorHandler { return s.musicIntakeItems }, page, nil, nil, []string{"limit", "offset"}, nil},
		{"submit_library_task", "library:manage", "Queue a music import or scan.", "POST", "/api/v1/manage/jobs", false, true, true, func(s *server) actorHandler { return s.createMusicJob }, object{"library_id": text, "kind": text, "full": boolType}, []string{"kind"}, nil, nil, []string{"kind", "full"}},
		{"list_library_tasks", "library:manage", "List music import and scan jobs.", "GET", "/api/v1/manage/jobs", true, true, true, func(s *server) actorHandler { return s.musicJobs }, page, nil, nil, []string{"limit", "offset"}, nil},
		{"get_library_task", "library:manage", "Read a music import or scan job.", "GET", "/api/v1/manage/jobs/item", true, true, true, func(s *server) actorHandler { return s.musicJob }, object{"library_id": text, "task_id": text}, []string{"task_id"}, map[string]string{"job": "task_id"}, nil, nil},
		{"get_lyric_candidates", "library:manage", "Read lyric candidates for a track.", "GET", "/api/v1/manage/tracks/item/online-lyrics", true, true, true, func(s *server) actorHandler { return s.pluginLyrics }, track, []string{"track_id"}, map[string]string{"track": "track_id"}, nil, nil},
		{"request_lyrics_lookup", "library:manage", "Queue lyric candidates without applying them.", "POST", "/api/v1/manage/tracks/item/online-lyrics", false, true, true, func(s *server) actorHandler { return s.queuePluginLyrics }, track, []string{"track_id"}, map[string]string{"track": "track_id"}, nil, nil},
		{"get_lyric_scan_settings", "library:manage", "Read lyric scan rate settings.", "GET", "/api/v1/manage/lyric-scan-settings", true, false, true, func(s *server) actorHandler { return s.lyricScanSettings }, object{}, nil, nil, nil, nil},
		{"set_lyric_scan_settings", "library:manage", "Update lyric scan rate settings.", "PUT", "/api/v1/manage/lyric-scan-settings", false, false, true, func(s *server) actorHandler { return s.lyricScanSettings }, object{"version": number, "default_profile": text, "low_seconds": number, "medium_seconds": number, "high_seconds": number}, []string{"version"}, nil, nil, []string{"version", "default_profile", "low_seconds", "medium_seconds", "high_seconds"}},
		{"submit_lyric_scan", "library:manage", "Queue a lyric scan.", "POST", "/api/v1/manage/lyric-scans", false, true, true, func(s *server) actorHandler { return s.createLyricScan }, object{"library_id": text, "scope": text, "scope_id": text, "mode": text, "goal": number, "preference": text, "rate_profile": text, "interval_seconds": number, "force": boolType, "plugin_ids": ids}, nil, nil, nil, []string{"scope", "scope_id", "mode", "goal", "preference", "rate_profile", "interval_seconds", "force", "plugin_ids"}},
		{"get_lyric_scan", "library:manage", "Read a lyric scan and its items.", "GET", "/api/v1/manage/lyric-scans/item", true, true, true, func(s *server) actorHandler { return s.lyricScanDetail }, scan, []string{"task_id"}, map[string]string{"scan": "task_id"}, []string{"limit", "offset"}, nil},
		{"control_lyric_scan", "library:manage", "Pause, resume, cancel or retry a lyric scan.", "POST", "/api/v1/manage/lyric-scans/item/control", false, true, true, func(s *server) actorHandler { return s.lyricScanControl }, object{"library_id": text, "task_id": text, "action": text}, []string{"task_id", "action"}, map[string]string{"scan": "task_id"}, nil, []string{"action"}},
		{"get_loudness", "library:read", "Read track loudness and gain.", "GET", "/api/v1/tracks/item/playback-gain", true, true, false, func(s *server) actorHandler { return s.musicGain }, track, []string{"track_id"}, map[string]string{"track": "track_id"}, nil, nil},
		{"get_gain_settings", "personal:read", "Read personal loudness settings.", "GET", "/api/v1/playback/gain-settings", true, false, false, func(s *server) actorHandler { return s.musicGainSettings }, object{}, nil, nil, nil, nil},
		{"set_gain_settings", "personal:write", "Update personal loudness settings.", "PUT", "/api/v1/playback/gain-settings", false, false, false, func(s *server) actorHandler { return s.saveMusicGainSettings }, object{"version": number, "mode": text, "preamp_db": decimal, "prevent_clipping": boolType}, []string{"version"}, nil, nil, []string{"version", "mode", "preamp_db", "prevent_clipping"}},
		{"adjust_gain", "personal:write", "Adjust personal track or album gain.", "PUT", "/api/v1/tracks/item/playback-gain", false, true, false, func(s *server) actorHandler { return s.adjustMusicGain }, object{"library_id": text, "track_id": text, "adjustment": values}, []string{"track_id", "adjustment"}, map[string]string{"track": "track_id"}, nil, []string{"adjustment"}},
	}
	for _, spec := range specs {
		spec := spec
		registerExtendedAgentTool(spec.name, spec.scope, spec.description, spec.readOnly, spec.props, spec.required, func(s *server, r *http.Request, u user, raw json.RawMessage) (any, error) {
			return s.runAgentMusicSpec(r, u, raw, spec)
		})
	}
	registerExtendedAgentTool("get_intake_item", "library:manage", "Read a music intake item.", true, object{"library_id": text, "item_id": text}, []string{"item_id"}, (*server).agentMusicIntakeItem)
	registerExtendedAgentTool("discover_imports", "library:manage", "Discover files in read-only music sources.", false, page, nil, (*server).agentMusicDiscover)
	registerExtendedAgentTool("list_lyric_scans", "library:manage", "List lyric scans.", true, page, nil, (*server).agentMusicLyricScans)
	registerExtendedAgentTool("request_loudness_analysis", "library:manage", "Queue loudness analysis for tracks.", false, object{"library_id": text, "track_ids": ids}, []string{"track_ids"}, (*server).agentMusicAnalyze)
	registerExtendedAgentTool("get_lyrics_quality", "library:read", "Read lyric quality and preview.", true, track, []string{"track_id"}, (*server).agentMusicLyricsQuality)
}
func agentMusicArgs(raw json.RawMessage, props object, required []string) (map[string]any, error) {
	var args map[string]any
	if err := decodeScopedArgs(raw, &args); err != nil || args == nil {
		return nil, failure(422, "agent_invalid_input")
	}
	for key, value := range args {
		spec, ok := props[key].(object)
		if !ok {
			return nil, failure(422, "agent_invalid_input")
		}
		typ, _ := spec["type"].(string)
		switch typ {
		case "string":
			if _, ok := value.(string); !ok {
				return nil, failure(422, "agent_invalid_input")
			}
		case "integer":
			num, ok := value.(json.Number)
			if !ok {
				return nil, failure(422, "agent_invalid_input")
			}
			if _, err := num.Int64(); err != nil {
				return nil, failure(422, "agent_invalid_input")
			}
		case "number":
			num, ok := value.(json.Number)
			if !ok {
				return nil, failure(422, "agent_invalid_input")
			}
			if _, err := num.Float64(); err != nil {
				return nil, failure(422, "agent_invalid_input")
			}
		case "boolean":
			if _, ok := value.(bool); !ok {
				return nil, failure(422, "agent_invalid_input")
			}
		case "object":
			if _, ok := value.(map[string]any); !ok {
				return nil, failure(422, "agent_invalid_input")
			}
		case "array":
			if _, ok := value.([]any); !ok {
				return nil, failure(422, "agent_invalid_input")
			}
		}
	}
	for _, key := range required {
		if value, ok := args[key]; !ok || value == nil || value == "" {
			return nil, failure(422, "agent_invalid_input")
		}
	}
	return args, nil
}
func agentMusicRequest(r *http.Request, u user, s *server, args map[string]any, scoped bool) (*http.Request, error) {
	clone := r.Clone(r.Context())
	clone.Header = r.Header.Clone()
	if scoped {
		id, _ := args["library_id"].(string)
		if id == "" {
			id = selectedLibrary(r)
		}
		if id == "" && args["track_id"] == nil {
			var err error
			id, err = agentTaskLibrary(r.Context(), s.db, u, "")
			if err != nil {
				return nil, err
			}
		}
		clone.Header.Set("X-Wildstring-Library", id)
	}
	return clone, nil
}
func (s *server) runAgentMusicSpec(r *http.Request, u user, raw json.RawMessage, spec agentMusicSpec) (any, error) {
	if spec.owner && !spec.library {
		if err := userOwner(u); err != nil {
			return nil, err
		}
	}
	args, err := agentMusicArgs(raw, spec.props, spec.required)
	if err != nil {
		return nil, err
	}
	clone, err := agentMusicRequest(r, u, s, args, spec.library)
	if err != nil {
		return nil, err
	}
	clone.Method = spec.method
	query := url.Values{}
	for _, key := range spec.queryArgs {
		if value, ok := args[key].(json.Number); ok {
			v, err := value.Int64()
			if err != nil || v < 0 || v > 1000000 || key == "limit" && (v < 1 || v > 100) {
				return nil, failure(422, "agent_invalid_input")
			}
			query.Set(key, strconv.FormatInt(v, 10))
		}
	}
	pathValues := map[string]string{}
	for key, name := range spec.pathArgs {
		value, _ := args[name].(string)
		if strings.TrimSpace(value) == "" {
			return nil, failure(422, "agent_invalid_input")
		}
		pathValues[key] = value
	}
	body := object{}
	for _, key := range spec.bodyArgs {
		if value, ok := args[key]; ok {
			body[key] = value
		}
	}
	if spec.name == "adjust_gain" {
		body, _ = args["adjustment"].(map[string]any)
	}
	// Match the public defaults when an MCP caller omits optional settings.
	if spec.name == "set_gain_settings" {
		if _, ok := body["mode"]; !ok {
			body["mode"] = "off"
		}
		if _, ok := body["prevent_clipping"]; !ok {
			body["prevent_clipping"] = true
		}
	}
	payload, err := json.Marshal(body)
	if err != nil {
		return nil, err
	}
	return agentCallHandler(clone, u, spec.handler(s), spec.path, string(payload), pathValues, query)
}
func (s *server) agentMusicIntakeItem(r *http.Request, u user, raw json.RawMessage) (any, error) {
	var args struct {
		LibraryID string `json:"library_id"`
		ItemID    string `json:"item_id"`
	}
	if err := decodeScopedArgs(raw, &args); err != nil || args.ItemID == "" {
		return nil, failure(422, "agent_invalid_input")
	}
	clone, err := agentMusicRequest(r, u, s, map[string]any{"library_id": args.LibraryID}, true)
	if err != nil {
		return nil, err
	}
	library := selectedLibrary(clone)
	if err := musicManager(r.Context(), s.db, u, library); err != nil {
		return nil, err
	}
	review, err := readMusicReview(s.db.QueryRow(r.Context(), "SELECT "+musicReviewColumns+" FROM music_intake_reviews WHERE id=$1 AND library_id=$2", args.ItemID, library))
	if err == nil {
		return musicReviewDoc(review), nil
	}
	if !errors.Is(err, pgx.ErrNoRows) {
		return nil, err
	}
	rows, err := s.db.Query(r.Context(), `SELECT f.source_id,f.path,f.status,f.version,f.error_code FROM music_source_files f JOIN music_sources ms ON ms.id=f.source_id WHERE ms.library_id=$1`, library)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	for rows.Next() {
		var row musicIntakeRow
		if err = rows.Scan(&row.SourceID, &row.Path, &row.Status, &row.Version, &row.Error); err != nil {
			return nil, err
		}
		row.ID = importID(row.SourceID, row.Path)
		if row.ID == args.ItemID {
			return musicIntakeDoc(row), nil
		}
	}
	if err = rows.Err(); err != nil {
		return nil, err
	}
	return nil, failure(404, "intake_not_found")
}

func (s *server) agentMusicDiscover(r *http.Request, u user, raw json.RawMessage) (any, error) {
	var args struct {
		LibraryID string `json:"library_id"`
		Limit     int    `json:"limit"`
		Offset    int    `json:"offset"`
	}
	if err := decodeScopedArgs(raw, &args); err != nil {
		return nil, err
	}
	if _, err := scopedPageQuery(args.Limit, args.Offset); err != nil {
		return nil, err
	}
	if args.Limit == 0 {
		args.Limit = 50
	}
	clone, err := agentMusicRequest(r, u, s, map[string]any{"library_id": args.LibraryID}, true)
	if err != nil {
		return nil, err
	}
	library := selectedLibrary(clone)
	if err := musicManager(r.Context(), s.db, u, library); err != nil {
		return nil, err
	}
	rows, err := s.db.Query(r.Context(), `SELECT id,root FROM music_sources WHERE library_id=$1 ORDER BY root`, library)
	if err != nil {
		return nil, err
	}
	type source struct{ id, root string }
	sources := []source{}
	for rows.Next() {
		var item source
		if err = rows.Scan(&item.id, &item.root); err != nil {
			rows.Close()
			return nil, err
		}
		sources = append(sources, item)
	}
	err = rows.Err()
	rows.Close()
	if err != nil {
		return nil, err
	}
	items := []object{}
	index := 0
	more := false
	for _, src := range sources {
		if _, err := validateMusicSource(src.root, s.media.Name()); err != nil {
			continue
		}
		root, err := os.OpenRoot(src.root)
		if err != nil {
			continue
		}
		err = fs.WalkDir(root.FS(), ".", func(path string, entry fs.DirEntry, e error) error {
			if e != nil {
				return nil
			}
			if err := r.Context().Err(); err != nil {
				return err
			}
			if path != "." && strings.HasPrefix(entry.Name(), ".") {
				if entry.IsDir() {
					return fs.SkipDir
				}
				return nil
			}
			if !entry.Type().IsRegular() {
				return nil
			}
			format := strings.TrimPrefix(strings.ToLower(filepath.Ext(path)), ".")
			if mediaTypes[format].media == "" {
				return nil
			}
			if index < args.Offset {
				index++
				return nil
			}
			if len(items) >= args.Limit {
				more = true
				return fs.SkipAll
			}
			index++
			info, err := entry.Info()
			if err != nil {
				return nil
			}
			_, err = s.db.Exec(r.Context(), `INSERT INTO music_source_files(source_id,path,size_bytes,mtime_ns,status) VALUES($1,$2,$3,$4,'waiting') ON CONFLICT(source_id,path) DO NOTHING`, src.id, path, info.Size(), info.ModTime().UnixNano())
			if err != nil {
				return err
			}
			var row musicIntakeRow
			row.ID = importID(src.id, path)
			row.SourceID = src.id
			row.Path = path
			err = s.db.QueryRow(r.Context(), `SELECT status,version,error_code FROM music_source_files WHERE source_id=$1 AND path=$2`, src.id, path).Scan(&row.Status, &row.Version, &row.Error)
			if err != nil {
				return err
			}
			review, e := readMusicReview(s.db.QueryRow(r.Context(), "SELECT "+musicReviewColumns+" FROM music_intake_reviews WHERE source_id=$1 AND source_path=$2", src.id, path))
			if e == nil {
				row.Review = &review
			} else if !errors.Is(e, pgx.ErrNoRows) {
				return e
			}
			items = append(items, musicIntakeDoc(row))
			return nil
		})
		root.Close()
		if err != nil {
			return nil, err
		}
		if more {
			break
		}
	}
	return object{"items": items, "limit": args.Limit, "offset": args.Offset, "has_more": more}, nil
}
func (s *server) agentMusicLyricScans(r *http.Request, u user, raw json.RawMessage) (any, error) {
	var args struct {
		LibraryID string `json:"library_id"`
		Limit     int    `json:"limit"`
		Offset    int    `json:"offset"`
	}
	if err := decodeScopedArgs(raw, &args); err != nil {
		return nil, err
	}
	if _, err := scopedPageQuery(args.Limit, args.Offset); err != nil {
		return nil, err
	}
	if args.Limit == 0 {
		args.Limit = 50
	}
	clone, err := agentMusicRequest(r, u, s, map[string]any{"library_id": args.LibraryID}, true)
	if err != nil {
		return nil, err
	}
	lib := selectedLibrary(clone)
	if err := s.requireMusicEditor(r, u, lib); err != nil {
		return nil, err
	}
	var total int
	if err = s.db.QueryRow(r.Context(), `SELECT count(*) FROM go_lyric_batches WHERE library_id=$1`, lib).Scan(&total); err != nil {
		return nil, err
	}
	rows, err := s.db.Query(r.Context(), `SELECT `+lyricScanSummary+` FROM go_lyric_batches b WHERE b.library_id=$1 ORDER BY b.created_at DESC,b.id LIMIT $2 OFFSET $3`, lib, args.Limit, args.Offset)
	if err != nil {
		return nil, err
	}
	items, err := collectJSON(rows)
	if err != nil {
		return nil, err
	}
	return page(items, total, args.Limit, args.Offset), nil
}
func (s *server) agentMusicAnalyze(r *http.Request, u user, raw json.RawMessage) (any, error) {
	var args struct {
		LibraryID string   `json:"library_id"`
		TrackIDs  []string `json:"track_ids"`
	}
	if err := decodeScopedArgs(raw, &args); err != nil {
		return nil, err
	}
	if len(args.TrackIDs) < 1 || len(args.TrackIDs) > 100 {
		return nil, failure(422, "agent_invalid_input")
	}
	clone, err := agentMusicRequest(r, u, s, map[string]any{"library_id": args.LibraryID}, true)
	if err != nil {
		return nil, err
	}
	clone.Method = "POST"
	seen := map[string]bool{}
	ids := []string{}
	for _, id := range args.TrackIDs {
		if id == "" {
			return nil, failure(422, "agent_invalid_input")
		}
		if seen[id] {
			continue
		}
		seen[id] = true
		if _, err := findTrack(r.Context(), s.db, catalogArgs(clone, u), id); err != nil {
			return nil, err
		}
		ids = append(ids, id)
	}
	items := []object{}
	for _, id := range ids {
		result, err := agentCallHandler(clone, u, s.queueMusicLoudness, "/api/v1/manage/tracks/item/analyze-loudness", "{}", map[string]string{"track": id}, url.Values{})
		if err != nil {
			return nil, err
		}
		var data object
		if err = json.Unmarshal(result.(json.RawMessage), &data); err != nil {
			return nil, err
		}
		data["track_id"] = id
		items = append(items, data)
	}
	return object{"items": items}, nil
}
func (s *server) agentMusicLyricsQuality(r *http.Request, u user, raw json.RawMessage) (any, error) {
	var args struct {
		LibraryID string `json:"library_id"`
		TrackID   string `json:"track_id"`
	}
	if err := decodeScopedArgs(raw, &args); err != nil {
		return nil, err
	}
	if args.TrackID == "" {
		return nil, failure(422, "agent_invalid_input")
	}
	clone, err := agentMusicRequest(r, u, s, map[string]any{"library_id": args.LibraryID, "track_id": args.TrackID}, true)
	if err != nil {
		return nil, err
	}
	track, err := findTrack(r.Context(), s.db, catalogArgs(clone, u), args.TrackID)
	if err != nil {
		return nil, err
	}
	doc, err := s.musicLyricsState(clone, args.TrackID, track, s.db)
	if err != nil {
		return nil, err
	}
	lyrics, ok := doc["effective"].(lyricsValue)
	if !ok {
		return nil, failure(500, "agent_tool_failed")
	}
	data, _ := json.Marshal(lyrics)
	var normalized normalizedPluginLyrics
	if err = json.Unmarshal(data, &normalized); err != nil {
		return nil, err
	}
	omitted := max(len(lyrics.Lines)-10, 0)
	lines := make([]object, 0, len(lyrics.Lines)-omitted)
	for i, line := range lyrics.Lines {
		if i >= 5 && i < 5+omitted {
			continue
		}
		text, _ := truncateReviewText(line.Text, 1000)
		entry := object{"time_ms": line.TimeMS, "text": text, "word_count": len(line.Words)}
		if line.EndMS != nil {
			entry["end_ms"] = line.EndMS
		}
		if line.Translation != "" {
			entry["translation"], _ = truncateReviewText(line.Translation, 1000)
		}
		if line.Romanization != "" {
			entry["romanization"], _ = truncateReviewText(line.Romanization, 1000)
		}
		lines = append(lines, entry)
	}
	return object{"track_id": args.TrackID, "version": doc["version"], "file_version": doc["file_version"], "quality": lyricQuality(normalized), "source": lyrics.Source, "lines": lines, "omitted_middle_lines": omitted, "truncated": omitted > 0}, nil
}
