# 开发与本地部署

所有命令从仓库根目录执行。可用命令及参数以 `make help` 和 `Makefile` 为准；接口行为以 `contracts/` 为准，验收分工见 `AGENTS.md` §3。

## 本地启动

### Go 与 PostgreSQL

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

以 `admin` 登录，在「管理中心 → 音乐库与导入」创建曲库并将 `/import` 添加为只读来源。数据库和媒体需配套备份和恢复，具体步骤见 [备份与回退](../backend-go/README.md#备份与回退)。

从源码运行请准备 [go.mod](../backend-go/go.mod) 指定的 Go 版本和独立 PostgreSQL，按[源码启动说明](../backend-go/README.md#从源码启动)构建。Go 依赖校验记录在 [go.sum](../backend-go/go.sum)。

### Python 与 SQLite

准备 Python 3.12、uv、Node 22、Make 和 Git；容器部署另需 Docker Compose。版本锁分别保存在 `backend/uv.lock` 与各 `package-lock.json`。

```sh
make setup
make browser-install # 首次运行浏览器测试前
make admin           # 交互式设置本地管理员密码
make dev
# 另一终端
make dev-web
```

API 默认监听 `127.0.0.1:18780`，Web 开发服务器默认监听 `127.0.0.1:18781`。`make setup` 创建本地配置与运行目录、安装锁定依赖和 Git hooks，不覆盖已有配置。模型密钥不要放在会下发浏览器的 `VITE_` 变量中。

### 有声书试用

在 Paseo 的 Scripts 中启动 `audiobook-preview`，或运行 `make audiobook-preview`。服务仅绑定回环地址，优先使用 Paseo 分配的端口。首次打开进入《寄往海边的信》，可从底栏右侧打开章节列表。访问 `/?view=tracks&trial=book` 可重新载入试听书。

在左栏「试用身份」选择听众、资料编辑员或曲库管理员，切换会刷新当前页面，先保存正在编辑的内容。三种角色共用模拟书目，保留各自的进度与批注。同一实例中选用同一身份的访客共享这个试用账号的服务端记录。只有后两种角色能使用「编辑书籍」。管理中心分类按身份显示。曲库管理员可见音乐库与导入、播客、书架、任务与诊断。侧栏隐藏偏好不改变管理权限。试用实例不提供所有者身份，管理接口和外部模型调用不在试用范围内。试用账号没有模型连接，助手和「问 AI」入口隐藏。阅读器仍支持搜索、划线和批注。请只使用合成示例。

每次启动构建 Web 并生成独立临时书库、测试曲目与播客，停止后丢弃记录。安装 `espeak-ng` 和 FFmpeg 可生成中文报章音频，复用本地合成缓存，缺少工具和缓存时使用仓库测试音频。《寄往海边的信》包含成对的电子书与有声书，模拟逐字稿按文字长度分配时间，仅供界面和交互验证。从该书点击「问 AI 助手」可选择预置批注。听众有两条，资料编辑员每章一条，曲库管理员每章两条，包括只划线的摘录。可用「灯塔」搜索后跨章勾选，再用「只看已选」复核。另一本《撒野漫游指南》用于核对没有批注的状态。该服务只用于私有开发环境，不加载真实媒体配置，不替代 `local-test`。

## 导入与扫描

新实例默认没有音乐库。请在网页「管理中心 → 音乐库与导入 → 存储与曲库」新建音乐库。Go 的来源挂载与导入见[上文](#go-与-postgresql)。

使用 Python 后端时，在 `.env` 中将 `WILDSTRING_MUSIC_DIR` 指向只读导入源。它会出现在目录选择器中。请将来源与保存数据库和托管副本的 `WILDSTRING_DATA_DIR` 分开。导入不会移动或修改源文件。

```sh
make import-music
make scan
make scan SCAN_ARGS=--full
```

普通扫描读取变化的托管副本，`--full` 重新读取全部标签。托管规则、自动导入和扫描接口分别见 [托管曲库](../contracts/managed-library.md)、[自动导入](../contracts/automatic-import.md) 与 [曲库 API](../contracts/library-api.md)。

## 检查与测试

```sh
make go-check              # Go 格式与静态检查
make go-test               # Go 测试，集成用例需要独立测试库
make check                 # 提交前静态检查
make test-affected        # 受影响的后端、Web 桌面与匹配的手机冒烟用例
make test-affected-desktop # 受影响的后端与 Web 桌面用例
make ci                   # 全量 Python、Web 与构建检查
```

Go 检查与测试单独运行，集成测试的数据库和 SQLite 导入夹具见[验收入口](../backend-go/README.md#验收入口)。

转写节点的测试素材、单卡测量步骤和分批结果见[Worker 首轮基准](research/worker-benchmark-round1.md)。调优和运行参数见[节点本地配置](../contracts/compute.md#节点本地配置)。

运行 `make bench-web` 可在独立的 Chromium 合成曲库中测量收起播放条、黑胶、暂停、播客电平、长逐字稿和后台听书时的长列表。每个场景输出一行 JSON，记录采样时长、主线程和脚本耗时、样式、布局、长任务、请求及 DOM 规模。比较同机多次运行的中位数，耗时和回调数不能代替真机功耗。服务端并发压测仍使用 `make bench`。

原生端、容器和发布验收按 `AGENTS.md` §3 选择对应命令。Web 浏览器测试以 Playwright `desktop` 项目为主，`mobile` 项目只运行登录与 MCP OAuth 2.1 授权的兜底冒烟（`mcp-oauth.spec.ts`）。浏览器测试使用隔离数据库与合成曲库，不读取个人音乐或运行数据；失败产物写入已忽略的 `artifacts/`。

修改依赖后同步对应锁文件：Python 使用 `uv lock --project backend`，Web 在 `frontend/web` 更新 npm 锁文件，Android 使用 `make android-locks`。Gradle 跨平台校验的补充步骤见 `AGENTS.md` §4。

手动性能基准的镜像配置、指标口径和命令见 [WildString 手动性能基准](../benchmarks/README.md)。

### 后端请求耗时

启动 Python 服务时设定 `WILDSTRING_SERVER_TIMING=1`，HTTP 响应会包含 `Server-Timing`。`db` 为请求中的 SQLite 操作耗时，`app` 为其余耗时，`total` 计至响应头发出。流式响应的后续传输时间不计入。默认关闭。

### 本地 AI 测试

运行 `make test-ai-local` 并打开命令显示的回环地址。首次启动时按提示设置 `admin` 的密码，也可在 `.env.test.local` 预填 `WILDSTRING_TEST_ADMIN_PASSWORD`。测试账号、模型连接和合成曲库存放在已忽略的 `runtime/ai-test/`。在「个人设置 → 助手与通知 → 模型连接」手动保存的连接，重启后用同一账号登录即可继续使用。用 `make test-ai-local AI_TEST_PORT=新端口` 可调整监听端口，复用同一份数据。

要从文件自动配置连接，在仓库根目录创建已忽略的 `.env.test.local`，权限设为 `600`，填入测试用的模型地址、模型 ID 和密钥。

```dotenv
WILDSTRING_TEST_AI_BASE_URL=https://generativelanguage.googleapis.com/v1beta
WILDSTRING_TEST_AI_MODEL=gemini-2.5-flash
WILDSTRING_TEST_AI_API_KEY=your-test-key
WILDSTRING_TEST_AI_PROTOCOL=gemini
# WILDSTRING_TEST_AI_PROVIDER=gemini          # gemini 协议默认自动选 gemini；兼容接口默认 generic
# WILDSTRING_TEST_AI_REASONING_EFFORT=auto    # auto / none / low / medium / high / xhigh
# WILDSTRING_TEST_AI_NATIVE_SEARCH=true       # 仅 responses(openai/deepseek/qwen) 与 gemini 原生支持
# WILDSTRING_TEST_AI_PROXY=http://127.0.0.1:7890  # 可选 HTTP 代理（或 direct）；不填则跟随环境变量代理
```

启动时会为 `admin` 同步名为 `Local test AI` 的个人连接（以及可选的代理设置）。同名连接的地址、模型、协议、供应商、推理强度、原生搜索开关与密钥以文件为准，可以改文件后重启来轮换密钥。免密端点可留空密钥。也可以只用界面配置，省略配置文件。

`make test-ai-live` 读取同一份文件，在临时数据库里运行模型连接探测。它报告当前代理模式以及文本、结构化输出、工具调用和回传的探测结果，失败时输出 `error_code` 并退出非零。此命令会调用配置的提供方，统一代理仅支持 `http://` 地址（HTTPS 请求走 `CONNECT` 隧道，不支持 `socks5://`）。`make test`、`make test-web` 与 CI 仍使用各自的临时测试数据。

### 可配置真实数据测试环境

除了单曲 AI 探活外，可使用手动触发的 `local-env` 工作流，通过单个被 Git 忽略的私有 TOML 配置（默认 `.env.test.toml`）批量写入真实音乐目录、真实有声书／电子书目录、AI 连接、搜索与外部元数据源 Key、代理、数据源插件、播客订阅及多角色测试账号。所有 `source_roots` 仅作为只读导入源，不会被修改或清理；各值均支持 `${VAR}` 与 `${VAR:-default}` 引用环境变量。

```sh
make local-env-init                # 由 .env.test.example.toml 生成 0600 权限的 .env.test.toml
make local-env-apply               # 幂等写入已在运行的服务（默认 http://127.0.0.1:18780）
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

新装见 [Go 与 PostgreSQL](#go-与-postgresql)。以下 `make docker-*` 命令使用 Python 和 SQLite。已有 Python 实例原地升级前先备份数据和私有配置，保持原项目名、挂载与数据卷，在 `.env` 中将 `WILDSTRING_IMAGE` 设为 `ghcr.io/qingmuhy744/wildstring:v0.10.0`，运行 `make docker-pull docker-smoke`。此操作不会切换数据库。

本地从源码构建 Python 镜像时使用以下命令。

```sh
make docker-config
make docker-up
make docker-smoke
make docker-status
make docker-logs
make docker-down
```

容器包含后端、已构建 Web 和 FFmpeg。Compose 使用非 root 用户与只读根文件系统，仅持久数据目录和临时目录可写，导入源只读挂载。`make docker-down` 不删除数据卷。

容器内使用 `make docker-import`、`make docker-scan` 和 `make docker-admin` 导入、扫描及设置管理员。

### Docker 增量拉取

Release 用同一仓库的 `buildcache` 标签保存跨版本 BuildKit 缓存，包含中间构建阶段。该标签仅供构建使用。部署仍选择发布版本，升级前保留本地上一版镜像。首次填充缓存、缓存不可用或基础依赖更新时，下载量可能增加。

[Dockerfile](../deploy/Dockerfile) 按多架构摘要固定 Python、Node 和 uv。合入上游修复时更新相应摘要，核对 amd64 和 arm64。Python 基础镜像更新会重新安装系统包。单独刷新系统包可用 `docker buildx build --no-cache-filter runtime-base -f deploy/Dockerfile .`，仅在本地构建不会替换发布缓存。

Release 任务摘要按架构比较上一发布版与本次推送摘要。也可只读查询两个版本的压缩层增量，命令不会下载镜像内容。

```sh
make docker-delta IMAGE=ghcr.io/qingmuhy744/wildstring PREVIOUS=v0.9.0-alpha.30 CURRENT=v0.9.0-alpha.31
```

仅应用变更却超过目标时，检查发布日志中 `importing cache manifest`、`runtime-base` 和 `dependencies` 的命中情况。清单计算不含配置、网络重试或代理流量。读取失败时查看任务日志，不能将缺失数据当作零增量。

## 代理、备份与 TLS

- 构建代理使用 `.env` 中的 `DOCKER_HTTP_PROXY` 与 `DOCKER_HTTPS_PROXY`，地址必须能从 Docker 构建环境访问，不要使用容器内的 `127.0.0.1` 指向宿主机代理。
- 播客 RSS、封面和音频默认只连接公网地址。fake-ip DNS 与显式放行开关的边界见 [远程播客访问](../contracts/storage-and-podcast-resources.md#远程播客访问)。
- Go 备份时停写，同步保存 PostgreSQL 导出、完整媒体卷和私有配置。恢复到空卷后再启动 API，检查授权、书籍章节和音频播放。
- SQLite 使用 WAL。备份须使用 SQLite backup API 获取一致快照，不能在运行时只复制主数据库文件而遗漏 WAL。当前 schema 以 `backend/src/wildstring/database.py` 的 `SCHEMA_VERSION` 为准，旧版本不能自动降级打开较新数据库。
- 过期草案、扫描流水、通知、编辑版本和孤立封面由服务端定期清理。所有者可在管理中心「服务器状态」预览及执行，详见[历史记录与空间清理](../contracts/history-retention.md)。
- 通过 HTTPS 部署时设置 `WILDSTRING_COOKIE_SECURE=true`。TLS 反向代理须用 `WILDSTRING_TRUSTED_PROXIES` 明确配置可信代理地址或网段，使用 Python 后端时不要额外启用 Uvicorn 的代理头处理。账号、Cookie 与访问策略见 [账号与访问](../contracts/users-and-access.md)。
