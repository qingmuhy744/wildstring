状态：已实施

# 助手对话交互、重试、输入盒与视口滚动优化

## 目标

修复 Web 端「助手」页面在高频对话场景下的 5 项交互与布局问题：

1. 运行状态与错误提示按 `run_id` 归位单条助手消息，移除底部所有历史 `runs` 的堆叠及成功轮次的无用 `已完成` 徽章，不再让旧失败状态挂在后续成功回复之下。
2. 支持失败/中断轮次的**原地重试**（复用原用户提问、替换旧失败回复与失败记录、保留已生成的草案）。
3. 输入框支持 **`Enter` 直接发送**、`Shift + Enter` 换行，同时兼容 `Ctrl / ⌘ + Enter`，并严格拦截输入法组合态（IME composition）回车。
4. 将独立 `<textarea>` 与 `发送` 按钮重做为**一体式圆角输入盒**（自动随内容增高 1～5 行、去除 `resize` 拖拽角标、按钮内嵌对齐），并修复卡片右上角 `删除对话` 被挤压折行以及去噪精简文案。
5. 桌面端（`> 800px`）限定在底栏播放器之上的可视高度内，取消整页外层纵向滚动条；左侧「最近对话」与右侧「消息列表」各自内部独立滚动，底部输入盒锚定在对话卡片底端。

## 不碰的边界

- 不修改 `AGENTS.md` 与 `DESIGN.md`。
- 不修改现有 `/api/v1/agent/conversations/{identity}/messages` 正常发送、流式输出（`model_stream.py`）、长对话上下文摘要与 `agent_drafts` 实体生命周期。
- 不修改其他工作区页面（整理、管理中心、电台、书架）和原生端（Android / iOS / macOS）代码。
- 不触发或重启正在运行的 `18785` 隔离测试端口与 `runtime/local-test` 数据，不提交 Git（等待人工核验）。

## 方案

### 1. Run 状态按 `run_id` 归位单条消息 + 信息降噪

- `frontend/web/src/assistant.tsx`：
  - 移除消息列表下方遍历全部 `conversation.runs` 的底部堆叠区；改为构建 `run_id -> AgentRun` 映射，把每条助手消息对应的 run 状态紧跟在该条助手消息下方渲染。
  - **测试/历史兼容兜底**：若 mock 数据中的 `messages` 未携带 `run_id`，仅将最新 1 条未匹配任何消息的 `run` 挂到最后一条助手消息上，避免旧失败 run 悬挂在后续成功回复底部。
  - **成功状态去噪**：`run.status === 'succeeded'` 时不再渲染 `已完成`（`StateBadge`），仅当 `run.draft_ids.length > 0` 时展示 `查看草案与应用结果` 按钮。
  - **回退与失败态收整**：
    - `local_fallback` 仅在该条助手消息下方展示紧凑的 `本地关键词检索 · 未调用模型` 提示与草案按钮。
    - `failed` / `interrupted` 仅在该条失败助手消息下方渲染紧凑状态行（`失败/已中断` 标签 + `诊断编号/复制` + `重试` 按钮，必要时附草案按钮）；不再在状态行外单独另起一行重复打印 `run.error_code`（错误详情已包含在失败消息正文或错误码展示中）。

### 2. 前后端联动原地重试

- **后端（`backend/src/wildstring/agent_models.py`、`agent_routes.py`、`agent_ai.py`）**：
  - 新增 `RetryRunInput`（可选 `connection_id: str | None = None`、`max_calls: int = Field(default=4, ge=1, le=20)`、`locale: Literal["zh", "en"] | None = None`）。
  - 在 `agent_routes.py` 新增路由 `POST /api/v1/agent/conversations/{identity}/runs/{run_id}/retry`，调用 `service.retry_run(actor, identity, run_id, body)`。
  - `retry_run` 逻辑：
    - 校验对话归属与目标 `run_id` 存在（不存在抛 `404 ai_run_not_found` / `conversation_not_found`）；
    - 校验当前对话没有其他 `running` 的 run（否则抛 `409 conversation_busy`）；
    - 仅允许 `status in {"failed", "interrupted"}` 的 run 重试（否则抛 `409 ai_run_not_retryable`）；
    - 查找该 `run_id` 关联的 `user` 消息（`role='user' AND run_id=?`）获取原始提问文本，以及旧 `assistant` 消息 id；若缺失原 user 消息则返回 `409 ai_run_not_retryable`；
    - 复用同一句 user 消息，创建新 `run_id` 与新 `assistant` 占位消息（替换原 `run_id` 对应的旧失败助手消息、其 `agent_message_sources` 及旧失败 `agent_runs` 记录，同时**把原 `user` 消息的 `run_id` 更新为新 `run_id`**，保留该消息在会话中的原位顺序；若原失败轮次意外已产生 `agent_drafts`，保留 `agent_drafts` 实体本身不被外键级联删除）；
    - 复用与 `send_message` 相同的模型循环、上下文构造（注意构造上下文时自然排除即将被替换的旧失败助手消息，以原用户消息为当前轮输入）、流式写入、错误处理与返回结构（返回更新后的完整 `Conversation` 对象）。
    - 注意清理与 `send_message` 间的重复代码，抽取出共享辅助方法执行单轮模型/本地回退生命周期。
