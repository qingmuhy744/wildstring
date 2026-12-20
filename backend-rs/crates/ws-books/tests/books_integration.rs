use std::io::Write;
use std::path::Path;

use encoding_rs::GB18030;
use rusqlite::params;
use serde_json::{json, Value};
use ws_books::access::{sha256_hex, validate_sha256_segment};
use ws_books::epub::{parse_epub_file, parse_epub_with_limit};
use ws_books::pdf::safe_pdf_path;
use ws_books::txt::parse_txt_bytes;
use ws_core::{
    auth::{bootstrap_admin, new_session_token, token_hash},
    AppState, Config, Db,
};
use zip::write::SimpleFileOptions;
use zip::ZipWriter;

fn build_test_epub(path: &Path, duplicate_spine: bool, paragraphs_per_chapter: usize) {
    let file = std::fs::File::create(path).unwrap();
    let mut zip = ZipWriter::new(file);
    let opts = SimpleFileOptions::default();

    zip.start_file("mimetype", opts).unwrap();
    zip.write_all(b"application/epub+zip").unwrap();

    zip.start_file("META-INF/container.xml", opts).unwrap();
    zip.write_all(
        br#"<?xml version="1.0" encoding="UTF-8"?>
<container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
  <rootfiles>
    <rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/>
  </rootfiles>
</container>"#,
    )
    .unwrap();

    let extra_itemref = if duplicate_spine {
        r#"<itemref idref="ch1"/>"#
    } else {
        ""
    };
    zip.start_file("OEBPS/content.opf", opts).unwrap();
    zip.write_all(
        format!(
            r#"<?xml version="1.0" encoding="UTF-8"?>
<package xmlns="http://www.idpf.org/2007/opf" version="3.0">
  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
    <dc:title>Test Novel</dc:title>
    <dc:creator>Ada Lovelace</dc:creator>
    <dc:language>en</dc:language>
  </metadata>
  <manifest>
    <item id="ch1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
    <item id="ch2" href="ch2.xhtml" media-type="application/xhtml+xml"/>
  </manifest>
  <spine>
    <itemref idref="ch1"/>
    {extra_itemref}
    <itemref idref="ch2"/>
  </spine>
</package>"#
        )
        .as_bytes(),
    )
    .unwrap();

    for ch in 1..=2 {
        zip.start_file(format!("OEBPS/ch{ch}.xhtml"), opts).unwrap();
        let mut body = format!("<h1>Chapter {ch}</h1>");
        for p in 0..paragraphs_per_chapter {
            body.push_str(&format!("<p>Paragraph {p} in chapter {ch}.</p>"));
        }
        zip.write_all(
            format!(
                r#"<?xml version="1.0" encoding="UTF-8"?>
<html xmlns="http://www.w3.org/1999/xhtml"><head><title>Ch {ch}</title></head><body>{body}</body></html>"#
            )
            .as_bytes(),
        )
        .unwrap();
    }
    zip.finish().unwrap();
}

async fn start_test_server() -> (tempfile::TempDir, AppState, String, String) {
    let dir = tempfile::tempdir().unwrap();
    let music_dir = dir.path().join("music");
    std::fs::create_dir_all(&music_dir).unwrap();
    let config = Config::for_test(dir.path(), &music_dir);
    config.ensure_dirs().unwrap();
    let db = Db::open(config.db_path()).unwrap();
    bootstrap_admin(&db, "test-admin-password-123").unwrap();

    let token = new_session_token();
    let t_hash = token_hash(&token);
    db.write(|conn| {
        let admin_id: String = conn.query_row(
            "SELECT id FROM users WHERE profile = 'owner' LIMIT 1",
            [],
            |r| r.get(0),
        )?;
        let exp = ws_core::auth::now_unix() + 86_400;
        conn.execute(
            "INSERT INTO sessions (token_hash, expires_at, user_id, transport) \
             VALUES (?, ?, ?, 'http')",
            params![t_hash, exp, admin_id],
        )?;
        Ok(())
    })
    .unwrap();

    let state = AppState::new(config, db);
    let app = ws_books::router().with_state(state.clone());
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    tokio::spawn(async move {
        axum::serve(listener, app).await.unwrap();
    });
    let base_url = format!("http://{addr}");
    (dir, state, base_url, format!("wildstring_session={token}"))
}

