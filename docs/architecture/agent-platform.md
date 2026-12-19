# Agent、MCP 与通知运行说明

本文说明 WildString 内置 AI 助手、MCP 接入、诊断日志、Telegram 通知及后台升级运维方式。设计边界与演进评审请先看 [MCP 设计规范](mcp-design.md)，现行接口、scope 与工具字段以 [Agent 平台与 MCP 契约](../../contracts/agent-platform.md)为准，整理策略详见[用户选择整理方式](../product/agent-application-policy.md)。

0.4.0 起采用 Python／FastAPI、React、Android 与 SQLite 构成统一业务内核：内置助手使用有界工具循环，MCP 同时提供官方 Python SDK 的 stdio 桥接与原生 Streamable HTTP（`/mcp`）双入口；早期演进及各版本实机验证记录见 [0.4.0](../../docs/releases/v0.4.0.md)、[0.5.7](../../docs/releases/v0.5.7.md) 与 [0.9.0-alpha.7](../../docs/releases/v0.9.0-alpha.7.md) 等发布说明。

## 使用入口

Web 侧边栏提供助手、待确认（整理）与曲库检查，顶部打开通知收件箱；设置页中管理 AI 连接、整理方式、MCP / OAuth 工具凭据、Telegram 通知与诊断日志。Android「我的」提供对应入口与通知展示。通知在登录、回前台、恢复联网与手动刷新时补拉；读取列表不标已读，「全部已读」只作用于已拉取的当前快照。

内置助手默认可以执行本地确定性找歌；仅当显式选择已配置且启用的模型连接后才调用外部模型，不自动切换其他付费连接。实例连接由管理员明确共享，个人连接只供本人使用，并受管理员精确端点策略与私网开关约束。连接测试分别检验文本、结构化输出与工具调用，并验证工具回传闭环。

曲库检查可手动触发或按默认关闭的定时计划执行：`recent` 按入库倒序检查选定数量，`library` 保留提交时刻的可用曲目快照并按批次保存进度与结果；规则仅提供字段与结构证据（如无歌词可能是纯音乐、相近时长不等于重复录音），没有可信候选的字段不自动补成事实。外部来源候选继续调用既有 MusicBrainz / Last.fm / AcoustID / CAA 等适配器流程。

整理草案展示真实对象、当前版本、变更前后与证据摘要；用户在站内一次「接受并应用」即可完成确认（开启「自动整理」且凭据含 `drafts:apply` 时，授权类型可由服务端在创建时直接应用，其余类型及固定人工确认的批量草案继续待确认）。歌单与个人偏好属本人范围，共享曲库元数据/封面/歌词/导入项需要管理员角色；重复应用须复用同一 `idempotency_key`。任何巡检、MCP 与模型均不直接修改音频文件标签或移动只读导入源。

## MCP 接入（Streamable HTTP 与 stdio）

WildString 同时支持两条接入路径，共用服务端权限、多库隔离与业务校验：

1. **原生 Streamable HTTP（`/mcp`）**：
   - 浏览器/云端 MCP 客户端（如 Gemini、Claude Web 等）可通过 **OAuth 2.1 + PKCE `S256`** 授权确认自动换票；
   - 支持自定义请求头的客户端（如 Antigravity、Cursor、OpenCode 等）也可直接在站内「设置 → MCP 与外部工具」签发 `Authorization: Bearer ws_…` 静态个人访问令牌（PAT）并配置 `https://你的域名/mcp`。
   - 反向代理需保留 `/mcp` 及 `.well-known/oauth-*` 路由、规范 `Authorization` 请求头与流式超时配置；浏览器 Origin 仍受服务端 `HostAllowlist` 与同源规则校验。
2. **stdio 桥接（`python -m wildstring.mcp_bridge`）**：
   - 在启动 MCP 客户端的环境中注入 `WILDSTRING_MCP_URL` 和 `WILDSTRING_MCP_TOKEN`，不要把令牌放进启动参数、聊天记录或仓库。URL 默认要求 HTTPS；本机回环 HTTP 可用于开发，其他 HTTP 必须显式设置 `WILDSTRING_MCP_ALLOW_HTTP=true`。桥接进程不直连数据库或音乐目录。
   - Codex 配置模板见[不含秘密的示例](../../deploy/mcp.codex.toml.example)；注意本地桥接进程与远端工具 API 分属两层，`/mcp` 与网页首页路径不可混用。

只读查询不要求服务器配置内置模型。工具目录随凭据 scope、账号角色与书库权限实时裁剪；完整参数 Schema 与默认摘要参数以 `tools/list` / `/capabilities` 返回与[契约说明](../../contracts/agent-platform.md)为准。

本地与远端冒烟检查：

```sh
make setup
make mcp             # 启动 stdio 协议监听，非交互命令行
make test-agent      # 合成曲库、权限、草案、任务、通知与双传输 MCP 测试
make mcp-remote-smoke  # 需在环境提供 WILDSTRING_MCP_URL / WILDSTRING_MCP_TOKEN，仅打印工具计数与名称前缀
make test-network    # 共用出站代理与网络边界的真实 HTTP 夹具
```

`make mcp-remote-smoke` 默认跟随系统 HTTP(S) 代理（需直连时设 `WILDSTRING_MCP_NO_PROXY=true`），绝不打印令牌。

## 网络与日志

AI 测试、助手、联网来源与 Telegram 出站请求统一复用 `outbound.py`，遵守直连、HTTP 代理与 `NO_PROXY` 配置。API 与凭据状态、图片代理下载与解码分别检验；预期 `404` 不能替代完整封面链路验收。

响应头 `X-Wildstring-Trace-Id` 贯穿请求、工具执行与后台任务。诊断存储只记录脱敏字段（错误码、异常类型、代码位置、结构化调用栈与异常因果链），严禁写入异常原文、请求正文、歌词、音频、绝对路径、完整 URL、模型对话或凭据秘密；详细截断、留存与临时 `DEBUG` 边界见[日志等级与诊断调用栈](../../contracts/diagnostics.md)。日志不可写时诊断状态降级，不影响既有业务结果与基础播放。

## Telegram

Telegram 通知默认关闭。配置 Bot Token、目标（群组需管理员）与可选 Topic 后，须先通过「发送验证信息 → 回填短效验证码」完成目标验证才可启用；结果按事件类型、严重程度与静默时段推送固定摘要，不经模型润色。`429` 按 `retry_after` 退避，超时未决结果标记 `unknown`，须明确确认后再决定是否重试，不保证外部通道恰好一次投递。

## 升级与运维

- **升级前备份与回退边界**：停服升级前必须备份 SQLite 数据库、私有配置及密钥目录，并在副本演练；保持原音与导入源目录挂载。每次 schema 升级仅单向兼容新代码，若需回退旧版本镜像必须同时恢复配套数据库备份，不可让旧版本直接读写已迁移的新库。
- **默认保守开关**：新装或未启用配置时，定时巡检、后台 AI 与 Telegram 均默认关闭；播放器、曲库浏览与本地检索不依赖外部模型。
- **秘密隔离与真实设备验收**：MCP 令牌在服务端仅存哈希摘要；模型与 Bot 密钥独立存储在权限受限目录，绝不进入公开接口、诊断导出或容器镜像。实际机型（如物理 ColorOS）、用户自选模型与公网反代下的并发表现须单独记录，不以本地合成或模拟器测试替代实机验证。
