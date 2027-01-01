package main

import (
	"errors"
	"net/http"
	"strings"

	"github.com/jackc/pgx/v5"
)

const confirmedPodcastSpeaker = `a.person_id IS NOT NULL AND a.auto_score IS NULL
 AND t.status='ready' AND t.speaker_map_json->>a.speaker_id=a.name`

// Resolve the same edited segments and cluster keys as the transcript reader.
const podcastTranscriptSegments = `jsonb_array_elements(coalesce(nullif(nullif(t.polished_segments_json,'null'::jsonb),'[]'::jsonb),t.raw_segments_json)) WITH ORDINALITY`
const podcastSegmentSpeaker = `coalesce(nullif(trim(v->>'cluster_id'),''),(v->>'chunk')||':'||(v->>'speaker'),v->>'speaker')`

func (s *server) searchPodcastSpeech(w http.ResponseWriter, r *http.Request, u user) error {
	query := r.URL.Query()
	person := strings.TrimSpace(query.Get("person_id"))
	name := strings.TrimSpace(query.Get("name"))
	term := strings.TrimSpace(query.Get("q"))
	if (person == "") == (name == "") || len([]rune(name)) > 80 || len([]rune(term)) > 200 {
		return failure(422, "invalid_request")
	}
	limit, offset, err := pageValues(r, 100)
	if err != nil {
		return err
	}
	rows, err := s.db.Query(r.Context(), `SELECT jsonb_build_object(
 'person_id',a.person_id,'name',p.name,'podcast_id',e.show_id,'podcast_title',s.title,
 'episode_id',e.id,'episode_title',e.metadata->>'title','index',ordinal,
 'start',v->'start','end',v->'end','text',lines.body)
 FROM podcast_episode_people a JOIN podcast_people p ON p.id=a.person_id
 JOIN podcast_episodes e ON e.id=a.episode_id JOIN podcast_shows s ON s.id=e.show_id
 JOIN podcast_displayed_access g ON g.show_id=e.show_id AND g.user_id=$1
 JOIN podcast_episode_transcripts t ON t.episode_id=e.id
 JOIN archive_search_live lines ON lines.source_kind='podcast' AND lines.source_id=e.id
 CROSS JOIN LATERAL (SELECT lines.location AS v) speaker
 WHERE `+confirmedPodcastSpeaker+`
 AND (($2<>'' AND a.person_id=$2) OR ($2='' AND lower(p.name)=lower($3)))
 AND a.speaker_id=`+podcastSegmentSpeaker+`
 AND coalesce(nullif(v->>'speaker_override',''),a.name)=a.name
 AND ($4='' OR (lower(lines.body) LIKE lower($7) AND strpos(lower(lines.body),lower($4))>0))
 ORDER BY e.published_at DESC,e.id,ordinal LIMIT $5 OFFSET $6`, u.ID, person, name, term, limit+1, offset, catalogLikePattern(term))
	if err != nil {
		return err
	}
	items, err := collectJSON(rows)
	if err != nil {
		return err
	}
	w.Header().Set("Cache-Control", "no-store")
	writeJSON(w, 200, object{"items": items[:min(limit, len(items))], "has_more": len(items) > limit})
	return nil
}

func (s *server) getEpisodeSpeakers(w http.ResponseWriter, r *http.Request, u user) error {
	if err := requirePodcastEpisodeEditor(r.Context(), s.db, u, r.PathValue("episode_id")); err != nil {
		return err
	}
	t, err := loadEpisodeVoices(r.Context(), s.db, r.PathValue("episode_id"), u.ID, r.URL.Query().Get("cross_podcast") == "true", false)
	if err != nil {
		return err
	}
	w.Header().Set("Cache-Control", "no-store")
	writeJSON(w, 200, object{"transcript_version": t.Version, "speakers": t.Groups, "people": t.Registry.People})
	return nil
}

