# WildString Go + PostgreSQL 试用

这是全功能迁移的首个可运行切片。现有 Web 构建产物由 Go 提供，业务数据保存在 PostgreSQL。媒体文件由 Go 从独立目录串流。方案与范围见 [Go 与 PostgreSQL 服务端迁移](../docs/plans/go-postgres-migration.md)。

## 已接通

| 范围 | 可用路径 |
| --- | --- |
| 音乐 | 账号和曲库授权，基础曲库创建，网页上传音频、命令行只读文件夹导入，歌曲／艺人／专辑浏览，原音 Range，FLAC／ALAC 到 AAC 及有界转码缓存，收藏，手工和智能歌单，收听事件及版本化的音乐播放快照。 |
| 播客 | RSS 预览、添加和关注，OPML 导入／导出，手动和后台刷新，远端原音 Range，个人下载及共享复用，每节目自动保存偏好，单集收藏、待播和带版本的续听书签。 |
| 书架 | 受限书库、EPUB 与 TXT 上传、文本章节阅读、账号级进度、书签与批注。 |
| 助手与 MCP | 本地关键词搜索、对话历史、个人 OpenAI 兼容 Chat Completions 连接，受曲库权限限制的曲目查询和显式确认的新歌单草案，MCP 的静态凭据及两个只读音乐工具。 |
| 数据源插件 | 所有者导入、配置、启用、试跑、升级、导出和卸载 API v2 ZIP，在线歌词候选经用户确认后落库。沿用 Python 插件 worker。 |
| Google Drive | 所有者 OAuth 连接、音乐文件夹绑定、递归全量同步和经 WildString 服务端转发原音 Range。 |

## 启动

准备 Go（版本见 [go.mod](go.mod)）、PostgreSQL 16、Node 和 FFmpeg（生成合成音频或导入时需要）。为试用版准备一个空数据库，数据库角色需要在该库建表的权限。

在仓库根目录构建现有 Web。

```bash
npm --prefix frontend/web ci
npm --prefix frontend/web run build
```

从本机终端设置 `WILDSTRING_POSTGRES_DSN`、`WILDSTRING_ADMIN_PASSWORD` 和 `WILDSTRING_PREVIEW_LISTENER_PASSWORD`。将 `WILDSTRING_GO_MEDIA_DIR` 指向独立的媒体目录。三项凭据从本地环境文件载入。

```bash
cd backend-go
go build -o /tmp/wildstring-go .
/tmp/wildstring-go seed-preview
/tmp/wildstring-go
```

打开 [本地试用页](http://127.0.0.1:18791)。合成账号 `admin` 能访问两套曲库，`listener` 只能访问合成公共曲库。播客页提供「合成电台」。初次启动也可以仅设置管理员密码，随后用管理员创建测试曲库与账号。

导入本地测试音乐时，用已经创建的曲库 ID 和本地源目录。导入工具只读源文件，并把媒体内容复制到独立托管目录。同一曲库、源目录和相对路径得到同一曲目 ID。

```bash
/tmp/wildstring-go import-music demo-public /absolute/path/to/test-music
```

## 插件运行环境

Go 进程调用现有 Python worker 执行已启用的插件。在 Python 3.12 环境中准备原后端插件依赖后，将 `WILDSTRING_GO_PLUGIN_PYTHON` 指向该解释器。源码运行时，将 `WILDSTRING_GO_PLUGIN_PYTHONPATH` 指向本仓库的 `backend/src`。随包依赖另按各插件要求准备。插件凭据、Drive OAuth 凭据和模型密钥使用媒体目录中的私有子目录，原始插件 ZIP 的导出不包含这些配置。

## 兼容范围

当前交付按空 PostgreSQL 新装验收，SQLite 历史数据导入另行处理。待补的主要能力包括完整曲库整理和元数据管理、播客目录检索与资源回收、有声书及配对、共享模型连接、其他模型协议和助手断线恢复、MCP OAuth 与其余工具、插件元数据和批量歌词任务，以及 Drive 书库、增量同步和远端转码。未移植的操作可能返回 501。

## 自检

- 使用空 PostgreSQL 的 Go 集成测试覆盖账号和权限、AAC、智能歌单、RSS、OPML、下载复用、书目阅读、插件执行和歌词确认。
- 模型和 Google Drive 以本地模拟提供方完成测试。模型工具仅返回有权访问的曲目，Drive 覆盖 OAuth、递归同步和原音 Range。
- 现有 Web 在 Chromium 实际完成音乐播放、拖动进度、RSS 添加后播放及通过阅读链接打开已上传的 TXT。对照查看了桌面浅深主题和 390px 音乐列表。
- 合成媒体重复导入时只保留一条曲目，导入源的 SHA-256 保持一致。仓库 `make check` 通过，原项目全量 CI 和 Android 设备回归另行验证。

可以通过 `go test ./...` 运行纯 Go 检查。集成测试请使用隔离的空 PostgreSQL，将 `WILDSTRING_TEST_POSTGRES_DSN`、`WILDSTRING_BOOK_TEST_DSN`、`WILDSTRING_DRIVE_TEST_DSN` 指向试验库，并设置 `WILDSTRING_TEST_PLUGIN_PYTHON`。Drive 和书架测试会创建合成数据，使用专用数据库。
