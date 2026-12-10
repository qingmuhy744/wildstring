状态：已实施

# 草案原子撤销与一键撤回交互（方案 1）

## 目标

为 `automatic` 自动整理与已应用草案补齐真正无损的「一键撤销」闭环：AI 修改可以直接生效，用户在 Web 站内通知（按单次运行聚合「撤销全部」）和整理记录中均可一键撤回（`automatic` 模式下 Web 整理页默认直接进入处理记录）；Android 端保持“听歌优先、重型整理收口到 Web”的边界，仅保留 `reverted` / `draft.reverted` 只读状态展示；同时向 MCP 受限开放 `revert_draft`，让外部 Agent 在自我纠错时也能原子回滚而不扩大泄露或越权面。在此基础上，后续再补齐 `lyrics_batch` 与 `patch_playlist`。

## 不碰的边界

- 不新增第三种整理模式；沿用 [整理方式契约](../product/agent-application-policy.md) 的 `manual` 与 `automatic` 两态。
- 撤销快照不写入也不复用到 `agent_drafts.before_values`，绝不通过 `draft_public()` 或任何 MCP 接口输出歌词原文、原始私有覆盖或宿主机路径；MCP 对外仅暴露 `revertible`（布尔）与 `reverted_at`。
- 不做部分成功或自动字段合并；同一草案或同批次内任一目标发生版本漂移、文件变化或封面缓存缺失，整笔回滚并明确报错。
- 保持 [Agent 平台契约](../../contracts/agent-platform.md) 既有工具名、权限边界与 REST 错误形状，不破坏内置助手与现有外部客户端。
- 涉及媒体标签写回或源文件回滚仍不在范围内；`intake` 在文件复制启动后、`book_curation` / `book_curation_batch` / `book_rule` 在首期撤销范围外，均显式标为不可撤销。

## 方案

### 1. 数据模型与私有快照（`agent_drafts.revert_values`）

- 在 `backend/src/wildstring/database.py` 新增迁移列 `agent_drafts.revert_values`（默认 `NULL`）与 `reverted_at`（默认 `NULL`）。
- 草案在 `apply_draft()` 实际提交成功的同一写事务内生成并写入精确回滚快照；未应用或迁移前的历史草案 `revert_values` 为 `NULL`，对外 `revertible = false`。
- 草案状态新增终态 **`reverted`**（不可再次 `apply` / `approve` / `revert`；若需重新应用须新建草案，防止来回震荡）。同步更新审计动作 `revert` 与 `draft.reverted` 站内通知。
- **按草案类型（v1）可逆矩阵**：
  - `metadata`：应用时记录 `track_id` 的原始 `overrides`（与 [edits.py](../../backend/src/wildstring/library/edits.py) `metadata_history` 一致）、应用前版本与 `applied_version`；撤销时校验 `track_metadata.version == applied_version`，以 `merge=False` 写回原始 `overrides` 并递进版本、刷新便携侧车。
  - `metadata_batch`：记录逐曲原始 `overrides`、`applied_version` 及连带 `cover_draft_id`（若有）；单事务原子校验全部成员版本一致后统一回滚，连带封面同步回退并标记子草案 `reverted`。
  - `lyrics`：记录完整原 `track_lyrics` 行（`text`、`selected_candidate`、`portable_bundle`、`version` 或原记录不存在标记）、原 `file_version` 与 `applied_version`；撤销时同时校验当前 `track_lyrics.version == applied_version` 与 `LyricsEditor.observed(track_id)` 的 `file_version` 未变化（源文件变则返回 `409 lyrics_file_changed`），**仅限站内会话撤销，禁止经 MCP 触发或读取**。
  - `cover`：记录逐目标原 `artwork_choices` 行（`filename`、`source_url`、`mode` 或原记录不存在标记）、原 `has_cover` 及应用后 `metadata_version`；撤销前校验版本一致且原 `filename` 仍存在于 `artwork/`（若已被清理则返回 `409 cover_snapshot_unavailable`，绝不静默跳过或部分恢复）。
  - `playlist`：记录 `action`（`update` / `create`）、原 `name`、有序 `track_ids`（及不可见曲目原位置保留）与 `applied_version`；`update` 时按版本守卫还原名称与曲目；`create` 时仅在当前 `kind='manual'`、归属本人、且 `version == 1`（未被后续修改）时删除该歌单，否则报 `409 draft_revert_conflict`。
  - **显式不可撤销（首期）**：`intake`（文件复制任务启动后）、`book_curation`、`book_curation_batch`、`book_rule`，统一返回 `409 draft_not_revertible`。

