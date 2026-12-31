# WildString MCP 设计规范

本文定义 WildString MCP（Model Context Protocol）服务端及通用 Agent 工具的架构准则、动作分类与新增评审闸门；不随每次迭代重复抄录工具总数、字段全集、分页上限或特定客户端能力结论。

## 1. 适用范围与事实来源

- **现行接口与字段契约**：[Agent 平台与 MCP 契约](../../contracts/agent-platform.md)（工具权限矩阵、草案类型、返回投影与错误语义的唯一文字规范）
- **书架工具与封面边界**：[书架契约](../../contracts/bookshelf.md#ai-书目整理)
- **整理授权与撤销边界**：[用户选择整理方式](../product/agent-application-policy.md)
- **接入、传输、日志与运维**：[Agent、MCP 与通知运行说明](agent-platform.md)
- **代码事实来源** 以 [Go MCP 入口](../../backend-go/agent_mcp.go)、[音乐工具](../../backend-go/agent_music_tools.go)、[书籍工具](../../backend-go/agent_book_tools.go)与[诊断工具](../../backend-go/agent_diagnostic_tools.go)为准。变更流程见[工作约定](../../AGENTS.md)。

## 2. 六条硬准则与可检查判据

| # | 准则 | 必须拒绝的反例 | 可检查判据 |
| --- | --- | --- | --- |
| **①** | **服务端解析引用，模型只表达意图；原件走数据通道，缩略预览显式有界** | 让模型传 Base64 图片写封面；把 `evidence.url` 或任意外链交给服务端抓取；工具输出泄漏服务器绝对路径、密钥或 `revert_values` | 工具输入仅接收可校验用途、归属与可见性的 ID 或受控引用；原件始终保留在服务端代理或受权带外上传入口；允许有明确边界的相对文件线索（如导入项、待确认文件名）及服务端重编码的有界 `ImageContent` 缩略预览（书库封面候选预览/绑定链路现阶段为设计边界提案；网页检索返回的 `source_id` 仅限近期网页正文读取，不等同图片抓取授权） |
| **②** | **每次执行服从当前人的实时权限，所有入口共用同一领域校验** | 把“工具目录可见”“知道实体 ID”或“模型声称已获授权”当作写权限；AI 模型或网关异常时阻断基础播放 | 每次调用均重检账号启用状态、角色、凭据 scope 与多库可见性；需防探测的跨库对象统一返回 `404`，能力或 scope 不足返回 `403`；音乐库与书架各自独立授权；停用模型或 MCP 后，基础播放、浏览与本地确定性读取完整可用 |
| **③** | **写操作按副作用分级，整理意图须绑定具体差异与人类授权** | 把直接设置/任务提交混作整理草案；模型自行批准草案；拿旧预览摘要应用新内容；把 `pending` 报为已生效；写回或移动只读导入源 | 每项写工具必须明确归入整理草案、直接设置或任务控制之一；草案严格校验版本/`preview_digest`、逐事务审计通知与撤销条件（区分站内会话的 `revertible` 与符合白名单及时间窗的 `mcp_revertible`）；自动应用只认用户站内策略与接口真实返回的 `status`；导入源始终保持只读 |
| **④** | **默认结果只返回足以决定下一步的有界信息，另给明确下钻与恢复动作** | 列表去掉了 `payload` 却把成百上千条 `result.track_ids` 吐进列表；截断却不给总数或标记；报错 `422` 让模型盲猜错在哪里 | 代表性大批量对象下实测默认成功与失败回包，必须包含状态、计数、截断信号、下钻入口（如 `get_draft` / `get_task` / `summary=false`）及稳定错误码；输入异常尽可能返回结构化 `issues` 字段定位，版本冲突提供明确重读与合并指引；stdio 与 Streamable HTTP 双传输同测 |
| **⑤** | **共同意图只表达一次，实际作用对象在服务端确定** | 让模型为整张专辑或上百首歌重复输出同一组标签或流派；仅凭专辑名猜测批量修改范围 | 同构批量改动提供声明式原语（如 `metadata_batch.shared_overrides`、歌单 `operation="patch"`），在 `check` 阶段即规整并锁定为逐项明确目标与版本；受控词表优先提供只读聚合查询以对齐命名；预览、应用与撤销严格针对同一批实体 |
| **⑥** | **工具目录、调用往返与服务端工作量三者一并计成本** | 为单个元数据字段新开一个 MCP tool；只看默认回包体积，忽略请求内全库扫描或每请求重建 JSON Schema | 评审同时核验 `tools/list` 目录字节增量、典型与大批量单次返回体体积、完成典型任务所需调用轮次，以及随曲库/书库规模线性增长的数据库/计算开销；并发热路径复用静态定义并在请求间严格隔离身份上下文 |

## 3. 四类动作分类边界

| 类别 | 适用边界 | 授权与副作用要求 | 重试、撤销与 `annotations` |
| --- | --- | --- | --- |
| **只读查询** | 检索、列表、详情、词表聚合、巡检规则、健康摘要、策略查询、脱敏诊断读取 | `readOnlyHint=true`；按 `library_id` / `book_library_id` / `actor.user_id` 严守隔离；不得暗含外部付费模型调用或磁盘写操作 | 可安全重放（`idempotentHint=true`）；大结果默认分页或摘要，提供显式偏移/过滤参数 |
| **整理草案** | 歌单替换与增量、曲目元数据单/批量覆盖、封面选用/复用、歌词选用/批量、待导入修复、书目与书库规则整理 | `drafts:write` 创建，`drafts:apply` 仅按站内授权策略应用；必须绑定实体当前版本或 `state_digest`/`preview_digest`；自动应用开启与否均以服务端返回 `status` 为准 | `create_draft` 支持可选 `idempotency_key` 保证远端超时重试幂等及受控 `evidence`；`apply_draft` 强制携带 `idempotency_key`；MCP 仅暴露 `revert_draft` 于受支持且未过期的可逆对象（不含批量歌词 `lyrics_batch`），以 `mcp_revertible` 为准；写工具默认 `summary=true` |
| **直接设置** | 响度设置与增益调整、导入策略、歌词扫描频率预设、专辑发行锁设置/清除、任务取消/恢复 | 直接改写受授权的配置或状态机，不进入草案队列；须校验当前 `version` 或状态合法性，明确区分个人设置与管理员共享设置 | 明确标注 `destructiveHint=true`（涉及覆写配置、解锁或取消执行时）；不允许通过提示词或隐式参数越权修改账密、策略模式或模型密钥 |
| **任务控制** | 持久巡检提交、联网来源/歌词/响度刷新排队、扫描批处理触发、联网检索消费 | 默认确定性本地执行；涉及外部查询或付费 AI 配额的选项须显式传参开启，并遵守独立并发锁与限流预算 | 返回任务 ID、状态与计数；明细通过 `get_task` / `get_library_task` 分页/按问题分组下钻，不在提交或列表入口倾泻全量明细 |

## 4. 工具演进与防膨胀准入闸门

任何新增或修改 MCP 工具、草案类型、Prompt 或 Resource 的方案，动手前必须先回答一个问题：

> **现有工具组合在哪个真实任务上失败？新方案明确消除了哪几次往返、避免了哪类错误，或补齐了哪条授权边界？**

### 落点决策优先级

按以下顺序从轻量到重量选择变更落点，上一层能解决时不进入下一层：

1. **扩现有工具参数**：同一对象、同一权限与同一副作用类型，仅调整筛选条件、分页范围或返回投影（如为现有工具增加 `summary`、`only_issues` 或歌单 `operation="patch"`）。
2. **扩既有草案 `payload`**：同一审阅与原子应用生命周期、仅拟议变更结构扩展（如 `metadata_batch.shared_overrides`）。只有在校验规则、预览摘要或应用锁边界完全独立时才新增草案 `kind`，且必须同步核算 `create_draft` 联合 `inputSchema` 的字节膨胀与私有字段隔离（严禁服务端内部快照字段泄漏到公开 Schema）。
3. **新增 MCP Prompt**：流程涉及引导模型按既定顺序组合多个现有工具（如 `inspect-library`）。
4. **新增 MCP Resource**：向客户端暴露可重复读取、相对稳定的规则与约束文本（如 `wildstring://usage`）。
5. **新增独立 tool**：仅当动作具备独立权限边界、独立副作用语义，或现有组合会产生不可接受的往返次数/无法保证事务一致性与正确性时才允许（如 `list_metadata_values` 用一次词频聚合替代翻阅整库），并必须同时写明随库规模增长的服务端扫描/计算成本及缓解边界。

### 评审放行材料（PR 随附）

1. **新旧任务对照**：以实际目标任务对比修改前后的工具调用链路、总调用次数、回包规模及错误分支。
2. **契约与 Schema 实测**：列出真实生成（非手拼）的公开 Schema、`tools/list` 目录字节增量、角色/scope 可见性、`annotations` 四项布尔提示的准确语义，以及典型成功与失败样例。
3. **双传输验证**：至少覆盖 stdio（`wildstring-go mcp-stdio`）与 Streamable HTTP（`/mcp`）两条传输路径，实测跨库越权/404 掩码、版本/摘要冲突、大对象分页或摘要截断，以及输入校验 `422`（`issues`）恢复路径。

## 5. 短例对照

- **短例 A — 选封面（控制面与数据面分离）**：模型先调用 `get_cover_candidates` 读取含来源证据的候选 ID 列表，按需调用 `get_cover_preview` 经服务端代理抓取并重编码为有界 JPEG 缩略图，最后仅以 `suggestion_id`（或同专辑 `source_track_id`）和 `metadata_version` 提交 `cover` 草案。服务端在提交/应用事务内固定图片内容快照并写库，模型全程不接触原始图片二进制或本地文件路径。
- **短例 B — 批量打标（声明式批处理与默认摘要）**：模型先调用 `list_metadata_values` 对齐现有 `genres` / `tags` 词表与频次，再以 `get_album_tracks` 核对目标曲目及各自 `metadata_version`；提交 `create_draft(kind="metadata_batch")` 时把全批共用的标签/年份放入 `shared_overrides`，仅在个别曲目写覆盖字段；服务端校验期立即展开并规整为逐曲变更后落盘，并以默认 `summary=true` 仅返回草案状态、计数与 `preview_digest`，需要差异核对时再用 `get_draft` 或 `summary=false` 下钻。


## 本地封面准入记录

已有的候选与同专辑曲目复用都要求服务端先有图片，无法引用用户手中的新封面。按准则①至⑥，原件经单独授权的 HTTP 写入，沿用 `create_draft` 的 `cover` 类型，以 `upload_asset_id` 和一个目标替代文件。一次上传加一次提案，专辑在服务端展开，最多读取 501 行以拒绝超过 500 首的目标，默认回复仅含摘要。可选缩略预览不返回原件。准入边界见[媒体数据通道](../../contracts/agent-platform.md#媒体数据通道)。

以同一组合成授权对比 `772d5f6a` 和扩展后的 Streamable HTTP `tools/list`。工具均为 70 个，JSON-RPC 请求 ID 为 1 时响应由 66,182 增至 67,208 字节。`create_draft.inputSchema` 紧凑编码由 15,671 增至 16,697 字节，差额 1,026 字节。仅扩展封面来源分支，不新增工具、Prompt 或 Resource。保留 `readOnlyHint=false`、`destructiveHint=true`、`idempotentHint=false`、`openWorldHint=true`，因为创建可能触发自动写入，未指定创建键时不保证重试幂等，来源候选可能需要联网。

[双传输回归](../../backend-go/ws_test.go)用同一隔离实例提交冲突来源，核对 422 对应的 `issues` 后移除冲突字段并重试。单曲手动提案在两条通道均返回 `pending`，无文件路径和内部撤销值。另验只读、跨库、失权、过期、版本冲突和摘要变化，应用与撤销遵守[草案契约](../../contracts/agent-platform.md#草案)。

## 档案检索准入记录

按 §4 放行一个只读工具 [search_archive](../../contracts/agent-platform.md#档案检索)。当用户只记得一句话时，`search_tracks` 和 `list_books` 查不到正文。即使已知候选 ID，再调用 `get_book_detail` 和 `get_lyrics_quality` 仍会漏掉中间歌词，也没有个人笔记与跨节目时间定位。合成库的四次调用共 4,642 字节。改用一次 `{"q":" TIDE "}`，五类共七个命中，回包 4,149 字节。单对象筛选、草案、Prompt 和 Resource 无法统一跨库定位和个人授权。

- `library:read` 可见，`read_only=true`。外部凭据对本人笔记单独选择 `notes:read`，静态凭据和 OAuth 均不默认授予，旧令牌不扩权。工具不改业务数据，不调用付费模型，不拉取外部原件，可安全重试。目录实测 `readOnlyHint=true`、`destructiveHint=false`、`idempotentHint=true`、`openWorldHint=false`。
- [双传输回归](../../backend-go/agent_archive_test.go)在相同所有者角色和完整工具授权下用 JSON-RPC ID 1 请求 `tools/list`。基线 `d1aed04c` 与新目录的 stdio 和 Streamable HTTP 响应均从 70 项、67,208 字节增至 71 项、67,893 字节，**增加 685 字节**。实测公开 `inputSchema` 紧凑编码为 346 字节，随测试输出，字段定义见 [Schema](../../backend-go/agent_mcp_schemas.json)。
- 两条传输均验证跨库过滤、重复挂载去重、未授权笔记默认跳过与显式拒绝、无结果和输入修复。空白 `q` 的 422 `agent_invalid_input` 返回 `issues[0].field="q"`，回包 388 字节。31 条长简介取 30 条时 `truncated=true`，回包 51,277 字节。此工具不接受目标 ID，不涉及写版本或摘要冲突。不可见对象不进入候选。
- 关键词最坏需要扫描授权范围的文本、逐字稿和歌词。电子书按块在数据库匹配，有声书用一条查询跨书核对签名和分段。未缓存的本地 PDF 还需逐份解析，听书书签按候选查当前章节。每类至多保留请求数加一条参与最终合并，单条摘录上限 240 个码点。书籍和获准笔记共享一次有时限的 Worker 查询，各自从 HNSW 索引取至多 50 条候选再做 RRF。离线或超时保留关键词命中，查询任务随请求清理。

## 分页阅读准入记录

已知曲目 ID 时，`get_track` 不含歌词，`get_lyrics_quality` 只给首尾，合成的 11 行歌词中间一行无法取得。普通播客成员也无法依靠管理者的待审列表读逐字稿。书目整理摘要缺少正文与个人笔记。按第 4 节，复用 `get_podcast_transcript`、`get_personal_library` 和 `search_archive`，按三种授权增加[分页入口](../../contracts/agent-platform.md#分页阅读)。一个已知 ID 一次取一页，未知节目可依次查节目、单集和说明或逐字稿。无新 Prompt、Resource 或草案类型。

- [目录实测](../../backend-go/agent_archive_test.go)使用同一所有者和完整授权，JSON-RPC ID 为 1。基线 `fc9cc074` 的 stdio 与 Streamable HTTP `tools/list` 均为 71 项、67,893 字节。新目录均为 74 项、69,925 字节，增加 2,032 字节。双传输测试限制目录在 70,000 字节内。公开 `inputSchema` 紧凑编码中，`get_media_text` 352 字节、`get_book_text` 422 字节、`get_book_notes` 253 字节，完整结构随测试输出。三项均为 `readOnlyHint=true`、`destructiveHint=false`、`idempotentHint=true`、`openWorldHint=false`。
- [双传输实测](../../backend-go/agent_reading_test.go)中，只读成员用 `get_media_text` 传 `{"kind":"lyrics","id":"song","offset":5,"limit":1}`，一次取到中间歌词与 1234 毫秒时间戳，含独立译文层分页信息，回包 4,343 字节。请求 101 行得到 422 和 `issues[0].field="limit"`，456 字节。不可见曲目返回 `track_not_found`，104 字节。4,004 字符的单集说明分两页可读，首 4,000 个码点的回包 24,437 字节。未授予 `books:text` 时即使允许剧透也返回 `permission_required`，108 字节。两种传输另验逐字稿版本冲突、失权、隐藏库、未授权进度、个人笔记隔离及跨载体防剧透。
- 新入口只处理已有内容，不启动转写、模型、联网或原件下载。列表计数和排序随对应可见集合增长，正文按单章、单集或单曲取页。数据库可能解压整份书籍 JSON，逐字稿和歌词按单个对象解码。本地 PDF 未缓存时需临时解析整份文件。档案检索对各类有界候选一次批量读取进度，再过滤越界结果。检索与阅读都沿用真实库成员资格，正文与笔记分开授权，未授予 `personal:read` 时隐藏具体断点。
