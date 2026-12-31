# CI/CD 与发布

## CI

[主工作流](../.github/workflows/ci.yml) 在 main 提交、PR、手动触发和 Release 复用时执行。工具测试独立运行。Web 生产包和合成测试服务各构建一次，供五个 Playwright 分片和独立视觉检查下载。视觉作业执行 `make test-ui audit-ui`，在任务摘要中提供 `browser-visual-ui` 的浅深主题与几何检查截图。

PR 根据[改动路径](../scripts/ci_changed_areas.py)选择检查。容器作业复用发布的 Buildx 缓存，加载本地镜像后执行 `make docker-start docker-smoke`。main 和 Release 另跑 `make docker-test`。CodeQL 在 PR、main 和每周定时均覆盖全部五种语言，以满足仓库的 code_scanning 合并规则。`Code Quality & Packaging` 和 `CodeQL Gate` 分别汇总静态检查（含适用视觉检查）与 CodeQL 扫描结果。维护必检项时使用汇总作业名，避免过滤工作流后缺失结果。

[Go PostgreSQL](../.github/workflows/go.yml) 在相关 PR、main 提交和 Release 中运行带竞态检测的 `make go-test`，使用独立 PostgreSQL 和 Python 夹具检查 SQLite 迁移。容器任务用空卷启动 Go 和 PostgreSQL，检查就绪状态、Web 与构建信息。见 [Go 验收入口](../backend-go/README.md#验收入口)。

[Tauri desktop](../.github/workflows/desktop-tauri.yml) 在相关 PR、main 提交和 Release 中构建 Web，运行 Rust 工作区测试，并在 Linux 和 Windows 上打包安装程序。macOS 只运行测试与编译检查。Release 传入已核对的标签提交 SHA，三个平台全部通过后才能发布。

`make dependency-audit` 审计完整 Web npm 依赖，范围与例外有效期见[审计脚本](../scripts/audit_web_dependencies.py)。数据源插件的构建、测试和 ZIP 分发由[独立仓库](https://github.com/qingmuhy744/wildstring-plugin)负责。

[Android 工作流](../.github/workflows/android.yml) 在普通 PR 执行 `make android-pr-ci`，包含 Debug 构建和 Lint、JVM 单测、Roborazzi 图像比较和设备测试编译。差异图以 `android-roborazzi-diffs` 上传。main、Release 和修改混淆或 Gradle 构建输入的 PR 执行 `make android-ci`，增加 R8 和 Release Lint。上传的 `wildstring-android-debug` 是「撒野 Dev」调试包，使用独立固定签名，可与正式版共存，同签名 Dev 包之间可覆盖安装；正式安装包从 Releases 下载。Fork / Dependabot 的无密钥构建继续检查，但不上传可安装的 Dev 附件。

完整设备回归日常在本地 Pixel 上执行，命令见 [Android 构建说明](../frontend/android/README.md)。每周定时基准、手动触发 **Android APK**（`run_emulator=true`）和符合范围的 **Release** 都可并行运行完整模拟器回归。Release 对比上一版已发布标签，覆盖 Android 代码、后端运行代码与依赖，以及设备测试夹具。设备测试使用一次性合成曲库 API，通过 `realBackend` 验证登录、认证音频串流、播放、歌词与手机和平板布局。

Android 周测有独立并发组。每个验证分片的摘要记录实际检出的提交。重跑 Android APK、CodeQL 的 Java/Kotlin 扫描或 Release 的签名 APK 构建时，Gradle 使用空的 Actions 依赖缓存环境。

PR 工作流只有仓库读取权限，不读取发布私钥。

Dev 签名使用专用 Actions secret `ANDROID_DEV_KEYSTORE_BASE64`，只在同仓库可信任务中恢复；Release 的 Android 验证任务也仅传入这个 Dev secret。调试 keystore 使用 Android 标准的 `androiddebugkey` 别名与 `android` 密码，私钥本体必须保密。公开指纹以 [`frontend/android/dev-signing-certificate.sha256`](../frontend/android/dev-signing-certificate.sha256) 为准，输入密钥与输出 APK 都需匹配该指纹，临时密钥在任务结束时删除。证书不符或可信任务缺少 secret 时失败，不降级上传随机签名包。

Dev 密钥备份在主工作区未跟踪的 `.env.android-dev.keystore`（0600），与正式密钥分开保存，不进入 Git、Gradle 缓存或附件。本地需要生成与 CI 同签名的 Dev 包时，设置 `ANDROID_DEV_KEYSTORE_PATH` 为该文件的绝对路径后执行既有 Android 构建命令；未设置时仍使用开发机自己的调试密钥。本机默认调试包与 CI Dev 包也可能不能互相覆盖。

CI 模拟器使用 API 35 的 AOSP `default` 镜像，完整回归和正式包安装检查保持一致。应用不依赖 Google Play 服务；Google APIs 镜像中的 Pixel Launcher 曾在回归中弹出无响应窗口、抢走焦点并导致后续用例连锁失败。回归仍保留全部窗口焦点、输入法及布局断言，不跳过失败用例。仪器化套件按已发现的用例数均衡拆成 4 个并行 shard（指定 `test_classes` 时为单 shard），各自使用全新 4 核模拟器运行，合起来覆盖每个类恰好一次；若单个模拟器进程中途掉线，会先短超时探活再自动拉起恢复并继续完成剩余与被中断测试类；测试运行器 `WildStringTestRunner` 与 `cmd locale set-app-locales` 直接设置应用中文语言，避免重开系统框架引起的竞态。

## 版本要求与签名

发版时同步 Go、Web、Android 和 Tauri 的发布版本与锁文件，核对 [Go Compose](../deploy/compose.go.yaml) 的默认镜像版本。Android 的 `versionName` 和 Release 资产名保留发布版本及预发布后缀。客户端在关于页将构建号作为 `+N` 展示。

Android 的 `versionCode` 使用该构建号。各端版本取标签去掉前缀 `v` 后的完整值，例如 `v0.1.0-rc.1` 对应 `0.1.0-rc.1`。

Tauri 的[桌面应用](../desktop/tauri/src-tauri/Cargo.toml)和[核心库](../desktop/tauri/crates/desktop-core/Cargo.toml)都要更新 `package.version`，并同步 [Cargo.lock](../desktop/tauri/Cargo.lock) 中这两个包的版本。[tauri.conf.json](../desktop/tauri/src-tauri/tauri.conf.json) 默认沿用桌面应用版本，显式设置 `version` 时也必须与发布版本一致。

将标签替换为实际版本后运行版本一致性检查：

```sh
python3 scripts/package_release.py --tag vX.Y.Z --previous-tag vA.B.C --check-only
```

`vA.B.C` 为候选提交之前的已发布版本。脚本核对 Go、Compose、Web、Android 与 Tauri 版本，以及递增的构建号。Release 自动选择对比标签，构建 Go 镜像时将已核对的版本传入 `WILDSTRING_APP_VERSION`。

Release 的 source 作业从完整 Git 历史计算提交数、完整 SHA 和 UTC 提交时间，向后续浅克隆作业传递这些值。打包时回读 APK manifest 中的应用版本及构建号。旧标签的原生字面量和采用自动计数的标签都参与递增校验。Release 正文记录构建号、SHA、提交时间、APK 与 R8 mapping 的 SHA-256 及容器 digest。

本地完整检出通过 [构建身份脚本](../scripts/build_identity.py) 解析相同信息。缺少完整历史且没有显式注入时，本地 Android 构建沿用兜底构建号 70。Android 关于页隐藏缺失的提交字段。

正式签名使用仓库 Actions secrets：`ANDROID_KEYSTORE_BASE64`、`ANDROID_KEYSTORE_PASSWORD`、`ANDROID_KEY_ALIAS`、`ANDROID_KEY_PASSWORD`、`ANDROID_SIGNING_CERT_SHA256`。密钥仅在签名步骤写入 runner 临时目录，权限 0600，步骤退出立即删除；校验证书指纹后才上传 APK。Gradle 的常规依赖缓存不包含私钥。

本地密钥与密码分别保存在主工作区未跟踪的 `.env.android-release.jks` 与 `.env.android-release`，权限 0600。仓库 `.gitignore` 排除这些文件；不要提交、打包、上传 Release 或在终端打印其内容。请将两个文件一起备份到安全位置；丢失密钥后无法以同一身份更新已安装应用。具体文件是否已经配置，以本地和仓库 secrets 的实际状态为准。

## 功能批次与更新记录

从 0.1.0 后的改进批次开始，在根目录 [CHANGELOG.md](../CHANGELOG.md) 的「未发布」记录用户可见变化，并单列实现 / 验证状态。完成有意义的一批功能后，先与用户核对内容、验证结果和仍有的限制，由用户确定版本号，再更新各端发布版本、核对自动构建号、准备对应发布说明、构建并更新 App。不要因为功能代码完成就自行发布或预占版本号；不启用 PR 自动合并。

## 发布顺序

1. 用户确认版本号后，将 `CHANGELOG.md` 的本批「未发布」条目归入对应版本，并准备 `docs/releases/vX.Y.Z.md`，说明已实现能力、验证及限制。在推送或发起发布前，先在本地运行 `make check` 与 `make test-affected`（或完整 `make ci`），确保没有因界面文案调整或重构遗留的过期测试断言。
2. 通过 PR 合并进入 main，等待 **CI**、**Go PostgreSQL**、**CodeQL** 与适用的 **Android APK** 在待发布 SHA 上通过，核对告警和审阅意见。
3. 涉及 Android、后端接口或设备夹具的改动，可以在打标签前用 `gh workflow run android.yml --ref main -f run_emulator=true` 先跑设备回归。核对运行的 `headSha` 与候选 SHA，并检查四个分片结果。
4. 在已验证的提交创建并推送 `vX.Y.Z` 标签。
5. **Release** 核对标签、各端版本、构建号和 main 祖先关系，复用同一 SHA 已通过的主线 **CI**，执行 **Go PostgreSQL**、[投放桥构建](../.github/workflows/cast.yml)与 **Tauri desktop**，并按 [发版验证范围](../scripts/release_verify_scope.py) 选择 Android 设备回归，安装并启动固定签名的 R8 APK。
6. 验证通过后发布 Web ZIP、Android APK、Linux 和 Windows 桌面安装包、投放桥静态程序、Go 服务端与投放桥镜像。**Sync stable channels** 从已发布的稳定版本中选择最高版本，更新 GitHub 最新版本与 GHCR `latest`。**Release summary** 记录各渠道状态、首轮失败作业、设备验证 SHA 和用例重试信息。

工作流也支持手动重试：选择对应标签作为运行 ref，并填入同一 tag。工作流提交必须与标签一致，避免用另一提交的检查代替发布验证。只保存 Release 草稿或直接在网页发布 Release 不会触发构建。发布步骤失败时应先检查日志，再重跑同一标签；不移动已有发布标签。

核心发布完成后，若稳定渠道同步失败或被跳过，可用 `gh workflow run release-channels.yml --ref main` 单独重试同步。该流程会重新选择最高的已发布稳定版本。

发布产物：

- `wildstring-X.Y.Z-release.apk`：固定签名、R8 优化、启用 `.so` 压缩、无内置测试曲库的通用（universal）Android 安装包，推荐默认下载，并兼容旧版内置更新器。
- `wildstring-X.Y.Z-{arm64-v8a,armeabi-v7a,x86_64,x86}-release.apk`：同签名、同构建号的按架构分包（体积更小，新版内置更新器会自动匹配当前设备架构，缺失时回退至通用包）。
- `wildstring-X.Y.Z-mapping.txt`：对应正式包的 R8 混淆映射，用于还原崩溃堆栈。
- `wildstring-web-vX.Y.Z.zip`：Web 静态文件、LICENSE 与使用说明；运行时需要后端。
- Linux 桌面包 `*.deb`、`*.AppImage` 和 Windows 安装程序 `*.exe`（NSIS）、`*.msi` 分别来自同次工作流的 `wildstring-linux` 和 `wildstring-windows` 附件。四种格式均须齐全，用户可从 GitHub Release 直接下载。
- `wildstring-cast-linux-{amd64-musl,arm64-musl,armv7-musleabihf}` 为三种静态投放桥程序。镜像复用同一批已校验的 amd64 和 arm64 产物。
- `SHA256SUMS` 覆盖 APK、R8 mapping、Web ZIP、全部桌面安装包、投放桥程序与公开签名指纹文件。
- `android-signing-certificate.sha256`：Android 发布签名的公开证书指纹。
- `ghcr.io/qingmuhy744/wildstring-go:vX.Y.Z` 含 Go 服务端、Web 与 FFmpeg，新装配合独立的 PostgreSQL 使用。
- `ghcr.io/qingmuhy744/wildstring-cast:vX.Y.Z` 为独立投放桥，见[部署说明](development.md#可选的局域网投放桥)。

两个镜像均构建 linux/amd64 和 linux/arm64 并发布版本标签。稳定渠道只更新 Go 镜像的 `latest`。Release 正文记录两个容器的 manifest 摘要。首次推送后需要核对 GHCR 包可见性和匿名拉取；GitHub Release 可下载不代表镜像一定公开。不自动更新远程服务器。

## 下载与验证

用户从 [GitHub Releases](https://github.com/qingmuhy744/wildstring/releases) 直接下载 APK，无需解压 Actions artifact。Android 8.0 起可安装；默认使用系统信任的 HTTPS；客户端可逐线路显式允许 HTTP，但服务器 `https_only` 策略仍会拒绝 HTTP API／MCP 请求，见 [连接契约](../contracts/server-connections.md)。后续同一包名、同一发布密钥并递增 versionCode 后可覆盖升级。

开发测试包从 **Actions → Android APK → Artifacts → wildstring-android-debug** 下载并解压，附件包含 APK、校验和与 Dev 公开证书指纹。切换到固定签名之前的临时签名 Dev 包通常需先卸载一次；卸载会清除该 Dev 应用的本机数据，之后的固定签名包可覆盖安装。Dev 签名不代替正式发布签名。历史实施与验收见 [Dev 签名方案](https://github.com/qingmuhy744/wildstring/blob/5211e884a567c7f8dbf2815fd919d6358a828ace/docs/plans/android-dev-signing.md)。

手机和平板截图由 `UiAutomation.takeScreenshot()` 写入 AGP `additionalTestOutputDir`，测试卸载前取回；对应报告保留 14 天。发布 APK 的安装检查另外上传真实连接页截图。夹具只存在于独立测试 APK 中。模拟器通过不代表真机省电、后台兼容和全部音频编码均已验收。
