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

上表字段与 Python v2 适配器的返回结构一致。宿主只放行 `^source_plugin_[a-z_]+$` 和 `lyric_scan_paused` 两类错误码，其余一律归为 `source_plugin_worker_failed`。

歌词格式支持 LRC、YRC、KRC 和 QRC。资料结果的顶层 `release_id` 会写入候选的 `match.release_id`，资料和封面应用都核对发行锁的来源与发行 ID。插件返回 `source_plugin_rate_limited` 时，宿主为该来源记 15 分钟冷却，资料任务保留 429 分类。歌词扫描仍可查询其他来源，但不会将这次不完整的扫描记入已扫描记录。无可用候选时报告失败，冷却期后允许同一曲目按原选项再次查询。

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
| 请求节奏 | `request_pacing` 为 true 时，同一插件前台单次交互最少间隔 350 毫秒，后台扫描按配置间隔且至少 1 秒。交互不缩短已排定的后台间隔，共享来源冷却 |
| 代理 | 宿主按服务器的 `proxy_mode` 发起请求，插件不能自行指定代理 |
| 原生二进制 | 清空环境变量，工作目录设为插件私有状态目录，stdout 最大 2 MiB，超时规则同上；网络不由 `allow_hosts` 限制，只建议安装可信的二进制 |

## 参考插件

[独立插件仓库](https://github.com/qingmuhy744/wildstring-plugin) 提供网易云和酷狗的 WASM v3 包、构建脚本和模拟请求测试。应用仓库使用合成模块检查宿主协议。
