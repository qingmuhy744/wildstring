状态：已实施

# 「撒野」中文品牌改名与助手阅读空间及稳定性全面优化

## 目标

1. 将全局活动代码、四端客户端 UI、活动文档及视觉资产中的中文品牌名统一从 **「野弦」** 改为 **「撒野」**（英文品牌名 `WildString`、包名/Bundle ID、代码符号、环境变量与接口契约保持不变），并将原 **「音乐助手」** 统一去「音乐」化为侧栏 **「助手」**、页头与系统自称 **「撒野助手」**（英文 `Assistant` / `WildString Assistant`）。
2. 大幅释放桌面端助手对话内容区可视高度（消除头部壳层和空隙吞噬高度导致的消息区只有 ~320px 的问题），同时提升 `create_draft`（尤其是 `book_curation`）、调用轮数预算与上游瞬时 `503/429` 容错的真实可用性。

## 不碰的边界

- **不修改 `AGENTS.md` 与 `DESIGN.md`**（按 `AGENTS.md` §1，改规范前须单独说明并与功能改动分开提交；本次实施后向用户汇报 `DESIGN.md` 待同步条目）。
- **不改写历史不可变记录**：`docs/releases/*.md`、`CHANGELOG.md`、`docs/decisions/*.md`、`docs/design/*.html` 中的「野弦」保持原样。
- **不改动英文标识与协议**：保留 `WildString` 英文品牌、包名、`WILDSTRING_*` 环境变量、目录/模块名及 API 路径字段名。
- **不读取或输出 `.env`、`.env.test.toml` 内容**，不触碰 `./runtime/local-test` 数据库与曲库，不执行 `git commit` 或 `git push`。

## 方案

### Part A — 助手阅读空间瘦身与可靠性优化

#### 1. 扩大小窗/桌面端对话阅读区（目标 `1360×900` 下 `.assistant-messages` 可视高度 `>= 480px`，无外层纵向滚动条）
- **`ModelConnectionChoice` 增加紧凑模式（`frontend/web/src/model-connection.tsx`）**：
  - 增加可选 `compact?: boolean`（默认 `false`，保持整理/推荐等页原有形态不变）；
  - 当 `compact` 为真时，在助手页隐藏独立占行的 `助手模型 ⓘ` 标签和下方整行配额长文案（如「助手、找歌和推荐共用这条连接...」），改为**单行紧凑控件**：`~34px` 高度 `<select>` + 紧凑配额胶囊（如 `174 / 200`，配 `title` / 提示气泡说明共用规则，或本地模式简短标识） + 右侧 `管理连接 ↗`。
- **助手卡片头部压为单行工具栏（`frontend/web/src/assistant.tsx`、`workspace.css`）**：
  - 左栏收放开关（或切换键）+ `ModelConnectionChoice compact` 居左/铺开，`删除对话` 居右（保持 `white-space: nowrap; flex-shrink: 0`）。
- **页头与壳层去空（`frontend/web/src/assistant.tsx`、`workspace.css`）**：
  - 收紧 `.library:has(.assistant-page)` 顶部 padding 与 `.assistant-page` `margin-top`（如压到 `4px–10px`），避免 `.topbar` 与 `.assistant-page` 叠出双层空白；
  - 将 `新对话` 移入左栏「最近对话」标题行右侧（无历史记录或左栏收起时，在紧凑页头保留 `新对话` 按钮），页头 `刷新` 改为紧凑样式；
  - 左栏桌面定宽（约 `220px–240px`）并支持一键**收起/展开最近对话**（默认展开；收起后消息区铺满全宽）；
  - 助手卡片内边距由 `26px` 收紧至约 `14px 18px`，消息间距适度收紧，输入盒上方留白与底部键盘提示字号（`11–12px`）同步收紧。

#### 2. 工具校验向模型透传字段级错误（修复聊天建 `book_curation` 等草案报笼统 `agent_invalid_input`）
- **`backend/src/wildstring/agent_common.py`**：
  - 新增 `AgentInputError(HTTPException)`，保持 `status_code=422`、`detail="agent_invalid_input"` 不变（确保全部 HTTP/MCP 路由状态码和错误码兼容），同时携带 `issues`（由 Pydantic `ValidationError.errors(include_url=False, include_input=False)` 提取，最多 8 条，每条仅保留 `field`、`type`、`message[:160]`，绝不回显原始输入值或本地路径）。
  - `validate(model, value)` 捕获 `ValidationError` 时抛出 `AgentInputError`；捕获 `TypeError`/`ValueError` 仍抛出 `422 agent_invalid_input`。
