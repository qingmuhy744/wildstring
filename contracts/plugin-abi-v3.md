# 数据源插件 ABI v3

适用于 Go（`wazero`）与 Rust（`wasmi`）后端。运行时不依赖 Python 或 Node。API v2 的 Python ZIP 插件返回 `422 python_plugin_runtime_removed`。

## 包结构

ZIP 根目录包含 `manifest.json` 和入口文件。

```json
{
  "id": "netease",
  "name": "网易云音乐",
  "version": "3.0.0",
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
| `lyrics` | `search` 返回的单个候选 | `{ "format": "lrc" \| "yrc", "original", "translation", "romanization" }`，或 `null` |
| `ping` | `null` | `"pong"` |

上表字段与 Python v2 适配器（`plugins/community_adapters.py`）的返回结构一致。宿主只放行 `^source_plugin_[a-z_]+$` 和 `lyric_scan_paused` 两类错误码，其余一律归为 `source_plugin_worker_failed`。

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
| 请求节奏 | 与 v2 相同：`request_pacing` 为 true 时，同一插件请求之间至少间隔 800 毫秒，扫描任务可调大间隔 |
| 代理 | 宿主按服务器的 `proxy_mode` 发起请求，插件不能自行指定代理 |
| 原生二进制 | 清空环境变量，工作目录设为插件私有状态目录，stdout 最大 2 MiB，超时规则同上；网络不由 `allow_hosts` 限制，只建议安装可信的二进制 |

## 参考插件

`plugins/wasm/netease/` 是用 Rust 编写、编译到 `wasm32-wasip1` 的网易云参考实现，Go 与 Rust 宿主都用它来验收。
