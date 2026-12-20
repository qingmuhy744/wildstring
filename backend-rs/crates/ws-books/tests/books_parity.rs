use std::collections::HashMap;
use std::path::Path;
use std::sync::Arc;

use axum::{routing::post, Json, Router};
use lopdf::content::{Content, Operation};
use lopdf::{dictionary, Document, Object, Stream, StringFormat};
use parking_lot::Mutex;
use rusqlite::params;
use serde_json::{json, Value};
use ws_books::access::{new_id, now_f64, sha256_file};
use ws_books::ink_storage::{decode_input_batch, encode_input_batch};
use ws_books::references::{align_chapter_blocks, locate, ChapterBlock, TranscriptSegment};
use ws_books::watch::run_watch_tick;
use ws_core::{
    auth::{bootstrap_admin, new_session_token, token_hash},
    AppState, Config, Db,
};

fn build_fixture_pdf(path: &Path) {
    let mut doc = Document::with_version("1.5");
    let pages_id = doc.new_object_id();
    let font_id = doc.add_object(dictionary! {
        "Type" => "Font",
        "Subtype" => "Type1",
        "BaseFont" => "Helvetica",
    });
    let resources_id = doc.add_object(dictionary! {
        "Font" => dictionary! {
            "F1" => font_id,
        },
    });

    let make_page = |doc: &mut Document, text: &str| {
        let content = Content {
            operations: vec![
                Operation::new("BT", vec![]),
                Operation::new("Tf", vec!["F1".into(), 12.into()]),
                Operation::new("Td", vec![72.into(), 720.into()]),
                Operation::new("Tj", vec![Object::string_literal(text)]),
                Operation::new("ET", vec![]),
            ],
        };
        let content_id = doc.add_object(Stream::new(dictionary! {}, content.encode().unwrap()));
        doc.add_object(dictionary! {
            "Type" => "Page",
            "Parent" => pages_id,
            "MediaBox" => vec![0.into(), 0.into(), 612.into(), 792.into()],
            "Resources" => resources_id,
            "Contents" => content_id,
        })
    };

    let page0 = make_page(&mut doc, "Hello Rust PDF World on page one");
    let page1 = make_page(&mut doc, "Second page contains quantum bookmark needle");

    let pages = dictionary! {
        "Type" => "Pages",
        "Kids" => vec![page0.into(), page1.into()],
        "Count" => 2,
    };
    doc.objects.insert(pages_id, Object::Dictionary(pages));

    // Nested outline: Chapter One -> Section 1.1 (page 1), Chapter Two (page 1)
    let outlines_id = doc.new_object_id();
    let item1_id = doc.new_object_id();
    let sub1_id = doc.new_object_id();
    let item2_id = doc.new_object_id();

    doc.objects.insert(
        sub1_id,
        Object::Dictionary(dictionary! {
            "Title" => Object::String(b"Section 1.1".to_vec(), StringFormat::Literal),
            "Parent" => item1_id,
            "Dest" => vec![page0.into(), Object::Name(b"Fit".to_vec())],
        }),
    );
    doc.objects.insert(
        item1_id,
        Object::Dictionary(dictionary! {
            "Title" => Object::String(b"Chapter One".to_vec(), StringFormat::Literal),
            "Parent" => outlines_id,
            "Next" => item2_id,
            "First" => sub1_id,
            "Last" => sub1_id,
            "Count" => 1,
            "Dest" => vec![page0.into(), Object::Name(b"Fit".to_vec())],
        }),
    );
    doc.objects.insert(
        item2_id,
        Object::Dictionary(dictionary! {
            "Title" => Object::String(b"Chapter Two".to_vec(), StringFormat::Literal),
            "Parent" => outlines_id,
            "Prev" => item1_id,
            "A" => dictionary! {
                "S" => Object::Name(b"GoTo".to_vec()),
                "D" => vec![page1.into(), Object::Name(b"Fit".to_vec())],
            },
        }),
    );
    doc.objects.insert(
        outlines_id,
        Object::Dictionary(dictionary! {
            "Type" => "Outlines",
            "First" => item1_id,
            "Last" => item2_id,
            "Count" => 3,
        }),
    );

    let catalog_id = doc.add_object(dictionary! {
        "Type" => "Catalog",
        "Pages" => pages_id,
        "Outlines" => outlines_id,
    });
    doc.trailer.set("Root", catalog_id);
    doc.save(path).unwrap();
}

