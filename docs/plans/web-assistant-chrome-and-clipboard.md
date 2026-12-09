状态：已实施

# 回收桌面非音乐页顶部空白、修复明文 HTTP 剪贴板与 20 秒 AI 短超时及配额胶囊文案

## 目标

一次解决本次在桌面浏览器试跑（`http://100.64.0.241/...`）发现并确认的 **4 项 Web 体验与功能问题**：
1. **回收桌面非音乐页（`specialView`）顶部空白条**：消除仅有 1 枚通知铃铛 🔔 却独立占据一整行 ~55–65px 的 `.topbar.topbar-context` 空白区，让助手对话区与推荐/播客/书架/整理/离线音乐页首屏更舒展。
2. **修复明文 HTTP 下全站复制失效（含 `DiagnosticId` 复制按钮）**：解决非 HTTPS / 非 `localhost` 环境下 `navigator.clipboard === undefined` 导致点击复制抛 `TypeError` 毫无反应的问题。
3. **修复 Web AI 长请求被前端 20 秒默认超时误杀**：取消 `/agent/conversations/.../messages`、`runs/.../retry`、`/ai/discover` 与 `/recommendations/daily/refresh` 的 20 秒前端短超时，改由服务端自身超时与前端 `AbortController` 控制。
4. **消除 `200 / 200` 配额胶囊歧义并微调紧凑模型下拉框空间**：把裸数字改为明确文案，并确保长模型名在下拉框末尾有合适右留白。

> 注：针对 `trace_id = ff7f42e13d2f45e2965debfffca21322` 的服务端 90s `timeout` 已做实测 Debug——相同对话载荷首次请求 43.17s 返回 HTTP 200（4 个工具调用），随后 A/B 探针去 `googleSearch` 报 `503`、降 `thinkingLevel=low` 及极简 `reply ok` 均 35s 超时，证实问题在 Google AI Studio `gemini-4-hydrogen` 上游拥堵，而非协议或载荷错误，因此本方案**保持后端 120s 上限不变**。

## 不碰的边界

- **不修改 `AGENTS.md`、`DESIGN.md`、`.env*`、`runtime/local-test`**。
- **不修改 `backend/` 协议或模型超时上限（120s 保持不变）**，不修改 Android / iOS / macOS 原生代码。
- **不执行 `git commit` 或 `git push`**，完整保留工作区已有未提交改动。

## 方案

### 1. 回收桌面端非音乐页（`specialView`）顶部空白条
- **改动文件**：`frontend/web/src/library.tsx`、`frontend/web/src/style.css`、`frontend/web/src/workspace.css`、`frontend/web/src/bookshelf.css`、`frontend/web/src/podcasts.css`、`frontend/web/src/music-libraries.css`（按实际样式归属精简改动）。
- **设计细节**：
  - 仅在桌面端（`@media (min-width: 761px)`）且处于 `specialView`（`discover`、`podcasts`、`books`、`offline`、`assistant`、`drafts`/`intake`/`tasks`）时，不再让仅包含通知铃铛 🔔 的 `.topbar.topbar-context` 在普通文档流中占满一整行（~55–65px）。
  - 将 `<main class="library">` 设为定位上下文，在桌面端 `specialView` 下将 `.topbar.topbar-context`（及内含 `.notification-popover-wrap`）右上角定位并与当前页首行标题/主操作栏垂直居中对齐；务必确保 `.notification-popover` 正常弹出不被父容器裁剪，保持 `z-index: 50` 与原右对齐展开方向。
  - 在桌面端（`@media (min-width: 761px)`）为全部 **6 类 `specialView` 页面**的首行头部区域预留右侧安全空间（`padding-right: 54px`，足够容纳 `40px` 铃铛按钮 + `14px` 安全间距），确保 🔔 **永不与页面右侧操作按钮（如「刷新」「上传」「批量管理」等）发生重叠或遮挡**：
    1. 助手 `.assistant-page .workspace-heading`；
    2. 整理 `.organize-heading`；
    3. 书架 `.bookshelf-heading`（列表态）及 `.book-detail-topbar`（书籍详情返回栏）；
    4. 播客 `.podcasts-header`（列表、出版方及节目详情返回栏）；
    5. 推荐 `.discovery-hero`；
    6. 离线音乐 `.offline-page > h1`（或将 `.offline-page` 标题与铃铛齐平保留安全距）。
  - **手机端（`@media (max-width: 760px)`）完全保持原有 `.topbar-context` 网格布局**（移动品牌名 + 退出登录 + 切页 `<select>` + 🔔），不做破坏性变动。
  - 核对助手页高度：`1360×900` 下回收顶部空白后，`.assistant-messages` 应显著高于原先的 `482px`（目标 `>= 530px`），同时保持 `documentElement.scrollHeight <= innerHeight`，无外层纵向滚动与横向溢出。

