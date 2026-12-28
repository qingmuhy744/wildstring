package main

import (
	"encoding/json"
	"errors"
	"time"
)

// SQLite saved these three settings together. Seed the same defaults as the
// released server before decoding a row that only contains some of them.
type sqliteAssistantSettings struct {
	assistantPreferences
	agentNotificationSettings
	Policy *agentApplicationPolicy `json:"application_policy"`
}

func sqliteAssistantPreferences(value, profile string) (sqliteAssistantSettings, error) {
	p := sqliteAssistantSettings{
		assistantPreferences:      assistantPreferences{Retention: 30, Summary: true, Memory: true, MaxCalls: 12},
		agentNotificationSettings: agentNotificationSettings{EventTypes: []string{}, MinSeverity: "info", Timezone: "Asia/Shanghai"},
	}
	if err := json.Unmarshal([]byte(value), &p); err != nil {
		return p, err
	}
	if p.MinSeverity != "info" && p.MinSeverity != "warning" && p.MinSeverity != "error" ||
		p.QuietStart != nil && !agentClockTime.MatchString(*p.QuietStart) || p.QuietEnd != nil && !agentClockTime.MatchString(*p.QuietEnd) {
		return p, errors.New("invalid notification settings")
	}
	if _, err := time.LoadLocation(p.Timezone); err != nil {
		return p, errors.New("invalid notification timezone")
	}
	if policy := p.Policy; policy != nil {
		if policy.Mode != "manual" && policy.Mode != "automatic" {
			return p, errors.New("invalid application policy")
		}
		// A role change must not activate a stale permission. Python restricted
		// album metadata to owners even when a librarian can now edit it.
		allowed := agentAllowedApplicationKinds(user{Profile: profile})
		kinds := []string{}
		for _, kind := range policy.Kinds {
			if containsAgentScope(allowed, kind) && (kind != albumDraftKind || profile == "owner") {
				kinds = append(kinds, kind)
			}
		}
		policy.Kinds = kinds
		policy.Version = max(1, policy.Version)
	}
	return p, nil
}

// Python appends the model's analysis after the ordered per-track records.
// Split both once, before the worker resumes at the original checkpoint.
const normalizeImportedInspections = `
WITH imported AS (
    SELECT id,parameters,results FROM go_agent_tasks t
    WHERE cardinality(track_ids)=0 AND jsonb_typeof(parameters->'track_ids')='array'
      AND (parameters ? 'metadata_versions' OR parameters->'track_ids'<>'[]'::jsonb)
      AND jsonb_typeof(results)='array'
      AND NOT EXISTS(SELECT FROM go_agent_task_results r WHERE r.task_id=t.id)
), records AS (
    SELECT id,item,ord FROM imported, jsonb_array_elements(results) WITH ORDINALITY AS rows(item,ord)
), summaries AS (
    SELECT id,jsonb_agg(item ORDER BY ord) AS analyses FROM records
    WHERE item->>'analysis' IS NOT NULL GROUP BY id
), restored AS (
    INSERT INTO go_agent_task_results(task_id,position,result)
    SELECT id,ord-1,CASE WHEN item->>'error_code' IS NOT NULL AND NOT coalesce(item->'issues' ? 'inspection_failed',false)
        THEN item || jsonb_build_object('issues',coalesce(item->'issues','[]') || '["inspection_failed"]'::jsonb)
        ELSE item END
    FROM records WHERE item->>'analysis' IS NULL
)
UPDATE go_agent_tasks t SET
    track_ids=ARRAY(SELECT jsonb_array_elements_text(i.parameters->'track_ids')),
    parameters=i.parameters-'track_ids',
    counts=t.counts || jsonb_build_object('total',jsonb_array_length(i.parameters->'track_ids'),'processed',t.checkpoint),
    analyses=coalesce(s.analyses,t.analyses),
    results='[]'
FROM imported i LEFT JOIN summaries s USING(id) WHERE t.id=i.id;
`