- **`backend/src/wildstring/agent_ai.py`**：
  - 在 `model_loop` 捕获工具 `HTTPException` 处，若 `getattr(failure, "issues", None)` 非空，将 `"validation_errors": failure.issues` 写入返给模型的 `{"error_code": ..., "validation_errors": ...}` 工具响应中，使模型能在下一轮看到缺什么字段/什么格式错并自动修正重新调用 `create_draft`。
  - 复核 `agent_tool_schemas.py` / `agent_book_models.py` 对 `book_curation` 的 JSON schema（例如 `payload.skipped_files`、`metadata`、`chapters`）无歧义；在 `SYSTEM_PROMPT` 增补简明提示：批量查看多本书籍或曲目详情时，可单轮并行调用多个只读工具减少步数消耗。

#### 3. 默认单次对话最大调用步数 `chat_max_calls` 由 `4` 提升到 `8`
- **后端**：`agent_ai.py` `assistant_preferences()` 默认值与 `agent_models.py` `AssistantPreferences.chat_max_calls`（`Field(default=8, ge=1, le=20)`）均改为 `8`（已显式保存过的用户设置继续按其 DB 值生效）。
- **前端与文案**：`frontend/web/src/agent-settings.tsx` `chatMaxCalls` 默认 state 改为 `8`；同步更新 `zh-CN.json` 与 `en.json` 中提及「默认 4 轮 / default 4」的说明文案（如 `agentSettings.historySubtitle`）；反查并同步相关测试断言。

#### 4. 上游 `503 / 429` 自动退避重试 1 次 + 友好失败文案
- **`backend/src/wildstring/agent_ai.py` `model_request()`**：
  - 记录当前请求是否已向 `on_delta` 输出过正文增量 `emitted_delta`；
  - 仅当 `transport` 抛出 `OutboundError` 且 `not emitted_delta` 且 `failure.http_status in {429, 503}` 且预算剩余时间充裕（`timeout_limit is None or timeout_limit > 5`）时，调用 `self._retry_sleep(delay)`（`delay = min(failure.retry_after or 1.2, 2.0)`，默认 `time.sleep`，单测可 monkeypatch 避免慢测）自动重发 **最多 1 次**，且不重复调用 `reserve_call` 扣减当日次数；
  - 注意检查既有测试里 mock `transport` 对 `429`/`503` 抛出次数或仅设单次 `side_effect` 的用例，避免误破坏既有测试（如需两次才抛错或适配单次 mock 时仔细核对）。
- **面向用户的清晰错误说明**：
  - 在 `_run_message()` 捕获 `HTTPException` 构造本地化失败文本时，按 `error`（及底层状态如 `http_error` / `rate_limited` / `credentials_rejected` / `tls_eof` / `timeout` / `network_unavailable` / `ai_invalid_response` / `ai_content_filtered` 等）映射出平静清晰的“原因 + 下一步操作”（符合 `DESIGN.md` §5.4），同时保留 `error_code` 与 `诊断编号`，不破坏现有前端测试断言。

#### 5. 助手统一改名（去「音乐」化）
- 导航简称：`nav.assistant` / `assistant.title` 侧栏改为 **「助手」** / `Assistant`。
- 页面主标题、无障碍标签（`assistant.aria`）、品牌自称及后端 `SYSTEM_PROMPT`（`agent_ai.py`）改为 **「撒野助手」** / `WildString Assistant`。
- 同步反查并更新 `frontend/web/tests/`、`backend/tests/`、Android/iOS/macOS 字符串资源（含 `android/app/src/main/res/values-zh/strings.xml`、iOS/macOS `Localizable.xcstrings`）及活跃文档中的「音乐助手」。

---

### Part B — 全局中文品牌名「野弦」→「撒野」

