状态：已确认

# 后端通知、检索与阅读

## 目标
统一三种推送，扩展播客混合检索、助手可见内容、前文回顾和 ws。

## 不碰的边界
只改 backend-go、contracts 和 docs/architecture，保留旧路由和双字段，前端与发布文档不动。

## 方案
- 沿用 Telegram 目标、加密与投递队列，幂等增列，按渠道派发。播客复用 text_embed、授权、查询优先和 RRF，内容或授权改变即失效。
- MCP 准入按 mcp-design 六条核对。get_track 与 search_archive 的摘录无法连续读歌词，管理工具排除普通成员，书目摘要不能按进度看正文。优先扩展原工具或合并为按类型分页的只读入口，已知 ID 一次一页，无写入、外链、模型或原件。服务端解析 ID、过滤当前可见库、按本人进度封顶，额外区分 personal:read、books:text 与 notes:read，缺 scope 拒绝，跨库隐藏。限制单页、避免逐对象全库扫描。记录真实目录增量、成功/失败大小、双传输行为。
- 回顾只读坐标前文。ws 复用已有鉴权与 JSON 输出。
- 旧断言涉及 agent_deliveries_test、agent_archive{,_books}_test、agent_test、agent_music_{tools,parity}_test、agent_oauth_test、mcp_stdio_test、book_embeddings_test、worker_protocol_test、ws_test。核对目录预算、旧授权和回退，保留 Web agent-platform、mcp-oauth、podcast-compute 的旧调用。

- 联调补充：Zhi 口令去首尾空白、group_ 走 topic，Worker 可选等待新查询。增加 plugin_test、provider 集成与歌词扫描用例，守住旧同版本冲突和乐观锁，允许确认重编号替换，检查 429 冷却、重扫、同发行版应用和歌手评分。

- WASM 宿主复用编译产物与按代理隔离的连接池。核对 plugin_test 的默认节奏断言，补交互 350ms、后台最小 1s 和自定义间隔、代理隔离、热编译基准。合成 4.2 MiB 来宾仅用 CompilationCache 时仍会重复解码和校验，须一并测量复用已编译模块的路径。

- 插件扫码登录复用 Owner 鉴权和配置事务，服务端保留短期状态，使用独立于文件的随机密钥加密新凭据，兼容存量文件。补 plugin_test 多 Cookie、302、扫码状态、权限、到期与加密读回用例。

- 歌词候选先按标题、歌手、时长筛选前八条，保留每来源最多三次拉词。扩展插件冷却后重扫用例，证明第 4 位 Live 可达且第 4 次请求不会发生。

- 同步资料候选窗口为 8，插件一次搜索、一次批量详情。扩展发行锁回归，验证第 8 条高分结果在相同封面去重前胜出。

- 凭据失效状态与通知以插件配置版本去重，旧通道同享授权和静默设置。歌词先分级再选择，保持同一来源最多 3 次拉词，现场同长可批选、剪辑版只可手动校准。直接选用支持 ±15 分钟，复核各时间层。补充 plugin、lyric_scans、通知与歌词批量草案回归，保留 Web lyric-scans 和 bilingual-lyrics 旧断言。

## 验收（按 AGENTS.md §3 定级）
按 L3 后端与兼容范围执行 make check-fast、make check、make test-tools、make go-test-pg GO_TEST_FLAGS='-count=1 -race' 和 Web 回归。

## 风险与回滚
增量列保留原始目标，索引可重建。回退应用时须先暂停新渠道投递。确认契约和测试后在末次提交删除本计划。
