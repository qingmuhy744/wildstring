package main

import (
	"encoding/json"
	"errors"
	"net/http"
	"sort"
	"strings"
	"unicode/utf8"

	"github.com/jackc/pgx/v5"
)

func init() {
	text := object{"type": "string"}
	page := object{"type": "integer", "minimum": 1, "maximum": 100}
	offset := object{"type": "integer", "minimum": 0}
	flag := object{"type": "boolean"}
	properties := agentTools[0]["input_schema"].(object)["properties"].(object)
	for _, key := range []string{"album_id", "artist_id"} {
		properties[key] = text
	}
	properties["missing_cover"], properties["missing_release_date"] = flag, flag
	add := func(name, description string, properties object, required []string) {
		schema := object{"type": "object", "properties": properties, "additionalProperties": false}
		if len(required) > 0 {
			schema["required"] = required
		}
		agentTools = append(agentTools, object{"name": name, "description": description, "scope": "library:read", "read_only": true, "input_schema": schema})
	}
	add("inspect_library", "Inspect accessible tracks using local structural rules.", object{"library_id": text, "album_id": text, "only_issues": flag, "severity": text, "rules": object{"type": "array", "items": text}, "limit": page, "offset": offset}, nil)
	add("get_inspection_rules", "List available music inspection rules.", object{}, nil)
	add("get_library_summary", "Summarize the selected accessible library.", object{"library_id": text}, nil)
	metadata := agentMCPSchemas["list_metadata_values"]
	agentTools = append(agentTools, object{"name": "list_metadata_values", "description": metadata["description"], "scope": "library:read", "read_only": true, "input_schema": object(metadata["inputSchema"].(map[string]any))})
	add("list_music_libraries", "List accessible music libraries and counts.", object{}, nil)
	add("search_albums", "Search accessible albums.", object{"q": text, "library_id": text, "artist_id": text, "missing_cover": flag, "missing_release_date": flag, "limit": page, "offset": offset}, nil)
	add("search_artists", "Search accessible artists.", object{"q": text, "library_id": text, "limit": page, "offset": offset}, nil)
	add("get_album_tracks", "List tracks from an accessible album.", object{"album_id": text, "library_id": text, "limit": page, "offset": offset}, []string{"album_id"})
}
func (s *server) agentCatalogTool(r *http.Request, u user, name string, args agentArguments) (any, error) {
	values := catalogArgs(r, u)
	if args.LibraryID != "" {
		values[2] = args.LibraryID
	}
	limit := args.Limit
	if limit == 0 {
		limit = 50
	}
	var items []json.RawMessage
	var total int
	switch name {
	case "inspect_library":
		if args.Severity != "" && args.Severity != "info" && args.Severity != "warning" {
			return nil, failure(422, "agent_invalid_input")
		}
		for _, rule := range args.Rules {
			if _, ok := agentInspectionRules[rule]; !ok {
				return nil, failure(422, "agent_invalid_input")
			}
		}
		library, err := agentTaskLibrary(r.Context(), s.db, u, values[2].(string))
		if err != nil {
			return nil, err
		}
		index, err := s.agentInspectionContext(r.Context(), u, library)
		if err != nil {
			return nil, err
		}
		ids := make([]string, 0, len(index.tracks))
		for id := range index.tracks {
			ids = append(ids, id)
		}
		sort.Strings(ids)
		matches := []object{}
		for _, id := range ids {
			track := index.tracks[id]
			if args.AlbumID != "" && inspectionString(track.Metadata["album_id"]) != args.AlbumID {
				continue
			}
			doc := agentInspectTrack(track, index, args.Rules)
			if args.Severity != "" {
				findings := []object{}
				codes := []string{}
				for _, finding := range doc["findings"].([]object) {
					if finding["severity"] == args.Severity {
						findings = append(findings, finding)
						codes = append(codes, finding["code"].(string))
					}
				}
				doc["findings"], doc["issues"] = findings, codes
			}
			if args.OnlyIssues && len(doc["issues"].([]string)) == 0 {
				continue
			}
			matches = append(matches, doc)
		}
		total := len(matches)
		start := args.Offset
		if start > total {
			start = total
		}
		end := start + limit
		if end > total {
			end = total
		}
		result := page(matches[start:end], total, limit, args.Offset)
		result["library_id"] = library
		result["context_limited"] = index.truncated
		return result, nil
	case "get_inspection_rules":
		codes := make([]string, 0, len(agentInspectionRules))
		for code := range agentInspectionRules {
			codes = append(codes, code)
		}
		sort.Strings(codes)
		rules := make([]object, 0, len(codes))
		for _, code := range codes {
			rule := agentInspectionRules[code]
			rules = append(rules, object{"code": code, "summary": rule.Summary, "severity": rule.Severity})
		}
		return object{"items": rules, "total": len(rules)}, nil
	case "get_library_summary":
		library, err := agentTaskLibrary(r.Context(), s.db, u, values[2].(string))
		if err != nil {
			return nil, err
		}
		var trackCount, albumCount, missingTitle, missingArtist, missingAlbum, missingCover int
		err = s.db.QueryRow(r.Context(), `WITH visible AS (`+visibleTracks+`) SELECT count(*),count(DISTINCT nullif(metadata->>'album_id','')),count(*) FILTER(WHERE coalesce(metadata->>'title','')=''),count(*) FILTER(WHERE coalesce(jsonb_array_length(metadata->'artists'),0)=0),count(*) FILTER(WHERE coalesce(metadata->>'album','')=''),count(*) FILTER(WHERE NOT coalesce((metadata->>'has_cover')::boolean,false)) FROM visible WHERE metadata->>'status'='available'`, u.ID, u.Profile, library).Scan(&trackCount, &albumCount, &missingTitle, &missingArtist, &missingAlbum, &missingCover)
		if err != nil {
			return nil, err
		}
		return object{"library_id": library, "track_count": trackCount, "album_count": albumCount, "issues": object{"missing_title": missingTitle, "missing_artist": missingArtist, "missing_album": missingAlbum, "missing_cover": missingCover}}, nil
	case "list_music_libraries":
		err := s.db.QueryRow(r.Context(), `WITH visible AS (`+visibleTracks+`),listed AS (
 SELECT jsonb_build_object('id',l.id,'name',l.name,'enabled',l.enabled,'storage_backend','local',
 'track_count',count(v.id),'album_count',count(DISTINCT nullif(v.metadata->>'album_id',''))) doc,l.name,l.id
 FROM libraries l LEFT JOIN visible v ON v.library_id=l.id AND v.metadata->>'status'='available'
 WHERE `+allowedLibrary+` AND ($3='' OR l.id=$3) GROUP BY l.id)
 SELECT count(*),coalesce(jsonb_agg(doc ORDER BY name,id),'[]'::jsonb) FROM listed`, values...).Scan(&total, &items)
		if err != nil {
			return nil, err
		}
		return object{"items": items, "total": total}, nil
	case "search_albums":
		err := s.db.QueryRow(r.Context(), `WITH visible AS (`+visibleTracks+`),matched AS (
 SELECT v.* FROM visible v WHERE metadata->>'status'='available' AND strpos(lower(coalesce(metadata->>'album','')),$4)>0
 AND coalesce(metadata->>'album_id','')<>'' AND ($7='' OR EXISTS(SELECT 1 FROM track_artists ta WHERE ta.track_id=v.id AND ta.artist_id=$7))
 ),grouped AS (SELECT metadata->>'album_id' id,min(metadata->>'album') title,
 (array_agg(metadata->'album_artists' ORDER BY id))[1] artists,count(*) track_count,
 coalesce(sum((metadata->>'duration_ms')::bigint),0) duration_ms,
 bool_or(coalesce((metadata->>'has_cover')::boolean,false)) has_cover,
 bool_or(nullif(metadata->>'release_date','') IS NOT NULL) has_date,
 min(coalesce(metadata->>'album_sort_key',metadata->>'album')) sort_key
 FROM matched GROUP BY metadata->>'album_id'),filtered AS (SELECT * FROM grouped WHERE
 ($8::boolean IS NULL OR NOT has_cover=$8) AND ($9::boolean IS NULL OR NOT has_date=$9)),
 listed AS (SELECT * FROM filtered ORDER BY sort_key COLLATE "C",id LIMIT $5 OFFSET $6)
 SELECT (SELECT count(*) FROM filtered),coalesce(jsonb_agg(jsonb_build_object('id',id,'title',title,'artists',artists,'track_count',track_count,'duration_ms',duration_ms) ORDER BY sort_key COLLATE "C",id),'[]'::jsonb) FROM listed`, append(values, normalize(args.Q), limit, args.Offset, args.ArtistID, args.MissingCover, args.MissingReleaseDate)...).Scan(&total, &items)
		if err != nil {
			return nil, err
		}
		return page(items, total, limit, args.Offset), nil
	case "search_artists":
		err := s.db.QueryRow(r.Context(), `WITH visible AS (`+visibleTracks+`),grouped AS (
 SELECT a.id,a.name,a.sort_key,count(DISTINCT v.id) track_count,count(DISTINCT nullif(v.metadata->>'album_id','')) album_count
 FROM artists a JOIN track_artists ta ON ta.artist_id=a.id JOIN visible v ON v.id=ta.track_id
 WHERE v.metadata->>'status'='available' AND strpos(a.search_text,$4)>0 GROUP BY a.id),
 listed AS (SELECT * FROM grouped ORDER BY sort_key COLLATE "C",id LIMIT $5 OFFSET $6)
 SELECT (SELECT count(*) FROM grouped),coalesce(jsonb_agg(jsonb_build_object('id',id,'name',name,'track_count',track_count,'album_count',album_count) ORDER BY sort_key COLLATE "C",id),'[]'::jsonb) FROM listed`, append(values, normalize(args.Q), limit, args.Offset)...).Scan(&total, &items)
		if err != nil {
			return nil, err
		}
		return page(items, total, limit, args.Offset), nil
	case "get_album_tracks":
		if args.AlbumID == "" {
			return nil, failure(422, "agent_invalid_input")
		}
		var album json.RawMessage
		err := s.db.QueryRow(r.Context(), `WITH visible AS (`+visibleTracks+`),matched AS (
 SELECT * FROM visible WHERE metadata->>'status'='available' AND metadata->>'album_id'=$4),
 numbered AS (SELECT *,row_number() OVER(ORDER BY coalesce((metadata->>'disc_number')::int,1),coalesce((metadata->>'track_number')::int,2147483647),sort_key COLLATE "C",id) position FROM matched)
 SELECT (SELECT count(*) FROM matched),coalesce(jsonb_agg(jsonb_build_object('id',id,'library_id',library_id,'title',metadata->>'title','artists',metadata->'artists','album_id',metadata->>'album_id','album',metadata->>'album','duration_ms',metadata->'duration_ms') ORDER BY position),'[]'::jsonb),
 (SELECT jsonb_build_object('id',$4::text,'title',min(metadata->>'album'),'track_count',count(*),
 'artists',(array_agg(metadata->'album_artists' ORDER BY id))[1],
 'label',CASE WHEN count(DISTINCT nullif(btrim(metadata->>'label'),''))=1 THEN min(nullif(btrim(metadata->>'label'),'')) ELSE '' END,
 'genres',ARRAY(SELECT DISTINCT btrim(value) FROM matched, jsonb_array_elements_text(metadata->'genres') WHERE btrim(value)<>'' ORDER BY 1),
 'tags',ARRAY(SELECT DISTINCT btrim(value) FROM matched, jsonb_array_elements_text(metadata->'tags') WHERE btrim(value)<>'' ORDER BY 1),
 'description',coalesce(min(am.description),''),'metadata_version',coalesce(min(am.version),0))
 FROM matched LEFT JOIN music_album_metadata am ON am.library_id=matched.library_id AND am.album_id=$4) FROM numbered WHERE position>$5 AND position<=$5::bigint+$6::bigint`, append(values, args.AlbumID, args.Offset, limit)...).Scan(&total, &items, &album)
		if err != nil {
			return nil, err
		}
		if total == 0 {
			return nil, failure(404, "album_not_found")
		}
		result := page(items, total, limit, args.Offset)
		result["album"] = album
		var lock json.RawMessage
		err = s.db.QueryRow(r.Context(), `WITH visible AS (`+visibleTracks+`) SELECT to_jsonb(l) FROM music_album_release_locks l JOIN visible v ON v.library_id=l.library_id AND v.metadata->>'album_id'=l.album_id WHERE l.album_id=$4 LIMIT 1`, append(values, args.AlbumID)...).Scan(&lock)
		if err != nil && !errors.Is(err, pgx.ErrNoRows) {
			return nil, err
		}
		if len(lock) > 0 {
			result["release_lock"] = lock
		} else {
			result["release_lock"] = nil
		}
		return result, nil
	default:
		return nil, failure(404, "agent_tool_not_found")
	}
}

