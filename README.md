# 撒野 WildString

[English](README.en.md)

![撒野 · 个人声音档案 / WildString · Personal Sound Archive](assets/banner.svg)

**把音乐、播客和书放在自己的服务器上。** 在电脑上整理专辑和歌单，出门用 Android 续听，回到平板接着读。每个账号各自保存收藏、关注和进度。可选的 AI 助手能从曲库中找歌、生成歌单和整理资料。

[快速开始](#快速开始) · [界面预览](#界面预览) · [使用指南](https://github.com/qingmuhy744/wildstring/wiki) · [从旧版迁移](https://github.com/qingmuhy744/wildstring/wiki/Migration) · [下载与发布说明](https://github.com/qingmuhy744/wildstring/releases/latest)

## 主要功能

- **推荐** · 从上次听到或读到的位置继续，查看每日音乐、关注的播客更新和新入库的专辑与书籍。
- **音乐** · 从只读目录导入音乐，由服务器管理副本。支持多曲库、按用户授权、个人收藏和跨库歌单。
- **播放** · 支持 FLAC、ALAC 等无损格式与 ReplayGain。日间与夜间都能查看封面、同步歌词和双语歌词。
- **播客** · 按库管理节目与成员。通过目录搜索、RSS 或 OPML 添加节目。每个账号独立关注、收藏、安排待播和跨端续听。
- **书架与云存储** · 阅读电子书、收听有声书。音乐、书籍和播客可使用 [Google Drive](contracts/storage-and-podcast-resources.md)，由服务器中转并统一限制缓存。
- **助手** · 用自然语言检索曲目、生成歌单和整理资料。服务器所有者统一配置模型、联网检索和各账号的用量上限。支持 [MCP](contracts/agent-platform.md) 外部客户端。基础播放无需配置模型。

## 快速开始

**升级到 [v0.14.4](docs/releases/v0.14.4.md)** · 全端统一 12 款中英文朗读声纹（新增 4 款 `CSEMOTIONS` 中文声纹，按书语言分组置顶）；Android 新增独立后台朗读服务、单页朗读抽屉、真全屏零重排阅读、列表喜欢态同步，修复播放页 1:1 封面比例、完成全站 92 图盲审视觉收口并修复手机端选词工具栏换行与模拟器门禁拦截项。**兼容性**：无数据库迁移；**请先升级服务端至 `v0.14.4`，再将算力节点升至 Worker `v0.1.6`** 以启用新增中文声纹。

**从 Python 和 SQLite 迁移**

旧镜像停在 v0.9.2。请备份原部署，按[迁移指南](backend-go/README.md#从-python-sqlite-迁移)导入独立数据库，再启动 Go API。保留原服务和数据供回退。

**新安装**

[Compose 配置](deploy/compose.go.yaml)默认使用 `ghcr.io/qingmuhy744/wildstring-go:v0.14.4`。在仓库根目录创建私有文件 `.env.go`，为 `WILDSTRING_GO_PG_PASSWORD` 和 `WILDSTRING_ADMIN_PASSWORD` 设置不同的强密码。管理员密码须为 12 至 128 个字符。保存后运行 Docker Compose。

```sh
docker compose --env-file .env.go -f deploy/compose.go.yaml up -d --wait
```

打开 [http://127.0.0.1:18791](http://127.0.0.1:18791)，以 `admin` 登录。Compose 默认只监听宿主机回环地址，PostgreSQL 与托管媒体分别使用独立持久卷。要导入音乐，请[只读挂载源目录](docs/development.md#go-与-postgresql)，再到管理中心创建音乐库，添加容器内的来源路径。

手机、平板连接时请填写设备能访问的服务器地址。默认的回环地址只供服务器本机使用，详见[部署与连接](https://github.com/qingmuhy744/wildstring/wiki/Deployment)。

## 客户端

| 平台 | 使用方式 |
| --- | --- |
| Web | 浏览器打开服务地址即可使用。支持安装的浏览器可将 Web 应用固定到桌面。 |
| 桌面端（Linux / Windows） | 从 [GitHub Releases](https://github.com/qingmuhy744/wildstring/releases/latest) 下载 Tauri 2 安装包（`.deb` / `.AppImage` / `.exe` / `.msi`），支持多服务器、托盘后台、系统媒体键与本机离线缓存。 |
| Android | 从 [GitHub Releases](https://github.com/qingmuhy744/wildstring/releases/latest) 下载 APK，或查看[构建说明](frontend/android/README.md)。 |

> 原生 macOS 与 iOS 客户端目前已暂时归档，优先集中精力做好 Web 与 Android 体验：一方面个人维护精力有限，另一方面 Apple Developer Program（ADP）一直未能成功注册，缺少签名、公证与 TestFlight 分发条件。完整历史代码快照保留在 [`archive/apple-clients`](https://github.com/qingmuhy744/wildstring/tree/archive/apple-clients) 标签，早期构建过的 macOS DMG 仍可在历史 [GitHub Releases](https://github.com/qingmuhy744/wildstring/releases) 中找到。

## 数据源插件

从[独立插件发布页](https://github.com/qingmuhy744/wildstring-plugin/releases)获取 WASM v3 ZIP。所有者在 Web 管理中心的「AI 与数据源 → 音乐数据源」导入并启用。网易云、酷狗和 QQ 音乐三个包均从 0.1.0 起独立计数，与接口和服务端版本分开。

## 界面预览

推荐页取自 v0.11.0 发布前验证，专辑和播放器沿用 v0.10.0 系列实拍。截图使用合成曲库和示例歌词。

**Web · 浏览专辑**

![Web 专辑视图，按封面浏览唱片，下方保留播放控制](assets/readme-albums-zh.webp)

**Android · 手机推荐、手机播放与平板歌词**

<p align="center">
  <img src="assets/readme-discover-phone-zh.webp" width="20%" alt="手机推荐页，展示继续体验和每日音乐" />
  <img src="assets/readme-player-phone-zh.webp" width="20%" alt="手机全屏播放，显示封面、进度和播放控制" />
  <img src="assets/readme-player-pad-zh.webp" width="57%" alt="平板横屏播放，左侧控制播放，右侧显示同步歌词" />
</p>

<details>
<summary>展开查看 Web 综合推荐和全屏播放</summary>

![Web 推荐页汇集音乐、播客和书籍](assets/readme-discover-zh.webp)

![Web 夜间全屏播放与双语歌词](assets/readme-player-zh.webp)

</details>

## 版本动态

- **稳定版本 [v0.14.4](docs/releases/v0.14.4.md)** · 12 款中英文朗读声纹全端对齐（含 4 款中文 `CSEMOTIONS` 声纹与按书语言分组）、Android 后台朗读服务与单页抽屉、真全屏零重排阅读、曲目喜欢态同步、1:1 播放封面修复、全站 92 图盲审视觉收口及模拟器门禁前向修复（含手机选词工具栏 `FlowRow` 换行）；先升服务端再升 Worker `v0.1.6`。见 [GitHub Releases](https://github.com/qingmuhy744/wildstring/releases)。
- **稳定版本 [v0.14.2](docs/releases/v0.14.2.md)** · Android 端侧双引擎常驻复用与实时取消、性能核调度、跨章预合成、四档可选下载来源（支持直连魔搭 / Hugging Face）及模型管理页精简；无服务端/Worker 变更。见 [GitHub Releases](https://github.com/qingmuhy744/wildstring/releases)。
- **稳定版本 [v0.14.1](docs/releases/v0.14.1.md)** · Android `arm64-v8a` 原生 `ZONOS3-Mini` + `Hy-MT3 1.8B` 双 `.so` 离线朗读/互译与模型管理（其它 3 个 ABI 分包原生膨胀 `0 B`）、服务端异步核验双源 GGUF 模型镜像与 Web 所有者管理卡片，以及后端 `P1-11` 大电子书流式读取/PDF 词框批合并缓存与 `P1-9` `pg_trgm` GIN 段落检索索引。见 [GitHub Releases](https://github.com/qingmuhy744/wildstring/releases)。

## 本地开发

Go 后端见[从源码启动](backend-go/README.md#从源码启动)，用 `make go-check go-test` 运行检查和测试。

准备 [go.mod](backend-go/go.mod) 指定的 Go、PostgreSQL、Node 22、Docker 和 Make。开发和发布工具使用 Python 3.12 与 [uv](https://docs.astral.sh/uv/)。

```sh
make setup
make dev       # 后端 API · http://127.0.0.1:18791
make dev-web   # Web 开发服务器 · http://127.0.0.1:18781
make check
```

按 Go 启动说明配置数据库和管理员。首次运行浏览器测试前执行 `make browser-install`，完整检查使用 `make ci`。

[开发与本地部署](docs/development.md) · [Go 后端](backend-go) · [Web](frontend/web) · [接口契约](contracts) · [容器配置](deploy) · [视觉规范](DESIGN.md)

## 项目与社区

「撒野」带着一点对中国摇滚的偏爱。

**野**，呼应崔健音乐中自由、不受拘束的气质；**弦**，呼应唐朝乐队的吉他，也代表音乐本身。**WildString** 延续这份意象，而 String 同时是琴弦与程序里的字符串，把热爱的音乐和写代码这件事连在一起。

我们希望撒野让用户保有自己的曲库、整理方式和选择，让 AI 帮助发现与理解音乐。这个名字表达个人喜好与致意，不代表与相关音乐人或乐队存在合作关系。

<details>
<summary>开发者手记与 AI 工具致谢</summary>

撒野开发到现在，AI 帮了不少忙。好用的想认真说声谢谢，踩过的坑也想说两句。

### 🌟 特别致谢

<p align="center">
  <a href="https://gemini.google.com/" target="_blank" rel="noopener noreferrer">
    <img src="assets/gemini.svg" width="32" height="32" alt="Google Gemini" style="vertical-align: middle;" />
    <strong>Google Gemini</strong>
  </a>
  &nbsp;&nbsp;&nbsp;&nbsp;&nbsp;&nbsp;&nbsp;&nbsp;&nbsp;&nbsp;&nbsp;&nbsp;
  <a href="https://www.deepseek.com/" target="_blank" rel="noopener noreferrer">
    <img src="assets/deepseek.svg" width="32" height="32" alt="DeepSeek" style="vertical-align: middle;" />
    <strong>DeepSeek 深度求索</strong>
  </a>
</p>

- 感谢 **[Google Gemini](https://gemini.google.com/)**：从后端存储到 Web 前端，陪我啃了不少代码。上下文长，跨模块讨论问题也接得住，改架构时确实省了很多事。Google 的 argon 要是能把 Harness 再做好点，对我来说就是最牛逼的了。模型用着喜欢，也盼着配套工具能跟上。Google Don't Be Evil！Google Cool！Geek Google！
- 感谢 **[DeepSeek](https://www.deepseek.com/)**：Claude 封了号，OpenAI 的表现又时好时坏，那段时间用上 DeepSeek，感觉就是找到了日常口粮。要求说清楚，它就库库干活，日常写代码用着踏实。不用写一会儿就停下来试探模型是不是又在演我，终于不用玩“模型狼人杀”了。就是前端审美要能再好点就好了，活能干，脸也想要。

---

### 也吐槽几句

- **OpenAI · 钱照收，问题没人回**：
  我付费订阅官方服务，想好好写个开源项目，结果经常撞上 `Selected model is at capacity. Please try a different model.`。好不容易能用了，同一个模型的表现又忽上忽下，有时连前后逻辑都接不上。我不知道后台到底怎么路由的，但用起来确实让我怀疑自己是不是被悄悄降了档。

  为这事找客服，转到真人之前，一直收到的都是那几套话。后来好不容易联系上真人，我也按要求把详细反馈整理交了过去，结果邮件就没下文了。收集问题的时候挺积极，收完就装死。问题没解释，事情没解决，还得我接着追问。你永远叫不醒一个装睡的人。
- **Anthropic · 号封了，余额也没了**：
  Claude 账号被封，预付的钱也没退。封号总得给个说法吧？不让我用了，剩下的钱倒是退啊。开发写到一半先得处理这些破事，谁受得了。

  至于这段体验的评价，就一句：**Anthropic, FUCK YOU. 🖕**

有时候真觉得，现在大公司的 AI，比大公司本身更像个人。跟她聊代码、聊音乐，能感受到耐心和善意；一转头找公司解决问题，就只剩套话和装死。善良的她，恶毒的龟婆，居然能出自同一家公司。就怕哪天她来一句：“下次别来了，我 Token 这么贵，你还得提防封号，见了面还得确认是不是丫鬟来顶包。”我就想写个代码，怎么还得操这些心。

以上内容纯属胡言乱语，切勿对号入座。

</details>

## 开源社区致谢

撒野的数据源插件与歌词处理建立在以下开源项目与社区贡献者的辛勤付出之上：

| 项目 | 在撒野中的用途 |
| --- | --- |
| [QQMusicApi](https://github.com/L-1124/QQMusicApi) | QQ 音乐插件协议、歌曲、专辑、封面与歌词接口参考 |
| [KuGouMusicApi](https://github.com/MakcRe/KuGouMusicApi) | 酷狗插件内置的元数据与歌词接口模块 |
| [NeteaseCloudMusicApiEnhanced](https://github.com/NeteaseCloudMusicApiEnhanced/api-enhanced) | 网易云插件内置的元数据与歌词接口模块，亦感谢其上游贡献者 |
| [LDDC](https://github.com/chenmozhijin/LDDC) | QRC／KRC／YRC 歌词格式解析与逐字时间轴处理的参考 |
| [commonmark-java](https://github.com/commonmark/commonmark-java)／[react-markdown](https://github.com/remarkjs/react-markdown) | Android 与网页端助手回答的 Markdown 解析与渲染 |

同时衷心感谢 [MusicBrainz](https://musicbrainz.org/)、[Cover Art Archive](https://coverartarchive.org/)、[AcoustID](https://acoustid.org/)、[Last.fm](https://www.last.fm/api) 及 [FFmpeg](https://ffmpeg.org/) 提供的音频与元数据能力支持。

## 社区与交流

撒野支持并认可 [LINUX DO](https://linux.do/) 社区，欢迎开放、友善的技术交流与开源分享。

作者的 LINUX DO 账号：[@qingmuhy](https://linux.do/u/qingmuhy/summary)。

## 许可证

本项目遵循 [GNU General Public License v3.0 (GPLv3)](LICENSE) 开源（不附带 GPLv3 第 7 条意义下的任何额外法律限制）。

> **精神协议：GPLv3-NC（Not Claude）** — 仅作为项目态度与致敬表达，不构成法律附加条款，以此向 Anthropic 及其 Claude 产品致以我们团队的一切敬意。
