# 产品范围

更新日期：2027-01-01。本文只保留定位、能力边界与后置清单；各版本发布与验证记录见 `docs/releases/`。

## 当前状态

Web 和 Android 的一级入口统一为主页、音乐、播客与书架。歌单和收藏歌曲归音乐，个人足迹展示最近收听、离线保存和收听统计。账号授权和设备管理归设置，Web 整理台与管理中心按职责和权限开放。

- [v0.11.2](../releases/v0.11.2.md) 将[批量资料核对](metadata-review-candidates.md)合并为单页，支持跨来源应用、整曲忽略与撤销。请同步升级 Go 和 Web。新版简化 Web 助手顶栏，收起历史后仍可管理当前对话。播客卡片支持重新加载失败的封面。
- [Google Drive](../../contracts/storage-and-podcast-resources.md) 支持音乐、电子书、有声书和播客。服务器按库和全服配额管理原件缓存，媒体由服务端统一中转。
- Web、PWA 和 Android 共用静态封面播放布局，支持日间和夜间模式。按窗口宽度调整单栏和分栏，Android 支持外接键盘。
- [v0.11.1](../releases/v0.11.1.md) 要求服务端和客户端同步升级。服务器账号分为所有者和普通用户，音乐库、书库和播客库分别授予只读、添加、编辑或管理权限。推荐汇总当前用户可见的音乐、播客与书籍。支持扫码登录、查看登录设备及撤销会话。
- Web 管理中心按媒体类型记住[管理范围](../../contracts/multiple-libraries.md#浏览和写入)。多库可汇总查看，写入指定目标库。播客节目可挂入多个库，复用音频和逐字稿，关注、收藏、待播与进度归各账号。服务器所有者统一配置模型和联网检索，按账号授权 AI、后台任务及每日用量。
- 当前稳定发布基线 [0.14.2](../releases/v0.14.2.md) 使用 [Go 和 PostgreSQL（必需 `pgvector` 与内置 `pg_trgm` 扩展）](../../backend-go/README.md)，覆盖 Web、Tauri 2 桌面端（Linux / Windows）、Android 手机/平板与 Cast Bridge。旧 Python 镜像保留在 0.9.2。切换到 Go 需要单独[导入 SQLite 数据](../../backend-go/README.md#从-python-sqlite-迁移)，使用新的数据库和媒体目录，客户端需重新登录。Android Room 保持 v3。正式发布状态以 [GitHub Releases](https://github.com/qingmuhy744/wildstring/releases) 为准。
- Go 支持[数据源插件 ABI v3](../../contracts/plugin-abi-v3.md) 和[转写节点协议 V1](../../contracts/compute.md)。迁移的 Python v2 插件保持禁用，需另行安装兼容包。Web 恢复上次播放时默认暂停，等待曲目授权期间按下播放，在授权通过后从保存位置继续。
- Web 与 Android 支持[播客与有声书接续](../architecture/client-continuity.md)以及[服务端和本机逐字稿跟读](../../contracts/podcast-progress.md)。两端同步电子书和有声书逐章进度。助手和阅读、听书问答需要账号获准使用 AI 且有可用的服务器模型。EPUB 和 TXT 支持跨段选取、批注、服务端托管自定义阅读字体与本机排版偏好。PDF 支持原版页阅读、内嵌目录、全文与笔记检索、按书与横竖屏缩放记忆；Android 平板支持 Jetpack Ink / Google Ink 手写与离线识别，手机和 Web 只读回显。阅读「问 AI」区分按书保存的历史会话与一次性提问通道。有声书支持逐字稿与原文对齐及站内校订草案，配套 [Worker v0.1.3](https://github.com/qingmuhy744/wildstring-transcribe-worker/releases/tag/v0.1.3)（协议 V1）。Web 支持桌面应用安装和离线启动。Web 与 Android 切换歌曲、播客和听书时，系统媒体控件随播放内容更新。
- 各版本交付内容见 [CHANGELOG](../../CHANGELOG.md) 与 `docs/releases/`；实现状态以对应契约和发布说明为准；文档中的计划不代表已实现。

- Schema 85 为本地有声书扩展章节转写及独立书库授权。Web 支持[原文匹配与逐字稿跟读](../../contracts/bookshelf.md#有声书跟读)、播客查找、按说话人筛选和专注阅读。Web、Android 复用账号事件核对接续。使用 [Worker v0.1.2](https://github.com/qingmuhy744/wildstring-transcribe-worker/releases/tag/v0.1.2) 的节点可分别接受播客、有声书、补声纹与歌词任务，批量播客和授权有声书共用一个预取槽。
- Schema 84 记录可撤销的同节目自动归名。管理者可在 Web [节目人物](../../contracts/podcast-people.md)中核对候选和发现常驻声音。Web 节目页支持跨页多选和批量生成逐字稿。可在站内核对说话人、校准歌词并确认逐行修订。实例所有者可查看转写节点的负载与生效策略。SQLite schema 82 引入共享队列，83 保存最新节点采样。配套 [Worker v0.1.0](https://github.com/qingmuhy744/wildstring-transcribe-worker/releases/tag/v0.1.0) 使用[节点协议 V1](../../contracts/compute.md)。
- Web 播客按范围分页，支持预生成逐字稿、平滑跟读和拖动预览。schema 81 记录逐字稿版本与审校状态，外部 MCP 的逐字稿草案可按账号授权自动应用并撤回，详见[草案契约](../../contracts/agent-platform.md)。Web 与 Android 可选用 [Apple Music 地区榜单和 ListenBrainz 相似艺人](../../contracts/recommendations.md)。
- schema 54 增加账号级播客续听模式端点；四端接入先读后播、会话 `intent`、冲突后停传与显式接管，续听模式按账号同步且不迁移旧本机设置。实现与实际验收范围见 [0.8.18 发布说明](../releases/v0.8.18.md)；0.8.20 统一四端恢复、重播请求顺序与界面状态反馈，修复 Android 点播性能及 Web 待播同步问题，schema 保持 54。
- 播客暂停恢复在 Web、Android、macOS、iOS 统一：主动恢复有界读取最新书签，自动音频恢复保留本机位置，失权或结束未确认时不自动改待播／开后继。规则与实际验收见[单集进度契约](../../contracts/podcast-progress.md)及[0.8.20 说明](../releases/v0.8.20.md)。

- Schema 67–71 依次增加书目元数据与锁定字段独立版本（`metadata_version`）、零默认音乐库（移除 `libraries.is_default`）、助手运行流式步骤记录（`agent_runs.steps`）、书库级系列规则与书目系列来源保护（`series_origin`），以及草案撤销状态与私有回滚快照（`reverted` / `reverted_at` / `revert_values`）；个人进度与标注继续独立同步。接口见[书架契约](../../contracts/bookshelf.md)与[智能体平台契约](../../contracts/agent-platform.md)。
- Schema 72–75 依次增加 Cast Hub 的个人投放节点（`cast_nodes`）、按账号区分的草案创建幂等键（`creation_key`）、已有标签的搜索索引回填，以及不可变的草案创建请求指纹（`creation_fingerprint`）。[草案创建](../../contracts/agent-platform.md)重试按初次请求比对，后续编辑不改变新草案的指纹。
- Schema 76 新增独立专辑简介表 `album_metadata`（按库与派生专辑 ID 存储并维护乐观锁版本），专辑列表与详情统一聚合发行日期、厂牌、流派与标签，便携侧车 `.wildstring/manifest.json` 同步携带专辑简介，MCP 与工作台新增可撤销的 `album_metadata` 草案。详见[曲库接口](../../contracts/library-api.md)、[曲库管理](../../contracts/library-management.md)、[便携侧车](../../contracts/wildstring-sidecar.md)与[智能体平台契约](../../contracts/agent-platform.md)。
- Web 与 Android 可配对个人 Cast Bridge，在本机和 DLNA／AirPlay 2 音箱间切换音乐、播客与有声书输出，并针对小爱 S12 等 DLNA 渲染器补齐发现、暂停恢复与结束确认。Android 也支持局域网 DLNA 直连。播客投放核对设备定位，初始定位失败时 Android 保留原断点。投放核需从源码构建，独立安装包、容器分发与修复后的实机复测仍在[投放桥 Phase 5](../plans/cast-bridge.md) 范围内。协议见[投放桥契约](../../contracts/cast-bridge.md)。
- 富元数据第一阶段支持从曲目资料（Android「歌曲详情」）按标签、流派、厂牌筛选播放，按作词、作曲、编曲、演唱等角色浏览作品，并扩展曲目检索与智能歌单规则。见[曲库接口](../../contracts/library-api.md)和[个人曲库契约](../../contracts/personal-library.md)。

- Schema 78 新增长音频暂停事件。Schema 80 增加播客转写节点、任务和单集逐字稿。代码中的 Schema 82 统一[转写与歌词任务](../../contracts/compute.md)。Schema 83 增加转写节点的最新负载采样，实例所有者可在管理中心查看[节点负载](../../contracts/compute.md#节点负载)。Web 支持单集多选、批次控制、[跨集人物确认](../../contracts/podcast-people.md)与[歌词时间校准](../../contracts/lyrics-editing.md)。外部 MCP 凭据须单独获得歌词审阅授权，修订经站内人工确认后才生效。
- Schema 79 为电子书和有声书分别保存账号级章节记录。旧数据只迁移可确认的断点，详见[书架契约](../../contracts/bookshelf.md#个人状态与同步)。

## 定位

撒野是 **AI native 的自托管音乐与播客播放器**，服务端为 Go 与 PostgreSQL，活跃维护 React Web、Android（Kotlin / Compose / Media3）客户端（桌面端以 Web 为主；由于维护精力有限且 Apple Developer Program 注册受阻，原生 macOS 与 iOS 客户端已暂时归档，历史代码快照见 [`archive/apple-clients`](https://github.com/qingmuhy744/wildstring/tree/archive/apple-clients)）。AI 主线围绕 **自然语言找歌、生成歌单、受控整理草案与 MCP 扩展**。

完整流程：挂载只读导入源 → 复制并整理到托管曲库 → 多端浏览曲库与订阅播客 → 播放与查看双语/逐字歌词 → 用自然语言或 MCP 找到真实曲目并生成整理/歌单草案 → 预览或按授权应用 → 播放。

当前面向自托管实例（客户端支持保存并切换多个服务器与多条连接线路），支持多个音乐库、每库多个只读导入文件夹和按库分配成员角色。账号分为所有者和普通用户，库角色分为只读、可添加、资料编辑和库管理员。浏览、搜索与推荐使用个人勾选的库，写入绑定一个库。收藏、跨库歌单和收听记录按用户隔离。播客库按成员授权，公开 RSS 可挂载到多个库并复用音频和逐字稿。个人关注、单集收藏、收听进度与待播列表分开保存；单集级收藏（`单集收藏` / `取消收藏`）提供跨端列表与详情过滤，且在服务端享有音频防清理保护（任一用户收藏即阻止自动与手动资源清理）；实现与验证见[多库与个人关注](../../contracts/multiple-libraries.md)、[播客待播与新集处理](../../contracts/podcast-queue.md)及[播客资源清理保护](../../contracts/storage-and-podcast-resources.md)。Android 原生客户端构建与安装见 [Android 构建与安装](../../frontend/android/README.md)。

## 书架与存储扩展

[自托管书架](../../contracts/bookshelf.md)已接入服务端、Web 与 Android，覆盖独立电子书、有声书及双载体配对。书库管理和访问使用独立来源与授权。硬链接、模式迁移与[便携侧车](../../contracts/wildstring-sidecar.md)同步覆盖音乐库与书库，交付与验证记录见 [0.9.0-alpha.1](../releases/v0.9.0-alpha.1.md) 至 [0.9.0-alpha.34](../releases/v0.9.0-alpha.34.md) 发布说明。

## 首版范围与验收

| 能力 | MVP 边界 | 验收条件 |
| --- | --- | --- |
| 曲库导入 | 从只读源复制 MP3、FLAC、M4A 到托管库；整理目录、复制侧车、读取标签；识别文件变化 | 重扫不重复入库；损坏文件单独报错；源文件内容不变，重复导入不覆盖托管副本修改 |
| 浏览与搜索 | 歌曲、歌手、专辑；分页、关键词搜索和基本筛选 | 中文、繁体标签可展示；无结果时返回空结果 |
| 网页播放 | 播放/暂停、队列、上一首/下一首、进度和音量；优先原文件串流 | 验证 Range、切歌和断连错误；不兼容格式明确提示 |
| 本地歌词 | 同名 LRC、纯文本与可读取的内嵌歌词 | 逐行歌词跟随播放；没有歌词时仍可播放 |
| 元数据修复 | 在服务端手动/批量编辑标题、艺人、专辑、曲目编号与封面；含歌词编辑与逐行打点；先预览，数据库覆盖与显式写回分开 | 核对文件版本，逐曲原子替换并保留曲目 ID；大文件不需在客户端来回传输 |
| 自然语言找歌 | 将意图转为曲库检索、过滤与候选选择 | 只返回存在且可访问的曲目 ID；歧义版本允许追问 |
| AI 歌单 | 根据自然语言、元数据和可用偏好生成歌单草案 | 展示真实曲目与依据，预览后保存；空曲库不编造结果 |
| 歌单管理 | 创建、重命名、增删曲目与排序 | AI 与普通界面共用业务校验 |
| 基础管理 | 本地账号、管理员/普通用户、改密/重置、模型配置和任务状态 | 密钥不下发浏览器；认证完成后再考虑局域网开放 |
| 后台任务 | 扫描等任务的持久状态、可恢复执行和失败反馈 | 重启后不把未完成任务当成功，可查看进度和原因 |
| 自托管 | 应用镜像包含后端与 Web。Go 使用独立的 PostgreSQL 和媒体卷 | 容器重建不丢数据；音乐只读；无模型时仍可浏览和播放 |

“可扫描”与“目标浏览器可播放”分别验收。首版不承诺所有编码均可直放；已实现客户端明确请求的无损到 AAC 转码与偏移跳转；平台兼容状态见交付说明。

已核对的下一阶段播放方案：客户端明确请求 AAC 和目标码率时，对无损音源实时转码；有损音源默认直放，转码结果提供服务端缓存与清理。后端与 Web 已实现，接口、默认值与验收边界见 [AAC 实时转码与缓存设计](../architecture/playback-transcoding.md)。

## AI 边界

- 服务器所有者配置模型与检索服务，按账号设置 AI 权限、每日调用额度和后台授权。普通成员默认停用 AI，联网检索由本人选择开启。MCP 和受控巡检遵守相同的调用权限。结果默认保存为站内通知，由 Web／Android 上线或回到前台后拉取，Telegram 为可选外部渠道；暂不实施 SIWC。真实上线状态以发布记录、[Agent 契约](../../contracts/agent-platform.md)和 [Agent 运行说明](../architecture/agent-platform.md) 为准。
- 受控工具先提供搜索曲库、读取曲目、生成歌单草案和保存歌单；共用普通业务服务和权限。
- 从元数据与结构化搜索开始，根据真实查询效果再补文本向量检索。
- 听感、音色和音频相似性需要音频分析证据，不由模型猜测补成事实。
- 候选曲目 ID 经服务端校验，显示推荐依据。Apple Music 地区榜支持本库与库外，ListenBrainz 相似艺人只匹配本库。来源与模型可独立关闭，详见[推荐契约](../../contracts/recommendations.md)。
- AI 修复建议先展示差异，批准后保存数据库覆盖；仅管理员可以预览并[显式写回本地独立副本](../../contracts/library-management.md#显式写回托管副本标签)。日常扫描只读取音乐文件。不默认向外部模型上传整份私人曲库。

## 后置能力

[阅读助手防剧透与人物回顾](../../contracts/bookshelf.md#书库与权限)已支持按阅读位置检索前文和查看带出处的人物卡。Web 和 Android 可按章内播放位置回顾有声书逐字稿，MCP 可经单独授权[匹配合集并参考原文校对](../../contracts/agent-platform.md#有声书逐字稿校对)。隐性剧透、跨作品准确性和二次复核保留为后续评估项。

无人值守批量写回原文件标签、音频内容向量、模型训练、网盘挂载、复杂多镜像 CUE/DSD、独占硬件输出、车载、OpenSubsonic、多用户协作歌单与将 Web 或 Android 客户端用作远程受控播放端仍属后置能力。Web、Tauri 2 桌面端（Linux / Windows）与 Android 客户端、多库与个人播客关注、MCP 受控工具与整理草案、托管副本标签写回与音频探刀分轨已按批次交付（见 `docs/releases/`）；原生 macOS 与 iOS 客户端曾按批次交付，现因维护精力与 Apple Developer Program（ADP）注册门槛暂时归档（见 [`archive/apple-clients`](https://github.com/qingmuhy744/wildstring/tree/archive/apple-clients)）。外部信息自动匹配与可恢复批量目录整理另行验证，文件标签写回仍须作为显式操作且只针对托管副本。

第三方来源的覆盖率和使用条件后续单独核验，不直接把原始讨论里的接口变成首版依赖。

## 里程碑

1. **M0 工程基座**：依赖锁、Make、hooks、测试、Docker、Actions；网页显示真实连接状态。
2. **M1 曲库与整理**：PostgreSQL 模型、扫描、浏览、搜索、管理员认证，以及元数据修复的预览、应用和显式写回。
3. **M2 播放**：原文件串流、网页队列、本地歌词与浏览器兼容验证。
4. **M3 AI**：模型适配、受控工具、自然语言找歌与歌单预览/保存。

完整 MVP 需要 M1–M3 全部通过。使用有权使用的中文曲库，覆盖繁体、同名、现场与多发行版本；至少整理 30 个有预期结果的 AI 查询，检查筛选、可播放性、歧义处理与零虚构曲目 ID。0.3.0 已增加 30 条中文本地检索条件的 API 验收及真实 HTTP 模型夹具；云端模型听感与真实账号授权的验证边界见 [0.3.0 说明](../releases/v0.3.0.md)。
