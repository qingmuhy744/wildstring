# 播客目录搜索契约

设计依据参考 audiobookshelf 的 iTunes 搜索方式。

## 范围与原则

- 目录来源仅 Apple Podcasts（iTunes Search API），无需密钥；不接入 Podcast Index。
- 默认并行搜索 `us`、`tw`、`cn` 三个区域，按规范化 RSS 地址与 `collectionId` 合并去重，结果标注来源区域。区域默认值来自 `WILDSTRING_PODCAST_SEARCH_REGIONS`，最多 5 个，非法区域在启动 / 请求时报 `podcast_search_region_invalid`。
- 已有播客库添加权限的账号可以搜索及预览。只读成员可以浏览库内节目并关注，添加新节目需要 `contributor` 或更高角色。
- 少儿不宜节目依据 `collectionExplicitness == "explicit"` 只打标记（`explicit: true`），默认不过滤。
- 预览不写入数据库；只有确认「添加并关注」才调用既有 `POST /api/v1/podcasts`。
- 同一节目只按 `itunes_id` 或规范化 RSS 地址（含重定向后的地址）匹配，绝不按标题匹配。

## 接口

### 库内内容搜索

`GET /api/v1/podcasts/content-search?q=&limit=&mode=` 搜索当前账号已勾选播客库中的单集标题、Show Notes 和就绪逐字稿。去除首尾空白后，`q` 需为 1–200 个字符。`limit` 默认 25，范围 1–50。`mode` 默认 `hybrid`，传 `keyword` 仅做关键词匹配。请求只读取本服内容，不访问 Apple 目录。

