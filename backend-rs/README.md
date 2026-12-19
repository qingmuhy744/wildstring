# WildString Pure-Rust Backend (`backend-rs`)

Pure-Rust + SQLite (WAL) implementation of the WildString v0.9.1-rc.3 backend using Axum, Tokio, Rusqlite (bundled), Lofty, `fast_image_resize`, `wasmi`, and `poppler-utils`/`ffmpeg`/`fpcalc`. Zero Python and zero Node in the runtime container image.

## Workspace Layout

| Crate | Purpose |
| --- | --- |
| `ws-core` | Config, SQLite v86 WAL pool + UDFs (`active_user`/`active_library`/`library_visible`), scrypt auth, pinyin browse keys, `Server-Timing`, EventBus, Range/ETag helpers |
| `ws-media` | Pure-Rust audio tags (`lofty`), fast cover resize (`image` + `fast_image_resize`), `ffmpeg`/`ffprobe`/`fpcalc` wrappers, safe path containment |
| `ws-music` | Libraries, parallel importer/scanner, tracks/albums/artists, pinyin browse index, streaming, covers, favorites, playlists, listening, recommendations, loudness, transcoding, edit history, retention, lyrics alignment |
| `ws-podcasts` | Directory search, RSS/Atom, OPML, subscriptions, downloads/resources, queue, progress, speakers/people, transcription workers, compute batches/jobs |
| `ws-books` | Book libraries, EPUB (`zip`+`roxmltree`, 200k cap/dedup), TXT (`encoding_rs`), PDF (`poppler-utils`/`lopdf`), audiobooks, progress/chapter-progress, bookmarks, annotations, transcripts/recap |
| `ws-providers` | Metadata providers, Last.fm, lyric scans, pure-Rust WASM v3 (`wasmi`) + sandboxed native binary source plugins (legacy Python v2 rejected with `422`), remote storage, catalog gaps, diagnostics, server settings, site access, avatars |
| `ws-agent` | AI assistant connections/conversations/drafts/memories/tasks/schedules/notifications/Telegram, MCP Streamable HTTP (`/mcp`), OAuth 2.1, Cast Hub (SSE `/api/v1/events` + WS `/api/v1/cast/ws`) |
| `ws-server` | `wildstring-rs` binary (`serve`, `healthcheck`, `bench-db`, `import-music`), SPA serving, middleware stack |

## Commands

```bash
make rust-check
make rust-test
docker build -f deploy/Dockerfile.rust -t wildstring:rust-complete .
```
