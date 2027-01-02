# WildString Go + PostgreSQL

Go 服务提供现有 Web、Android 和 MCP 客户端使用的接口。PostgreSQL 存放业务数据，媒体文件存放在独立持久目录。可以新装，也可以[导入已有 SQLite 数据](#从-python-sqlite-迁移)。

| 模块 | 新装使用路径 |
| --- | --- |
| 音乐 | 曲库和账号授权、自动与手工导入、托管目录迁移、CUE／WAV 无损转 FLAC、元数据与歌词编辑、封面、文件整理和回收站、原音和 AAC、个人增益、收藏、歌单、听歌记录及推荐。 |
| 播客 | 目录检索、RSS 和 OPML、关注与后台刷新、发布者管理、远端播放、下载复用、收藏、队列、跨端进度和资源回收。 |
| 书架 | EPUB、TXT 和有声书导入，章节读取与播放、书签、批注、字体、阅读问答、逐章历史、进度、系列与配对整理、待确认文本、元数据草案和书库文件迁移。 |
| 助手与 MCP | 本地检索、服务器模型和按账号授权、流式运行及恢复、联网检索、巡检和调度、草案审批与撤销、个人记忆、站内通知与 Telegram、OAuth 和个人令牌。 |
| 外部数据源 | [WASM v3 数据源插件](../contracts/plugin-abi-v3.md)、MusicBrainz、Cover Art Archive、AcoustID、Last.fm 绑定和 scrobble、[Google Drive 音乐、书籍和播客存储](../contracts/storage-and-podcast-resources.md)、分页诊断和固定提供方网络探测。 |

## 用 Docker 新装

在仓库根目录创建仅自己可读的 `.env.go`，设置独立的 `WILDSTRING_GO_PG_PASSWORD` 和 `WILDSTRING_ADMIN_PASSWORD`。后者用于首次创建 `admin`，须为 12 至 128 个字符。若要迁移 SQLite，先按[迁移步骤](#从-python-sqlite-迁移)操作，跳过新装。

[Compose 文件](../deploy/compose.go.yaml)默认使用 `ghcr.io/qingmuhy744/wildstring-go:v0.14.3` 和 `pgvector/pgvector:pg16`。数据库须安装 pgvector，初始化角色需要有权创建 `vector` 和内置 `pg_trgm` 扩展。升级前备份并先更换数据库镜像。参见[检索与授权](../docs/architecture/book-search.md)。如使用镜像站，在 `.env.go` 中分别将 `WILDSTRING_GO_IMAGE` 和 `WILDSTRING_GO_PG_IMAGE` 设为带标签或摘要的完整镜像地址。私有镜像需先用 `docker login` 登录相应仓库。Compose 默认仅监听 `127.0.0.1:18791`，可用 `WILDSTRING_GO_PORT` 修改端口。

```bash
docker compose --env-file .env.go -f deploy/compose.go.yaml up -d --wait
curl --fail http://127.0.0.1:18791/health/ready
```

打开 [本地 Web](http://127.0.0.1:18791)，以 `admin` 登录。完成初始化后可移除 `WILDSTRING_ADMIN_PASSWORD` 并重新执行 `up`，已有账号的密码不会改变。若入口只允许 HTTPS，配置好反向代理后将 `WILDSTRING_COOKIE_SECURE` 设为 `true`。主机上的导入源用 Compose 覆盖文件只读挂载到 `/import`，在管理中心添加容器内路径。

### 备份与回退

媒体和 PostgreSQL 使用独立持久卷。升级前记录两个镜像的版本和摘要，保留原镜像及私有配置。要自行构建，可在仓库根目录执行 `docker build -f deploy/Dockerfile.go -t wildstring-go:local .` 并设置 `WILDSTRING_GO_IMAGE=wildstring-go:local`。

备份时停止 `api`，通过 PostgreSQL 容器的 `pg_dump --format=custom --no-owner` 导出数据库，同时用 `tar --format=pax` 归档媒体卷。PAX 保留播放校验依赖的纳秒级文件时间。媒体卷内的 `cache/` 目录（封面缩略图、PDF 文本缓存、电子书 TTS 音频缓存、转码缓存）可按需重建，备份时可排除（例如 `tar --exclude='cache/*'`）。恢复时将两份归档写入同一个新 Compose 项目的空卷，先执行 `pg_restore --exit-on-error --no-owner`，再启动 `api`。私有凭据同媒体卷存放，备份应继承私有权限。需要回退时先停止新版，使用原镜像及与它匹配的备份恢复，验证后再切换入口。

升级 AI 配置前保留上述备份。系统只保留原本由服务器所有者创建的实例模型、共享开关和连接总用量。个人模型、旧检索配置、个人端点策略与检索缓存会从数据库移除，原密钥文件不会自动删除或重新关联。已有会话和消息保留。所有者应重新配置独立检索服务，并逐一为普通成员[授权和分配额度](../contracts/agent-platform.md#账号授权与用量)。普通成员默认停用 AI，联网检索需本人开启。

## 从源码启动

准备 Go（版本见 [go.mod](go.mod)）、PostgreSQL、Node 22、FFmpeg、fpcalc 和 Poppler 工具。为服务准备一个独立空数据库，数据库角色需要在该库建表的权限。

```bash
npm --prefix frontend/web ci
npm --prefix frontend/web run build
cd backend-go
go build -o /tmp/wildstring-go .
```

从私有环境文件加载 `WILDSTRING_POSTGRES_DSN` 和 `WILDSTRING_ADMIN_PASSWORD`，将 `WILDSTRING_GO_MEDIA_DIR` 指向独立媒体目录。在 `backend-go` 下运行 `/tmp/wildstring-go`。命令行也可以将只读来源中的音乐导入已创建的曲库。

```bash
/tmp/wildstring-go import-music demo-public /absolute/path/to/test-music
```

## 从 Python SQLite 迁移

`import-sqlite` 支持 Python SQLite 86、87、88 和 89。导入前准备独立 PostgreSQL 空库与独立媒体目录。先启动 PostgreSQL，确认目标数据库没有用户和曲库。保留原有账号，移除 `WILDSTRING_ADMIN_PASSWORD`，导入前不要启动应用服务或写入测试数据。使用 Compose 时先仅运行 `docker compose --env-file .env.go -f deploy/compose.go.yaml up -d --wait postgres`。

1. 正式切换前停止写入和 Worker，等待任务结束，备份数据目录、托管媒体与私有配置。在线演练可使用 SQLite Backup API 获取一致的数据库副本，仍需单独保存同一时间的媒体和章节缓存。WAL 模式下不要直接复制仍在写入的单个主文件。
2. 按原容器的绝对路径只读挂载源曲库、导入源、播客和书库。`--data-dir` 指向保留 `trash`、`intake`、`book_cache`、字体和连接密钥的 Python 数据目录。`--sqlite` 可以指向独立的 SQLite 快照。设置 `WILDSTRING_GO_MEDIA_DIR` 或 `WILDSTRING_DATA_DIR`，让导入与服务启动使用同一媒体根目录。
3. 先预检。这个命令不连接 PostgreSQL，也不创建媒体文件。检查缺失文件、跳过条目和版本提示。缺少必需原件时，按报告的目标相对路径或条目标识核对源挂载。预检只检查文件，不连接数据库验证草案关系。

```bash
/tmp/wildstring-go import-sqlite \
  --sqlite /snapshot/wildstring.sqlite3 \
  --data-dir /data \
  --media-dir /go-data/media \
  --dry-run
```

4. 设置目标 `WILDSTRING_POSTGRES_DSN`，去掉 `--dry-run` 后执行导入。导入会初始化表结构，业务数据在一个事务内提交。文件先写入同目录临时文件再改名。数据库失败会回滚业务数据，之前已复制的文件和表结构会保留。优先用空目标重试。
5. 在隔离环境核对账号、库权限、歌曲和节目标识、历史与进度、逐字稿与识别笔记、书籍章节、曲目和有声书的 Range 播放。核对导入源绑定再开启扫描。保留原库及媒体，验收后再切换入口。回退时停止 Go 服务，恢复原入口和 Python 数据。切换后的新写入不会自动回到 SQLite。

可选参数按需要使用。

- `--reuse-staged-media` 仅用于同一份快照在专用目录的重试。按目标路径和文件大小复用已完成的拷贝，不校验内容摘要，不能用于不同快照间的增量更新。
- `--hardlink` 尝试使用硬链接。硬链接共享文件内容，独立演练和可回退的迁移使用默认复制。
- `--force` 允许写入非空目标。仅用于可丢弃的测试库，各表的冲突处理不同，不保证增量合并。

### 升级影响

- 保留账号、密码摘要、MCP 授权和 Worker 库授权。原 Web 与移动端登录会话不导入，需要重新登录。已失效或撤销的凭据不会因此恢复。
- 保留用户音乐修正、歌词和已选候选、联网资料已查询标记、反馈、封面、播放记录、书籍正文和逐章历史、Google Ink 和识别笔记、转写任务及原始和校订逐字稿。导入时不调用外部服务。
- 迁移活动回收站、旁挂歌词、音乐库自动发现规则和暂存的待整理内容。已解绑来源的待办列入跳过清单。保留开启监控的来源路径，切换前确认容器仍能按原路径读取。未启用自动发现的库需手动触发扫描。
- Drive 音乐库保留远端文件和曲目的关联，无需下载整库。缺客户端密钥时预检失败，缺授权令牌时切换后需要重新授权。先核对一首远程曲目的播放、收藏和首次增量同步。
- 播客保留目录过滤、待播顺序、节目级规则与自动更新调度。助手保留个人偏好和巡检进度，中断的巡检需确认授权后手动恢复。重新生成预览的草案需重新确认，缺少原候选或撤销材料的条目请核对导入报告和原备份。
- 保留助手草案、消息、阅读范围、通知和审核记录。仅导入所有者创建的实例模型、其密钥和每日用量总数。个人模型与检索密钥不复制。已删除连接的账目、临时授权码、旧任务日志、外部缓存和提供方发送队列保留在原备份。切换前先处理待发送记录。
- 旧 Python v2 插件保持禁用，需通过管理页更新为兼容的 WASM v3 包并按需启用。参见 [打包说明](https://github.com/qingmuhy744/wildstring-plugin#开发)。Go 服务不调用 Python 运行这些插件。

### 已使用 PostgreSQL 的实例

直接升级 Go 服务。启动时会转换能够识别的旧版待播规则和巡检结果，补全缺失的连载初始规则和 RSS 调度。

首次启动前挂载原托管媒体目录。升级会核对已应用的封面草案。独立选图可在站内撤销。随资料批次应用的封面只随整批撤销，要求原批次及对应封面草案、版本和图片均可核对。缺少撤销材料时保留历史，不会只撤销其中一项。

从 SQLite 导入时还会按摘要核对旧数据目录的 `artwork` 和曲目所在专辑的 `.wildstring/covers/<摘要>.jpg`、`.wildstring/cover.jpg`。独立封面与资料批次的转换或跳过数分别见 `cover_draft_snapshots` 和 `music_draft_previews`。待审或已批准的带图批次从原备份重新核对来源和图片，核对成功后生成预览并等待重新确认。缺少原始候选、图片或版本不符时，需重新选择。仅升级已有 PostgreSQL 无法重建未迁入的候选。当前选图、专辑编辑历史引用的图片及必需媒体原件仍需齐全，否则导入事务回滚。

已经丢失的媒体、被覆盖的偏好和未迁入的草案材料无法凭空恢复。请在独立空库重新导入原始备份进行比对，避免用 `--force` 覆盖使用中的实例。

## 验收入口

```bash
make go-check
make go-test GO_TEST_FLAGS='-count=1 -race'
```

直接用 `make go-test-pg GO_TEST_FLAGS="-count=1 -race"` 运行隔离 PostgreSQL 回归。已有独立测试库时，将 `WILDSTRING_TEST_POSTGRES_DSN`、`WILDSTRING_BOOK_TEST_DSN` 和 `WILDSTRING_DRIVE_TEST_DSN` 指向独立试验数据库。SQLite 迁移回归直接读取合成的 [schema 88 快照](testdata/sqlite88.sql)。集成测试使用合成媒体，部分用例会在独立库内创建专用 schema。外部集成使用协议兼容的模拟提供方，真实账户的授权另行验证。
