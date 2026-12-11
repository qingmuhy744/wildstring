状态：已确认

# WildString 轻量边缘投放核（cast-bridge）方案

## 目标

为 WildString 提供一个常驻局域网边缘节点的轻量远程投放守护进程（`wildstring-cast`），解耦自托管服务端、控制端（Web / Android）与局域网智能音箱之间的音频拉流和协议桥接：

1. **脱离浏览器保持连接**：由局域网边缘核接管音箱发现、鉴权拉流、本地缓存与播放推进，避免合盖或切走 PWA 后断流，同时无需把 WildString 公网地址或私有鉴权令牌直接暴露给音箱。
2. **双协议覆盖**：原生支持 **DLNA（UPnP AVTransport / RenderingControl）** 与 **AirPlay 2**，统一抽象为服务端可调度的投放设备列表。
3. **极端轻量与纯 Rust 双形态分发**：采用纯 Rust 实现（无 OpenSSL 与 C FFI 依赖），同时提供：
   - **静态 musl 二进制**：直接运行于 OpenWrt 等内存和存储受限的路由器/Linux 节点（目标二进制体积约 4–8 MB，常驻 RSS 约 10–25 MB）；
   - **多架构 Docker 镜像**：`ghcr.io/qingmuhy744/wildstring-cast`（`linux/amd64` / `linux/arm64`），配合独立 compose 示例在 NAS、软路由或桌面容器环境中零依赖启动。
4. **职责分离的双通道架构（Receiver 用原生 WebSocket，控制端用 REST + 统一单向 SSE）**：
   - **被控边缘核 ↔ 服务端**：由位于 NAT 后的 `wildstring-cast` 主动发起原生 RFC 6455 WebSocket 出站长连接（`/api/cast/ws`），专为需要服务端反向发令与秒级在线感知的可控播放接收端设计（未来若桌面或移动客户端加入被控接收模式也可复用同一协议）。
   - **控制端（Web / Android）↔ 服务端**：离散操控继续走 REST `POST`，状态推送引入单一可扩展的账号级单向 SSE 事件流（`/api/v1/events`，按 `event:` 区分事件类型）——先承载 `cast.devices` 与 `cast.state`，并为后续逐步收口前端分散的定时轮询预留统一通道，不把 WebSocket 或 Socket.IO 强加给控制端。

## 已实现的接口

- 后端 Cast Hub 提供个人节点配对、控制 REST、节点 WebSocket 和账号 SSE。Rust workspace 实现连接协议、DLNA 拉流与控制、AirPlay 2 发现与音频发送。
- Web 和 Android 接入播放输出选择、个人 Bridge 节点及账号事件。Android 另有局域网 DLNA 直连。
- 边缘 CLI 提供配对与运行入口，仓库随附 OpenWrt `procd` 脚本和安装说明。协议和连接规则见 [投放桥契约](../../contracts/cast-bridge.md)。

## Phase 5 待完成

- 为 OpenWrt 构建并安装验证静态二进制，接入 Release 打包、发布及校验文件。
- 增加 Docker 构建与分发入口，在 amd64、arm64 验证镜像启动、局域网发现及缓存挂载。
- 使用修复后的构建在 OpenWrt ARM64 与漫步者 S260 上复测 AirPlay 2 和 DLNA，记录连续切歌、长曲目、重连、Seek、音量、内存及缓存落盘。
- 逐步将其他页面的轮询收敛到账号事件流，保留重连时的 REST 快照。

## 不碰的边界

