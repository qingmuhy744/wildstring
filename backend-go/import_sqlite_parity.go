package main

import (
	"context"
	"encoding/json"
	"fmt"
	"os"
	"path/filepath"
	"strings"

	"github.com/jackc/pgx/v5"
)

// The compute and transcript tables share the Python field names. Project
// renamed OAuth columns explicitly. PostgreSQL handles ISO timestamps, arrays
// and nullable fields using the target record type.
func (imp *sqliteImporter) migrateServices(ctx context.Context, tx pgx.Tx) error {
	if err := imp.transferTables(ctx, tx, []sqliteTable{
		// Libraries may have moved since import. Use the current source's
		// library and managed path, then a unique content match within it.
		{"imported_files", "music_source_files", `SELECT s.id AS source_id,f.source_path AS path,f.source_size AS size_bytes,
			f.source_mtime AS mtime_ns,'imported' AS status,coalesce(t.id,
			 (SELECT min(id) FROM tracks WHERE library_id=s.library_id AND sha256=f.sha256 HAVING count(*)=1)) AS track_id
			FROM imported_files f JOIN library_sources s ON s.root=f.source_root
			LEFT JOIN tracks t ON t.library_id=s.library_id AND t.path=f.target_path`},
		{"book_pdf_stickies", "book_pdf_stickies", "*"},
		{"book_library_sources", "book_sources", "id,library_id,root,watch_enabled"},
		{"book_scan_skipped_files", "book_skipped_files", `SELECT f.id,f.library_id,s.id AS source_id,f.relative_path,f.book_id,f.file_size AS source_size,
			f.source_mtime_ns,f.status,f.reason,f.preview_text,f.cleaned_preview,f.updated_at
			FROM book_scan_skipped_files f JOIN book_library_sources s ON f.library_id=s.library_id AND f.source_root=s.root`},
		{"long_form_pauses", "long_form_pauses", "*"},
		{"podcast_user_catalog", "podcast_catalog_access", "SELECT user_id,podcast_id AS show_id FROM podcast_user_catalog UNION SELECT user_id,podcast_id FROM podcast_follows"},
		{"podcast_user_settings", "podcast_download_preferences", "user_id,podcast_id AS show_id,download_policy,retention_policy,version"},
		{"podcast_resource_refs", "podcast_saved_episodes", "SELECT user_id,episode_id FROM podcast_resource_refs WHERE manual"},
		{"podcast_resource_refs", "podcast_automatic_saves", "SELECT user_id,episode_id FROM podcast_resource_refs WHERE automatic"},
		{"podcast_playback_cache", "podcast_playback_cache", "user_id,episode_id"},
		{"podcast_resource_state", "podcast_resource_state", "episode_id,protected,strftime('%Y-%m-%dT%H:%M:%fZ',zero_since,'unixepoch') AS zero_since,version"},
		{"podcast_episodes", "podcast_download_history", "SELECT id AS episode_id,created_at AS completed_at FROM podcast_episodes WHERE coalesce(local_path,'')<>''"},
		{"agent_audit", "go_agent_draft_audit", "id AS source_id,user_id,draft_id,action,object_id,trace_id,created_at"},
		{"agent_search_settings", "go_agent_search_settings", "*"},
		{"agent_search_usage", "go_agent_search_usage", "*"},
		{"agent_usage", "go_agent_connection_usage", `SELECT connection_id,day,sum(calls) AS calls FROM agent_usage WHERE connection_id IN (SELECT id FROM agent_connections) GROUP BY connection_id,day`},
		{"agent_notifications", "go_agent_notifications", `SELECT n.id,n.user_id,e.kind AS event_type,e.title,e.summary,e.severity,e.draft_id,e.task_id,n.created_at,n.read_at,n.version,n.changed_seq,e.trace_id,e.counts FROM agent_notifications n JOIN agent_events e ON e.id=n.event_id`},
		{"cast_nodes", "cast_nodes", "*"},
		{"transcription_workers", "transcription_workers", `SELECT w.*,s.sample AS telemetry,s.received_at AS sampled_at,s.hardware_key,s.hardware_since
			FROM transcription_workers w LEFT JOIN worker_samples s ON s.worker_id=w.id`},
		{"worker_libraries", "worker_libraries", "*"},
		{"worker_book_libraries", "worker_book_libraries", "*"},
		{"compute_batches", "compute_batches", "*"},
		{"compute_jobs", "compute_jobs", "*"},
		{"podcast_episode_transcripts", "podcast_episode_transcripts", "*"},
		{"podcast_people", "podcast_people", "*"},
		{"podcast_people_batches", "podcast_people_batches", "*"},
		{"podcast_episode_people", "podcast_episode_people", "*"},
		{"podcast_speaker_rejections", "podcast_speaker_rejections", "*"},
		{"oauth_clients", "go_oauth_clients", `client_id AS id,client_secret_hash AS secret_hash,name,redirect_uris,token_endpoint_auth_method AS auth_method,registration_source,owner_user_id AS owner_id,created_at,last_used_at`},
		{"oauth_grants", "go_oauth_grants", `id,client_id,user_id,(SELECT group_concat(value,' ') FROM json_each(scopes)) AS scope,resource,created_at,last_used_at,revoked_at`},
		{"agent_credentials", "go_agent_credentials", "*"},
		{"oauth_refresh_tokens", "go_oauth_refresh", `token_hash,grant_id,expires_at,rotated_at AS used_at,revoked_at`},
		{"reader_fonts", "reader_fonts", "*"},
	}); err != nil {
		return err
	}
	if err := imp.linkBookSources(ctx, tx); err != nil {
		return err
	}
	var retired int
	if err := imp.sdb.QueryRowContext(ctx, `SELECT count(*) FROM agent_usage WHERE connection_id NOT IN (SELECT id FROM agent_connections)`).Scan(&retired); err != nil {
		return err
	}
	if retired > 0 {
		imp.record("services", "agent_usage", retired, 0, retired, "retired connections, preserved in SQLite backup only")
	}
	if tx == nil {
		return nil
	}
	_, err := tx.Exec(ctx, `SELECT setval('go_agent_notification_changes',greatest((SELECT last_value FROM go_agent_notification_changes),coalesce(max(changed_seq),0))) FROM go_agent_notifications`)
	if err != nil {
		return err
	}
	var allow, enabled bool
	var version, days int
	if err = imp.sdb.QueryRowContext(ctx, "SELECT allow_user_subscriptions,version FROM podcast_catalog_settings WHERE id=1").Scan(&allow, &version); err == nil {
		if _, err = tx.Exec(ctx, "UPDATE podcast_catalog_settings SET allow_user_subscriptions=$1,version=$2", allow, version); err != nil {
			return err
		}
	}
	if err = imp.sdb.QueryRowContext(ctx, "SELECT enabled,retention_days,version FROM podcast_resource_settings WHERE id=1").Scan(&enabled, &days, &version); err == nil {
		_, err = tx.Exec(ctx, "UPDATE podcast_resource_settings SET enabled=$1,retention_days=$2,version=$3", enabled, days, version)
		return err
	}
	return nil
}

