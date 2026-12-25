状态：已实施

# 阅读「问 AI」分书历史会话、一次性通道与服务端托管电子书字体

## 目标

1. **阅读「问 AI」三条通道隔离**：
   - 全局「AI 助手」（`scope="assistant"`）：仅在主「AI 助手」页展示，不包含书籍伴读对话。
   - 本书「问 AI」历史（`scope="book"`, `book_id`）：仅在本书阅读器内展示与多端同步，重开默认续接最近一条，支持历史列表切换/删除/新建。
   - 一次性会话通道（`POST /api/v1/agent/reader/ask`）：无状态请求，不写入 `agent_conversations`、`agent_messages`、`agent_runs` 或 `agent_message_sources`，关闭阅读面板即销毁。
2. **服务端托管外部阅读字体**：
   - 管理员/有 `books:upload_ebook` 权限账号在 Web 或 Android 上传 `.ttf` / `.otf`（单文件 ≤ 30 MB），服务端做 SFNT 魔数与表目录校验并解析字体族名。
   - 全端同步轻量字体清单；Web 通过 `FontFace` 按需加载，Android 下载至独立持久目录并按 SHA-256 校验，清普通缓存不误删。

## 不碰的边界

- 不修改 PDF 固定版式光栅化文字（扫描版 / 内嵌字体 PDF 保持原样）。
- 不保留旧接口兼容双轨（1.0 前）；仅保留已有 `agent_conversations` 数据的 v87→v88 迁移与归属回填。
- 不修改 `AGENTS.md` / `DESIGN.md`；不推送远程；不触碰生产数据。

## 方案

- **数据库（`SCHEMA_VERSION = 88`）**：
  - `agent_conversations` 新增 `scope`（`'assistant' | 'book'`，默认 `'assistant'`）与 `book_id`（外键 `books(id) ON DELETE CASCADE`），建立 `(user_id, scope, book_id, updated_at DESC, id DESC)` 索引，并将已有含 `reader` 来源且目标书仍存在的会话回填为 `scope='book'`。
  - 新增 `reader_fonts` 表（`id`, `name`, `family`, `format`, `filename`, `sha256 UNIQUE`, `file_size`, `uploaded_by`, `created_at`）。
- **后端 API**：
  - `GET/DELETE /api/v1/agent/conversations` 支持 `scope`（默认 `assistant`）与 `book_id`；`POST /api/v1/agent/conversations` 校验 `(scope=='book') == bool(book_id)` 与书本读取权限；`_run_message` 强校验会话与 `reader` 通道一致性。
  - `POST /api/v1/agent/reader/ask` 复用 `recap.prepare` / `recap.answer` 并对客户端传入的最多 6 轮 `history` 按当前阅读位置做防剧透裁剪。
  - `GET /api/v1/reader-fonts`、`POST /api/v1/reader-fonts`、`DELETE /api/v1/reader-fonts/{id}`、`GET /api/v1/reader-fonts/{id}/file`（支持 `ETag` / `304` / `immutable`）。
- **Web 端**：`assistant.tsx` 支持 `scope=book` 历史抽屉、默认续接与「临时」开关；新增 `reader-fonts.tsx` 并接入 `book-reader.tsx` 与 `management.tsx`（书库与存储）；同步 `zh-CN.json` / `en.json`。
- **Android 端**：`ReadingCompanion.kt` 支持分书历史、续接、新建与「临时」开关；新增 `ReaderFontManager.kt` 持久缓存，接入 `BookReaderText.kt`、`BookshelfScreen.kt` 与 `SettingsScreen.kt`（存储）；同步 `values` / `values-zh-rCN`。

## 验收（L2）

- 后端 pytest：`test_reader_recap.py`、`test_reader_fonts.py`、`test_agent_pagination.py`、`test_combined_feature_migrations.py`。
- Web：`typecheck`、`build`、Playwright 桌面端 `assistant-playable-context.spec.ts` 与 `bookshelf.spec.ts` + 浅深主题截图视觉检查（含窄栏 960px）。
- Android：`BookReaderTextTest`、`:app:compileDebugAndroidTestKotlin`、`make android-ci`、`wildstring-pad` 浅深主题实机截图检查（排版弹窗、存储页字体组、问 AI 栏）。
- 全仓：`make check`、本地提交、发布 Dev Lab 与 Dev 1271 并做冷启动冒烟与新路由探活。

## 风险与回滚

- 已反查受影响测试：[历史测试](https://github.com/qingmuhy744/wildstring/blob/92bcd6a38a0652cae956850b60a5fe15a068d277/backend/tests/test_agent_pagination.py)（显式列插入 + 保持 1 参数 `conversations(actor)` 调用兼容 monkeypatch）、[历史测试](https://github.com/qingmuhy744/wildstring/blob/92bcd6a38a0652cae956850b60a5fe15a068d277/backend/tests/test_reader_recap.py)、`frontend/web/tests/assistant-playable-context.spec.ts`、`frontend/web/tests/bookshelf.spec.ts`、`frontend/android/app/src/test/java/com/wildstring/app/BookReaderTextTest.kt`。
- 迁移使用 `BEGIN IMMEDIATE` 幂等判断列是否存在；回滚只需切回旧代码并恢复迁移前数据库备份（或在开发测试库重新初始化）。
