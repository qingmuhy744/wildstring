状态：已实施

# 撒野助手结构化执行轨迹、折叠过程时间线与 Web SSE 实时流（Batch 2 / 方案 A）

## 目标

解决撒野助手对话运行期间及结束后“黑盒等待、无法看清每轮模型思考/工具调用/重试过程”的问题，一次落实完整 **方案 A**：
1. **数据库 Schema 69 持久化结构化 `steps` 轨迹**：记录每轮模型请求、429/503 自动退避重试、各工具调用（名称、脱敏摘要、状态、耗时）、草案生成关联及模型思考摘要；刷新页面与历史回顾均可完整回看。
2. **采集思考模型摘要（`includeThoughts` / `reasoning_content`）**：基于已实测验证的阈值条件开启 Gemini `includeThoughts` 与 OpenAI/DeepSeek `reasoning_content` 流式回调，严格经过与正文相同的密钥泄漏过滤且绝不混入正式回答正文。
3. **后台事件代理与 Web SSE 实时流**：保留默认 `POST /messages` 与 `POST /retry` 同步 JSON 响应不变（兼容原生端与老客户端），按 `Accept: text/event-stream`（或 `?stream=1`）提供实时 SSE 事件流、`15s` `: ping` 心跳与 `GET .../runs/{run_id}/events?after_seq=` 断线续连，前端无缝支持断线降级轮询与旧 JSON 回包兼容。
4. **Web 极简折叠过程时间线**：运行中实时展开显示「第 X/N 轮 · 当前阶段 · 计时」、业务化工具名步骤及受限高度的思考摘要区；完成后自动折叠为一行静默统计摘要，可按需点击展开回看。

## 不碰的边界

- **不修改 `AGENTS.md`、`DESIGN.md`、`.env*`、`runtime/local-test`**；不修改 Android / iOS / macOS 原生代码；不执行 `git commit` 或 `git push`，保留工作区已有未提交改动。
- **严格向后兼容**：`POST /api/v1/agent/conversations/{id}/messages` 与 `POST /api/v1/agent/conversations/{id}/runs/{run_id}/retry` 未传 `Accept: text/event-stream` 且未传 `stream=1` 时，保持原有阻塞 JSON 返回契约不变。
- **严格安全与隐私边界**：`steps` 与思考摘要不得存储或暴露任何 API Key、凭据、服务端物理路径、SQLite 内部详情或大段原始工具载荷；思考增量必须走与正文相同的末尾扣留/密钥拦截检查，且绝不触发 `emitted_delta`（不破坏既有 429/503 仅首包前重试语义）或写入 `agent_messages.content`。

## 方案

### 1. 数据库 Schema 68 → 69（持久化 `agent_runs.steps`）
- **改动文件**：`backend/src/wildstring/database.py`、`backend/src/wildstring/agent_schema.py`、迁移及版本号回归测试（用 `git grep` 反查硬编码 `68` 或断言 `user_version` 的测试/文档）。
- 将 `SCHEMA_VERSION` 从 `68` 升级至 `69`。
- 在 `agent_schema.py` 的建表 DDL 中为 `agent_runs` 增加 `steps TEXT NOT NULL DEFAULT '[]'`（同步新库），并新增幂等迁移函数 `migrate_run_steps(connection)`，在 `database.py` 的 `if current < 69:` 中调用：
  - 通过 `PRAGMA table_info(agent_runs)` 检查是否已含 `steps` 列，缺失时执行 `ALTER TABLE agent_runs ADD COLUMN steps TEXT NOT NULL DEFAULT '[]'`；
  - 将 `PRAGMA user_version = 69`。