#[test]
fn txt_parsing_utf8_and_gb18030() {
    let utf8_text = "第一章 开始\n第一段内容。\n\n第二章 继续\n第二段内容。";
    let parsed = parse_txt_bytes(utf8_text.as_bytes(), "Sample");
    assert_eq!(parsed.encoding, "utf-8");
    assert_eq!(parsed.chapters.len(), 2);
    assert_eq!(parsed.chapters[0].title, "第一章 开始");
    assert_eq!(parsed.chapters[1].title, "第二章 继续");

    let (gb_bytes, _, _) = GB18030.encode(utf8_text);
    let parsed_gb = parse_txt_bytes(&gb_bytes, "Sample");
    assert_eq!(parsed_gb.encoding, "gb18030");
    assert_eq!(parsed_gb.chapters.len(), 2);
    assert!(parsed_gb.chapters[0].blocks[1].text.contains("第一段"));
}

#[test]
fn epub_dedup_and_block_cap() {
    let dir = tempfile::tempdir().unwrap();
    let epub_path = dir.path().join("book.epub");
    build_test_epub(&epub_path, true, 5);

    let full = parse_epub_file(&epub_path, "Fallback").unwrap();
    assert_eq!(full.metadata.title.as_deref(), Some("Test Novel"));
    // Duplicate spine ref to ch1 must be deduplicated
    assert_eq!(full.chapters.len(), 2);
    assert_eq!(full.total_blocks, 12); // 2 * (1 h1 + 5 p)
    assert!(!full.truncated_by_block_cap);

    // Block cap enforcement
    let capped = parse_epub_with_limit(&epub_path, "Fallback", 4).unwrap();
    assert!(capped.truncated_by_block_cap);
    assert_eq!(capped.total_blocks, 4);
}

#[test]
fn pdf_safe_path_and_sha_validation() {
    let good_sha = sha256_hex(b"hello pdf");
    assert_eq!(validate_sha256_segment(&good_sha).unwrap(), good_sha);
    assert!(validate_sha256_segment("../etc/passwd").is_err());
    assert!(validate_sha256_segment("-h").is_err());
    assert!(validate_sha256_segment("abcd").is_err());
    assert!(safe_pdf_path(Path::new("/nonexistent/file.pdf")).is_err());
    assert!(safe_pdf_path(Path::new("-option.pdf")).is_err());
}