### 2. 冲突守卫与事务边界

- 任何单曲或批量撤销在 `BEGIN IMMEDIATE` 事务中先校验全部目标的当前状态与版本；任一项失配即整笔回滚，返回 `409 draft_revert_conflict` 并附 `conflicts: [{object_id, reason, expected_version, current_version}]`。
- 所有撤销操作同样经 `check_application_actor` 重新核验账号启用状态、角色与库授权，并记录 `agent_audit(action='revert')` 留痕。

### 3. 站内会话接口与 Web 一键撤回交互

- **会话专属接口**（凭据请求返回 `403 draft_revert_session_required`）：
  - `POST /api/v1/agent/drafts/{id}/revert`：校验 `{version}`（`Version` 模型），原子撤销单条已应用草案并推进草案版本。
  - `POST /api/v1/agent/drafts/revert-batch`：接收 `{draft_ids}`（1–50 项，要求同用户且全部可逆），在单事务内逆序（按 `updated_at DESC, id DESC`）完成全成全败回滚。
- **Web 通知与历史双入口**（Android 保持只读 `reverted` 状态与 `draft.reverted` 通知展示，不新增移动端撤销/重型草案详情交互）：
  - `draft.applied` 通知按同一运行 `trace_id` 聚合展示「已应用 N 项 · 撤销全部」直接动作；扩展 [notifications.tsx](../../frontend/web/src/notifications.tsx) 使通知动作支持直接发起 POST 撤销并刷新列表，而非仅路由跳转。
  - Web 整理记录页与已应用草案详情页同步提供单条「撤销此变更」入口（对批量修改与批撤提供二次确认提示）及冲突/不可撤销的清晰说明；`automatic` 模式下 Web 整理页默认直接进入处理记录并提示待确认数量。

### 4. MCP 受限 `revert_draft`（方案 1）

- 暴露 MCP 工具 `revert_draft {draft_id, version}`，严格受以下护栏约束：
  - 凭据须具备 `drafts:apply` scope，且通过该草案类型对应的管理员/所有者校验（共享曲库类型须 `owner`）。
  - **排除 `lyrics`**（遵循外部输出不承载或回传歌词边界，MCP 调用返回 `403 draft_revert_session_required`）。
  - 仅允许撤销当前用户本人应用、且在 **7 天窗口内** 的单条草案（不支持 MCP 批量撤销）；`revert_values` 永不出网。
- 完成 `revert_draft` 后，再在后续独立批次补齐 `lyrics_batch`（支持与 `lyrics` 同等事务撤销）与 `patch_playlist`。

## 验收（按 AGENTS.md §3 定级）

- **级别**：L2（修改共享草案状态枚举 `reverted`、通知组件交互、后端写事务与 Web 入口）。
- **前置核查**：改动 `status` 枚举前，先用 `git grep 'applied'` 反查后端、Web、Android 与 `locales` 中的状态枚举与断言，将枚举扩展作为独立前置提交合入，再落撤销后端与 UI。
- **自动化验证**：
  - `make check`（含 `ruff`、`bandit`、Web 类型与格式、i18n 与文档检查）；
  - `make test-affected` 及逐类型撤销与冲突矩阵单测（版本漂移、本地音频歌词变化、封面缓存被清理、权限/会话隔离、跨库锁排序）；
  - Web 按桌面浅深主题与窄窗口渲染通知与整理记录撤销路径并逐张查看截图；Android 运行 `make android-check`、`make android-test` 验证只读状态枚举兼容。

## 风险与回滚

- **状态枚举扩散风险**：新增 `reverted` 会触及历史列表筛选、图标映射与多端文案，须先做全仓 `git grep` 核对并更新全部映射与测试。
- **方向性误伤风险**：撤销不做静默合并；若出现异常，可通过数据库只读开关或撤销接口特性开关快速关闭撤销入口，既有的 `metadata_history` 与 `agent_audit` 记录完整保留。
- **缓存依赖风险**：`cover` 撤销依赖 `artwork/` 下旧封面实体；若缓存清理逻辑运行过，必须明确拦截并提示 `cover_snapshot_unavailable`，避免清空现有封面。
