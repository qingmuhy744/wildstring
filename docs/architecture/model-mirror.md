# 本机朗读与翻译模型镜像

服务端为登录设备提供只读 GGUF 文件。只有服务器所有者能触发预取和清理。设备可从本服或公开上游获取文件，本机推理产生的音频和译文留在设备上。列清单、读取文件和查询进度均不会触发外网下载。

## 清单与来源

`GET /api/v1/models/on-device` 返回 `{packs,attribution}`。每个包有 `pack_id`、`version`（Hugging Face 提交号）、`source`（原仓库）、`license` 和 `files`。两站的提交号分别固定，[服务端白名单](../../backend-go/model_mirror.go)记录文件路径、长度和 SHA-256。更新模型时应复核两站对应提交的元数据，确保同一文件具有相同的长度和摘要。

| pack_id | 来源与许可证 | 固定版本 | 文件名 | 字节数 |
| --- | --- | --- | --- | ---: |
| `zonos3-mini` | `Zyphra/ZONOS3-Mini` · `Apache-2.0` | [ModelScope](https://www.modelscope.cn/api/v1/models/Zyphra/ZONOS3-Mini/repo/files?Recursive=true&Revision=f2777cbb7080fccecd0dc9a926e690a4003f814e) · [Hugging Face](https://huggingface.co/Zyphra/ZONOS3-Mini/tree/8843977b1f3340c2bd8d7082692809ad5189e33c/gguf) | `backbone-ptq.gguf` | 663150624 |
| `zonos3-mini` | 同上 | 同上 | `zac-keep2.gguf` | 452325440 |
| `hy-mt3-1.8b-q4_k_m` | `tencent/Hy-MT3-1.8B-GGUF` · `Apache-2.0` | [ModelScope](https://www.modelscope.cn/api/v1/models/Tencent-Hunyuan/Hy-MT3-1.8B-GGUF/repo/files?Recursive=true&Revision=ba88b1a5e7d2a60343dae8fd5842819ed039278a) · [Hugging Face](https://huggingface.co/tencent/Hy-MT3-1.8B-GGUF/tree/02969629feae5b30a9c084179517a5de188f8862) | `Hy-MT3-1.8B-Q4_K_M.gguf` | 1348432160 |

各文件包含以下字段。

| 字段 | 含义 |
| --- | --- |
| `filename` | 区分大小写的白名单文件名 |
| `server_cached`、`size_bytes` | 本服是否有完整且校验通过的文件及其可下载字节数。未就绪为 `false` 和 `0` |
| `expected_size_bytes`、`sha256` | 各来源共用的期望字节数和小写十六进制摘要。未缓存时也会给出，客户端从任一来源下载后均应核验 |
| `lan_url` | 本服相对路径，沿用当前会话 |
| `modelscope_url`、`huggingface_url` | 对应版本的上游 HTTPS 地址。直接下载时不要携带撒野会话 |

`attribution` 包含 `project`、`license`、`url`，致谢 [kyoro1123/baybook](https://github.com/kyoro1123/baybook)（GPL-3.0）的本机模型选型与双源下载设计。该致谢与模型权重的许可证分列。

## 读取

`GET /api/v1/models/on-device/{pack_id}/files/{filename}` 支持 HEAD、Range、If-Range 和条件请求。ETag 是双引号包裹的 SHA-256。有效范围返回 206 和 Content-Range，超出文件范围返回 416。路径参数只用于精确匹配白名单，本服路径一律从白名单构造。

未登录返回 401。未知包或文件分别返回 404 `model_pack_not_found`、`model_file_not_found`。文件缺失、未下载完、仍在核验或校验失败返回 404 `model_not_cached_on_server`，客户端可选择公开上游。模型包按文件发布，多文件包需等所有文件就绪才能整包从本服获取。

## 所有者管理

Web 入口在「管理中心 → 算力与任务 → 算力节点 → 端侧模型镜像」。仅所有者可见。下载或核验时按包轮询，完成或离页后停止。清理需再次确认，只影响服务器缓存。

管理路径为 `/api/v1/manage/on-device-models/{pack_id}`，遵守[账号契约](../../contracts/users-and-access.md)。普通账号返回 403。写请求需要 `X-Wildstring-Client`。

| 操作 | 结果 |
| --- | --- |
| POST 管理路径加 `/prefetch` | 无需请求体。返回 202 和 `{pack_id,status}`。新任务为 `downloading`，同包重复请求复用当前预取任务或返回 `ready`。独立核验已有文件时返回 409 `model_prefetch_in_progress`，等核验结束后可再提交。空间预检失败返回 507 `model_storage_error` |
| GET 管理路径（HEAD 只取响应头） | 返回 `{pack_id,status,downloaded_bytes,expected_size_bytes,error?}`。已下载字节包含保留的断点，只有 `ready` 表示整包可用 |
| DELETE 管理路径 | 返回 204，清理该包各版本及临时文件。下载或核验时返回 409 `model_prefetch_in_progress` |

## 缓存、核验和恢复

镜像存放在媒体卷的 `cache/model-mirror/{pack_id}/{version}/`。日常备份可以排除 `cache/`。状态有 `idle`、`partial`、`downloading`、`verifying`、`ready` 和 `failed`。任务与错误只保留在当前进程中，重启后从文件恢复。

- 启动时后台核验。每个文件的 `.verified` 侧车记录清单 SHA-256、长度、纳秒修改时间和 inode。匹配时复用结果，缺失或不匹配时在后台流式计算摘要。列表和状态请求只检查文件元数据。发现替换后立即停止提供该文件并触发复核，失败后清除失效标记。核验期间为 `verifying`，读取前再比对已打开文件的身份。
- 开始预取或续传前，用 `statfs` 检查媒体卷可用空间。至少需要整包剩余字节数加 512 MiB，已就绪文件和可续传的 `.part` 计入进度。空间不足或探测失败时保留原断点，不创建新文件。
- 预取沿用实例出站代理。每个文件先请求 ModelScope，失败再试 Hugging Face。已写满的 `.part` 先核验，通过后无需访问上游。断点续传按 `.part` 的字节数发送 Range，206 必须匹配起点、终点和总长度，200 从头覆盖。后台流式核验完整临时文件（含断点前缀），大小与 SHA-256 都匹配后才原子改名并写侧车。再次预取跳过已就绪文件。

| 失败码 | 处理 |
| --- | --- |
| `model_source_unavailable`、`model_download_incomplete` | 检查网络和代理，重试时可续传 |
| `model_invalid_range` | 上游断点响应不匹配，保留原有断点 |
| `model_size_mismatch`、`model_checksum_mismatch` | 文件超长或摘要不符，丢弃损坏的临时文件 |
| `model_storage_error` | 检查媒体目录写入权限与可用空间 |

[测试](../../backend-go/model_mirror_test.go)使用本地双源 HTTP 服务、合成字节和隔离 PostgreSQL。可运行 `make go-test-pg GO_TEST_FLAGS='-run ^TestModelMirror -count=1 -race'`，无需下载权重。