// Count distinct tracks per value before applying the text filter or result limit.
func (s *server) agentMetadataValues(r *http.Request, u user, args agentArguments) (object, error) {
	if args.Fields == nil {
		args.Fields = []string{"genres", "tags"}
	}
	if args.Limit == 0 {
		args.Limit = 50
	}
	if len(args.Fields) == 0 || len(args.Fields) > 8 || utf8.RuneCountInString(args.Q) > 128 || args.Limit < 1 || args.Limit > 200 {
		return nil, failure(422, "agent_invalid_input")
	}
	counts := map[string]map[string]int{}
	for _, field := range args.Fields {
		switch field {
		case "genres", "tags", "composers", "lyricists", "arrangers", "vocalists", "label", "release_year":
			counts[field] = map[string]int{}
		default:
			return nil, failure(422, "agent_invalid_input")
		}
	}
	selected := args.LibraryID
	if selected == "" {
		selected = selectedLibrary(r)
	}
	var library *string
	var size int
	err := s.db.QueryRow(r.Context(), `SELECT min(id), count(*) FROM (
        SELECT l.id FROM libraries l WHERE `+allowedLibrary+` AND ($3='' OR l.id=$3) LIMIT 2
    ) visible`, u.ID, u.Profile, selected).Scan(&library, &size)
	if err != nil {
		return nil, err
	}
	if size > 1 {
		return nil, failure(422, "library_selection_required")
	}
	if size == 0 && selected != "" {
		return nil, failure(404, "library_not_found")
	}
	total := 0
	withValue := map[string]int{}
	if library != nil {
		rows, err := s.db.Query(r.Context(), `WITH visible AS (`+visibleTracks+`)
            SELECT jsonb_build_object('genres',metadata->'genres','tags',metadata->'tags',
            'composers',metadata->'composers','lyricists',metadata->'lyricists',
            'arrangers',metadata->'arrangers','vocalists',metadata->'vocalists',
            'label',metadata->'label','release_year',substring(metadata->>'release_date' FROM '^[0-9]{4}'))
            FROM visible WHERE metadata->>'status'='available'`, u.ID, u.Profile, *library)
		if err != nil {
			return nil, err
		}
		defer rows.Close()
		for rows.Next() {
			var metadata object
			if err = rows.Scan(&metadata); err != nil {
				return nil, err
			}
			total++
			for field, frequencies := range counts {
				values, _ := metadata[field].([]any)
				if field == "label" || field == "release_year" {
					values = []any{metadata[field]}
				}
				seen := map[string]bool{}
				for _, value := range values {
					text, _ := value.(string)
					text = strings.TrimSpace(text)
					if text != "" && !seen[text] {
						frequencies[text]++
						seen[text] = true
					}
				}
				if len(seen) > 0 {
					withValue[field]++
				}
			}
		}
		if err = rows.Err(); err != nil {
			return nil, err
		}
	}
	fields := object{}
	q := normalize(args.Q)
	for field, frequencies := range counts {
		values := []string{}
		for value := range frequencies {
			if q == "" || strings.Contains(normalize(value), q) {
				values = append(values, value)
			}
		}
		sort.Slice(values, func(i, j int) bool {
			a, b := values[i], values[j]
			if frequencies[a] == frequencies[b] {
				return a < b
			}
			return frequencies[a] > frequencies[b]
		})
		items := []object{}
		for _, value := range values[:min(len(values), args.Limit)] {
			items = append(items, object{"value": value, "count": frequencies[value]})
		}
		fields[field] = object{"items": items, "total_distinct": len(values), "tracks_with_value": withValue[field], "truncated": len(values) > args.Limit}
	}
	return object{"library_id": library, "tracks_total": total, "fields": fields}, nil
}
