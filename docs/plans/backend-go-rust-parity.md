状态：已实施

# Go 与 Rust 后端补齐到 Python 现行功能

## 目标

把 `feat/backend-go`（Go + PostgreSQL）和 `feat/backend-rust`（Rust + SQLite）补齐到 Python 现行分支 `feat/pdf-ink-tools` 提交 `2e5a671e` 的功能完整度（schema 87，480 条路由），去掉占位实现，再用同口径的字段级对拍和 `k6` 基准重新对比三端。

## 基线

- 参照实现：只读 worktree `/home/yangzhao/develop/wildstring-pyref`（分离头指针 `2e5a671e`）。Python 与契约以此为准，不读主仓库工作区里未提交的改动。
- 规范清单：`target_routes.json`（480 条，含 WebSocket 与手工挂载路由）和 `sqlite_schema_v87.sql`（254 个对象），由 `Database.initialize()` 与 `create_app().openapi()` 直接导出。
- 相对 v0.9.1-rc.3 的新增：`/books/note-settings`、`/books/notes/search`、PDF `ink-notes`/`ink-pages`/`{page}/ink-note`、逐字稿 `reference`、`book_pdf_ink_notes` 与 `user_note_settings` 表、`book_pdf_ink.format` 列。

## 范围

### Rust

| 模块 | 内容 |
| --- | --- |
| `ws-core` | schema 87；补列式迁移引擎（对比实时表结构，补 `ALTER TABLE ADD COLUMN`、缺失表、索引，重建视图和触发器）；后台任务监督器 |
| `ws-agent` | OpenAI 兼容、Anthropic、Gemini 原生三种协议的真实流式调用；带工具循环的运行执行、事件持久化与重试；Telegram 投递；助手定时任务；`/api/v1/ai/discover` |
| `ws-music` | AAC 转码与缓存；元数据、概览、偏好、导入与扫描记录等处理函数从 `ws-server` 迁入并实现真实读写；外部推荐；自动导入监视；保留期清理 |
| `ws-providers` | WASM 插件宿主的 `http_fetch` 与 `search`/`lyrics` 调用；真实 MusicBrainz、CAA、AcoustID、Last.fm；歌词扫描任务；在线歌词与 `lyric-candidates`；Google Drive 真实 API |
| `ws-podcasts` | 定时刷新、自动下载、资源保留期清理、身份回填 |
| `ws-books` | schema 87 的 PDF 笔迹与笔记功能、逐字稿 `reference` 与对齐升级、书库监视 |

### Go

| 模块 | 内容 |
| --- | --- |
| 性能 | 纯 Go 读取音频时长，导入与扫描不再逐首调用 `ffprobe`；`pg_trgm` 检索索引；浏览索引缓存；5000 首压测通过 |
| 功能 | schema 87 与 12 条新增路由；`compute/workers` 的 `track_id` 契约；三个审阅工具接入助手 |
| 插件 | `wazero` 宿主 `http_fetch`；把网易云移植为 WASM v3 参考插件 |
| 迁移 | `wildstring-go import-sqlite`：从 Python SQLite（86、87）导入 PostgreSQL |

### 共用

- 插件 ABI v3：见 [`contracts/plugin-abi-v3.md`](../../contracts/plugin-abi-v3.md)。两端宿主实现同一份 ABI，并用同一个 `.wasm` 验收。
- 字段级对拍：`benchmarks/parity/` 对三端执行相同的请求序列，比较 JSON 键集合、类型和关键值；`k6` 门禁增加单曲字段集合检查。

## 验收

按 L3 跟踪：

1. Rust：`cargo fmt --check`、`cargo clippy -D warnings`、`cargo test --workspace` 全部通过。
2. Go：`gofmt`、`go vet`，以及连 PostgreSQL 16 的 `go test -race` 全部通过。
3. 路由：三端对 480 条路由逐条发请求，不能出现 404 或 405。
4. 对拍：Go 与 Rust 相对 Python 不能有键缺失；有意差异写入报告。
5. `k6`：36 首门禁四个目标全部通过，再跑 600 首和 5000 首两组基准。
6. Web：Playwright 分别连三端，走通登录、浏览、播放、书架和助手页面，逐张查看截图。

## 回滚

两端都在独立 worktree 和 Draft PR 里，不影响 `main` 与 Python 发行入口。删掉分支或关闭 PR 即可回滚。
