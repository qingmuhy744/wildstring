状态：已实施

# 助手草案校验、Gemini 收尾与默认调用预算治本优化（Batch 1）

## 目标

针对诊断编号 `3863f5eb02014caea156a5ad332e7223` 撞 `ai_run_budget_exhausted` 的根因复盘，在进入「结构化 `steps` 持久化 + 折叠时间线 + SSE 实时流」（Batch 2）前，先完成底层调用效率与稳定性治本：
1. 消除 `create_draft` 因报错截断和轻微格式偏差导致的连续 4 轮盲猜试错；
2. 允许同一轮为多本独立书目/多份独立草案并行调用 `create_draft`，同时修复 Gemini 最后一轮收尾（`final_answer`）指令被抽走且无正文错杀的问题；
3. 将偏紧的默认单次对话调用上限与总耗时预算调到合理区间（默认 `12` 轮、上限 `24`，动态 `deadline` 与连接超时联动）。

## 不碰的边界

- **不修改 `AGENTS.md`、`DESIGN.md`、`.env*`、`runtime/local-test`**；不修改 Android / iOS / macOS 原生代码；不执行 `git commit` 或 `git push`，保留工作区已有未提交改动。
- **不削弱既有安全边界**：`AgentInputError` 继续严格设置 `include_input=False`（绝不向模型或日志回显原始输入值或服务端路径）；`final_answer` 在模型仅返回工具调用、没有任何有效正文时继续严格遵循 `test_provider_ignoring_final_tool_choice_does_not_execute_more_tools` 契约，不执行额外工具并抛出 `429 ai_run_budget_exhausted`。

## 方案

### 1. 消除 `create_draft` 盲猜试错
- **改动文件**：`backend/src/wildstring/agent_common.py`、`backend/src/wildstring/agent_models.py`、`backend/src/wildstring/agent_book_models.py` 及对应后端测试。
- **保留 `extra_forbidden` 完整字段路径（`agent_common.py`）**：
  - 修复 `AgentInputError.__init__` 中的 `field` 构造逻辑，移除 `issue["loc"][:-1] if issue["type"] == "extra_forbidden"` 的键名截断，保留完整嵌套路径（如 `payload.metadata.unknown_key` 或 `extra_key`，限制单条 `field` 最大 `120` 字符），让模型立刻识别需要移除哪个多余字段，同时保留 `include_input=False` 与 `message[:160]` 隐私边界。
  - 核查并同步断言旧 `extra_forbidden` 错误行为的测试，增补断言完整嵌套路径及不泄露输入值的测试。
- **无害输入归一化（`agent_models.py`、`agent_book_models.py`）**：
  - `Evidence.url`（`agent_models.py`）：在 `safe_url` 校验前增加 `@field_validator("url", mode="before")`，当输入为空串 `""` 或纯空白字符串时规范化为 `None`；非空 URL 继续严格校验合法 `https://`（拒绝 `http`、控制字符与内嵌凭据）。
  - `BookCurationPayload`（`agent_book_models.py`）：为 `chapters` 和 `skipped_files` 增加 `mode="before"` 归一化校验，模型传入 `None`（JSON `null`）时转换为空列表 `[]`，避免在 `strict=True` 下无谓拒错；其余严格类型与 `extra="forbid"` 检查保持不变。
- **精炼清晰化 `create_draft` 工具描述（`agent_common.py`）**：
  - 保留核心契约语义不变，在 `create_draft` 工具说明补充 1–2 句提示，明确 `kind="book_curation"` 的 `payload` 仅接受 `book_id`、`state_digest`、`metadata`、`chapters`、`skipped_files`（禁止额外字段；无 `https://` 来源链接时省略 `evidence[].url`），减少 Gemini 对顶层 7 分支 `oneOf` + `$defs` 的试错成本。

### 2. 并行生成独立草案与 Gemini 最后一轮收尾修复
- **改动文件**：`backend/src/wildstring/agent_ai.py`、`backend/src/wildstring/model_protocol.py` 及对应后端测试。
- **允许并行创建独立草案（`agent_ai.py` `SYSTEM_PROMPT`）**：
  - 更新 `SYSTEM_PROMPT`，说明不仅可在一轮中并行调用多个只读工具，当需要整理多本独立书目或生成多份互不依赖的草案时，也可在同一轮并行调用多个 `create_draft`（遵守单轮最多 8 个工具调用限制）。
- **Gemini 最后一轮收尾指令与角色交替（`model_protocol.py`）**：
  - 在 `_gemini_request` 处理消息列表时：仅当 `role == "system"` 出现在对话开头（`not contents`）时收入 `systemInstruction`；若出现在**已有对话内容之后**（`bool(contents)` 为真，例如 `model_loop` 最后一轮追加的收尾 `role: "system"` 提示），不再抽离埋进顶部的 `systemInstruction`，而是以文本 part 放进 `contents` 尾部：
    - 若 `contents[-1]["role"] == "user"`（例如刚接在上一轮工具响应 `functionResponse` 之后），将收尾提示以 `{"text": text}` 附加到 `contents[-1]["parts"]` 中；
    - 否则追加一条 `{"role": "user", "parts": [{"text": text}]}`。
    - 严格保持 Gemini 请求的 `user` / `model` 交替合法结构。
