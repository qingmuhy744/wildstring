# 撒野 Android

Kotlin / Compose / Media3 原生客户端，Android 8.0（API 26）起可安装。所有曲库、封面、歌词、收藏与歌单来自用户配置的撒野实例；生产 APK 没有内置演示曲库或测试音频。测试夹具只打包到独立的 androidTest APK。

发布版本与构建号规则见 [`app/build.gradle.kts`](app/build.gradle.kts)。构建号优先使用 `WILDSTRING_BUILD_NUMBER`（环境变量或同名 Gradle 属性），其次取完整 Git 历史的提交数。关于页显示版本、构建号和提交信息；更新协议中的 `versionName` 保留纯发布版本。正式安装包以 GitHub Releases 为准。0.6.1 起支持按线路显式放行自托管 HTTP、封面与歌词直切、歌词滑动后显式跳转及个人资料修改，当批记录见 [0.6.1 发布说明](../../docs/releases/v0.6.1.md)。

播放器使用静态封面。封面缩略图在后台模糊处理，没有封面时使用主题底色。手机点按封面切换歌词，横屏时封面和控制区左右排列。宽平板同时显示封面和歌词。长按封面或歌词可放大查看封面，关闭预览后继续播放。外观可选择浅色、深色或跟随系统。

当前功能：服务器连接/登录与加密会话保存；歌曲、专辑、艺人、关键词搜索、连续浏览与拼音首字母定位；原音串流、后台媒体服务、系统控制、队列增删/三横杠拖动排序、循环/随机；手机全屏歌词、平板双栏与窄分屏布局；收藏、歌单浏览/创建/加入和在线收听上报；按曲目 ID 保存队列及暂停恢复。

0.3.0 增加普通／规则歌单编辑、多选加入、拖动排序、角色筛选、统计、管理员元数据与歌词编辑／打点、曲库导入扫描任务；两端共享每日推荐、AI 找歌预览和跨设备进度（0.8.0 起库配置、导入扫描、源与插件等重管理入口已收归网页版，Android 保留消费、库选择及获授权的轻量资料修改；iOS 原生端已于 [0.5.13](../../docs/releases/v0.5.13.md) 交付，Android Auto 与小组件仍另行安排）。完整原音离线下载与片段缓存分开管理，支持容量设置、暂停继续、重试和删除；睡眠定时支持分钟数与播完本曲。详见 [0.3.0 发布说明](../../docs/releases/v0.3.0.md)。支持的容器以服务端曲库协议为准，实际编码仍需设备解码验证。无歌词、无封面和网络错误使用真实空态或反馈，不填充虚构内容。

外接键盘可用 Tab 和 Shift+Tab 切换焦点，空格激活当前控件，无控件聚焦时切换播放。Ctrl+P 切换播放，Ctrl+F 打开音乐搜索，Esc 返回。进度条获得焦点后，用左右方向键快退或快进 5 秒。阅读正文时用方向键或 Page Up / Page Down 翻页。在输入框中保留文字编辑按键。

## 原生页面布局

手机与平板共用 [Navigation 3 返回栈](app/src/main/java/com/wildstring/app/ui/LibraryNavigation.kt)。每个标签保留自己的浏览位置，切换窗口宽度时沿用当前页面。滑动返回途中取消，会留在原页。核对导航时可运行 `LibraryNavigationTest`，再通过设备上的 `CatalogBrowseLayoutTest` 和 `NativeNavigationTest` 检查手势、焦点和滚动恢复。

主题、控件尺寸、形状和动效由 [designsystem](app/src/main/java/com/wildstring/app/ui/designsystem/) 统一提供。关闭系统或应用动效后，页面切换和封面展开直接到达目标位置。

手机底栏和平板侧栏依次提供「主页」「音乐」「播客」「书架」。平板侧栏底部依次是已启用的助手、通知、个人头像和设置。手机头像位于顶栏。点击头像打开「个人足迹」，可查看最近听过的歌曲、离线保存与收听统计，有可见音乐库时还可进入找歌、收听排行和库外推荐。返回时保留原页面的浏览位置。