async fn start_server_with_users() -> (
    tempfile::TempDir,
    AppState,
    String,
    String,
    String,
    String,
    String,
) {
    let dir = tempfile::tempdir().unwrap();
    let music_dir = dir.path().join("music");
    std::fs::create_dir_all(&music_dir).unwrap();
    let config = Config::for_test(dir.path(), &music_dir);
    config.ensure_dirs().unwrap();
    let db = Db::open(config.db_path()).unwrap();
    bootstrap_admin(&db, "test-admin-password-123").unwrap();

    let owner_tok = new_session_token();
    let listener_tok = new_session_token();
    let listener_id = new_id();
    let owner_id: String = db
        .write(|conn| {
            let oid: String =
                conn.query_row("SELECT id FROM users WHERE profile = 'owner' LIMIT 1", [], |r| r.get(0))?;
            let exp = ws_core::auth::now_unix() + 86_400;
            conn.execute(
                "INSERT INTO sessions (token_hash, expires_at, user_id, transport) VALUES (?, ?, ?, 'http')",
                params![token_hash(&owner_tok), exp, oid],
            )?;
            conn.execute(
                "INSERT INTO users (id, username, profile, password_hash, enabled, version, display_name, email, language) \
                 VALUES (?, 'reader', 'listener', 'x:y', 1, 1, 'Reader', '', 'zh')",
                params![listener_id],
            )?;
            conn.execute(
                "INSERT INTO sessions (token_hash, expires_at, user_id, transport) VALUES (?, ?, ?, 'http')",
                params![token_hash(&listener_tok), exp, listener_id],
            )?;
            Ok(oid)
        })
        .unwrap();

    let state = AppState::new(config, db);
    let app = ws_books::router().with_state(state.clone());
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    tokio::spawn(async move {
        axum::serve(listener, app).await.unwrap();
    });
    (
        dir,
        state,
        format!("http://{addr}"),
        format!("wildstring_session={owner_tok}"),
        format!("wildstring_session={listener_tok}"),
        owner_id,
        listener_id,
    )
}

#[test]
fn google_ink_codec_round_trip_and_bounds() {
    let pts = vec![(12.5, 34.25), (100.0, 200.75), (450.2, 600.1)];
    let prs = vec![0.2, 0.75, 0.9];
    let encoded = encode_input_batch(&pts, Some(&prs), None).unwrap();
    let decoded = decode_input_batch(&encoded).unwrap();
    assert_eq!(decoded.len(), 3);
    for i in 0..3 {
        assert!((decoded[i].0 - pts[i].0).abs() < 0.02);
        assert!((decoded[i].1 - pts[i].1).abs() < 0.02);
        assert!((decoded[i].2 - prs[i]).abs() < 0.01);
    }

    assert!(decode_input_batch("not!valid!b64").is_err());
    let oob = encode_input_batch(&[(9999.0, 10.0)], None, None).unwrap();
    assert!(decode_input_batch(&oob).is_err());
}

