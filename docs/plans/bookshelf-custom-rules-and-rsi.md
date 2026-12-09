状态：已确认

# 书库级自定义系列规则与轻量 RSI（Schema 70）

## 目标

围绕书库级系列推断与可控自我改进（RSI）交付最小闭环，已根据 `main@9193225e` 源码交叉核对收口：
1. **书库级系列规则（`series_aliases` + `noise_words`）**：在不触碰展示书名、不覆盖人工锁定与 sidecar 源数据的前提下，统一进入 `scan` / `rescan_book`、毫秒级纯 DB `series_only` 预览，以及 `apply_to_existing` 事务更新。
2. **权限与并发收口**：对 `owner` 与具备 `books:manage_libraries` 且有该书库可见性的 `librarian` 开放规则读写、预览、规则草案生成与审批，同时补齐 `book_libraries.version` CAS 竞争窗口。
3. **轻量 RSI（独立 `book_rule` 草案）**：同步触发生成、强制人工审阅、服务端实测库内精确命中与 `preview_digest`、整份基线替换应用，绝不自动生效。

## 不碰的边界

- 不修改 `AGENTS.md` 与 `DESIGN.md`；不改动导入源目录中的只读文件。
- 规则作用域严格限定为 **`series_only`（`series_name` / `series_index` 默认推断）**，绝不修改任何书目的展示 `title`，不更改多碟片/多载体折叠归属，也不改动 `ignore_patterns_json` 或触发 `ignore_pending`。
- 首版不做自定义命名模板 DSL、不做用户正则表达式（规避 ReDoS）、不持久化库级 AI 提示词默认值（沿用单次整理传入的 `instructions`）。
- 候选聚类 `detect_book_curation_candidates` 不套用自定义规则，防止 RSI 证据面与疑点筛查发生漂移。
- 原 `PUT /api/v1/book-libraries/{library_id}` 保持 `owner` 专属；`librarian` 入口仅读写规则字段，绝不暴露 `managed_root` 与物理 `source_roots`。
- 移动端与桌面原生客户端 UI 不纳入本方案，后续按需独立安排。

## 方案

分两批单写串行实施（Batch 1 后端与契约 → Batch 2 Web 界面与视觉验收）：

### Batch 1：Schema 70、单一规则引擎、规则 API 与轻量 RSI 后端

1. **数据库 Schema 70 极简加列**（`backend/src/wildstring/database.py`、`backend/src/wildstring/books/schema.py`）：
   - `SCHEMA_VERSION = 70`，在 `database.initialize` 的 `if current < 70` 分支调用 `migrate_book_rules(connection)`（函数内部 `BEGIN IMMEDIATE` → `PRAGMA table_info` 幂等补列 → 将已有含 `series_name` / `series_index` 锁或覆写标记的书初始化为 `series_origin = 'manual'` → `PRAGMA user_version = 70` → `commit`）。
   - `books/schema.py` 的 `TABLES` 同步补列（不新建规则表，复用 `book_libraries.version` 乐观锁）：
     - `book_libraries.book_rules_json TEXT NOT NULL DEFAULT '{}'`
     - `books.series_origin TEXT NOT NULL DEFAULT 'scan' CHECK(series_origin IN ('scan','sidecar','rule','manual'))`
   - `_serialize_library`（`books/router.py`）读取 `book_rules_json` 时做 `json.loads` 容错，避免单条异常 JSON 阻断书库列表。

2. **单一规则解析器与一致性保证**（新建 `backend/src/wildstring/books/series.py`，集成进 `books/service.py`、`books/metadata.py`、`library/sidecar.py`）：
   - **规则结构与校验**：
     - `series_aliases`：`normalize(alias) -> canonical` 映射，上限 256 条，单条 1..200 字符；保存/校验时使用 `library.metadata.normalize`（NFKC + casefold + 空白折叠）规范化并自动展开多跳别名链至终点；检测到环（如 `A -> B -> A`）返回 `422 book_rule_alias_cycle`，运行期严格一跳确定性命中。
     - `noise_words`：字面清洗词列表，上限 64 条，单条 1..60 字符。
   - **顺序与防误伤**：
     - 先沿用原清洗流程抽取出 `series_index`（不破坏 `_numbered_title` 与兄弟目录匹配器）；
     - `noise_words` 仅作用于最终 `series_name` 规范化：`NFKC → noise_words 清洗 → 既有括号/编码标签剥离 → 修剪分隔符 → 1 跳 series_aliases 映射`；
     - ASCII token 使用大小写不敏感词边界匹配（`(?<![A-Za-z0-9])…(?![A-Za-z0-9])`），非 ASCII / CJK token 按分隔符整段匹配，按长度降序单遍清洗；若清洗结果为空则回退原值。
     - `_series_layout` 兄弟目录兜底分支与 `_series_defaults` 统一接入同一纯函数解析器 `books/series.py`。
   - **单一真实来源与成对锁/来源保护**：
     - `scan()`、`rescan_book()`、纯 DB `preview`、`apply_to_existing` 共同调用 `books/series.py`，消除应用后下次扫描又被改回的问题。
     - `directory_metadata`（`sidecar`）、`restore_book`（`sidecar`）、人工编辑 `books/metadata.py`（`manual`）、规则应用与扫描（`rule` / `scan`）写入时同步维护 `books.series_origin`。
     - `series_name` 与 `series_index` 按**成对保护**处理：任一字段在 `locked_fields ∪ overrides` 中，或 `series_origin IN ('sidecar', 'manual')` 时，整对跳过，计数分别计入 `locked_protected` 与 `sidecar_protected`。

