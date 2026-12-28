# 日志等级与诊断调用栈

服务端将诊断事件写入 PostgreSQL 的 `go_diagnostic_events` 表，使用有界队列异步写入，按 trace 关联并保留七天。

## Android 本机诊断

「设置 → 关于 → 开发者选项」默认关闭，不自动上传。开启调试日志后，在当前进程内保留最近五分钟、最多 500 条事件。仅记录固定的页面类别、操作结果、返回处理分支、播放错误码和会话恢复结果。详细记录单独开启，额外采集耗时至少 50 毫秒的帧，十分钟后自动结束。关闭调试日志、退出账号、切换服务器或进程结束时清空。预览后由用户选择复制或分享。

不采集书名、阅读正文、输入内容、账号、地址、凭据、触点坐标或请求响应正文。未观察到应用回调时不能反推系统是否发出了返回。原有播放诊断由用户按需查看，闪退报告单独保存。新的闪退报告仅保留异常类型、调用位置和设备构建上下文，旧报告的异常原文不进入预览、复制或分享。

## 设置与权限

- `GET /api/v1/manage/diagnostics/status` 和诊断包保留 `version` 与可选构建信息 `build`（同认证状态接口）。状态接口的 `logging` 返回 `level`、`capture_stack`、`debug_until`、`debug_module` 及存储状态。
- `PUT /api/v1/manage/diagnostics/settings` 接受 `{level:"INFO"|"WARNING"|"ERROR",capture_stack:boolean}`，返回完整 logging 状态。默认为 INFO、开启调用栈。请求为完整替换，省略字段使用默认值；未知字段、非法等级和非布尔值返回 422。
- 读取与写入均要求所有者会话；写入另要求客户端请求头。非所有者返回 403，未登录返回 401。持久化失败返回 503 `diagnostic_settings_unavailable`，保留当前生效设置。
- 设置写入 PostgreSQL 的 `go_diagnostic_settings` 表，保存成功立即作用于新事件和控制台日志，重启后恢复。关闭调用栈不会删除历史记录。
- DEBUG 不能作为常驻等级。现有 `POST /api/v1/manage/diagnostics/debug {minutes:0..15,module:"outbound"|"agent"|"all"}` 临时开启所选模块的 DEBUG，覆盖常规最低等级；到期、主动关闭或重启后结束。其他等级仍遵循常规阈值。

## 等级与错误定位

INFO 用于正常运行，WARNING 用于警告和请求 4xx，ERROR 用于请求 5xx 和未处理异常；CRITICAL 保持原等级，始终高于 ERROR。成功的健康检查和串流请求摘要继续使用 DEBUG。

异常事件保留 `exception_type`。开启调用栈时，新增 `stack:{exceptions:[{type,relation,frames:[{module,function,line}],frames_truncated}],chain_truncated}`。首个异常的 relation 为 `raised`，后续沿 Python 显式 cause 或未抑制 context 记录为 `cause`／`context`；遵守 `raise ... from None`。最多五个异常，每个保留最后 32 帧，截断明确标记。

只采集代码定位信息，不格式化异常原文、源代码行、局部变量或绝对路径。普通日志正文仍不写入诊断；logger 异常、请求未处理异常、资料来源 worker／任务及助手模型／任务失败可记录调用栈。历史事件没有 stack 时，客户端继续正常展示摘要；不能恢复此前未采集的栈。

Web 管理中心的「诊断」区分采集设置与查询筛选，提供调用栈开关、最低等级选择及错误栈展开。事件查询、JSONL 和诊断包共享相同的结构化数据。

## 验证边界

本地验证使用隔离测试目录和合成异常，不读取个人曲库，不调用真实模型或外部资料来源。实现、自动化测试、浏览器视觉验收和正式部署分别记录。
