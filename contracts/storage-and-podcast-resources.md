# 库存储、迁移与播客共享资源

存储契约起于 schema 43，单集收藏保护在 schema 50 引入；当前 schema 以 `backend-go/migrations.go` 为准（schema 51 移除旧 AI 配置、schema 52 把稍后听并入待播列表，均不改变存储与资源结构）。历史验证记录见 [0.8.0 说明](../docs/releases/v0.8.0.md)、[0.8.3 说明](../docs/releases/v0.8.3.md) 与 [0.8.8 说明](../docs/releases/v0.8.8.md)。重管理只在网页开放，Android 保留消费、库选择和有权限的轻量资料修改。

## 库配置

原有 `source_roots` 保持兼容；新增 `paused_source_roots`（省略则保留原状态）和新建库可选的 `managed_root`。源为现存的只读绝对目录；托管目录可写且独立，禁止库间、与来源及运行数据目录交叉。更新已存在库的托管路径返回 409 `library_migration_required`。

所有者通过 `POST /api/v1/libraries/{id}/migrations` 提交 `{version,managed_root}`，GET 同一路径查看进度。任务持久化，复制全部文件、校验内容和源文件稳定性后，原子切换库根目录与导入清单；保留库、曲目、歌单和进度 ID，并保留旧文件。失败保留原库与已复制文件，支持 `POST /migrations/{job_id}/retry`。目标目录须为空或属于该任务，不能覆盖已有不同内容。迁移与导入/扫描共用锁，重启恢复未完成任务。

网页集中配置每库自动导入开关、检查间隔和文件稳定等待时间；每个来源可单独暂停自动监听，手动导入仍可使用。审批和重试保留实际来源；当前导入忙碌时，显式审批的后续任务持久排队，按顺序执行。

## 音乐库与书库的共享路径边界

书库配置采用独立的 [书库接口](bookshelf.md)。自定义托管目标、已登记来源、排队或执行中的迁移目标、失败后保留的迁移目标和成功迁移后保留的原目录参与跨库重叠校验。书库托管目标默认在运行目录下的 `books/<library_id>`。来源与托管目标均需避开播客和 Web 目录，来源还需避开运行目录。通用文件夹创建接口对已登记的书库来源执行只读保护。

音乐库与书库支持选择独立副本或硬链接模式，配套[便携侧车](wildstring-sidecar.md)同步覆盖两类库；早期交付边界与历史验证记录见 [0.9.0-alpha.1 发布说明](../docs/releases/v0.9.0-alpha.1.md) 与 [0.9.0-alpha.3 发布说明](../docs/releases/v0.9.0-alpha.3.md)。硬链接启用时先检查设备，再使用现存源文件探测真实权限，探针只在托管根目录建立临时目录项。跨挂载返回 `hardlink_cross_device`，其余受支持条件不足返回 `hardlink_not_supported`。显式迁移使用原有版本校验和持久任务约束，原地重链按文件恢复，并以已成功重链的旧副本逻辑字节数统计预计节省空间。

## 独立副本的克隆检测

仅实例所有者可调用 `POST /api/v1/sharing/{kind}/{library}/storage/check`，要求客户端标头，无需请求体。`kind` 为 `music` 或 `book`。只检测该库已登记的来源和当前托管目录。其他库类型或库不存在时返回 404，Google Drive 库返回 409 `remote_storage_local_operation`。

响应形如 `{"sources":[{"source_id":"…","reflink":"available"}]}`，没有来源时返回空数组。每个来源仅从少量已登记文件中选择一个可读的非空普通文件，尝试克隆到托管目录并清理临时文件。检测不写入来源、不遍历目录、不返回文件路径。浏览库和获取存储清单不会触发检测。

- `available` 表示样本克隆成功。
- `fallback` 表示该样本无法使用克隆，导入独立副本时会回退到普通复制。
- `unknown` 表示缺少可用样本、目录不可用或检测出错。

结果只反映本次抽样。检测不修改存储模式，无法据此判断已有文件是否共享数据块或计算节省的空间。

## Google Drive 媒体存储

每个库的 `storage_backend` 为 `local` 或 `gdrive`。服务端通过独立绑定记录保存账号、Drive 根目录、变更游标和缓存配额。本地库继续按 `storage_mode` 使用 `copy` 或 `hardlink`。Google Drive 库的本地目录服务于派生资产，绑定与本地目录迁移分别管理。

