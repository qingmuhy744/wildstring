# WildString Go + PostgreSQL 试用

Go 服务提供现有 Web、Android 和 MCP 客户端使用的接口。PostgreSQL 存放业务数据，媒体文件存放在独立持久目录。本分支以空 PostgreSQL 新装为范围，旧 SQLite 数据导入另行处理。参见 [迁移方案](../docs/plans/go-postgres-migration.md)。

| 模块 | 新装使用路径 |
| --- | --- |
| 音乐 | 曲库和账号授权、自动与手工导入、托管目录迁移、CUE／WAV 无损转 FLAC、元数据与歌词编辑、封面、文件整理和回收站、原音和 AAC、个人增益、收藏、歌单、听歌记录及推荐。 |
| 播客 | 目录检索、RSS 和 OPML、关注与后台刷新、发布者管理、远端播放、下载复用、收藏、队列、跨端进度和资源回收。 |
| 书架 | EPUB、TXT 和有声书导入，章节读取与播放、书签、批注、进度、系列与配对整理、待确认文本、元数据草案和书库文件迁移。 |
| 助手与 MCP | 本地检索、模型连接、流式运行及恢复、联网检索、巡检和调度、草案审批与撤销、个人记忆、站内通知与 Telegram、OAuth 和个人令牌。 |
| 外部数据源 | API v2 ZIP 插件、MusicBrainz、Cover Art Archive、AcoustID、Last.fm 绑定和 scrobble、Google Drive 音乐与书库同步、分页诊断和固定提供方网络探测。 |

## 用 Docker 启动

在仓库根目录创建私有环境文件 `.env.go-preview`，为 `WILDSTRING_GO_PG_PASSWORD` 和 `WILDSTRING_ADMIN_PASSWORD` 设置独立值。可选的 `WILDSTRING_PREVIEW_LISTENER_PASSWORD` 用于合成听众账号。Compose 默认绑定 `127.0.0.1:18791`，也可从环境文件设置 `WILDSTRING_GO_PORT`。

```bash
docker compose --env-file .env.go-preview -f deploy/compose.go-preview.yaml up -d --build --wait
curl --fail http://127.0.0.1:18791/health/ready
```

打开 [本地 Go 试用页](http://127.0.0.1:18791)，以 `admin` 登录。可在独立环境中添加一套合成音乐和播客。

```bash
docker compose --env-file .env.go-preview -f deploy/compose.go-preview.yaml exec api wildstring-go seed-preview
```

合成听众 `listener` 只能访问合成公共曲库。主机测试媒体可通过单独的 Compose 覆盖文件只读挂载到 `/import`，再在管理中心把容器内路径添加为来源。媒体和 PostgreSQL 使用不同持久卷。

备份时停止 `api`，通过 PostgreSQL 容器的 `pg_dump --format=custom --no-owner` 导出数据库，同时用 `tar --format=pax` 归档媒体卷。PAX 保留播放校验依赖的纳秒级文件时间。恢复时将两份归档写入同一个新 Compose 项目的空卷，先执行 `pg_restore --exit-on-error --no-owner`，再启动 `api`。私有凭据同媒体卷存放，备份应继承私有权限。

## 从源码启动

准备 Go（版本见 [go.mod](go.mod)）、PostgreSQL、Node 和 FFmpeg。为服务准备一个独立空数据库，数据库角色需要在该库建表的权限。

```bash
npm --prefix frontend/web ci
npm --prefix frontend/web run build
cd backend-go
go build -o /tmp/wildstring-go .
```

从私有环境文件加载 `WILDSTRING_POSTGRES_DSN` 和 `WILDSTRING_ADMIN_PASSWORD`，将 `WILDSTRING_GO_MEDIA_DIR` 指向试用媒体目录。可先运行 `/tmp/wildstring-go seed-preview`，再运行 `/tmp/wildstring-go`。命令行也可以将只读来源中的音乐导入已创建的曲库。

```bash
/tmp/wildstring-go import-music demo-public /absolute/path/to/test-music
```

## 从 Python SQLite 迁移

可用 `import-sqlite` 子命令将 Python WildString 的 SQLite 数据库（schema 86 或 87）及托管媒体迁入 Go PostgreSQL。源库以只读方式打开，不会修改源数据；若复制 `.sqlite3` 文件迁移，请先停止 Python 服务或执行 `PRAGMA wal_checkpoint(TRUNCATE)`，或一并复制 `-wal`/`-shm` 文件。

```bash
/tmp/wildstring-go import-sqlite \
  --sqlite /path/to/data/wildstring.sqlite3 \
  --data-dir /path/to/data \
  --media-dir /path/to/go-media \
  --dry-run
```

确认报告中的表行数与媒体统计后，去掉 `--dry-run` 执行实际迁移。可按需添加：

- `--force`：允许向非空 PostgreSQL 目标库写入或幂等合并（默认拒绝非空目标）。
- `--hardlink`：优先对托管媒体创建硬链接（跨文件系统时自动回退为复制）。

迁移按域独立事务执行并输出进度与源／目标行数对比报告：保留用户原有 scrypt 密码哈希（Go 可直接登录验证）、主动丢弃活跃 `sessions`；保留曲目 ID 并重映射音频与封面路径；迁移歌单（排除虚拟 favorites 歌单）、听歌记录、编辑历史、播客、书架（含阅读／听书进度、书签、批注、PDF 笔迹与 schema 87 的笔记与设置）、助手数据（连接密钥文件复制到 Go 密钥目录，Telegram 目标密钥转换为 Go JSON 格式）、提供方与插件设置。

API v2 ZIP 插件沿用原 Python worker。源码运行时，将 `WILDSTRING_GO_PLUGIN_PYTHON` 指向安装了后端依赖的 Python 3.12，将 `WILDSTRING_GO_PLUGIN_PYTHONPATH` 指向本仓库的 `backend/src`。Compose 镜像已包含兼容运行环境。

## 验收入口

```bash
make go-check
make go-test GO_TEST_FLAGS='-count=1 -race'
```

运行 PostgreSQL 集成测试时，将 `WILDSTRING_TEST_POSTGRES_DSN`、`WILDSTRING_BOOK_TEST_DSN` 和 `WILDSTRING_DRIVE_TEST_DSN` 指向独立试验数据库，并设置 `WILDSTRING_TEST_PLUGIN_PYTHON`。集成测试使用合成媒体，部分用例会在独立库内创建专用 schema。外部集成使用协议兼容的模拟提供方，真实账户的授权另行验证。