type sqliteTable struct{ source, target, fields string }

func (imp *sqliteImporter) transferTables(ctx context.Context, tx pgx.Tx, tables []sqliteTable) error {
	for _, table := range tables {
		ok, err := imp.sqliteHasTable(ctx, table.source)
		if err != nil {
			return err
		}
		if !ok {
			continue
		}
		query := table.fields
		if !strings.HasPrefix(query, "SELECT ") {
			query = "SELECT " + query + " FROM " + table.source
		}
		rows, err := imp.sdb.QueryContext(ctx, query)
		if err != nil {
			return fmt.Errorf("%s: %w", table.source, err)
		}
		defer rows.Close()
		names, err := rows.Columns()
		if err != nil {
			return err
		}
		values, ptrs := make([]any, len(names)), make([]any, len(names))
		quoted := make([]string, len(names))
		for i, name := range names {
			ptrs[i] = &values[i]
			quoted[i] = pgx.Identifier{name}.Sanitize()
		}
		fields := strings.Join(quoted, ",")
		stmt := "INSERT INTO " + table.target + " (" + fields + ") SELECT " + fields + " FROM jsonb_populate_record(NULL::" + table.target + ",$1::jsonb) ON CONFLICT DO NOTHING"
		count := 0
		for rows.Next() {
			if err = rows.Scan(ptrs...); err != nil {
				return err
			}
			row := make(map[string]any, len(names))
			for i, name := range names {
				value := values[i]
				if v, ok := value.(string); ok && (strings.HasSuffix(name, "_json") || name == "scopes" || name == "redirect_uris" || name == "artists" || name == "item" || name == "settings" || name == "counts" || name == "telemetry") {
					value = json.RawMessage(v)
				}
				row[name] = value
			}
			if table.source == "agent_search_settings" {
				if ref, _ := row["secret_ref"].(string); ref != "" {
					ok, err := imp.copySecretFile(ref)
					if err != nil {
						return err
					}
					if !ok {
						return fmt.Errorf("missing search credentials file")
					}
				}
			}
			if table.source == "reader_fonts" {
				name, _ := row["filename"].(string)
				if !filepath.IsLocal(name) || filepath.Base(name) != name {
					return fmt.Errorf("invalid reader font filename")
				}
				rel := filepath.Join("reader_fonts", name)
				if _, err = imp.transferMedia(imp.resolveMediaCandidate(rel), rel); err != nil {
					return err
				}
			}
			raw, err := json.Marshal(row)
			if err != nil {
				return fmt.Errorf("%s row %d: %w", table.source, count+1, err)
			}
			if tx != nil {
				if _, err = tx.Exec(ctx, stmt, raw); err != nil {
					return fmt.Errorf("%s row %d: %w", table.source, count+1, err)
				}
			}
			count++
		}
		if err = rows.Err(); err != nil {
			return err
		}
		n := count
		if tx != nil {
			if err = tx.QueryRow(ctx, "SELECT count(*) FROM "+table.target).Scan(&n); err != nil {
				return err
			}
			if !imp.opts.force && count != n {
				return fmt.Errorf("%s: expected %d rows, got %d", table.target, count, n)
			}
		}
		imp.record("services", table.target, count, n, 0, "")
	}
	return nil
}

