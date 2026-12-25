-- WildString SQLite Schema v87 (dumped from feat/pdf-ink-tools 2e5a671e Database.initialize())

CREATE TABLE IF NOT EXISTS admin_jobs (
    id TEXT PRIMARY KEY,
    library_id TEXT NOT NULL REFERENCES libraries(id),
    kind TEXT NOT NULL CHECK(kind IN ('import', 'scan')),
    full INTEGER NOT NULL,
    status TEXT NOT NULL,
    created_at TEXT NOT NULL,
    started_at TEXT,
    finished_at TEXT,
    import_id TEXT,
    scan_id TEXT,
    result TEXT,
    error TEXT
, automatic INTEGER NOT NULL DEFAULT 0, scope_path TEXT NOT NULL DEFAULT '.', created_by TEXT NOT NULL DEFAULT 'admin', source_id TEXT NOT NULL DEFAULT 'import');

CREATE TABLE IF NOT EXISTS agent_audit (
 id TEXT PRIMARY KEY, user_id TEXT NOT NULL, draft_id TEXT NOT NULL, action TEXT NOT NULL,
 object_id TEXT NOT NULL, trace_id TEXT NOT NULL, created_at TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS agent_connections (
 id TEXT PRIMARY KEY, user_id TEXT NOT NULL REFERENCES users(id), name TEXT NOT NULL,
 scope TEXT NOT NULL, base_url TEXT NOT NULL, model TEXT NOT NULL, timeout INTEGER NOT NULL,
 secret_ref TEXT, shared INTEGER NOT NULL DEFAULT 0, background_allowed INTEGER NOT NULL DEFAULT 0,
 daily_call_budget INTEGER NOT NULL, enabled INTEGER NOT NULL DEFAULT 1,
 version INTEGER NOT NULL DEFAULT 1, capabilities TEXT NOT NULL DEFAULT '{}', created_at TEXT NOT NULL
, options TEXT NOT NULL DEFAULT '{}');

CREATE TABLE IF NOT EXISTS agent_contexts (
 conversation_id TEXT PRIMARY KEY REFERENCES agent_conversations(id) ON DELETE CASCADE,
 through_id TEXT NOT NULL, summary TEXT NOT NULL, updated_at TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS agent_conversations (
 id TEXT PRIMARY KEY, user_id TEXT NOT NULL REFERENCES users(id), title TEXT NOT NULL,
 connection_id TEXT, created_at TEXT NOT NULL, updated_at TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS agent_credentials (
 id TEXT PRIMARY KEY, user_id TEXT NOT NULL REFERENCES users(id), name TEXT NOT NULL,
 token_hash TEXT NOT NULL UNIQUE, scopes TEXT NOT NULL, created_at TEXT NOT NULL,
 expires_at TEXT NOT NULL, revoked_at TEXT, version INTEGER NOT NULL DEFAULT 1
, oauth_grant_id TEXT REFERENCES oauth_grants(id) ON DELETE CASCADE);

CREATE TABLE IF NOT EXISTS agent_deliveries (
 id TEXT PRIMARY KEY, event_id TEXT NOT NULL REFERENCES agent_events(id),
 target_id TEXT NOT NULL REFERENCES agent_telegram_targets(id), target_version INTEGER NOT NULL,
 status TEXT NOT NULL DEFAULT 'queued', attempt INTEGER NOT NULL DEFAULT 0,
 next_attempt_at TEXT NOT NULL, lease_until TEXT, error_code TEXT, message_id TEXT,
 trace_id TEXT NOT NULL, UNIQUE(event_id,target_id)
);

CREATE TABLE IF NOT EXISTS "agent_drafts" (
                    id TEXT PRIMARY KEY,
                    user_id TEXT NOT NULL REFERENCES users(id),
                    library_id TEXT,
                    kind TEXT NOT NULL,
                    title TEXT NOT NULL,
                    payload TEXT NOT NULL,
                    evidence TEXT NOT NULL,
                    before_values TEXT NOT NULL,
                    status TEXT NOT NULL DEFAULT 'pending',
                    version INTEGER NOT NULL DEFAULT 1,
                    approved_version INTEGER,
                    approved_by TEXT,
                    created_at TEXT NOT NULL,
                    updated_at TEXT NOT NULL,
                    result TEXT,
                    idempotency_key TEXT,
                    trace_id TEXT NOT NULL
                , revert_values TEXT, reverted_at TEXT, creation_key TEXT, creation_fingerprint TEXT);

CREATE TABLE IF NOT EXISTS agent_events (
 id TEXT PRIMARY KEY, user_id TEXT NOT NULL REFERENCES users(id), kind TEXT NOT NULL,
 dedupe_key TEXT NOT NULL UNIQUE, title TEXT NOT NULL, summary TEXT NOT NULL,
    severity TEXT NOT NULL, task_id TEXT, draft_id TEXT, trace_id TEXT NOT NULL,
    counts TEXT NOT NULL, actions TEXT NOT NULL DEFAULT '[]', created_at TEXT NOT NULL,
    schema_version INTEGER NOT NULL DEFAULT 1
);

CREATE TABLE IF NOT EXISTS agent_inbox_state (
 user_id TEXT PRIMARY KEY REFERENCES users(id), expired_through INTEGER NOT NULL DEFAULT 0
);

CREATE TABLE IF NOT EXISTS agent_memories (
 id TEXT PRIMARY KEY, user_id TEXT NOT NULL REFERENCES users(id), content TEXT NOT NULL,
 version INTEGER NOT NULL DEFAULT 1, created_at TEXT NOT NULL, updated_at TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS agent_message_sources (
 message_id TEXT PRIMARY KEY REFERENCES agent_messages(id) ON DELETE CASCADE,
 sources TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS agent_messages (
 id TEXT PRIMARY KEY, conversation_id TEXT NOT NULL REFERENCES agent_conversations(id) ON DELETE CASCADE,
 role TEXT NOT NULL, content TEXT NOT NULL, created_at TEXT NOT NULL, run_id TEXT
);

CREATE TABLE IF NOT EXISTS agent_notification_changes (
 seq INTEGER PRIMARY KEY AUTOINCREMENT, notification_id TEXT NOT NULL, user_id TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS agent_notifications (
 id TEXT PRIMARY KEY, event_id TEXT NOT NULL UNIQUE REFERENCES agent_events(id),
 user_id TEXT NOT NULL REFERENCES users(id), read_at TEXT, version INTEGER NOT NULL DEFAULT 1,
 created_at TEXT NOT NULL, changed_seq INTEGER NOT NULL DEFAULT 0
);

CREATE TABLE IF NOT EXISTS agent_policy (
 id INTEGER PRIMARY KEY CHECK(id=1), allowed_hosts TEXT NOT NULL DEFAULT '[]',
 allow_private INTEGER NOT NULL DEFAULT 0
);

CREATE TABLE IF NOT EXISTS agent_preferences (
 user_id TEXT PRIMARY KEY REFERENCES users(id), value TEXT NOT NULL DEFAULT '{}'
);

CREATE TABLE IF NOT EXISTS agent_runs (
 id TEXT PRIMARY KEY, conversation_id TEXT NOT NULL REFERENCES agent_conversations(id) ON DELETE CASCADE,
 status TEXT NOT NULL, connection_id TEXT, connection_version INTEGER, error_code TEXT,
 tool_calls INTEGER NOT NULL DEFAULT 0, draft_ids TEXT NOT NULL DEFAULT '[]', trace_id TEXT NOT NULL,
 created_at TEXT NOT NULL, updated_at TEXT NOT NULL, lease_until TEXT,
 steps TEXT NOT NULL DEFAULT '[]'
);

CREATE TABLE IF NOT EXISTS agent_schedules (
 id TEXT PRIMARY KEY, user_id TEXT NOT NULL REFERENCES users(id), name TEXT NOT NULL,
 enabled INTEGER NOT NULL DEFAULT 0, interval_hours INTEGER NOT NULL,
 timezone TEXT NOT NULL, parameters TEXT NOT NULL, next_run_at TEXT NOT NULL,
 version INTEGER NOT NULL DEFAULT 1, created_at TEXT NOT NULL
, library_id TEXT REFERENCES libraries(id));

CREATE TABLE IF NOT EXISTS agent_search_cache (
 cache_key TEXT PRIMARY KEY, user_id TEXT NOT NULL REFERENCES users(id),
 payload TEXT NOT NULL, expires_at REAL NOT NULL
);

CREATE TABLE IF NOT EXISTS agent_search_settings (
 user_id TEXT PRIMARY KEY REFERENCES users(id), provider TEXT NOT NULL,
 secret_ref TEXT, enabled INTEGER NOT NULL DEFAULT 0, daily_budget INTEGER NOT NULL DEFAULT 100,
 version INTEGER NOT NULL DEFAULT 1
);

CREATE TABLE IF NOT EXISTS agent_search_usage (
 user_id TEXT NOT NULL REFERENCES users(id), day TEXT NOT NULL, requests INTEGER NOT NULL DEFAULT 0,
 PRIMARY KEY(user_id,day)
);

CREATE TABLE IF NOT EXISTS agent_tasks (
 id TEXT PRIMARY KEY, user_id TEXT NOT NULL REFERENCES users(id), auth_version INTEGER NOT NULL,
 credential_id TEXT, status TEXT NOT NULL DEFAULT 'queued', stage TEXT NOT NULL DEFAULT 'queued',
 parameters TEXT NOT NULL, checkpoint INTEGER NOT NULL DEFAULT 0, counts TEXT NOT NULL DEFAULT '{}',
 results TEXT NOT NULL DEFAULT '[]', attempts INTEGER NOT NULL DEFAULT 0, cancel_requested INTEGER NOT NULL DEFAULT 0,
 lease_until TEXT, lease_token TEXT, heartbeat_at TEXT, error_code TEXT, version INTEGER NOT NULL DEFAULT 1,
 created_at TEXT NOT NULL, updated_at TEXT NOT NULL, trace_id TEXT NOT NULL,
 schedule_key TEXT UNIQUE, connection_version INTEGER
, library_id TEXT REFERENCES libraries(id));

CREATE TABLE IF NOT EXISTS agent_telegram_targets (
 id TEXT PRIMARY KEY, user_id TEXT NOT NULL REFERENCES users(id), name TEXT NOT NULL,
 chat_id TEXT NOT NULL, topic_id INTEGER, secret_ref TEXT NOT NULL, proxy_mode TEXT NOT NULL,
 enabled INTEGER NOT NULL DEFAULT 0, verified INTEGER NOT NULL DEFAULT 0,
 challenge_hash TEXT, challenge_expires_at TEXT, challenge_attempts INTEGER NOT NULL DEFAULT 0,
 version INTEGER NOT NULL DEFAULT 1, created_at TEXT NOT NULL, deleted_at TEXT
);

CREATE TABLE IF NOT EXISTS agent_usage (
 connection_id TEXT NOT NULL, user_id TEXT NOT NULL, day TEXT NOT NULL, calls INTEGER NOT NULL DEFAULT 0,
 tokens INTEGER NOT NULL DEFAULT 0, unknown_calls INTEGER NOT NULL DEFAULT 0,
 PRIMARY KEY(connection_id,user_id,day)
);

CREATE TABLE IF NOT EXISTS agent_web_sources (
 id TEXT PRIMARY KEY, user_id TEXT NOT NULL REFERENCES users(id), run_id TEXT REFERENCES agent_runs(id) ON DELETE CASCADE,
 title TEXT NOT NULL, url TEXT NOT NULL, summary TEXT NOT NULL,
 published_at TEXT, retrieved_at TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS album_metadata (
                        library_id TEXT NOT NULL REFERENCES libraries(id),
                        album_id TEXT NOT NULL,
                        description TEXT NOT NULL DEFAULT '',
                        version INTEGER NOT NULL DEFAULT 1,
                        updated_at TEXT NOT NULL,
                        PRIMARY KEY (library_id, album_id)
                    );

CREATE TABLE IF NOT EXISTS album_release_locks (
    album_id TEXT PRIMARY KEY,
    library_id TEXT NOT NULL REFERENCES libraries(id),
    provider TEXT NOT NULL,
    release_id TEXT NOT NULL,
    source_url TEXT NOT NULL DEFAULT '',
    snapshot TEXT NOT NULL DEFAULT '{}',
    version INTEGER NOT NULL DEFAULT 1,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS artwork_choices (
    track_id TEXT PRIMARY KEY REFERENCES tracks(id) ON DELETE CASCADE,
    filename TEXT, source_url TEXT, mode TEXT NOT NULL DEFAULT 'auto',
    version INTEGER NOT NULL DEFAULT 1
);

CREATE TABLE IF NOT EXISTS audio_identities (sha256 TEXT PRIMARY KEY, pcm_sha256 TEXT NOT NULL);

CREATE TABLE IF NOT EXISTS book_annotations (
    id TEXT PRIMARY KEY,
    user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    book_id TEXT NOT NULL REFERENCES books(id) ON DELETE CASCADE,
    spine_index INTEGER NOT NULL,
    start_block_index INTEGER NOT NULL,
    start_char_offset INTEGER NOT NULL,
    end_block_index INTEGER NOT NULL,
    end_char_offset INTEGER NOT NULL,
    selected_text TEXT NOT NULL,
    note TEXT,
    color TEXT NOT NULL CHECK(color IN ('amber','terracotta','sage','stone') OR
        color GLOB '#[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]'),
    created_at REAL NOT NULL,
    updated_at REAL NOT NULL
);

CREATE TABLE IF NOT EXISTS book_audiobook_chapters (
        book_id TEXT NOT NULL,
        chapter_index INTEGER NOT NULL,
        file_index INTEGER NOT NULL,
        title TEXT NOT NULL,
        start_file_ms INTEGER NOT NULL,
        end_file_ms INTEGER NOT NULL,
        start_book_ms INTEGER NOT NULL,
        duration_ms INTEGER NOT NULL, section_title TEXT, hidden INTEGER NOT NULL
               DEFAULT 0 CHECK(hidden IN (0,1)),
        PRIMARY KEY(book_id,chapter_index),
        FOREIGN KEY(book_id,file_index) REFERENCES book_audiobook_files(book_id,file_index)
            ON DELETE CASCADE
    );

CREATE TABLE IF NOT EXISTS book_audiobook_files (
        book_id TEXT NOT NULL REFERENCES book_audiobooks(book_id) ON DELETE CASCADE,
        file_index INTEGER NOT NULL,
        managed_path TEXT NOT NULL,
        source_path TEXT,
        link_mode TEXT NOT NULL DEFAULT 'copy' CHECK(link_mode IN ('copy','hardlink','managed_only')),
        relative_name TEXT NOT NULL,
        duration_ms INTEGER NOT NULL,
        codec TEXT,
        bitrate INTEGER,
        sample_rate INTEGER,
        channels INTEGER,
        file_size INTEGER NOT NULL,
        sha256 TEXT NOT NULL,
        start_book_ms INTEGER NOT NULL,
        PRIMARY KEY(book_id,file_index)
    );

CREATE TABLE IF NOT EXISTS book_audiobooks (
        id TEXT PRIMARY KEY,
        book_id TEXT NOT NULL UNIQUE REFERENCES books(id) ON DELETE CASCADE,
        is_multi_file INTEGER NOT NULL CHECK(is_multi_file IN (0,1)),
        total_duration_ms INTEGER NOT NULL,
        chapter_count INTEGER NOT NULL,
        total_bytes INTEGER NOT NULL,
        codec_summary TEXT,
        created_at REAL NOT NULL
    );

CREATE TABLE IF NOT EXISTS book_bookmarks (
        id TEXT PRIMARY KEY,
        user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
        book_id TEXT NOT NULL REFERENCES books(id) ON DELETE CASCADE,
        kind TEXT NOT NULL CHECK(kind IN ('ebook','audio')),
        spine_index INTEGER,
        block_index INTEGER,
        char_offset INTEGER,
        chapter_index INTEGER,
        position_ms INTEGER,
        excerpt TEXT,
        note TEXT,
        created_at REAL NOT NULL,
        updated_at REAL NOT NULL
    );

CREATE TABLE IF NOT EXISTS book_ebook_chapters (
        book_id TEXT NOT NULL REFERENCES book_ebooks(book_id) ON DELETE CASCADE,
        spine_index INTEGER NOT NULL,
        href TEXT,
        title TEXT NOT NULL,
        level INTEGER NOT NULL,
        block_count INTEGER NOT NULL,
        char_count INTEGER NOT NULL,
        start_global_char INTEGER NOT NULL,
        PRIMARY KEY(book_id,spine_index)
    );

CREATE TABLE IF NOT EXISTS book_ebooks (
        id TEXT PRIMARY KEY,
        book_id TEXT NOT NULL UNIQUE REFERENCES books(id) ON DELETE CASCADE,
        format TEXT NOT NULL CHECK(format IN ('epub','txt','pdf')),
        managed_path TEXT NOT NULL,
        source_path TEXT,
        link_mode TEXT NOT NULL DEFAULT 'copy' CHECK(link_mode IN ('copy','hardlink','managed_only')),
        file_size INTEGER NOT NULL,
        sha256 TEXT NOT NULL,
        encoding TEXT,
        spine_count INTEGER NOT NULL DEFAULT 0,
        total_chars INTEGER NOT NULL DEFAULT 0,
        cache_key TEXT,
        parsed_at REAL
    );

CREATE TABLE IF NOT EXISTS book_libraries (
        id TEXT PRIMARY KEY,
        name TEXT NOT NULL,
        managed_root TEXT NOT NULL UNIQUE,
        storage_mode TEXT NOT NULL DEFAULT 'copy' CHECK(storage_mode IN ('copy','hardlink')),
        default_access TEXT NOT NULL DEFAULT 'restricted' CHECK(default_access IN ('all','restricted')),
        book_rules_json TEXT NOT NULL DEFAULT '{}',
        auto_pair INTEGER NOT NULL DEFAULT 1 CHECK(auto_pair IN (0,1)),
        version INTEGER NOT NULL DEFAULT 1,
        created_at REAL NOT NULL,
        updated_at REAL NOT NULL
    , storage_backend TEXT NOT NULL DEFAULT 'local' CHECK(storage_backend IN ('local','gdrive')), external_metadata_mode TEXT NOT NULL
               DEFAULT 'sanitized' CHECK(external_metadata_mode IN ('off','sanitized')), ignore_patterns_json TEXT NOT NULL DEFAULT '[]');

CREATE TABLE IF NOT EXISTS book_library_access (
        library_id TEXT NOT NULL REFERENCES book_libraries(id) ON DELETE CASCADE,
        user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
        granted_by TEXT REFERENCES users(id) ON DELETE SET NULL,
        created_at REAL NOT NULL,
        PRIMARY KEY(library_id,user_id)
    );

CREATE TABLE IF NOT EXISTS book_library_migrations (
        id TEXT PRIMARY KEY,
        library_id TEXT NOT NULL REFERENCES book_libraries(id),
        source_root TEXT NOT NULL,
        target_root TEXT NOT NULL,
        library_version INTEGER NOT NULL,
        created_by TEXT NOT NULL,
        target_storage_mode TEXT CHECK(target_storage_mode IN ('copy','hardlink')),
        status TEXT NOT NULL DEFAULT 'queued' CHECK(status IN ('queued','running','failed','completed')),
        copied_files INTEGER NOT NULL DEFAULT 0,
        total_files INTEGER NOT NULL DEFAULT 0,
        copied_bytes INTEGER NOT NULL DEFAULT 0,
        total_bytes INTEGER NOT NULL DEFAULT 0,
        relinked_files INTEGER NOT NULL DEFAULT 0,
        reclaimed_bytes INTEGER NOT NULL DEFAULT 0,
        kept_standalone_files INTEGER NOT NULL DEFAULT 0,
        sidecars_written INTEGER NOT NULL DEFAULT 0,
        error TEXT,
        created_at REAL NOT NULL,
        updated_at REAL NOT NULL
    );

CREATE TABLE IF NOT EXISTS book_library_sources (
        library_id TEXT NOT NULL REFERENCES book_libraries(id) ON DELETE CASCADE,
        id TEXT NOT NULL,
        root TEXT NOT NULL,
        watch_enabled INTEGER NOT NULL DEFAULT 1 CHECK(watch_enabled IN (0,1)),
        PRIMARY KEY(library_id,id),
        UNIQUE(library_id,root)
    );

CREATE TABLE IF NOT EXISTS book_listening_history (
    user_id TEXT NOT NULL, book_id TEXT NOT NULL,
    sha256 TEXT NOT NULL, relative_name TEXT NOT NULL,
    start_file_ms INTEGER NOT NULL, end_file_ms INTEGER NOT NULL,
    position_ms INTEGER NOT NULL, completed INTEGER NOT NULL, legacy INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY(user_id,book_id,sha256,relative_name,start_file_ms,end_file_ms),
    FOREIGN KEY(user_id,book_id) REFERENCES book_listening_progress(user_id,book_id)
        ON UPDATE CASCADE ON DELETE CASCADE
);

CREATE TABLE IF NOT EXISTS book_listening_progress (
        user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
        book_id TEXT NOT NULL REFERENCES books(id) ON DELETE CASCADE,
        chapter_index INTEGER NOT NULL,
        chapter_position_ms INTEGER NOT NULL,
        book_position_ms INTEGER NOT NULL,
        playback_rate REAL NOT NULL DEFAULT 1,
        completed INTEGER NOT NULL DEFAULT 0 CHECK(completed IN (0,1)),
        version INTEGER NOT NULL DEFAULT 0,
        session_id TEXT NOT NULL DEFAULT '',
        device_id TEXT NOT NULL DEFAULT '',
        sequence INTEGER NOT NULL DEFAULT 0,
        updated_at REAL NOT NULL,
        PRIMARY KEY(user_id,book_id)
    );

CREATE TABLE IF NOT EXISTS book_metadata_settings (
        id INTEGER PRIMARY KEY CHECK(id=1),
        itunes INTEGER NOT NULL DEFAULT 1 CHECK(itunes IN (0,1)),
        openlibrary INTEGER NOT NULL DEFAULT 1 CHECK(openlibrary IN (0,1)),
        google_books INTEGER NOT NULL DEFAULT 0 CHECK(google_books IN (0,1))
    );

CREATE TABLE IF NOT EXISTS book_pdf_ink (
            book_id TEXT NOT NULL REFERENCES book_ebooks(book_id) ON DELETE CASCADE ON UPDATE CASCADE,
            user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
            sha256 TEXT NOT NULL, page INTEGER NOT NULL,
            strokes_json TEXT NOT NULL, version INTEGER NOT NULL, format TEXT NOT NULL DEFAULT 'google_ink_v1',
            PRIMARY KEY(book_id,user_id,sha256,page)
        );

CREATE TABLE IF NOT EXISTS book_pdf_ink_notes (
        book_id TEXT NOT NULL REFERENCES book_ebooks(book_id) ON DELETE CASCADE ON UPDATE CASCADE,
        user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
        sha256 TEXT NOT NULL,
        page INTEGER NOT NULL,
        language TEXT NOT NULL DEFAULT 'zh-Hans',
        ink_version INTEGER NOT NULL,
        recognized_text TEXT NOT NULL DEFAULT '',
        manual_text TEXT,
        bboxes_json TEXT,
        updated_at REAL NOT NULL,
        PRIMARY KEY(book_id,user_id,sha256,page)
    );

CREATE TABLE IF NOT EXISTS book_reading_history (
    user_id TEXT NOT NULL, book_id TEXT NOT NULL, spine_index INTEGER NOT NULL,
    cache_key TEXT NOT NULL, block_index INTEGER NOT NULL, char_offset INTEGER NOT NULL,
    fraction REAL NOT NULL, completed INTEGER NOT NULL, legacy INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY(user_id,book_id,spine_index),
    FOREIGN KEY(user_id,book_id) REFERENCES book_reading_progress(user_id,book_id)
        ON UPDATE CASCADE ON DELETE CASCADE
);

CREATE TABLE IF NOT EXISTS book_reading_progress (
        user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
        book_id TEXT NOT NULL REFERENCES books(id) ON DELETE CASCADE,
        spine_index INTEGER NOT NULL,
        block_index INTEGER NOT NULL,
        char_offset INTEGER NOT NULL,
        chapter_title TEXT,
        overall_ratio REAL NOT NULL DEFAULT 0,
        reading_mode TEXT NOT NULL DEFAULT 'scroll' CHECK(reading_mode IN ('scroll','paginated')),
        completed INTEGER NOT NULL DEFAULT 0 CHECK(completed IN (0,1)),
        version INTEGER NOT NULL DEFAULT 0,
        session_id TEXT NOT NULL DEFAULT '',
        device_id TEXT NOT NULL DEFAULT '',
        sequence INTEGER NOT NULL DEFAULT 0,
        updated_at REAL NOT NULL,
        PRIMARY KEY(user_id,book_id)
    );

CREATE TABLE IF NOT EXISTS book_scan_jobs (
        id TEXT PRIMARY KEY,
        library_id TEXT NOT NULL REFERENCES book_libraries(id) ON DELETE CASCADE,
        status TEXT NOT NULL DEFAULT 'queued',
        scanned_files INTEGER NOT NULL DEFAULT 0,
        added_books INTEGER NOT NULL DEFAULT 0,
        updated_books INTEGER NOT NULL DEFAULT 0,
        paired_books INTEGER NOT NULL DEFAULT 0,
        sidecars_applied INTEGER NOT NULL DEFAULT 0,
        error_message TEXT,
        started_at REAL,
        finished_at REAL
    );

CREATE TABLE IF NOT EXISTS book_scan_skipped_files (
            id TEXT PRIMARY KEY,
            library_id TEXT NOT NULL REFERENCES book_libraries(id) ON DELETE CASCADE,
            book_id TEXT REFERENCES books(id) ON DELETE SET NULL,
            source_root TEXT NOT NULL,
            source_path TEXT NOT NULL,
            relative_path TEXT NOT NULL,
            file_size INTEGER NOT NULL,
            source_mtime_ns INTEGER NOT NULL,
            reason TEXT NOT NULL,
            status TEXT NOT NULL CHECK(status IN ('pending','absorbed_description','imported_ebook','ignored')),
            preview_text TEXT NOT NULL,
            cleaned_preview TEXT NOT NULL,
            updated_at REAL NOT NULL,
            UNIQUE(library_id,source_path)
        );

CREATE TABLE IF NOT EXISTS books (
        id TEXT PRIMARY KEY,
        library_id TEXT NOT NULL REFERENCES book_libraries(id) ON DELETE CASCADE,
        managed_dir TEXT NOT NULL,
        title TEXT NOT NULL,
        sort_title TEXT NOT NULL,
        subtitle TEXT,
        authors_json TEXT NOT NULL DEFAULT '[]',
        narrators_json TEXT NOT NULL DEFAULT '[]',
        series_origin TEXT NOT NULL DEFAULT 'scan' CHECK(series_origin IN ('scan','sidecar','rule','manual')),
        series_name TEXT,
        series_index REAL,
        publisher TEXT,
        published_year INTEGER,
        language TEXT,
        isbn10 TEXT,
        isbn13 TEXT,
        description TEXT,
        tags_json TEXT NOT NULL DEFAULT '[]',
        cover_path TEXT,
        cover_hash TEXT,
        has_ebook INTEGER NOT NULL DEFAULT 0 CHECK(has_ebook IN (0,1)),
        has_audiobook INTEGER NOT NULL DEFAULT 0 CHECK(has_audiobook IN (0,1)),
        pair_key TEXT,
        overrides_json TEXT NOT NULL DEFAULT '{}',
        locked_fields_json TEXT NOT NULL DEFAULT '[]',
        metadata_version INTEGER NOT NULL DEFAULT 1,
        created_at REAL NOT NULL,
        updated_at REAL NOT NULL,
        UNIQUE(library_id,managed_dir)
    );

CREATE TABLE IF NOT EXISTS cast_nodes (
    id TEXT PRIMARY KEY,
    owner_user_id TEXT NOT NULL,
    name TEXT NOT NULL,
    token_prefix TEXT NOT NULL,
    token_hash TEXT NOT NULL UNIQUE,
    lan_ip TEXT NOT NULL DEFAULT '',
    version TEXT NOT NULL DEFAULT '',
    protocols_json TEXT NOT NULL DEFAULT '[]',
    capabilities_json TEXT NOT NULL DEFAULT '[]',
    created_at TEXT NOT NULL,
    last_seen_at TEXT,
    revoked_at TEXT
);

CREATE TABLE IF NOT EXISTS compute_batches (
    id TEXT PRIMARY KEY,
    podcast_id TEXT NOT NULL REFERENCES podcasts(id) ON DELETE CASCADE,
    created_by TEXT REFERENCES users(id) ON DELETE SET NULL,
    paused INTEGER NOT NULL DEFAULT 0,
    skipped INTEGER NOT NULL DEFAULT 0,
    created_at TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS "compute_jobs" (
    id TEXT PRIMARY KEY,
    episode_id TEXT REFERENCES podcast_episodes(id) ON DELETE CASCADE,
    requested_by_user_id TEXT REFERENCES users(id) ON DELETE SET NULL,
    job_type TEXT NOT NULL DEFAULT 'transcribe',
    status TEXT NOT NULL DEFAULT 'queued',
    worker_id TEXT REFERENCES transcription_workers(id) ON DELETE SET NULL,
    worker_name TEXT,
    stage TEXT NOT NULL DEFAULT 'queued',
    progress_chunk INTEGER NOT NULL DEFAULT 0,
    total_chunks INTEGER NOT NULL DEFAULT 0,
    elapsed_sec REAL NOT NULL DEFAULT 0,
    lease_expires_at TEXT,
    audio_fetch_mode TEXT NOT NULL DEFAULT 'source_first',
    extract_voiceprints INTEGER NOT NULL DEFAULT 1,
    hotwords_json TEXT NOT NULL DEFAULT '[]',
    prompt TEXT,
    language TEXT,
    extra_options_json TEXT NOT NULL DEFAULT '{}',
    error_code TEXT,
    error_detail TEXT,
    retryable INTEGER NOT NULL DEFAULT 1,
    attempt_count INTEGER NOT NULL DEFAULT 0,
    complete_idempotency_key TEXT,
    fail_idempotency_key TEXT,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL,
    started_at TEXT,
    completed_at TEXT,
    track_id TEXT REFERENCES tracks(id) ON DELETE CASCADE,
    batch_id TEXT REFERENCES compute_batches(id) ON DELETE CASCADE,
    mode TEXT NOT NULL DEFAULT 'after_episode',
    target_worker TEXT REFERENCES transcription_workers(id) ON DELETE SET NULL,
    switch_chunk INTEGER,
    prefetched INTEGER NOT NULL DEFAULT 0,
    chunk_finished_at TEXT,
    version INTEGER NOT NULL DEFAULT 1,
    result_json TEXT,
    metrics_json TEXT,
    retry_at TEXT,

            book_id TEXT,
            chapter_index INTEGER,
            FOREIGN KEY(book_id,chapter_index) REFERENCES book_audiobook_chapters(book_id,chapter_index) ON DELETE CASCADE,
            CHECK ((episode_id IS NOT NULL AND book_id IS NULL AND chapter_index IS NULL AND track_id IS NULL AND job_type IN ('transcribe','voiceprint_only'))
                OR (track_id IS NOT NULL AND episode_id IS NULL AND book_id IS NULL AND chapter_index IS NULL AND job_type='lyrics_align')
                OR (book_id IS NOT NULL AND chapter_index IS NOT NULL AND track_id IS NULL AND episode_id IS NULL AND job_type='transcribe'))
            );

CREATE TABLE IF NOT EXISTS edit_history (
                        id TEXT PRIMARY KEY,
                        library_id TEXT NOT NULL,
                        object_kind TEXT NOT NULL CHECK(object_kind IN ('track_metadata','track_lyrics','album_metadata','cover')),
                        object_id TEXT NOT NULL,
                        user_id TEXT NOT NULL,
                        source TEXT NOT NULL,
                        source_ref TEXT,
                        before_version INTEGER,
                        after_version INTEGER,
                        before_snapshot TEXT NOT NULL,
                        after_snapshot TEXT NOT NULL,
                        summary TEXT NOT NULL DEFAULT '{}',
                        created_at TEXT NOT NULL
                    );

CREATE TABLE IF NOT EXISTS import_runs (
    id TEXT PRIMARY KEY,
    status TEXT NOT NULL,
    started_at TEXT NOT NULL,
    finished_at TEXT,
    counts TEXT NOT NULL,
    errors TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS imported_files (
    source_root TEXT NOT NULL,
    source_path TEXT NOT NULL,
    target_root TEXT NOT NULL,
    target_path TEXT NOT NULL,
    source_size INTEGER NOT NULL,
    source_mtime INTEGER NOT NULL,
    sha256 TEXT NOT NULL, link_mode TEXT NOT NULL DEFAULT 'copy' CHECK(link_mode IN ('copy', 'hardlink', 'generated', 'managed_only')),
    PRIMARY KEY(source_root, source_path, target_root)
);

CREATE TABLE IF NOT EXISTS intake_download_state (
 library_id TEXT NOT NULL REFERENCES libraries(id), source_root TEXT NOT NULL,
 directory TEXT NOT NULL, signature TEXT NOT NULL, changed_at REAL NOT NULL,
 PRIMARY KEY(library_id,source_root,directory)
);

CREATE TABLE IF NOT EXISTS intake_items (
    id TEXT PRIMARY KEY,
    library_id TEXT NOT NULL REFERENCES libraries(id),
    source_root TEXT NOT NULL,
    source_path TEXT NOT NULL,
    signature TEXT NOT NULL,
    state TEXT NOT NULL,
    metadata TEXT NOT NULL DEFAULT '{}',
    issues TEXT NOT NULL DEFAULT '[]',
    staged TEXT,
    staged_sha256 TEXT,
    overrides TEXT NOT NULL DEFAULT '{}',
    outputs TEXT NOT NULL DEFAULT '[]',
    version INTEGER NOT NULL DEFAULT 1,
    changed_at REAL NOT NULL,
    updated_at REAL NOT NULL,
    UNIQUE(library_id, source_root, source_path)
);

CREATE TABLE IF NOT EXISTS intake_settings (
    library_id TEXT PRIMARY KEY REFERENCES libraries(id),
    enabled INTEGER NOT NULL DEFAULT 0,
    interval_seconds INTEGER NOT NULL DEFAULT 60,
    stable_seconds INTEGER NOT NULL DEFAULT 120,
    version INTEGER NOT NULL DEFAULT 1
, download_policy TEXT NOT NULL DEFAULT '{}');

CREATE TABLE IF NOT EXISTS lastfm_auth (
    state_hash TEXT PRIMARY KEY, user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    expires_at REAL NOT NULL, created_at REAL NOT NULL
);

CREATE TABLE IF NOT EXISTS lastfm_outbox (
    id TEXT PRIMARY KEY, user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    credential_ref TEXT NOT NULL, session_id TEXT NOT NULL,
    kind TEXT NOT NULL, payload TEXT NOT NULL, status TEXT NOT NULL DEFAULT 'queued',
    attempts INTEGER NOT NULL DEFAULT 0, next_attempt REAL NOT NULL DEFAULT 0,
    error TEXT, created_at REAL NOT NULL, updated_at REAL NOT NULL,
    UNIQUE(user_id, credential_ref, session_id, kind)
);

CREATE TABLE IF NOT EXISTS lastfm_users (
    user_id TEXT PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
    username TEXT NOT NULL, credential_ref TEXT NOT NULL,
    scrobble INTEGER NOT NULL DEFAULT 0, now_playing INTEGER NOT NULL DEFAULT 0,
    version INTEGER NOT NULL DEFAULT 1, needs_auth INTEGER NOT NULL DEFAULT 0,
    enabled_since REAL NOT NULL DEFAULT 0
);

CREATE TABLE IF NOT EXISTS libraries (
    id TEXT PRIMARY KEY,
    root TEXT NOT NULL UNIQUE
, name TEXT NOT NULL DEFAULT '音乐库', enabled INTEGER NOT NULL DEFAULT 1, version INTEGER NOT NULL DEFAULT 1, default_access INTEGER NOT NULL DEFAULT 0, storage_mode TEXT NOT NULL DEFAULT 'copy' CHECK(storage_mode IN ('copy', 'hardlink')), storage_backend TEXT NOT NULL DEFAULT 'local' CHECK(storage_backend IN ('local','gdrive')));

CREATE TABLE IF NOT EXISTS library_access_versions (
        user_id TEXT PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
        version INTEGER NOT NULL DEFAULT 1);

CREATE TABLE IF NOT EXISTS library_job_owners (
        kind TEXT NOT NULL, id TEXT NOT NULL, user_id TEXT NOT NULL,
        library_id TEXT NOT NULL REFERENCES libraries(id), PRIMARY KEY(kind,id));

CREATE TABLE IF NOT EXISTS library_migrations (
            id TEXT PRIMARY KEY,library_id TEXT NOT NULL REFERENCES libraries(id),
            source_root TEXT NOT NULL,target_root TEXT NOT NULL,library_version INTEGER NOT NULL,
            created_by TEXT NOT NULL,status TEXT NOT NULL DEFAULT 'queued',
            copied_files INTEGER NOT NULL DEFAULT 0,total_files INTEGER NOT NULL DEFAULT 0,
            copied_bytes INTEGER NOT NULL DEFAULT 0,total_bytes INTEGER NOT NULL DEFAULT 0,
            error TEXT,created_at REAL NOT NULL,updated_at REAL NOT NULL, target_storage_mode TEXT CHECK(target_storage_mode IN ('copy', 'hardlink')), relinked_files INTEGER NOT NULL DEFAULT 0, reclaimed_bytes INTEGER NOT NULL DEFAULT 0, kept_standalone_files INTEGER NOT NULL DEFAULT 0, sidecars_written INTEGER NOT NULL DEFAULT 0, rebind_plan TEXT);

CREATE TABLE IF NOT EXISTS library_preferences (
    library_id TEXT PRIMARY KEY REFERENCES libraries(id),
    name TEXT NOT NULL DEFAULT '我的曲库',
    version INTEGER NOT NULL DEFAULT 1
);

CREATE TABLE IF NOT EXISTS library_rebind_items (
                        migration_id TEXT NOT NULL REFERENCES library_migrations(id) ON DELETE CASCADE,
                        path TEXT NOT NULL,
                        state TEXT NOT NULL,
                        PRIMARY KEY (migration_id, path)
                    );

CREATE TABLE IF NOT EXISTS library_remote_storage (
            collection TEXT NOT NULL CHECK(collection IN ('music','books')),
            library_id TEXT NOT NULL,
            account_id TEXT NOT NULL REFERENCES remote_storage_accounts(id),
            root_folder_id TEXT NOT NULL,
            root_folder_name TEXT NOT NULL,
            changes_page_token TEXT,
            last_synced_at TEXT,
            cache_max_mb INTEGER NOT NULL DEFAULT 2048 CHECK(cache_max_mb>=0),
            version INTEGER NOT NULL DEFAULT 1,
            PRIMARY KEY(collection, library_id),
            UNIQUE(account_id, collection, root_folder_id)
        );

CREATE TABLE IF NOT EXISTS library_sources (
        library_id TEXT NOT NULL REFERENCES libraries(id), id TEXT NOT NULL,
        root TEXT NOT NULL, watch_enabled INTEGER NOT NULL DEFAULT 1, PRIMARY KEY(library_id,id), UNIQUE(library_id,root));

CREATE TABLE IF NOT EXISTS library_trash (
                        id TEXT PRIMARY KEY,
                        library_id TEXT NOT NULL REFERENCES libraries(id),
                        album_id TEXT NOT NULL,
                        entries TEXT NOT NULL,
                        created_at TEXT NOT NULL,
                        created_by TEXT NOT NULL,
                        status TEXT NOT NULL DEFAULT 'trashed'
                            CHECK(status IN ('trashed', 'restored', 'purged'))
                    );

CREATE TABLE IF NOT EXISTS listening_sessions (
    id TEXT PRIMARY KEY,
    track_id TEXT NOT NULL REFERENCES tracks(id) ON DELETE CASCADE,
    started_at REAL NOT NULL,
    reported_ms INTEGER NOT NULL DEFAULT 0,
    counted INTEGER NOT NULL DEFAULT 0
, user_id TEXT NOT NULL DEFAULT 'admin', client_started_at REAL, playback_state TEXT NOT NULL DEFAULT 'playing');

CREATE TABLE IF NOT EXISTS login_attempts (
            guard_key TEXT PRIMARY KEY,
            failures INTEGER NOT NULL DEFAULT 0,
            blocked_until INTEGER NOT NULL DEFAULT 0,
            last_attempt INTEGER NOT NULL
        );

CREATE TABLE IF NOT EXISTS long_form_pauses (
                        user_id TEXT PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
                        kind TEXT NOT NULL, content_id TEXT NOT NULL, device_id TEXT NOT NULL,
                        session_id TEXT NOT NULL, version INTEGER NOT NULL,
                        paused_at TEXT NOT NULL, source TEXT
                    );

CREATE TABLE IF NOT EXISTS loudness_analysis (
    track_id TEXT PRIMARY KEY REFERENCES tracks(id) ON DELETE CASCADE,
    file_version TEXT NOT NULL, track_gain REAL, track_peak REAL,
    status TEXT NOT NULL, error TEXT, updated_at REAL NOT NULL
);

CREATE TABLE IF NOT EXISTS lyric_alignment_applications (
    request_digest TEXT PRIMARY KEY,
    track_id TEXT NOT NULL REFERENCES tracks(id) ON DELETE CASCADE,
    job_id TEXT UNIQUE REFERENCES compute_jobs(id) ON DELETE CASCADE,
    applied_version INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS lyric_candidates (
    id TEXT PRIMARY KEY, job_id TEXT NOT NULL REFERENCES lyric_lookup_jobs(id) ON DELETE CASCADE,
    track_id TEXT NOT NULL REFERENCES tracks(id) ON DELETE CASCADE,
    plugin_id TEXT NOT NULL, source_id TEXT NOT NULL, source_url TEXT NOT NULL,
    match TEXT NOT NULL, raw TEXT NOT NULL, normalized TEXT NOT NULL,
    lyrics_version INTEGER NOT NULL, file_version TEXT NOT NULL,
    created_at REAL NOT NULL
);

CREATE TABLE IF NOT EXISTS lyric_locks (
 track_id TEXT PRIMARY KEY REFERENCES tracks(id) ON DELETE CASCADE,
 locked INTEGER NOT NULL DEFAULT 0, version INTEGER NOT NULL DEFAULT 1
);

CREATE TABLE IF NOT EXISTS lyric_lookup_jobs (
    id TEXT PRIMARY KEY, track_id TEXT NOT NULL REFERENCES tracks(id) ON DELETE CASCADE,
    status TEXT NOT NULL, error TEXT, warnings TEXT NOT NULL DEFAULT '[]',
    created_at REAL NOT NULL, updated_at REAL NOT NULL
, options TEXT);

CREATE TABLE IF NOT EXISTS lyric_scan_batches (
 id TEXT PRIMARY KEY, library_id TEXT NOT NULL REFERENCES libraries(id),
 options TEXT NOT NULL, status TEXT NOT NULL, total INTEGER NOT NULL,
 created_at REAL NOT NULL, updated_at REAL NOT NULL
);

CREATE TABLE IF NOT EXISTS lyric_scan_coverage (
 track_id TEXT NOT NULL REFERENCES tracks(id) ON DELETE CASCADE,
 plugin_id TEXT NOT NULL, fingerprint TEXT NOT NULL, target TEXT NOT NULL,
 outcome TEXT NOT NULL, candidate_id TEXT, updated_at REAL NOT NULL,
 PRIMARY KEY(track_id,plugin_id,fingerprint,target)
);

CREATE TABLE IF NOT EXISTS lyric_scan_items (
 id TEXT PRIMARY KEY, batch_id TEXT NOT NULL REFERENCES lyric_scan_batches(id) ON DELETE CASCADE,
 track_id TEXT NOT NULL, title TEXT NOT NULL, status TEXT NOT NULL DEFAULT 'queued',
 baseline TEXT, fingerprint TEXT, provider_index INTEGER NOT NULL DEFAULT 0,
 attempts INTEGER NOT NULL DEFAULT 0, next_at REAL NOT NULL DEFAULT 0,
 candidate_id TEXT, quality TEXT, error TEXT, previous TEXT, applied_version INTEGER,
 job_id TEXT, results TEXT NOT NULL DEFAULT '{}',
 updated_at REAL NOT NULL, busy_deferrals INTEGER NOT NULL DEFAULT 0, UNIQUE(batch_id,track_id)
);

CREATE TABLE IF NOT EXISTS lyric_scan_settings (
 id INTEGER PRIMARY KEY CHECK(id=1), default_profile TEXT NOT NULL DEFAULT 'low',
 low_seconds INTEGER NOT NULL DEFAULT 10, medium_seconds INTEGER NOT NULL DEFAULT 5,
 high_seconds INTEGER NOT NULL DEFAULT 2, version INTEGER NOT NULL DEFAULT 1
);

CREATE TABLE IF NOT EXISTS metadata_origins (track_id TEXT NOT NULL REFERENCES tracks(id) ON DELETE CASCADE, field TEXT NOT NULL, source TEXT NOT NULL, PRIMARY KEY(track_id, field));

CREATE TABLE IF NOT EXISTS metadata_suggestions (
    id TEXT PRIMARY KEY, job_id TEXT NOT NULL REFERENCES provider_jobs(id) ON DELETE CASCADE,
    track_id TEXT NOT NULL REFERENCES tracks(id) ON DELETE CASCADE,
    metadata_version INTEGER NOT NULL, provider TEXT NOT NULL,
    source_url TEXT NOT NULL, fields TEXT NOT NULL, cover_url TEXT,
    status TEXT NOT NULL DEFAULT 'pending', created_at REAL NOT NULL
, match TEXT NOT NULL DEFAULT '{}');

CREATE TABLE IF NOT EXISTS music_sidecar_states (
        library_id TEXT NOT NULL REFERENCES libraries(id) ON DELETE CASCADE,
        folder TEXT NOT NULL,
        manifest_mtime_ns INTEGER NOT NULL,
        manifest_sha256 TEXT NOT NULL,
        PRIMARY KEY(library_id, folder)
    );

CREATE TABLE IF NOT EXISTS oauth_clients (
    client_id TEXT PRIMARY KEY,
    client_secret_hash TEXT,
    name TEXT NOT NULL,
    redirect_uris TEXT NOT NULL,
    token_endpoint_auth_method TEXT NOT NULL
        CHECK(token_endpoint_auth_method IN ('none', 'client_secret_post', 'client_secret_basic')),
    registration_source TEXT NOT NULL
        CHECK(registration_source IN ('dynamic', 'manual')),
    owner_user_id TEXT REFERENCES users(id) ON DELETE CASCADE,
    created_at TEXT NOT NULL,
    last_used_at TEXT
);

CREATE TABLE IF NOT EXISTS oauth_codes (
    code_hash TEXT PRIMARY KEY,
    client_id TEXT NOT NULL REFERENCES oauth_clients(client_id) ON DELETE CASCADE,
    user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    redirect_uri TEXT NOT NULL,
    scopes TEXT NOT NULL,
    code_challenge TEXT NOT NULL,
    code_challenge_method TEXT NOT NULL CHECK(code_challenge_method = 'S256'),
    resource TEXT,
    created_at TEXT NOT NULL,
    expires_at TEXT NOT NULL,
    used_at TEXT,
    grant_id TEXT REFERENCES oauth_grants(id) ON DELETE SET NULL
);

CREATE TABLE IF NOT EXISTS oauth_grants (
    id TEXT PRIMARY KEY,
    client_id TEXT NOT NULL REFERENCES oauth_clients(client_id) ON DELETE CASCADE,
    user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    scopes TEXT NOT NULL,
    resource TEXT,
    credential_id TEXT REFERENCES agent_credentials(id) ON DELETE SET NULL,
    created_at TEXT NOT NULL,
    last_used_at TEXT,
    revoked_at TEXT
);

CREATE TABLE IF NOT EXISTS oauth_refresh_tokens (
    token_hash TEXT PRIMARY KEY,
    grant_id TEXT NOT NULL REFERENCES oauth_grants(id) ON DELETE CASCADE,
    created_at TEXT NOT NULL,
    expires_at TEXT NOT NULL,
    rotated_at TEXT,
    revoked_at TEXT
);

CREATE TABLE IF NOT EXISTS people (
    id TEXT PRIMARY KEY, library_id TEXT NOT NULL REFERENCES libraries(id),
    name TEXT NOT NULL, normalized TEXT NOT NULL, name_sort TEXT NOT NULL DEFAULT '', name_group TEXT NOT NULL DEFAULT '#',
    UNIQUE(library_id, normalized)
);

CREATE TABLE IF NOT EXISTS playback_gain_adjustments (
    user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    scope TEXT NOT NULL, target_id TEXT NOT NULL, gain_db REAL NOT NULL DEFAULT 0,
    version INTEGER NOT NULL DEFAULT 1, PRIMARY KEY(user_id,scope,target_id)
);

CREATE TABLE IF NOT EXISTS playback_gain_settings (
    user_id TEXT PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
    mode TEXT NOT NULL DEFAULT 'off', preamp_db REAL NOT NULL DEFAULT 0,
    prevent_clipping INTEGER NOT NULL DEFAULT 1, version INTEGER NOT NULL DEFAULT 1
);

CREATE TABLE IF NOT EXISTS "playback_states" (
                    user_id TEXT PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
                    version INTEGER NOT NULL,
                    device_id TEXT NOT NULL,
                    track_ids TEXT NOT NULL,
                    position_index INTEGER NOT NULL,
                    position_ms INTEGER NOT NULL,
                    mode TEXT NOT NULL,
                    updated_at TEXT NOT NULL,
                    playback_state TEXT NOT NULL DEFAULT 'unknown',
                    paused_at TEXT
                );

CREATE TABLE IF NOT EXISTS playlist_tracks (
    playlist_id TEXT NOT NULL REFERENCES playlists(id) ON DELETE CASCADE,
    track_id TEXT NOT NULL REFERENCES tracks(id) ON DELETE CASCADE,
    position INTEGER NOT NULL CHECK(position >= 0),
    PRIMARY KEY(playlist_id, track_id),
    UNIQUE(playlist_id, position)
);

CREATE TABLE IF NOT EXISTS "playlists" (
                    id TEXT PRIMARY KEY,
                    library_id TEXT,
                    name TEXT NOT NULL,
                    kind TEXT NOT NULL CHECK(kind IN ('manual', 'smart', 'favorites')),
                    definition TEXT,
                    version INTEGER NOT NULL DEFAULT 1,
                    created_at TEXT NOT NULL,
                    updated_at TEXT NOT NULL,
                    user_id TEXT NOT NULL DEFAULT 'admin'
                );

CREATE TABLE IF NOT EXISTS plugin_request_gates (
 plugin_id TEXT PRIMARY KEY, next_at REAL NOT NULL DEFAULT 0, last_at REAL NOT NULL DEFAULT 0,
 cooldown_until REAL NOT NULL DEFAULT 0, reason TEXT
);

CREATE TABLE IF NOT EXISTS podcast_catalog_settings (
        id INTEGER PRIMARY KEY CHECK(id=1),
        allow_user_subscriptions INTEGER NOT NULL DEFAULT 0,
        version INTEGER NOT NULL DEFAULT 1);

CREATE TABLE IF NOT EXISTS podcast_episode_favorites (
            user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
            episode_id TEXT NOT NULL REFERENCES podcast_episodes(id) ON DELETE CASCADE,
            created_at TEXT NOT NULL,
            PRIMARY KEY(user_id, episode_id)
        );

CREATE TABLE IF NOT EXISTS podcast_episode_people (
    episode_id TEXT NOT NULL REFERENCES podcast_episode_transcripts(episode_id) ON DELETE CASCADE,
    speaker_id TEXT NOT NULL,
    name TEXT NOT NULL,
    person_id TEXT REFERENCES podcast_people(id),
    sample_model TEXT,
    sample_json TEXT,
    batch_id TEXT REFERENCES podcast_people_batches(id),
    previous_name TEXT, auto_score REAL,
    PRIMARY KEY (episode_id, speaker_id)
);

CREATE TABLE IF NOT EXISTS podcast_episode_transcripts (
    episode_id TEXT PRIMARY KEY REFERENCES podcast_episodes(id) ON DELETE CASCADE,
    job_id TEXT REFERENCES "compute_jobs"(id) ON DELETE SET NULL,
    status TEXT NOT NULL DEFAULT 'none',
    transcription_model TEXT,
    embedding_model TEXT,
    embedding_dim INTEGER,
    audio_source TEXT,
    audio_sha256 TEXT,
    audio_duration_sec REAL,
    segment_count INTEGER NOT NULL DEFAULT 0,
    speaker_count INTEGER NOT NULL DEFAULT 0,
    raw_segments_json TEXT NOT NULL DEFAULT '[]',
    polished_segments_json TEXT,
    cluster_embeddings_json TEXT NOT NULL DEFAULT '{}',
    cue_seeds_json TEXT NOT NULL DEFAULT '[]',
    speaker_map_json TEXT NOT NULL DEFAULT '{}',
    metrics_json TEXT NOT NULL DEFAULT '{}',
    updated_at TEXT NOT NULL
, transcript_version INTEGER NOT NULL DEFAULT 1, review_scope TEXT NOT NULL DEFAULT 'none');

CREATE TABLE IF NOT EXISTS podcast_episodes (
    id TEXT PRIMARY KEY,
    podcast_id TEXT NOT NULL REFERENCES podcasts(id) ON DELETE CASCADE,
    guid TEXT NOT NULL,
    title TEXT NOT NULL,
    description TEXT NOT NULL DEFAULT '',
    audio_url TEXT NOT NULL,
    duration_seconds INTEGER NOT NULL DEFAULT 0,
    pub_date TEXT NOT NULL DEFAULT '',
    episode_number INTEGER,
    season_number INTEGER,
    created_at TEXT NOT NULL,
    local_path TEXT,
    download_status TEXT NOT NULL DEFAULT 'none',
    UNIQUE(podcast_id, guid)
);

CREATE TABLE IF NOT EXISTS podcast_follows (
        user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
        podcast_id TEXT NOT NULL REFERENCES podcasts(id) ON DELETE CASCADE,
        created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP, PRIMARY KEY(user_id,podcast_id));

CREATE TABLE IF NOT EXISTS podcast_inbox_baseline (
            user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
            podcast_id TEXT NOT NULL REFERENCES podcasts(id) ON DELETE CASCADE,
            completed_at TEXT NOT NULL,
            PRIMARY KEY(user_id, podcast_id)
        );

CREATE TABLE IF NOT EXISTS podcast_people (
    id TEXT PRIMARY KEY,
    name TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS podcast_people_batches (
    id TEXT PRIMARY KEY,
    person_id TEXT NOT NULL REFERENCES podcast_people(id) ON DELETE CASCADE,
    created_at TEXT NOT NULL,
    hit_count INTEGER NOT NULL,
    reverted_at TEXT
);

CREATE TABLE IF NOT EXISTS podcast_playback_cache (
    user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    episode_id TEXT NOT NULL REFERENCES podcast_episodes(id) ON DELETE CASCADE,
    PRIMARY KEY(user_id, episode_id)
);

CREATE TABLE IF NOT EXISTS podcast_playback_settings (
    user_id TEXT PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
    auto_cache_current INTEGER NOT NULL DEFAULT 1 CHECK(auto_cache_current IN (0, 1)),
    prefetch_next INTEGER NOT NULL DEFAULT 0 CHECK(prefetch_next IN (0, 1)),
    network_policy TEXT NOT NULL DEFAULT 'wifi'
        CHECK(network_policy IN ('off', 'wifi', 'any')),
    version INTEGER NOT NULL DEFAULT 1
);

CREATE TABLE IF NOT EXISTS podcast_progress (
    user_id TEXT NOT NULL,
    episode_id TEXT NOT NULL REFERENCES podcast_episodes(id) ON DELETE CASCADE,
    position_seconds INTEGER NOT NULL DEFAULT 0,
    duration_seconds INTEGER NOT NULL DEFAULT 0,
    completed INTEGER NOT NULL DEFAULT 0,
    last_listened_at TEXT NOT NULL, version INTEGER NOT NULL DEFAULT 0, session_id TEXT NOT NULL DEFAULT '', device_id TEXT NOT NULL DEFAULT '', sequence INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY(user_id, episode_id)
);

CREATE TABLE IF NOT EXISTS podcast_publishers (
        id TEXT PRIMARY KEY,
        name TEXT NOT NULL,
        name_key TEXT NOT NULL UNIQUE,
        created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP
    );

CREATE TABLE IF NOT EXISTS podcast_queue_prefs (
            user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
            podcast_id TEXT NOT NULL DEFAULT '',
            action TEXT NOT NULL DEFAULT 'inbox',
            auto_limit INTEGER NOT NULL DEFAULT 3,
            episode_order TEXT NOT NULL DEFAULT 'follow',
            skip_completed INTEGER NOT NULL DEFAULT 1,
            auto_continue INTEGER NOT NULL DEFAULT 1,
            PRIMARY KEY(user_id, podcast_id)
        );

CREATE TABLE IF NOT EXISTS podcast_queue_state (
            user_id TEXT PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
            items_json TEXT NOT NULL DEFAULT '[]',
            version INTEGER NOT NULL DEFAULT 0,
            device_id TEXT NOT NULL DEFAULT '',
            updated_at TEXT NOT NULL
        , notice TEXT NOT NULL DEFAULT '');

CREATE TABLE IF NOT EXISTS podcast_resource_leases (
            id TEXT PRIMARY KEY,episode_id TEXT NOT NULL REFERENCES podcast_episodes(id) ON DELETE CASCADE,
            expires_at REAL NOT NULL);

CREATE TABLE IF NOT EXISTS podcast_resource_refs (
            user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
            episode_id TEXT NOT NULL REFERENCES podcast_episodes(id) ON DELETE CASCADE,
            created_at REAL NOT NULL, manual INTEGER NOT NULL DEFAULT 1 CHECK(manual IN (0,1)), automatic INTEGER NOT NULL DEFAULT 0 CHECK(automatic IN (0,1)),PRIMARY KEY(user_id,episode_id));

CREATE TABLE IF NOT EXISTS podcast_resource_settings (
            id INTEGER PRIMARY KEY CHECK(id=1),enabled INTEGER NOT NULL DEFAULT 0,
            retention_days INTEGER NOT NULL DEFAULT 7,version INTEGER NOT NULL DEFAULT 1);

CREATE TABLE IF NOT EXISTS podcast_resource_state (
            episode_id TEXT PRIMARY KEY REFERENCES podcast_episodes(id) ON DELETE CASCADE,
            protected INTEGER NOT NULL DEFAULT 0,zero_since REAL,version INTEGER NOT NULL DEFAULT 1);

CREATE TABLE IF NOT EXISTS podcast_resume_prefs (
    user_id TEXT PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
    resume_mode TEXT NOT NULL CHECK(resume_mode IN ('auto', 'ask', 'restart')),
    updated_at TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS podcast_search_settings (id INTEGER PRIMARY KEY CHECK (id = 1),regions TEXT,filter_explicit INTEGER NOT NULL DEFAULT 0 CHECK (filter_explicit IN (0, 1)),version INTEGER NOT NULL DEFAULT 1,updated_at TEXT);

CREATE TABLE IF NOT EXISTS podcast_speaker_rejections (
    episode_id TEXT NOT NULL REFERENCES podcast_episode_transcripts(episode_id) ON DELETE CASCADE,
    speaker_id TEXT NOT NULL,
    person_id TEXT NOT NULL REFERENCES podcast_people(id) ON DELETE CASCADE,
    PRIMARY KEY (episode_id, speaker_id, person_id)
);

CREATE TABLE IF NOT EXISTS podcast_user_catalog (
        user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
        podcast_id TEXT NOT NULL REFERENCES podcasts(id) ON DELETE CASCADE,
        PRIMARY KEY(user_id,podcast_id));

CREATE TABLE IF NOT EXISTS podcast_user_settings (
        user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
        podcast_id TEXT NOT NULL REFERENCES podcasts(id) ON DELETE CASCADE,
        download_policy TEXT NOT NULL DEFAULT 'none',retention_policy TEXT NOT NULL DEFAULT 'keep',
        version INTEGER NOT NULL DEFAULT 1,PRIMARY KEY(user_id,podcast_id));

CREATE TABLE IF NOT EXISTS podcasts (
    id TEXT PRIMARY KEY,
    title TEXT NOT NULL,
    author TEXT NOT NULL DEFAULT '',
    description TEXT NOT NULL DEFAULT '',
    feed_url TEXT NOT NULL UNIQUE,
    cover_url TEXT NOT NULL DEFAULT '',
    auto_update INTEGER NOT NULL DEFAULT 1,
    update_interval_minutes INTEGER NOT NULL DEFAULT 60,
    download_policy TEXT NOT NULL DEFAULT 'latest_3',
    retention_policy TEXT NOT NULL DEFAULT 'keep',
    slow_download INTEGER NOT NULL DEFAULT 0,
    max_retries INTEGER NOT NULL DEFAULT 3,
    retry_backoff_base INTEGER NOT NULL DEFAULT 5,
    last_updated_at TEXT,
    created_at TEXT NOT NULL
, publisher_id TEXT REFERENCES podcast_publishers(id) ON DELETE SET NULL, publisher_version INTEGER NOT NULL DEFAULT 1, itunes_id TEXT, feed_url_normalized TEXT, resolved_feed_url_normalized TEXT, itunes_checked_at TEXT, itunes_check_status TEXT, show_type TEXT NOT NULL DEFAULT '');

CREATE TABLE IF NOT EXISTS provider_cache (
    provider TEXT NOT NULL, cache_key TEXT NOT NULL, payload TEXT NOT NULL,
    expires_at REAL NOT NULL, PRIMARY KEY(provider, cache_key)
);

CREATE TABLE IF NOT EXISTS provider_jobs (
    id TEXT PRIMARY KEY, track_id TEXT NOT NULL REFERENCES tracks(id) ON DELETE CASCADE,
    metadata_version INTEGER NOT NULL, status TEXT NOT NULL,
    created_at REAL NOT NULL, updated_at REAL NOT NULL,
    attempts INTEGER NOT NULL DEFAULT 0, next_attempt REAL NOT NULL DEFAULT 0,
    error TEXT, warnings TEXT NOT NULL DEFAULT '[]'
, refresh_mode TEXT NOT NULL DEFAULT 'all', force INTEGER NOT NULL DEFAULT 0, interactive INTEGER NOT NULL DEFAULT 0, busy_deferrals INTEGER NOT NULL DEFAULT 0, options TEXT);

CREATE TABLE IF NOT EXISTS provider_limits (provider TEXT PRIMARY KEY, called_at REAL NOT NULL);

CREATE TABLE IF NOT EXISTS provider_refresh_batches (
    id TEXT PRIMARY KEY,
    library_id TEXT NOT NULL REFERENCES libraries(id),
    created_at REAL NOT NULL,
    total INTEGER NOT NULL CHECK(total>=0)
);

CREATE TABLE IF NOT EXISTS provider_refresh_intents (
    track_id TEXT PRIMARY KEY,
    metadata_version INTEGER NOT NULL CHECK(metadata_version>=1),
    refresh_mode TEXT NOT NULL CHECK(refresh_mode IN ('missing','all')),
    force INTEGER NOT NULL DEFAULT 0 CHECK(force IN (0,1)),
    created_at REAL NOT NULL,
    updated_at REAL NOT NULL
, interactive INTEGER NOT NULL DEFAULT 0, options TEXT);

CREATE TABLE IF NOT EXISTS provider_refresh_members (
    batch_id TEXT NOT NULL REFERENCES provider_refresh_batches(id) ON DELETE CASCADE,
    job_id TEXT NOT NULL,
    track_id TEXT NOT NULL,
    title TEXT NOT NULL,
    position INTEGER NOT NULL CHECK(position>=0),
    PRIMARY KEY(batch_id,track_id),
    UNIQUE(batch_id,position)
);

CREATE TABLE IF NOT EXISTS provider_seen (track_id TEXT PRIMARY KEY REFERENCES tracks(id) ON DELETE CASCADE);

CREATE TABLE IF NOT EXISTS provider_settings (
    id INTEGER PRIMARY KEY CHECK(id=1), enabled INTEGER NOT NULL DEFAULT 0,
    auto_new INTEGER NOT NULL DEFAULT 1, musicbrainz INTEGER NOT NULL DEFAULT 1,
    lastfm INTEGER NOT NULL DEFAULT 1, caa INTEGER NOT NULL DEFAULT 1,
    public_url TEXT NOT NULL DEFAULT '', proxy_mode TEXT NOT NULL DEFAULT 'environment', version INTEGER NOT NULL DEFAULT 1
, acoustid INTEGER NOT NULL DEFAULT 0, priority TEXT NOT NULL DEFAULT '["musicbrainz","lastfm"]');

CREATE TABLE IF NOT EXISTS provider_task_reviews (
    job_id TEXT PRIMARY KEY REFERENCES provider_jobs(id) ON DELETE CASCADE,
    acknowledged_at REAL,
    hidden_at REAL
);

CREATE TABLE IF NOT EXISTS recommendation_daily (
    user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    library_id TEXT NOT NULL REFERENCES libraries(id),
    id TEXT NOT NULL, day TEXT NOT NULL, generation INTEGER NOT NULL,
    items TEXT NOT NULL, engine TEXT NOT NULL, details TEXT NOT NULL DEFAULT '{}',
    PRIMARY KEY(user_id, library_id)
);

CREATE TABLE IF NOT EXISTS recommendation_external (
 user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
 library_id TEXT NOT NULL REFERENCES libraries(id), id TEXT NOT NULL,
 generated_at TEXT NOT NULL, next_refresh_at REAL NOT NULL,
 last_attempt_at REAL NOT NULL, items TEXT NOT NULL, details TEXT NOT NULL,
 PRIMARY KEY(user_id,library_id)
);

CREATE TABLE IF NOT EXISTS recommendation_external_feedback (
 user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
 library_id TEXT NOT NULL REFERENCES libraries(id), external_id TEXT NOT NULL,
 action TEXT NOT NULL, updated_at TEXT NOT NULL, item TEXT NOT NULL,
 PRIMARY KEY(user_id,library_id,external_id)
);

CREATE TABLE IF NOT EXISTS recommendation_feedback (
    user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    event_id TEXT NOT NULL,
    library_id TEXT NOT NULL REFERENCES libraries(id),
    track_id TEXT NOT NULL REFERENCES tracks(id) ON DELETE CASCADE,
    action TEXT NOT NULL, artists TEXT NOT NULL,
    created_at TEXT NOT NULL,
    PRIMARY KEY(user_id, event_id)
);

CREATE TABLE IF NOT EXISTS recommendation_preferences (
    user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    library_id TEXT NOT NULL REFERENCES libraries(id),
    version INTEGER NOT NULL DEFAULT 1,
    use_ai INTEGER NOT NULL DEFAULT 0, use_lastfm INTEGER NOT NULL DEFAULT 0,
    count INTEGER NOT NULL DEFAULT 20, connection_id TEXT NOT NULL DEFAULT 'local', sources TEXT NOT NULL DEFAULT '["personal","community","discovery","revisit"]', lastfm_tags TEXT NOT NULL DEFAULT '[]', external_enabled INTEGER NOT NULL DEFAULT 0, external_refresh_days INTEGER NOT NULL DEFAULT 7, external_sources TEXT NOT NULL DEFAULT '["lastfm_charts","lastfm_tags","lastfm_artists"]', external_use_ai INTEGER NOT NULL DEFAULT 0, external_call_limit INTEGER NOT NULL DEFAULT 6, daily_enabled INTEGER NOT NULL DEFAULT 0, daily_time TEXT NOT NULL DEFAULT '00:00',
    PRIMARY KEY(user_id, library_id)
);

CREATE TABLE IF NOT EXISTS recommendation_source_cache (
 source TEXT NOT NULL, cache_key TEXT NOT NULL, payload TEXT NOT NULL,
 created_at REAL NOT NULL, expires_at REAL NOT NULL,
 PRIMARY KEY(source,cache_key)
);

CREATE TABLE IF NOT EXISTS remote_drive_tree (
            collection TEXT NOT NULL,
            library_id TEXT NOT NULL,
            file_id TEXT NOT NULL,
            metadata TEXT NOT NULL,
            PRIMARY KEY(collection, library_id, file_id),
            FOREIGN KEY(collection, library_id) REFERENCES library_remote_storage(collection, library_id)
                ON DELETE CASCADE
        );

CREATE TABLE IF NOT EXISTS remote_media_cache (
            cache_key TEXT PRIMARY KEY,
            collection TEXT NOT NULL,
            library_id TEXT NOT NULL,
            remote_version TEXT NOT NULL,
            remote_md5 TEXT,
            filename TEXT NOT NULL,
            size_bytes INTEGER NOT NULL,
            accessed_at REAL NOT NULL,
            FOREIGN KEY(collection, library_id) REFERENCES library_remote_storage(collection, library_id)
                ON DELETE CASCADE
        );

CREATE TABLE IF NOT EXISTS remote_media_objects (
            entity_kind TEXT NOT NULL CHECK(entity_kind IN ('track','book_ebook','book_audiobook_file')),
            entity_id TEXT NOT NULL,
            collection TEXT NOT NULL,
            library_id TEXT NOT NULL,
            provider TEXT NOT NULL DEFAULT 'gdrive' CHECK(provider='gdrive'),
            account_id TEXT NOT NULL REFERENCES remote_storage_accounts(id),
            remote_file_id TEXT NOT NULL,
            remote_md5 TEXT,
            remote_modified_at TEXT,
            remote_version TEXT NOT NULL,
            size_bytes INTEGER NOT NULL,
            media_info TEXT NOT NULL DEFAULT '{}',
            available INTEGER NOT NULL DEFAULT 1,
            PRIMARY KEY(entity_kind, entity_id),
            FOREIGN KEY(collection, library_id) REFERENCES library_remote_storage(collection, library_id)
                ON DELETE CASCADE
        );

CREATE TABLE IF NOT EXISTS remote_oauth_states (
            state_hash TEXT PRIMARY KEY,
            session_hash TEXT NOT NULL,
            account_id TEXT NOT NULL REFERENCES remote_storage_accounts(id),
            redirect_uri TEXT NOT NULL,
            expires_at REAL NOT NULL
        );

CREATE TABLE IF NOT EXISTS remote_storage_accounts (
            id TEXT PRIMARY KEY,
            provider TEXT NOT NULL DEFAULT 'gdrive' CHECK(provider='gdrive'),
            name TEXT NOT NULL,
            scope_mode TEXT NOT NULL CHECK(scope_mode IN ('drive_file','drive_readonly')),
            client_id TEXT NOT NULL,
            secret_ref TEXT NOT NULL,
            token_ref TEXT NOT NULL,
            account_email TEXT,
            account_subject TEXT,
            status TEXT NOT NULL DEFAULT 'auth_required',
            last_error TEXT,
            created_at TEXT NOT NULL,
            updated_at TEXT NOT NULL,
            version INTEGER NOT NULL DEFAULT 1
        );

CREATE TABLE IF NOT EXISTS scan_errors (
    id INTEGER PRIMARY KEY,
    run_id TEXT NOT NULL REFERENCES scan_runs(id),
    path TEXT NOT NULL,
    code TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS scan_runs (
    id TEXT PRIMARY KEY,
    library_id TEXT NOT NULL REFERENCES libraries(id),
    status TEXT NOT NULL,
    started_at TEXT NOT NULL,
    finished_at TEXT,
    counts TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS server_settings (id INTEGER PRIMARY KEY CHECK(id=1), instance_id TEXT NOT NULL, name TEXT, connection_policy TEXT);

CREATE TABLE IF NOT EXISTS sessions (
    token_hash TEXT PRIMARY KEY,
    expires_at INTEGER NOT NULL
, user_id TEXT NOT NULL DEFAULT 'admin', transport TEXT NOT NULL DEFAULT '');

CREATE TABLE IF NOT EXISTS site_access (
    id INTEGER PRIMARY KEY CHECK(id=1),
    enabled INTEGER NOT NULL DEFAULT 0 CHECK(enabled IN (0,1)),
    hosts TEXT NOT NULL DEFAULT '[]',
    version INTEGER NOT NULL DEFAULT 1
);

CREATE TABLE IF NOT EXISTS source_plugin_packages (
    plugin_id TEXT PRIMARY KEY, sha256 TEXT NOT NULL, manifest TEXT NOT NULL,
    imported_at REAL NOT NULL
);

CREATE TABLE IF NOT EXISTS source_plugin_settings (
    plugin_id TEXT PRIMARY KEY, enabled INTEGER NOT NULL DEFAULT 0,
    metadata_enabled INTEGER NOT NULL DEFAULT 1, lyrics_enabled INTEGER NOT NULL DEFAULT 1,
    priority INTEGER NOT NULL DEFAULT 50, config TEXT NOT NULL DEFAULT '{}',
    version INTEGER NOT NULL DEFAULT 1
);

CREATE TABLE IF NOT EXISTS track_credits (
    track_id TEXT NOT NULL REFERENCES tracks(id) ON DELETE CASCADE,
    person_id TEXT NOT NULL REFERENCES people(id), role TEXT NOT NULL,
    position INTEGER NOT NULL, credited_name TEXT NOT NULL,
    PRIMARY KEY(track_id, person_id, role)
);

CREATE TABLE IF NOT EXISTS track_lyrics (
    track_id TEXT PRIMARY KEY REFERENCES tracks(id) ON DELETE CASCADE,
    text TEXT,
    version INTEGER NOT NULL DEFAULT 1
, selected_candidate TEXT, portable_bundle TEXT, remote_text TEXT);

CREATE TABLE IF NOT EXISTS track_metadata (
    track_id TEXT PRIMARY KEY REFERENCES tracks(id) ON DELETE CASCADE,
    observed TEXT NOT NULL,
    overrides TEXT NOT NULL DEFAULT '{}',
    version INTEGER NOT NULL DEFAULT 1
);

CREATE TABLE IF NOT EXISTS tracks (
    id TEXT PRIMARY KEY,
    library_id TEXT NOT NULL REFERENCES libraries(id),
    path TEXT NOT NULL,
    title TEXT NOT NULL,
    title_source TEXT NOT NULL,
    artists TEXT NOT NULL,
    album TEXT,
    album_artists TEXT NOT NULL,
    track_number INTEGER,
    disc_number INTEGER,
    duration_ms INTEGER NOT NULL,
    format TEXT NOT NULL,
    sample_rate INTEGER,
    channels INTEGER,
    has_cover INTEGER NOT NULL,
    size_bytes INTEGER NOT NULL,
    mtime_ns INTEGER NOT NULL,
    status TEXT NOT NULL,
    seen_run TEXT NOT NULL REFERENCES scan_runs(id),
    search_text TEXT NOT NULL, album_id TEXT NOT NULL DEFAULT '', loved INTEGER NOT NULL DEFAULT 0 CHECK(loved IN (0, 1)), loved_at TEXT, play_count INTEGER NOT NULL DEFAULT 0, listened_ms INTEGER NOT NULL DEFAULT 0, last_played_at TEXT, added_at TEXT NOT NULL DEFAULT '', extra TEXT NOT NULL DEFAULT '{}', title_sort TEXT NOT NULL DEFAULT '', title_group TEXT NOT NULL DEFAULT '#', album_sort TEXT NOT NULL DEFAULT '', album_group TEXT NOT NULL DEFAULT '#', album_artist_sort TEXT, track_artist_sort TEXT NOT NULL DEFAULT '', sha256 TEXT,
    UNIQUE(library_id, path)
);

CREATE TABLE IF NOT EXISTS transcoding_cache (
    key TEXT PRIMARY KEY,
    filename TEXT NOT NULL,
    track_id TEXT NOT NULL,
    size_bytes INTEGER NOT NULL,
    accessed_at REAL NOT NULL
);

CREATE TABLE IF NOT EXISTS transcoding_settings (
    id INTEGER PRIMARY KEY CHECK(id=1),
    retention_days INTEGER NOT NULL DEFAULT 7,
    max_size_mb INTEGER NOT NULL DEFAULT 10240,
    max_concurrent INTEGER NOT NULL DEFAULT 2,
    version INTEGER NOT NULL DEFAULT 1,
    generation INTEGER NOT NULL DEFAULT 0
);

CREATE TABLE IF NOT EXISTS transcription_workers (
    id TEXT PRIMARY KEY,
    owner_user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    name TEXT NOT NULL,
    token_prefix TEXT NOT NULL,
    token_hash TEXT NOT NULL UNIQUE,
    capabilities_json TEXT NOT NULL DEFAULT '{}',
    protocol_version INTEGER NOT NULL DEFAULT 1,
    created_at TEXT NOT NULL,
    last_seen_at TEXT,
    revoked_at TEXT
);

CREATE TABLE IF NOT EXISTS user_library_access (
        user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
        library_id TEXT NOT NULL REFERENCES libraries(id), PRIMARY KEY(user_id,library_id));

CREATE TABLE IF NOT EXISTS user_note_settings (
        user_id TEXT PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
        sync_recognized_notes INTEGER NOT NULL DEFAULT 0 CHECK(sync_recognized_notes IN (0,1)),
        allow_worker_note_processing INTEGER NOT NULL DEFAULT 0 CHECK(allow_worker_note_processing IN (0,1)),
        updated_at REAL NOT NULL
    );

CREATE TABLE IF NOT EXISTS user_track_state (
    user_id TEXT NOT NULL REFERENCES users(id),
    track_id TEXT NOT NULL REFERENCES tracks(id) ON DELETE CASCADE,
    loved INTEGER NOT NULL DEFAULT 0 CHECK(loved IN (0, 1)),
    loved_at TEXT,
    play_count INTEGER NOT NULL DEFAULT 0,
    listened_ms INTEGER NOT NULL DEFAULT 0,
    last_played_at TEXT,
    PRIMARY KEY(user_id, track_id)
);

CREATE TABLE IF NOT EXISTS users (
    id TEXT PRIMARY KEY,
    username TEXT NOT NULL COLLATE NOCASE UNIQUE,
    password_hash TEXT,
    enabled INTEGER NOT NULL DEFAULT 1 CHECK(enabled IN (0, 1)),
    version INTEGER NOT NULL DEFAULT 1
, profile TEXT NOT NULL DEFAULT 'listener' CHECK(profile IN ('owner', 'librarian', 'editor', 'listener')), display_name TEXT NOT NULL DEFAULT '', email TEXT NOT NULL DEFAULT '', language TEXT NOT NULL DEFAULT 'auto' CHECK(language IN ('auto','zh','en')));

CREATE TABLE IF NOT EXISTS worker_book_libraries (
                worker_id TEXT NOT NULL REFERENCES transcription_workers(id) ON DELETE CASCADE,
                library_id TEXT NOT NULL REFERENCES book_libraries(id) ON DELETE CASCADE,
                PRIMARY KEY(worker_id,library_id)
            );

CREATE TABLE IF NOT EXISTS worker_libraries (
    worker_id TEXT NOT NULL REFERENCES transcription_workers(id) ON DELETE CASCADE,
    library_id TEXT NOT NULL REFERENCES libraries(id) ON DELETE CASCADE,
    PRIMARY KEY(worker_id,library_id)
);

CREATE TABLE IF NOT EXISTS worker_samples (
    worker_id TEXT PRIMARY KEY REFERENCES transcription_workers(id) ON DELETE CASCADE,
    received_at TEXT NOT NULL,
    hardware_since TEXT NOT NULL,
    hardware_key TEXT,
    sample TEXT NOT NULL
);

CREATE UNIQUE INDEX IF NOT EXISTS agent_application_key ON agent_drafts(user_id,idempotency_key) WHERE idempotency_key IS NOT NULL;

CREATE UNIQUE INDEX IF NOT EXISTS agent_conversation_busy ON agent_runs(conversation_id)
 WHERE status='running';

CREATE UNIQUE INDEX IF NOT EXISTS agent_creation_key ON agent_drafts(user_id,creation_key) WHERE creation_key IS NOT NULL;

CREATE INDEX IF NOT EXISTS agent_credentials_oauth_grant ON agent_credentials(oauth_grant_id);

CREATE INDEX IF NOT EXISTS agent_deliveries_due ON agent_deliveries(status,next_attempt_at);

CREATE INDEX IF NOT EXISTS agent_memories_owner ON agent_memories(user_id,updated_at);

CREATE INDEX IF NOT EXISTS agent_notification_owner ON agent_notification_changes(user_id,seq);

CREATE INDEX IF NOT EXISTS agent_web_sources_owner ON agent_web_sources(user_id,run_id);

CREATE INDEX IF NOT EXISTS album_metadata_library
                        ON album_metadata(library_id, updated_at);

CREATE INDEX IF NOT EXISTS album_release_locks_library
    ON album_release_locks(library_id, updated_at);

CREATE INDEX IF NOT EXISTS book_annotations_by_user_book ON book_annotations(user_id,book_id);

CREATE INDEX IF NOT EXISTS book_bookmarks_by_user_book ON book_bookmarks(user_id,book_id);

CREATE UNIQUE INDEX IF NOT EXISTS book_library_migration_active
        ON book_library_migrations(library_id) WHERE status IN ('queued','running');

CREATE UNIQUE INDEX IF NOT EXISTS book_library_migration_target
        ON book_library_migrations(target_root) WHERE status IN ('queued','running');

CREATE INDEX IF NOT EXISTS book_pdf_ink_notes_by_user ON book_pdf_ink_notes(user_id,book_id);

CREATE INDEX IF NOT EXISTS book_scan_skipped_by_library_status
           ON book_scan_skipped_files(library_id,status,book_id);

CREATE INDEX IF NOT EXISTS books_by_library_pair ON books(library_id,pair_key);

CREATE INDEX IF NOT EXISTS cast_nodes_by_hash
    ON cast_nodes(token_hash);

CREATE INDEX IF NOT EXISTS cast_nodes_by_owner
    ON cast_nodes(owner_user_id, revoked_at);

CREATE UNIQUE INDEX IF NOT EXISTS compute_active_book ON compute_jobs(book_id,chapter_index) WHERE book_id IS NOT NULL AND status IN ('queued','running');

CREATE UNIQUE INDEX IF NOT EXISTS compute_active_episode ON compute_jobs(episode_id) WHERE status IN ('queued','running');

CREATE UNIQUE INDEX IF NOT EXISTS compute_active_track ON compute_jobs(track_id) WHERE status IN ('queued','running');

CREATE INDEX IF NOT EXISTS compute_jobs_batch ON compute_jobs(batch_id,status);

CREATE INDEX IF NOT EXISTS compute_jobs_book ON compute_jobs(book_id,chapter_index,created_at DESC) WHERE book_id IS NOT NULL;

CREATE INDEX IF NOT EXISTS compute_jobs_episode ON compute_jobs(episode_id,created_at DESC);

CREATE INDEX IF NOT EXISTS compute_jobs_queue ON compute_jobs(status,created_at);

CREATE INDEX IF NOT EXISTS credits_person ON track_credits(person_id, role);

CREATE INDEX IF NOT EXISTS edit_history_created
                        ON edit_history(created_at);

CREATE INDEX IF NOT EXISTS edit_history_library_kind
                        ON edit_history(library_id, object_kind, created_at);

CREATE INDEX IF NOT EXISTS edit_history_object
                        ON edit_history(library_id, object_kind, object_id, created_at DESC, id DESC);

CREATE INDEX IF NOT EXISTS episodes_by_podcast ON podcast_episodes(podcast_id, pub_date DESC);

CREATE INDEX IF NOT EXISTS errors_by_run ON scan_errors(run_id, id);

CREATE INDEX IF NOT EXISTS imports_by_hash ON imported_files(target_root, sha256);

CREATE INDEX IF NOT EXISTS intake_library_state ON intake_items(library_id, state, updated_at);

CREATE INDEX IF NOT EXISTS lastfm_work ON lastfm_outbox(status, next_attempt, created_at);

CREATE UNIQUE INDEX IF NOT EXISTS library_migration_active ON library_migrations(library_id) WHERE status IN ('queued','running');

CREATE UNIQUE INDEX IF NOT EXISTS library_migration_target ON library_migrations(target_root) WHERE status IN ('queued','running');

CREATE INDEX IF NOT EXISTS library_trash_album ON library_trash(library_id, album_id, created_at);

CREATE INDEX IF NOT EXISTS listening_recommendation_window ON listening_sessions(started_at,track_id,user_id);

CREATE INDEX IF NOT EXISTS listening_track ON listening_sessions(track_id);

CREATE INDEX IF NOT EXISTS lyric_lookup_active ON lyric_lookup_jobs(track_id) WHERE status IN ('queued','running');

CREATE INDEX IF NOT EXISTS lyric_scan_active_track ON lyric_scan_items(track_id) WHERE status='running';

CREATE INDEX IF NOT EXISTS lyric_scan_due ON lyric_scan_items(status,next_at);

CREATE INDEX IF NOT EXISTS oauth_clients_dynamic_created
    ON oauth_clients(registration_source, created_at);

CREATE INDEX IF NOT EXISTS oauth_clients_owner ON oauth_clients(owner_user_id, created_at DESC);

CREATE INDEX IF NOT EXISTS oauth_codes_expires ON oauth_codes(expires_at);

CREATE INDEX IF NOT EXISTS oauth_grants_client ON oauth_grants(client_id);

CREATE INDEX IF NOT EXISTS oauth_grants_user ON oauth_grants(user_id, created_at DESC);

CREATE INDEX IF NOT EXISTS oauth_refresh_expires ON oauth_refresh_tokens(expires_at);

CREATE INDEX IF NOT EXISTS oauth_refresh_grant ON oauth_refresh_tokens(grant_id);

CREATE UNIQUE INDEX IF NOT EXISTS one_active_library_job ON admin_jobs(library_id) WHERE status='running';

CREATE UNIQUE INDEX IF NOT EXISTS one_favorites_playlist ON playlists(user_id) WHERE kind='favorites';

CREATE INDEX IF NOT EXISTS playlists_owner ON playlists(user_id);

CREATE INDEX IF NOT EXISTS podcast_appearances ON podcast_episode_people(person_id, episode_id);

CREATE INDEX IF NOT EXISTS podcast_batch_hits ON podcast_episode_people(batch_id)
    WHERE batch_id IS NOT NULL;

CREATE INDEX IF NOT EXISTS podcast_catalog_programme ON podcast_user_catalog(podcast_id,user_id);

CREATE INDEX IF NOT EXISTS podcast_episode_favorites_episode
           ON podcast_episode_favorites(episode_id);

CREATE INDEX IF NOT EXISTS podcast_episode_favorites_user
           ON podcast_episode_favorites(user_id, created_at DESC);

CREATE INDEX IF NOT EXISTS podcast_leases_episode ON podcast_resource_leases(episode_id,expires_at);

CREATE INDEX IF NOT EXISTS podcast_refs_episode ON podcast_resource_refs(episode_id);

CREATE INDEX IF NOT EXISTS podcast_transcripts_pending ON podcast_episode_transcripts(updated_at DESC,episode_id) WHERE status='ready' AND review_scope!='complete';

CREATE INDEX IF NOT EXISTS podcasts_by_itunes_id ON podcasts(itunes_id) WHERE itunes_id IS NOT NULL;

CREATE INDEX IF NOT EXISTS podcasts_by_normalized_feed ON podcasts(feed_url_normalized);

CREATE INDEX IF NOT EXISTS podcasts_by_publisher ON podcasts(publisher_id);

CREATE INDEX IF NOT EXISTS podcasts_by_resolved_feed ON podcasts(resolved_feed_url_normalized);

CREATE UNIQUE INDEX IF NOT EXISTS provider_active_track ON provider_jobs(track_id) WHERE status IN ('queued','running');

CREATE INDEX IF NOT EXISTS provider_refresh_intents_updated
    ON provider_refresh_intents(updated_at);

CREATE INDEX IF NOT EXISTS provider_refresh_job ON provider_refresh_members(job_id);

CREATE INDEX IF NOT EXISTS provider_refresh_library
    ON provider_refresh_batches(library_id,created_at);

CREATE INDEX IF NOT EXISTS provider_work ON provider_jobs(status, next_attempt, created_at);

CREATE INDEX IF NOT EXISTS recommendation_feedback_tracks
    ON recommendation_feedback(user_id, library_id, track_id, action);

CREATE INDEX IF NOT EXISTS remote_cache_by_access
            ON remote_media_cache(collection, library_id, accessed_at);

CREATE UNIQUE INDEX IF NOT EXISTS remote_objects_by_file
            ON remote_media_objects(account_id, entity_kind, remote_file_id);

CREATE INDEX IF NOT EXISTS remote_objects_by_library ON remote_media_objects(collection, library_id);

CREATE INDEX IF NOT EXISTS sessions_by_expiry ON sessions(expires_at);

CREATE INDEX IF NOT EXISTS sessions_user_id ON sessions(user_id);

CREATE INDEX IF NOT EXISTS suggestions_job ON metadata_suggestions(job_id);

CREATE INDEX IF NOT EXISTS suggestions_track ON metadata_suggestions(track_id, status);

CREATE INDEX IF NOT EXISTS tracks_album ON tracks(library_id, album_id, status);

CREATE INDEX IF NOT EXISTS tracks_by_album ON tracks(album_id, status);

CREATE INDEX IF NOT EXISTS tracks_library_status ON tracks(library_id, status);

CREATE INDEX IF NOT EXISTS transcription_workers_owner
    ON transcription_workers(owner_user_id, revoked_at, created_at DESC);

CREATE TRIGGER IF NOT EXISTS agent_schedules_library_scope AFTER INSERT ON agent_schedules
            WHEN NEW.library_id IS NULL BEGIN UPDATE agent_schedules SET library_id=active_library() WHERE id=NEW.id; END;

CREATE TRIGGER IF NOT EXISTS agent_tasks_library_scope AFTER INSERT ON agent_tasks
            WHEN NEW.library_id IS NULL BEGIN UPDATE agent_tasks SET library_id=active_library() WHERE id=NEW.id; END;

CREATE TRIGGER IF NOT EXISTS books_metadata_revision AFTER UPDATE ON books
           WHEN NEW.metadata_version = OLD.metadata_version AND (
               NEW.title IS NOT OLD.title OR NEW.subtitle IS NOT OLD.subtitle
               OR NEW.authors_json IS NOT OLD.authors_json
               OR NEW.narrators_json IS NOT OLD.narrators_json
               OR NEW.series_name IS NOT OLD.series_name OR NEW.series_index IS NOT OLD.series_index
               OR NEW.publisher IS NOT OLD.publisher OR NEW.published_year IS NOT OLD.published_year
               OR NEW.language IS NOT OLD.language OR NEW.isbn10 IS NOT OLD.isbn10
               OR NEW.isbn13 IS NOT OLD.isbn13 OR NEW.description IS NOT OLD.description
               OR NEW.tags_json IS NOT OLD.tags_json OR NEW.cover_hash IS NOT OLD.cover_hash
               OR NEW.overrides_json IS NOT OLD.overrides_json
               OR NEW.locked_fields_json IS NOT OLD.locked_fields_json
           )
           BEGIN
               UPDATE books SET metadata_version=OLD.metadata_version+1 WHERE id=NEW.id;
           END;

CREATE TRIGGER IF NOT EXISTS loudness_analysis_library_owner AFTER INSERT ON loudness_analysis
            BEGIN INSERT OR REPLACE INTO library_job_owners(kind,id,user_id,library_id)
            SELECT 'loudness_analysis',NEW.track_id,active_user(),t.library_id FROM tracks t WHERE t.id=NEW.track_id; END;

CREATE TRIGGER IF NOT EXISTS lyric_lookup_jobs_library_owner AFTER INSERT ON lyric_lookup_jobs
            BEGIN INSERT OR REPLACE INTO library_job_owners(kind,id,user_id,library_id)
            SELECT 'lyric_lookup_jobs',NEW.id,active_user(),t.library_id FROM tracks t WHERE t.id=NEW.track_id; END;

CREATE TRIGGER IF NOT EXISTS lyric_scan_batches_library_owner
        AFTER INSERT ON lyric_scan_batches BEGIN
        INSERT OR REPLACE INTO library_job_owners(kind,id,user_id,library_id)
        VALUES ('lyric_scan_batches',NEW.id,active_user(),NEW.library_id); END;

CREATE TRIGGER IF NOT EXISTS provider_jobs_library_owner AFTER INSERT ON provider_jobs
            BEGIN INSERT OR REPLACE INTO library_job_owners(kind,id,user_id,library_id)
            SELECT 'provider_jobs',NEW.id,active_user(),t.library_id FROM tracks t WHERE t.id=NEW.track_id; END;

CREATE VIEW IF NOT EXISTS personal_tracks AS
SELECT t.id, t.library_id, t.path, t.title, t.title_sort, t.title_group, t.title_source, t.artists, t.album, t.album_artists,
    t.track_number, t.disc_number, t.duration_ms, t.format, t.sample_rate, t.channels,
    CASE WHEN t.has_cover OR EXISTS(SELECT 1 FROM artwork_choices a WHERE a.track_id=t.id AND a.filename IS NOT NULL)
    OR EXISTS(SELECT 1 FROM tracks sibling WHERE sibling.album_id=t.album_id AND sibling.id<>t.id AND sibling.status='available'
        AND (sibling.has_cover OR EXISTS(SELECT 1 FROM artwork_choices a WHERE a.track_id=sibling.id AND a.filename IS NOT NULL)))
    THEN 1 ELSE 0 END AS has_cover, t.size_bytes, t.mtime_ns, t.status, t.seen_run, t.search_text, t.album_id,
    t.extra, t.added_at, COALESCE(s.loved,0) AS loved, s.loved_at,
    COALESCE(s.play_count,0) AS play_count, COALESCE(s.listened_ms,0) AS listened_ms,
    s.last_played_at
FROM tracks t LEFT JOIN user_track_state s ON s.track_id=t.id AND s.user_id=active_user() WHERE library_visible(t.library_id);


-- Initial default rows
INSERT OR IGNORE INTO "agent_policy" ("id", "allowed_hosts", "allow_private") VALUES (1, '[]', 0);
INSERT OR IGNORE INTO "lyric_scan_settings" ("id", "default_profile", "low_seconds", "medium_seconds", "high_seconds", "version") VALUES (1, 'low', 10, 5, 2, 1);
INSERT OR IGNORE INTO "podcast_catalog_settings" ("id", "allow_user_subscriptions", "version") VALUES (1, 0, 1);
INSERT OR IGNORE INTO "podcast_resource_settings" ("id", "enabled", "retention_days", "version") VALUES (1, 0, 7, 1);
INSERT OR IGNORE INTO "podcast_search_settings" ("id", "regions", "filter_explicit", "version", "updated_at") VALUES (1, NULL, 0, 1, NULL);
INSERT OR IGNORE INTO "provider_settings" ("id", "enabled", "auto_new", "musicbrainz", "lastfm", "caa", "public_url", "proxy_mode", "version", "acoustid", "priority") VALUES (1, 0, 1, 1, 1, 1, '', 'environment', 1, 0, '["musicbrainz","lastfm"]');
INSERT OR IGNORE INTO "server_settings" ("id", "instance_id", "name", "connection_policy") VALUES (1, lower(hex(randomblob(16))), NULL, NULL);
INSERT OR IGNORE INTO "site_access" ("id", "enabled", "hosts", "version") VALUES (1, 0, '[]', 1);
INSERT OR IGNORE INTO "transcoding_settings" ("id", "retention_days", "max_size_mb", "max_concurrent", "version", "generation") VALUES (1, 7, 10240, 2, 1, 0);
INSERT OR IGNORE INTO "users" ("id", "username", "password_hash", "enabled", "version", "profile", "display_name", "email", "language") VALUES ('admin', 'admin', NULL, 1, 1, 'owner', '', '', 'auto');

PRAGMA user_version = 87;