#[test]
fn reference_aligner_exact_and_fuzzy() {
    let chapters = vec![
        (
            0usize,
            vec![
                ChapterBlock {
                    block_index: 0,
                    text: "春风吹过江南的石桥，柳枝轻轻垂在水面上。".to_string(),
                },
                ChapterBlock {
                    block_index: 1,
                    text: "少年背着行囊走过青石板路，听见远处传来钟声。".to_string(),
                },
            ],
        ),
        (
            1usize,
            vec![
                ChapterBlock {
                    block_index: 0,
                    text: "夜色降临时客栈里点起了红灯笼，旅人们纷纷坐下喝茶。".to_string(),
                },
                ChapterBlock {
                    block_index: 1,
                    text: "掌柜拿着账本低声算着今天的收入，门外突然刮起了大风。".to_string(),
                },
            ],
        ),
    ];

    let exact_segs = vec![
        TranscriptSegment {
            start: 0.0,
            end: 3.0,
            text: "春风吹过江南的石桥，柳枝轻轻垂在水面上。".to_string(),
        },
        TranscriptSegment {
            start: 3.0,
            end: 6.0,
            text: "少年背着行囊走过青石板路，听见远处传来钟声。".to_string(),
        },
    ];
    let res = locate(&exact_segs, &chapters);
    assert_eq!(res["status"], "matched");
    assert_eq!(res["range"], json!([0, 0]));
    let anchors = align_chapter_blocks(&exact_segs, &chapters[0].1);
    assert_eq!(anchors.len(), 2);
    assert_eq!(anchors[0]["block_index"], 0);
    assert_eq!(anchors[1]["block_index"], 1);

    // Typo-heavy ASR triggers stage-2 fuzzy matcher
    let fuzzy_segs = vec![
        TranscriptSegment {
            start: 0.0,
            end: 4.0,
            text: "夜色降临时客栈里点起了红灯笼，旅人们纷纷作下喝茶。".to_string(),
        },
        TranscriptSegment {
            start: 4.0,
            end: 8.0,
            text: "掌柜拿着账本低声算着今天的收如，门外突然刮起了大凤。".to_string(),
        },
    ];
    let fuzzy_res = locate(&fuzzy_segs, &chapters);
    assert_eq!(fuzzy_res["status"], "matched");
    assert_eq!(fuzzy_res["range"], json!([1, 1]));
}

