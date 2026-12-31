# 投放桥 API 与协议

## 连接与配对

控制端凭登录会话管理个人节点（`GET/POST /api/v1/cast/nodes`、`DELETE /api/v1/cast/nodes/{node_id}`）。创建时一次性返回配对令牌，服务器仅存哈希。节点连接 `/api/cast/ws` 时通过 `Authorization: Bearer <cast_node_token>` 认证，令牌只能访问节点所有者有权投放的资源。

与 HTTP 共用 Host 白名单及受信代理配置。白名单按实际 `Host` 检查，`X-Forwarded-Host` 不参与。设置 `https_only` 时有效 WebSocket scheme 必须为 `wss`，包括由可信代理的 `X-Forwarded-Proto` 解析出的 TLS 连接。策略拒绝在认证和接受握手前发送 ASGI `websocket.close`（`1008`）。

## 队列与媒体权限

控制端通过登录会话提交 `POST /api/v1/cast/commands`。音乐使用原曲目 ID，播客使用 `podcast_ep_<episode_id>`。有声书使用 `book_ch_<book_id>_<chapter_index>`，按最后一个下划线分隔书目 ID 和非负十进制章号。三类 ID 可混排，允许重复。以下示例从第二项的 6 秒处开始。

```json
{
  "node_id": "node-id",
  "device_id": "dlna:speaker-id",
  "action": "play_queue",
  "track_ids": ["track-id", "podcast_ep_episode-id"],
  "start_index": 1,
  "position_ms": 6000
}
```

