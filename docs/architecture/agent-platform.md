# Agent、MCP 与通知运行说明

本文说明 WildString 内置 AI 助手、MCP 接入、诊断日志、Telegram 通知及后台升级运维方式。设计边界与演进评审请先看 [MCP 设计规范](mcp-design.md)，现行接口、scope 与工具字段以 [Agent 平台与 MCP 契约](../../contracts/agent-platform.md)为准，整理策略详见[用户选择整理方式](../product/agent-application-policy.md)。

Go 与 PostgreSQL 为 Web、Android 和 MCP 提供相同的业务数据与权限校验。

## 使用入口

Web 侧边栏提供AI 助手与整理台，顶部打开通知收件箱；服务器所有者可在管理中心配置模型、联网检索及账号授权。个人设置保留联网开关、整理方式、MCP / OAuth 工具凭据和 Telegram 通知。Android 顶栏和侧栏提供对应入口与通知展示。通知在登录、回前台、恢复联网与手动刷新时补拉；读取列表不标已读，「全部已读」只作用于已拉取的当前快照。

内置助手默认可以执行本地确定性找歌；新会话默认按[场景模型](../../contracts/agent-platform.md#服务器模型)路由，也可手动选择。普通成员默认停用 AI，获得授权后可使用所有者开放的模型。模型调用同时受账号额度和连接总预算限制，按家庭时区（服务器 `TZ`，默认 `Asia/Shanghai`）零点重置，调用失败时同时退回。连接测试验证文本回复。模型和 Google Drive 跟随管理中心联网代理，所有者可以给单个模型开启强制直连。

曲库检查可手动触发或按默认关闭的定时计划执行：`recent` 按入库倒序检查选定数量，`library` 保留提交时刻的可用曲目快照并按批次保存进度与结果；规则仅提供字段与结构证据（如无歌词可能是纯音乐、相近时长不等于重复录音），没有可信候选的字段不自动补成事实。外部来源候选继续调用既有 MusicBrainz / Last.fm / AcoustID / CAA 等适配器流程。

整理草案展示真实对象、当前版本、变更前后与证据摘要；用户在站内一次「接受并应用」即可完成确认（开启「自动整理」且凭据含 `drafts:apply` 时，授权类型可由服务端在创建时直接应用，其余类型及固定人工确认的批量草案继续待确认）。歌单与个人偏好属本人范围，共享内容按目标库实时检查编辑或管理权限；重复应用须复用同一 `idempotency_key`。任何巡检、MCP 与模型均不直接修改音频文件标签或移动只读导入源。

## MCP 接入（Streamable HTTP 与 stdio）

WildString 同时支持两条接入路径，共用服务端权限、多库隔离与业务校验：

1. **原生 Streamable HTTP（`/mcp`）**：
   - 浏览器/云端 MCP 客户端（如 Gemini、Claude Web 等）可通过 **OAuth 2.1 + PKCE `S256`** 授权确认自动换票；
   - 支持自定义请求头的客户端（如 Antigravity、Cursor、OpenCode 等）也可直接在站内「设置 → MCP 与外部工具」签发 `Authorization: Bearer ws_…` 静态个人访问令牌（PAT）并配置 `https://你的域名/mcp`。
   - 反向代理需保留 `/mcp` 及 `.well-known/oauth-*` 路由、规范 `Authorization` 请求头与流式超时配置；浏览器 Origin 仍受服务端 `HostAllowlist` 与同源规则校验。
2. **stdio 桥接（`wildstring-go mcp-stdio`）**：
   - 在启动 MCP 客户端的环境中注入 `WILDSTRING_MCP_URL` 和 `WILDSTRING_MCP_TOKEN`，不要把令牌放进启动参数、聊天记录或仓库。URL 默认要求 HTTPS；本机回环 HTTP 可用于开发，其他 HTTP 必须显式设置 `WILDSTRING_MCP_ALLOW_HTTP=true`。桥接进程不直连数据库或音乐目录。
   - Codex 配置模板见[不含秘密的示例](../../deploy/mcp.codex.toml.example)；地址填站点根地址或完整的 `/mcp` 端点，桥接进程通过 HTTP 直接调用该端点。

只读查询不要求服务器配置内置模型。工具目录随凭据 scope、账号角色与书库权限实时裁剪；完整参数 Schema 与默认摘要参数以 `tools/list` / `/capabilities` 返回与[契约说明](../../contracts/agent-platform.md)为准。

### 用 ws 传输本地文件

Go 服务端内置 `wildstring-go ws`。将该二进制链接为 `ws`，或在仓库运行 `go -C backend-go build -o /tmp/ws .` 后直接调用。Web「个人设置 → 助手与通知 → MCP 与外部工具」可复制命令和 Agent Skill。令牌通过进程环境变量 `WILDSTRING_TOKEN` 提供，勿放入对话、脚本或版本库。可复用 `WILDSTRING_MCP_URL` 和 `WILDSTRING_MCP_TOKEN`。命令行的 `--server`、`--token` 优先，令牌推荐使用环境变量以免出现在进程参数中。非回环 HTTP 仅在显式设置 `WILDSTRING_ALLOW_HTTP=true` 或 `--allow-http` 后使用。

```sh
export WILDSTRING_URL=https://music.example.org
ws --json auth status
ws upload music "./Album" --library MUSIC_ID
ws upload book ./volume.epub --library BOOK_LIBRARY_ID
ws upload book ./volume.pdf --library BOOK_LIBRARY_ID --book BOOK_ID
ws cover preview --track TRACK_ID --out ./current.jpg
ws cover set --album ALBUM_ID --file ./cover.jpg --library MUSIC_ID
```

音乐目录递归匹配同目录同名歌词，按 LRC、LRYC、TXT 的顺序选一份一起提交，不上传无关文本。单独更新侧车可传入具体文件。库管理员可指定 `--artist` 和 `--album`。每首返回实际处理状态，部分失败退出码非零。媒体写入已即时处理；如需另排一次扫描，库管理员可加 `--auto-scan`，还需 `library:manage`。

封面目标可改用 `--track`、`--podcast` 或 `--book`。也可只执行 `ws --json upload cover ./cover.jpg`，随后由 MCP 以返回的 `asset_id` 创建[上传封面草案](../../contracts/agent-platform.md#媒体数据通道)。令牌须有 `media:upload`，提交草案还要 `drafts:write`。检查返回的状态，待审时进入整理台，不要重复提交。

### 验证连接


```sh
make setup
make mcp             # 启动 stdio 协议监听，非交互命令行
make go-test         # 使用合成数据验证工具权限和业务操作
make mcp-remote-smoke  # 需在环境提供 WILDSTRING_MCP_URL / WILDSTRING_MCP_TOKEN，仅打印工具计数与名称前缀
```

`make mcp-remote-smoke` 默认跟随系统 HTTP(S) 代理（需直连时设 `WILDSTRING_MCP_NO_PROXY=true`），绝不打印令牌。

## 网络与日志

模型与模型测试请求使用同一连接的出站策略，禁止重定向。独立联网检索复用资料来源的代理设置。API 与凭据状态、图片代理下载与解码分别检验；预期 `404` 不能替代完整封面链路验收。

响应头 `X-Wildstring-Trace-Id` 贯穿请求、工具执行与后台任务。诊断存储只记录脱敏字段（错误码、异常类型、代码位置、结构化调用栈与异常因果链），严禁写入异常原文、请求正文、歌词、音频、绝对路径、完整 URL、模型对话或凭据秘密；详细截断、留存与临时 `DEBUG` 边界见[日志等级与诊断调用栈](../../contracts/diagnostics.md)。日志不可写时诊断状态降级，不影响既有业务结果与基础播放。

## Telegram

Telegram 通知默认关闭。配置 Bot Token、目标（群组需管理员）与可选 Topic 后，须先通过「发送验证信息 → 回填短效验证码」完成目标验证才可启用；结果按事件类型、严重程度与静默时段推送固定摘要，不经模型润色。`429` 按 `retry_after` 退避，超时未决结果标记 `unknown`，须明确确认后再决定是否重试，不保证外部通道恰好一次投递。

## 升级与运维

- **升级前备份与回退边界**：停服升级前必须备份 SQLite 数据库、私有配置及密钥目录，并在副本演练；保持原音与导入源目录挂载。每次 schema 升级仅单向兼容新代码，若需回退旧版本镜像必须同时恢复配套数据库备份，不可让旧版本直接读写已迁移的新库。
- **默认保守开关**：新装或未启用配置时，定时巡检、后台 AI 与 Telegram 均默认关闭；播放器、曲库浏览与本地检索不依赖外部模型。
- **秘密隔离与真实设备验收**：MCP 令牌在服务端仅存哈希摘要；模型与 Bot 密钥独立存储在权限受限目录，绝不进入公开接口、诊断导出或容器镜像。实际机型（如物理 ColorOS）、用户自选模型与公网反代下的并发表现须单独记录，不以本地合成或模拟器测试替代实机验证。