#[tokio::test]
async fn books_lifecycle_progress_bookmarks_annotations_and_streaming() {
    let (dir, state, base, cookie) = start_test_server().await;
    let client = reqwest::Client::new();

    // 1. Create book library with a TXT file in source root
    let src_dir = dir.path().join("src_books");
    std::fs::create_dir_all(&src_dir).unwrap();
    std::fs::write(
        src_dir.join("story.txt"),
        "Chapter 1 Intro\nHello world from Rust.\n\nChapter 2 End\nGoodbye world.",
    )
    .unwrap();

    let lib_resp = client
        .post(format!("{base}/api/v1/book-libraries"))
        .header("Cookie", &cookie)
        .json(&json!({
            "name": "Test Library",
            "source_roots": [src_dir.to_string_lossy()],
            "default_access": "all"
        }))
        .send()
        .await
        .unwrap();
    assert_eq!(lib_resp.status(), reqwest::StatusCode::CREATED);
    let lib: Value = lib_resp.json().await.unwrap();
    let lib_id = lib["id"].as_str().unwrap().to_string();
    assert_eq!(lib["name"], "Test Library");
    assert_eq!(lib["sources"].as_array().unwrap().len(), 1);

    // 2. Scan library
    let scan: Value = client
        .post(format!("{base}/api/v1/book-libraries/{lib_id}/scan"))
        .header("Cookie", &cookie)
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert_eq!(scan["status"], "completed");
    assert_eq!(scan["added_books"], 1);

    // 3. List books
    let list: Value = client
        .get(format!("{base}/api/v1/books"))
        .header("Cookie", &cookie)
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    let book_id = list["items"][0]["id"].as_str().unwrap().to_string();
    assert_eq!(list["has_more"], false);

    // 4. Ebook manifest & chapter content
    let manifest: Value = client
        .get(format!("{base}/api/v1/books/{book_id}/ebook/manifest"))
        .header("Cookie", &cookie)
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert_eq!(manifest["format"], "txt");
    assert_eq!(manifest["chapters"].as_array().unwrap().len(), 2);

    let ch0: Value = client
        .get(format!("{base}/api/v1/books/{book_id}/ebook/chapters/0"))
        .header("Cookie", &cookie)
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert_eq!(ch0["title"], "Chapter 1 Intro");

    // 5. Reading progress & chapter-progress
    let rp: Value = client
        .put(format!("{base}/api/v1/books/{book_id}/reading-progress"))
        .header("Cookie", &cookie)
        .json(&json!({
            "spine_index": 0,
            "block_index": 1,
            "char_offset": 5,
            "overall_ratio": 0.4,
            "reading_mode": "scroll"
        }))
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert_eq!(rp["version"], 1);

    let cp: Value = client
        .get(format!("{base}/api/v1/books/{book_id}/chapter-progress"))
        .header("Cookie", &cookie)
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert_eq!(cp["reading"].as_array().unwrap().len(), 1);

    // 6. Bookmarks CRUD
    let bm: Value = client
        .post(format!("{base}/api/v1/books/{book_id}/bookmarks"))
        .header("Cookie", &cookie)
        .json(&json!({ "kind": "ebook", "spine_index": 0, "block_index": 1, "note": "nice" }))
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    let bm_id = bm["id"].as_str().unwrap().to_string();

    let bm_upd: Value = client
        .put(format!("{base}/api/v1/books/{book_id}/bookmarks/{bm_id}"))
        .header("Cookie", &cookie)
        .json(&json!({ "note": "updated note" }))
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert_eq!(bm_upd["note"], "updated note");

    let bm_del = client
        .delete(format!("{base}/api/v1/books/{book_id}/bookmarks/{bm_id}"))
        .header("Cookie", &cookie)
        .send()
        .await
        .unwrap();
    assert!(bm_del.status().is_success());

    // 7. Annotations CRUD + color check
    let bad_ann = client
        .post(format!("{base}/api/v1/books/{book_id}/annotations"))
        .header("Cookie", &cookie)
        .json(&json!({
            "spine_index": 0,
            "start_block_index": 0,
            "start_char_offset": 0,
            "end_block_index": 0,
            "end_char_offset": 5,
            "selected_text": "Hello",
            "color": "neon_purple"
        }))
        .send()
        .await
        .unwrap();
    assert_eq!(bad_ann.status(), reqwest::StatusCode::UNPROCESSABLE_ENTITY);

    let ann: Value = client
        .post(format!("{base}/api/v1/books/{book_id}/annotations"))
        .header("Cookie", &cookie)
        .json(&json!({
            "spine_index": 0,
            "start_block_index": 0,
            "start_char_offset": 0,
            "end_block_index": 0,
            "end_char_offset": 5,
            "selected_text": "Hello",
            "color": "amber"
        }))
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    let ann_id = ann["id"].as_str().unwrap().to_string();
    let ann_del = client
        .delete(format!(
            "{base}/api/v1/books/{book_id}/annotations/{ann_id}"
        ))
        .header("Cookie", &cookie)
        .send()
        .await
        .unwrap();
    assert!(ann_del.status().is_success());

    // 8. Progress complete & delete
    let comp = client
        .post(format!("{base}/api/v1/books/{book_id}/progress/complete"))
        .header("Cookie", &cookie)
        .json(&json!({ "kind": "ebook", "completed": true }))
        .send()
        .await
        .unwrap();
    assert!(comp.status().is_success());

    let del_prog = client
        .delete(format!("{base}/api/v1/books/{book_id}/progress?kind=all"))
        .header("Cookie", &cookie)
        .send()
        .await
        .unwrap();
    assert!(del_prog.status().is_success());

    // 9. Audiobook Range streaming
    let audio_path = dir.path().join("sample.mp3");
    let audio_bytes: Vec<u8> = (0..1024).map(|i| (i % 256) as u8).collect();
    std::fs::write(&audio_path, &audio_bytes).unwrap();
    let sha = sha256_hex(&audio_bytes);
    state
        .db
        .write(|conn| {
            let now = ws_books::access::now_f64();
            conn.execute("UPDATE books SET has_audiobook = 1 WHERE id = ?", params![book_id])?;
            conn.execute(
                "INSERT INTO book_audiobooks (id, book_id, is_multi_file, total_duration_ms, chapter_count, total_bytes, codec_summary, created_at) \
                 VALUES (?, ?, 0, 10000, 1, 1024, 'mp3', ?)",
                params![ws_books::access::new_id(), book_id, now],
            )?;
            conn.execute(
                "INSERT INTO book_audiobook_files (book_id, file_index, managed_path, relative_name, duration_ms, codec, file_size, sha256, start_book_ms) \
                 VALUES (?, 0, ?, 'sample.mp3', 10000, 'mp3', 1024, ?, 0)",
                params![book_id, audio_path.to_string_lossy().into_owned(), sha],
            )?;
            conn.execute(
                "INSERT INTO book_audiobook_chapters (book_id, chapter_index, file_index, title, start_file_ms, end_file_ms, start_book_ms, duration_ms) \
                 VALUES (?, 0, 0, 'Part 1', 0, 10000, 0, 10000)",
                params![book_id],
            )?;
            Ok(())
        })
        .unwrap();

    let range_resp = client
        .get(format!(
            "{base}/api/v1/books/{book_id}/audiobook/files/0/stream"
        ))
        .header("Cookie", &cookie)
        .header("Range", "bytes=0-99")
        .send()
        .await
        .unwrap();
    assert_eq!(range_resp.status(), reqwest::StatusCode::PARTIAL_CONTENT);
    assert_eq!(range_resp.bytes().await.unwrap().len(), 100);

    let head_resp = client
        .head(format!(
            "{base}/api/v1/books/{book_id}/audiobook/files/0/stream"
        ))
        .header("Cookie", &cookie)
        .send()
        .await
        .unwrap();
    assert_eq!(head_resp.status(), reqwest::StatusCode::OK);
    assert_eq!(
        head_resp
            .headers()
            .get("content-length")
            .unwrap()
            .to_str()
            .unwrap(),
        "1024"
    );

    // 10. PDF ink PUT/GET + bad sha rejection (Schema 87 google_ink_v1)
    let good_sha = sha256_hex(b"pdf-doc");
    let pdf_book_id = ws_books::access::new_id();
    state
        .db
        .write(|conn| {
            let now = ws_books::access::now_f64();
            conn.execute(
                "INSERT INTO books (id, library_id, managed_dir, title, sort_title, has_ebook, created_at, updated_at) \
                 VALUES (?, ?, 'pdf-sample', 'PDF Sample', 'pdf sample', 1, ?, ?)",
                params![pdf_book_id, lib_id, now, now],
            )?;
            conn.execute(
                "INSERT INTO book_ebooks (id, book_id, format, managed_path, link_mode, file_size, sha256, spine_count, total_chars, cache_key, parsed_at) \
                 VALUES (?, ?, 'pdf', '/tmp/unused.pdf', 'managed_only', 7, ?, 2, 0, 'test-pdf', 0)",
                params![ws_books::access::new_id(), pdf_book_id, good_sha],
            )?;
            Ok(())
        })
        .unwrap();
    let bad_ink = client
        .get(format!(
            "{base}/api/v1/books/{pdf_book_id}/ebook/pdf/not-a-sha/0/ink"
        ))
        .header("Cookie", &cookie)
        .send()
        .await
        .unwrap();
    assert_eq!(bad_ink.status(), reqwest::StatusCode::BAD_REQUEST);

    let encoded_inputs =
        ws_books::ink_storage::encode_input_batch(&[(10.0, 20.0), (50.0, 60.0)], None, None)
            .unwrap();
    let ink_put: Value = client
        .put(format!(
            "{base}/api/v1/books/{pdf_book_id}/ebook/pdf/{good_sha}/0/ink"
        ))
        .header("Cookie", &cookie)
        .header("X-Wildstring-Client", "web")
        .json(&json!({
            "version": 0,
            "format": "google_ink_v1",
            "strokes": [{
                "tool": "pen",
                "family": "pressure_pen",
                "color": 0x112233,
                "size": 2.5,
                "epsilon": 0.05,
                "opacity": 1.0,
                "inputs": encoded_inputs,
            }]
        }))
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert_eq!(ink_put["version"], 1);
}