1. **只管远程投放，不替代本地播放**：Web、Android 本机播放与离线缓存链路保持不变；`wildstring-cast` 仅作为可选扩展组件存在，未部署时不影响现有任何端的核心播放与管理功能。
2. **不把局域网广播协议塞进 Python 后端**：后端进程经常运行于容器桥接网络或公网反向代理之后，不直接承担 SSDP / mDNS 局域网组播发现与 RAOP / HAP 音频发包。
3. **不把 OpenSSL 动态库或 FFmpeg 运行时作为边缘前置条件**：边缘端 TLS 统一使用 `rustls`，音频本地解码统一使用纯 Rust 的 `symphonia`，服务端按需复用的实时转码也仅走现有 HTTP 流接口。
4. **不在路由器持久化闪存写入大缓存**：缓存严格限制在内存或 `/tmp` 临时文件系统并设置硬上限，绝不持续写入 OpenWrt `/overlay` 闪存。
5. **不引入 Socket.IO，不在服务端存明文节点令牌**：WebSocket 长连接仅用于 NAT 后的可控接收端，控制与状态通道不引入 Socket.IO 运行时栈；服务端数据库仅保存边缘节点令牌的 SHA-256 摘要，并支持单节点吊销与轮换。
6. **不迁移既有 AI 助手运行流与 MCP 协议通道**：既有 AI 助手单次运行事件流（`backend/src/wildstring/agent_stream.py`、`backend/src/wildstring/agent_routes.py`）保持独立 SSE 与序号回放机制，MCP 服务端（`backend/src/wildstring/mcp_http.py`）继续遵守 Streamable HTTP 规范，均不迁往 WebSocket，也不强行并入账号级通知流。

## 方案

### 1. 仓库目录与 Crate 划分

在主仓库根目录下新增子目录 `cast-bridge/` 作为独立 Cargo workspace，并与后端、Web 及部署清单协同：

- `cast-bridge/Cargo.toml`：workspace 清单与共享依赖版本锁定（统一开启 `rustls`，禁用默认 `native-tls` / `openssl`）。
- `cast-bridge/crates/cast-core/`：核心模型、配置加载、本地 HTTP 局域网代理、有界预缓冲缓存（内存 / `/tmp`）、与服务端的 WebSocket 长连接状态机、`command_id` 幂等校验与心跳管理。
- `cast-bridge/crates/cast-dlna/`：SSDP 组播发现、XML 设备描述解析、DIDL-Lite 元数据构造、SOAP `AVTransport:1` / `RenderingControl:1` 控制与曲目推进调度。
- `cast-bridge/crates/cast-airplay2/`：`mdns-sd` 与 `/info` bplist 发现、TXT capabilities 解析、`AirPlaySender` trait 抽象、前置异步解耦的 `symphonia` 解码与重采样流水线、纯 Rust ALAC 编码与 HAP/RTSP + PTP/RTCP 发送器，以及 `AirPlayPlaybackController` 队列与状态机。
- `cast-bridge/crates/wildstring-cast/`：CLI 入口（`run`、`pair`、`discover`、`doctor`、`version`）、多接口绑定校验、优雅退出信号处理，以及 OpenWrt `procd` 初始化脚本。
- `backend/`：新增 Cast Node 认证与生命周期管理、`/api/cast/ws` 边缘节点 WebSocket Hub、控制端投放 REST 接口，以及可扩展的账号级单向 SSE 事件代理（`/api/v1/events`）；`pyproject.toml` 补齐标准 `websockets` 依赖（不再依赖仅靠 ASGI 握手的隐式能力）。
- `frontend/web/` & `frontend/android/`：Web 端接入共享 `/api/v1/events` SSE 订阅器与统一「播放输出」选择器（无在线节点时底部控制栏静默隐藏，设置页保留配对入口）；Android 端除复用同一套个人账号 Bridge 列表与 SSE 控制通道外，在独立伴随分支上补充零新增 Gradle 依赖的纯 Kotlin 本地 DLNA 直连兜底，并在同局域网同时发现时按 UPnP `UDN` 自动去重优先走 Bridge。
- Phase 5 提供 `deploy/compose.cast.yaml` 部署示例，使用 `network_mode: host` 支持 SSDP / mDNS 组播，缓存挂载使用有界 `tmpfs`。

### 2. 系统架构与数据流