- 用全仓搜索到的清单逐一核对并替换活跃文件中面向用户的中文品牌名「野弦」→「撒野」：
  - **后端**：`agent_ai.py`、`agent_notifications.py`、`agent_routes.py`、`providers.py`、`server_settings.py`（默认服务器名称改为 `"撒野"`）及 `backend/tests/test_bookshelf.py`、`test_local_env.py`（若测到 `"野弦"` 默认名则同步更新）；
  - **Web**：`frontend/web/index.html`、`src/brand.tsx`、`src/i18n.ts`、`src/locales/zh-CN.json`、`src/locales/en.json`、`src/now-playing.tsx`、`src/personal-settings.tsx`、`src/playback-style.tsx`、`src/podcast-player.css`、受影响 `frontend/web/tests/*.spec.ts` 与 `scripts/serve_web_tests.py`；
  - **Android**：`frontend/android/app/build.gradle.kts`（`appName` 改为 `"撒野"` / `"撒野 Dev"`）、`res/values-zh/strings.xml`、`ui/PlaybackVisual.kt`、`androidTest`、`frontend/android/README.md`；
  - **iOS / macOS**：`frontend/ios/project.yml`、`Localizable.xcstrings`、`Appearance.swift`、`design/app-icon.svg`、tests、`frontend/ios/README.md`；`frontend/macos/project.yml`、`Info.plist`、`Localizable.xcstrings`、tests、`frontend/macos/README.md`、`scripts/package_macos_dmg.sh`、`scripts/generate_homebrew_cask.py`；
  - **活动文档与图**：`README.md`、`README.en.md`、`assets/banner.svg`、`.env.test.example.toml`、`docs/product/scope.md`、`docs/product/agent-application-policy.md`、`docs/architecture/*.md`、`docs/plans/assistant-chat-ux.md`。
- 如前述「不碰的边界」，保留 `AGENTS.md`、`DESIGN.md` 与 `docs/releases/`、`CHANGELOG.md`、`docs/decisions/`、`docs/design/` 原状。

## 受影响测试与反查

- 已通过 `batch_search` 反查全仓 `野弦`、`音乐助手` 与 `chat_max_calls`：
  - 后端：`test_agent_platform.py`、`test_agent_research.py`、`test_assistant_call_budget.py`、`test_conversation_history.py`、`test_model_stream.py`、`test_bookshelf.py`、`test_local_env.py`、`test_management.py` 等；
  - Web：`agent-platform.spec.ts`、`assistant-research.spec.ts`、`i18n.spec.ts`、`ui-refinements.spec.ts`、`management.spec.ts`、`manual-edit-conflict.spec.ts`、`mcp-oauth.spec.ts`、`playback.spec.ts`、`podcast-player.spec.ts`、`podcast-publishers.spec.ts`、`song-album.spec.ts`、`helpers.ts`、`scripts/serve_web_tests.py`；
  - Android：`MovableTextFieldTest.kt`、`RecommendationExperienceTest.kt`。

## 验收（按 AGENTS.md §3 定级：L3）

- **静态与构建**：
  - `git grep "野弦"` 与 `git grep "音乐助手"` 仅剩豁免的 `DESIGN.md` 与历史目录；
  - `make check` 全部 18 项检查通过；
  - **在当前工作区直接执行 `make build-web`** 更新 `frontend/web/dist`（严禁读取或打印 `.env*`）。
- **后端回归**：
  - 跑 `uv run --frozen --project backend pytest -c backend/pyproject.toml backend/tests -n 4 --tb=short -q`（或先跑受影响测试再全量跑通），新增覆盖：`AgentInputError` 透传字段级校验错让工具自纠建草案、`503`/`429` 无流增量自动退避重试 1 次及友好报错文案、`chat_max_calls == 8` 默认值、默认服务器名「撒野」与「撒野助手」提示。
- **Web 端到端与手机兜底**：
  - 跑受影响 Playwright 用例（含 `agent-platform.spec.ts`、`assistant-research.spec.ts`、`i18n.spec.ts`、`ui-refinements.spec.ts` 及匹配导航/品牌名的专项，覆盖 `desktop` 与对应 `mobile` 兜底）；验证桌面 `1360×900` 下 `.assistant-messages` 可视高度显著扩大（目标 `>= 480px`）、左栏折叠/展开、紧凑模型条配额提示、`documentElement.scrollHeight <= innerHeight`。
- **原生单测**：
  - `make android-test` 通过。
  - Linux 宿主无法运行 `make macos-test` 与 `make ios-test`，以及 Android 模拟器回归/R8 安装包冒烟，交付中如实报告未覆盖项。
- **视觉验收（必做）**：
  - 生成并逐张查看浅色/深色截图（`1360×900` 展开与收起左栏、窄桌面 `1024×720`、`390×844` 手机兜底，涵盖助手新头部/阅读区高度、设置页默认步数 8 及「撒野 / 助手 / 撒野助手」文案）。

## 风险与回滚

- **风险**：全仓替换「野弦」容易误改到历史文档或漏改测试断言；`model_request` 自动重试 1 次可能与既有单测中只抛 1 次 `503`/`429` 的 mock 预期冲突。
- **缓解与回滚**：仅修改明确列出的活跃文件范围并在最后用 `git grep` 复查；针对 `model_request` 重试逐一检查现有单测并补充专属断言；全部修改保持在工作区未提交状态，可按文件局部回滚。