在「管理中心 → 音乐库与导入 → 存储与曲库」添加自建 Google Cloud Web OAuth 客户端，启用 Drive API，并登记界面显示的回调地址 `/api/v1/remote-storage/callback`。推荐 `drive.file` 托管上传，留空目录 ID 可创建专用目录，填已有 ID 时需要该 OAuth 客户端已有权限。已有文件目录使用 `drive.readonly`，填入文件夹 ID，并将 OAuth 同意屏幕发布到 In Production 以避免 Testing 模式下的短期刷新令牌。权限类别见 [Google Drive OAuth scopes](https://developers.google.com/workspace/drive/api/guides/api-specific-auth)。

账号配置、授权、测试、解除绑定、建库、同步及缓存维护由所有者操作。写请求使用客户端标头。所有 Google 请求使用固定官方 HTTPS 地址和服务端出站代理策略。回调落地页在同源提交一次性授权结果，服务端验证发起授权的所有者会话、有效期、随机 state 和由服务端计算的回调地址。OAuth Client Secret、访问令牌及刷新令牌存放在 `storage-secrets/` 下权限为 `0600` 的文件内，SQLite 只保存文件引用。备份和恢复时应配套保留数据库及该目录的权限。

管理 API 前缀为 `/api/v1/remote-storage`：

| 方法与路径 | 用途 |
| --- | --- |
| `GET /accounts`、`POST /accounts` | 列出或创建账号。创建提交 `{name,client_id,client_secret,scope_mode}`，返回公开账号状态与邮箱。 |
| `POST /authorize`、`POST /test`、`POST /revoke` | 提交 `{account_id}`，分别发起绑定、测试连接、解除授权。重新授权须连接原先绑定的 Google 账号。 |
| `POST /libraries` | 提交 `{collection,name,account_id,folder_id?,cache_max_mb?,initial_member_id?,auto_pair?}`，创建 `music` 或 `books` 云端库。 |
| `POST /sync`、`POST /cache/clear` | 提交 `{collection,library_id}`，触发同步或清理本机热缓存。 |
| `POST /cache` | 提交 `{collection,library_id,cache_max_mb}`，调整本库的服务器热缓存上限。 |
| `GET /cache/server`、`PUT /cache/server` | 读取全服原件缓存使用量与上限，或提交 `{cache_max_mb}` 修改上限。响应含 `cache_max_mb` 和 `cache_used_bytes`。 |
| `POST /cache/clear` | 提交 `{"collection":"server","library_id":""}` 清理全部 Drive 热缓存。 |
| `GET /podcasts`、`PUT /podcasts` | 设置新保存单集的目标，提交 `{account_id,folder_id?}`，账号为 `null` 时回到本地。返回账号 ID、目录名和云端单集数。 |

首次同步分页读取根目录树，后续同步使用 Drive `changes.list`，游标失效后重新校对目录。音乐文件移出目录或删除后保留曲目 ID 与个人信息并标记缺失。音频标签通过分块 Range 读取，曲目、封面、歌词、书目与电子书章节保存在服务端。托管上传用 Drive Resumable Upload 写入目标文件夹。与源媒体有关的文件写入仅限 `drive.file` 的托管上传。

播放器、阅读器与计算节点只访问本服务的媒体地址。服务端处理 Google OAuth、目录增量同步、原件分段读取、缓存和音频转码。客户端无需挂载远程文件系统，也不持有 Google 令牌。音频、书籍和保存的单集可存放在 Drive，目录、权限、进度、笔记、逐字稿和派生索引留在服务端。

### 服务器缓存

在「存储与曲库」调整 Drive 原媒体的全服预算，初始为 4096 MiB。音乐库和书库各有单库上限，初始为 2048 MiB。两级均以 MiB 计量，允许 0 至 1048576。实际占用受两个上限共同约束。设为 0 会清除相应缓存，之后直接中转。缓存命中仍检查当前库权限和账号连接状态。相同版本的完整原件可响应任意 Range 请求，已完整读取的单段也可复用。转码和文档解析使用的完整输入同样可以回填。按最近访问时间淘汰，清理保留 Drive 原件。上传暂存、处理中的临时文件、转码输出和用户设备下载单独计量。

### 播客存储

所有者可将之后保存的播客写入有 `drive.file` 权限的账号，使用选定文件夹或自动创建专用目录。已有单集继续从保存时的位置读取。只读账号不可用于上传。服务器先下载并检查音频，再分块上传，成功后保存 Drive 文件引用并移除本地暂存。云端写入失败保留任务错误，可在恢复授权或空间后重试。取消个人保存不会删除云端原件。本地过期清理只处理本地托管音频。

## 播客保存、单集收藏与复用

播客音频目录不得与导入源、音乐托管目录或 Web 目录相互包含，也不得包含整个运行数据目录。音频占用总量按规范化后的文件路径去重。

`POST /api/v1/podcasts/episodes/{id}/download` 改为登录用户保存共享音频；重复保存幂等。现存有效文件返回 `{id,status:"reused",saved:true,reused:true}`；否则建立个人引用并复用/创建单一下载任务。普通听众也可保存。`DELETE` 同路径只释放本人引用，不直接删文件。单集响应以 `resource_saved` 标记本人手动保存，`resource_automatic` 标记本人自动保存。关注、进度和手动保存彼此独立，听完/取关不释放手动引用。

引用数从唯一的 `(user_id,episode_id)` 关系计算。旧音频和新音频适用同一套引用、保留天数、使用状态及手动保护规则，不自动为任何用户建立手动保存引用，自动引用由各自的节目策略生成。

### 单集收藏与服务端音频清理防护（schema 50）

用户可通过 `PUT /api/v1/podcasts/episodes/{id}/favorite` 对单集进行收藏（`favorite: bool` 或 `loved: bool`，缺省默认为 true）或取消收藏。当前用户收藏的全部单集 ID 列表由 `GET /api/v1/podcasts/favorites/ids` 提供，单集详情列表由 `GET /api/v1/podcasts/favorites` 提供。

**服务端音频防清理保护语义**：
1. **收藏即保护**：系统内只要有**任意一位用户**收藏了某单集（即 `EXISTS (SELECT 1 FROM podcast_favorites WHERE episode_id = ?)`），其对应的底层音频文件即获得永久保留保护。
2. **冻结零引用计时**：在 `synchronize()`、`downloaded()`、`release()` 及单集收藏变更时，若单集存在任一用户的收藏记录，其资源状态表中的 `zero_since` 强制保持为 `NULL`，不进入零引用保留倒计时。
3. **清理程序防护拦截**：无论是定时自动清理还是管理员发起的显式清理（`POST /api/v1/podcasts/resources/cleanup`），资源候选行均检查 `favorite_count`。若 `favorite_count > 0`（即存在用户收藏），清理程序直接跳过该单集及其底层音频文件，绝对不会删除。
4. **释放与恢复**：只有当**所有用户**均取消对该单集的收藏，且该单集无其他有效下载/缓存引用时，`zero_since` 才会恢复打点，并在超过设定的零引用保留天数后方可被自动清理。
5. **去重与合并兼容**：当播客或单集发生去重合并（`_merge_episode`）时，`podcast_favorites` 记录自动无损迁移至合并后的目标单集，保证用户收藏与清理保护不因数据去重丢失。

播客库管理员对库内节目的 `POST /api/v1/podcasts/{id}/download-all` 同样为当前操作者建立全部单集的手动引用，已有音频直接复用，缺少的音频进入共享队列；不替其他用户建立保存记录，重复提交不重复保留或下载。

schema 39 移除此前自动添加且未被手动修改过的历史保护（`protected=1 AND version=1`），保留明确设置的保护、已有引用、音频文件和自动清理配置。迁移本身不删除文件。后续发现已有音频也默认不添加保护，自动清理由管理员现有开关及保留天数决定。

## 远程播客访问

`GET /api/v1/podcasts/{id}/cover` 需要登录并具有该节目访问权限。Android 的订阅列表、节目详情、待播节目、播放器及系统媒体封面均通过此服务端接口获取，并使用按账号隔离的封面缓存。发现页已入库的节目使用同一接口。未入库节目通过需要登录的 `GET /api/v1/podcasts/directory-cover/{key}` 获取封面；`key` 为搜索／榜单响应提供的 `artwork_key`，服务端只允许获取已返回目录结果中的封面，不接受客户端图片 URL。目录搜索的 `artwork_url` 只返回站内地址。目录封面与地址在 PostgreSQL 中缓存 1 小时，地址最多 512 项、图片最多 64 张；标识失效返回 404，刷新目录可重新获取。目录封面沿用下述出站策略、图片校验和响应头，不会创建节目或关注记录。入库节目的有效封面随节目保存在 PostgreSQL，独立于目录缓存。迁移时读取旧版节目的 `cover.jpg`。封面地址变化或保存超过七天后，下次访问时尝试更新，图片获取失败时继续使用已有副本。没有副本时按现有出站策略抓取数据库中的节目封面地址；不接收客户端提交的任意图片 URL。图片限制 8 MB，拒绝非 JPEG/PNG/WebP 与超大像素图片，输出最长边 768px 的 JPEG 并原子缓存。没有图片返回 404，上游失败或无效图片返回 502，超限返回 413，地址策略拒绝返回 422。加载失败时保留客户端占位图，不阻断播放。

节目和目录封面遵循[封面缓存](local-library-assets.md#封面缓存)约定。个人头像 `GET /api/v1/auth/avatar` 仍返回 `Cache-Control: private, no-cache`，每次复用前须重验。三者均以 JPEG 内容的 SHA-256 生成强 `ETag`，`If-None-Match` 命中返回 304。

Android 播客音频通过已鉴权的 `stream?proxy=1&cache=1` 获取，复用设备离线文件、设备播放缓存与服务端现存文件；网络请求及 Range 均由服务端代理，不直接连接源站，也不在失败时切换源站。后台缓存仍按原有网络设置调度。

RSS、封面、音频下载与远程串流共用同一出站策略：只允许 http(s)，拒绝 URL 中的凭据、`localhost`/`.local`/`.internal` 与非公网 IP 字面量；直连时每个连接只解析一次 DNS，任一答案非公网即拒绝，重定向重新校验。走管理员配置的出站代理时由代理解析目标域名。

DNS 答案落在 `198.18.0.0/15`（Clash/mihomo/Surge fake-ip 模式）时单独返回 422 `remote_url_fake_ip`，客户端提示开启选项或配置代理。服务端设置 `WILDSTRING_PODCAST_ALLOW_FAKE_IP=true` 后仅放行该段的 DNS 答案（含 IPv4 映射的 IPv6），默认关闭；其他私有范围及 URL 中直接写出的 `198.18.x.x` 仍拒绝。开启意味着信任本机 fake-ip 网关会把这些地址转发到公网，如果内网真实使用该网段则不要开启。

`GET/HEAD /api/v1/podcasts/episodes/{id}/stream` 优先使用服务器已有音频。未命中时由服务端请求源站并转发 Range，客户端始终从服务端获取响应。省略 `proxy`、传 `proxy=0` 或 `proxy=1` 的行为相同。是否申请播放缓存由 `cache=1`、账号偏好和网络策略决定，HEAD 不申请缓存。

上游连接失败或返回其他错误时返回 502 `podcast_audio_upstream_failed`，上游 416 返回 416 `podcast_audio_range_not_satisfiable`，地址被拒绝返回 422 `invalid_podcast_audio_url` 或 `remote_url_fake_ip`。

同一接口带 `download=1` 时以附件下载到用户设备，保留会话认证、播客库访问权限、Range 和本地文件传输租约。服务器已有音频直接复用，否则沿用相同的远程代理及错误处理，不跳转跨源地址。文件名使用单集标题与音频格式（远程响应 MIME 优先，其次源地址扩展名，未知使用 `.audio`），不转码。此操作不建立个人保存引用、不触发服务器缓存；「保存到服务器」仍使用独立的 POST／DELETE download 接口。Web 单集详情分别展示播放／待播操作、下载到设备与服务器保存。

## 共享音频管理

仅所有者通过 `/api/v1/podcasts/resources` 分页查看全服已下载单集的引用数、文件大小和保护状态。列表按单集 ID 排序，`total` 统计单集，`total_bytes` 按文件路径去重。下载完成时记录 `file_size`，已有记录沿用原大小。未知大小在后台补齐前按零计。列表不逐个访问磁盘，实际清理前仍在锁内核验文件。

`GET/PUT /resources/settings` 采用版本校验，配置是否自动清理和零引用保留天数。`PUT /resources/{id}/protection` 显式设置或取消手动保护。

播放缓存偏好目前按 `user_id` 独立（当前单集、下一集和网络条件），应用于该用户的所有节目；音频文件及下载任务仍共享。节目自动下载按 `(user_id,podcast_id)` 独立，节目 RSS 更新频率和传输参数仍由管理员配置。手动保存、自动保存和临时播放缓存分别记录，底层音频及下载任务共享。

schema 41 增加按账号记录的 `podcast_playback_cache`。通过 `stream?cache=1` 且符合本人的缓存和网络设置时，记录当前单集与启用预取的下一集；直接复用服务器已有音频也记录归属。单集响应新增 `resource_playback_cached`，网页与 Android 的「我的下载」合并本人手动保存、自动下载和播放缓存；网页另以「服务器已有」显示共享音频状态，Android 只保留「全部 / 收藏 / 我的下载」。播放缓存不建立长期保留引用，正常零引用清理仍可回收，回收成功后同步移除缓存归属记录。旧音频不推测原下载人，已有手动、自动引用、进度和文件保持原状。

`GET /api/v1/podcasts/downloads/queue` 限所有者或对应播客库管理员使用。`POST /api/v1/podcasts/resources/cleanup` 仅所有者可用。两者指定 `podcast_id` 时只处理该节目。清理接受 `{dry_run:true|false,podcast_id?:id}`，默认只预览。自动清理遵守保留期限，显式手动清理允许立即清零引用文件。清理在事务内重新核对引用、保护、下载状态和播放/传输租约；共享同一路径的其他资源也受保护。新增保存与清理串行化，不能把他人新建立的引用对应文件删掉。文件实际删除失败不清空登记。进行中的下载与播放不回收。

安卓个人保存使用同一接口，复用时提示“已复用服务器已有音频，无需重复下载”。手机离线副本仍需独立传输。网页保留全量下载、共享节目删除、资源清理和存储策略；安卓移除上述重管理入口。

本地接口回归另保留 [Postman 集合](checks/storage-resources.postman_collection.json)，仅允许访问本机隔离服务，并在执行写入前校验 `Storage Resource Fixture` 标记；需要预置 `storage-resource-shared` 与明确手动保护（版本大于 1）的 `storage-resource-legacy` 测试音频。该夹具 ID 保留兼容，不代表自动添加历史保护。检查同时验证两个用户的播放缓存偏好互不覆盖。使用临时测试凭据、`--no-report-events` 执行，不绑定或发布云端工作区。

## 用户自动下载与个人访问（schema 40）

无人关注的节目暂停定时 RSS 更新，重新关注后恢复原策略；不会改写节目 `auto_update`，也不会删除节目、单集或个人收听记录。自动下载仍要求本人的有效关注，手动保存引用独立保留。无引用音频按前述资源清理规则处理。

`GET/PUT /api/v1/podcasts/{id}/download-settings` 读写当前账号的节目策略：`{version,download_policy,retention_policy,slow_download?}`（响应同时包含 `active` 与 `slow_download` 布尔值，默认 `false`）。支持关闭、最新 3/5/10 集、本人未听完、全部；保留规则支持保留策略范围内音频、听完释放自动引用；开启 `slow_download`（平缓下载）或源站触发限流自动降级时，下载任务进入独立的慢速通道（1 个慢速 Worker，与 2 个常规下载 Worker 隔离），不抢占手动保存与即时播放，只有该节目所属目录的管理员可修改 `slow_download`。自动下载需要本人关注且账号启用。节目 RSS 更新频率、下载传输与重试参数、共享文件清理由管理员管理。

最新 N 集先按发布时间（兼容 ISO 和 RFC RSS 日期，缺失时使用入库时间）确定固定窗口，再判断文件是否缺失；已缓存或听完的单集不会令窗口向旧集扩张。关闭策略、取关或窗口变化只释放自动引用。引用按用户、单集计数，分别记录手动和自动来源；两者并存仍计一个用户引用。手动取消保存只释放手动来源，文件只有在全部引用释放后才进入普通清理。

旧手动引用迁为手动来源。旧全服策略迁移给已有关注者，新增关注默认关闭；不替任何用户新增关注，不删除音频、旧进度、旧全服配置或歌单。

[播客库的成员角色](podcast-search.md#播客库与个人关注)决定访问范围。库管理员能查看本库节目存储情况并管理下载任务。共享音频清理、保留策略和存储设置只允许服务器所有者操作。个人下载策略和保存引用按账号隔离，取消保存只释放自己的手动引用。

网页个人偏好按同源下的账号保存；安卓按服务器与账号保存。旧设备偏好只迁给迁移时的账号，其他账号从默认值开始。账号切换不继承其他人的网络许可、音质、主题、列表或歌词偏好；设备启动图标与服务器连接信息保留本设备范围。此处不承诺不同设备同步界面偏好。网页的非认证 API 请求附带当前账号绑定 `X-Wildstring-Account`；与会话账号不符返回 401 `account_session_changed`，避免跨标签页换账号后旧页面写入新账号。旧客户端省略此标头时仍按真实会话授权，标头本身不能授予任何权限。


个人自动下载及访问隔离另见 [Postman 检查](checks/podcast-personal-settings.postman_collection.json)；使用同一隔离存储夹具和 [本地 RSS 模拟](checks/rss.context.md)，覆盖两用户独立策略、重复刷新固定窗口、手动/自动引用、重复队列与未知节目拒绝访问。模拟音频为传输测试字节，实际编码播放由已有音频回归覆盖。
