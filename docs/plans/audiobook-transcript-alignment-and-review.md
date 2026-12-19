状态：已实施

# 有声书逐字稿对齐、校订与权限统一方案

## 背景与目标

1. **真实 Streamable HTTP `/mcp` 端到端验证**：在隔离本地临时实例上走正规 `Settings(admin_password=...)` → `/api/v1/auth/login` → `POST /api/v1/agent/credentials` 流程，验证 `get_book_detail`（逐字稿分页 + 跨书参考匹配 + 原文分页）、`create_draft(kind="book_transcript_review")`、`get_draft`、`apply_draft`（含未审批 `draft_approval_required` 与 `preview_digest` 审批门禁）与 `revert_draft` 全链路（不触碰测试服密码或 SQLite）。
2. **两阶段容错对齐与统一段落时间锚点**：升级 `backend/src/wildstring/books/references.py`，在保持精确锚点快速路径的同时增加 3-gram IDF 粗定位 + 局部 5-gram/3-gram 精对齐，覆盖中文同音错字、一轨跨多章、多轨合一章、删节跳段等场景；扩展 `GET /api/v1/books/{book_id}/audiobook/transcripts/{chapter_index}/reference` 支持可选 `reference_spine`，输出 `aligned_spine` 与 `paragraph_anchors` 供 Web 与 Android 共享。
3. **站内聊天权限与账号一致**：移除 `agent_ai.py` 对 `{"lyrics:review", "books:review", "books:text"}` 的硬性剥离，并将 `get_lyrics_for_review`、`list_podcast_transcripts`、`get_podcast_transcript` 纳入 `MODEL_TOOLS`；外部 MCP 凭据与 OAuth 授权仍默认不选中上述审阅权限，须显式授权。
4. **Web 与 Android 体验补齐**：Web `book-stage.tsx` 改消费服务端 `paragraph_anchors`，移除重复的 8 字客户端匹配；Android 听书页补齐原文时间锚点高亮跟读、点击跳听、跨章提示与轻量校订提交，Android 工作台补齐 `book_transcript_review` / `podcast_transcript_review` 逐段差异预览、应用与 7 天撤回。

## 设计边界

- 诚实回退：大幅改编的评书或错书、证据不足时返回 `status="insufficient"`、`range=null`、`anchors=[]`、`paragraph_anchors=[]`，绝不对缺失段落插值推算时间。
- 校订分层：只写校订层 `polished`，保留原始 ASR `raw`、说话人与时间轴；提交、应用与撤销沿用版本锁和 7 天快照回滚。
- 不新增 MCP 工具（按 `docs/architecture/mcp-design.md` 复用现有 `get_book_detail`、`create_draft`、`get_draft`、`revert_draft`）。

## 验收清单

- [x] 后端专项测试矩阵：同音错字（~20%）、一轨跨多章、多轨合一章、删节不插值、评书/错书 `insufficient`、541 章合集耗时基准、站内 `model_loop` 权限对齐（`owner` 可用、`listener` 403）。
- [x] 隔离本地实例真实 HTTP `/mcp` 全链路实测通过并清理临时目录。
- [x] `make check`、Web `make build-web` + Playwright `bookshelf.spec.ts --project=desktop` 通过。
- [x] Android `BookTranscriptAlignmentUiTest`、`PdfSyncIndicatorTest`、`PdfInputFrameTest`、`BookshelfRealBackendTest` 全通过，新截图通过视觉复检。
- [x] `make android-ci` 通过（454/454 单测、`lintDebug`、`lintRelease`、`assembleRelease` R8）。
- [ ] 本地提交并发布 Dev 1268 验证冷启动冒烟。