- Hub 按发令账号解析全部条目，播客遵循[播客库成员权限](multiple-libraries.md#播客)。无权限、单集不存在或缺少音频地址时整条命令返回 404 `track_not_found`，不向节点发送部分队列。节点不存在、属于其他账号或已撤销返回 404 `cast_node_not_found`，节点离线返回 409 `cast_node_offline`，设备不在快照中返回 404 `cast_device_not_found`，空队列或起始下标越界返回 422 `invalid_cast_command`。
- 节点收到的 `tracks[]` 与状态中的 `track_id` 保留前缀。单集使用单集标题、作者（缺省取节目名）、节目名作为 `title`、`artist`、`album`。`duration_ms` 为毫秒，`mime_type` 优先取缓存路径后缀，再看音频 URL 路径，未知时为 `audio/mpeg`。不下发源地址或本地文件路径。
- Bridge 用节点 Bearer 读取 `GET/HEAD /api/v1/podcasts/episodes/{episode_id}/stream?proxy=1&cache=1`。已保存文件优先，未命中时服务端代理音频并转发 Range，保留上游 206、416 和 Content-Range。所有调用方共用[服务端串流规则](storage-and-podcast-resources.md)，省略 proxy 也不跳转到 RSS 源。cache 仅对 GET 申请播放缓存，遵守账号缓存开关和网络策略，未传网络类型时按 unknown 处理。播客不附加音乐转码参数，AirPlay 2 仍受原始编码支持与缓存容量限制。
- 播客 `cover_url` 为 `/api/v1/podcasts/{podcast_id}/cover`，无封面时为 null。音乐为 `/api/v1/tracks/{track_id}/cover`，缺省时 Bridge 仍尝试同曲目封面。封面只用 GET。Bridge 只接受对应类型的同源相对路径，保留配置的服务端部署子路径，拒绝外链、转义、路径穿越、查询串和片段。音箱只接收 Bridge 临时地址，封面不可用不阻断音频。
- 有声书按节点所有者的 `books:read` 与所属书库授权解析。书、章或音轨不存在、文件不可用或无权点播时，整条队列返回 404 `track_not_found`。章节名和作者列表分别回退到书名，专辑为书名，时长为章长。允许显式点播隐藏章。
- `QueueTrack` 的可选字段 `stream_path` 指向 `/api/v1/books/{book_id}/audiobook/files/{file_index}/stream`（GET / HEAD），有封面时 `cover_url` 指向 `/api/v1/books/{book_id}/cover`（GET）。桥逐段核对同源路径、条目中的书目 ID 和十进制文件序号。单文件多章或章节只覆盖部分文件时，另传可选的 `clip_start_ms` 和 `clip_end_ms`，分别为文件内起点和排他终点。命令与状态位置均相对章首，桥和直连端仅在设备定位和读取时转换为文件位置。
- 音乐、播客和有声书媒体路由优先验证显式 Bearer，按节点所属账号逐请求校验权限。无效或撤销的令牌返回 401 `authentication_required`，越权媒体返回 404。节点令牌不授权读取书目、章节列表、节目目录、单集详情、进度或执行保存。个人关联与管理员全服目录权限沿用普通播放规则。

## 设备与控制

- 每次连接成功后，Bridge 发送 `node_hello` 和完整的 `device_snapshot`，包括无设备的空快照。后续发现变化再发完整快照。节点断开时该连接的设备和状态从在线快照移除。待发送的 `playback_state_update` 按设备合并为最新状态，上限 256 台，满额时替换最早更新的设备状态。发现快照移除设备时，Bridge 清理其待发状态，Hub 忽略当前连接快照之外的设备状态。状态积压期间设备发现和轮询继续执行，`command_ack` 直接发送。
- Hub 的 `command_id` 从每次启动的新随机起点递增，保持在 JSON 安全整数范围内。Bridge 对近期处理过的 ID 重放原始 `command_ack` 的 `ok` 与 `error`，重复命令不再次执行。
- 控制端读取 `GET /api/v1/cast/devices`，通过 `POST /api/v1/cast/commands` 控制播放。请求成功返回 `{ok, command_id}`。节点返回失败时，HTTP 返回 502 与节点的失败原因。Hub 从发送阶段起等待 ACK，10 秒超时返回 504 `cast_command_timeout`。Bridge 按音箱顺序执行命令，不同音箱并行。9 秒预算从 Bridge 收到命令时起算，排队耗尽预算时直接返回失败 ACK `cast_command_timeout`。
- AirPlay 2 命令在同一预算内完成，含音频下载与 RTSP/PTP 握手，超时返回 `airplay_command_timeout`。收到 Stop 时，Bridge 取消该音箱当前及先前排队的启动和定位重建，取消的命令返回 `airplay_start_cancelled`。
- 中途取消或传输失败的 AirPlay RTSP 交换会关闭该连接。重新播放或定位时重新建立 RTSP 会话。
- 配对后的 `OPTIONS *`、`RECORD`、初始 `FLUSH` 或初始音量设置遇到传输或解析错误时，启动返回失败，Bridge 不安装播放会话或发布 `playing`。`RECORD` 等待超过 2 秒返回 `RTSP protocol error: RECORD timed out`。收到完整的非 200 响应时允许继续启动。
- DLNA 启动超时返回 `dlna_start_timeout`，其他命令超时返回 `dlna_command_timeout`。渲染器确认 Play 时，Bridge 提交当前播放会话和流租约。初始 Seek 使用命令的剩余预算。Seek 超时或失败时，播放与流租约继续有效，Bridge 发出 `playing` 状态并返回失败 ACK `dlna_initial_seek_timeout` 或 `dlna_initial_seek_failed`，状态的 `error` 使用同一值。当前条目与下一条目均为音乐时，Bridge 异步预载后继条目。
- DLNA 初始 Seek 成功时，Bridge 丢弃定位前采集、尚未提交的轮询结果。Bridge 按状态快照的生成顺序合并每台设备的待发报告，迟到的旧快照不会覆盖已发布的新状态。

### DLNA 发现与恢复

- 自动选网卡时优先使用局域网接口，降低隧道接口的优先级，显式指定接口仍优先。每轮 SSDP 发送 MediaRenderer:1、AVTransport:1、`upnp:rootdevice` 和 `ssdp:all`，按 LOCATION 去重。描述按 AVTransport、RenderingControl、ConnectionManager 服务类型前缀匹配版本，忽略没有 AVTransport 控制地址的应答。
- `play_queue` 起播后，有 RenderingControl 时在命令剩余时间内并行读取一次 GetVolume、GetMute，最多等 750 ms。成功的字段写入首次回报，单项失败不影响另一项或起播。
- 暂停前用最多 750 ms 补读一次正位置。控制端暂停期间，PAUSED_PLAYBACK、TRANSITIONING、STOPPED 和 NO_MEDIA_PRESENT 的零位置都不会清除断点或释放播放租约。正常播放中的 TRANSITIONING 零值也不覆盖断点。
- 快速恢复先用最多 1 秒探测传输状态。媒体丢失时重设 URI 再 Play，其他状态先尝试 Play，失败或 3 秒内无响应也重装。显式 Stop 已释放租约时从保留的队列项重新取流。Bridge 和 Android 直连音乐在 STOPPED 时重装。Android 主动暂停的播客和有声书在文件断点至少 3 秒时，即使 STOPPED 也先尝试沿用原流，按实际位置决定是否补定位。
- 重装、起播与纠正断点共用命令预算。Play 后最多等 2.5 秒确认 PLAYING。Android 直连新装载的播客和有声书从文件第 3 秒及以后起播时，先尝试一次播放前定位，最多等 750 毫秒。拒绝或无响应时改为播放后定位，接受时仍在开播后核对。定位被拒或不符时允许一次重试。操作不改变音量或静音状态。
- 文件目标至少 3 秒时核对位置。音乐及 Bridge 有声书核对一次，要求文件位置超过 2 秒。播客及 Android 直连有声书依次等待 150、300、450、600 毫秒，最多读取四次，位置超过 2 秒且与文件目标相差不超过 2 秒才确认。Android 直连播客若播放前的定位命令已被接受，开播后改为每隔 75 毫秒核对一次，最多四次。位置仍不符时直接进入补定位流程，补定位后恢复常规核对窗口。首次读取就无反馈时沿用该次成功响应。已读到偏差后丢失反馈仍需继续核对。
- Android 直连有声书定位最终失败时尝试停止音箱并撤销代理租约，保留章内断点，报告 `dlna_book_seek_failed`，不标记自然结束。再次播放从保留的章内断点重试。其他路径定位最终失败时上报 `dlna_initial_seek_failed` 或 `dlna_initial_seek_timeout`，保持播放租约，播客断点保护见[播客进度](podcast-progress.md)。
- Android 直连的音乐、播客和有声书在新装载、切换音箱和暂停后继续时共用起播检查。成功发出播放命令且没有定位警告后，读取文件时间，再每隔 750 毫秒核对一次，最多两次。时间前进即结束检查。有声书只装载并立即暂停、缺少时间反馈、距已知结尾不超过 500 毫秒或剩余预算不足时跳过停滞判断。检查在后台进行，播放键显示等待状态。直连预装已暂停的有声书时，等暂停命令完成后再提交队列，避免在预装期间回写进度。
- 确认时间没有前进时，Android 只自动补做一次 Pause 与继续，沿用原断点和同一命令预算。再次确认停滞时尝试停止音箱并撤销代理租约。音乐报告 `dlna_music_start_stalled`，有声书报告 `dlna_book_resume_stalled`，播客报告 `dlna_podcast_resume_stalled`。保留原断点，不标记自然结束，不自动切换内容。
- 只有直连设备报告起播成功才提交新的播客会话。停滞失败不回写播放、进度或完成事件。定位失败但仍在播放的兼容路径继续按定位警告处理。直连有声书定位失败或上述三类内容持续停滞时，播放页弹出可重试的短提示。收起后仍可按播放键重试。已打开的输出面板沿用面板内反馈。

### 自然结束与客户端续播

- 有声书与播客均由客户端管理。当前或相邻下一条为 `book_ch_` 时禁止预载和自动切歌。DLNA 在播放到文件章尾前 500 ms 时停止，AirPlay 2 在解码到章尾时结束。自然结束释放租约并回报当前章节的 `state="stopped"`、`stop_reason="ended"` 和章长位置。客户端按[书架规则](bookshelf.md#有声书章节与音轨)保存章内进度、跳过隐藏章，显式发送下一章或下一册的 `play_queue`。
- Android 系统媒体会话按当前章节 ID 匹配投放队列，用章节名、作者、书名填充标题、艺术家和专辑。匹配的有封面书籍沿用本机播放的书目封面地址和鉴权加载器，切到无封面书目或失去匹配时清空封面。缺少匹配章节时显示本地化的「有声书」，内部 ID 仅用于识别条目。

- 当前条目或队列下一条目为 `podcast_ep_` 前缀的单集（含 `Music -> Podcast` 混排边界）时，DLNA 和 AirPlay 2 都不预载或自动切到后继条目。当前条目自然结束后停在当前 `track_id`，以 `stop_reason="ended"` 通知控制端并释放流租约，由控制端读取最新播客书签后显式下发 `play_queue` 等命令。相邻两条均为音乐（`Music -> Music`）时，沿用原有预载和自动切歌行为。
- 自然结束并停播时，`playback_state_update` 携带 `state="stopped"`、`stop_reason="ended"`，省略 `queue_index`。保留结束位置，已知有效时长时取 `duration_ms`，否则保留实际到达的位置。AirPlay 2 以解码器正常到达音源末尾 EOF 或指定章尾为准；发生不可恢复的解码或 I/O 异常时按 `state="error"` 上报，不补齐完整时长且省略 `stop_reason`。DLNA 识别接近末尾后循环回零，或从播放转为 STOPPED／NO_MEDIA_PRESENT 且最近有效位置已到已知时长的最后 4 秒；观测到明显回拖时重置结尾水位，不沿用历史最大位置误判自然结束。中途停止、无法确认结束或手动 Stop 时省略 `stop_reason`。
- Hub 在 REST 快照和 `cast.state` 中仅为 `stopped` 转发 `stop_reason="ended"`，字段缺失、为空、未知或状态不匹配时返回 `null`。控制端仅对匹配当前单集会话的自然结束提交 `ended`，按[单集进度契约](podcast-progress.md)取得本次完成确认后才可移除待播、读取下一集书签并显式发令。失权、未确认或旧节点缺少结束原因时不得推定完成。

## 账号事件流

`GET /api/v1/events` 使用登录 Cookie，按账号分发 `cast.devices` 和 `cast.state`。控制端先读取 REST 快照，再消费 SSE。重连后重新获取快照。 `playback_state_update` 在播放、暂停和缓冲时携带可选的零基 `queue_index`，用于区分队列中相同 `track_id` 的不同位置。停止时 Bridge 省略该字段。Hub 在 REST 状态快照和 `cast.state` 事件中转发非负整数，字段缺失或无效时返回 `null`。事件流定期发送 `: ping`，并按心跳周期重新校验原会话的有效期、传输类型和账号状态，即使持续有事件也会复查。当前进程撤销会话后主动唤醒相关订阅复查，失效后结束响应。

Web 同一账号只打开一条事件连接。进入页面先读 REST 快照，收到下列提示后只刷新对应资源。服务端按提交后的可见范围分发，提示中没有曲目 ID、设备标识、任务正文或凭据。

| 事件 | 数据 | 接收范围与刷新内容 |
| --- | --- | --- |
| `job.updated` | `{"kind":"music"}` | 有权管理该音乐库的账号刷新曲库概览、导入整理和任务记录。 |
| `job.updated` | `{"kind":"agent"}` | 仍有编辑权限的任务所属账号刷新检查列表、详情和结果。 |
| `podcast_download.updated` | `{}` | 所有者和相关播客库管理员刷新管理队列与计数。 |
| `notification.created` | `{}` | 仅实际变化的收件人按游标补读，包括通知新增、处理和已读。 |
| `handoff.updated` | `{"kind":"music","version":1}` | 同一账号的 Web 与 Android 客户端核对[接续快照](mobile-completion.md#接续状态通知)。媒体类型还可为 `podcast` 和 `audiobook`。 |

Web 在连接正常时停用对应轮询，断线后按原有可见性与活动状态恢复定时查询。重连或回前台后补读当前快照。订阅积压超限时服务端关闭该流，客户端重连后重新同步。事件不回放，不直接执行播放或写入。个人下载列表还受保存和播放缓存影响，保留原刷新方式。助手单次运行和 MCP Streamable HTTP 使用各自的通道。

## 播放与部署

DLNA 音箱从 Bridge 的临时会话 URL 拉流，地址不携带服务器令牌。同一曲目由当前播放与预载会话共享，缓存保留至最后一个会话释放。连续三次成功发现均未找到音箱时，Bridge 释放该音箱的当前与预载会话。曲目超出可用缓存、上游未提供长度或缓存下载超过启动阶段的缓存预算时，Bridge 使用已授权的上游连接流式处理 `GET`、`HEAD` 和单段 `Range`。自动切歌在暂存后复核当前会话，手动停止或替换可使旧的暂存结果失效。播放、暂停、恢复、定位或停止成功后，Bridge 丢弃这些操作之前开始的轮询结果。

AirPlay 2 播放和定位共用持有缓存租约的可重开音源。停止、自然结束或连续三次成功发现均未找到音箱时，Bridge 释放旧音源，包括暂停中的会话。切换曲目或启动新队列时先释放该音箱的旧租约，再下载新曲目。缓存容量包含已保留的下载空间，容量不足时 AirPlay 2 返回投放失败。

AirPlay 2 音频包保持独立的 RTP 序号与加密包计数。一个流密钥下的加密 nonce 随包计数增长，包括 16 位 RTP 序号回绕时。

OpenWrt 服务启动时从 `/etc/wildstring-cast/config.toml` 读取配置，使用 `br-lan` 和 `/tmp/wildstring-cast-cache`。配对命令与安装说明见 [OpenWrt README](../cast-bridge/openwrt/README.md)。打包、分发与真机验收见 [投放桥 Phase 5](../docs/plans/cast-bridge.md)。