#[tokio::test]
async fn pdf_outline_search_ink_notes_and_permissions() {
    let (dir, state, base, owner_cookie, listener_cookie, _owner_id, _listener_id) =
        start_server_with_users().await;
    let client = reqwest::Client::new();

    // 1. Create restricted library (owner only) and seed a real 2-page PDF
    let lib_id = new_id();
    let book_id = new_id();
    let managed_root = dir.path().join("books_lib");
    let pdf_path = managed_root.join("sample").join("fixture.pdf");
    std::fs::create_dir_all(pdf_path.parent().unwrap()).unwrap();
    build_fixture_pdf(&pdf_path);
    let pdf_sha = sha256_file(&pdf_path).unwrap();
    let file_size = std::fs::metadata(&pdf_path).unwrap().len() as i64;
    let now = now_f64();

    state
        .db
        .write(|conn| {
            conn.execute(
                "INSERT INTO book_libraries (id, name, managed_root, storage_mode, storage_backend, default_access, created_at, updated_at) \
                 VALUES (?, 'Private PDF', ?, 'copy', 'local', 'restricted', ?, ?)",
                params![lib_id, managed_root.to_string_lossy().into_owned(), now, now],
            )?;
            conn.execute(
                "INSERT INTO books (id, library_id, managed_dir, title, sort_title, has_ebook, created_at, updated_at) \
                 VALUES (?, ?, 'sample', 'Fixture PDF', 'fixture pdf', 1, ?, ?)",
                params![book_id, lib_id, now, now],
            )?;
            conn.execute(
                "INSERT INTO book_ebooks (id, book_id, format, managed_path, link_mode, file_size, sha256, spine_count, total_chars, cache_key, parsed_at) \
                 VALUES (?, ?, 'pdf', ?, 'managed_only', ?, ?, 2, 0, 'pdf-fix-1', ?)",
                params![new_id(), book_id, pdf_path.to_string_lossy().into_owned(), file_size, pdf_sha, now],
            )?;
            Ok(())
        })
        .unwrap();

    // 2. Real PDF outline extraction
    let outline: Value = client
        .get(format!(
            "{base}/api/v1/books/{book_id}/ebook/pdf/{pdf_sha}/outline"
        ))
        .header("Cookie", &owner_cookie)
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    let arr = outline.as_array().expect("outline should be JSON array");
    assert_eq!(arr.len(), 3);
    assert_eq!(arr[0]["title"], "Chapter One");
    assert_eq!(arr[0]["level"], 0);
    assert_eq!(arr[0]["spine_index"], 0);
    assert_eq!(arr[1]["title"], "Section 1.1");
    assert_eq!(arr[1]["level"], 1);
    assert_eq!(arr[2]["title"], "Chapter Two");
    assert_eq!(arr[2]["spine_index"], 1);

    // 3. Real PDF search + disk text cache
    let search: Value = client
        .get(format!(
            "{base}/api/v1/books/{book_id}/ebook/pdf/{pdf_sha}/search?q=quantum"
        ))
        .header("Cookie", &owner_cookie)
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    let hits = search["items"].as_array().unwrap();
    assert_eq!(hits.len(), 1);
    assert_eq!(hits[0]["page"], 1);
    assert!(hits[0]["excerpt"].as_str().unwrap().contains("quantum"));
    let cache_file = state
        .config
        .data_dir
        .join("book_cache")
        .join("pdf-text")
        .join(format!("{pdf_sha}.json"));
    assert!(cache_file.is_file());

    // 4. Ink permissions & client header check
    let stroke_inputs =
        encode_input_batch(&[(20.0, 30.0), (80.0, 90.0)], Some(&[0.4, 0.8]), None).unwrap();
    let no_client = client
        .put(format!(
            "{base}/api/v1/books/{book_id}/ebook/pdf/{pdf_sha}/0/ink"
        ))
        .header("Cookie", &owner_cookie)
        .json(&json!({ "version": 0, "format": "google_ink_v1", "strokes": [] }))
        .send()
        .await
        .unwrap();
    assert_eq!(no_client.status(), reqwest::StatusCode::FORBIDDEN);

    let listener_blocked = client
        .get(format!(
            "{base}/api/v1/books/{book_id}/ebook/pdf/{pdf_sha}/0/ink"
        ))
        .header("Cookie", &listener_cookie)
        .send()
        .await
        .unwrap();
    assert_eq!(listener_blocked.status(), reqwest::StatusCode::NOT_FOUND);

    // 5. Save ink, verify format column, include_geometry, conflict, ink-pages
    let save_ink: Value = client
        .put(format!(
            "{base}/api/v1/books/{book_id}/ebook/pdf/{pdf_sha}/0/ink"
        ))
        .header("Cookie", &owner_cookie)
        .header("X-Wildstring-Client", "web")
        .json(&json!({
            "version": 0,
            "format": "google_ink_v1",
            "strokes": [{
                "tool": "pen",
                "family": "pressure_pen",
                "color": 0x0000FF,
                "size": 3.0,
                "epsilon": 0.05,
                "opacity": 1.0,
                "inputs": stroke_inputs,
            }]
        }))
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert_eq!(save_ink["version"], 1);

    let conflict = client
        .put(format!(
            "{base}/api/v1/books/{book_id}/ebook/pdf/{pdf_sha}/0/ink"
        ))
        .header("Cookie", &owner_cookie)
        .header("X-Wildstring-Client", "web")
        .json(&json!({ "version": 0, "format": "google_ink_v1", "strokes": [] }))
        .send()
        .await
        .unwrap();
    assert_eq!(conflict.status(), reqwest::StatusCode::CONFLICT);

    let loaded_ink: Value = client
        .get(format!(
            "{base}/api/v1/books/{book_id}/ebook/pdf/{pdf_sha}/0/ink?include_geometry=true"
        ))
        .header("Cookie", &owner_cookie)
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert_eq!(loaded_ink["format"], "google_ink_v1");
    assert_eq!(loaded_ink["version"], 1);
    assert_eq!(
        loaded_ink["strokes"][0]["points"].as_array().unwrap().len(),
        2
    );

    let ink_pages: Value = client
        .get(format!(
            "{base}/api/v1/books/{book_id}/ebook/pdf/{pdf_sha}/ink-pages"
        ))
        .header("Cookie", &owner_cookie)
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert_eq!(ink_pages, json!([{ "page": 0, "version": 1, "count": 1 }]));

    // 6. Note settings default false -> auto ink-note returns 403
    let defaults: Value = client
        .get(format!("{base}/api/v1/books/note-settings"))
        .header("Cookie", &owner_cookie)
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert_eq!(
        defaults,
        json!({ "sync_recognized_notes": false, "allow_worker_note_processing": false })
    );

    let auto_denied = client
        .put(format!(
            "{base}/api/v1/books/{book_id}/ebook/pdf/{pdf_sha}/0/ink-note"
        ))
        .header("Cookie", &owner_cookie)
        .header("X-Wildstring-Client", "web")
        .json(&json!({
            "ink_version": 1,
            "language": "en-US",
            "mode": "auto",
            "text": "quantum handwritten note",
            "bboxes": [[0.1, 0.2, 0.4, 0.3]]
        }))
        .send()
        .await
        .unwrap();
    assert_eq!(auto_denied.status(), reqwest::StatusCode::FORBIDDEN);

    // Enable sync_recognized_notes, verify extra field rejection
    let bad_settings = client
        .put(format!("{base}/api/v1/books/note-settings"))
        .header("Cookie", &owner_cookie)
        .header("X-Wildstring-Client", "web")
        .json(&json!({ "sync_recognized_notes": true, "allow_worker_note_processing": false, "extra": 1 }))
        .send()
        .await
        .unwrap();
    assert_eq!(
        bad_settings.status(),
        reqwest::StatusCode::UNPROCESSABLE_ENTITY
    );

    let enabled: Value = client
        .put(format!("{base}/api/v1/books/note-settings"))
        .header("Cookie", &owner_cookie)
        .header("X-Wildstring-Client", "web")
        .json(&json!({ "sync_recognized_notes": true, "allow_worker_note_processing": false }))
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert_eq!(enabled["sync_recognized_notes"], true);

    let note_auto: Value = client
        .put(format!(
            "{base}/api/v1/books/{book_id}/ebook/pdf/{pdf_sha}/0/ink-note"
        ))
        .header("Cookie", &owner_cookie)
        .header("X-Wildstring-Client", "web")
        .json(&json!({
            "ink_version": 1,
            "language": "en-US",
            "mode": "auto",
            "text": "quantum handwritten auto",
            "bboxes": [[0.1, 0.2, 0.4, 0.3]]
        }))
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert_eq!(note_auto["effective_text"], "quantum handwritten auto");
    assert_eq!(note_auto["edited"], false);

    // Manual override preserved across subsequent auto update
    let note_manual: Value = client
        .put(format!(
            "{base}/api/v1/books/{book_id}/ebook/pdf/{pdf_sha}/0/ink-note"
        ))
        .header("Cookie", &owner_cookie)
        .header("X-Wildstring-Client", "web")
        .json(&json!({
            "ink_version": 1,
            "language": "en-US",
            "mode": "manual",
            "text": "quantum handwritten corrected"
        }))
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert_eq!(note_manual["edited"], true);
    assert_eq!(
        note_manual["effective_text"],
        "quantum handwritten corrected"
    );

    let note_auto2: Value = client
        .put(format!(
            "{base}/api/v1/books/{book_id}/ebook/pdf/{pdf_sha}/0/ink-note"
        ))
        .header("Cookie", &owner_cookie)
        .header("X-Wildstring-Client", "web")
        .json(&json!({
            "ink_version": 1,
            "language": "en-US",
            "mode": "auto",
            "text": "new auto text"
        }))
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert_eq!(note_auto2["recognized_text"], "new auto text");
    assert_eq!(
        note_auto2["effective_text"],
        "quantum handwritten corrected"
    );

    // 7. Cross-book note search finds pdf_ink, enforces library visibility & escapes wildcards
    let search_notes: Value = client
        .get(format!("{base}/api/v1/books/notes/search?q=corrected"))
        .header("Cookie", &owner_cookie)
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert_eq!(search_notes["total"], 1);
    assert_eq!(search_notes["semantic_available"], false);
    assert_eq!(search_notes["items"][0]["kind"], "pdf_ink");
    assert_eq!(search_notes["items"][0]["edited"], true);

    let wildcard_miss: Value = client
        .get(format!("{base}/api/v1/books/notes/search?q=%25"))
        .header("Cookie", &owner_cookie)
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert_eq!(wildcard_miss["total"], 0);

    let listener_search_lib = client
        .get(format!(
            "{base}/api/v1/books/notes/search?q=corrected&library_id={lib_id}"
        ))
        .header("Cookie", &listener_cookie)
        .send()
        .await
        .unwrap();
    assert_eq!(listener_search_lib.status(), reqwest::StatusCode::NOT_FOUND);

    // 8. ink-notes list & clearing strokes removes ink-pages + ink-notes
    let ink_notes: Value = client
        .get(format!(
            "{base}/api/v1/books/{book_id}/ebook/pdf/{pdf_sha}/ink-notes"
        ))
        .header("Cookie", &owner_cookie)
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert_eq!(ink_notes["items"].as_array().unwrap().len(), 1);

    let clear = client
        .put(format!(
            "{base}/api/v1/books/{book_id}/ebook/pdf/{pdf_sha}/0/ink"
        ))
        .header("Cookie", &owner_cookie)
        .header("X-Wildstring-Client", "web")
        .json(&json!({ "version": 1, "format": "google_ink_v1", "strokes": [] }))
        .send()
        .await
        .unwrap();
    assert_eq!(clear.status(), reqwest::StatusCode::OK);

    let ink_pages_after: Value = client
        .get(format!(
            "{base}/api/v1/books/{book_id}/ebook/pdf/{pdf_sha}/ink-pages"
        ))
        .header("Cookie", &owner_cookie)
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert_eq!(ink_pages_after, json!([]));

    let ink_notes_after: Value = client
        .get(format!(
            "{base}/api/v1/books/{book_id}/ebook/pdf/{pdf_sha}/ink-notes"
        ))
        .header("Cookie", &owner_cookie)
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert_eq!(ink_notes_after["items"], json!([]));

    // 9. Delete ink-note returns 204
    let del_note = client
        .delete(format!(
            "{base}/api/v1/books/{book_id}/ebook/pdf/{pdf_sha}/0/ink-note"
        ))
        .header("Cookie", &owner_cookie)
        .header("X-Wildstring-Client", "web")
        .send()
        .await
        .unwrap();
    assert_eq!(del_note.status(), reqwest::StatusCode::NO_CONTENT);
}