```mermaid
flowchart TB
  Remote["Web / Android 控制端"] -->|REST POST 控制 / 账号级单向 SSE| Server["WildString Server (FastAPI + websockets Hub)"]
  Edge["wildstring-cast 边缘核 (OpenWrt / Docker)"] -->|出站 WSS /api/cast/ws (Bearer Token)| Server
  Edge -->|HTTP Range / AAC 流拉取| Server
  Server -->|可选复用服务端实时转码| Transcode["现有播放与转码链路"]
  Edge --> Cache["有界预缓冲 (内存 / /tmp, 默认 64 MB)"]
  Cache -->|本地局域网 HTTP 代理 (无服务端鉴权头)| Dlna["DLNA 音箱 (SSDP + SOAP AVTransport)"]
  Cache -->|异步 symphonia 解码重采样 + 纯 Rust ALAC/AirPlay2| Ap2["AirPlay 2 音箱 (mDNS + HAP / RTSP / PTP)"]
```

1. **控制面（被控节点原生 WebSocket + 控制端 REST & 统一单向 SSE）**：
   - **被控节点通道（`/api/cast/ws`）**：`wildstring-cast` 启动后主动向配置的服务器地址发起 `wss://<server>/api/cast/ws` 连接，携带 `Authorization: Bearer <cast_node_token>`，由 `tokio-tungstenite` + `rustls` 维护单条长连接。
     - **边缘 → 服务端**：每次握手后发送节点能力与完整设备快照，后续上报设备变化、实时播放进度/状态（`playing` / `paused` / `buffering` / `stopped` / `error`）与音量。
     - **服务端 → 边缘**：下发带单调递增 `command_id` 的投放指令（`play_queue`、`seek`、`pause`、`resume`、`next`、`previous`、`set_volume`、`stop`、`refresh_devices`），边缘端缓存近期命令的原始成功或失败回执并在重复时重放，并通过协议级 Ping/Pong 配合应用层心跳快速探测半开连接、以指数退避重连。
   - **控制端通道（REST `POST` + 统一账号级单向 SSE `/api/v1/events`）**：
     - Web / Android 控制端通过 REST `POST` 下发离散播放控制指令，借助既有会话校验、CSRF/权限模型与标准 HTTP 状态码保证命令语义清晰，不要求浏览器直接连接局域网音箱。
     - 控制端维护账号级单向 SSE（`GET /api/v1/events`），使用 `Cache-Control: private, no-store`、`X-Accel-Buffering: no` 与 `: ping` 周期心跳，按登录账号隔离事件分发。
     - 采用**「初始 REST 快照 + SSE 增量事件 + 断线重连重新拉取快照」**模型，不在内存维护重型全量事件回放队列；按 `event:` 名称路由：
       - **首批投放事件**：`cast.devices`（音箱发现/上下线）、`cast.state`（投放播放进度、状态与音量）。
       - **预留统一收口命名空间**：`job.updated`、`podcast_download.updated`、`notification.created`、`handoff.updated`，用于后续逐步替代分散在 `management.tsx`（2s 任务轮询）、`agent-workbench.tsx`（2s/5s AI 任务轮询）、`podcasts.tsx` / `podcast-downloads.tsx`（2s/3s/10s 播客下载队列）、`notifications.tsx`（通知轮询）与 `playback-sync.tsx`（15s 播放接力提示）上的独立定时器。
   - **节点个人归属（`owner_user_id`）**：Cast Node Token 由**各登录用户个人**在设置页生成、命名、轮换或吊销，节点数据库记录显式关联 `owner_user_id`。节点上线后自动在所属局域网发现 SSDP / mDNS 设备，但仅能拉取 `owner_user_id` 有权限访问的曲目元数据与音频流，其 `cast.devices` / `cast.state` 事件也严格只推送给该账号本人登录的 Web 与 Android 会话，确保多用户实例下的设备隔离。
2. **数据面（局域网隔离拉流与缓存）**：
   - 播放指令中服务端仅下发真实 `track_id` 与必要元数据，不把用户主会话 Cookie 或长期凭证发给音箱；`wildstring-cast` 复用自身节点令牌向 WildString 拉取音频流（直出原始文件或按设备能力参数请求服务端转码，具体策略复用 [AAC 实时转码与缓存设计](../architecture/playback-transcoding.md)）。
   - 预缓冲默认上限为 64 MiB，可在内存或 `/tmp/wildstring-cast-cache` 中保存。DLNA 当前播放及预载会话共享缓存，最后一个会话释放后回收。曲目超过可用容量或长度未知时，使用上游授权的 HTTP Range 拉流。