3. **并发 CAS 修复与书库规则 API**（`backend/src/wildstring/books/router.py`、`books/service.py`、`agent_book_curation.py`、`contracts/bookshelf.md`）：
   - 修复现行并发缺口：将 `agent_book_curation.py` 的 `_apply_patterns` 等所有 `book_libraries` 写入统一补齐 `WHERE id=? AND version=?` CAS 更新；规则保存/应用接入 `Books.write(library_id)` 文件锁与 `storage.check_busy`。
   - 新增/收口接口（均要求 `books:manage_libraries` + `library_record` 库可见性，`owner` 与 `librarian` 可用，`editor` 与 `listener` 拒绝）：
     - `GET /api/v1/book-libraries/{library_id}/rules`：返回 `{rules, version, updated_at}`，供编辑器与草案预览回填。
     - `POST /api/v1/book-libraries/{library_id}/rules/preview`：纯 DB 毫秒级只读干跑，明确返回 `scope: "series_only"`、`excludes: ["titles", "sidecars", "unscanned_files", "shell_ambiguity"]`、待变更书目 `changes`（`book_id`、原/新 `series_name` 与 `series_index`）、`locked_protected` / `sidecar_protected` 跳过计数，以及防漂移 `preview_digest`。
     - `preview_digest` 绑定：规范化后的规则文档、`book_libraries.version`、`apply_to_existing` 布尔值、库内候选书排序快照 `(book_id, metadata_version, series_name, series_index, series_origin, locked_fields, overrides)`，以及最近一次成功 `book_scan_jobs.id`。
     - `PUT /api/v1/book-libraries/{library_id}/rules`：校验 `version` 乐观锁；支持 `apply_to_existing: bool = False`。开启 `apply_to_existing` 时必须携带 `preview_digest`，在 `BEGIN IMMEDIATE` 内重算并比对；若库状态、扫描代次或规则版本漂移则返回 `409 book_rule_preview_stale`，否则同事务更新 `book_libraries.book_rules_json`（`version=version+1`）及受影响未锁定书目并更新 `series_origin='rule'`。

4. **轻量 RSI：`book_rule` 独立草案与 `rule-draft` 接口**（`agent_models.py`、`agent_book_models.py`、`agent_book_curation.py`、`agent_platform.py`、`agent_tool_schemas.py`、`agent_application.py`、`agent_notifications.py`、`agent_routes.py`、`contracts/agent-platform.md`）：
   - **同步生成接口**：`POST /api/v1/agent/book-libraries/{library_id}/rule-draft`（同步 `200`，120–150s 超时，可接受可选 `source_draft_id` / `instructions`；无有效新规则时返回 `200 {status: "skipped_clean"}`，不新建易失内存 `202` 轮询任务）。
   - **证据收集与脱敏**：收集该书库近期已采纳的系列整理记录（或指定批量草案结果）及当前库内系列分组概览，沿用 `agent_book_curation` 物理源路径脱敏规则；模型仅提出候选 `series_aliases` / `noise_words` 与证据书目 ID，由**服务端执行真实 `series_only` 干跑**量化库内精确影响范围与跳过数，并计算 `preview_digest`。
   - **整份替换语义与防冲突**：草案载荷固定包含 `base_rules`、`proposed_rules`、`apply_to_existing` 与服务端实测摘要；应用时在 `BEGIN IMMEDIATE` + `Books.write(library_id)` 内校验 `book_libraries.version`、`book_rules_json` 摘要及重算 `preview_digest` 全匹配后整份替换 `book_rules_json`（避免增量合并“复活”已删除词条），失配返回 `409 book_rule_preview_stale`。
   - **全链路字面量白名单与权限补齐（13 处同步点）**：
     - 后端：`agent_models.py`（`DraftKind` 增入 `"book_rule"` 及其校验）、`agent_platform.py`（`BOOK_DRAFTS`、`PREVIEW_REQUIRED`、visible/list/patch/apply SQL 与分派、`check_draft_payload`、`refresh_music_tracks` 例外；且在 create / patch / approve / apply 四处对 `book_rule` 显式校验 `books:manage_libraries` + `library_record`，严防 `editor` 越权）、`agent_tool_schemas.py`（enum + `oneOf`）、`agent_application.py`（排除出自动应用 `KINDS` 与 `maybe_apply_created_draft`）、`agent_notifications.py`（补入书库级可见性判断，防止通知推给无权用户）、`agent_book_curation.py`（扩展 `retire_stale_drafts` 在规则变化或冲突后作废过期 `book_rule` 草案）。
     - 对应前端与策略校验同步预留：`agent-workbench.tsx`、`application-policy.tsx`。

