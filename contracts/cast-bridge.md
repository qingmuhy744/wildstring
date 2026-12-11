# 投放桥 API 与协议

## 连接与配对

控制端凭登录会话管理个人节点（`GET/POST /api/v1/cast/nodes`、`DELETE /api/v1/cast/nodes/{node_id}`）。创建时一次性返回配对令牌，服务器仅存哈希。节点连接 `/api/cast/ws` 时通过 `Authorization: Bearer <cast_node_token>` 认证，令牌只能访问节点所有者有权投放的资源。

与 HTTP 共用 Host 白名单及受信代理配置。白名单按实际 `Host` 检查，`X-Forwarded-Host` 不参与。设置 `https_only` 时有效 WebSocket scheme 必须为 `wss`，包括由可信代理的 `X-Forwarded-Proto` 解析出的 TLS 连接。策略拒绝在认证和接受握手前发送 ASGI `websocket.close`（`1008`）。

## 设备与控制

- 每次连接成功后，Bridge 发送 `node_hello` 和完整的 `device_snapshot`，包括无设备的空快照。后续发现变化再发完整快照。节点断开时该连接的设备和状态从在线快照移除。待发送的 `playback_state_update` 按设备合并为最新状态，上限 256 台，满额时替换最早更新的设备状态。发现快照移除设备时，Bridge 清理其待发状态，Hub 忽略当前连接快照之外的设备状态。状态积压期间设备发现和轮询继续执行，`command_ack` 直接发送。
- Hub 的 `command_id` 从每次启动的新随机起点递增，保持在 JSON 安全整数范围内。Bridge 对近期处理过的 ID 重放原始 `command_ack` 的 `ok` 与 `error`，重复命令不再次执行。
- 控制端读取 `GET /api/v1/cast/devices`，通过 `POST /api/v1/cast/commands` 控制播放。请求成功返回 `{ok, command_id}`。节点返回失败时，HTTP 返回 502 与节点的失败原因。Hub 从发送阶段起等待 ACK，10 秒超时返回 504 `cast_command_timeout`。Bridge 按音箱顺序执行命令，不同音箱并行。9 秒预算从 Bridge 收到命令时起算，排队耗尽预算时直接返回失败 ACK `cast_command_timeout`。
- AirPlay 2 命令在同一预算内完成，含音频下载与 RTSP/PTP 握手，超时返回 `airplay_command_timeout`。收到 Stop 时，Bridge 取消该音箱当前及先前排队的启动和定位重建，取消的命令返回 `airplay_start_cancelled`。
- 中途取消或传输失败的 AirPlay RTSP 交换会关闭该连接。重新播放或定位时重新建立 RTSP 会话。
- 配对后的 `OPTIONS *`、`RECORD`、初始 `FLUSH` 或初始音量设置遇到传输或解析错误时，启动返回失败，Bridge 不安装播放会话或发布 `playing`。`RECORD` 等待超过 2 秒返回 `RTSP protocol error: RECORD timed out`。收到完整的非 200 响应时允许继续启动。
- DLNA 启动超时返回 `dlna_start_timeout`，其他命令超时返回 `dlna_command_timeout`。渲染器确认 Play 时，Bridge 提交当前播放会话和流租约。初始 Seek 使用命令的剩余预算。Seek 超时或失败时，播放与流租约继续有效，Bridge 发出 `playing` 状态并返回失败 ACK `dlna_initial_seek_timeout` 或 `dlna_initial_seek_failed`，状态的 `error` 使用同一值。后继曲目由 Bridge 异步预载。
- DLNA 初始 Seek 成功时，Bridge 丢弃定位前采集、尚未提交的轮询结果。Bridge 按状态快照的生成顺序合并每台设备的待发报告，迟到的旧快照不会覆盖已发布的新状态。

## 账号事件流

`GET /api/v1/events` 使用登录 Cookie，按账号分发 `cast.devices` 和 `cast.state`。控制端先读取 REST 快照，再消费 SSE。重连后重新获取快照。 `playback_state_update` 在播放、暂停和缓冲时携带可选的零基 `queue_index`，用于区分队列中相同 `track_id` 的不同位置。停止时 Bridge 省略该字段。Hub 在 REST 状态快照和 `cast.state` 事件中转发非负整数，字段缺失或无效时返回 `null`。事件流定期发送 `: ping`，并按心跳周期重新校验原会话的有效期、传输类型和账号状态，即使持续有事件也会复查。当前进程撤销会话后主动唤醒相关订阅复查，失效后结束响应。

## 播放与部署

DLNA 音箱从 Bridge 的临时会话 URL 拉流，地址不携带服务器令牌。同一曲目由当前播放与预载会话共享，缓存保留至最后一个会话释放。连续三次成功发现均未找到音箱时，Bridge 释放该音箱的当前与预载会话。曲目超出可用缓存、上游未提供长度或缓存下载超过启动阶段的缓存预算时，Bridge 使用已授权的上游连接流式处理 `GET`、`HEAD` 和单段 `Range`。自动切歌在暂存后复核当前会话，手动停止或替换可使旧的暂存结果失效。播放、暂停、恢复、定位或停止成功后，Bridge 丢弃这些操作之前开始的轮询结果。

AirPlay 2 播放和定位共用持有缓存租约的可重开音源。停止、自然结束或连续三次成功发现均未找到音箱时，Bridge 释放旧音源，包括暂停中的会话。切换曲目或启动新队列时先释放该音箱的旧租约，再下载新曲目。缓存容量包含已保留的下载空间，容量不足时 AirPlay 2 返回投放失败。

AirPlay 2 音频包保持独立的 RTP 序号与加密包计数。一个流密钥下的加密 nonce 随包计数增长，包括 16 位 RTP 序号回绕时。

OpenWrt 服务启动时从 `/etc/wildstring-cast/config.toml` 读取配置，使用 `br-lan` 和 `/tmp/wildstring-cast-cache`。配对命令与安装说明见 [OpenWrt README](../cast-bridge/openwrt/README.md)。打包、分发与真机验收见 [投放桥 Phase 5](../docs/plans/cast-bridge.md)。