### 3. DLNA 与 AirPlay 2 协议关键设计

1. **DLNA 模块（`cast-dlna`）**：
   - 支持 `--interface <lan_iface>` 显式绑定局域网接口发送 `M-SEARCH` 与监听组播 `NOTIFY`，避免误发向 WAN 口或虚拟网桥；仅筛选并标准化 `urn:schemas-upnp-org:device:MediaRenderer:1` 设备。
   - 为每台 DLNA 音箱构造指向 `wildstring-cast` 本地临时局域网 HTTP 代理端口的唯一随机路径（如 `http://<lan_ip>:<port>/stream/<session_token>`），仅允许对应会话拉流且不包含任何 WildString 服务端凭据或公网域名。
   - 构造规范的 `DIDL-Lite` 元数据（标题、艺人、专辑、时长与 MIME/DLNA profile），优先探测并利用 `SetNextAVTransportURI` 实现无缝切歌；对不支持预载下一首的音箱，由本地状态轮询 / `STOPPED` 事件触发精确推进。
2. **AirPlay 2 模块（`cast-airplay2`）**：
   - 通过纯 Rust `mdns-sd` 持续监听 `_airplay._tcp.local.`（并交叉核对 `_raop._tcp.local.`），解析 TXT 记录中的 `features` 位掩码、设备型号、`pk` 与鉴权要求，过滤不兼容或需密码锁定的异常状态并向控制端给出明确错误原因。
   - 通过 `AirPlaySender` trait 隔离发送引擎，采用 `symphonia` 将音频实时解码并重采样至目标 PCM（与发送节拍线程解耦，避免 48/96 kHz 重采样阻塞 OpenWrt ARM64 发包），可选用纯 Rust + ALAC 发送路径（结合实机验证的 PTP/RTCP 修正，详见 [真机协议与格式互通调研](../research/cast-bridge-device-interop.md)）或 `cliraop` 实现；后续也可在不改 `cast-core` 的前提下直接替换 `AirPlaySender` 实现。

### 4. 安全、配对与 OpenWrt / Docker 交付形态

1. **节点授权与配对（按个人账号隔离）**：
   - 登录用户在 Web 或 Android 设置页中生成可命名、可吊销的个人 Cast Node Token（携带可见前缀便于识别，服务端仅持久化 `SHA-256` 哈希、`owner_user_id`、节点名称、权限范围与最后心跳时间；仅限调用 `owner_user_id` 权限内的投放只读元信息与受控音频流接口）。
   - `wildstring-cast pair --config /etc/wildstring-cast/config.toml` 写入 `0600` 配置供 init 脚本读取。
2. **静态二进制与 OpenWrt 运行时**：
   - 通过 `cargo-zigbuild` 交叉编译静态链接 `musl` 产物：`aarch64-unknown-linux-musl`、`x86_64-unknown-linux-musl`、`armv7-unknown-linux-musleabihf`，随 GitHub Release 发布并附带 SHA-256 校验文件。
   - 仓库随附标准 OpenWrt `procd` 服务脚本（`/etc/init.d/wildstring-cast`）与最小配置模板，强制 `--cache-dir /tmp/wildstring-cast-cache`、`--max-cache-mb 64` 与崩溃自动拉起，不触碰路由器持久化闪存。
3. **多架构 Docker 分发**：
   - 构建最小化多架构容器镜像（`linux/amd64`、`linux/arm64`），推荐基于 `scratch` 或轻量运行基座打包静态二进制与 CA 根证书；提供 `deploy/compose.cast.yaml`，显式注明必须使用 `network_mode: host` 才能正常接收局域网 SSDP 与 mDNS 组播。

### 5. 分阶段推进路线

