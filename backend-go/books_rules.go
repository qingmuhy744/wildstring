package main

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"net/http"
	"path/filepath"
	"regexp"
	"sort"
	"strconv"
	"strings"
	"time"

	"github.com/jackc/pgx/v5"
)

type bookRules struct {
	SeriesAliases map[string]string `json:"series_aliases"`
	NoiseWords    []string          `json:"noise_words"`
}
type bookRulesInput struct {
	Rules   bookRules `json:"rules"`
	Apply   bool      `json:"apply_to_existing"`
	Version int       `json:"version"`
	Digest  *string   `json:"preview_digest"`
}

var bookSeriesNumber = regexp.MustCompile(`^(.+?)\s*(?:#|第)([0-9]+(?:\.[0-9]+)?)(?:卷|册|部|季)?$`)

func canonicalBookRules(raw bookRules) (bookRules, error) {
	out := bookRules{SeriesAliases: map[string]string{}, NoiseWords: []string{}}
	if len(raw.SeriesAliases) > 256 || len(raw.NoiseWords) > 64 {
		return out, failure(422, "invalid_request")
	}
	for key, value := range raw.SeriesAliases {
		key = normalize(strings.Join(strings.Fields(key), " "))
		value = strings.Join(strings.Fields(value), " ")
		if key == "" || value == "" || len([]rune(key)) > 200 || len([]rune(value)) > 200 {
			return out, failure(422, "book_rule_alias_invalid")
		}
		if _, exists := out.SeriesAliases[key]; exists {
			return out, failure(422, "book_rule_alias_invalid")
		}
		out.SeriesAliases[key] = value
	}
	for key := range out.SeriesAliases {
		seen := map[string]bool{key: true}
		value := out.SeriesAliases[key]
		for {
			next := normalize(value)
			target, ok := out.SeriesAliases[next]
			if !ok {
				break
			}
			if seen[next] {
				return out, failure(422, "book_rule_alias_cycle")
			}
			seen[next] = true
			value = target
		}
		out.SeriesAliases[key] = value
	}
	seen := map[string]bool{}
	for _, word := range raw.NoiseWords {
		word = normalize(strings.Join(strings.Fields(word), " "))
		if word == "" || len([]rune(word)) > 60 {
			return out, failure(422, "book_rule_noise_word_invalid")
		}
		if !seen[word] {
			out.NoiseWords = append(out.NoiseWords, word)
			seen[word] = true
		}
	}
	sort.Strings(out.NoiseWords)
	return out, nil
}
func ruleSeries(name string, index any, folder string, rules bookRules) (any, any) {
	if name == "" {
		candidate := filepath.Base(folder)
		if m := bookSeriesNumber.FindStringSubmatch(candidate); m != nil {
			name = strings.TrimSpace(m[1])
			n, err := strconv.ParseFloat(m[2], 64)
			if err == nil {
				index = n
			}
		}
	}
	if name == "" {
		return nil, nil
	}
	for _, word := range rules.NoiseWords {
		if normalize(name) == word {
			name = ""
			break
		}
	}
	if name == "" {
		return nil, nil
	}
	if value, ok := rules.SeriesAliases[normalize(name)]; ok {
		name = value
	}
	return name, index
}
func (s *server) getBookRules(w http.ResponseWriter, r *http.Request, u user) error {
	if u.Profile != "owner" && u.Profile != "librarian" {
		return failure(403, "permission_denied")
	}
	id := r.PathValue("library")
	if err := s.allowedBookLibrary(r, u, id); err != nil {
		return err
	}
	var rules object
	var version int
	var updated float64
	if err := s.db.QueryRow(r.Context(), `SELECT book_rules,version,rules_updated_at FROM book_libraries WHERE id=$1`, id).Scan(&rules, &version, &updated); err != nil {
		return err
	}
	writeJSON(w, 200, object{"rules": rules, "version": version, "updated_at": updated})
	return nil
}

type bookRuleDB interface {
	Query(context.Context, string, ...any) (pgx.Rows, error)
	QueryRow(context.Context, string, ...any) pgx.Row
}