「主页」依次展示继续体验、每日音乐、播客更新和最近入库的专辑与书籍。继续项按音乐、播客、书籍排列，缺项跳过。「音乐」按专辑、艺人、歌曲和歌单浏览，「我喜欢」位于歌单首位。在「音乐 → 歌曲」按入库时间降序排列可查看最近添加的歌曲。「书架」可切换书目或笔记，点封面查看详情，点书本或耳机角标直接阅读或收听。

点按或上滑迷你播放器可以展开，横滑切歌，返回时保留页面位置和播放状态。其他设备有可接续的暂停进度时，询问提示原地替换迷你播放器。点「载入」从该断点播放，关闭提示可恢复本机曲目。自动恢复模式载入后保持暂停。

「轻触反馈」即时生效并遵循系统开关。加入收藏时，Android 10 及以上通过系统预设振动先轻后重，无法播放时回退到单次轻触。取消收藏、点播、队列增删、悬浮条展开、进度松手和歌词定位保留轻反馈。字母索引和播放进度条只在手动跨过刻度时给出节流反馈。拖动队列区分开始与有效落位，取消不触发落位反馈。普通浏览、列表滚动和自动歌词跟随保持安静。实际强弱取决于手机，模拟器不能验收马达手感。

[0.2.1 发布说明](../../docs/releases/v0.2.1.md)记录了早期布局与回归结果。执行 `make android-design` 后可在 `http://127.0.0.1:18782/android-v1.html` 查看当时的交互原型。原型只使用示例资料，不连接实例。当前界面与交互以原生 APK 为准。

## 曲库浏览