### 2. 结构化 `steps` 轨迹记录与思考摘要采集
- **改动文件**：`backend/src/wildstring/model_protocol.py`、`backend/src/wildstring/model_stream.py`、`backend/src/wildstring/agent_ai.py`。
- **结构化 `steps` 模型与脱敏边界**：
  - 单次 run 最多保留 **`48` 步**，JSON 序列化体积限制在 **`16 KB`** 以内（超限时做有序收敛/裁剪，优先保留首末与错误/草案节点，确保不超出数据库与 SSE 负荷）。
  - 字段保持国际化友好（不把硬编码中文写死在库里）：
    `{ id, kind: "model" | "tool" | "retry" | "draft" | "thought", status: "running" | "done" | "error", round?, max_rounds?, tool_name?, summary?, count?, draft_id?, error_code?, started_at, elapsed_ms? }`
  - **记录节点**：
    1. 每轮模型调用开始/完成/失败：`kind: "model"`, `round`, `max_rounds`, `elapsed_ms`（或 `error_code`）；
    2. 瞬时 `429` / `503` 自动退避重试：`kind: "retry"`, `error_code`（不重复扣费）；
    3. 每次工具调用开始/完成/失败：`kind: "tool"`, `tool_name`, `elapsed_ms` 及严格脱敏简短摘要（如命中数量、书名/草案标题或 `error_code`；严禁包含路径、URL 凭据或完整大文本）；
    4. `create_draft` 成功：`kind: "draft"`（或工具步附带 `draft_id` 与草案标题）供前端关联跳转；
    5. 思考摘要：`kind: "thought"`，受控截断（如单轮上限 `1200` 字符）。
  - `GET /api/v1/agent/conversations/{id}`（`AssistantService.conversation()`）：为每条 run 返回解析后的 `steps` 列表（默认 `[]`）、`created_at`、`updated_at`；若 `run.status == "running"`，优先合并内存中的实时 `steps` 快照，确保轮询和跨端打开都能实时看到步骤进展。
- **思考摘要采集（基于已实测 `gemini-4-hydrogen` `includeThoughts` 约束）**：
  - `model_protocol.py` `_gemini_request`：仅当 `effort != "none"` 且 `budget >= 2048` 时，在 `generationConfig.setdefault("thinkingConfig", {})` 写入 `"includeThoughts": True`（保留现有 `thinkingBudget` / `thinkingLevel`，不压缩 `maxOutputTokens`）。
  - `model_stream.py` `collect()` 与 `stream_request()`：新增可选 `on_thought=None` 回调：
    - Gemini：当 `part.get("thought")` 且 `isinstance(part.get("text"), str)` 时累加思考文本并调用 `on_thought(thought_text)`；
    - OpenAI / DeepSeek（`chat_completions`）：当 `isinstance(delta.get("reasoning_content"), str)` 且非空时累加后触发 `on_thought(message["reasoning_content"])`；
    - 确保 Gemini 非流式/流式 `part.get("thought")` 仍绝不写入 `text_parts` / 最终正文 `content`。
  - `agent_ai.py` `model_request()`：为 `on_thought` 加上与 `preview()` 完全相同的秘钥尾部扣留与泄漏检测（命中则同样拦截，防止思考中泄露 Key），思考文本**不**修改 `emitted_delta`，也不写入 `agent_messages.content`。

### 3. 实时 SSE 推送层、后台线程隔离与断线续连
- **改动文件**：新建 `backend/src/wildstring/agent_stream.py`，更新 `backend/src/wildstring/agent_ai.py`、`backend/src/wildstring/agent_routes.py`、`contracts/agent-platform.md`。
- **`RunEventBroker`（`backend/src/wildstring/agent_stream.py`）**：
  - 线程安全事件代理（`threading.Lock` + `threading.Condition`）：为每个活跃 `run_id` 维护单调递增 `seq` 的内存事件缓冲；
  - 支持多订阅者并发订阅、`after_seq` 历史事件补发、任务结束后有限窗口淘汰（例如保留 5 分钟或最多 100 个事件，超量淘汰旧已完结 run 避免内存泄漏）；
  - 支持可配置心跳间隔（默认 `15.0s`，测试可注入短间隔例如 `0.05s`），空闲等待超时自动推送 SSE 注释帧 `: ping\n\n`。
