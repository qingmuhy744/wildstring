状态：已实施

# MCP 批量歌词草案与同专辑封面复用（`lyrics_batch` + `cover` 复用）

## 目标

1. 新增基于现有 `lyric_scan` 扫描结果的批量歌词草案 `lyrics_batch`（单次 1–50 首、同库），人工确认与按整批事务原子应用/撤销，补齐批量扫描下游写入闭环。
2. 扩展既有 `cover` 草案支持同专辑曲目封面复用（`source_track_id` + `source_metadata_version` + `targets`），不经外部建议即可把已有封面复制到同专辑缺少封面的曲目。

## 不碰的边界

- 不新增第三种整理策略；`lyrics_batch` 在 v1 固定走人工站内确认（需 `preview_digest`），不可加入 `application_policy.kinds` 自动应用，且 MCP `revert_draft` 显式按白名单拦截歌词类草案（仅限浏览器会话撤销）。
- 不新增独立封面工具；复用直接扩展现有 `cover` 草案与 `CoverProposal`，`image_sha256` / `candidate_key` 仍严格归服务端所有。
- 不触发额外外网检索或修改只读导入源，复用封面不从兄弟曲目隐式继承。

## 方案

1. **后端模型与校验**：
   - `LyricsBatchPayload`（`scan_id` + `items: 1..50`）与 `agent_music_drafts.check`/`apply` 校验扫描批次、条目 `ready` 状态、未加歌词锁、当前歌词版本与音频指纹，并逐条复用 `apply_in_transaction(..., require_version=True)` 保证整批同一事务全成全败。
   - `agent_revert` 纳入 `lyrics_batch` 快照与逐条先校验后写入的原子撤销（恢复 `track_lyrics` 及 `lyric_scan_items.status='restored'`），并用显式 `MCP_REVERTIBLE_KINDS` 限制 MCP 撤销。
   - `TrackAssets.raw_cover` 直接读取来源曲目选定/内嵌/同目录/sidecar 原图（不继承兄弟曲目），扩展 `CoverProposal`、`CoverSelections` 与 `create_draft`/`patch_draft` 支持同专辑复用。
2. **Web / Android / 契约同步**：
   - 先行确认 `git grep -n "metadata_batch"` 与 `draftKindLabel` 全端开关：Web 补充 `lyrics_batch` 折叠差异预览、二次撤销确认与封面复用说明；Android 在 `draftKindLabel` 与 Web 审核拦截列表纳入 `lyrics_batch`；同步 `contracts/agent-platform.md` 与 `docs/product/agent-application-policy.md`。

## 验收（按 `AGENTS.md §3` L2）

- `make check`（含 Ruff、Bandit、Prettier、`tsc`、i18n 键、过时测试断言与文档链接检查）。
- 后端 `pytest` 覆盖 `lyrics_batch` 校验/手动策略/`preview_digest`/整批回滚/原子撤销/MCP 拦截，以及 `cover` 复用快照、`/cover-preview`、跨专辑冲突、源文件变化与回滚。
- Web 构建与桌面 Playwright（`draft-revert.spec.ts`、`agent-platform.spec.ts`、`mcp-drafts.spec.ts`），并在 1360px/900px 浅深主题下由视觉审查代理逐张查验截图。
- Android `make android-check && make android-test`（含 `draftKindLabel("lyrics_batch")` 单元测试）。

## 风险与回滚

- 批量歌词或封面写错将扩大影响面：所有写入与撤销全部运行于单数据库 `BEGIN IMMEDIATE` 事务并先校验全量版本/指纹；任一项冲突立即整体回滚，不留半应用或半撤销状态。
