package main

import (
	"bytes"
	"encoding/json"
	"fmt"
	"math"
	"strconv"
	"strings"
)

type smartPlan struct {
	condition, order string
	args             []any
	limit            int
	definition       json.RawMessage
}

func smartYear(column string) string {
	// Validate full calendar dates as well as year and month precision.
	value := "v.metadata->>'" + column + "'"
	return `CASE WHEN jsonb_typeof(v.metadata->'` + column + `')='string'
        AND (` + value + `) ~ '^[0-9]{4}(-[0-9]{2}(-[0-9]{2})?)?$'
        AND pg_input_is_valid(rpad(` + value + `,10, '-01-01'),'date')
        THEN left(` + value + `,4)::int END`
}

func parseSmart(raw json.RawMessage) (smartPlan, error) {
	invalid := func() (smartPlan, error) { return smartPlan{}, failure(422, "invalid_smart_playlist") }
	dec := json.NewDecoder(bytes.NewReader(raw))
	dec.UseNumber()
	var def map[string]any
	if err := dec.Decode(&def); err != nil || def == nil {
		return invalid()
	}
	for key := range def {
		if key != "all" && key != "any" && key != "sort" && key != "order" && key != "limit" {
			return invalid()
		}
	}
	all, hasAll := def["all"]
	anyRule, hasAny := def["any"]
	if hasAll == hasAny {
		return invalid()
	}
	sortName := "title"
	if v, ok := def["sort"]; ok {
		var valid bool
		sortName, valid = v.(string)
		if !valid {
			return invalid()
		}
	}
	order := "asc"
	if v, ok := def["order"]; ok {
		var valid bool
		order, valid = v.(string)
		if !valid || (order != "asc" && order != "desc") {
			return invalid()
		}
	}
	limit := 200
	if v, ok := def["limit"]; ok {
		n, ok := v.(json.Number)
		if !ok {
			return invalid()
		}
		parsed, err := strconv.Atoi(string(n))
		if err != nil || parsed < 1 || parsed > 5000 {
			return invalid()
		}
		limit = parsed
	}
	textFields := map[string]string{"title": "v.metadata->>'title'", "album": "v.metadata->>'album'", "filetype": "v.metadata->>'format'", "label": "v.metadata->>'label'"}
	arrayFields := map[string]string{"artist": "artists", "albumartist": "album_artists", "tag": "tags", "genre": "genres", "lyricist": "lyricists", "composer": "composers", "arranger": "arrangers", "vocalist": "vocalists"}
	numberFields := map[string]string{"duration": "(v.metadata->>'duration_ms')::numeric/1000", "playCount": "v.play_count", "listened": "v.listened_ms::numeric/1000", "releaseYear": smartYear("release_date"), "originalYear": smartYear("original_date")}
	dateFields := map[string]string{"lastPlayed": "v.last_played_at", "dateAdded": "(v.metadata->>'added_at')::timestamptz", "dateLoved": "v.loved_at"}
	sorts := map[string]string{"title": "v.sort_key", "artist": "v.metadata->'artists'->>0", "album": "v.metadata->>'album'", "duration": numberFields["duration"], "playCount": numberFields["playCount"], "listened": numberFields["listened"], "lastPlayed": dateFields["lastPlayed"], "dateAdded": dateFields["dateAdded"], "dateLoved": dateFields["dateLoved"]}
	sortSQL, ok := sorts[sortName]
	if !ok {
		return invalid()
	}
	args := []any{}
	bind := func(v any) string { args = append(args, v); return fmt.Sprintf("$%d", 4+len(args)) }
	visited := 0
	var compile func(any, int) (string, bool)
	compile = func(node any, depth int) (string, bool) {
		visited++
		if visited > 50 || depth > 5 {
			return "", false
		}
		m, ok := node.(map[string]any)
		if !ok || len(m) != 1 {
			return "", false
		}
		var op string
		var payload any
		for op, payload = range m {
		}
		if op == "all" || op == "any" {
			list, ok := payload.([]any)
			if !ok || len(list) < 1 || len(list) > 30 {
				return "", false
			}
			parts := []string{}
			for _, item := range list {
				p, valid := compile(item, depth+1)
				if !valid {
					return "", false
				}
				parts = append(parts, p)
			}
			sep := " AND "
			if op == "any" {
				sep = " OR "
			}
			return "(" + strings.Join(parts, sep) + ")", true
		}
		fields, ok := payload.(map[string]any)
		if !ok || len(fields) != 1 {
			return "", false
		}
		var field string
		var value any
		for field, value = range fields {
		}
		if field == "loved" {
			b, ok := value.(bool)
			if !ok || (op != "is" && op != "isNot") {
				return "", false
			}
			if op == "isNot" {
				b = !b
			}
			return "(v.loved=" + bind(b) + ")", true
		}
		col, text := textFields[field]
		key, array := arrayFields[field]
		if array || text {
			if array {
				col = "credit.value"
			}
			val, ok := value.(string)
			if !ok || len([]rune(val)) > 256 {
				return "", false
			}
			switch op {
			case "is", "isNot", "contains", "notContains", "startsWith", "endsWith":
			default:
				return "", false
			}
			val = normalize(val)
			val = strings.NewReplacer("\\", "\\\\", "%", "\\%", "_", "\\_").Replace(val)
			if op == "contains" || op == "notContains" || op == "endsWith" {
				val = "%" + val
			}
			if op == "contains" || op == "notContains" || op == "startsWith" {
				val += "%"
			}
			cmp := " LIKE "
			if op == "is" || op == "isNot" {
				cmp = " = "
				val = normalize(value.(string))
			}
			expr := "lower(normalize(trim(coalesce(" + col + ",'')),NFKC))" + cmp + bind(val)
			if cmp == " LIKE " {
				expr += " ESCAPE '\\'"
			}
			if array {
				expr = "EXISTS (SELECT 1 FROM jsonb_array_elements_text(nullif(v.metadata->'" + key + "','null'::jsonb)) credit(value) WHERE " + expr + ")"
			}
			if op == "isNot" || op == "notContains" {
				expr = "NOT (" + expr + ")"
			}
			return "(" + expr + ")", true
		}
		if col, ok := numberFields[field]; ok {
			year := field == "releaseYear" || field == "originalYear"
			number := func(x any) (float64, bool) {
				n, ok := x.(json.Number)
				if !ok {
					return 0, false
				}
				if year {
					v, err := strconv.Atoi(string(n))
					return float64(v), err == nil && v >= 1 && v <= 9999
				}
				v, err := strconv.ParseFloat(string(n), 64)
				return v, err == nil && !math.IsInf(v, 0) && !math.IsNaN(v) && math.Abs(v) <= 1e12
			}
			if op == "inTheRange" {
				a, ok := value.([]any)
				if !ok || len(a) != 2 {
					return "", false
				}
				lo, lok := number(a[0])
				hi, hok := number(a[1])
				if !lok || !hok || lo > hi {
					return "", false
				}
				return "(" + col + " BETWEEN " + bind(lo) + " AND " + bind(hi) + ")", true
			}
			ops := map[string]string{"is": "=", "isNot": "<>", "gt": ">", "lt": "<"}
			cmp, ok := ops[op]
			if !ok {
				return "", false
			}
			if year && op == "isNot" {
				cmp = " IS DISTINCT FROM "
			}
			v, ok := number(value)
			if !ok {
				return "", false
			}
			return "(" + col + cmp + bind(v) + ")", true
		}
		if col, ok := dateFields[field]; ok {
			if op != "inTheLast" && op != "notInTheLast" {
				return "", false
			}
			n, ok := value.(json.Number)
			if !ok {
				return "", false
			}
			days, err := strconv.Atoi(string(n))
			if err != nil || days < 1 || days > 36500 {
				return "", false
			}
			expr := col + ">=now()-make_interval(days => " + bind(days) + ")"
			if op == "notInTheLast" {
				expr = col + " IS NULL OR NOT (" + expr + ")"
			}
			return "(" + expr + ")", true
		}
		return "", false
	}
	root := map[string]any{}
	if hasAll {
		root["all"] = all
	} else {
		root["any"] = anyRule
	}
	condition, ok := compile(root, 0)
	if !ok {
		return invalid()
	}
	canonical, err := json.Marshal(def)
	if err != nil {
		return invalid()
	}
	return smartPlan{condition: condition, order: sortSQL + " " + order + " NULLS LAST, v.id", args: args, limit: limit, definition: canonical}, nil
}

func smartSelection(plan smartPlan, u user) (string, []any) {
	args := append([]any{u.ID, u.Profile, "", plan.limit}, plan.args...)
	return `WITH visible AS (` + displayedTracks + `), selected AS (SELECT v.*,row_number() OVER (ORDER BY ` + plan.order + `) AS smart_position FROM visible v WHERE v.metadata->>'status'='available' AND ` + plan.condition + ` ORDER BY ` + plan.order + ` LIMIT $4)`, args
}
