# 数据源插件 ABI v3

适用于 Go（`wazero`）后端。运行时不依赖 Python 或 Node。API v2 的 Python ZIP 插件返回 `422 python_plugin_runtime_removed`。

## 包结构

ZIP 根目录包含 `manifest.json` 和入口文件。

```json
{
  "id": "netease",
  "name": "网易云音乐",
  "version": "0.1.0",
  "api_version": 3,
  "runtime": "wasm",
  "entrypoint": "plugin.wasm",
  "capabilities": ["metadata", "lyrics"],
  "network": { "allow_hosts": ["music.163.com", "interface.music.163.com"] },
  "request_pacing": true,
  "settings": [{ "key": "cookie", "label": "Cookie", "type": "secret", "required": false }]
}
```

- `runtime` 只能是 `wasm` 或 `native`。`native` 的入口是包内的 Linux x86_64 或 aarch64 可执行文件。
- `network.allow_hosts` 列出插件允许访问的主机名，必须精确匹配，不支持通配符。列表为空时插件不能联网。

同 ID 替换要求所有者显式提交 `expected_id` 和当前配置的 `expected_version`。同 ABI 通常要求更高的包版本，允许从早期用 ABI 编号的 `3.0.0` 切换到独立编号的 `0.x` 系列。替换保留配置，递增配置版本并停用插件。

## 调用约定

每次调用都新建一个实例。宿主把请求 JSON 写入 stdin，插件把结果 JSON 写入 stdout，然后退出。

请求：

```json
{ "method": "search", "value": "林声 北京", "config": {}, "secrets": {} }
```

响应二选一，stdout 最大 2 MiB：

```json
{ "value": [] }
{ "error": "source_plugin_rate_limited" }
```

| `method` | `value` 输入 | 返回 `value` |
| --- | --- | --- |
| `search` | 查询字符串 | 候选列表：`{ "id", "title", "artists": [], "album", "duration_ms", "release_id", "source_url" }` |
| `metadata` | `{ "candidates": [候选], "include_release": bool }` | 列表：候选字段，加上 `"fields": { "title", "artists", "album", "release_date"?, "track_number"?, "disc_number"? }`、`"cover_url"`、`"raw"` |
| `lyrics` | `search` 返回的单个候选 | `{ "format": "lrc" \| "yrc" \| "krc" \| "qrc", "original", "translation", "romanization" }`，或 `null` |
| `ping` | `null` | `"pong"` |
| `auth_qr_start` | `{}` | `{qr_url?,qr_image_data_url?,session,expires_in?,hint?}`，仅支持 `qr_login` 时提供 |
| `auth_qr_poll` | `{session}` | `{status,session?,secrets?,account?}`，仅支持 `qr_login` 时提供 |

宿主只放行 `^source_plugin_[a-z0-9_]{1,64}$` 和 `lyric_scan_paused` 两类错误码，其余一律归为 `source_plugin_worker_failed`。