- **同步 JSON 兼容 + SSE 流式执行（`agent_routes.py` & `agent_ai.py`）**：
  - **`POST /api/v1/agent/conversations/{identity}/messages` 与 `POST /api/v1/agent/conversations/{identity}/runs/{run_id}/retry`**：
    - 当请求既无 `Accept: text/event-stream` 又无 `?stream=1`（或 `false`）时：完全沿用现有同步 JSON 响应，向后兼容性 100% 不变；
    - 当请求带 `Accept: text/event-stream` 或 `stream=1` 时：
      1. **开流前同步预检与建单**：同步校验账号、会话存在性、模型连接合法性，并在同一数据库写事务内校验无运行中任务后插入 `status='running'` 的 `agent_runs` 记录和占位助手消息（若遇 `403` / `404` / `409 conversation_busy` / `422`，直接返回标准 HTTP 错误 JSON，**不建立 200 SSE 流**）；
      2. **后台守护线程跑完模型循环**：实际执行交给命名后台线程运行（带 `trace_context` 等完整上下文），即使浏览器关闭页面或网络断开也不会中止服务端跑完并落盘；
      3. **返回 `StreamingResponse`**：`media_type="text/event-stream"`，响应头设置 `Cache-Control: no-cache`、`X-Accel-Buffering: no`、`X-Wildstring-Trace-Id`（如适用），使用同步生成器（Starlette 自动在 anyio 线程池消费，不阻塞事件循环，兼容 Uvicorn 与 FastAPI `TestClient`）。
  - **新增断线续连端点**：`GET /api/v1/agent/conversations/{identity}/runs/{run_id}/events?after_seq=0`：
    - 校验账号对对话与 `run_id` 的所有权（无权/不存在返回 `404`）；
    - 若 `run_id` 在 `RunEventBroker` 中存在缓冲或正在运行，从 `after_seq` 起补发并实时推至 `run.finished`；
    - 若该 `run_id` 已结束且已被清理出内存缓冲，直接推送一条携带数据库权威 `Conversation` 的 `event: run.finished` 并结束流（确保刷新/重连不挂死）。
  - **SSE 事件格式约定**（同步记录到 `contracts/agent-platform.md`）：
    - `event: run.started` -> `{ seq, run_id, message_id, conversation_id, trace_id, max_calls, started_at }`
    - `event: step` -> `{ seq, run_id, step }`（按 `step.id` 追加或就地更新）
    - `event: thought` -> `{ seq, run_id, step_id, text }`（带流式最新思考摘要文本）
    - `event: delta` -> `{ seq, run_id, message_id, text }`（当启用实时事件推流时，SQLite `agent_messages.content` 预览落盘节流放宽至 `~1.0s`，减轻 SQLite 写锁竞争；最终收尾仍完整落库）
    - `event: run.finished` -> `{ seq, run_id, status, conversation }`（最终权威 `Conversation` 快照）
    - 保活注释：`: ping\n\n`

### 4. Web SSE 客户端与极简折叠过程时间线
- **改动文件**：
  - 新建 `frontend/web/src/agent-stream.ts`
  - 新建 `frontend/web/src/assistant-steps.tsx`
  - 修改 `frontend/web/src/agent-api.ts`、`frontend/web/src/assistant.tsx`、`frontend/web/src/workspace.css`、`frontend/web/src/locales/zh-CN.json`、`frontend/web/src/locales/en.json`
- **SSE 客户端（`agent-stream.ts`）**：
  - 使用 `fetch` 发起 `POST /messages` / `/retry`（设置 `Accept: text/event-stream`、`X-Wildstring-Client: web`、`X-Wildstring-Account`、`X-Wildstring-Library`、不设 20s 短超时、透传 `signal`）；
  - 通过检查响应头 `Content-Type` 自动适配：
    - `text/event-stream`：用 `response.body.getReader()` + `TextDecoder('utf-8')` 按 `\n\n`（兼容 `\r\n\r\n`）增量解析 SSE 块，忽略 `: ping` 注释行，分发 `run.started` / `step` / `thought` / `delta` / `run.finished`，同时追踪 `lastSeq` 便于订阅重连；
    - `application/json`：兼容老服务端或直接返回 JSON 的测试桩，解析为 `Conversation` 返回；
    - 错误 HTTP 状态：复用与 `api.ts` 一致的 `ApiError` / 诊断编号 / 错误码翻译机制。
  - 同时提供 `subscribeRunEvents(conversationId, runId, afterSeq, handlers, signal)` 订阅 `GET .../runs/{run_id}/events?after_seq=...`。
- **极简折叠过程时间线组件（`assistant-steps.tsx` + `assistant.tsx` + `workspace.css`）**：
  - 严格遵守 `DESIGN.md` 极简、字体层级与 `tabular-nums` 规范：
    - **工具名友好映射**：把 `list_book_libraries`、`list_books`、`get_book_detail`、`list_book_skipped_files`、`create_draft`、`get_application_policy`、`get_draft`、`search_tracks`、`search_albums`、`search_artists`、`get_track`、`get_personal_library`、`inspect_library`、`get_metadata_suggestions`、`get_album_tracks`、`get_album_release_lock`、`get_inspection_rules`、`get_cover_candidates`、`search_web`、`read_webpage` 统一映射为清晰的中英文文案（并支持未知工具名安全回退）；
    - **运行中态**：在当前助手回复气泡内，消息正文上方渲染紧凑的「执行过程」卡片（默认展开、可手动点标题折叠）：
      - 头部显示当前主阶段与轮次（如 `第 2/12 轮 · 调用工具`）及等宽计时（`4.2s`）；
      - 中间逐条展示按序更新的步骤列表（状态图标：进行中/完成/失败 + 业务步骤名 + 简短脱敏摘要 + 耗时，支持草案直达标识/关联）；
      - 若收到 `thought` 思考摘要，在过程卡片内展示独立子区（「思考摘要」），限高（如 `max-height: 140px`、`overflow-y: auto`）且字色柔和（`--muted`），**绝不与正式回复正文混在一起**；
    - **完成后（成功 / 失败 / 中断）**：默认**自动折叠**为一行静默摘要按钮（如 `已完成 5 个步骤 · 生成 2 份草案 · 耗时 14.2s ▸` 或 `已执行 6 步 · 含 1 次重试 · 耗时 22.1s ▸`），点击可展开/收起完整步骤和思考摘要回看（依赖已持久化的 `run.steps`，刷新页面仍保留）；
    - **断线重连与降级轮询**：当页面打开或刷新遇到 `status === 'running'` 的 run 时，优先尝试 `subscribeRunEvents` SSE 实时更新；若 SSE 不可用或出错且页面仍在前台，自动平滑回退到现有 `650ms` 轮询直至完成；
    - 继续保持现有 `assistant-live-status` / `assistant-generating` 无障碍语义（不破坏既有 Playwright 选择器），并确保桌面 `1360×900` 下消息区高度、无外层滚动及窄桌面 `1024×720` / 手机 `390×844` 无横向溢出。

