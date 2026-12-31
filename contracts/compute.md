# 转写、歌词校准与文本向量任务

路径均相对 `/api/v1`。服务端与 Worker 使用协议 V1，须同步更新。升级前停旧节点，备份数据库。迁移保留旧的任务 ID、逐字稿和审核记录，将运行中的旧任务退回队列。未升级的节点不参与派发。需要回退时停止派发，使用升级前备份并同步恢复节点版本。

## 授权与领取

- 实例所有者在「管理中心 → 算力与任务 → 算力节点」管理令牌。通过 `PUT /podcasts/transcription-workers/{worker_id}/libraries` 提交完整的 `library_ids` 列表。新节点无音乐授权，空列表收回全部。节点声明支持 `lyrics_align` 后，还需此项曲库授权。
- Worker 在 `/podcasts/transcription-jobs` 下使用独立 Bearer 凭据，每次发送 `X-WildString-Worker-Protocol: 1`。领取和提交结果时，节点同时发送 `protocol_version: 1`。请求头缺失、版本不匹配或请求体声明不同版本均返回 426。早期实现即使标注为 V1，未发送协议头也需更新。HTTP 路由的 `v1` 只表示应用 API 路径。令牌仅用于节点协议。
- `POST /transcription/worker/claim` 与原有 `POST /podcasts/transcription-jobs/claim` 共用协议。节点通过 `capabilities.job_types` 声明支持的任务类型。请求体顶层的 `wait_sec` 可取 0–25 的整数，越界返回 422。省略或传 0 时无任务立即返回 204。正数表示最多等待的秒数，等待期间不占数据库事务。同一服务进程收到新任务后立即唤醒等待者，各自按权限、能力和优先级重新领取。到期再查一次，仍为空返回 204。客户端断开时停止等待。
- 单次领取返回一个任务和 600 秒租期，音频任务另带任务音频入口。节点仍通过 `/podcasts/transcription-jobs/{job_id}/progress` 更新阶段、分片和用时，续租期间应检查取消。失去租约返回 409。使用 `Idempotency-Key` 重发同一结果可得到幂等确认。
- 播客的 `transcribe` 和 `voiceprint_only` 使用单集 ID。补声纹时传当前已校订的分组，缺少校订稿才用原稿。补提取不写回文字、时间、人工绑定及审核状态。详见[播客人物](podcast-people.md)。
- `lyrics_align` 使用曲目 ID。领取、下载和提交时核对请求人的编辑权限、曲库访问、节点授权、曲目状态和文件签名。任务只携带实际唱词、对应行 ID 和必要元数据，音频仅能通过绑定节点和任务租约的 `/{job_id}/audio` 获取。完成后校验 `lyrics_result` 并保存候选。站内确认才生效，详见[歌词编辑](lyrics-editing.md)。

## 有声书章节