// Match each imported file to the same relative key that a subsequent scan
// would use. A missing source should never invalidate a readable managed copy.
func (imp *sqliteImporter) linkBookSources(ctx context.Context, tx pgx.Tx) error {
	rows, err := imp.sdb.QueryContext(ctx, `WITH files AS (
		SELECT book_id,source_path,file_size,file_index FROM book_audiobook_files
		UNION ALL SELECT book_id,source_path,file_size,-1 FROM book_ebooks)
		SELECT b.library_id,s.id,s.root,f.book_id,f.source_path,f.file_size,f.file_index FROM files f
		JOIN books b ON b.id=f.book_id JOIN book_library_sources s ON s.library_id=b.library_id
		 AND instr(f.source_path,rtrim(s.root,'/')||'/')=1`)
	if err != nil {
		return err
	}
	defer rows.Close()
	count := 0
	for rows.Next() {
		var library, source, root, book, path string
		var size, mtime int64
		var index int
		if err = rows.Scan(&library, &source, &root, &book, &path, &size, &index); err != nil {
			return err
		}
		rel, err := filepath.Rel(root, path)
		if err != nil || !filepath.IsLocal(rel) {
			return fmt.Errorf("invalid book source path")
		}
		if info, err := os.Stat(path); err == nil && info.Size() == size {
			mtime = info.ModTime().UnixNano()
		}
		count++
		if tx == nil {
			continue
		}
		if index < 0 {
			_, err = tx.Exec(ctx, `INSERT INTO book_ebook_sources(source_id,source_path,source_size,source_mtime_ns,book_id)
				VALUES($1,$2,$3,$4,$5) ON CONFLICT DO NOTHING`, source, rel, size, mtime, book)
		} else {
			group := bookScanGroup(rel, true)
			_, err = tx.Exec(ctx, `WITH mapping AS (INSERT INTO book_audio_groups(library_id,source_id,source_group,book_id)
				VALUES($1,$2,$3,$4) ON CONFLICT DO NOTHING)
				UPDATE book_audio_files SET source_key=$5,source_mtime_ns=$6 WHERE book_id=$4 AND file_index=$7`,
				library, source, group, book, rel, mtime, index)
		}
		if err != nil {
			return err
		}
	}
	if err = rows.Err(); err != nil {
		return err
	}
	imp.record("books", "book source files", count, count, 0, "")
	return nil
}