### 2. 明文 HTTP 剪贴板复制降级（修复 `DiagnosticId` 与全站复制入口）
- **改动文件**：
  - 新建 `frontend/web/src/clipboard.ts`
  - `frontend/web/src/workspace-ui.tsx`（`DiagnosticId`）
  - `frontend/web/src/agent-settings.tsx`（OAuth 与工具凭据复制）
  - `frontend/web/src/mcp-onboarding.tsx`
  - `frontend/web/src/podcasts.tsx`（`handleCopyPath`）
  - `frontend/web/src/track-file-info-dialog.tsx`
  - `frontend/web/src/album-menu.tsx`
  - `frontend/web/src/external-recommendations.tsx`
  - `frontend/web/src/locales/zh-CN.json`、`frontend/web/src/locales/en.json`
- **实现要求与关键坑点**：
  - 在 `frontend/web/src/clipboard.ts` 导出异步函数 `copyTextToClipboard(text: string): Promise<boolean>`：
    1. 若 `typeof navigator !== 'undefined' && navigator.clipboard?.writeText` 可用，先尝试 `await navigator.clipboard.writeText(text)`；若成功返回 `true`，若抛出异常则自动继续走降级路径，而不是直接失败。
    2. **降级路径**（适配局域网 / Tailscale 等明文 HTTP 访问，此时 `navigator.clipboard === undefined`）：
       - 记录原聚焦元素 `previousFocus = document.activeElement as HTMLElement | null`；
       - 创建只读 `<textarea>`（不可见/屏幕外，如 `position: fixed; opacity: 0; pointer-events: none; top: 0; left: 0; width: 1px; height: 1px;`）；
       - **原生模态 `<dialog>` 顶层坑点处理**：若当前焦点或顶层弹窗位于打开的 `<dialog open>` 内（如 `track-file-info-dialog.tsx` 使用 `showModal()` 打开顶层模态框时），必须将临时 `<textarea>` 挂载到该 `dialog` 内而不是 `document.body`，否则浏览器的 top-layer 惰性屏蔽会导致 `select()` / `document.execCommand('copy')` 静默失败；
       - 设置 `textarea.value = text`、调用 `focus({ preventScroll: true })`、`select()`、`setSelectionRange(0, text.length)` 并执行 `document.execCommand('copy')`；
       - 在 `finally` 中安全移除临时 `<textarea>` 并恢复 `previousFocus?.focus?.({ preventScroll: true })`，返回 `true`/`false`。
  - **改造 `DiagnosticId`（`workspace-ui.tsx:132-153`）**：
    - 补齐 `type="button"`，防止在表单场景下意外触发表单提交；
    - 改调 `copyTextToClipboard(id)`，不再直接访问 `navigator.clipboard.writeText`（彻底消灭 `TypeError`）；
    - 复制成功设 `copied` 并显示「已复制」，约 2.5s 后恢复为「复制」；若仍失败，显示清晰但克制的失败提示（如 `t('common.copyFailed')`）而非毫无反应。
  - **统一全站其他 6 处复制按钮**：`agent-settings.tsx`（2 处）、`mcp-onboarding.tsx`、`podcasts.tsx`、`track-file-info-dialog.tsx`、`album-menu.tsx`、`external-recommendations.tsx` 全部改调 `copyTextToClipboard`，并保持各自原有的成功/失败提示状态反馈。

### 3. 修复 Web AI 长请求 20 秒前端误杀超时
- **改动文件**：`frontend/web/src/assistant.tsx`、`frontend/web/src/discover.tsx`。
- **改动细节**：
  - `assistant.tsx:187` 提交 `/agent/conversations/${session.id}/messages` 与 `/agent/conversations/${session.id}/runs/${retry.id}/retry` 时显式传入 `timeoutMs: 0`，关闭 `api.ts` 默认的 20 秒短超时，保留现有 `signal: controller.signal` 切页/取消控制，超时与中断完全交由服务端 deadline 机制接管。
  - `discover.tsx` 中同样涉及外部模型/多步推理的 `POST /ai/discover`（第 505 行附近）与 `POST /recommendations/daily/refresh`（第 715 行附近）一并传入 `timeoutMs: 0`，防止 AI 找歌或 AI 每日推荐超过 20 秒同样被浏览器提前掐断。