| 阶段 | 核心内容 | 完成标志 |
| --- | --- | --- |
| Phase 0（真机协议摸底） | 先基于 `cast-bridge/` 的轻量探针在目标 OpenWrt ARM64 路由器上对 **漫步者 S260（Edifier S260）** 及局域网现有音箱做实测抓包/探测，验证 DLNA `MediaRenderer` SOAP 支持细节与 AirPlay 2 `_airplay._tcp` TXT / `/info` / 瞬态配对与 PTP/RTCP 参数 | 已完成 S260（AirPlay 2）与小爱音箱-7972（DLNA）真机互通探测与格式矩阵，详见 [真机协议与格式互通调研](../research/cast-bridge-device-interop.md) |
| Phase 1（`cast-core` + `cast-dlna`） | 完成 Cargo workspace、配置与 `rustls` 客户端、有界缓存、本地 HTTP 局域网代理与完整 DLNA 发现/控制/切歌闭环，适配小爱等渲染器的 `Pause->STOPPED`、循环回绕与 `SetNextAVTransportURI` 退避，并先用 CLI 在局域网音箱跑通播放与控制 | `cast-dlna` 单元测试通过；OpenWrt ARM64 真机连续播放无 OOM、切歌与音量控制正常 |
| Phase 2（`cast-airplay2`） | 接入 `mdns-sd` 发现、前置异步 `symphonia` 解码/重采样流水线与 `AirPlaySender` 封装（默认推荐纯 Rust ALAC + 实机验证的 PTP/RTCP 修正，详见 [真机协议与格式互通调研](../research/cast-bridge-device-interop.md)），跑通漫步者 S260 AirPlay 2 投放、时钟同步与音量控制 | AirPlay 2 发现、瞬态配对、44.1/48/96 kHz 无抖动连续播放与音量/暂停恢复在 S260 上验证通过 |
| Phase 3（服务端 Cast Hub 与账号级 SSE 代理） | 补齐结构化数据库表（按 additive migration 增量扩展，表结构与版本号以后端代码常量为准）、`websockets` 依赖、`/api/cast/ws` 双向通道、节点配对与吊销 API、控制端 REST 指令接口，以及可扩展的账号级单向 SSE 事件代理（`/api/v1/events`，首发发布 `cast.devices` 与 `cast.state`，带账号隔离与 `: ping` 心跳），并沉淀接口契约文档 | 后端单测（含 WebSocket 重连/幂等与 `/api/v1/events` 账号隔离/心跳清理测试）及 `make check` 全绿 |
| Phase 4（Web + Android 统一播放输出 UI 与本地 DLNA 伴随实现） | 接入共享 `/api/v1/events` SSE 与统一「播放输出」选择器：Web 展示「此浏览器」与「我的投放节点」（无在线节点时入口静默收起，设置页可配对节点）；Android 展示「此设备」、「我的投放节点」与纯 Kotlin 本地 DLNA「附近设备」，同局域网重名设备按 UPnP `UDN` 自动去重并优先走 Bridge；面板内含独立远程音量控制及 `搜索中`/`未发现设备`/`未连 Wi-Fi`/`节点离线`/`断连重试` 冷静边界态（Web 与 Android UI/直连 DLNA 在独立伴随分支落地） | Web Playwright（含浅深主题）与 Android 模拟器/真机输出切换、本地 DLNA 投小爱、Bridge 优先去重及全边界状态验收通过 |
| Phase 5（轮询收口、CI/Release 与文档收口） | 逐步把前端分散的状态定时器（曲库任务、AI 工作台任务、播客下载队列、通知收件箱及可选的播放接力提示加速）收敛到 `/api/v1/events`（保留重连 REST 快照兜底）；接入 CI 交叉编译 `musl` 与多架构 Docker 构建发布流程，并同步更新 [产品范围](../product/scope.md) 与 [开发与本地部署](../development.md) 入口文档 | `make ci` 全量通过；二进制与容器产物可复现构建与启动，且各受控页面断线重连状态一致 |

## 验收（按 AGENTS.md §3 定级）