## 验收（按 AGENTS.md §3 定级：L2）

1. **后端自动化与契约测试**：
   - 数据库迁移测试：从 `user_version = 68` 数据库迁移至 `SCHEMA_VERSION == 69`，确认原有 `agent_runs` 数据保留且 `steps == "[]"`；核对全仓 `schema_version` / `user_version` 校验通过。
   - 协议与流式思考测试（`test_agent_research.py` / `test_model_stream.py`）：`includeThoughts: true` 仅在 `effort != "none"` 且 `budget >= 2048` 注入；Gemini `thought` 与 OpenAI `reasoning_content` 正确送往 `on_thought` 且经过秘密扣留检查，不触发 `emitted_delta`，不写入正文。
   - SSE 与 `steps` 持久化测试：
     - 同步 `POST /messages` 与 `/retry` 未传 `Accept: text/event-stream` 时保持原 JSON 契约；
     - 带 `Accept: text/event-stream` 时完整输出 `run.started` / `step` / `thought` / `delta` / `: ping` 心跳 / `run.finished`，并在 `GET /conversations/{id}` 持久化 `run.steps`（含脱敏断言：无服务器物理路径或 API Key）；
     - 校验失败（404 / 409 `conversation_busy` / 403）在开流前返回 JSON 错误；
     - `GET .../runs/{run_id}/events?after_seq=` 断线续连与已完结 run 回读正常。
2. **Web Playwright 端到端与手机兜底**：
   - 新增/更新 Playwright 专项覆盖：
     - 模拟真实 SSE 分片流：逐帧渲染步骤状态、耗时、思考摘要独立展示、正文流式追加，完成后自动折叠为一行摘要、点击展开回看，且刷新页面后仍保留持久化步骤；
     - 模拟 SSE 报错/旧 JSON 响应时自动降级为轮询与兼容模式；
     - 运行全套相关回归（`agent-platform.spec.ts`、`assistant-research.spec.ts`、`i18n.spec.ts` 等）及 `make test-affected`（桌面 + `mobile` 兜底）。
3. **视觉验收（必做）**：
   - 在桌面 `1360×900`、窄桌面 `1024×720`、手机兜底 `390×844` 实际渲染并逐张检查浅色/深色截图（运行中展开过程卡片+思考摘要、完成后自动折叠摘要、手动展开历史步骤时间线、失败态步骤+诊断复制），确认对齐美观、无遮挡/截断/重叠、无外层滚动与横向溢出。
4. **收尾**：
   - 在工作区原地运行 `make build-web` 更新 `frontend/web/dist`；
   - 将本方案首行更新为 `状态：已实施`，并复跑 `make check` 与 `git diff --check` 全部通过。

## 风险与回滚

- **风险**：升级 `SCHEMA_VERSION` 到 69 会影响全仓断言版本号的测试（已反查过主要依赖 `SCHEMA_VERSION` 常量，需全量跑测核实）；SSE 后台线程写 SQLite 若频繁提交预览内容，在并发访问下可能出现短暂锁竞争；已有 Playwright 测试可能依赖旧的单一 JSON mock 或 `.assistant-live-status` 断言。
- **缓解与回滚**：迁移使用幂等列检查；流式 SSE 激活时放宽数据库预览写入节流；同步 JSON 返回及已有轮询作为一等公民保留降级；全部修改留存在工作区未提交状态，可按文件局部回退。