func (s *server) patchEpisodeSpeakers(w http.ResponseWriter, r *http.Request, u user) error {
	if err := requirePodcastEpisodeEditor(r.Context(), s.db, u, r.PathValue("episode_id")); err != nil {
		return err
	}
	var body struct {
		Version int  `json:"transcript_version"`
		Cross   bool `json:"cross_podcast"`
		Changes []struct {
			Key      string `json:"speaker_id"`
			Action   string `json:"action"`
			Name     string `json:"name"`
			Person   string `json:"person_id"`
			Remember bool   `json:"remember"`
			Target   string `json:"target_speaker_id"`
			Indices  []int  `json:"segment_indices"`
		} `json:"changes"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	if body.Version < 1 || len(body.Changes) == 0 {
		return failure(422, "invalid_speaker_edits")
	}
	ctx := r.Context()
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	t, err := loadEpisodeVoices(ctx, tx, r.PathValue("episode_id"), u.ID, body.Cross, true)
	if err != nil {
		return err
	}
	if t.Version != body.Version {
		return failure(409, "podcast_transcript_conflict")
	}
	touched := map[string]bool{}
	regrouped := false
	for _, item := range body.Changes {
		key := item.Key
		g := t.ByKey[key]
		if g == nil {
			return failure(422, "unknown_podcast_speaker")
		}
		if touched[key] || item.Action == "merge" && touched[item.Target] {
			return failure(422, "duplicate_podcast_speaker")
		}
		touched[key] = true
		name := strings.TrimSpace(item.Name)
		if item.Action == "create" || item.Action == "rename" || item.Action == "split" {
			if name == "" || len([]rune(name)) > 80 {
				return failure(422, "invalid_speaker_name")
			}
		}
		if item.Action == "bind" || item.Action == "reject" {
			var found bool
			for _, candidate := range t.Registry.People {
				if candidate["id"] == item.Person {
					name = candidate["name"].(string)
					found = true
					break
				}
			}
			if !found {
				return failure(404, "podcast_person_not_found")
			}
		}
		switch item.Action {
		case "create", "bind", "rename":
			person := ""
			if item.Action == "create" {
				person = newID("pp_")
				if _, err = tx.Exec(ctx, "INSERT INTO podcast_people(id,name) VALUES($1,$2)", person, name); err != nil {
					return err
				}
			} else if item.Action == "bind" {
				person = item.Person
			}
			if err = t.assign(ctx, tx, key, name, person, item.Remember && person != "", "", nil); err != nil {
				return err
			}
		case "reject":
			if g.Person != nil && *g.Person == item.Person {
				var previous string
				err = tx.QueryRow(ctx, `DELETE FROM podcast_episode_people WHERE episode_id=$1 AND speaker_id=$2 AND auto_score IS NOT NULL AND name=$3 RETURNING previous_name`, t.ID, key, g.Name).Scan(&previous)
				if err == nil {
					if t.Reviewed {
						return failure(409, "podcast_transcript_conflict")
					}
					t.Aliases[key] = previous
				} else if err != pgx.ErrNoRows {
					return err
				}
			}
			if _, err = tx.Exec(ctx, `INSERT INTO podcast_speaker_rejections VALUES($1,$2,$3) ON CONFLICT DO NOTHING`, t.ID, key, item.Person); err != nil {
				return err
			}
		case "merge", "split":
			target := item.Target
			if item.Action == "merge" {
				if target == key || t.ByKey[target] == nil {
					return failure(422, "invalid_podcast_speaker_merge")
				}
				touched[target] = true
				for _, seg := range g.Segments {
					t.Segments[seg["index"].(int)]["cluster_id"] = target
				}
				delete(t.Aliases, key)
				for _, q := range []string{"DELETE FROM podcast_episode_people WHERE episode_id=$1 AND speaker_id=$2", "DELETE FROM podcast_speaker_rejections WHERE episode_id=$1 AND speaker_id=$2"} {
					if _, err = tx.Exec(ctx, q, t.ID, key); err != nil {
						return err
					}
				}
			} else {
				target = newID("sp_")
				if len(item.Indices) == 0 || len(item.Indices) >= len(g.Segments) {
					return failure(422, "invalid_podcast_speaker_split")
				}
				for _, index := range item.Indices {
					if index < 0 || index >= len(t.Segments) || segmentCluster(t.Segments[index]) != key {
						return failure(422, "invalid_podcast_speaker_split")
					}
					t.Segments[index]["cluster_id"] = target
				}
				if err = t.assign(ctx, tx, target, name, "", false, "", nil); err != nil {
					return err
				}
			}
			delete(t.Clusters, key)
			delete(t.Clusters, target)
			if _, err = tx.Exec(ctx, `UPDATE podcast_episode_people SET sample_json=NULL,sample_model=NULL,batch_id=NULL,previous_name=NULL,auto_score=NULL WHERE episode_id=$1 AND speaker_id IN ($2,$3)`, t.ID, key, target); err != nil {
				return err
			}
			regrouped = true
		default:
			return failure(422, "invalid_speaker_action")
		}
	}
	if regrouped {
		if _, err = tx.Exec(ctx, `UPDATE podcast_episode_transcripts SET polished_segments_json=$2,cluster_embeddings_json=$3 WHERE episode_id=$1`, t.ID, t.Segments, t.Clusters); err != nil {
			return err
		}
	}
	if _, err = t.save(ctx, tx, true); err != nil {
		return err
	}
	if err = tx.Commit(ctx); err != nil {
		return err
	}
	if body.Cross {
		q := r.URL.Query()
		q.Set("cross_podcast", "true")
		r.URL.RawQuery = q.Encode()
	}
	return s.getEpisodeSpeakers(w, r, u)
}
func (s *server) getPodcastPerson(w http.ResponseWriter, r *http.Request, u user) error {
	var person object
	err := s.db.QueryRow(r.Context(), `WITH appearances AS (
 SELECT DISTINCT e.id AS episode_id,e.metadata->>'title' AS episode_title,e.show_id AS podcast_id,p.title AS podcast_title,e.published_at
 FROM podcast_episode_people a JOIN podcast_episodes e ON a.episode_id=e.id JOIN podcast_shows p ON p.id=e.show_id
 JOIN podcast_episode_transcripts t ON t.episode_id=e.id WHERE a.person_id=$1 AND t.speaker_map_json->>a.speaker_id=a.name
 AND EXISTS(SELECT FROM podcast_displayed_access c WHERE c.show_id=e.show_id AND c.user_id=$2))
 SELECT jsonb_build_object('id',id,'name',name,'appearances',coalesce((SELECT jsonb_agg(to_jsonb(a)-'published_at' ORDER BY published_at DESC) FROM appearances a),'[]'),
 'batches',coalesce((SELECT jsonb_agg(jsonb_build_object('id',id,'created_at',created_at,'hit_count',hit_count) ORDER BY created_at DESC)
 FROM podcast_people_batches batches WHERE person_id=$1 AND reverted_at IS NULL
 AND hit_count=(SELECT count(*) FROM podcast_episode_people a JOIN podcast_episodes e ON e.id=a.episode_id
	JOIN podcast_edit_access g ON g.show_id=e.show_id WHERE a.batch_id=batches.id AND g.user_id=$2)),'[]'))
 FROM podcast_people WHERE id=$1 AND EXISTS(SELECT FROM appearances)`, r.PathValue("person_id"), u.ID).Scan(&person)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(404, "podcast_person_not_found")
	}
	if err != nil {
		return err
	}
	w.Header().Set("Cache-Control", "no-store")
	writeJSON(w, 200, person)
	return nil
}
func (s *server) listPodcastPeople(w http.ResponseWriter, r *http.Request, u user) error {
	if err := s.podcastRole(r, u, r.PathValue("podcast_id"), false); err != nil {
		return err
	}
	var result object
	err := s.db.QueryRow(r.Context(), `WITH bindings AS (
 SELECT a.person_id,a.name,a.episode_id,coalesce(e.metadata->>'title','') AS episode_title,a.speaker_id,a.auto_score,a.sample_json IS NOT NULL AS remembered,t.review_scope
 FROM podcast_episode_people a JOIN podcast_episodes e ON e.id=a.episode_id JOIN podcast_episode_transcripts t ON t.episode_id=e.id
 WHERE e.show_id=$1 AND a.person_id IS NOT NULL AND t.speaker_map_json->>a.speaker_id=a.name),
 people AS (SELECT DISTINCT ON (person_id) person_id,name,episode_id,episode_title,speaker_id,count(*) FILTER(WHERE remembered) OVER(PARTITION BY person_id) AS samples
 FROM bindings ORDER BY person_id,remembered DESC,episode_id,speaker_id),
 counts AS (SELECT person_id,count(distinct episode_id) AS episodes FROM bindings GROUP BY person_id)
 SELECT jsonb_build_object('people',coalesce((SELECT jsonb_agg(to_jsonb(p)||jsonb_build_object('episodes',episodes) ORDER BY episodes DESC,p.name) FROM people p JOIN counts USING(person_id)),'[]'),
 'automatic',coalesce((SELECT jsonb_agg(jsonb_build_object('episode_id',episode_id,'episode_title',episode_title,'speaker_id',speaker_id,'name',name,'score',auto_score)) FROM bindings WHERE auto_score IS NOT NULL AND review_scope IN ('none','unreviewed')),'[]'))`, r.PathValue("podcast_id")).Scan(&result)
	if err != nil {
		return err
	}
	w.Header().Set("Cache-Control", "no-store")
	writeJSON(w, 200, result)
	return nil
}