- **前端（`frontend/web/src/assistant.tsx`、`frontend/web/src/locales/zh-CN.json`、`en.json`）**：
  - 在 `failed` / `interrupted` 助手消息的状态行增加 `重试` 按钮（文案用 `assistant.retry`：`重试` / `Retry`，`disabled={busy || running}`）；点击后调用 `POST /agent/conversations/${conversation.id}/runs/${run.id}/retry`，传入当前 `connection_id` 与 `locale`。
  - 重试期间与普通发送共用轮询刷新（`busy || running`）与中止保护（`epoch` 竞态校验）；成功后新回复原地取代旧报错，若再次失败则留在原位，可继续重试。

### 3. 回车发送 + 组合键兼容 + 中文输入法保护

- `frontend/web/src/assistant.tsx`：
  - 使用 `composingRef` 监听 `onCompositionStart` / `onCompositionEnd`（并在输入完成或失焦时复位），配合 `e.nativeEvent.isComposing || e.keyCode === 229`，保证：
    - 输入法候选态按 `Enter` 绝不误发（兼容浏览器真 IME 与 Playwright 的 `dispatchEvent('compositionstart')` 测试）；
    - 非组合态下，`Enter`（无 `Shift`/`Alt`）或 `Ctrl / ⌘ + Enter` 均直接触发 `send()`；
    - `Shift + Enter` 保留默认换行行为。
- `zh-CN.json` / `en.json`：
  - `assistant.keyboardHint` 精简为 `Enter 发送 · Shift + Enter 换行` / `Enter to send · Shift + Enter for newline`（去掉“聊天不会自行启动定时检查”冗余解释）。

### 4. 一体式输入盒与视觉对齐、降噪修复

- `frontend/web/src/assistant.tsx`、`frontend/web/src/workspace.css`、`zh-CN.json`、`en.json`：
  - 将 `.assistant-composer` 重构为一体式圆角输入盒（遵循 `DESIGN.md` §3、§7 配色与嵌套圆角公式：`外层圆角 - 内距 = 按钮圆角`，统一外框边框与 `:focus-within` 高亮环）；
  - 内部 `<textarea>` 取消边框/背景与 `resize: vertical` 右下角拖拽柄，根据文本内容在单行到约 5 行（如 `max-height: 140px`）间自动调节高度，超出后在输入域内部滚动；
  - 发送按钮内嵌在输入盒右下角并保持清晰对比度与明确禁用/忙碌态；
  - 右上角 `.workspace-card-head` 里的 `删除对话` 按钮添加 `white-space: nowrap; flex-shrink: 0`（及移动端不挤压），修复竖向折行成 `删除对 / 话` 的问题；
  - 页头降噪：移除 `WorkspaceHeader` 上冗长的 `assistant.description` 副标题（仅保留「助手」标题与「新对话 / 刷新」操作按钮），同步清理 `zh-CN.json` 与 `en.json` 中失效的 `assistant.description` 键值。

### 5. 桌面端视口锁高与分栏独立滚动

- `frontend/web/src/assistant.tsx`、`frontend/web/src/workspace.css`：
  - 给助手根容器增加专属类（如 `workspace-page assistant-page`）；
  - 在桌面断点（`> 800px`）下，配合 `.library:has(.assistant-page)` 与 `.assistant-page` 约束页面总高度严格贴合底栏播放条之上（`height: calc(100dvh - var(--player-bar-height, 112px))` 扣除内边距），令外层页面不再产生额外纵向滚动条；
  - 页头与顶栏保持固定，`workspace-two-column` 占满剩余弹性高度（`flex: 1; min-height: 0`）；
  - 左侧「最近对话」卡片设为列式弹性布局，`workspace-session-list` 内部 `overflow-y: auto` 独立滚动；
  - 右侧对话卡片同样 `min-height: 0; display: flex; flex-direction: column`，消息列表容器（`<div ref={messages} className="assistant-messages">`）设为 `flex: 1; min-height: 0; overflow-y: auto`，将 `.assistant-composer`（一体式输入盒）与提示条稳固锚定在卡片底部；
  - 当发送消息或流式生成增量到达（且用户未主动上翻查看历史）时，自动将 `.assistant-messages` 平滑/即时滚至底部；
  - 在 `<= 800px` 窄屏与 `390px` 手机兜底宽度下自动恢复常规单栏流式布局，保证输入与对话可读且无横向溢出。