有声书沿用协议 V1 的 `transcribe` 任务及领取、续租、取消、重试和幂等完成流程。实例所有者通过 `PUT /podcasts/transcription-workers/{worker_id}/book-libraries` 提交独立的 `library_ids`，缺省无书库权限，传空数组收回。授权不影响音乐库。可授权本地书库和 [Google Drive 书库](bookshelf.md#google-drive-书库)，包括只读目录。领取、请求音频和提交结果时，服务端核对 Drive 连接和对应音轨的可用状态。读取音轨时校验文件摘要，节点只通过服务端的任务音频入口获取章节。

配套 Worker v0.1.1 在常规领取的 `capabilities.job_types` 中声明 `audiobook`。仅对此类节点且仅在已授权书库下派发。任务用 `book_id` 和 `chapter_index` 指明音频，不带 `episode_id`。领取、获取音频、提交均检查请求人权限、书库、授权和文件及区间快照。服务端使用 FFmpeg 和 libopus 裁剪本章，通过任务音频入口提供给节点。限定 `nas_only`，关闭声纹提取。只需升级参与有声书的节点，未声明新能力的 V1 节点仍可处理原有任务。

## 文本向量

播客文本需要独立授权。实例所有者通过 `PUT /podcasts/transcription-workers/{worker_id}/podcast-libraries` 替换节点的播客文本范围。新节点和升级前已有节点均默认无权处理。传 `{"library_ids":["family"]}` 授予列出的播客库，传 `{"global":true}` 覆盖全部现有及未来播客库，传 `{"library_ids":[]}` 撤销。全局授权不能同时指定非空库列表。节点清单用 `podcast_library_ids` 和 `podcast_global` 表示该范围。此授权不改变音频转写和补声纹任务的派发。

播客文档每批至多 16 条，来自同一集的纯文本 Show Notes 或已就绪逐字稿。领取、续租和提交均核对挂载、授权和来源。撤权或原文失效会作废对应批次，旧任务可能返回 404。收回最后一份有效授权后清除节目派生索引。详见[库内播客搜索](podcast-search.md#库内内容搜索)。

在「算力节点」为可信节点授予书库权限。此授权同时适用于有声书转写与语义搜索。节点实际接收哪些任务取决于本次领取声明。处理私人笔记还需本人单独授权。领取、续租与提交时，服务端重新核对节点的书库授权、来源及当前访问权限。撤销节点或收回书库授权时，相关文本租约失效。最后一个节点失去该书库授权时，服务端清除此库的向量索引。重复保存相同授权不会打断任务。

- 常规领取的 `capabilities.job_types` 须包含 `text_embed`，并同时声明 `text_embed: true`、`embedding_model: "Qwen/Qwen3-Embedding-0.6B"` 和整数 `embedding_dim: 1024`。声明不匹配返回 422。声纹模型与文本向量模型各自独立。仅做文本向量的节点可用 `job_types: ["text_embed"]`、`engines: []` 和 `voiceprint: false`。
- 任务返回 `job_id`、`job_type: "text_embed"`、`lease_sec` 和非空 `items`。每项有唯一 `id`、非空 `text` 和 `purpose`。查询用 `query`，可附检索指令 `instruction`。建索引用 `document`，编码原文。任务不提供音频地址，访问 `/{job_id}/audio` 返回 404。
- 进度阶段为 `embedding`，`chunk` 和 `total_chunks` 表示已完成批数和总批数。取消或失去租约后停止推理并丢弃部分结果。任务输入无效时向 `/{job_id}/fail` 上报 `invalid_text_embed_job` 和 `retryable: false`。服务端只保留已知错误码，不保存可能包含原文的错误详情。文档任务遇到可重试错误时退避，含首次领取最多尝试三次。查询失败直接回退到关键词检索。
- 向 `/{job_id}/complete` 提交同一协议版本、任务类型、`embedding_model`、`embedding_dim` 及 `vectors`。每项原样返回 `id` 和 L2 归一化的 `embedding`。服务端按输入顺序核对数量和 ID，检查每个向量包含 1024 个有限 float32 数值且非全零。模型或向量不匹配返回 422，整批不写入。文档向量按来源版本写入索引，查询向量只供本次检索。

## 设备分工

节点通过 `--job-types` 或 `WILDSTRING_WORKER_JOB_TYPES` 在启动时声明可接受的任务。在管理中心核对实际生效的任务类型及书库、曲库授权。按任务来源筛选节点，转写模式不会改变授权或路由。

| 节点承担的工作 | 配置值 |
| --- | --- |
| 仅有声书（含评书章节） | `audiobook` |
| 播客及补声纹 | `transcribe,voiceprint_only` |
| 仅歌词 | `lyrics_align` |
| 仅文本向量 | `text_embed` |
| 全部已安装能力 | `auto` |
| 有声书和播客（含补声纹） | `audiobook,transcribe,voiceprint_only` |

先升级服务端再启用新能力。单独的 `transcribe` 只领播客，不会获取有声书。无曲库、书库授权的节点不能获取相应媒体。评书仍沿用来源对应的转写任务。

## 调度

`GET /compute/workers?track_id=...` 仅允许服务器所有者查看该曲目可用的歌词节点。歌词任务支持整集结束后接手（默认 `after_episode`）、分片后优先（`after_chunk`）、指定节点（`dedicated` 和 `worker_id`）。指定节点离线时保留选择。版本冲突或已开始的任务不可改派。

| 临时领取声明 | 时机及限制 |
| --- | --- |
| `priority_only` | 播客进度响应给出 `priority_pending=true` 后，在分片落盘处领取一首 `after_chunk` 歌曲。须已声明支持安全切换并续租原任务。 |
| `prefetch_only` | 仅领取未暂停的批量播客转写或授权书库已排队的有声书章节。章节独立排队，不要求有播客批次号。节点只上报自身支持的转写类型，共用一个预取槽。预取已占用租约，切换前确认任务未被取消。 |
| `before_prefetch` | 当前转写结束、下一个任务已预取时，只查询当前节点可处理的歌词任务。包括整集后执行和指定节点的任务。 |

临时声明只缩小本次领取范围，不修改常驻能力，也不派发文本任务。常规领取先派发交互查询，再派发音频单项和批量任务，最后派发后台文档索引。已领取的任务继续运行。下载等临时错误可限次退避，永久错误保留失败原因。节点可在 `metrics.stage_seconds` 上报各阶段用时。服务端保存领取和确认时间。时间重叠的阶段不可直接累加为端到端耗时。

## 站内任务管理

- `GET /compute/jobs/{job_id}` 返回业务状态、版本、阶段和等待原因。音乐任务只允许提交者在仍有对应权限时查看，不返回私有快照。使用 `PATCH /compute/jobs/{job_id}/schedule` 提交版本及新模式，使用 `POST /compute/jobs/{job_id}/cancel` 取消未完成任务。
- [节目页多选](podcast-progress.md#服务端逐字稿)在确认时创建批次。节目管理者可在「转写任务」查看，`GET /compute/batches?podcast_id=...` 读取最近批次，`GET /compute/batches/{batch_id}?offset=...` 读取单集详情。预取已领取的任务计为运行中。
- `POST /compute/batches/{batch_id}/actions` 支持 `pause`、`resume`、`cancel_waiting` 和 `retry_failed`。暂停只阻止后续派发，取消等待项不会中止已领取任务。重试跳过该集已有更新任务的记录。任务总数包含提交时跳过项。待完成音频按未完成单集的完整时长统计，缺时长独立计数。预计耗时根据近期完成任务粗估，暂停或样本不足时不显示。

## 节点负载

实例所有者可在「管理中心 → 算力与任务 → 算力节点」查看。沿用 `GET /podcasts/transcription-workers`。管理页可见时定期刷新，重回页面立即读取。刷新保留展开状态、正在填写的名称和未保存的授权。失权清空列表及刚创建的令牌。只有所有者能指定节点。其他有编辑权限的用户可按曲目授权提交自动调度的歌词任务，任务和批次不返回节点名称及标识。播客单集逐字稿与批量转写预览只用 `transcription_available` 和 `transcription_online` 表示转写服务是否已配置和在线，不返回全服节点数量。

- `queue` 分别统计可派发的播客转写、有声书转写、补声纹、歌词任务和文本向量任务。`queue.text_embed` 按任务数统计已排队的查询和文档批次。暂停、退避、租约过期、已预取单列。未分配的任务只在全局统计一次。读取页面不会触发派发、续租或回收。
- 文本任务只显示类型、批次进度和节点能力，包含模型与维数。管理页和列表接口不展示查询、原文、书名或向量。站内 `/compute/jobs/{job_id}` 及其管理操作对文本任务返回 404。
- `workers[].jobs` 只包含有效租约，角色为当前任务、暂挂或预取。分片插入校准时保留原集的进度。离线但租约尚未过期时显示待重新连接。标题来自服务端，不回传任务中的歌词、音频地址或声纹。后台预取的下载与切分心跳保留预取标记，直到节点将该任务标为当前任务或进入推理阶段。
- `recent` 列出近期转写倍率、最近一次转写从领取到完成的时间和已上报的阶段耗时。按最近最多 10 个播客或有声书转写任务的有效音频秒数除以处理时间计算倍率，重叠的预取时间只计一次。歌词和补声纹任务不混入。显卡名称或总显存变化时重新统计，短暂无传感器读数时保留上次硬件标识。
- `/claim` 和 `/progress` 请求体的可选顶层 `telemetry` 携带 `version`、`models_loaded`、`active_job_id`、`gpu` 与 `tuning`。仅接受[采样模型](../backend-go/worker_protocol.go)定义的指标。节点提供的任务 ID 只能协助排列自己的有效租约。每台节点只存一份最新采样，吊销时删除。页面的更新时间指读取时间，节点采样时间指服务端接收时间。超过在线窗口后不展示硬件数值，零利用率属于有效数据。
- GPU 利用率、整卡显存和温度取决于传感器。分配量和峰值属于节点进程，整卡使用量还包括其他进程。缺少硬件数据不阻断任务。节点无需开放本机状态页。不要将日志、地址、路径、凭据或环境文件上传为采样。

### 节点本地配置

在独立 Worker 的配置文件中设置 `WILDSTRING_TUNING_MODE`。管理中心只显示节点实际上报的模式、参数和来源，无法远程写入设置。

| 模式 | 用途 |
| --- | --- |
| `auto` | 沿用硬件默认值和本机可用的测量结果，保留手工指定的参数。 |
| `bounded` | 用 `WILDSTRING_VRAM_LIMIT_MIB` 给出显存预算，`WILDSTRING_WAIT_LIMIT_SEC` 给出可接受的单曲等待目标。它们用于选择参数，无法保证硬件峰值或排队时延。 |
| `fixed` | 固定参数，适合复现实验或手动管理设备。 |

在 `auto` 或 `bounded` 下，使用 `WILDSTRING_TUNING_PREFERENCE` 或 `--tuning-preference` 选择偏好。下面的分片秒数是目标值，实际切点会寻找邻近停顿。

| 偏好 | 行为 |
| --- | --- |
| `auto` | 在[已测的本机 MOSS 配置](../docs/research/worker-benchmark-round1.md)或积累了足够有效转写样本后优先考虑批量策略。按转写速度和单曲等待目标缩短分片。其他配置从设备基线开始。 |
| `batch` | 批量优先，目标 360 秒，允许预取下一集或下一章。 |
| `interactive` | 交互优先，目标 180 秒，允许预取下一集或下一章。 |

例如以下配置让节点按本机转写速度和一分钟等待目标选择策略。单曲提交者仍须选择“分片后优先”才会在播客分片边界插入。只需在节点本地修改配置，重启该 Worker 后生效。

```dotenv
WILDSTRING_TUNING_MODE=bounded
WILDSTRING_TUNING_PREFERENCE=auto
WILDSTRING_WAIT_LIMIT_SEC=60
```

- 显式指定的分片、预取和驻留值优先。希望自动选择时，移除这些覆盖项。设置 `WILDSTRING_WORKER_PREFETCH=0` 会锁定关闭预取。设备基线、显存预算、显存不足回退与等待目标会约束自动选择。策略在任务边界重算，停止新预取时仍处理已领取的任务。
- `telemetry.tuning.preference` 表示本地偏好，`strategy` 为生效策略（`baseline`、`batch`、`interactive`、`custom`）。实际分片和预取以 `chunk_target_sec`、`prefetch` 为准。管理页在偏好和策略不同时分开显示，固定模式显示手动指定。没有新鲜采样时不推断策略。
- `vocal_cache_enabled` 表示人声缓存开关，不代表每次请求命中。启用歌词校准的节点默认可在本地复用同一音频、同一人声分离配置的结果。改词后重新对齐，不复用旧时间轴。使用 `--no-vocal-cache` 禁用。

更换显卡后，先比较同模型、同精度的处理倍率、单曲等待和异常重试。时长和显存预算不足以预测提速比例。模型和声纹库不会因管理页刷新而切换。