func bookRulesPreview(ctx context.Context, db bookRuleDB, library string, rules bookRules, apply bool) (object, error) {
	var version int
	if err := db.QueryRow(ctx, `SELECT version FROM book_libraries WHERE id=$1`, library).Scan(&version); err != nil {
		return nil, err
	}
	rows, err := db.Query(ctx, `SELECT b.id,b.title,b.metadata_version,b.extra_metadata,COALESCE((SELECT source_group FROM book_audio_groups g WHERE g.book_id=b.id LIMIT 1),(SELECT source_path FROM book_ebook_sources e WHERE e.book_id=b.id LIMIT 1),'') FROM books b WHERE b.library_id=$1 ORDER BY b.id`, library)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	changes := []object{}
	snapshot := []object{}
	lockedCount := 0
	for rows.Next() {
		var id, title, folder string
		var version int
		var extra object
		if err = rows.Scan(&id, &title, &version, &extra, &folder); err != nil {
			return nil, err
		}
		snapshot = append(snapshot, object{"id": id, "version": version, "extra": extra, "folder": folder})
		locked := false
		if fields, ok := extra["locked_fields"].([]any); ok {
			for _, field := range fields {
				if field == "series_name" || field == "series_index" {
					locked = true
				}
			}
		}
		if overrides, ok := extra["overrides"].(map[string]any); ok {
			_, a := overrides["series_name"]
			_, b := overrides["series_index"]
			locked = locked || a || b
		}
		if locked {
			lockedCount++
			continue
		}
		name, _ := extra["series_name"].(string)
		oldIndex := extra["series_index"]
		newName, newIndex := ruleSeries(name, oldIndex, folder, rules)
		if newName != extra["series_name"] || newIndex != oldIndex {
			changes = append(changes, object{"book_id": id, "title": title, "before": object{"series_name": extra["series_name"], "series_index": oldIndex}, "after": object{"series_name": newName, "series_index": newIndex, "series_origin": "rule"}})
		}
	}
	if rows.Err() != nil {
		return nil, rows.Err()
	}
	digestBytes, err := json.Marshal([]any{library, version, rules, apply, snapshot, changes})
	if err != nil {
		return nil, err
	}
	digest := sha256.Sum256(digestBytes)
	return object{"scope": "series_only", "excludes": []string{"titles", "sidecars", "unscanned_files", "shell_ambiguity"}, "rules": rules, "valid": true, "changes": changes, "skipped": object{"locked_protected": lockedCount, "sidecar_protected": 0}, "preview_digest": hex.EncodeToString(digest[:])}, nil
}
func (s *server) previewBookRules(w http.ResponseWriter, r *http.Request, u user) error {
	if u.Profile != "owner" && u.Profile != "librarian" {
		return failure(403, "permission_denied")
	}
	id := r.PathValue("library")
	if err := s.allowedBookLibrary(r, u, id); err != nil {
		return err
	}
	var input bookRulesInput
	if err := readJSON(w, r, &input); err != nil {
		return err
	}
	rules, err := canonicalBookRules(input.Rules)
	if err != nil {
		return err
	}
	result, err := bookRulesPreview(r.Context(), s.db, id, rules, input.Apply)
	if err != nil {
		return err
	}
	writeJSON(w, 200, result)
	return nil
}
func (s *server) saveBookRules(w http.ResponseWriter, r *http.Request, u user) error {
	if u.Profile != "owner" && u.Profile != "librarian" {
		return failure(403, "permission_denied")
	}
	id := r.PathValue("library")
	if err := s.allowedBookLibrary(r, u, id); err != nil {
		return err
	}
	var input bookRulesInput
	if err := readJSON(w, r, &input); err != nil {
		return err
	}
	if input.Version < 1 {
		return failure(422, "invalid_request")
	}
	rules, err := canonicalBookRules(input.Rules)
	if err != nil {
		return err
	}
	tx, err := s.db.Begin(r.Context())
	if err != nil {
		return err
	}
	defer tx.Rollback(r.Context())
	var version int
	if err = tx.QueryRow(r.Context(), `SELECT version FROM book_libraries WHERE id=$1 FOR UPDATE`, id).Scan(&version); err != nil {
		return err
	}
	if version != input.Version {
		return failure(409, "library_version_conflict")
	}
	var preview object
	if input.Apply {
		preview, err = bookRulesPreview(r.Context(), tx, id, rules, true)
		if err != nil {
			return err
		}
		if input.Digest == nil || *input.Digest != preview["preview_digest"] {
			return failure(409, "book_rule_preview_stale")
		}
	}
	stamp := float64(time.Now().UnixMilli()) / 1000
	if _, err = tx.Exec(r.Context(), `UPDATE book_libraries SET book_rules=$2,version=version+1,rules_updated_at=$3 WHERE id=$1`, id, rules, stamp); err != nil {
		return err
	}
	applied := 0
	skipped := object{"locked_protected": 0, "sidecar_protected": 0}
	if preview != nil {
		changes := preview["changes"].([]object)
		skipped = preview["skipped"].(object)
		for _, change := range changes {
			after := change["after"].(object)
			if _, err = tx.Exec(r.Context(), `UPDATE books SET extra_metadata=extra_metadata||$2::jsonb,metadata_version=metadata_version+1 WHERE id=$1`, change["book_id"], after); err != nil {
				return err
			}
			applied++
		}
	}
	if err = tx.Commit(r.Context()); err != nil {
		return err
	}
	writeJSON(w, 200, object{"rules": rules, "version": version + 1, "updated_at": stamp, "applied_count": applied, "skipped": skipped})
	return nil
}
func applyScannedBookRules(ctx context.Context, tx pgx.Tx, library, id, folder string, increment bool) error {
	var rules bookRules
	var extra object
	if err := tx.QueryRow(ctx, `SELECT l.book_rules,b.extra_metadata FROM books b JOIN book_libraries l ON l.id=b.library_id WHERE b.id=$1 AND l.id=$2`, id, library).Scan(&rules, &extra); err != nil {
		return err
	}
	for _, field := range []string{"series_name", "series_index"} {
		if overrides, ok := extra["overrides"].(map[string]any); ok {
			if _, found := overrides[field]; found {
				return nil
			}
		}
		if locks, ok := extra["locked_fields"].([]any); ok {
			for _, locked := range locks {
				if locked == field {
					return nil
				}
			}
		}
	}
	name, _ := extra["series_name"].(string)
	series, index := ruleSeries(name, extra["series_index"], folder, rules)
	if series == nil {
		return nil
	}
	if series == extra["series_name"] && index == extra["series_index"] {
		return nil
	}
	extra["series_name"] = series
	extra["series_index"] = index
	extra["series_origin"] = "rule"
	step := 0
	if increment {
		step = 1
	}
	_, err := tx.Exec(ctx, `UPDATE books SET extra_metadata=$2,metadata_version=metadata_version+$3 WHERE id=$1`, id, extra, step)
	return err
}
