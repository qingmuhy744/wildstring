# 开发与本地部署

所有命令从仓库根目录执行。可用命令及参数以 `make help` 和 `Makefile` 为准；接口行为以 `contracts/` 为准，验收分工见 `AGENTS.md` §3。

## 本地启动

### Go 与 PostgreSQL

本地、CI 和部署统一使用 `pgvector/pgvector:pg16`。旧实例升级前备份数据库，保留原有 PG16 数据卷，检查运行用户对数据目录的权限，再切换数据库镜像并启动服务。自管 PostgreSQL 须预装 pgvector，初始化角色须可在 public 中创建 `vector` 与 `pg_trgm` 扩展。缺少扩展时启动失败。算力节点离线只影响语义召回，关键词搜索仍可用。详见[书籍检索与文本向量](architecture/book-search.md)。

新装请先按[快速开始](../README.md#快速开始)准备 `.env.go`，文件权限设为 `600`。若从 Python 迁移，先读[导入步骤](../backend-go/README.md#从-python-sqlite-迁移)，移除 `WILDSTRING_ADMIN_PASSWORD`，只启动 PostgreSQL，导入前保持 API 关闭。

在私有 Compose 覆盖文件 `.env.go.mounts.yaml` 中将下例的 `/srv/music` 换成宿主机的音乐源目录。只读挂载与托管媒体卷分开，容器用户应有读取源文件的权限。

```yaml
services:
  api:
    volumes:
      - /srv/music:/import:ro
```

新装时在仓库根目录执行以下命令。以后更新、停止和重启时保留同一组 Compose 文件。停止时将 `up` 及其后的参数换成 `down`，保留两个持久卷。

```sh
docker compose --env-file .env.go -f deploy/compose.go.yaml -f .env.go.mounts.yaml up -d --wait
curl --fail http://127.0.0.1:18791/health/ready
```

以 `admin` 登录，在「管理中心 → 媒体库 → 音乐库与导入」创建曲库并将 `/import` 添加为只读来源。数据库和媒体需配套备份和恢复，具体步骤见 [备份与回退](../backend-go/README.md#备份与回退)。

从源码运行请准备 [go.mod](../backend-go/go.mod) 指定的 Go 版本和独立 PostgreSQL，按[源码启动说明](../backend-go/README.md#从源码启动)构建。Go 依赖校验记录在 [go.sum](../backend-go/go.sum)。

### 从源码启动

按照 [Go 启动说明](../backend-go/README.md#从源码启动)准备数据库连接、首次管理员密码与媒体目录。`make setup` 安装锁定依赖和 Git 钩子。`make dev` 启动 Go 服务，另开终端执行 `make dev-web` 可启用前端热更新。服务使用 18791，前端开发服务器使用 18781。设置 `WILDSTRING_PORT` 可指定前端代理目标，例如 `WILDSTRING_PORT=18785 make dev-web` 连接本地测试服务。

Paseo 新工作树执行 `make env sync`，下载锁定的 Python、Go 和 Web 依赖。uv 和 pre-commit 默认共享 `${XDG_CACHE_HOME:-$HOME/.cache}/wildstring/` 下的缓存，可分别覆盖 `UV_CACHE_DIR` 和 `PRE_COMMIT_HOME`。`dev-api`、`dev-web` 和 `local-test` 使用各自分配的监听端口。`ui-kit` 直达开发画廊。

### HTTP 响应与缓存

Web 构建产物 `/assets/` 使用带指纹的文件名，一年内可复用。入口文档、Service Worker 和应用清单每次重验。代理应保留 `Vary: Accept-Encoding` 和封面的私有缓存策略。支持 gzip 的客户端可收到压缩的文本和 JSON，未满 1 KiB 的小响应、媒体、范围请求和事件流不压缩。

## Tauri 2 桌面端

[桌面工作区](../desktop/tauri/Cargo.toml)包含无图形依赖的本机服务和 Tauri 外壳。首次打开先测试并添加 WildString 地址。局域网可用 HTTP，公网使用 HTTPS。登录页、连接页和「个人设置 → 关于撒野」可打开「服务器与缓存」。关闭窗口后托盘继续工作，选「退出」才停服。托盘与系统媒体键使用同一播放器状态。

- WebView 使用随机回环端口和一次性启动地址。仅本机壳加载[桌面桥接](../frontend/web/src/desktop-bridge.tsx)，服务端仍使用[原登录接口](../contracts/playback-auth-api.md)。请勿分享启动地址或应用数据目录。
- 每个服务器在应用本地数据目录下独立保存 Cookie 和音频。Unix 上 Cookie 文件权限为 `0600`。切换时清理 Web 视图的上一个服务器状态，保留各自登录和音频。退出账号或检测到会话失效时清除该服授权缓存，删除服务器会移除其本机数据。
- 「缓存当前音频」保存完整曲目、播客单集或听书文件。每服默认 2048 MiB，按最近使用淘汰，设为 0 清空并停用。可以删除单项或清空。离线重启时在连接页打开缓存列表播放和拖动，关闭该面板会停止面板内的独立播放。断网期间无法得知远端新发生的撤权，已过本机会话有效期的内容不可播放。

在仓库根目录准备 Node 22、Rust 和 Web 产物。核心检查只需要 Rust。

```sh
npm --prefix frontend/web ci
npm --prefix frontend/web run build
cd desktop/tauri
cargo fmt --all --check
cargo clippy --locked -p wildstring-desktop-core --all-targets -- -D warnings
cargo test --locked -p wildstring-desktop-core
cargo run --locked -p wildstring-desktop
```

Ubuntu 24.04 需要 WebKitGTK 4.1、Ayatana AppIndicator、librsvg 的开发包和 GStreamer，打包还需要 dpkg-dev 与 patchelf。Windows 需要 MSVC 和 WebView2。按[独立工作流](../.github/workflows/desktop-tauri.yml)安装依赖，在 `desktop/tauri` 运行以下对应平台的命令。产物在 `target/release/bundle/`。macOS 只检查编译和测试。工作流按桌面目录与桥接文件触发，产物仅供验证。

```sh
# Linux
npx --yes --package=@tauri-apps/cli@2.13.1 tauri build --ci --bundles deb,appimage -- --locked
# Windows
npx --yes --package=@tauri-apps/cli@2.13.1 tauri build --ci --bundles nsis,msi -- --locked
```

## 导入与扫描

容器内的 `/music` 为只读来源。在管理中心创建音乐库，选择可读取的来源并发起导入。也可通过 `make docker-import LIBRARY=<库标识> SOURCE=/music` 导入。书籍来源与音乐来源分别挂载，托管目录和导入目录分开。

### Docker 与 Btrfs

音乐和书籍默认创建独立副本。Linux 上服务先尝试 `FICLONE`，副本拥有独立的文件身份，底层数据块可共享。若文件系统不支持、属性不兼容或来源与目标分属两个文件系统，按普通复制所需空间规划容量。权限不足、空间不足和 I/O 错误仍报告失败。写入副本时可能再分配空间，共享块无法替代异盘备份。

以下示例适合下载区和托管区同在一个 Btrfs 文件系统的部署。在私有 Compose 覆盖文件中增加以下挂载，保留原有数据卷。先建立宿主目录，确保容器用户能读来源并能写托管父目录。

```yaml
services:
  api:
    volumes:
      - /srv/media/downloads:/import:ro
      - /srv/media/managed:/managed
```

建库时选择来源 `/import/music`、托管目录 `/managed/music`，书籍另用 `/import/books`、`/managed/books`。托管目录必须为空或尚不存在，两个目录不能相互包含。已有库请走存储迁移。Btrfs 在 Linux 5.18 起支持同一文件系统跨挂载点克隆，仍需来源和目标的校验与写时复制属性相容。详见 [Btrfs Reflink](https://btrfs.readthedocs.io/en/latest/Reflink.html)。在有已登记文件后，可按库[检测克隆能力](../contracts/storage-and-podcast-resources.md#独立副本的克隆检测)。

只有明确选择硬链接，托管路径与来源才会指向同一个文件。该模式需要相同挂载点、文件系统和子卷，并具备创建链接的权限。单独挂载来源和目标即使设备号相同也可能无法建立硬链接。确实需要时，将共同父目录挂载一次，通过宿主权限限制导入源写入。不要为尝试硬链接而放宽下载区的权限。硬链接失败时检查挂载和文件属主，或改选独立副本。

## 检查与测试

`make check-fast` 对相对 main 的变更及未跟踪文件运行 hooks，并检查 Go 和 UI 令牌。`make check` 运行全仓静态检查，`make test-affected` 选择受影响的 Go、开发工具及浏览器用例。安装 Docker、FFmpeg、fpcalc、Poppler 和 Chromium（`make browser-install`）后运行 `make ci`。集成回归请使用[隔离测试库](../backend-go/README.md#验收入口)。浏览器测试和 Android 设备回归通过 Go 合成服务和独立 PostgreSQL 运行，测试数据在退出时释放。

- `make go-test-pg` 创建一次性 PostgreSQL，给服务端、书籍和 Drive 测试使用。退出时移除容器。`make go-test` 未指定测试库时会提示跳过集成用例。
- `make test-affected-desktop` 根据 Web 反向导入关系与页面入口选择桌面用例。改共享控件或全局样式时一并执行组件和页面视觉检查。
- `make android-pr-ci` 运行 Debug 门禁，`make android-screenshots` 单独比较 JVM 截图。确认基准需要更新后运行 `make android-screenshots-record`。
- `make clean-artifacts` 清理可重建的浏览器检查产物与 Android 报告，保留安装包。
- 服务端使用 `backend-go/go.mod` 与 `go.sum`，Web 使用 `frontend/web/package-lock.json`。
- 脚本使用 Python 3.12。修改依赖后运行 `uv lock --project scripts`，同步 `scripts/uv.lock`。
- `make test-ui` 用独立测试构建验收控件、锚定菜单、焦点和逐帧动效。运行 Web 开发服务器时，可打开 `/__ui-kit` 交互检查。生产包不含画廊。
- `make audit-ui` 通过隔离合成库逐页检查布局，宽窄桌面与日夜主题截图写入 `artifacts/screens-verification/`。几何断言覆盖标记过的同行控件、菜单锚点、越界和落位稳定性。按 [验收分级](../AGENTS.md)复核。
- `make ui-tokens` 检查界面令牌。移除既有违规后运行 `make ui-tokens-tighten` 更新基线。新增违规会阻止更新。
- `make bench-web` 测量播放时钟、队列、长列表和逐字稿。修改共享组件时记录测试环境和基准数据。

### 后端请求耗时

设置 `WILDSTRING_SERVER_TIMING=1` 以在测试实例分析请求与数据库耗时。线上诊断保留脱敏日志。

### 可配置真实数据测试环境

使用手动触发的 `local-env` 工作流，通过单个被 Git 忽略的私有 TOML 配置（默认 `.env.test.toml`）批量写入真实音乐目录、真实有声书／电子书目录、AI 连接、搜索与外部元数据源 Key、代理、数据源插件、播客订阅及多角色测试账号。所有 `source_roots` 仅作为只读导入源，不会被修改或清理；各值均支持 `${VAR}` 与 `${VAR:-default}` 引用环境变量。

```sh
make local-env-init                # 由 .env.test.example.toml 生成 0600 权限的 .env.test.toml
make local-env-apply               # 幂等写入已在运行的服务（默认 http://127.0.0.1:18791）
make local-env-up                  # 按配置拉起独立隔离实例（默认 ./runtime/local-test，端口 18785）
make local-env-verify              # 零额度离线校验（仅检查健康、曲目/书目数与账号配置）
make local-env-verify LIVE=1       # 显式对 AI 连接、联网搜索、元数据源网络与插件执行在线探活
make local-env-reset YES=1         # 仅清空隔离实例的 data_dir 并按配置重新导入
```

常用参数与注意事项：

- **多套配置与指定目标**：支持传入 `CONFIG=path/to/profile.toml` 切换配置。`apply` / `verify` 默认允许本机回环、RFC1918 私网、Tailscale 网段（`100.64.0.0/10` / `fd7a:115c:a1e0::/48`）及可解析为上述内网地址的主机（如 `*.ts.net`）；如确需注入公网地址，需显式附加 `ALLOW_REMOTE=1`（或 `[target].allow_remote = true`）。
- **独立实例与前端联调**：`local-env-up` 支持设置 `HOST=0.0.0.0` 或 Tailscale IP（亦可在 `[instance].host` 配置）供局域网／真机访问；若需 Vite 前端热更新，可另开终端运行 `WILDSTRING_PORT=18785 make dev-web`。支持 `ONCE=1`（同步完成后即退出）与 `VERIFY=1` 串联为真实数据本地冒烟测试。
- **默认不消耗外部 API 额度**：`apply`、`up` 与默认 `verify` 只写入配置并完成本地音乐／书库导入扫描；仅当显式传入 `LIVE=1` 时才会向配置的 AI、搜索或插件发起外网探活请求。
- 如果本地配置了 `[source_plugins]`，请从 [wildstring-plugin](https://github.com/qingmuhy744/wildstring-plugin) 获取与服务端匹配的 ZIP，放入 `plugins_dir` 或指定单独的包路径。应用仓库不再构建插件。

### 更新隔离体验服和 Dev 包

[部署脚本](../scripts/trial_deploy.py) 适用于已运行的独立 Compose 项目，目录内需有 `compose.yaml`、含单行 `WILDSTRING_GO_IMAGE=` 的私有 `.env` 和已运行的 `api`、`postgres` 服务。下载目录应与私有备份隔离。先预演核对版本，再执行更新。

```sh
export WILDSTRING_TRIAL_DIR='<体验项目目录>'
export WILDSTRING_DOWNLOADS_DIR='<APK 下载目录>'
export WILDSTRING_TRIAL_SERVER_URL='https://<体验服务地址>'
export WILDSTRING_TRIAL_DOWNLOADS_URL='https://<下载服务地址>'
make trial-deploy TRIAL_ARGS='--dry-run'
make trial-deploy
```

上述变量也可用 `TRIAL_ARGS` 中的 `--trial-dir`、`--downloads-dir`、`--server-url`、`--downloads-url` 覆盖。两个地址可选，提供时分别检查就绪状态与提交身份、下载响应与字节数。默认构建号取 Git 提交数、已指定服务的当前构建号和下载目录最新包号的最大值加一。单独执行 `--skip-server` 或 `--skip-apk` 时可省略跳过的目录，用 `--build-number <编号>` 补齐同一批次。

默认使用本机调试签名，可用 `--dev-keystore <文件>` 指定。证书须匹配最新 Dev 包，首次部署可用 `--expected-cert-sha256 <指纹>` 固定基线。包名、版本和证书验证通过后，脚本在体验目录创建私有 `backup-trial-<编号>-<时间>`，保存配置、镜像 ID 和数据库转储。只切换 API，启动或服务核验失败时恢复配置和旧镜像，数据库与媒体卷原地保留。下载核验在原子发布后执行，失败时先检查下载服务。

## Android 本地与远程设备调试

### 1. 本机一键模拟器

本地基准 AVD 为 `wildstring-phone`（`1080×1920`，控制台端口 `5566`）与 `wildstring-pad`（`2560×1600`，控制台端口 `5568`），Ubuntu / x86_64 使用 `system-images;android-35;default;x86_64`，Apple Silicon Mac 使用 `system-images;android-35;default;arm64-v8a`，并统一开启 `hw.keyboard=yes`（见 [AGENTS.md](../AGENTS.md)）。

```sh
make android-emu          # 启动/复用手机模拟器、构建安装并拉起 Dev 应用
make android-emu-pad      # 启动/复用平板模拟器、构建安装并拉起 Dev 应用
make android-emu-ci       # 按 CI 同款配置运行仪器化测试（Phone 竖屏、关动画、隔离合成 API）
make android-emu-stop     # 停止本机运行中的所有 Android 模拟器
```

常用参数与环境说明：

- **发版前本地 CI 同款回归（`make android-emu-ci`）**：默认启动/复用 `wildstring-phone`（竖屏 `1080×1920`）、使用 `ANDROID_EMU_CI_GPU=swangle`（与 CI 一致的软渲染，避免无头 `host` EGL 崩溃），通过 `scripts/run_android_instrumented.py --disable-animations` 将 `window/transition/animator_duration_scale` 置为 `0.0`（结束时自动恢复原值），同时拉起 `19882` 隔离合成 API（并在重试前重启以重置数据）。测试结束后默认自动停止本次新拉起的合成 API 与模拟器（传入 `ANDROID_EMU_KEEP=1` 可保留模拟器）。常用定向用法：
  - 定向类与无重试重复跑：`make android-emu-ci ANDROID_TEST_CLASSES="SourceGainWorkspaceTest,PdfToolboxMotionTest" ANDROID_TEST_REPEAT=3 ANDROID_TEST_RETRIES=0`
  - 可选切换硬件渲染：`ANDROID_EMU_CI_GPU=auto make android-emu-ci`
  - 手动复用已连设备并关动画：`make android-instrumented-test ANDROID_TEST_DISABLE_ANIMATIONS=1 ANDROID_TEST_CLASSES=...`

- **渲染模式（`ANDROID_EMU_GPU`，默认 `auto`）**：支持 `auto` / `host` / `swangle`。
  - **Ubuntu（`auto`）**：当本机可访问 NVIDIA 设备及 Vulkan/EGL 清单，且存在本地 `DISPLAY`（或唯一同 UID 的 `Xorg` 会话）并通过 X11 握手探测时，自动使用 `-gpu host` 锁定 NVIDIA 独显，并在失败时单次回退至 `swangle`；不满足条件时直接使用 `swangle`。纯 SSH 若未命中自动拾取（如多会话），可显式传入 `DISPLAY=:1 XAUTHORITY=/run/user/$(id -u)/gdm/Xauthority make android-emu`。
  - **macOS（`auto`）**：Apple Silicon 优先用 `host`（Metal），启动尝试失败并清理后会回退一次 `swangle`。Intel Mac 默认用 `swangle`。可用 `ANDROID_EMU_GPU=swangle` 显式选择软件渲染。
- **开窗与快照**：默认无头后台启动并传 `-no-snapshot`；本机桌面弹窗查看可追加 `ANDROID_EMU_WINDOW=1`。
- **单实例切换与截图对齐**：若目标端口已有同名 AVD 在运行会直接复用（不会更改已运行实例的 GPU 模式）；如需仅重启单台实例切换渲染模式，执行 `adb -s emulator-5566 emu kill`（平板为 `emulator-5568`）。另 `scripts/agent_shot.sh` 会复用第一台在线设备，如需生成对齐 CI 的 `swangle` 截图，请先停掉 `host` 实例或显式以 `ANDROID_EMU_GPU=swangle` 启动。

### 2. 跨机轻量操作（SSH 端口转发 + scrcpy，推荐日常交互）

仅需点击屏幕、查看页面布局与动效（无需断点调试或 UI 树检查）时，不需要打开 Android Studio，直接用 `scrcpy` 弹出独立窗口。

远端无头模拟器的 ADB 设备端口仅监听回环地址：`5567`（`emulator-5566`）与 `5569`（`emulator-5568`）。在控制端 `~/.ssh/config` 将其转发到本机高位端口，**不占用本机默认的 `5037` ADB Server 端口**，与本机 USB 真机或本地模拟器零冲突：

```sshconfig
Host wildstring-adb
    HostName <build-host-ip-or-alias>
    User <user>
    LocalForward 15567 127.0.0.1:5567
    LocalForward 15569 127.0.0.1:5569
    ExitOnForwardFailure yes
    ServerAliveInterval 15
    ServerAliveCountMax 3
```

建立后台隧道后直接用 `scrcpy` 打开对应端口（会自动建立 `adb connect`）：

```sh
ssh -fN wildstring-adb
scrcpy --tcpip=127.0.0.1:15567   # 手机（平板为 127.0.0.1:15569）
```

该方式提供 60fps 独立窗口、键鼠点按滑动、双向剪贴板以及音频转发；用完断开隧道与连接（`adb disconnect 127.0.0.1:15567`）即可，远端无头模拟器与安装状态不受影响。

### 3. 跨机接入 Android Studio 深度调试（SSH 端口转发 + adb connect）

需要 `Layout Inspector`（Compose UI 树与重组检查）、断点单步、`Logcat` 或 `Profiler` 时，复用同一条 `15567 / 15569` SSH 隧道：

```sh
ssh -fN wildstring-adb
adb connect 127.0.0.1:15567
```

设备会注册到本机原生的 `127.0.0.1:5037` ADB Server 下，因此硬编码连接 `127.0.0.1:5037` 的 IDE/调试插件以及 `adb reverse` 均可正常工作；请勿改用转发远端 `5037` 端口，以免与本机 IDE 自动拉起的 ADB Server 抢占端口或冲掉本机 USB 真机。需要注意 Android Studio 仅将 `5554–5585` 且带控制台口的设备识别为模拟器，`127.0.0.1:15567` 会显示为标准无线 TCP 设备（界面操作、`Running Devices` 投屏、装包调试与 UI 树检查均正常，仅隐藏依赖偶数控制台口的虚拟来电/电量/定位等模拟器扩展面板；如需控制台指令可在构建机执行 `adb -s emulator-5566 emu ...`）。

### 4. 实体设备跨局域网 / SD-WAN 无线装包与联调

构建机与实体 Android 设备处于同一局域网或 SD-WAN（如 Tailscale）时，可不经过中间拷贝直接远程装包（`adb -s <target> install -r ...` 或 `./gradlew :app:installDebug`）：

- **路由器直通或局域网互通（Android 11+）**：在手机「开发者选项 → 无线调试」开启开关后，构建机执行一次 `adb pair <device-ip>:<pair-port>` 配对，再通过 `adb connect <device-ip>:<connect-port>` 连接。
- **客户端虚拟网卡组网（如手机端运行 Tailscale / WireGuard `tun0`）**：Android 原生「无线调试」绑定在 Wi-Fi 接口上（切蜂窝网络自动关闭，且部分 ROM 会拦截来自虚拟网卡的握手）。若直连受阻或需要跨 Wi-Fi/蜂窝网固定端口，可在手机开机后插任意电脑执行一次 `adb tcpip 5555`，拔线后构建机即可通过 `adb connect <virtual-ip>:5555` 连接（首次需在手机确认 RSA 授权弹窗；在不可信公共网络使用前执行 `adb usb` 或关闭 USB 调试）。

真机在 SD-WAN 内直连开发机调试后端时，后端需监听可达地址，并在客户端服务器线路中显式放行 `http://`（详见 [服务器线路契约](../contracts/server-connections.md)）。

## 容器运行

开发实例由 `make docker-up docker-smoke` 构建并检查。`make env` 只在首次创建本地 `.env` 时生成数据库密码。自行复制示例时必须填写密码。为首次新装配置 `WILDSTRING_ADMIN_PASSWORD`，迁移时移除该变量。`make docker-test` 使用独立测试数据库。`make docker-down` 保留数据卷。

### 可选的局域网投放桥

在音箱所在的局域网内单独运行 [wildstring-cast](../contracts/cast-bridge.md)。[投放桥 CI](../.github/workflows/cast.yml) 仅在 PR 或 main 推送涉及 `cast-bridge/`、[Dockerfile](../deploy/Dockerfile.cast)、[Compose](../deploy/compose.cast.yaml) 时自动运行，检查 Rust 并构建静态文件和镜像。发版时 [Release](../.github/workflows/release.yml) 单独调用同一工作流，在校验通过后上传二进制、`SHA256SUMS` 和同标签的双架构镜像。

在 Linux 上准备 rustup、Rust 1.100.1、Python 3、binutils 和 Docker Buildx。以下[脚本](../cast-bridge/build-musl.sh) 为当前 Rust 工具链添加三个 musl 目标，在 `cast-bridge/target/dist/` 生成 amd64、arm64、armv7 硬浮点程序和校验文件。OpenWrt 可直接按[安装说明](../cast-bridge/openwrt/README.md)使用对应程序。单独下载 Release 附件时，将二进制和 `SHA256SUMS` 放在同一目录，运行 `sha256sum --check --ignore-missing SHA256SUMS` 并确认目标文件通过。

```sh
python3 -m venv cast-bridge/target/tools
. cast-bridge/target/tools/bin/activate
pip install --only-binary=:all: cargo-zigbuild==0.24.1 ziglang==0.17.1
cast-bridge/build-musl.sh
(cd cast-bridge/target/dist && sha256sum --check SHA256SUMS)
docker buildx build --load -t wildstring-cast:local -f deploy/Dockerfile.cast cast-bridge/target/dist
docker run --rm --network none wildstring-cast:local version
```

Linux amd64 或 arm64 容器默认使用本地镜像。使用已发布版本时，将 `WILDSTRING_CAST_IMAGE` 设为 `ghcr.io/qingmuhy744/wildstring-cast:<发布标签>`。镜像只包含静态程序，TLS 根证书已编入程序。Compose 使用主机网络接收 SSDP 和 mDNS 组播，根文件系统只读，`/tmp/wildstring-cast-cache` 使用 64 MiB 的 tmpfs。

在设置中创建个人节点。将 `pair` 生成的配置放在宿主机的 `/etc/wildstring-cast/config.toml`，也可用 `WILDSTRING_CAST_CONFIG` 指定文件的绝对路径。配置应归容器用户 `65532:65532` 所有，权限为 `0600`。多网卡主机请在配置中将 `interface` 设为音箱所在的局域网接口。用 `docker compose -f deploy/compose.cast.yaml up -d` 启动，停用时将 `up -d` 改为 `down`。

### Docker 增量拉取

[运行镜像](../deploy/Dockerfile.go)分离构建依赖、Web 和服务端层。用 `make docker-delta IMAGE=ghcr.io/qingmuhy744/wildstring-go PREVIOUS=<上版> CURRENT=<目标版>` 比较相同镜像仓库的压缩层。只替换 Web 时目标为 3 MB，包含 Go 二进制时为 12 MB。脚本按相同架构已有层的摘要去重，使用镜像末尾的 Go、Web 两个独立复制层判定类型。首次拆分系统和媒体包层、更新 Debian 或构建缓存失效时可能需要下载更多。

## 代理、备份与 TLS

- 模型、检索和 Google Drive 默认跟随管理中心的联网代理。所有者可以单独为模型连接开启强制直连。在 Compose 环境中用 `TZ` 设置 AI 额度日界，默认 `Asia/Shanghai`。修改后重建应用容器，历史汇总保留原日期。
- 给 PostgreSQL 设置独立密码，限制在内部网络，备份须同时覆盖数据库、媒体、应用配置和密钥。按[备份与回退](../backend-go/README.md#备份与回退)在独立数据库中演练恢复。
- 通过 HTTPS 部署时设置 `WILDSTRING_COOKIE_SECURE=true`。TLS 反向代理须用 `WILDSTRING_TRUSTED_PROXIES` 明确配置可信代理地址或网段。账号、Cookie 与访问策略见 [账号与访问](../contracts/users-and-access.md)。
