"""Bookshelf tables installed together with the schema 57 storage columns."""

ANNOTATIONS = """CREATE TABLE IF NOT EXISTS book_annotations (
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
)"""
ANNOTATION_INDEX = (
    "CREATE INDEX IF NOT EXISTS book_annotations_by_user_book ON book_annotations(user_id,book_id)"
)

EBOOKS = """CREATE TABLE IF NOT EXISTS book_ebooks (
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
    )"""

TABLES = (
    """CREATE TABLE IF NOT EXISTS book_libraries (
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
    )""",
    """CREATE TABLE IF NOT EXISTS book_library_sources (
        library_id TEXT NOT NULL REFERENCES book_libraries(id) ON DELETE CASCADE,
        id TEXT NOT NULL,
        root TEXT NOT NULL,
        watch_enabled INTEGER NOT NULL DEFAULT 1 CHECK(watch_enabled IN (0,1)),
        PRIMARY KEY(library_id,id),
        UNIQUE(library_id,root)
    )""",
    """CREATE TABLE IF NOT EXISTS book_library_access (
        library_id TEXT NOT NULL REFERENCES book_libraries(id) ON DELETE CASCADE,
        user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
        granted_by TEXT REFERENCES users(id) ON DELETE SET NULL,
        created_at REAL NOT NULL,
        PRIMARY KEY(library_id,user_id)
    )""",
    """CREATE TABLE IF NOT EXISTS book_library_migrations (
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
    )""",
    """CREATE UNIQUE INDEX IF NOT EXISTS book_library_migration_active
        ON book_library_migrations(library_id) WHERE status IN ('queued','running')""",
    """CREATE UNIQUE INDEX IF NOT EXISTS book_library_migration_target
        ON book_library_migrations(target_root) WHERE status IN ('queued','running')""",
    """CREATE TABLE IF NOT EXISTS books (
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
    )""",
    """CREATE INDEX IF NOT EXISTS books_by_library_pair ON books(library_id,pair_key)""",
    EBOOKS,
    """CREATE TABLE IF NOT EXISTS book_ebook_chapters (
        book_id TEXT NOT NULL REFERENCES book_ebooks(book_id) ON DELETE CASCADE,
        spine_index INTEGER NOT NULL,
        href TEXT,
        title TEXT NOT NULL,
        level INTEGER NOT NULL,
        block_count INTEGER NOT NULL,
        char_count INTEGER NOT NULL,
        start_global_char INTEGER NOT NULL,
        PRIMARY KEY(book_id,spine_index)
    )""",
    """CREATE TABLE IF NOT EXISTS book_audiobooks (
        id TEXT PRIMARY KEY,
        book_id TEXT NOT NULL UNIQUE REFERENCES books(id) ON DELETE CASCADE,
        is_multi_file INTEGER NOT NULL CHECK(is_multi_file IN (0,1)),
        total_duration_ms INTEGER NOT NULL,
        chapter_count INTEGER NOT NULL,
        total_bytes INTEGER NOT NULL,
        codec_summary TEXT,
        created_at REAL NOT NULL
    )""",
    """CREATE TABLE IF NOT EXISTS book_audiobook_files (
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
    )""",
    """CREATE TABLE IF NOT EXISTS book_audiobook_chapters (
        book_id TEXT NOT NULL,
        chapter_index INTEGER NOT NULL,
        file_index INTEGER NOT NULL,
        title TEXT NOT NULL,
        start_file_ms INTEGER NOT NULL,
        end_file_ms INTEGER NOT NULL,
        start_book_ms INTEGER NOT NULL,
        duration_ms INTEGER NOT NULL,
        PRIMARY KEY(book_id,chapter_index),
        FOREIGN KEY(book_id,file_index) REFERENCES book_audiobook_files(book_id,file_index)
            ON DELETE CASCADE
    )""",
    """CREATE TABLE IF NOT EXISTS book_scan_jobs (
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
    )""",
    """CREATE TABLE IF NOT EXISTS book_reading_progress (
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
    )""",
    """CREATE TABLE IF NOT EXISTS book_listening_progress (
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
    )""",
    """CREATE TABLE IF NOT EXISTS book_bookmarks (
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
    )""",
    ANNOTATIONS,
    """CREATE INDEX IF NOT EXISTS book_bookmarks_by_user_book ON book_bookmarks(user_id,book_id)""",
    ANNOTATION_INDEX,
    """CREATE TABLE IF NOT EXISTS book_metadata_settings (
        id INTEGER PRIMARY KEY CHECK(id=1),
        itunes INTEGER NOT NULL DEFAULT 1 CHECK(itunes IN (0,1)),
        openlibrary INTEGER NOT NULL DEFAULT 1 CHECK(openlibrary IN (0,1)),
        google_books INTEGER NOT NULL DEFAULT 0 CHECK(google_books IN (0,1))
    )""",
)