投放桥按 [AGENTS.md](../../AGENTS.md) §3 的 L3 分层验收。

1. **L0 / CI 静态检查与自动化单测**：
   - `make check` 全绿（含 `scripts/check_docs.py`、Python `Ruff` + `Bandit`、`frontend/web` 类型检查与构建检查）。
   - Rust 侧补充 `cargo test --workspace`、`cargo clippy --workspace --all-targets -- -D warnings`、`cargo fmt --check`。
   - 服务端补充 Cast Node token SHA-256 存储、权限边界（节点令牌不可访问管理员/用户隐私接口）、WebSocket `command_id` 幂等、断线状态回落测试，以及 `/api/v1/events` 账号级隔离、心跳保活/断开清理、REST 快照 + SSE 重连一致性测试。
2. **Web UI 视觉与端到端验收（Phase 4 起）**：
   - 跑通 `make test-affected` 与桌面浅/深主题截图验收（加上触及播放器底部控制栏时的 390px 窄屏抽检），覆盖无边缘节点、节点在线无音箱、音箱播放中、音箱离线报错等全部边界状态。
3. **OpenWrt ARM64 真机与容器验收（Phase 0 / 1 / 2 / 5）**：
   - 在 ARM64 OpenWrt 实机上运行静态 `musl` 二进制投放至 **漫步者 S260（Edifier S260）**，分别验证 DLNA 与 AirPlay 2 两条链路：发现耗时、起播延迟、连续切歌（3 首以上）、Seek 拖拽、音量调节、合盖/断开 Web 控制端后独立续播、断网重连及 `/overlay` 零写入与 RSS 内存占用记录。
   - 在 `linux/amd64` 与 `linux/arm64` 主机上验证 `deploy/compose.cast.yaml` 容器镜像启动与局域网组播发现。

## 风险与回滚

- 修改产品规则前，先用 `git grep` 查找断言旧规则的所有测试（含 JVM、设备与其他受影响客户端），列出需要更新的断言及回归入口，再修改实现。
- **风险与缓解**：
  1. **AirPlay 2 音箱固件差异与配对模式分化**：部分音箱可能要求 Pin 码或私有加密特性导致瞬态配对失败。缓解：Phase 0 先实测 **漫步者 S260（Edifier S260）** 暴露的 `_airplay._tcp` TXT `features` 与 `flags`，`AirPlaySender` trait 先稳妥覆盖无密码/瞬态配对并清晰上报不支持的认证提示；同期已有 DLNA 作为零配对兜底通道。
  2. **交叉编译 C 依赖（`cliraop`）与静态 `musl` 符号兼容**：`cliraop` 若携带额外音频/加密 C 依赖容易在 `aarch64-musl` 下编译失败或拉入 GPL/OpenSSL。缓解：使用 `cargo-zigbuild` 统一工具链并在 `cast-airplay2/build.rs` 严控编译参数与依赖裁剪；仅保留经过验证的最小 C 发送核心，且在 Phase 0 即打通 ARM64 musl 交叉构建验证。
  3. **局域网多网卡与容器网络误配置**：路由器同时存在 `wan`、`br-lan`、WireGuard/Tailscale 等虚拟网卡，或 Docker 未开 `network_mode: host` 会导致发现不到任何音箱。缓解：提供明确的 `--interface` 绑定与 `wildstring-cast doctor` 自检命令，直接诊断组播路由与端口监听问题并给出平静清晰的修复指引。
  4. **OpenWrt 闪存误写入**：若缓存路径配置不当会损耗路由器闪存寿命。缓解：默认缓存目录强制使用内存或 `/tmp` 且要求显式参数才能改写磁盘路径，同时限制最大缓存体积。
- **回滚策略**：
  - 边缘核作为独立子目录 `cast-bridge/` 与独立容器/二进制运行，未开启时不挂载任何路由或前端强制依赖；服务端可通过特性开关或直接吊销所有 Cast Node Token 即刻停用全部投放通道，数据结构仅做向后兼容的增量建表，回滚无需改动既有曲库或播放核心表结构。
