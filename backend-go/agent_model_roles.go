package main

import (
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"strings"
	"unicode/utf8"

	"github.com/jackc/pgx/v5"
)

const agentModelRolesSchema = `
CREATE TABLE IF NOT EXISTS go_agent_model_roles (
 singleton boolean PRIMARY KEY DEFAULT true CHECK(singleton),
 chat text REFERENCES go_agent_connections ON DELETE SET NULL,
 deep text REFERENCES go_agent_connections ON DELETE SET NULL,
 vision text REFERENCES go_agent_connections ON DELETE SET NULL,
 version integer NOT NULL DEFAULT 1);
INSERT INTO go_agent_model_roles DEFAULT VALUES ON CONFLICT DO NOTHING;
ALTER TABLE go_agent_conversations ADD COLUMN IF NOT EXISTS model_role text;
`

type agentModelRoles struct {
	Chat    *string `json:"chat"`
	Deep    *string `json:"deep"`
	Vision  *string `json:"vision"`
	Version int     `json:"version"`
}

func (s *server) agentModelRoles(w http.ResponseWriter, r *http.Request, u user) error {
	if err := userOwner(u); err != nil {
		return err
	}
	var roles agentModelRoles
	ctx := r.Context()
	if r.Method == http.MethodGet {
		err := s.db.QueryRow(ctx, `WITH enabled AS (SELECT id FROM go_agent_connections WHERE enabled)
 SELECT c.id,d.id,v.id,m.version FROM go_agent_model_roles m
 LEFT JOIN enabled c ON c.id=m.chat LEFT JOIN enabled d ON d.id=m.deep LEFT JOIN enabled v ON v.id=m.vision`).Scan(&roles.Chat, &roles.Deep, &roles.Vision, &roles.Version)
		if err != nil {
			return err
		}
	} else {
		if err := readJSON(w, r, &roles); err != nil {
			return err
		}
		err := s.db.QueryRow(ctx, `UPDATE go_agent_model_roles SET chat=$1,deep=$2,vision=$3,version=version+1
 WHERE version=$4 AND NOT EXISTS (
 SELECT FROM unnest(ARRAY[$1,$2,$3]::text[]) choice(id) WHERE choice.id IS NOT NULL
 AND NOT EXISTS (SELECT FROM go_agent_connections c WHERE c.id=choice.id AND c.enabled))
 RETURNING version`, roles.Chat, roles.Deep, roles.Vision, roles.Version).Scan(&roles.Version)
		if errors.Is(err, pgx.ErrNoRows) {
			var current int
			if err := s.db.QueryRow(ctx, "SELECT version FROM go_agent_model_roles").Scan(&current); err != nil {
				return err
			}
			if current != roles.Version {
				return failure(409, "ai_model_roles_version_conflict")
			}
			return failure(422, "ai_connection_required")
		}
		if err != nil {
			return err
		}
	}
	writeJSON(w, 200, roles)
	return nil
}

func automaticModelRole(content string, reader *readerScope) string {
	if reader != nil && reader.PDF != nil && reader.PDF.Image {
		return "vision"
	}
	if utf8.RuneCountInString(content) >= 500 {
		return "deep"
	}
	text := strings.ToLower(content)
	for _, intent := range []string{
		"整理", "批量", "修订", "校对", "补全", "分析", "比较", "对比", "导览", "阅读计划", "深入", "复杂",
		"organize", "curate", "curation", "metadata", "proofread", "analy", "compare", "reading plan", "in depth",
	} {
		if strings.Contains(text, intent) {
			return "deep"
		}
	}
	return "chat"
}

// A role is a preference within the caller's live grants. Never retry a failed
// call on another provider or use a different connection to bypass a quota.
func defaultAgentConnection(ctx context.Context, db queryable, userID, role string) (*string, error) {
	var selected *string
	err := db.QueryRow(ctx, `SELECT (SELECT c.id FROM go_agent_connections c
 JOIN go_agent_access a ON a.id=$1 CROSS JOIN go_agent_model_roles m
 WHERE a.active AND a.enabled AND c.enabled AND (a.owner OR c.shared)
 AND (NOT $3 OR a.background_allowed AND c.background_allowed)
 ORDER BY c.id=CASE $2::text WHEN 'deep' THEN m.deep WHEN 'vision' THEN m.vision ELSE m.chat END DESC,
 c.created_at DESC,c.id DESC LIMIT 1)`, userID, role, ctx.Value(agentBackgroundKey{}) != nil).Scan(&selected)
	return selected, err
}

type agentModelChoice struct {
	ConnectionID json.RawMessage `json:"connection_id"`
	ModelRole    string          `json:"model_role"`
}

// Keep the selected role separate from its resolved connection. Manual and
// local conversations have no role, including conversations from older clients.
func (choice *agentModelChoice) resolve(ctx context.Context, db queryable, userID, content string, reader *readerScope) (*string, error) {
	switch choice.ModelRole {
	case "", "auto", "chat", "deep", "vision":
	default:
		return nil, failure(422, "invalid_request")
	}
	if len(choice.ConnectionID) > 0 {
		var id *string
		if err := json.Unmarshal(choice.ConnectionID, &id); err != nil || id != nil && utf8.RuneCountInString(*id) > 128 {
			return nil, failure(422, "invalid_request")
		}
		if id != nil || choice.ModelRole == "" {
			choice.ModelRole = ""
			if id == nil || *id == "" || *id == "local" {
				return nil, nil
			}
			return id, nil
		}
	}
	role := choice.ModelRole
	if role == "" || role == "auto" {
		choice.ModelRole = "auto"
		role = automaticModelRole(content, reader)
	}
	return defaultAgentConnection(ctx, db, userID, role)
}

func (s *server) questionModel(ctx context.Context, u user, choice agentModelChoice, content string, reader *readerScope) (modelConnection, error) {
	id, err := choice.resolve(ctx, s.db, u.ID, content, reader)
	if err != nil {
		return modelConnection{}, err
	}
	if id == nil {
		return modelConnection{}, failure(422, "ai_connection_required")
	}
	return s.agentConnection(ctx, u, *id)
}
