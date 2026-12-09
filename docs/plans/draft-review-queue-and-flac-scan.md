状态：已实施

# 待确认草案连续审阅与 FLAC 有声书扫描修复

## 目标

1. 让「整理 → 待确认」支持详情页内连续审阅：顶部展示队列位置与上/下一条切换，采用方案 A 在应用或拒绝后自动进入下一条待确认草案；若同书目还有已失效的旧待确认草案，事务内自动归档为 `rejected` 并标记对应未读通知。
2. 修复 `Books.audiobook` 在扫描 FLAC/Ogg/Opus 音频时将 MP4 标签键名（如 `©aut`）传入 Mutagen Vorbis 字典触发 `ValueError` 的崩溃（曾导致《盗墓笔记1 七星鲁王宫》扫丢并记为 `book_scan_file_unavailable`）。

## 不碰的边界

- 不修改 `AGENTS.md` 与 `DESIGN.md`。
- 不改变手动编辑书目后触发旧草案 `409 book_curation_conflict` 的安全校验。
- `artist` / `albumartist` 不代填有声书 `author` / `narrator`，保持原有显式字段语义。

## 方案

1. **后端 — 同书失效草案自动归档**（`agent_book_curation.py`、`agent_platform.py`、`agent_notifications.py`、`contracts/agent-platform.md`）：
   - `apply_draft` 应用 `book_curation` 成功后，在同一事务内重新查询更新后的 `books` 行计算新 `state_digest`，找出同用户同 `book_id` 且 `state_digest` 已过期的其它 `pending`/`approved` 书目草案。
   - 将这些旧草案更新为 `status='rejected'`、`result={"superseded_by": applied_id, "reason": "book_state_changed"}`，并将对应的 `draft.pending` 未读通知标为已读；同时修正 `agent_notifications.py` 对 `book_curation` 草案通知使用 `book_libraries` 可见性校验（避免误用音乐库 `library_visible` 过滤）。
   - 仅当存在归档项时，在已应用草案的 `result` 中附加 `superseded_draft_ids`。
2. **后端 — FLAC/Vorbis 标签兼容性**（`books/service.py`）：
   - `audiobook` 内的 `text()` 读取 `tags.get(key)` 时捕获 `ValueError` 并继续尝试后续键名。
3. **前端 — 连续审阅队列与已拒绝/已归档状态文案**（`agent-workbench.tsx`、`workspace.css`、`locales/{zh-CN,en}.json`）：
   - 详情页顶部增加 `.draft-detail-nav`，显示当前条目序号（`tabular-nums`）和 `上一条` / `下一条`。
   - 待确认列表下应用或拒绝成功后自动刷新列表：若仍有待确认草案，直接切换到下一条并展示状态提示（含自动归档同书旧草案数量）；若已清空则停留在当前结果卡。
   - 修复 `rejected` 状态详情页原先落回待确认文案的问题，区分普通拒绝与自动归档说明。

## 验收（L2）

- 后端新增回归测试覆盖同书失效草案自动归档（含通知已读与手工改书仍返回 409）及缺省 `author` 的 FLAC `DISC/` 目录扫描。
- Playwright 新增多草案队列导航、应用后自动跳下一条与同书旧草案归档、末条停留及处理记录文案测试。
- 执行 `make build-web`、`make check`、`git diff --check` 与 `make test-affected`，并按 1360×900、1024×720、390×844 浅深主题逐张复查截图；重启 Paseo `local-test` 确认健康且真实样例曲库重扫完成。

## 风险与回滚

- 自动归档依赖事务内重新读取最新的 `books` 行，若误用更新前快照会导致漏归档或误归档；通过重新 `SELECT * FROM books` 与回归测试约束。
- 该批改动独立封装于后端 `agent_book_curation.py` / `books/service.py` 与前端 `agent-workbench.tsx`，可直接按文件回滚。
