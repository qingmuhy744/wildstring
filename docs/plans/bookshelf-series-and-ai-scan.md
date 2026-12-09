状态：已实施

# 书架系列聚合、扫描识别增强与按需 AI 整理

## 目标

围绕现有「系列（`books.series_name` + `books.series_index`）」模型交付整套端到端整理体验（零数据库 Schema 迁移，保持 Schema 69）：
1. 让杂乱的真实多卷目录（单子目录套壳、书名后紧跟卷号如 `盗墓笔记1/7/8`、顶层全集 TXT）能按确定性本地规则自动挂入同一系列；书架首页默认按系列折叠显示，支持展开查看全集与分卷、平铺切换与系列筛选。
2. 支持纯本地确定性疑点筛查（`detect_book_curation_candidates`），并在「手动扫描书库（默认关闭、先规则后按需组队）」「书架批量管理多选」「对话助手」入口触发受控 AI 批量整理。
3. 新增整批书目整理草案 `book_curation_batch`（列入 `PREVIEW_REQUIRED` 且永不自动应用），与单书 `book_curation` 共同进入「整理 → 待确认」人工确认队列，在书库写锁内原子校验 `state_digest` 后一并应用并归档失效旧草案。

## 不碰的边界

- 不修改 `AGENTS.md` 与 `DESIGN.md`；不改动或删除导入源目录中的只读文件。
- 不升级数据库 Schema，不建立独立 `series` 表或多目录合并表，保持同一系列内可并存多本独立电子书与多部有声书。
- 不做多目录有声书合并与拆卷。
- Android / macOS / iOS 原生端 UI 留待后续独立批次，不与本批混改（旧客户端调用 `GET /api/v1/books` 默认保持不分组返回 `group_by_series=False`）。

## 方案

分两批单写串行实施（Batch 1 → Batch 2）：

### Batch 1：系列扫描与检索、本地疑点筛查、`book_curation_batch` 与多书 AI 整理后端

1. **系列扫描规则增强与纯本地疑点筛查**（`backend/src/wildstring/books/service.py`）：
   - `_series_layout`：单次遍历穿透仅包含单个子目录且本身不含音视频/电子书的外壳目录（加 `OSError` 容错）。
   - 修复 `_clean_series_title` 与 `_numbered_title`：剥离演播/年份/编码/括号/作者噪音后按 ` - ` 分段匹配前缀+1–3 位卷号（兼容 `盗墓笔记7 - 邛笼石影` 与 `周建龙 - 盗墓笔记7 - 邛笼石影`），同一祖先目录下要求至少 2 个不同卷号才归为系列（避免误判《1984》或孤立卷）。
   - `_series_defaults`：允许顶层/祖先目录全集 TXT 剥离《》与「作者：…」后匹配挂入系列（`series_index=None`），保留 `directory_metadata` 对显式 `series_index=None` 的写入支持。
   - 新增纯本地规则 `detect_book_curation_candidates(db, library_id, seed_book_ids=None, *, limit=30)`：结合同系列、同相对祖先目录或清洁前缀扩展邻近书目，标记 `noisy_title`、`missing_credits`、`unassigned_series_sibling`、`pending_skipped_files`、`unpaired_same_dir_carrier`（绝不返回物理路径）。
   - `Books.scan()` 新增只读统计字段 `affected_book_ids` 与 `ai_candidate_count`。
2. **系列列表与书架分组检索接口**（`backend/src/wildstring/books/router.py`、`contracts/bookshelf.md`）：
   - `GET /api/v1/books/series`：返回全部非空匹配系列摘要（`book_count >= 1`，按最近进度与系列名排序），严谨计算 `has_cover` 与 `cover_book_id`（无封面书时不泄露无效 ID）。
   - `GET /api/v1/books`：保持 `group_by_series: bool = False` 默认兼容；开启且未指定 `series_name` 时在分页前将 `>= 2` 册同系列书折叠为 `entry_kind="series"` 卡片；指定 `series_name` 时固定返回平铺成员（全集 `series_index IS NULL` 在前，其余按 `series_index` 升序）。
3. **`book_curation_batch` 草案与统一 `curate-batch` 接口**（`agent_models.py`、`agent_book_models.py`、`agent_book_curation.py`、`agent_platform.py`、`agent_application.py`、`agent_notifications.py`、`agent_tool_schemas.py`、`agent_ai.py`、`agent_routes.py`、`contracts/agent-platform.md`）：
   - 新增 `book_curation_batch`（1–50 本、唯一 `book_id`、无重复 `skipped_files.item_id`），列入 `PREVIEW_REQUIRED` 且排除在自动应用 `KINDS` 之外；`write_lock` 按升序 `library_id` 获取书库锁防死锁，单事务原子校验全部 `state_digest`（失配整批 `409 book_curation_conflict` 回滚），扩展 `retire_stale_drafts` 归档关联 `book_curation` 与 `book_curation_batch` 过期草案并同步已读通知；修复跨库/单库书目草案通知可见性。
   - 更新助手系统提示词，指导批量整理系列归属时使用 `book_curation_batch`。
   - 新增 `POST /api/v1/agent/book-libraries/{library_id}/curate-batch`（`mode: "scan" | "selection"`）与 `GET /api/v1/agent/book-curation-jobs/{job_id}`：`mode="scan"` 先跑本地疑点检测，0 疑点直接返回 `200 skipped_clean` 且 0 次模型调用；否则在后台线程仅向模型传入脱敏后的公开元数据、相对目录/文件名线索与 `state_digest`（预登记摘要），受控调用 `list_books` / `get_book_detail` / `skipped_files` / `create_draft(auto_apply=False)`，完成后更新任务状态。