- **收尾轮已产出有效正文时不误判失败（`agent_ai.py`）**：
  - 在 `model_loop` 的 `if final_answer and calls:` 分支：若模型在 `final_answer` 轮虽然尝试附带未执行的 `calls`，但同时也已生成有效非空正文（`isinstance(content, str) and content.strip() and len(content) <= 16000`），则忽略未执行的 `calls` 并正常返回该正文、工具统计与已生成草案；
  - 若模型未产出有效正文（纯工具调用或超长/空白正文），继续按原契约抛出 `HTTPException(429, "ai_run_budget_exhausted")`。

### 3. 合理化默认调用轮数与总时长预算
- **改动文件**：
  - 后端：`backend/src/wildstring/agent_models.py`、`backend/src/wildstring/agent_ai.py`、`contracts/agent-platform.md`、`backend/tests/test_assistant_call_budget.py`（及其他受影响后端测试）；
  - 前端：`frontend/web/src/agent-settings.tsx`、`frontend/web/src/locales/zh-CN.json`、`frontend/web/src/locales/en.json`、受影响 Playwright 测试（如 `agent-platform.spec.ts`、`i18n.spec.ts` 等）。
- **参数与预算调整**：
  - `AssistantPreferences.chat_max_calls`（`agent_models.py`）：改为 `Field(default=12, ge=1, le=24)`；
  - `RetryRunInput.max_calls`（含子类 `MessageCreate`，`agent_models.py`）：改为 `Field(default=12, ge=1, le=24)`；
  - `AssistantService.assistant_preferences()`（`agent_ai.py`）：`chat_max_calls` 未显式设置时默认值为 `12`（用户已显式保存过的 DB 值继续生效）；
  - `AssistantService._run_message()` 与 `model_loop()`（`agent_ai.py`）：将原硬编码 `deadline = time.monotonic() + 150` 改为 `deadline = time.monotonic() + max(180, configuration["timeout"] * 2)`，并与 `model_loop` 内默认回退保持一致，避免思考模型首轮偏慢就在 `remaining <= 40` 被提前切入收尾；
  - Web 「助手设置 → 对话历史」默认状态改为 `12`，`<input type="number">` 范围调整为 `1`–`24`；同步中英文提示文案、`contracts/agent-platform.md` 及所有测试里的旧数值断言。

## 验收（按 AGENTS.md §3 定级：L2）

1. **后端单元与回归测试**：
   - 新增测试用例覆盖：
     - `AgentInputError` 对 `extra_forbidden` 返回完整字段路径（如 `payload.metadata.unknown_key`）且不包含输入值；
     - `Evidence(url="")` / 空白字符串规范化为 `None`，`BookCurationPayload(chapters=None, skipped_files=None)` 规范化为 `[]`；
     - `_gemini_request` 在已有对话之后的尾随 `system` 消息进入 `contents` 尾部（验证接在 `functionResponse` 后合并进当前 `user` turn 保持角色交替，不收入 `systemInstruction`）；
     - `final_answer=True` 时「有效正文 + 越界工具调用」成功返回正文且不执行工具；「无正文 + 越界工具调用」仍抛 `429 ai_run_budget_exhausted`；
     - 默认 `chat_max_calls == 12`、可保存/运行 `max_calls == 24`、总时长 `deadline >= max(180, timeout * 2)`。
   - 运行受影响后端全套专项（`test_assistant_call_budget.py`、`test_agent_research.py`、`test_agent_platform.py`、`test_bookshelf_ai_curation.py`、`test_conversation_history.py` 等）。
2. **Web 端到端与视觉验证**：
   - 同步反查并更新引用 `8` / `20` 的 Playwright 用例，运行 `agent-platform.spec.ts`、`assistant-research.spec.ts`、`i18n.spec.ts` 等受影响 Playwright 用例及 `make test-affected`；
   - 在桌面和手机兜底尺寸实拍浅/深主题截图并逐张查看「个人设置 → 助手与通知」页默认值 `12` 与 `1–24` 范围提示，确认排版正常无溢出。
3. **构建与收尾检查**：
   - 在工作区原地运行 `make build-web` 更新 `frontend/web/dist`；
   - 将本文件第一行更新为 `状态：已实施`，随后复跑 `make check` 与 `git diff --check` 全部通过。

## 风险与回滚

- **风险**：放宽 `chat_max_calls` 默认值与上限可能影响断言旧默认值 `8` / 上限 `20` 的既有测试；`_gemini_request` 改变尾随 `system` 归属若未正确合并相邻 `user` part，可能在工具响应后引发 Gemini 角色交替校验错误。
- **缓解与回滚**：修改前用 `git grep` 反查全部 `chat_max_calls` / `max_calls` 断言；为接在 `functionResponse` 后的收尾场景专门编写单元测试验证 `contents` 角色序列合法；全部修改留存在工作区未提交状态，可按文件局部回退。