#[tokio::test]
async fn transcript_reference_recap_and_watch_scan() {
    let (dir, state, base, owner_cookie, _listener_cookie, owner_id, _listener_id) =
        start_server_with_users().await;
    let client = reqwest::Client::new();

    // Start local mock OpenAI chat/completions server
    let mock_app = Router::new().route(
        "/v1/chat/completions",
        post(|| async {
            Json(json!({
                "choices": [{
                    "message": {
                        "content": "旅人背着行囊走进江南石桥上的客栈 [1]。"
                    }
                }]
            }))
        }),
    );
    let mock_listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let mock_addr = mock_listener.local_addr().unwrap();
    tokio::spawn(async move {
        axum::serve(mock_listener, mock_app).await.unwrap();
    });

    // Seed watched source dir & verify watch tick imports the TXT file automatically
    let lib_id = new_id();
    let watched_src = dir.path().join("watched");
    let managed_root = dir.path().join("books_watch");
    std::fs::create_dir_all(&watched_src).unwrap();
    std::fs::write(
        watched_src.join("novel.txt"),
        "第一章 石桥\n春风吹过江南的石桥，柳枝轻轻垂在水面上。\n少年背着行囊走过青石板路，听见远处传来钟声。\n",
    )
    .unwrap();
    let now = now_f64();
    state
        .db
        .write(|conn| {
            conn.execute(
                "INSERT INTO book_libraries (id, name, managed_root, storage_mode, storage_backend, default_access, created_at, updated_at) \
                 VALUES (?, 'Watch Lib', ?, 'copy', 'local', 'all', ?, ?)",
                params![lib_id, managed_root.to_string_lossy().into_owned(), now, now],
            )?;
            conn.execute(
                "INSERT INTO book_library_sources (library_id, id, root, watch_enabled) VALUES (?, ?, ?, 1)",
                params![lib_id, new_id(), watched_src.to_string_lossy().into_owned()],
            )?;
            Ok(())
        })
        .unwrap();

    let mut snaps = HashMap::new();
    let busy = Arc::new(Mutex::new(std::collections::HashSet::new()));
    let scanned_libs = run_watch_tick(&state, &mut snaps, &busy);
    assert_eq!(scanned_libs, 1);
    assert_eq!(run_watch_tick(&state, &mut snaps, &busy), 0);

    // Attach audiobook chapter + completed transcript + LLM connection
    let conn_id = new_id();
    let book_id: String = state
        .db
        .read_conn()
        .unwrap()
        .query_row(
            "SELECT id FROM books WHERE library_id = ? LIMIT 1",
            params![lib_id],
            |r| r.get(0),
        )
        .unwrap();
    let sig_json = json!({
        "sha256": "abc123",
        "start_file_ms": 0,
        "end_file_ms": 60000,
        "content_mode": "audiobook"
    });
    let result_json = json!({
        "raw": [
            { "start": 0.0, "end": 4.0, "text": "春风吹过江南的石桥，柳枝轻轻垂在水面上。" },
            { "start": 4.0, "end": 8.0, "text": "少年背着行囊走过青石板路，听见远处传来钟声。" }
        ]
    });
    let ts_iso = chrono::Utc::now().to_rfc3339();
    state
        .db
        .write(|conn| {
            conn.execute("UPDATE books SET has_audiobook = 1 WHERE id = ?", params![book_id])?;
            conn.execute(
                "INSERT INTO book_audiobooks (id, book_id, is_multi_file, total_duration_ms, chapter_count, total_bytes, codec_summary, created_at) \
                 VALUES (?, ?, 0, 60000, 1, 1000, 'mp3', ?)",
                params![new_id(), book_id, now],
            )?;
            conn.execute(
                "INSERT INTO book_audiobook_files (book_id, file_index, managed_path, relative_name, duration_ms, codec, file_size, sha256, start_book_ms) \
                 VALUES (?, 0, '/tmp/ch0.mp3', 'ch0.mp3', 60000, 'mp3', 1000, 'abc123', 0)",
                params![book_id],
            )?;
            conn.execute(
                "INSERT INTO book_audiobook_chapters (book_id, chapter_index, file_index, title, start_file_ms, end_file_ms, start_book_ms, duration_ms) \
                 VALUES (?, 0, 0, 'Ch 1', 0, 60000, 0, 60000)",
                params![book_id],
            )?;
            conn.execute(
                "INSERT INTO compute_jobs (id, book_id, chapter_index, requested_by_user_id, job_type, status, stage, progress_chunk, total_chunks, version, extra_options_json, result_json, created_at, updated_at) \
                 VALUES (?, ?, 0, ?, 'transcribe', 'completed', 'done', 1, 1, 1, ?, ?, ?, ?)",
                params![new_id(), book_id, owner_id, sig_json.to_string(), result_json.to_string(), ts_iso, ts_iso],
            )?;
            conn.execute(
                "INSERT INTO agent_connections (id, user_id, name, scope, base_url, model, timeout, enabled, daily_call_budget, options, created_at) \
                 VALUES (?, ?, 'Mock LLM', 'user', ?, 'mock-1', 15, 1, 100, '{\"protocol\":\"openai\"}', ?)",
                params![conn_id, owner_id, format!("http://{mock_addr}/v1"), ts_iso],
            )?;
            Ok(())
        })
        .unwrap();

    let ref_resp: Value = client
        .get(format!(
            "{base}/api/v1/books/{book_id}/audiobook/transcripts/0/reference"
        ))
        .header("Cookie", &owner_cookie)
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert_eq!(ref_resp["status"], "matched");
    assert_eq!(ref_resp["aligned_spine"], 0);
    assert!(!ref_resp["paragraph_anchors"].as_array().unwrap().is_empty());

    let recap_resp: Value = client
        .post(format!("{base}/api/v1/books/{book_id}/audiobook/recap"))
        .header("Cookie", &owner_cookie)
        .header("X-Wildstring-Client", "web")
        .json(&json!({
            "chapter_index": 0,
            "position_ms": 10000,
            "connection_id": conn_id,
            "locale": "zh"
        }))
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert_eq!(recap_resp["summary"], "旅人背着行囊走进江南石桥上的客栈。");
    assert_eq!(recap_resp["passages"].as_array().unwrap().len(), 1);
}