### Batch 2：Web 规则管理、批量整理后提炼入口与草案审阅 UI

1. **书库管理规则区**（`frontend/web/src/book-libraries-admin.tsx`、`locales/{zh-CN,en}.json`）：
   - 在详情页 `<dl className="library-overview">` 后、维护区前增加「系列识别规则」分区，对 `owner || librarian` 渲染（保持非 owner 不渲染 `managed_root` / `source_roots`）。
   - 支持编辑 `series_aliases` / `noise_words`、切换「同时应用到现有未锁定书目」、一键触发 `series_only` 预览并展示变更列表与保护计数、以及「让 AI 提炼规则草案」显式按钮。
   - 严格落实边界态与防错：`scanJob?.status === 'running'` 或 `activeJob` 时禁用保存/应用并提示任务占用；完整覆盖 `Loading / Empty / Error / 409 stale`（409 仅展示明确提示与「重新预览」按钮，无冗余解释文案）。
2. **批量整理后轻入口**（`frontend/web/src/book-curation-batch.tsx`）：
   - 仅当批量任务完成、存在已应用草案且当前用户为 `owner || librarian` 时，在主按钮旁渲染次级按钮「从本次整理提炼库规则」，点击后调用 `rule-draft` 并在有新草案时跳转/提示前往待确认队列。
3. **整理收件箱审阅组件**（`frontend/web/src/agent-workbench.tsx`、`book-curation.css`）：
   - 新增 `BookRuleDraftPreview` 分支与 `book_rule` 标签映射，展示增删对比、服务端实测受影响书目与跳过数、以及 `409` 重新预览触发；将 `book_rule` 审阅权限收紧为 `owner || librarian`。

## 验收（按 AGENTS.md §3 定级）

本次跨数据库 Schema、后端核心扫描/Agent 平台、契约与 Web 多处共享组件，按 **L2** 执行（合入前补跑完整 CI 覆盖 L3）：

- **动工前基线反查**：先用 `git grep` 检索依赖 `SCHEMA_VERSION`、`DraftKind`、`BOOK_DRAFTS`、`book_libraries` 返回结构及草案权限矩阵的所有后端与前端测试（并核对 Android/桌面端测试是否断言未知字段报错），列出待更新用例后开始改动。
- **Batch 1 验证**：
  - `make check` 全部钩子通过；
  - 针对 Schema 69 → 70 升级迁移、`books/series.py` 纯函数（aliases 展开/判环、noise_words ASCII/CJK 边界、不破坏 `_numbered_title`）、`scan` ↔ `preview` ↔ `apply_to_existing` 一致性、`sidecar`/`manual`/成对锁保护、`librarian` vs `editor` 权限隔离、`version` + `book_rule_preview_stale` 并发 `409`、`rule-draft`（含路径脱敏与 `skipped_clean`）及 `book_rule` 通知隔离补充并跑通完整 Pytest。
- **Batch 2 验证**：
  - `make check` 与 `make test-affected-desktop` 全通过（包含新增的规则编辑/预览/`409` 恢复、`book_rule` 审阅及批量后提炼 Playwright E2E，并验证 `librarian` 与 `editor` 权限矩阵）；
  - 使用隔离合成曲库按桌面常规/窄窗口（如 1360px / 1024px）在浅深主题下真实渲染受影响页面并逐张查看截图，确认对齐、间距、状态切换与无横向溢出；
  - 交付前推送 PR 运行完整云端 CI（含后端、Web E2E 全分片、Android/iOS/macOS 构建与 CodeQL）。

## 风险与回滚

- **高风险点与防呆**：
  1. 修改 `SCHEMA_VERSION = 70` 与 `DraftKind` / `BOOK_DRAFTS` 字面量白名单前，先用 `git grep` 清点全部测试与序列化断言，防止漏改某处引发 404/422 或跨用户通知泄露。
  2. `noise_words` 若误剥离书名编号前缀或空串覆盖系列名，会导致已有系列被拆散；通过先抽索引再洗名、空值回退原值、单遍最长匹配与单元测试兜底控制风险。
  3. 仅依赖 `book_libraries.version` 无法感知 `scan` 修改书行导致的 `preview` 过期；通过 `preview_digest` 纳入候选书 `metadata_version` 与最近成功 `book_scan_jobs.id` 在事务内强校验兜底。
- **回滚策略**：
  - Batch 1 与 Batch 2 拆分为独立可审阅提交，功能尚在分支或未进入发布标签前可直接回退或撤回功能开关；`books/series.py` 纯函数规则为空时严格退化为 Schema 69 原有默认行为，零规则书库零行为变化。
