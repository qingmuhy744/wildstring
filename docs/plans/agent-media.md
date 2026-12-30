状态：已确认

# 媒体数据通道与助手的原地操作

## 目标
让人和 Agent 安全地上传本地原件，在站内审阅并撤销封面变更。日常问答、复杂整理和图片识别按本人可用的连接路由，试听与保存个人歌单留在当前页。

## 不碰的边界
不通过 MCP 传原件、路径或凭据，不开放令牌管理权限。共享内容沿用人工核对或显式自动策略。只更新隔离体验项目，不操作生产。

## 方案
按 MCP 设计准则评审，原来的候选与同专辑复用均无法引用用户手中的新图。用单独授权的 HTTP 上传换来限时引用，扩展现有 cover 草案的互斥来源，一次上传加一次提案即可提交。校验本人、范围与目标，服务端冻结摘要和版本，复用原有审批、审计与撤销，不增加工具。音乐与书籍走显式允许的数据路由。单二进制 CLI 复用令牌，退役 Python 入口。站内使用有版本的三角色配置，手动指定优先，原地结果可继续对话。

## 验收（按 AGENTS.md §3 定级）
L3。git grep 已定位 agent_test、agent_music_tools_test、agent_oauth_test、mcp_stdio_test、agent_runs_test、agent_reader_test、books_test、cover_cleanup_test、Web agent-platform、mcp-oauth、assistant-stream 及 Android AgentContractsTest、AgentWorkspaceTest 的旧权限、来源、卡片与连接断言。核验 Schema、目录字节、两种传输、404/403/422、撤销、过期和模型授权，跑 Go 隔离数据库竞态、Web 与原生回归。

## 风险与回滚
关注对象失权、图片快照过期和客户端重试。保留备份与上一镜像，版本核验失败只恢复体验 API，保留原始库及设备数据。