- 响应含 `items` 和 `semantic_available`。每集最多一条，返回 `kind=podcast`、`podcast_id`、`podcast_title`、`episode_id`、`episode_title`、`snippet` 和 `match_kind=exact|semantic`。逐字稿命中保留 `start_sec` 和已知的 `speaker`，优先校订稿。标题与 Show Notes 不附播放位置。
- 关键词按发布时间倒序，同集优先首条匹配发言。有[授权节点](compute.md#文本向量)在线且有可用索引时，按余弦距离取相似度为正的候选，与关键词结果按单集做倒数排名融合（RRF）。两路各取前 50 条，按每路最佳名次加权，命中同一集时保留关键词摘录和定位。仅语义命中的逐字稿片段定位到同一说话人合并时间窗的第一句。
- 节点离线、无索引、推理失败或等待约 2.75 秒超时时保留关键词结果，`semantic_available=false`。[档案检索](agent-platform.md#档案检索)中的播客使用相同逻辑。按已确认人物筛选的[跨集发言检索](podcast-people.md#跨集查找发言)继续单独匹配。

### `GET /api/v1/podcasts/discover?region=&limit=`

- 有添加权限的账号可浏览 Apple Podcasts 的区域热门榜，范围不限于本服节目；`region` 默认取搜索设置的第一个区域，支持区域同搜索设置，`limit` 为 1–50，默认 25。
- 榜单仅提供目录编号，服务端用一次批量 lookup 补齐 RSS、分类及成人内容标记，再返回与搜索相同的 `results` 结构，保留榜单顺序。无可用 RSS 的节目不展示。
- 缓存 10 分钟；未缓存时消耗两次共享上游调用配额。成人内容过滤、库可见性及错误提示沿用搜索。浏览和预览不入库，明确关注后才创建或复用节目。
- Web、Android、Mac 提供探索入口、区域选择、关键词搜索及预览后关注。

## 播客库与个人关注

所有者使用 `POST /api/v1/podcast-libraries` 创建库，正文为 `{"name":"家庭播客库"}`，可用 `initial_member_id` 指定唯一管理员。`DELETE /api/v1/podcast-libraries/{library}` 删除该库、成员授权、挂载和相关投稿。单人库与多人库使用相同[授权规则](multiple-libraries.md#播客)。

| 角色 | 本库权限 |
| --- | --- |
| `viewer` | 浏览、收听和查看逐字稿，管理本人的关注、收藏、进度、保存与待播 |
| `contributor` | 另可搜索、预览、添加公开 RSS 和导入 OPML |
| `editor` | 另可编辑标题、简介、出品方、逐字稿与说话人，发起或取消单集转写 |
| `manager` | 另可确认、退回、移除节目，管理刷新、下载、批量转写和单独声纹提取任务，切换已有成员的只读与可添加角色 |
| 服务器所有者 | 建删库、完整授权、全服节目清单、搜索源、节目去重与共享音频清理。日常访问和资料维护仍需加入对应库 |

- `GET /api/v1/podcasts` 按个人显示范围列节目。`library_id` 可进一步缩小范围，`followed=true` 只列本人关注。「节目管理」使用 `GET /api/v1/manage/podcasts`，省略 `library_id` 时，服务器所有者查看全服挂载的节目，库管理员查看自己管理的各库节目。同一节目只列一次，只显示管理范围内的库名。指定 `library_id` 可缩小到一个库。管理清单不受个人显示设置影响，请求失败时提供重试。
- `GET /api/v1/podcasts/downloads/queue` 同样支持汇总和单库查看。批量重试 `POST /api/v1/podcasts/downloads/retry-failed` 和清除完成记录 `POST /api/v1/podcasts/downloads/clear-completed` 均要求查询参数 `library_id` 和该库的管理员角色，缺少目标库返回 422，权限不足返回 403。
- RSS 预览、添加、OPML 解析与导入，刷新、修改节目设置和移除节目都用查询参数 `library_id` 明确单一目标库。`POST /api/v1/podcasts?library_id=…` 只接受公开源，带凭据、查询参数或片段的地址不可添加。库开启确认后，非管理员添加返回 202 及 `submission_id`、`title`、`status=pending`。确认后才挂载并关注，管理员直接入库。已在库内的节目可直接关注。
- 列表及详情返回 `libraries`（库 ID、名称和角色）、`can_edit` 和 `can_manage`。同源节目共用资料、单集缓存与逐字稿，单个节目在联合清单只出现一次。`PUT /api/v1/podcasts/{show}/settings` 支持 `title`、`description`，高级选项仅库管理员可改。`PATCH /api/v1/podcasts/episodes/{id}/transcript` 提交 `transcript_version`、从 0 开始的 `index` 和 `text`。修改后版本加一，冲突返回 409。`can_edit` 和 `can_transcribe` 分别表示校对和发起转写的权限。
- `DELETE /api/v1/podcasts/{show}?library_id=…` 只解除该库挂载。其他库的访问、个人状态和音频独立保留。`POST /api/v1/podcasts/refresh-all?library_id=…` 只刷新该库。无人关注或关注者都已失权时暂停定时刷新，恢复有效关注后继续。音频清理受引用、收藏与租约保护。

### `GET /api/v1/podcasts/directory-cover/{key}`

- 需要会话。榜单和搜索返回的 `artwork_key` 用于请求目录封面。每账号独立限流，超限返回 429 和 `Retry-After`。相同封面的并发请求共享一次上游抓取。

### `GET /api/v1/podcasts/search?q=&limit=`

- 需要会话；`limit` 1–50，默认 25；`q` 去除多余空白后 1–100 字符，否则 `422 podcast_search_query_invalid`；以 `http(s)://` 开头时 `422 podcast_search_query_is_url`（客户端应改走预览）。
- 响应：

```json
{
  "query": "声东击西",
  "provider": "itunes",
  "regions": ["us", "tw", "cn"],
  "failed_regions": [{ "region": "cn", "code": "timeout" }],
  "cached": false,
  "explicit_hidden": 0,
  "results": [
    {
      "itunes_id": "1183662640",
      "title": "声东击西",
      "author": "声东击西",
      "artwork_url": "/api/v1/podcasts/directory-cover/…",
      "feed_url": "https://feeds.fireside.fm/shengdongjixi/rss",
      "genres": ["Society & Culture"],
      "episode_count": 434,
      "explicit": false,
      "latest_release_at": "2026-10-28T22:00:00Z",
      "page_url": "https://podcasts.apple.com/…",
      "regions": ["us", "tw", "cn"],
      "in_catalog": false,
      "catalog_podcast_id": null,
      "followed": false
    }
  ]
}
```

- 没有公开 `feedUrl` 或标题的条目被丢弃。排序以各区域内的最好名次为准。
- `in_catalog` / `catalog_podcast_id` 只对调用者可见的节目生效（指定目标库，省略时按已勾选的库），不泄露他人添加的节目。
- 部分区域失败时返回其余结果并列出 `failed_regions`；全部失败时：上游限流 `429 podcast_search_upstream_rate_limited`，超时 `504 podcast_search_timeout`，其它 `502 podcast_search_upstream_failed`。错误不会被吞成空列表。

### `POST /api/v1/podcasts/preview`

- 请求 `{ "feed_url": "https://…", "itunes_id": "可选" }`，需要会话、客户端头和目标库的添加权限。
- 先按目标库匹配已登记的 RSS 地址、规范化键或已有 Apple 编号。命中时直接读取本地节目、本人关注状态和最新五集，封面使用节目接口，不请求外部 RSS，也不消耗预览抓取配额。未命中时按[出站策略](storage-and-podcast-resources.md#远程播客访问)获取 RSS，重定向后再查目标库。两种路径均返回 `feed_url`、`resolved_feed_url`（跟随重定向后的地址）、`title`、`author`、`description`（≤4000 字）、`cover_url`、`episode_count`、按发布时间倒序的 `latest_episodes`（5 条：`title`、`pub_date`、`duration_seconds`）以及与搜索相同的 `in_catalog` / `catalog_podcast_id` / `followed`。
- Web 预览失败时可重试。只在搜索结果与当前目标库一致时保留原有的「关注并打开」或「已关注 · 打开节目」，不重复提交节目。
- 失败：`502 podcast_feed_fetch_failed`、`422 podcast_feed_parse_failed`、`422 podcast_feed_invalid`。

### `POST /api/v1/podcasts`（扩展）

- 新增可选 `itunes_id`（`^[1-9][0-9]{0,19}$`）。权限检查把 `feed_url` 与 `itunes_id` 视为添加所需的最小字段。
- 去重顺序：抓取前按原始地址规范化 + 已验证的 `itunes_id` 查找；抓取后再用重定向后的地址查找；写入时在 PostgreSQL 事务内复查，避免并发重复。命中已有节目则复用该节目，按目标库权限挂载并关注。
- 客户端提交的 `itunes_id` 只有在与搜索缓存或一次 iTunes lookup 中该 ID 的 `feedUrl` 规范化后与原始地址或重定向地址一致时才写入，防止伪造 ID 污染目录。
- 行为变化：RSS 抓取失败由原来的 `400`（中文文本）改为 `502 podcast_feed_fetch_failed`，解析失败为 `422`。

## OPML 导入与导出

导入分两步，解析不产生任何副作用：

### `POST /api/v1/podcasts/opml/parse`

- 需要登录会话与客户端头；请求体 `{"content": "<OPML 文本>"}`，文本按 UTF-8 编码最多 1,000,000 字节，超出返回 `413 podcast_opml_too_large`。
- 含 `DOCTYPE`/`ENTITY` 声明、不是 XML 或根元素不是 `opml` 时返回 `422 podcast_opml_invalid`；没有任何 RSS 节目时返回 `422 podcast_opml_empty`；超过 1000 个节目返回 `413 podcast_opml_too_many`。
- 读取任意层级 `outline` 的 `xmlUrl`（属性名不区分大小写；`type="rss"` 时也接受 `url`），按规范化 RSS 地址去重，非 http(s) 地址计入 `invalid`。
- 响应：`{"feeds": [{"title", "feed_url", "html_url", "in_catalog", "catalog_podcast_id", "followed"}], "invalid": n, "duplicates": n}`；`in_catalog`/`followed` 与搜索结果一样只反映当前账号可见的节目。预览优先匹配原地址，也识别目录中已登记的规范化 RSS 地址，包括同一订阅的 HTTP 与 HTTPS 写法。

### `POST /api/v1/podcasts/opml/import`

- 与 `POST /api/v1/podcasts` 相同的添加权限；请求体 `{"feeds": [{"feed_url"}]}`，每批 1–10 个，网页端自动分批并显示进度。
- 每个地址都走与添加对话框完全相同的路径（网络策略、SSRF 校验、按 iTunes ID/规范化地址/重定向去重、关注、自动下载协调）。单个节目失败不影响同批其余节目。
- 响应：`{"results": [{"feed_url", "status", "podcast_id"?, "title"?, "code"?}]}`，`status` 为 `added`（新入库并关注）、`followed`（本服已有，新关注）、`already_followed`（原本已关注）、`pending`（待确认，返回 `submission_id`）或 `failed`（附错误码）。

### `GET /api/v1/podcasts/opml/export`

- 任意登录账号都可导出自己关注且仍有权访问的节目：OPML 2.0，`outline type="rss" text title xmlUrl`，按标题排序；`Content-Type: text/x-opml`，`Content-Disposition: attachment; filename="wildstring-podcasts.opml"`，不缓存。

Web 从「添加节目」进入搜索页，能添加节目的账号可在这里「导入 OPML」。所有账号都能从播客页「更多」菜单「导出 OPML」。导入对话框选择文件后列出节目，已关注的不可选，默认勾选其余节目，可「全选未关注」/「全不选」。导入后逐条显示「已添加并关注 / 已关注 / 原本已关注 / 失败：原因」。

## 规范化 RSS 地址

`normalize_feed_url`：去掉协议，主机名小写，去掉默认端口 80/443，合并重复斜杠，去掉末尾斜杠，保留查询串，去掉片段；非 http(s) 或非法地址返回空串。例如 `HTTPS://Feeds.Fireside.fm//shengdongjixi/rss/` → `feeds.fireside.fm/shengdongjixi/rss`。

## 限流与缓存

- 单进程内存实现（WildString 以单个 uvicorn 进程运行）。
- 搜索结果按（区域集合、规范化关键词、limit）缓存 10 分钟，LRU 512 条；预览按规范化地址缓存 5 分钟。命中缓存不消耗配额，配额耗尽时缓存仍可用。
- 对 Apple 的调用全局滑动窗口 18 次 / 分钟（每个区域各算一次，留出余量低于约 20 次 / 分钟的公开限制）；每账号搜索 30 次 / 分钟、预览 12 次 / 分钟。超限返回 `429 podcast_search_rate_limited`（本服限流）或 `podcast_search_upstream_rate_limited`（全局配额 / 上游），`detail.retry_after` 与 `Retry-After` 头给出秒数。
- 上游返回 403 / 429 时进入 60 秒冷却，冷却期间不再请求 Apple。
- 请求超时 10 秒，响应上限 1 MB。

## 搜索设置（schema 45）

### `GET /api/v1/podcasts/search-settings`

任意登录账号可读：`{"version", "regions", "custom_regions", "default_regions", "filter_explicit", "supported_regions", "max_regions", "can_manage"}`。`regions` 为生效的区域（顺序即结果排序优先级）；`custom_regions=false` 表示沿用服务器默认 `WILDSTRING_PODCAST_SEARCH_REGIONS`（未设置时为 `us,tw,cn`）。

### `PUT /api/v1/podcasts/search-settings`

仅实例所有者（`can_manage=true`）。请求体 `{"version", "regions": [...] | null, "filter_explicit": bool}`；`regions` 为空或 `null` 即恢复服务器默认。区域代码不区分大小写、自动去重，必须是受支持的 Apple 店面代码且最多 5 个，否则 `422 podcast_search_region_invalid`；版本过期返回 `409 podcast_search_settings_conflict`。

- `filter_explicit=false`（默认）：成人内容只显示「成人」标记。`true`：从搜索结果中移除，响应 `explicit_hidden` 给出隐藏数量；不影响已添加的节目和 RSS 地址预览。
- 修改立即生效；各区域的缓存仍按区域分别保存 10 分钟。
- 网页：管理 → 设置 →「播客目录搜索」（仅实例所有者可见），可添加、移除、调整区域顺序，勾选隐藏成人内容，或「恢复默认区域」。

[SQLite 导入](../backend-go/import_sqlite.go)保留地区顺序、过滤开关和设置版本。旧库的逗号分隔地区转为 [PostgreSQL 数组](../backend-go/rss_schema.sql)，未自选地区时仍沿用服务器默认值。若旧版本导入时漏掉了目录设置，升级后请对照原备份到管理中心核对，现有 PostgreSQL 中的选择保持不变。

## 已有节目回填与去重（schema 46）

迁移 45 为所有已有节目计算 `feed_url_normalized`，并给 `podcasts` 增加 `itunes_checked_at`、`itunes_check_status`（`NULL`=未检查，`matched`/`no_match`/`failed` 由回填写入，`verified` 为添加时已核实，`existing` 为迁移前已有编号）。

### 回填任务

- `POST /api/v1/podcasts/identity/backfill`（仅实例所有者，需 `X-Wildstring-Client`）：请求体可选 `{"limit": 1..1000（默认 100）, "retry_unmatched": false}`，在后台线程启动一轮，返回 `202` 与状态；已在运行时 `409 podcast_identity_backfill_running`。
- `GET /api/v1/podcasts/identity/backfill`（仅实例所有者）：`{"running", "processed", "matched", "no_match", "failed", "ambiguous", "paused_until", "trigger", "last_run", "total", "with_itunes_id", "unchecked", "counts"}`。
- 每个待检查节目：先请求一次 RSS 以得到重定向后的地址（两次请求至少间隔 2 秒），再以节目名称、必要时「名称 + 作者」在当前设置的区域搜索 Apple（iTunes 没有按 RSS 地址查询的接口）。**只有** Apple 记录的 `feedUrl` 规范化后等于本节目的规范化地址或重定向后的地址时才写入 `itunes_id`，绝不只按名称匹配。同一 RSS 在 Apple 有多个编号时取数值最小（最早上架）的一个，并计入 `ambiguous`。
- 与用户搜索共用每分钟约 20 次的 Apple 预算，并为用户保留 5 次；预算用尽或 Apple 限流时任务等待（`paused_until`，单节目最多等 5 分钟），服务停止时立即结束。
- RSS 抓取失败且无法核实匹配时记录 `failed`，后续可自动重试。
- 幂等：只处理 `itunes_id` 为空且未检查（或上次 `failed`）的节目；`no_match` 的节目以 `itunes_checked_at` 为准 7 天内不再重试，`retry_unmatched=true` 时立即重试。`last_run` 额外给出 `trigger`（`manual` / `auto`）与结束时的重复统计 `duplicates: {"verified", "possible"}`。已有的 `itunes_id` 和重定向地址从不被覆盖。可随时中断，下次从剩余节目继续。

### 启动后自动回填

- 服务启动后在后台等待 `WILDSTRING_PODCAST_IDENTITY_AUTO_BACKFILL_DELAY_SECONDS`（默认 180 秒）再运行一轮（最多 1000 个节目，`trigger="auto"`），不阻塞启动；没有待检查节目时不发起任何请求，因此重启是幂等的。规则、限流与上面的手动回填完全相同；服务停止时立即退出。
- 自动回填**从不合并**：只补 `itunes_id`，补上后已核实的重复节目出现在下面的重复报告中，等待管理员确认合并。
- `WILDSTRING_PODCAST_IDENTITY_AUTO_BACKFILL=false` 关闭；未设置时除 `test` 环境外默认开启。已有手动回填在运行时自动回填跳过本轮。

### 重复报告与合并

- `GET /api/v1/podcasts/identity/duplicates`（服务器所有者，仅限已入库节目）：成对列出可能重复的节目，`{"duplicates": [{"confidence", "reasons", "itunes_id", "suggested_keep_id", "podcasts": [两条摘要]}], "verified", "possible"}`。`reasons` 取自 `itunes_id`（同一编号）、`feed`（规范化地址或重定向地址相同）、`title`（规范化名称相同且作者相同或其一为空）。
- 只有两条记录的 `itunes_id` 相同（该编号已按 RSS 核实）才是 `verified`；其余都是 `possible`，只报告、不合并。保留规则（`suggested_keep_id`，合并时由服务器执行）：订阅地址未重定向的优先；两个都重定向或都未重定向时保留关注多的，再依次比较下载多、更早添加。
- `POST /api/v1/podcasts/identity/merge`（必须对两档节目均具备库管理员权限）`{"podcast_ids": [两个节目 ID]}`：顺序无关，保留哪一个按上面的保留规则由服务器决定。未核实 `409 podcast_merge_unverified`；任一节目有排队、下载中的单集或未过期的播放／传输租约时返回 `409 podcast_merge_busy`；同一节目 `422 podcast_merge_same`；不存在 `404 podcast_not_found`。在一个事务内：
  - 单集按 `guid`、其次按音频地址对齐；对不上的单集整条移入保留节目（进度、引用、下载随之）。
  - 对齐的单集：同一账号两边都有进度时保留最近收听的一条（版本号递增）；播放缓存、资源引用（手动/自动标记取并集）、保护状态和租约迁到保留的单集。保留的单集没有下载而另一边有时，转移已下载文件；两边都有时删除重复的那份。
  - 关注、播客库挂载与个人节目设置迁到保留节目（已存在则以保留节目为准）；出品方为空时继承。随后删除被合并的节目。
  - 返回 `{"kept_id", "merged_id", "episodes_moved", "episodes_matched", "progress_moved", "progress_replaced", "downloads_moved", "follows_moved"}`。
- 网页：管理 → 设置 →「播客去重与回填」显示统计、开始回填、进度，以及「已核实 / 疑似」重复列表；已核实的标出「将保留」的节目，二次确认后合并，疑似的只给出核对建议。仅实例所有者可见；设置页对曲库管理员只显示「播客目录搜索」与「播客去重与回填」。

## 数据库（schema 44）

`podcasts` 增加 `itunes_id`、`feed_url_normalized`、`resolved_feed_url_normalized`（均为 TEXT，可空）及索引 `podcasts_by_itunes_id`（部分索引）、`podcasts_by_normalized_feed`、`podcasts_by_resolved_feed`。新增节目写入这三列。

## 网页

- 有添加权限时「添加节目」打开单一输入框：关键词 400 ms 防抖搜索，新输入会中止旧请求；粘贴 `http(s)://` 地址则直接预览。
- 状态：空输入提示、搜索中、无结果、部分区域失败、错误（含 429 剩余秒数）。
- 结果卡片：封面、作者、集数、分类、来源区域、成人内容标记、「已关注」/「本服已有」。
- 点开结果显示预览（桌面右侧、移动端整屏并可返回）：简介、最新单集，按钮为「添加并关注」「关注并打开」或「已关注 · 打开节目」；无权限时按钮禁用并说明。
- 粘贴的地址预览失败仍可尝试添加，由服务端去重并返回自身错误（与旧对话框一致）。
- 错误码的中文提示统一写在 `frontend/web/src/api.ts`。

## 验证

- 后端：[历史测试](https://github.com/qingmuhy744/wildstring/blob/92bcd6a38a0652cae956850b60a5fe15a068d277/backend/tests/test_podcast_search.py)，使用录制的 us / tw / cn iTunes 响应（`tests/fixtures/itunes/`），不访问网络；[历史测试](https://github.com/qingmuhy744/wildstring/blob/92bcd6a38a0652cae956850b60a5fe15a068d277/backend/tests/test_podcast_opml.py) 覆盖 OPML 解析、导入与导出；[历史测试](https://github.com/qingmuhy744/wildstring/blob/92bcd6a38a0652cae956850b60a5fe15a068d277/backend/tests/test_podcast_identity_backfill.py) 覆盖迁移 45、只按 RSS 核实的回填（含 etw.fm 重定向到 fireside、同名不同源、多编号）、幂等与限流等待、重复报告和保留关注/进度/下载的合并。
- 网页：`frontend/web/tests/podcast-search.spec.ts` 、`podcast-opml.spec.ts`、`podcast-search-settings.spec.ts` 与 `podcast-identity-admin.spec.ts`（模拟 API，桌面与移动端），随 `make test-podcast-web` 运行。

## 与账号语言迁移合并

账号语言使用 schema 43，播客目录标识、搜索设置与身份回填顺延为 44、45、46。正式升级从原有 schema 42 顺序执行。曾使用独立播客搜索分支的 schema 43–45 开发库，在缺少 `users.language` 时重放可重复执行的增量迁移；不删除数据、不更换节目或单集 ID。合并后数据库不应再切回旧开发分支。
