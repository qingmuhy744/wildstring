# WildString Go + PostgreSQL 试用

这是全功能迁移的首个可运行切片。现有 Web 构建产物由 Go 提供，业务数据保存在 PostgreSQL。媒体文件由 Go 从独立目录串流。方案与范围见 [Go 与 PostgreSQL 服务端迁移](../docs/plans/go-postgres-migration.md)。

## 已接通

- 账号登录和退出、持久会话、独立库授权、账号管理与修改个人资料和语言偏好。
- 歌曲、艺人和专辑浏览，中文搜索、分页、基础分组索引、原音和 HTTP Range 播放、普通 LRC 歌词。
- 按账号保存收藏、手工歌单、收听统计和版本化的跨设备音乐队列快照。
- 导入文件夹里的受支持音频，使用 FFprobe 读取基础标签，复制到托管目录并识别简单 LRC 或纯文本歌词。
- 本地合成播客的节目和单集浏览、串流、跟随、单集收藏、待播队列、带版本的进度与续听偏好。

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

## 兼容范围

未移植的 API 会返回 501。当前定义的 PostgreSQL schema 用于试用数据。SQLite 老实例导入、现有插件、AI/MCP 和草案、书架、Drive、转码缓存、完整的媒体标签和排序兼容、后台刷新与缓存、智能歌单仍待迁移。合成播客覆盖本地音频，RSS 接入、共享节目策略、下载和清理仍待迁移。此版本适用于隔离验收环境。

## 首批自检

- Go 构建和静态检查通过。现有 Web 通过 TypeScript 检查并完成构建。
- Chromium 使用两个合成账号中的听众账号，完成登录、中文搜索、原音播放、拖动进度和本地播客播放。查看了桌面浅深主题、播客页面和 390px 音乐列表。
- 真实 HTTP 检查覆盖账号和曲库隔离、版本冲突、Range、收藏、手工歌单、收听事件、播客收藏和待播队列。重启 Go 和 PostgreSQL 后，已有会话、收藏、快照和书签保持可读。
- 合成媒体在独立数据库重复导入，核对仅保留一条记录，原文件和歌词的 SHA-256 保持一致。
- 以上是针对已迁移路径的验收。现有全量 CI 和 Android 设备回归尚未执行。