## 受影响测试与反查

- 已通过 `batch_search` 反查 `frontend/web/tests/` 与 `backend/tests/`：
  - `frontend/web/tests/agent-platform.spec.ts`：包含助手发送、中文 IME `compositionstart`、`local_fallback` 提示、删对话等用例（未绑定旧 `Ctrl / ⌘ + Enter` 或 `已完成` 徽章或 `assistant.description` 文案，但需更新并新增回车发送、`Shift+Enter` 换行、原地重试、多轮失败不挂尾、`删除对话` 不折行、桌面锁高无外层纵向滚动断言）。
  - `frontend/web/tests/assistant-research.spec.ts`：需回归验证。
  - `frontend/web/tests/i18n.spec.ts`：需回归验证英文文案与截图。
  - `backend/tests/test_agent_platform.py`、`test_agent_research.py`、`test_conversation_history.py`、`test_model_stream.py`：需新增 `retry` 接口全覆盖单测并全量回归。

### 6. 按账号保存发送快捷键

- 「助手设置 → 偏好／历史」使用二选一选择框。默认 Enter 发送、Shift + Enter 换行，可切换为 Ctrl / ⌘ + Enter 发送、Enter 换行。
- 使用 Web 的账号级浏览器偏好 API 保存 `wildstring:assistant-send-mode`，通过 `preferencesChanged` 更新聊天提示和键盘行为，并在账号切换时重新读取。此设置即时生效，与服务端保存和清除历史操作独立。
- 两种模式沿用组合输入保护。专项测试覆盖快捷键、换行、实时提示与刷新持久化，偏好卡片纳入浅深主题视觉验收。

## 验收（按 AGENTS.md §3 定级：L2）

- **静态与构建**：`make check` 全部 hook 通过（含 Ruff、Bandit、Web format/typecheck、`i18n keys and references`、`Web stale test assertions`、`Documentation links and states`）；`npm --prefix frontend/web run build` 通过。
- **后端回归**：`uv run --frozen --project backend pytest -c backend/pyproject.toml backend/tests/test_agent_platform.py backend/tests/test_agent_research.py backend/tests/test_conversation_history.py backend/tests/test_model_stream.py backend/tests/test_assistant_call_budget.py -q` 全通过（包含新增的 `retry` 接口单测）。
- **Web 端到端与移动端兜底**：`agent-platform.spec.ts`、`assistant-research.spec.ts`、`i18n.spec.ts` 在桌面端（含 `desktop`）及受影响的 `mobile` 兜底用例全部通过。
- **视觉验收（必做）**：在合成隔离曲库上以 Playwright 实际渲染并逐张查看桌面浅/深主题（`1360×900` 及窄桌面窗）与 `390px` 手机兜底截图（涵盖空态引导、多轮含成功与失败状态、点击重试中/重试恢复后、长输入 1～5 行），确认：
  - 外层整页无多余纵向滚动条（`documentElement.scrollHeight <= innerHeight`）；
  - 一体式输入盒圆角、按钮对齐、焦点环及明暗对比度符合 `DESIGN.md`；
  - `删除对话` 按钮单行不折行；
  - 失败状态仅留在对应失败消息旁，不再挂在后续成功回复下方；
  - 无裁切、遮挡、文字重叠或横向溢出。

## 风险与回滚

- **风险**：外层锁高在不同窗口高度或有/无底部播放栏（`--player-bar-height` 动态变化）时可能产生 1～2px 溢出或输入区被遮挡；重试清理旧 `agent_runs` / `agent_messages` 时需确保外键约束不误删已有 `agent_drafts`。
- **缓解与回滚**：布局锁高使用动态 `--player-bar-height` 变量配 `min-height: 0` 与窄屏媒体查询解除锁高，并在 Playwright `1360×900` / 较矮视口与 `390px` 下用 `scrollHeight <= innerHeight` 实测；数据库重试删旧记录前先检查 `agent_drafts` 外键引用并测试验证；所有改动范围集中，可独立回滚。