def migrate_intake(db):
    db.execute("BEGIN IMMEDIATE")
    columns = {row[1] for row in db.execute("PRAGMA table_info(book_libraries)")}
    if "external_metadata_mode" not in columns:
        db.execute(
            """ALTER TABLE book_libraries ADD COLUMN external_metadata_mode TEXT NOT NULL
               DEFAULT 'sanitized' CHECK(external_metadata_mode IN ('off','sanitized'))"""
        )
    if "ignore_patterns_json" not in columns:
        db.execute(
            "ALTER TABLE book_libraries ADD COLUMN ignore_patterns_json TEXT NOT NULL DEFAULT '[]'"
        )
    db.execute(
        """CREATE TABLE IF NOT EXISTS book_scan_skipped_files (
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
        )"""
    )
    db.execute(
        """CREATE INDEX IF NOT EXISTS book_scan_skipped_by_library_status
           ON book_scan_skipped_files(library_id,status,book_id)"""
    )
    db.execute("PRAGMA user_version = 65")
    db.commit()


def migrate_audiobook_chapters(db):
    db.execute("BEGIN IMMEDIATE")
    columns = {row[1] for row in db.execute("PRAGMA table_info(book_audiobook_chapters)")}
    if "section_title" not in columns:
        db.execute("ALTER TABLE book_audiobook_chapters ADD COLUMN section_title TEXT")
    if "hidden" not in columns:
        db.execute(
            """ALTER TABLE book_audiobook_chapters ADD COLUMN hidden INTEGER NOT NULL
               DEFAULT 0 CHECK(hidden IN (0,1))"""
        )
    db.execute("PRAGMA user_version = 66")
    db.commit()


def migrate_book_metadata_version(db):
    db.execute("BEGIN IMMEDIATE")
    columns = {row[1] for row in db.execute("PRAGMA table_info(books)")}
    if "metadata_version" not in columns:
        db.execute("ALTER TABLE books ADD COLUMN metadata_version INTEGER NOT NULL DEFAULT 1")
    # Scan, repair, pairing and sidecar imports share the same revision rule.
    db.execute(
        """CREATE TRIGGER IF NOT EXISTS books_metadata_revision AFTER UPDATE ON books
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
           END"""
    )
    db.execute("PRAGMA user_version = 67")
    db.commit()


def migrate_book_rules(db):
    db.execute("BEGIN IMMEDIATE")
    if "book_rules_json" not in {row[1] for row in db.execute("PRAGMA table_info(book_libraries)")}:
        db.execute(
            "ALTER TABLE book_libraries ADD COLUMN book_rules_json TEXT NOT NULL DEFAULT '{}'"
        )
    if "series_origin" not in {row[1] for row in db.execute("PRAGMA table_info(books)")}:
        db.execute("""ALTER TABLE books ADD COLUMN series_origin TEXT NOT NULL DEFAULT 'scan'
                   CHECK(series_origin IN ('scan','sidecar','rule','manual'))""")
    db.execute("""UPDATE books SET series_origin='manual' WHERE series_origin='scan' AND
               (EXISTS (SELECT 1 FROM json_each(locked_fields_json) WHERE value IN ('series_name','series_index'))
                OR EXISTS (SELECT 1 FROM json_each(overrides_json) WHERE key IN ('series_name','series_index')))""")
    db.execute("PRAGMA user_version = 70")
    db.commit()