歌词格式支持 LRC、YRC、KRC 和 QRC。每个来源按返回顺序检查前 8 个搜索候选，按[版本与时长匹配](lyrics-editing.md#联网歌词版本匹配)排序，最多发起 3 次拉词请求。剪辑版可作为待对齐候选保留。

资料查询只调用一次 `search`，将前 8 个候选合并为一次 `metadata` 请求。宿主对前 8 个详情结果评分，按得分从高到低保留，同分沿用插件顺序。同一来源返回相同封面时优先采用高分结果。资料结果的顶层 `release_id` 会写入候选的 `match.release_id`，资料和封面应用都核对发行锁的来源与发行 ID。插件返回 `source_plugin_rate_limited` 时，宿主为该来源记 15 分钟冷却，资料任务保留 429 分类。歌词扫描仍可查询其他来源，但不会将这次不完整的扫描记入已扫描记录。无可用候选时报告失败，冷却期后允许同一曲目按原选项再次查询。

## 插件扫码登录

插件在 `capabilities` 中声明可选能力 `"qr_login"`，并把接收登录凭据的字段（例如 `cookie`）声明为 `settings` 中的 `type:"secret"`。扫码管理接口只接受服务器所有者的站内会话，普通成员返回 403。扫码不会开启插件或改变其他配置。

1. `POST /api/v1/manage/source-plugins/{plugin}/qr-login/start` 提交 `{}`。未声明能力返回 409 `source_plugin_qr_unsupported`。宿主调用 `auth_qr_start`，要求插件返回 JSON 对象 `session`，并至少提供非空字符串 `qr_url` 或 `qr_image_data_url` 之一。图片只接受标准 Base64 的 `data:image/png;base64,...` 或 `data:image/jpeg;base64,...`，解码后最大 256 KiB，格式须与声明一致。
2. 宿主向客户端返回 200 和 `{login_id,qr_url,qr_image_data_url,expires_in,hint}`。随机 `login_id` 绑定账号、插件和配置版本。会话只留服务进程内存，存活秒数默认 300，最多 300。新建时淘汰已过期项，32 项仍有效时返回 429 `source_plugin_qr_limit`。重启服务后需重新扫码。
3. `POST /api/v1/manage/source-plugins/{plugin}/qr-login/poll` 提交 `{"login_id":"..."}`。不存在、归属不符或过期时返回 200 和 `{"status":"expired"}`。宿主只把当前 `session` 交给插件的 `auth_qr_poll`。插件返回 `waiting` 或 `scanned` 时可替换内存中的 `session`，客户端只收到 `{status}`。插件返回 `expired` 或 `authorized` 时会话失效。
4. `authorized` 必须含非空 `secrets` 对象。每项必须为声明过的秘密字段，值为非空字符串，最多 8000 字节且无控制字符。非法响应返回 502 `source_plugin_invalid_response`。事务内合并新旧凭据、递增配置版本，成功返回 `{status:"authorized",account,plugin}`。其中 `plugin` 为插件列表的公开投影，`configured_secrets` 只列已配置字段名。插件应将临时 Cookie 和授权令牌留在 `session` 或 `secrets` 中，公开提示和账号名不得包含凭据。

手动更改和扫码取得的凭据共用保存流程。每次写入使用随机 AES-256-GCM 密钥，密文保存在 `plugin-secrets/{id}-{新版本}.json`（0600），密钥随对应配置保存在 PostgreSQL。事务提交后清理旧文件。历史明文文件仍可读，下一次更改凭据时转为加密格式。备份与恢复需同时保留数据库和凭据目录，只有其中一份无法解密新文件。

## WASM 宿主导入

WASM 模块的目标是 `wasm32-wasip1`。宿主只提供 WASI stdin、stdout 和 stderr，不挂载文件系统，也不提供 socket。网络请求只能通过下面的导入函数完成：

```text
(import "wildstring" "http_fetch" (func (param i32 i32 i32 i32) (result i32)))
;; http_fetch(req_ptr, req_len, out_ptr_ptr, out_len_ptr) -> status
```

插件必须导出 `ws_alloc(len: i32) -> i32`，宿主用它在插件内存中分配响应缓冲区。

请求 JSON：

```json
{ "method": "GET", "url": "https://music.163.com/api/search/get", "headers": { "Referer": "https://music.163.com" }, "body_base64": "" }
```

响应 JSON：宿主先调用 `ws_alloc` 拿到缓冲区，写入响应，再把指针和长度写进 `out_ptr_ptr` 和 `out_len_ptr`。

```json
{ "status": 200, "headers": { "content-type": "application/json" }, "body_base64": "..." }
```

请求可选 `"no_redirect":true`，仅对本次调用禁用自动跳转。插件可以从 302 响应的 `headers.location` 取得下一跳地址，再发起受白名单校验的请求。存在多个 `Set-Cookie` 时，宿主同时返回以 `"; "` 拼接的兼容字段 `headers["set-cookie"]` 和按原始顺序以 `"\n"` 拼接的 `headers["set-cookie-lines"]`。解析单条 Cookie 应按换行分隔，保留 `Expires` 内的逗号及属性分隔符。

返回值：

| 值 | 含义 |
| --- | --- |
| `0` | 成功（包括 HTTP 4xx 和 5xx，状态码在响应 JSON 里） |
| `-1` | 请求 JSON 无效 |
| `-2` | 主机不在 `allow_hosts` 中，或不是 `https` |
| `-3` | 网络错误或超时 |
| `-4` | 响应超过 4 MiB |
| `-5` | 触发宿主限速 |

## 宿主限制

| 项 | 限制 |
| --- | --- |
| 内存 | 每个实例最多 16 MiB（256 页） |
| 单次调用总时长 | 50 秒，计入网络等待 |
| 单次 `http_fetch` | 超时 15 秒，最多跟随 3 次重定向，每次重定向都重新检查 `allow_hosts` |
| 每次调用的 `http_fetch` 次数 | 最多 16 次 |
| 请求节奏 | `request_pacing` 为 true 时，同一插件前台单次交互最少间隔 350 毫秒，后台扫描按配置间隔且至少 1 秒。交互不缩短已排定的后台间隔，共享来源冷却 |
| 代理 | 宿主按服务器的 `proxy_mode` 发起请求，插件不能自行指定代理 |
| 原生二进制 | 清空环境变量，工作目录设为插件私有状态目录，stdout 最大 2 MiB，超时规则同上；网络不由 `allow_hosts` 限制，只建议安装可信的二进制 |

## 参考插件

[独立插件仓库](https://github.com/qingmuhy744/wildstring-plugin) 提供网易云和酷狗的 WASM v3 包、构建脚本和模拟请求测试。应用仓库使用合成模块检查宿主协议。

## 插件登录过期

当已保存 Cookie 等秘密凭据的插件返回 `source_plugin_auth_failed`，插件列表与配置响应中的 `auth_status` 变为 `expired`，`auth_failed_at` 记录本次连续失效的首次时间。未配置秘密凭据时始终显示 `ok` 和 null。普通网络错误和限速不会改变登录状态。鉴权失败的资料任务保留错误分类，歌词扫描不记为已扫描，凭据恢复后可重新查询。

服务端按插件配置 `version` 向启用的服务器所有者发送[登录过期通知](agent-platform.md#通知)。同一版本的批量查询及恢复后的再次失败均不重复通知。手动保存或清空凭据、扫码授权成功或当前版本的普通插件调用成功后，状态恢复为 `ok`，时间清空。发起扫码和等待确认不清除过期提示。旧版本的调用结果不会改写新版本状态。