### Batch 2：Web 书架系列 UI、多选批量 AI 整理、扫描按需开关与草案预览

1. **书架系列视图与多选 AI 整理**（`frontend/web/src/bookshelf.tsx`、`bookshelf.css`、`locales/{zh-CN,en}.json`）：
   - 首页默认 `group_by_series=true` 显示系列叠卡与 `共 N 册`，支持点开系列详情页（`← 返回书架`，全集在前、分卷按 `series_index` 升序）、「全部系列」筛选下拉框及「按系列 | 平铺全部」切换。
   - 「批量管理」自动切平铺，多选同库书目后支持「AI 整理」（弹窗选模型连接、调用上限与可选指令，提交 `curate-batch(mode="selection")`、轮询进度并直达「整理 → 待确认」；跨库勾选时温和提示单库限制）。
2. **书库详情扫描按需 AI 开关**（`frontend/web/src/book-libraries-admin.tsx`、`locales/{zh-CN,en}.json`）：
   - 仅本地书库且存在可用 AI 模型连接时，在扫描区展示默认关闭的「扫描后按需启用 AI 识别」复选框及模型/次数设置；先完成纯规则扫描，再带着 `affected_book_ids` 调用 `curate-batch(mode="scan")`，清晰呈现跳过、进行中、草案就绪与失败后的下一步提示。
3. **待确认工作台整批草案预览**（`frontend/web/src/book-curation-draft.tsx`、`agent-workbench.tsx`、`book-curation.css`、`agent-api.ts`）：
   - 渲染 `book_curation_batch` 汇总与分书对比，接入现有连续审阅队列（上下条切换、确认/拒绝后自动前进与失效草案提示）。

### Batch 3：分盘副标题折叠与 Web 系列连播

1. **分盘目录副标题折叠与根目录守卫**（`backend/src/wildstring/books/service.py`、`contracts/bookshelf.md`）：
   - 扩展 `DISC_DIRECTORY` 支持 `CD01 七星鲁王宫`、`Disc 2 - 深入`、`DISC - Bonus` 等带副标题分盘目录归并并按碟号排序，排斥 `Disc World`、`CD Player Manual`、`CD2015` 等普通书名。
   - `_audio_folder` 增加 `directory.parent != root` 守卫，防止 `source_root/CD1/` 直接折叠为整个书库根目录。
2. **Web 有声书默认「系列连播」与跨书防写脏修复**（`frontend/web/src/book-reader.tsx`、`player.tsx`、`bookshelf.css`、`locales/{zh-CN,en}.json`）：
   - 修复 `useBookAudioSession.open()` 切换书目时旧进度竞态，新增纯函数 `selectNextSeriesAudiobook`（同库、有声载体、`series_index` 严格递增且唯一、演播者集合归一化一致）与默认开启的「系列连播」偏好（`wildstring:book-series-autoplay`）。

## 验收（L2）

- **需同步调整的既有测试**：`frontend/web/tests/bookshelf.spec.ts` 中默认创建同系列两本书后直接在首页点击标题的用例（先点开系列卡或切平铺再进入单书）。
- **新增测试**：覆盖《盗墓笔记》复杂目录与《1984》防误判、本地疑点检测与干净增量跳过、`/books/series` 与 `group_by_series` 分页/封面/排序、`book_curation_batch` 原子回滚/排序锁/永不自动应用/失效草案归档/通知可见性、`curate-batch` `skipped_clean` 与 `scan`/`selection` 全路径、无物理路径泄露断言及 Web Playwright E2E 与浅深主题截图。
- **L2 验收**：`make build-web`、`make check`、`git diff --check`、`make test-affected`，并由只读子代理逐张核查 `1360×900`、`1024×720`、`390×844` 浅深主题截图；完成后重启 `local-test` 验证健康状态与 Schema 69 运行库。

## 风险与回滚

- 全程零 Schema 迁移（保持 Schema 69），保持既有 API 默认行为（`group_by_series=false`、`POST /scan` 纯规则兼容），任何异常可按批次粒度审查或通过 Git 回滚；`curate-batch` 不阻断本地导入。
