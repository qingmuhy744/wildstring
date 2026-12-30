# 联网检索、协议兼容与助手记忆

0.5.0 使用现有业务服务与持久任务，增加小型协议适配层；不引入通用出站 MCP 客户端。原有 MCP 继续提供曲库业务工具，联网检索先由内置助手直接执行 HTTP API（L1）。

## 模型连接

模型连接可选择 Chat Completions、Responses 或 Gemini 原生接口（`gemini`），及 generic / OpenAI / DeepSeek / 千问 / Gemini 兼容档案。档案负责请求参数，不能替代实际模型能力验证。实例 AI 配置统一由模型连接管理；旧实例配置文件不再读取，旧偏好不会自动绑定到新连接。旧客户端编辑新连接时，未提交的协议选项保留。

适配层保留 Chat 的 reasoning_content、extra_content 及工具调用内部字段；Responses 原样续接当前轮的 output items，包括推理与搜索状态；Gemini 原生接口通过 `x-goog-api-key` 请求头鉴权（不将密钥放入 URL Query），原样续接当前轮 `parts`（含 `thoughtSignature` 与 `functionCall`）并过滤 `thought: true` 分片不展示给预览。OpenAI 无状态请求显式索取加密推理内容和已启用原生搜索的来源。续接状态只在当前模型执行中使用，不展示为证据、不跨供应商转交。跨轮历史保留可见文本与来源；未持久化供应商原始推理状态，进程中断不承诺原生研究断点续接。截断响应不会当作完整回答执行。

推理强度和 Token 上限由服务器所有者配置；auto 沿用模型默认。DeepSeek 不接受 medium/xhigh；千问映射到 enable_thinking，其具体强度仍由模型决定；Gemini 不接受 max，原生接口按模型代际映射到 `thinkingConfig.thinkingBudget`（Gemini 2.5）或 `thinkingConfig.thinkingLevel`（Gemini 3 / 4）。Claude Messages 协议尚未增加。

Responses（OpenAI / DeepSeek Pro / 千问）与 Gemini 原生接口均可显式启用原生联网搜索（`web_search` / `googleSearch`），具体可用性仍按模型、地域与账号验证。搜索事件、注解及 `groundingMetadata.groundingChunks` 归一为来源。原生搜索可能在一次模型请求里执行多次，不受独立搜索请求上限约束；默认关闭，能力检测不宣称已验证原生搜索。后台巡检及推荐、摘要请求不额外开启原生搜索。

## 独立检索

服务器所有者配置 DeepSeek 官方 Search / Fetch 或 Tavily Search / Extract，密钥仅存服务端。独立检索与模型原生联网均需账号获准使用 AI 并由本人打开联网开关，默认关闭。独立搜索与主模型供应商无绑定，也不会自动选择其他连接或备用引擎。模型可重写查询、发起多次搜索、按需要读取正文；每轮最多四次，搜索最多五个结果，正文最多16000字符。

聊天工具 `fetch_webpage` 只接受本轮搜索返回的 `source_id`，MCP `read_webpage` 只接受同账号 24 小时内的检索结果。服务端只请求固定的官方搜索/读取 API，不从服务器直接打开模型提供的网页 URL。来源只允许公共 HTTPS 格式，不含用户名、密码或控制字符；保留定位资料所需的查询参数。网页内容进入 tool 数据，不获得工具执行或草案批准权限。

搜索与读取共享全服每日请求额度（服务器 `TZ` 默认 `Asia/Shanghai`，当地零点重置），失败时退回。已保存密钥的连接可在启用前测试，不占检索额度。超时等结果不确定情况不自动重试。15分钟结果缓存按用户、供应商、配置版本、操作和参数隔离；缓存命中不再次扣请求额度。配置修改或撤销后旧执行会停止，不复用另一用户的查询结果。独立请求预算属于应用请求上限，不等同供应商信用积分或货币费用。

聊天结果保存来源标题、URL、摘要、来源日期（未知保持空）和读取时间，两端显示可点击来源。库外查询结果不自动变为可播放曲目，也不证明发行全集。首发、重录、再版、精选集和检索日期须分别判断，资料冲突保留未知。已存在的 MusicBrainz / Last.fm / AcoustID / CAA 候选流程继续复用。

## 上下文摘要与长期记忆

保留用户最后19条可见消息；未摘要消息达到20条且本轮预算至少两次时，用一次模型调用压缩较早内容，并为最终回复保留预算。摘要生成失败仍可继续有限上下文聊天，不将失败结果记为摘要。摘要保存到当前对话，能够查看及清除；属于有损压缩，不保证精确回忆全部原文。更早历史的单次摘要输入最多40条、单条3000字符，超长旧历史仍有上下文限制。

长期记忆仅通过已登录用户的管理界面明确保存、编辑和删除，每用户最多50条、单条1000字符；模型不自动提取、写入或推断记忆。聊天最多使用12000字符的已保存偏好。偏好只是上下文，不提供权限，用户本次指令优先。关闭记忆使用后不发送给模型；删除记忆会清除本人摘要，以减少旧摘要携带过时偏好。删除对话不会删除独立记忆。

摘要和记忆按用户隔离；普通 API/MCP 工具无法代用户保存长期记忆。摘要和长期记忆的开关可在 Web、Android 的「联网与记忆」中管理。iPhone 和 iPad 可在助手的「音乐偏好」中管理已保存偏好，并设置是否在聊天中使用。历史保留设置继续生效。

## 升级与验证边界

升级前一起备份 PostgreSQL 数据库和媒体卷。旧的个人模型和检索凭据不会转为服务器共享配置，升级与回滚见[服务端说明](../../backend-go/README.md)。

协议、检索、权限、预算、来源、缓存、摘要和记忆以合成响应与真实本地 HTTP 夹具验证；真实供应商账号可用性、中文覆盖率、费用及原生搜索模型矩阵需用所有者配置的连接单独检测。未进行真实账号测试时不宣称已通过。

官方依据：[DeepSeek 思考与工具](https://api-docs.deepseek.com/zh-cn/guides/thinking_mode/)、[DeepSeek Responses](https://api-docs.deepseek.com/guides/responses_api/)、[DeepSeek Search / Fetch](https://api-docs.deepseek.com/guides/search/)、[OpenAI 推理](https://developers.openai.com/api/docs/guides/reasoning)、[Tavily Search](https://docs.tavily.com/documentation/api-reference/endpoint/search)。
