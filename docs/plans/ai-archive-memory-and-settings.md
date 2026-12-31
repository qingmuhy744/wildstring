状态：已确认

# 跨媒体查找与模型设置

## 目标

按 A1A 和 A2A 找回可直接播放或阅读的片段，避免模型截断。

## 不碰的边界

仅 Go、Web、Agent 契约与 MCP 规范。保留 Android 和其他并行目录。导入源只读，无外部模型调用或自动授权。

## 方案

按 MCP §4 评审，现有 search_tracks、list_books、get_book_detail、get_lyrics_quality 至少四次仍只能猜对象，无法从中间歌词、个人批注或单集内容定位。扩单对象参数、写草案、Prompt 或 Resource 均无法补齐独立笔记授权。准入一个 library:read 只读、幂等、封闭且无破坏性的 search_archive。一次按库权限和个人归属过滤，notes:read 显式授权。关键词最坏扫描可见文本，用每类候选上限、现有向量索引、240 字片段和总量 30 控制成本。消息保留六条定位。采用指定四项表单和气泡内操作，样稿见临时审校目录。

## 验收（按 AGENTS.md §3 定级）

L2 及 Go 隔离库 race。先反查 agent_test.go 明示 low/256 仍有效、agent_book_transcript_test.go 与 agent_oauth_test.go 的权限、ws_test.go 与 mcp_stdio_test.go 的目录和 422、assistant-research.spec.ts 的高级输入及 mcp-oauth.spec.ts 的默认勾选。验证五类跨库、SSE、双传输目录差额、浏览器定位和浅深几何，执行 check-fast、check、ui-tokens、test-tools、test-ui、audit-ui、受影响桌面用例。

## 风险与回滚

历史连接保留显式配置，旧消息兼容空定位。撤销功能提交时保留已有数据和新列。