手机专辑页采用两列正方形封面网格，平板按可用宽度增加列数，加载占位使用同样布局。专辑名最多两行，艺人名一行截断。默认专辑／艺人页省略总数，关键词搜索保留结果数量；角色筛选和专辑排序仍可直接操作。歌曲菜单保留行尾独立触控区，图标和专辑排序入口使用现有次级文字色；字母索引继续独占一栏并在闲置后淡化。详见[曲库与专辑](../../docs/design/navigation-and-catalog.md#曲库与专辑)及[主题入口](../../DESIGN.md#设计值从哪里读)。

「拆分隐藏曲与串烧」支持为每段单独设置淡入和淡出，两者合计不能超过该段长度。默认均为零。有损音源只重编码开启淡化的片段。详见[分轨契约](../../contracts/library-management.md#分析与分轨)。

## 书架与逐段朗读

书架筛选中选择「书名（拼音）」后，拖动右侧 A–Z 和 # 可跳到对应分组。索引和列表使用同一组筛选条件。精确标签筛选由手机在服务端排序结果上完成。

EPUB、TXT、PDF 与无 DRM 的 MOBI / AZW3 均支持上传或从系统「用撒野打开 / 分享到撒野」轻确认导入并直达阅读器。EPUB、TXT、MOBI 和 AZW3 共用正文阅读器。点顶栏耳机或工具菜单中的「AI 朗读」开始逐段朗读；配有真人有声书时可在伴读条点人声图标切换。朗读中保留正文翻页热区与显隐顶底栏，跳段通过段首播放键或无障碍操作触发；拖动正文暂停自动跟随，点定位图标回到朗读位置。开启对照翻译后可逐段展开或收起译文。朗读及对照使用滚动布局，关闭后恢复原有翻页偏好。

「朗读与翻译」按书同步音色、语速和目标语言。算力默认值与每书覆盖仅存本机。自动模式优先请求服务器，断网或节点不可用时尝试本机模型。「仅走本机」不会向服务器请求段落朗读或翻译，「仅走算力节点」不会触发本机推理。服务端只读成员仅可播放既有缓存和阅读共享译文，权限错误不触发本机回退。睡眠定时在自然段结束时生效，启用后释放屏幕常亮。详见[书架契约](../../contracts/bookshelf.md#段落朗读和翻译)。

在设置的「端侧朗读与翻译模型」或阅读器的「管理模型」中，可分别下载和移除 ZONOS3-Mini、Hy-MT3 1.8B。优先使用本服镜像，未缓存或旧服返回 404 时依次尝试固定版本的 ModelScope 和 Hugging Face。下载支持续传和 SHA-256 校验。切换账号会中止下载，已验证的公共模型和断点在设备上保留。退出登录会删除本账号的每书音色、算力偏好和私有音频、译文缓存。

本机推理要求 64 位 ARM 进程和 i8mm 指令支持，按 CPU 执行。其他设备可使用算力节点。APK 随附八份声纹向量与[第三方声明](app/src/main/assets/licenses/reader-NOTICE.txt)，模型权重另行下载。

## JVM 视觉回归

`make android-screenshots` 用 Robolectric 和 Roborazzi 比对[基准图](app/src/test/snapshots/)。`make android-test` 和 `make android-ci` 默认执行同样的校验。覆盖主页、音乐、歌单、多书与单书书架、书籍详情、播客、播放器和个人足迹，每屏分别检查手机、平板和两种主题。合成数据在本地生成，播放进度固定，无需模拟器。

如有差异，先查看 `frontend/android/app/build/outputs/roborazzi/` 下的实际图和对照图。确认设计变更后，用 `make android-screenshots-record` 生成新图，逐张审阅 Git 差异，再用 `make android-screenshots` 复核。滚动、预测返回和逐帧位置仍由设备用例验证。

## 构建

普通 PR 使用 `make android-pr-ci` 检查 Debug、JVM、Roborazzi、设备测试编译和 Lint。构建配置变更、main 和发版使用 `make android-ci` 加跑 R8 和 Release Lint。有签名权限时上传可与正式版共存的 `撒野 Dev`（`com.wildstring.app.dev`）Debug APK。完整模拟器回归平时在本地 Pixel 上执行，也支持在 GitHub Actions 手动按 `test_classes` 或全量 4 分片并行触发 **Android APK**（`run_emulator=true`）；打标签发版时由 **Release** 工作流按距上一版本标签的改动自动决定是否执行并行设备回归，并始终在模拟器安装验证正式签名 R8 APK。日常跳过模拟器的构建不代替设备验收。

可下载的 CI Dev 包使用独立固定签名，后续可覆盖升级。首次替换旧临时签名 Dev 包通常需卸载旧 Dev 一次，其本机数据会随卸载清除。Fork / Dependabot 构建没有 Dev 密钥时只做验证，不上传可安装 Dev 包。本地构建如需与 CI 同签名，设置 `ANDROID_DEV_KEYSTORE_PATH` 为备份密钥的绝对路径；密钥、指纹校验与备份约定见[CI/CD 与发布](../../docs/releasing.md)。

`src/test` 中的 `PodcastProgressNetworkTest` 使用 Robolectric、MockWebServer 与内存 Room 数据库，在 JVM 验证完成状态、续听模式、读写次数、冲突接管及离线补传，随 `make android-test` / `make android-ci` 执行，无需启动模拟器。Robolectric 与 Android 37 sandbox SDK 均由 Gradle 锁定并校验 SHA-256；SDK 复用 Gradle 缓存，测试期间禁用 Robolectric 自行下载。`PodcastResumeServiceTest`、`PodcastResumeUiTest` 保留设备上的真实 MediaSession／服务生命周期与交互、截图验证，JVM 通过不能替代这些验收。

准备 JDK 21、Android SDK `platforms;android-37.2`、`build-tools;36.1.0`、`ndk;30.0.16248370` 和 `cmake;4.1.2`。安装 rustup 后在仓库根目录初始化原生依赖。

```sh
git submodule update --init --depth 1 third_party/zonos3 third_party/llama.cpp
git -C third_party/zonos3 submodule update --init --depth 1 servers/ggml/ggml third_party/zyphra-textnorm
rustup toolchain install 1.100.1 --profile minimal --target aarch64-linux-android
make android-ci                 # Android Lint、单元测试、debug APK 与校验和
make android-connected-test     # 已启动的设备/模拟器上运行原生登录/播放/歌词测试
make android-locks              # 修改依赖后刷新锁与 SHA-256 校验元数据
```

`ANDROID_HOME` 指向本机 SDK，`JAVA_HOME` 指向 JDK；`local.properties` 只用于本机且不跟踪。Gradle Wrapper、版本目录与依赖校验资料入库，构建缓存、APK 和签名私钥不提交。只有 ARM64 和通用包包含两个推理库。`make android-codeql` 通过 `-Pwildstring.skipNativeBuild=true` 跳过 C++ 和 Rust 构建，产物仅用于 Kotlin 分析。

`make android-ci` 的安装包位于 `artifacts/android/`，包含 `wildstring-<version>-debug.apk`与 `SHA256SUMS`。GitHub 的 **Android APK** 工作流通过后，在该次运行的 **Artifacts → wildstring-android-debug** 下载并解压 ZIP 后安装 APK。

日常交互与手动验证可直接执行 `make android-emu`（启动/复用手机模拟器 `emulator-5566` 并安装 Dev APK）、`make android-emu-pad`（平板 `emulator-5568`）与 `make android-emu-stop`；从 macOS 等远端开发机轻量操作无头模拟器（`SSH 转发 + scrcpy`）、接入 Android Studio 调试以及 SD-WAN 实体真机无线装包方法，见 [开发与本地部署](../../docs/development.md#android-本地与远程设备调试)。

本地完整回归先启动手机模拟器，在一个终端运行 `make android-test-api`，另一个终端运行 `make android-connected-test ANDROID_TEST_ARGS=-Pandroid.testInstrumentationRunnerArguments.realBackend=http://10.0.2.2:19885/`。设备测试断言中文界面文案，`WildStringTestRunner` 与 `scripts/run_android_instrumented.py`（通过 `cmd locale set-app-locales`）会自动为被测应用配置中文语言，无需 `adb root` 或 `adb reboot`。连接多个设备时用 `ANDROID_SERIAL` 指定模拟器；测试结束后在 API 终端按 Ctrl-C 停止。设备测试显式固定 Espresso 3.7，以兼容 API 37 的输入接口。

手动模拟器 CI 另启动一次性合成曲库，并通过 `ANDROID_TEST_ARGS=-Pandroid.testInstrumentationRunnerArguments.realBackend=http://10.0.2.2:19882/` 运行真实 API 集成。该参数只允许指向临时测试实例，使用固定的公开测试账号，会创建／删除测试歌单及修改测试曲目。不要指向个人服务器。

设备测试用 Compose 或 `UiAutomation.takeScreenshot()` 生成手机和平板 PNG。运行 `make android-instrumented-test` 时在 `artifacts/android-instrumented/` 按轮次和尝试次数查看截图。使用 Gradle 连接设备运行时，AGP 将额外输出取回到 `frontend/android/app/build/outputs/connected_android_test_additional_output/`。Actions 模拟器回归将实际采集到的截图随 `android-test-reports-shard-*` 上传。常规构建的 `android-test-reports` 只收集构建报告。手工查看本地已连接设备时，也可用 `adb exec-out screencap -p > screenshot.png` 保存当前屏幕。

本地 debug 包 ID 为 `com.wildstring.app.dev`。本地默认使用本机 debug 签名，CI Dev 包使用固定签名。签名不同的包互换安装时需先卸载旧包，卸载会清空本机连接和队列。签名与安装说明见 [CI/CD 与发布](../../docs/releasing.md)。

## 正式发布

显示名称为「撒野」，英文名称 WildString。0.1.0 的正式包 ID 为 `com.wildstring.app`，versionCode 为 2。旧的 `dev.wildstring.app.debug` 测试包属于另一应用，无法直接覆盖；首次安装正式版需要重新连接服务端。服务端曲库不受影响。

GitHub [Releases](https://github.com/qingmuhy744/wildstring/releases) 提供正式的 `wildstring-<version>-release.apk` 与校验和，实际已发布版本以该列表为准。正式包启用 R8 优化，使用固定发布签名；后续保留同一包名和密钥，以递增 versionCode 更新。私钥不进入源码、Actions 缓存或发布附件。公开证书指纹在 Release 的 `android-signing-certificate.sha256` 中。

本地签名构建需要从未跟踪的 `.env.android-release` 导出 `ANDROID_KEYSTORE_PATH`、`ANDROID_KEYSTORE_PASSWORD`、`ANDROID_KEY_ALIAS`、`ANDROID_KEY_PASSWORD`，再执行 `make android-release`。`make android-release-smoke` 会在一次性模拟器安装正式包并检查连接页；不要对正在使用的正式客户端运行这个安装检查。工作流与密钥备份约定见 [发布说明](../../docs/releasing.md)。

## 连接与数据

- 默认 HTTPS，校验系统可信证书，不提供跳过 TLS 验证的开关。HTTP 须逐条服务器线路显式允许，且仍受服务端 `https_only` 连接策略约束，见 [服务器线路契约](../../contracts/server-connections.md)；未全局开放明文连接。
- 服务端默认回环监听，手机不能用自己的 `127.0.0.1` 访问另一台服务器。使用可达的 HTTPS 反向代理，客户端不会修改服务器监听或防火墙。
- 普通接口、封面与媒体 Range 请求共用 CookieJar 和同源/路径校验；拒绝重定向。当前服务支持 `X-Wildstring-Client: android`；旧服务仅返回明确的 `client_header_required` 时，在同一地址使用已有 Web 标识重试，认证仍需有效 Cookie。
- 密码只用于本次登录，不落盘。Cookie 由 Android Keystore 管理的 AES-GCM 密钥加密，应用禁止系统备份。401 清理会话并停止受保护播放。
- Room 保存队列条目 ID/曲目 ID、顺序和位置。0.2.0 新增应用级曲库 / 歌词 / 封面 / 最近播放片段缓存，容量可在设置中调整或关闭。0.3.0 另提供完整原音离线副本，未完成下载仍只具有片段缓存的能力；在线播放离线副本前核验权限与文件版本。0.3.1 按服务器隔离缓存及离线内容，切换保留各服内容，退出只清除当前服务器的私密内容，详见下方多服务器说明与 [Android 缓存](../../docs/architecture/android-cache.md)。
- 进程重建后恢复到暂停状态；后台服务仍在时重新连接同一播放器。强制停止、厂商省电策略和断网尾段统计另按真机结果验收，不能以可构建 APK 代替这些验证。

## main 新功能适配（0.2.0）

- 默认原音，设置可选 AAC 128/192/256/320 kbps；FLAC/ALAC 由服务端按实际编码决策，有损源直放，页面显示实际输出。
- Media3 加载线程读取播放决策，保留认证和同源路径约束；转码尾段按 `start_ms` 重新请求，整曲位置用于歌词、系统媒体控件、收听与 Room 恢复点。音质切换保留位置与暂停状态。
- 登录账号可自由输入；设置显示账号和角色、支持改密。退出、改密与登录失效停止播放，换账号隔离私密缓存与队列。
- 播放页可刷新 Web 管理员保存的人工歌词，刷新不重新设置音频源；歌词打点、账号管理及 Host 白名单设置继续使用 Web。
- 旧服务仍可使用默认原音；AAC 与改密需要目标服务实际部署对应新接口。转码繁忙/失败可重试或切换原音。

合成 FLAC、fragmented AAC 及偏移尾段只在测试 APK；生产 APK 不包含样本。适配验证见 CHANGELOG 和 PR 的实际结果；不以模拟器替代真机后台与全部格式验收。

### 扫码登录与登录设备

在平板上填写服务器地址，选择「扫码登录」。在已登录的手机上点主页右上角的「扫一扫」，也可以从「设置 → 账号与安全 → 登录设备」扫码。首次扫码时允许相机权限。二维码在手机上识别，手机只向当前服务器查询请求。核对账号、服务器、目标设备、连接协议和两端的六位数字后再确认。无法使用相机时可用账号和密码登录。

「设置 → 账号与安全 → 登录设备」可以查看本账号的有效会话，单独退出某个其他会话或退出所有其他会话，保留当前登录。扫码取消、拒绝、超时或密码错误会保留同一地址已保存的登录。详见[扫码登录](../../contracts/playback-auth-api.md#扫码登录)和[登录设备](../../contracts/users-and-access.md#登录设备)。

### 多服务器（0.3.1）

设置中的“服务器 / 切换服务器”与“退出登录”分别操作。未登录页面也能管理服务器：添加、选择、修改名称或地址、删除。地址会规范化并去重，不接受内嵌账号、密码、查询参数；省略协议时默认补 `https://`，如需明文 HTTP 需显式填写 `http://` 并确认风险。

每个服务器分别保存加密会话、账号与私密缓存，切换后可继续使用该服务器之前的登录。切换会停止播放、清空当前播放队列、取消在途请求并暂停下载；不会把当前队列自动带到另一服务器。各服务器已完成的离线音乐与缓存分别保留，返回后可以继续使用，未完成下载需要手动继续。退出登录只清除当前服务器的会话与私密数据；删除配置或修改其地址也会清除该配置原有的本地数据，不改服务器上的音乐或账号。

旧版单服务器配置首次启动时自动迁移，保留加密 Cookie、账号、原缓存归属与已有离线索引；播放数据库结构不变。实现分别使用持久文件归属和每次选择都会变化的请求归属，防止 A→B→A 后旧请求写回、改 Cookie 或串用账号。

新增验证包括旧配置/密文与缓存迁移、独立账号和相同歌曲 ID 的完整离线隔离、存储选择的并发保护，以及两个实际 HTTP 测试服务的登录、管理、播放后切换、返回免登录与仅当前服务器退出。测试只使用一次性合成数据。

### 应用更新

连接页的「应用更新」和设置的「关于」共用更新界面。默认频道由已安装版本决定，手动选择会保存在本机。Stable 接收正式版，Beta 还接收 Beta 与 RC，Alpha 再包含 Alpha。启动时会按所选频道定期检查，只提示更高版本并由用户发起下载。下载会验证官方发布资产、SHA-256、应用包名、签名和版本，安装由 Android 系统再次确认。检查使用独立的网络客户端，无需连接音乐服务器或登录账号。调试包仅支持手动检查。

## 0.4.0：助手、草案与站内通知

以下记录 0.4.0 首版接入边界；后续 [0.8.0](../../docs/releases/v0.8.0.md) 与 [0.8.4](../../docs/releases/v0.8.4.md) 收敛了移动端管理入口：有权使用模型的账号从手机顶栏或平板侧栏进入对话。「设置 → 助手偏好与通知」提供用量、记忆、联网检索和通知偏好。**巡检、定时任务计划与模型连接配置在网页端管理**。资料／批量资料／封面／歌词／入库五类候选也提示到网页核对，手机端仅直接确认歌单草案。与网页共用 `/api/v1/agent`，无需在手机配置 MCP 或给应用额外的推送权限。

- 助手支持选择已启用的可用模型连接、多轮对话、恢复历史与删除对话。发送后立即显示处理状态；响应丢失时读取会话结果，不自动重发可能计费的模型请求。未配置模型时保留明确标识的本地找歌回退。
- 草案（0.4.0 首版记录与现行边界）：0.4.0 首版展示当前值、新值、真实歌曲名称、来源依据与版本，当时「批准此版本」和「应用已批准草案」是两个明确操作；0.5.9 起支持按用户整理策略一次接受并应用，现行手机端仅直接确认歌单草案，其余五类候选提示在网页端核对，详见 [Agent 契约](../../contracts/agent-platform.md)。共享元数据仍由服务器校验管理员权限，应用使用稳定幂等键；不会因阅读通知或巡检完成自动修改曲库。
- 站内通知在登录、返回前台、恢复网络和持续前台每五分钟补拉。全量分页从第一页游标继续增量，按 ID／版本合并；游标过期重新全拉。列表读取不标已读，单条已读与快照范围全部已读单独操作，不误读后来到达的结果。
- 巡检与定时计划（0.4.0 首版；0.8.0 起已移至网页端管理）：首版支持在手机启动规则／AI 巡检、查看阶段／问题／诊断编号、取消或恢复及配置定时计划；现行手机端不再提供该操作页，统一在网页端管理。
- 服务器所有者在 Web 管理中心配置模型和联网搜索，并按账号授权。Android 与 Web 共用 AI 用量与每日限额。账号有 AI 权限且服务器已配置搜索时，可在「AI 用量与记忆」允许对话联网检索。
- Telegram 为可选外部渠道：保存目标后显式发送验证码并回填，验证前不接收私人结果；可设置事件、级别、静默时段，查看投递状态。结果未知的投递必须先核对再明确确认重试，站内通知不受外部失败影响。

所有新页面、在途请求和通知同步位置绑定当前服务器与账号；切换后清除界面内容，迟到响应被拒绝。旧服务端缺少新接口时说明需升级至 0.4.0，基础播放与原有功能继续使用。请求错误的 `X-Wildstring-Trace-Id` 经过格式检查后展示为可长按复制的诊断编号。

### Android 系统媒体进度

歌曲时长同时写入标准 `MediaMetadata.durationMs`，覆盖初始／分段 AAC 尚无容器时长时的元数据兜底。有限 AAC 歌曲向会话公开整曲时间轴、绝对进度和 seek 命令，清除不适用的 live 标记；仍只有 `MediaSessionService` 中的一个播放器与会话，不另建通知会话。

`PlatformMediaSessionTest` 使用实际 `android.media.session.MediaController` 验证平台时长、位置、速度、`ACTION_SEEK_TO`、原音／AAC、系统跳转、暂停和 Activity 后台，不以应用界面的数据库兜底代替系统证据。标准平台通过不等于 OPPO／OnePlus 流体云最终视觉已验收：ColorOS 16.0.10 真机的通知栏、锁屏和流体云仍需安装后核对；不冒充网易云包名，不包含未验证的厂商私有 SDK。

自动化只使用合成曲库／模型／Telegram 服务；真实模型、Bot 投递和 ColorOS 真机验收与正式发布状态分别记录，见本版交付说明。

ColorOS 或其他系统媒体进度异常时，可在「设置 → 播放 → 播放诊断」，或当前歌曲操作菜单中打开诊断并复制。诊断直接读取本应用的标准平台会话，无需 USB、Root 或通知读取权限；只包含应用版本、设备厂商／型号／SDK、采样时间、时长／位置／速度／状态／seek 标志、内部时间轴和音质，不含歌曲名称、曲目 ID、服务地址、账号、Cookie 或令牌。可分别在原音和 AAC 播放、暂停后复制，供比较系统收到的状态。


### 发现、每日推荐与库外音乐

每日推荐、找歌和助手使用服务器授权的模型连接，默认选择本地找歌。AI 调用计入账号每日限额和连接的全服预算，按服务器家庭时区的零点重置。所有者可在「账号与安全 → 服务端管理 → 模型联网方式」按连接设置强制直连，其他连接跟随全局代理。发现与推荐模型请求使用不自动重试的客户端，预算不足或连接失败时展示实际降级，保留本地结果。

「每日推荐 → 推荐设置」按账号保存数量、连接和来源：我常听、大家常听、本地探索、很久没听，以及可选 Last.fm 相似／公共榜单／公共标签（最多三个标签）。主列表显示曲目依据与真实来源状态。「收听排行」支持本人／所有用户汇总、时间范围和播放次数／收听时长，直接播放本库曲目；不展示其他用户账号。

「库外推荐」独立展示官方 Last.fm 的外部候选，包含来源、理由、歌名／艺人复制和来源页面。库外条目没有播放按钮；导入后服务端匹配到本库曲目才可播放。可标记想听或不感兴趣，不提供下载器，不抓取资源，也不改动导入目录。新发现不声称近期发行。每账号可开启并设置仅手动或每 1／3／7／14／30 天更新，默认间隔七天，到期后下次读取时更新，不宣称定时后台推送；外部 AI 编排需单独开启并明确选择连接，与助手共用账号额度。外部资料暂不可用时显示状态并保留已有缓存。
