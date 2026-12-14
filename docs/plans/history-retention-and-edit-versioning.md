状态：已确认

# 编辑版本历史、保留策略与歌词质量升级（Phase A + B + C）

## 目标

1. **清理死表与有界历史保留（Phase A）**：
   - 在 Schema 77 直接 `DROP TABLE IF EXISTS metadata_history`（不迁移旧死表行）。
   - 为 `agent_drafts`、`agent_audit`、`agent_events` / `agent_notifications` / `agent_deliveries`、`lyric_scan_batches` / `lyric_scan_items`、`provider_jobs` / `metadata_suggestions` / `provider_task_reviews`、运行流水（`admin_jobs`、`import_runs`、`scan_runs`、`scan_errors`、`book_scan_jobs`、`agent_tasks`）、`edit_history` 与 `data/artwork/` 孤立文件建立有界保留与清理机制（后台自动轮询 + 仅 `owner` 可用的手动 dry-run 预览与执行清理）。
   - 升级 MCP 工具 `get_lyrics_quality`：返回头 5 行 + 尾 5 行预览（超过 10 行时省略中段并返回 `omitted_middle_lines`），补充时间轴单调性与覆盖率指标。
2. **歌曲元数据与歌词编辑历史（Phase B）**：
   - 建立 Schema 77 通用 `edit_history` 表（`object_kind` 支持 `track_metadata`、`track_lyrics`、`album_metadata`、`cover`），记录人工编辑、批量编辑、AI 草案应用、AI 撤回、版本恢复、侧车同步、重绑、在线候选应用与歌词扫描恢复等全部写路径。
   - 提供只读分页列表、详情对照与“作为一次新编辑恢复”接口（沿用乐观锁与文件签名校验，支持恢复后再重做）。
3. **专辑简介、封面版本历史与共享封面保护（Phase C）**：
   - 将 `album_metadata` 与 `cover` 写入路径纳入 `edit_history`，在专辑重命名迁移专辑记录时同步迁移关联历史。
   - 抽取共享 `artwork/` 引用核对模块，在侧车导出清理、手动运维清理和库删除时保护仍被 `edit_history`、活动草案或可撤回快照引用的封面 blob。
   - 在 Web 端曲目编辑器、专辑编辑器新增「历史版本」页签，并在管理中心「服务器状态」下为 `owner` 提供「历史记录与空间清理」卡片。

## 不碰的边界

- 不改动 `frontend/android/`、`AGENTS.md`、`DESIGN.md`，也不扩展到播客或书架版本历史。
- 不向 MCP 暴露读取全量编辑历史或恢复任意历史版本的工具，也不向 MCP 暴露管理员清历史工具。
- AI 应用策略保持既定对称规则（单曲 `lyrics` 可由用户勾选自动应用，`lyrics_batch` 保持人工确认），7 天 MCP 撤回窗口内的已应用草案绝不被清理。
- 已有认证、权限边界与导入源只读原则保持不变。

## 方案

- **数据库与保留阈值**：
  - `rejected` / `reverted` 草案：30 天；`applied` 草案：90 天（且不低于 7 天 `MCP_REVERT_WINDOW`）。
  - `agent_audit`：跟随被清理草案或超过 180 天后清理。
  - 已结束歌词扫描批次：每库保留最近 10 批且不超过 30 天（仅整批清理，跳过活动批次）。
  - 已结束联网候选任务：超过 30 天清理（跳过仍被未决草案引用的任务）。
  - 后台运行流水：每库保留最近 20 条且不超过 90 天（跳过运行/排队任务）。
  - 通知与送达流水：已读 30 天 / 未读 90 天，仅清理不再被通知或投递记录引用的孤立事件。
  - `edit_history`：每对象最多保留 20 版且不超过 180 天。
  - `artwork/` 孤立文件：在检查所有引用来源（`artwork_choices`、活动或可撤回 `agent_drafts`、`edit_history(cover)`）后回收，并跳过 10 分钟内新写入文件。
- **提交拆分（同分支单 PR，共 4 个逻辑提交）**：
  1. `feat(history): drop dead metadata_history and add edit_history for tracks`
  2. `feat(retention,mcp): add history retention cleanup and enhance get_lyrics_quality`
  3. `feat(history): extend edit_history to album descriptions and covers with blob protection`
  4. `feat(web): add edit history timelines and admin history cleanup UI`

## 验收（按 AGENTS.md §3 定级）

按 **L2** 验收（触及管理页、共享编辑弹窗、共享契约与数据库结构）：
- `make check`（全部预提交钩子）与 `git diff --check` 通过。
- `make build-web` 通过。
- 后端受影响及新增 Pytest 顺序执行全过（Schema 77 迁移、全部写路径历史记录、恢复与重做、乐观锁 409、权限 403、8 类保留清理及封面引用保护、`get_lyrics_quality` 指标与头尾预览）。
- Web 桌面端 Playwright E2E（含真实后端交互）及浅色/深色主题 × 1360×900 / 1024×768 视觉截图检查通过，无横向溢出。

## 风险与回滚

- 先通过 `git grep` 排查断言 `metadata_history` 与 `get_lyrics_quality` 返回结构的现有测试并同步更新，避免遗漏旧断言。
- 清理工具采用进程内互斥锁与只读干跑预览（`preview`），且默认阈值对 7 天撤回窗口与运行中任务留足保护，防止误删正在引用的候选或封面文件。
- 若需回滚，可在合入前关闭分支或按单个 PR 整体回退；数据库升级仅删除无消费者的 `metadata_history` 死表并新增独立表，不破坏既有核心曲库数据。

## 歌词 MCP 准入评审

- 现有单次 `get_lyrics_quality` 只看开头，长歌不能核对结尾，也无法区分静态文本与部分时间戳缺失。保留一次调用，缩减为最多十行，返回省略行数与整首有效行的时间戳覆盖率、非递减性。对齐播放器使用的时间轴，无法推断归一化前的文件顺序或判断错词。
- 只改既有只读工具的返回投影与描述。输入 Schema、库授权、`library:read`、幂等性及错误路径不变。继续从本曲的本地有效歌词计算，不新增外部请求、全库扫描或写操作，不公开历史快照。
- 用合成曲目在 stdio 和 HTTP 实测工具目录、短歌、截断、跨库隔离与无效入参。草案版本冲突由原有双传输回归覆盖。
- 实测 HTTP `library:read` 目录（紧凑 UTF-8 JSON）11,399 → 11,398 字节，工具定义 571 → 570 字节。30 行合成 LRC 的结构化结果 1,308 → 891 字节。生成的 Schema 仍要求 `track_id`，可选 `library_id`，两者均为 1–128 字符，不允许额外字段。只读、幂等提示为真，破坏性、开放世界提示为假。双传输均覆盖长歌、无权曲目 `track_not_found` 及空 ID `agent_invalid_input` 的 `issues`。