### 4. 配额胶囊去歧义与模型下拉空间微调
- **改动文件**：`frontend/web/src/model-connection.tsx`、`frontend/web/src/locales/zh-CN.json`、`frontend/web/src/locales/en.json`、`frontend/web/src/workspace.css` 及相关测试断言。
- **改动细节**：
  - 将 `ModelConnectionChoice` `compact` 模式下的胶囊文案从裸数字 `{selected.daily_calls_remaining} / {selected.daily_call_budget}` 改为明确文案：
    - 中文：`今日余 {{remaining}}/{{budget}}`（示例：`今日余 200/200`）；
    - 英文：`{{remaining}}/{{budget}} left`（示例：`200/200 left`）；
    - 保留完整 `title={budgetHint}` 与 `aria-label={budgetHint}` 悬停与读屏说明，保持 `font-variant-numeric: tabular-nums` 与 `white-space: nowrap`。
  - 微调 `.model-connection-choice.compact select`（`workspace.css`）的右侧内边距与弹性约束，让类似 `Google AI Studio · 个人 · gemini-4-hydrogen` 的选项文本与右侧箭头保持干净呼吸距离。
  - 用 `git grep` 反查并同步所有断言旧 `174 / 200` 或相关文案的 Playwright / 单测。

## 验收（按 AGENTS.md §3 定级：L2）

1. **静态检查与原地构建**：
   - 核对全仓无直接残留 `navigator.clipboard.writeText` 裸调用（全部走 `copyTextToClipboard`）；
   - 运行 `make check` 全部检查通过；
   - 在当前工作区原地运行 `make build-web` 更新 `frontend/web/dist`。
2. **Playwright 端到端与手机兜底**：
   - 新增/更新 Playwright 用例覆盖：
     - **非安全上下文剪贴板降级**：将 `navigator.clipboard` 设为 `undefined` 并拦截 `execCommand('copy')` 验证复制流程，确认在助手失败消息与原生 `<dialog>`（如文件信息弹窗）中点击复制均正常显示已复制且 `pageerror` 为空；
     - **长请求免 20 秒前端误杀**：模拟延迟提交或通过页面时钟快进（如 `page.clock` / 延迟路由）验证助手发送与推荐刷新不会在 20 秒被前端 `AbortError` 掐断；
     - **配额胶囊新文案**：验证中文显示 `今日余 X/Y`、英文回退显示 `X/Y left`；
     - **顶部空间回收与无重叠布局**：在 `1360×900` 与 `1024×720` 下核查 6 类 `specialView`（助手、整理、书架、播客、推荐、离线音乐）的通知铃铛位置与最近右侧元素零重叠、通知弹层展开完整不裁切、助手 `.assistant-messages` 高度 `>= 530px`（`1360×900`）且无外层滚动条；在 `390×844` 下验证手机顶栏保留可用且全页无横向溢出。
   - 跑通 `make test-affected` 以及受影响测试集（`agent-platform.spec.ts`、`assistant-research.spec.ts`、`assistant-send-mode` / `i18n.spec.ts`、`bookshelf.spec.ts`、`podcasts`、`recommendations-unified.spec.ts`、`organize-inbox-and-web-fixes.spec.ts`、`settings-navigation.spec.ts` 等，含桌面与 `mobile` 兜底）。
3. **视觉验收（必做）**：
   - 实际渲染并逐张检查浅色和深色截图（`1360×900`、`1024×720`、`390×844`），涵盖：助手（展开/收起历史、长模型下拉、配额胶囊、已触发复制的失败消息）、推荐、播客、书架、整理、离线音乐及通知弹层展开态。
4. **收尾状态**：
   - 全部通过后将本方案第一行更新为 `状态：已实施`，并复跑 `make check` 与 `git diff --check`。

## 风险与回滚

- **风险**：桌面 `specialView` 将 `.topbar-context` 浮置到右上角时，可能在某些页面窄桌面宽度（`800–1024px`）与多按钮标题栏产生位置挤压，或影响 `.notification-popover` 在小视图边缘的定位。
- **缓解与回滚**：为所有 `specialView` 页面头统一设置 `padding-right: 54px` 留位，并在 `1360×900` 和 `1024×720` 上做 Playwright 边界框不重叠断言 + 逐张截图复查；全部改动留在工作区未提交状态，可按文件局部回退。
