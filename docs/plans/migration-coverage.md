状态：已实施

# Python 到 Go 的功能迁移对照

## 目标

找出升级后用户仍能打开入口、却得不到原有结果的操作。已完成源码与契约对照，并复现部分助手参数被拒绝的问题。升级前优先检查仅存云端或回收站的曲目。升级后先核对文件歌词、自动刷新和个人偏好，再尝试改歌名、整理和恢复巡检。下表记录固定基线上的问题。推荐来源的恢复及其验证由[推荐方案](recommendation-parity.md)跟踪。

## 不碰的边界

源码来自固定 Git 快照，运行时验证仅使用合成旧库和隔离 PostgreSQL。未连接真实实例、读取用户数据或调用外部提供方。仓库中只增加本文。临时检查在独立归档上运行。

## 方案

以 [Python v0.9.2](https://github.com/qingmuhy744/wildstring/tree/7caf231802e58a835b7fb9d057dcd2e5c7238801/backend/src/wildstring)、[Go v0.10.0](https://github.com/qingmuhy744/wildstring/tree/f7de432350dbdb26238a32467ebd8dc87d9c11bf/backend-go) 和本轮开始时的 `fix/app-polish` 提交 `111eb8b17f10f33d04b7668be1564d8116d0ee21` 为基线。下文的 Python 文件相对 `backend/src/wildstring/`，Go 文件相对 `backend-go/`，Web 文件相对 `frontend/web/src/`。行号按各自基线，Go 行号默认取 `111eb8b1`。可用 `git show <提交>:<路径>` 和 `git diff v0.10.0..111eb8b1 -- <路径>` 复核。

从 Python 的 FastAPI 装饰器提取方法和路径，展开路由前缀与歌词校准路径，忽略路径参数名，将 WebSocket 握手按 GET 计。得到 483 个不同组合。核对 Go 注册代码，手工展开提供方路由、发行锁、书签和批注循环，检查 `libraryReadSection`、`podcastSection` 分发。在两个独立的 Go 源码归档中分别提取原始路由注册代码，替换动态段为合成 ID，调用 `ServeMux.Handler` 检查匹配结果。两份快照的 483 个组合均命中具体路由，未落入静态文件或 API 兜底。挂载的 `/mcp` 另查。Python 的 69 个工具名都能在 Go 注册表和 `agent_mcp_schemas.json` 找到，Go 还注册了 `get_book_transcript_for_review`。这些数字仅衡量入口覆盖。

### 哪些实例受影响

- **新装 Go 和 PostgreSQL** 无需处理 SQLite。直接检查当前操作，尤其是资料历史与发行锁、联网歌词恢复、助手参数、连载播客默认规则和找歌条件。
- **从 Python 导入** 还需检查旧曲目与回收站、专辑分组、文件歌词、原有自动任务、待播偏好和历史草案。以下旧库风险限于有对应数据的实例。
- **已完成导入** 先保留现有 PostgreSQL 和原始备份，对照导入记录核实差异。不要直接将旧快照覆盖到已使用的新库。

### 已确认的功能缺口

除特别标明的变更，两份 Go 快照都有以下差异。P1 优先核对旧数据、用户明确选择和不可完成的工作流。P2 涉及排序、信息完整性或次要路径。复测列给出可区分两种行为的合成输入。已执行的范围见验收。

#### 既有数据迁移

| 优先级与操作 | 调用路径与影响 | 最小复测 |
| --- | --- | --- |
| P1 只在 Drive 或回收站有原件的曲目 | Python `storage/sync.py:404–450` 把云端曲目记为相对路径和远端对象，按需读原件。`management.py:744–778` 把回收站音频移出原目录，曲目记为缺失。Go `import_sqlite.go` 的 `migrateLibraries` 只建本地存储，`migrateCatalog` 遍历所有曲目，按原位置找本地文件。找不到时 `transferMedia` 累加缺失数，`importSQLite` 在提交前因缺少必需媒体中止。目标 `drive_music_files` 和 `music_trash` 没有相应映射。新建 Drive 库及新回收站的功能仍在。 | 分别用一首纯云端歌、一首已移入回收站的歌和一首普通本地歌预检。核对缺失计数和导入事务结果。应区分合法远端引用、可恢复的删除状态与意外缺失，保留原 ID。 |
| P1 修改旧曲库的歌名 | Python `library/albums.py:10` 对分组数据生成 64 位十六进制 ID。`import_sqlite.go` 的 `migrateCatalog` 保留非空旧 ID。Web `metadata-editor.tsx` 保存后，`music_edits.go:271–320,362–437` 每次都调用 `musicAlbumID`，由 `import.go:47` 生成 32 位 ID。即使仅改标题，原专辑也会拆成两组。旧简介、历史和发行锁仍按旧 ID 查询。整张移至唯一空目标时，Python `library/edits.py`、`library/album_metadata.py:117` 和 `album_release_locks.py` 有转移逻辑，Go 保存路径没有对应更新。见[整张专辑迁移规则](../../contracts/library-management.md)。 | 迁移同专辑两首歌，带简介、历史与发行锁。先只改一首标题，再全员改专辑名。分别核对成员、简介、版本、历史和锁。另测目标已有简介的合并冲突。 |
| P1 迁移后打开文件歌词 | Python `library/assets.py:485–569` 在读取时解析同名 LRC、内嵌歌词和同名 TXT。`import_sqlite.go:829–864,938–991` 复制并重命名音频，只在有 `track_lyrics` 记录时由 `music_lyrics_import.go` 还原数据库内容。没有复制同名歌词，也没有提取本地内嵌歌词。Web `now-playing.tsx` 请求的 `media.go:303` 直接读库。仅靠文件提供的歌词在迁移后不可见。重新扫描有机会恢复内嵌词，原目录的独立歌词仍未跟随音频。 | 分别放入只有 LRC、只有 TXT、只有内嵌词、人工覆盖加 LRC、已选双语候选的五首歌。导入后先读公开歌词和编辑器 `observed`，再执行恢复文件歌词、重扫并复读。 |
| P1 自动发现音乐与待整理 | Python `library/intake.py` 用 `intake_settings` 和 `intake_items` 保存库级开关、稳定期、下载策略和待办。Go `import_sqlite.go` 迁移来源的 `watch_enabled`，`import_sqlite_parity.go` 转换已导入文件。没有转入库级设置和待办。`music_intake.go:25–27,51–58` 缺省关闭，`music_watch.go:45` 要求来源与库两处都启用，旧来源不会继续自动扫描。 | 迁移一个开着自动发现并有待确认条目的库。检查设置、待办、已填修改及新增文件能否经过稳定期后自动进入。 |
| P1 播客后台刷新与目录过滤 | Python `podcasts.py:1218–1254` 按自动更新开关、间隔和最后刷新时间判断到期。Go `import_sqlite.go:1515–1565` 保留这些字段，却没设置 `rss_schema.sql` 中可空的 `refresh_at`。定时任务 `podcast_rss.go:739–759` 只查 `refresh_at<=now()` 且有人关注的节目。旧节目会跳过自动刷新，直到手动刷新成功或更新设置。另有 `podcast_search.py` 的自选地区和成人内容过滤未转入 `podcast_search_settings`，Go `podcast_directory.go:60–75` 按默认值读取。 | 迁移一个到期且已关注的节目和一个无人关注的节目，未手动刷新前查看到期列表。另测关闭自动更新的节目。核对自选地区和过滤开关。 |
| P1 新集入队与自动续播 | Python `podcast_queue.py:364–396` 用空节目 ID 存全局设置，读出时构造 `default_action` 和 `shows[id].order`。`import_sqlite.go:1823–1866` 把节目 ID 直接写成顶层键，子项仍叫 `episode_order`。`podcast_preferences.go` 按嵌套结构解码，`podcast_rss.go:673` 也按嵌套路径分发。原有忽略、插队、顺序与关闭自动续播等选择失效。队列本身与独立的 `resume_mode` 有单独迁移路径。 | 账号默认忽略并关闭续播，节目 A 设为队首和正序，B 无覆盖。迁移后先读 `GET /podcasts/queue/preferences`，再各刷新一集。只应有 A 的新集进入队首。Web 见 `podcast-remote.ts` 和 `podcast-continuation.ts`，Android 见 `data/Api.kt` 的 `podcastQueuePreferences`。 |
| P1 查看或恢复旧巡检 | Python `agent_automation.py:96,424–475` 在参数中保存并恢复曲目快照。Go `import_sqlite.go:2877–2912` 向 `track_ids` 写空数组，明细仅写入任务行的 `results`。Web `agent-workbench.tsx` 的分组与翻页请求在 `agent_tasks.go:249–307` 读取独立的 `go_agent_task_results` 表。已有计数却看不到明细。恢复时 `agent_inspection.go:285–309` 取空数组，跳过剩余曲目。 | 导入一个已完成巡检和一个已取消的三首巡检，后者已检查一首。核对总数、按问题分组和结果页。恢复后要求三首各有一条结果，检查数与总数相符。 |
| P1 助手自动整理与通知选择 | Python `agent_application.py:70`、`agent_notifications.py:75`、`agent_ai.py:1145` 共用 `agent_preferences.value`。Go `import_sqlite.go:3023–3074` 只提取对话保留天数、摘要、记忆与调用上限。自动整理策略和通知开关、事件、静默时段没有分流到独立表。`agent_application.go` 和 `agent_notifications.go` 分别回到手动审核和关闭 Telegram。 | 给同一合成账号配置歌单自动整理、通知事件和静默期，另设对话天数。迁后只读三个设置接口，核对各项的值和版本，无需投递通知。 |
| P1 接受旧批量资料草案 | Python `agent_platform.py:937` 按载荷计算预览摘要。Go `import_sqlite.go:2792–2836` 复制草案主体，未填 `preview_digest`。新创建的批量资料草案在 `agent_metadata_drafts.go` 写入该列，`agent_drafts.go:607–640` 接受时要求摘要非空且相符。旧待审批量草案即使可列出，也会在这一步返回 `draft_preview_required`。 | 导入一份不带封面的待审 `metadata_batch`。检查详情、预览、接受、重试和撤销，用同内容的新草案作对照。 |

#### 资料、助手与歌词

| 优先级与操作 | 调用路径与影响 | 最小复测 |
| --- | --- | --- |
| P1 按角色或标签找歌，再生成整理草案 | Python `agent_platform.py:278–319,1812–1836` 支持 `tag`、`genre`、`label`、`role`，`get_track` 返回版本与字段来源。Go `agent_mcp.go:188–244,246–290,496–536` 的 `tools/list` 使用旧声明，执行时参数白名单拒绝这些筛选。返回曲目也缺少角色、标签、`metadata_version`、`metadata` 和 `has_lyrics`。普通目录的 `catalog.go` 仍有筛选逻辑。 | 在同一艺人兼有演唱和作曲的库内，用 `artist_id + role=composer` 和标签分别检索。读取命中曲目的版本后创建草案。对照 HTTP MCP、stdio 和普通目录。 |
| P1 查看来源和恢复单曲历史 | Python `library/edits.py:336–369` 同时记历史和各字段来源。Go 手工保存走 `saveMetadataWithHistory`。而 `provider_tasks.go:570`、`agent_review.go:518` 和 `agent_metadata_drafts.go:233,358` 直接调用 `saveMetadataEdit`，没有新增单曲历史。`music_edits.go:218` 把覆盖字段统一标为 manual，Web `metadata-editor.tsx:540` 无法再显示 MusicBrainz 或 Last.fm。旧 `metadata_origins` 也没有导入。草案撤销快照仍走独立路径。 | 对同一曲目的不同字段依次手改、采用候选、接受助手草案并撤回。逐步读取 `origins` 和 `/history`，检查来源、变更前后值、恢复与重做。旧例见 `test_edit_history.py:146`。 |
| P1 锁定发行版后通过助手修改专辑字段 | Python `agent_platform.py:728–738`、`agent_curation.py:74–115` 拒绝缺来源的锁定字段变更，并核对批量候选摘要。Go `provider_tasks.go` 和 `agent_review.go` 对直接采用候选仍调用 `providerReleaseConflict`。但 `agent_scoped_tools.go` 和 `agent_model_drafts.go` 进入 `agent_metadata_drafts.go:55–87,113–145,205–237` 后只校验字段、归属和版本，未核对发行锁。批量草案还会拒绝 Python `agent_curation.py` 接受的 `shared_overrides` 或单项的 `source_suggestion_id` 与 `source_digest`。 | 锁定 A 发行版，分别尝试无来源的发行日期、来源 B、来源 A、仅改标题。前两项应拒绝，后两项按权限和版本处理。复用 Python `test_mcp_enhance.py` 中发行锁断言。 |
| P1 MCP 草案重试和简略回包 | Python `agent_platform.py` 的 `create_draft`、`draft_tool_summary` 支持创建幂等键和默认摘要。Go `agent_scoped_tools.go:53–64,206–273,314–365` 严格解码，歌单和曲目资料创建结构未接收顶层 `idempotency_key` 或 `summary`，指定后返回 422。普通创建直接返回草案。专辑简介等类型另有处理。应用时的幂等键仍有校验。 | 分别创建歌单、曲目资料和专辑简介草案，同键重试、修改后重试、异参重试。检查默认回包和 `summary=false`，确认重试不新增草案。 |
| P1 依据原文校订有声书逐字稿 | Python `agent_book_curation.py:235` 和 `agent_book_transcript.py` 通过 `get_book_detail` 读取，支持 `book_transcript_review`。Go `agent_book_tools.go` 的书目详情只收书目 ID 与章节分页。独立的 `agent_new_reviews.go` 中 `get_book_transcript_for_review` 可以读取和对照。`agent_scoped_tools.go:206–273` 与 `agent_drafts.go:310` 的创建分发均不处理该校订类型，最终落入歌单路径。两份快照都有此缺口。见[校对契约](../../contracts/agent-platform.md#有声书逐字稿校对)。 | 用有授权的合成书目读取首段、续页，提交一处修正。确认校订与原稿分开、过期版本拒绝、可撤销。单查工具名无法覆盖此流程。 |
| P1 选用联网歌词后恢复文件歌词 | Web `source-plugins.tsx` 与 Android `MusicSourcePlugins.kt` 都调用候选的 `/apply`。Python `music_sources.py:893–906` 记录候选、偏移、便携副本和历史。Go `plugin_lyrics.go:514–582` 直接更换 `tracks.lyrics` 并递增版本，未同步覆盖记录和单曲历史。下一次 `musicLyricsState` 没有同版覆盖时把新词当作文件原文，`writeLyricsEdit` 收到 null 仍会写回这份词。 | 全新导入一首带原词的歌，直接选用有偏移的候选，重开编辑器。检查 `observed`、`selected_candidate`、历史和恢复结果。旧例见 `test_edit_history.py:357`。 |
| P2 歌词质量检查与撤销 | Python `agent_music_tools.py:291–307` 返回首尾各五行和省略数。Go `agent_music_tools.go:440–477` 截取前 20 行，缺少省略数，`lyric_scans.go` 的质量结构缺少时间戳覆盖率和单调性。Python `agent_revert.py:39` 和 `test_draft_revert.py:507` 允许单曲 `lyrics` 在七天内经 MCP 撤销。Go 站内撤销仍有实现，MCP `agent_scoped_tools.go:339–352` 撤销白名单缺少此类型。见[工具契约](../../contracts/agent-platform.md)。 | 用 25 行合成歌词检查首尾、略去 15 行和质量值。新建、接受一份单曲歌词草案，七日内分别通过 MCP 和站内撤销，另测批量歌词仍受限制。 |

#### 播客与推荐

| 优先级与操作 | 调用路径与影响 | 最小复测 |
| --- | --- | --- |
| P1 新关注连载节目 | Python `podcast_follows.py:39` 调用 `apply_serial_default` 写入忽略、正序、跳过已完成及续播。Go `podcast_rss.go` 的 `addPodcastSubscription` 与 `podcast.go` 的 `followPodcast` 未建立该偏好，只有 `deliverNewEpisodes` 临时按 serial 忽略入队。读回的规则、播放顺序和实际分发可不一致。 | 账号默认队尾。新关注 serial 节目，核对 `shows`、第一集后的自动播放和新集入队。再手改规则、取消关注并重新关注，保留手改值。 |
| P1 自然语言找歌 | Python `recommendations.py` 的 `constrain` 在模型选择前过滤艺人及角色、歌名、专辑、收藏、收听时间、流派和年代，`discover` 识别请求首数。Web `discover.tsx` 调用 `POST /ai/discover`。Go `recommendation_daily.go` 的 `recommendationSelection` 对标题、艺人和专辑按空白分词加分，`discoverRecommendations` 按请求体 limit 截取。明确排除的歌仍可进入候选。 | 使用虚构艺人与合成曲目，提示「两首没听过的，排除甲乐团」。设置 limit 为 10，分别核对本地、模拟模型输入及模型失败后的结果。 |
| P2 每日排序和排行 | Python `recommendations.py:552–652` 考虑接受、听完、跳过、最近收听、上一批、同艺人和专辑的重复程度。Go `localRecommendationCandidates` 与 `recommendationSelection` 主要按来源命中和随机分排序，减少某艺人转为直接过滤。另有一个本轮已修复的排行问题。基线中，Python `recommendation_rankings.py:55` 仅纳入所选指标大于零的记录，Go `recommendations.go` 的 `recommendationRankings` 只要次数或时长任一大于零就参与分页。 | 固定候选和种子，逐项改变反馈、前批和同艺人分布并记录次序。另给一首歌写入非零时长但零计次，次数榜和总数应排除它，时长榜保留。 |

### 已迁移和后续补齐的路径

| 能力 | 可核查的实现与现有测试 |
| --- | --- |
| 在线资料与封面 | `provider_tasks.go` 负责按曲、专辑和库排队，`provider_lookup.go` 处理 MusicBrainz、AcoustID、CAA、Last.fm 和插件候选。缺失模式保护人工覆盖，应用候选时核对版本。对照 `TestProvidersAndLastfmPostgres`。相较 v0.10.0，`111eb8b1` 已补迁 `provider_seen`、区分 Last.fm 错误 33、从音频和同目录图片重建基础封面。见 `import_sqlite_music.go`、`TestSQLiteMusicExtras`、`TestLastFMKeyRestriction`。 |
| 助手与整理 | `agent_runs.go`、`agent_model_stream.go`、`agent_research.go`、`agent_schedules.go` 和 `agent_deliveries.go` 分别有模型运行、流式响应、联网检索、计划及通知投递。新建资料和专辑简介草案有应用与撤销用例 `TestMetadataDraftAtomicApplyAndRevert`、`TestAlbumDraftTransportAndVersionChecks`。 |
| 歌词与计算 | 新导入经 `import.go` 的 `readSidecarWithTags` 读取文件歌词。手工覆盖、候选、批扫、时间校准分别见 `music_lyrics.go`、`plugin_lyrics.go`、`lyric_scans.go`、`lyrics_alignment.go`。已有 `TestSQLiteLyricsPlaybackAndCalibration` 覆盖数据库歌词，`TestLyricSidecarPriorityAndSource` 单独验证文件读取。下方实测覆盖旧库同名 LRC，内嵌歌词和 TXT 仍需单独验证。 |
| 播客与转写 | `podcast_directory.go`、`podcast_rss.go`、`podcast_opml.go`、`podcast_resources.go` 和 `worker_protocol.go` 分别有目录、订阅刷新、OPML、资源管理和节点协议。现有入口包括 `TestPodcastRSSPreviewAndDownload`、`TestPodcastIdentityDirectoryAndCleanupPostgres`、`TestWorkerV1AudioTasks`、`TestPodcastReviewPermissionsVersionsAndUndo`。相较 v0.10.0，`111eb8b1` 还补充了本地节目封面和按账号限制订阅。 |
| 后台调度 | `main.go:294–305` 启动播客下载与刷新、资源清理、插件歌词、音乐作业、书库监视、资料查询、歌词扫描、巡检计划、投递和助手保留任务。新建巡检使用独立逐曲结果表。见 `TestInspectionTasksAndSchedules`。 |

### 明确取消或改变的边界

- [0.10.0 发布说明](../releases/v0.10.0.md)明确移除旧播放器样式选择。旧 Python v2 插件迁移后保持禁用，兼容的 [WASM v3 包](../../contracts/plugin-abi-v3.md)需另行安装启用。stdio 使用 Go 命令转接 HTTP MCP。
- [升级指南](../../backend-go/README.md#升级影响)明确排除原登录会话、临时授权码、旧任务日志、外部缓存和提供方发送队列。切换前需处理待发送记录。该边界不解释仍展示为可恢复、却无法继续处理的巡检。
- Python `retention.py` 与旧契约覆盖多类记录和孤立封面。Go [历史清理契约](../../contracts/history-retention.md)和 `retention.go` 将此入口缩为所有者手动清理曲目与专辑编辑历史，未延续原来的每小时综合清理。助手对话保留、播客资源清理有独立任务。旧契约中引用综合清理的段落需随产品决定核对。

## 验收

本轮文档按 L0 交付，项目级检查随[推荐方案](recommendation-parity.md)统一记录。`python3 scripts/check_docs.py` 已通过。表中已有测试名供定位回归入口，未据此认定测试通过。

在两个固定 Go 快照上分别运行路由匹配和助手参数检查。实测每份注册表有 70 个不同名称，旧版 69 个工具全部注册。使用合成 owner 调用 `agentScopedTool`，以下 13 组请求在进入数据库前均返回内部错误 `422 agent_invalid_input`。HTTP MCP 会将工具错误编码为 `isError`。此次未经过 HTTP、OAuth 或 stdio。

- 四组 `search_tracks` 分别传 `tag`、`genre`、`label`、`artist_id + role=composer`。
- 两组有声书校对分别给 `get_book_detail` 传 `transcript_chapter=0`、给 `create_draft` 传一段 `book_transcript_review` 修订。
- 四组创建请求分别为歌单和曲目资料附加 `idempotency_key` 或 `summary=false`。另两组批量资料草案分别传共享覆盖、候选 ID 与摘要。
- 一组 `list_metadata_values` 的 `fields` 使用单层 JSON 字符串。Python `mcp_bridge.py:145,279` 先按 schema 解码，Go `agent_mcp.go` 的调用分发直接传入原参数。

五组常规输入解析通过，覆盖关键词加艺人 ID、按曲目 ID 读取、原生数组形式的字段清单，以及不带附加参数的歌单与资料创建。检查限于参数解析和分发，未执行这些请求的数据库操作。

### 全新 PostgreSQL 实测

取本轮推荐修复后的 Go 代码，在隔离环境新建 PostgreSQL 数据库，通过 HTTP 登录合成账号，不导入 SQLite。两项均可复现，排除了旧数据转换的影响。

- 在 5 首合成歌曲中，第 1 首属于甲乐团，第 2 首有播放记录，其余 3 首从未播放。向 `POST /api/v1/ai/discover` 提交「两首没听过的，排除甲乐团」，选本地规则，`limit=10`。响应含全部 5 首，也包含明确排除的艺人和已播放歌曲。
- 添加一档 `serial=true` 的节目，执行 `PUT /api/v1/podcasts/{show}/follow`。随后读取 `GET /api/v1/podcasts/queue/preferences`，全局规则为 `queue_last`，`shows` 为空。此次确认的是规则读取，未模拟下一次 RSS 更新投递。

### 旧库导入实测

用 `111eb8b1` 的 `buildSQLiteFixture` 创建旧 Python SQLite 88 样本，运行完整的 `importSQLite`，在隔离的 PostgreSQL 中检查首次读取及后续写入。SQLite 仅提供升级输入。没有连接家庭实例，没有执行生产迁移。这些诊断在临时归档运行，下面列出供复测的输入与观察，未把已知缺陷写成必须保留的行为。

| 输入与操作 | 导入后的实测结果 |
| --- | --- |
| 按旧版删除流程将同一专辑的三首歌移到 `trash/<id>/`，原曲目标为 missing 并写入回收记录 | 正式导入因找不到 3 份必需媒体而中止。只测了回收站，Drive 部分仍是代码推断。 |
| 三首同专辑歌曲保持旧 ID，只用 `saveMetadataEdit` 改第一首的标题 | 专辑 ID 从 1 个变成 2 个，长度分别为 32、64。测试写入在事务内回滚。 |
| 给第一首歌放置同名 LRC，不添加数据库歌词 | 导入后 PostgreSQL 曲目歌词未包含文件中的测试行。 |
| 开启自动发现，稳定期设为 300 秒。设置播客目录过滤及地区 | 未找到对应的自动发现设置，目录的显式内容过滤恢复为关闭。 |
| 已关注节目开启自动更新，单独设为下一集优先 | 自动更新标志仍为真，`refresh_at` 为空。偏好原始内容有节目键，按服务端结构读回的 `shows` 数量为 0。 |
| 巡检参数含 1 首的 ID 和版本，结果含 1 条问题 | 任务行保留 1 条结果，独立曲目快照和结果明细各 0 条。 |
| 通知只接收错误，自动整理只允许歌单 | 两项设置均未出现在对应 PostgreSQL 偏好表。 |
| 给一份待处理的批量资料草案写入单曲修改并尝试接受 | 预览摘要为空，接受处理函数返回 `draft_preview_required`。 |

### 本轮一并修正

次数榜曾纳入只累计 800 毫秒且未计次的歌曲。`TestRecommendationsHTTP` 先在旧筛选条件下失败，改为按所选指标过滤后，近 7 天与累计次数榜均排除此歌，时长榜仍保留。来源的各项回归见[实施与验证](recommendation-parity.md)。

### 尚未覆盖

仍需在隔离 PostgreSQL 与 SQLite 88 合成快照上验证旧草案关联的候选、旧封面撤销材料和旧转写任务的实际可用性。另需对照真实来源返回的字段、匹配率与搜索延迟。此轮没有逐种验证书籍格式、投放设备、Drive 原件、各客户端离线队列及全部权限组合。

## 建议修复顺序

1. 先排除阻断迁移和影响原件、分组及恢复的情况。用独立副本验证回收站、云端原件、专辑 ID 与文件歌词。
2. 再对照升级前后的用户选择，处理播客调度、待播、目录过滤、音乐自动发现及助手偏好。已升级的实例需先区分用户后来修改的值。
3. 单独核对巡检和草案的恢复条件，按 MCP 准入流程处理旧参数差异。最后补齐找歌约束与排序对照。

## 风险与回滚

保留旧库、托管媒体、歌词侧车和私有配置的一致备份。验证迁移时先在空目标中检查导入后的首次读取，再测试编辑、刷新、重启与恢复。部分问题在首次写入默认值或重算 ID 后才出现。修复导入脚本时还需为已经切换的实例设计数据核对路径，避免重新导入覆盖后续编辑。正式回退按[发布说明](../releases/v0.10.0.md#从-sqlite-迁移和回退)执行，Go 新写入不会自动回到 SQLite。