# Bind history to the user's carrier checkpoint. Its existing clear, pairing and
# removal paths then clear or move the history in the same transaction.
CHAPTER_HISTORY = """
BEGIN IMMEDIATE;
CREATE TABLE IF NOT EXISTS book_reading_history (
    user_id TEXT NOT NULL, book_id TEXT NOT NULL, spine_index INTEGER NOT NULL,
    cache_key TEXT NOT NULL, block_index INTEGER NOT NULL, char_offset INTEGER NOT NULL,
    fraction REAL NOT NULL, completed INTEGER NOT NULL, legacy INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY(user_id,book_id,spine_index),
    FOREIGN KEY(user_id,book_id) REFERENCES book_reading_progress(user_id,book_id)
        ON UPDATE CASCADE ON DELETE CASCADE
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
-- Only the actual checkpoint is known. Manual whole-book completion is not
-- evidence of a visit to the last chapter.
INSERT OR IGNORE INTO book_reading_history
    SELECT p.user_id,p.book_id,p.spine_index,COALESCE(e.cache_key,''),p.block_index,p.char_offset,
           MAX(0,MIN(1.0,(p.overall_ratio*e.total_chars-c.start_global_char)/MAX(1,c.char_count))),
           p.completed,1
    FROM book_reading_progress p JOIN book_ebooks e USING(book_id)
        JOIN book_ebook_chapters c USING(book_id,spine_index)
    WHERE p.session_id!='' OR p.completed=0;
INSERT OR IGNORE INTO book_listening_history
    SELECT p.user_id,p.book_id,f.sha256,f.relative_name,c.start_file_ms,c.end_file_ms,
           p.chapter_position_ms,p.chapter_position_ms>=c.duration_ms AND c.duration_ms>0,1
    FROM book_listening_progress p JOIN book_audiobook_chapters c USING(book_id,chapter_index)
        JOIN book_audiobook_files f USING(book_id,file_index)
    WHERE p.session_id!='' OR p.completed=0;
PRAGMA user_version = 79;
COMMIT;
"""


def migrate_pdf(db):
    # Rebuild only the parent table. Reusing book_id preserves all chapter references.
    db.execute("PRAGMA foreign_keys=OFF")
    try:
        db.execute("BEGIN IMMEDIATE")
        definition = db.execute(
            "SELECT sql FROM sqlite_master WHERE name='book_ebooks'"
        ).fetchone()[0]
        if "'pdf'" not in definition:
            db.execute(EBOOKS.replace("book_ebooks (", "book_ebooks_new ("))
            db.execute("INSERT INTO book_ebooks_new SELECT * FROM book_ebooks")
            db.execute("DROP TABLE book_ebooks")
            db.execute("ALTER TABLE book_ebooks_new RENAME TO book_ebooks")
        db.execute("""CREATE TABLE IF NOT EXISTS book_pdf_ink (
            book_id TEXT NOT NULL REFERENCES book_ebooks(book_id) ON DELETE CASCADE ON UPDATE CASCADE,
            user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
            sha256 TEXT NOT NULL, page INTEGER NOT NULL,
            strokes_json TEXT NOT NULL, version INTEGER NOT NULL,
            PRIMARY KEY(book_id,user_id,sha256,page)
        )""")
        db.execute("PRAGMA user_version=86")
        db.commit()
    finally:
        if db.in_transaction:
            db.rollback()
        db.execute("PRAGMA foreign_keys=ON")


def migrate_pdf_ink_v2(db):
    db.execute("BEGIN IMMEDIATE")
    columns = {row[1] for row in db.execute("PRAGMA table_info(book_pdf_ink)")}
    # Early JSON test strokes are intentionally cleared when moving to Google Ink format.
    if "format" not in columns:
        db.execute("DELETE FROM book_pdf_ink")
        db.execute(
            "ALTER TABLE book_pdf_ink ADD COLUMN format TEXT NOT NULL DEFAULT 'google_ink_v1'"
        )
    db.execute("""CREATE TABLE IF NOT EXISTS book_pdf_ink_notes (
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
    )""")
    db.execute(
        "CREATE INDEX IF NOT EXISTS book_pdf_ink_notes_by_user "
        "ON book_pdf_ink_notes(user_id,book_id)"
    )
    db.execute("""CREATE TABLE IF NOT EXISTS user_note_settings (
        user_id TEXT PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
        sync_recognized_notes INTEGER NOT NULL DEFAULT 0 CHECK(sync_recognized_notes IN (0,1)),
        allow_worker_note_processing INTEGER NOT NULL DEFAULT 0 CHECK(allow_worker_note_processing IN (0,1)),
        updated_at REAL NOT NULL
    )""")
    db.execute("PRAGMA user_version=87")
    db.commit()
