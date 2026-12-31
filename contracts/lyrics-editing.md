# 歌词编辑与网页逐行打点

拥有歌词编辑权限的用户在“编辑歌曲信息 → 歌词”独立编辑和保存歌词，普通用户读取共享的生效结果。歌词只保存数据库覆盖，不写入音频标签或同名歌词文件，并与歌曲基本信息分别保存。

Android 歌词编辑窗口的手动编辑和联网歌词共用整宽滚动区域。正文两侧有留白时，从留白上下滑动可滚动表单，轻点留白与返回键行为相同。未保存时先确认，取消后保留草稿。软键盘展开时收起封面和曲目摘要，优先显示歌词输入区和保存按钮。

直接选用联网候选与通过草案选用共用保存流程。在同一事务中记录原文件歌词、候选、预览偏移、逐字时间和单曲历史。再次选择其他候选后仍可恢复原文件歌词。

Web 单曲联网歌词的「使用此歌词」可直接保存到曲库。预览与试听可选，仅当前展开的候选使用预览时间偏移，直接选用其他候选时偏移为零。保存期间禁止重复提交，失败保留预览和偏移以便重试。服务端确认保存后即更新播放器，后续刷新失败单独提示。

## 接口

下列接口要求有库授权和检查权限的登录会话，写请求和预览要求 `X-Wildstring-Client: web|android|ios|macos`。

- `GET /api/v1/manage/tracks/{id}/lyrics`：返回 `{track_id,version,file_version,source_digest,override,observed,observed_text,effective,text}`。
- `POST /api/v1/manage/tracks/{id}/lyrics/preview`：提交 `{text:string|null}`，使用正式解析器返回 `{kind,source,lines}`，不保存。
- `PUT /api/v1/manage/tracks/{id}/lyrics`：提交 `{version,file_version,text}`，返回更新后的编辑记录。

`text:null` 恢复文件歌词，`text:""` 明确不显示歌词，其余为纯文本或 LRC。`override` 为保存的原文或 null，`observed_text` 为从当前文件歌词整理出的可编辑文本。`version` 从 1 开始；并发保存、托管音频或已解析文件歌词变化导致 409 `lyrics_version_conflict`，不会覆盖其他人的新结果。

保存和恢复版本均要求 `lyrics:write`。查询历史与恢复快照见[单曲历史版本](library-management.md#单曲历史版本)。

Web 保存响应丢失时先只读核对。仅当文件签名相同、覆盖文本或恢复文件歌词的意图相符时视为已保存。读取失败时可重新检查。歌词和时间轴整体保存，冲突面板区分服务器改词与音频文件签名变化。只读预览服务器歌词后可以回到原文本或打轴模式，保留时间、选中行和撤销历史。显式覆盖保存使用核对后的版本和文件签名，恢复文件歌词前显示当前文件歌词。放弃草稿需确认。

上限为 UTF-8 512 KiB、5000 行及 5000 个时间标签，拒绝 NUL、超限和不合法时间；有时间标签时不能混入未标时间的歌词行，以免静默丢句。沿用 [本地歌词解析规则](local-library-assets.md)，保存前可预览排序与相同时间的译文合并结果。

公开读取路径仍为 `GET /api/v1/tracks/{id}/lyrics`，向全部已登录用户开放。增加 `source:"user"`，优先级为人工覆盖 → 同名 LRC → 内嵌 → 同名文本。空覆盖返回 none；重扫不删除覆盖，恢复文件歌词后重新应用文件优先级。

## 指定歌曲扫描歌词

对所选音乐库有编辑权限的用户可向 `POST /api/v1/manage/lyric-scans/preview` 和 `POST /api/v1/manage/lyric-scans` 提交相同的范围。全库使用 `scope=library`，专辑使用 `scope=album` 和 `scope_id`，指定歌曲使用 `{"scope":"tracks","track_ids":["a","b"]}`。仅专辑范围使用 `scope_id`，仅指定歌曲使用 `track_ids`。

指定歌曲时传入 1–500 个非空 ID，每个最多 128 字节，按首次出现去重。格式或数量错误返回 422 `lyric_scan_invalid_scope`。预览只返回 `total` 和 `options`，创建时再次按所选库和当前权限核对曲目。未知、不可用、已移入回收站或跨库的曲目使整次请求返回 404 `track_not_found`。仅有较低角色返回 403，未获库授权返回 404。不会缩小范围或回退到全库。

创建成功返回含 `id`、`total`、`items` 的任务详情。未启用可用歌词插件时返回 409 `source_plugins_disabled`。Web [上传完成后](multiple-libraries.md#添加音乐)沿用默认扫描频率和升级目标，按返回的 `id` 打开任务查看进度与候选。扫描不自动覆盖已有歌词。

## 网页制作流程

1. 粘贴或编辑歌词，每句一行，也可直接编辑 LRC。
2. 进入“逐行打点”，选择播放这首歌；共用现有音频元素与真实时间线。编辑其他歌曲不会自动替换正在播放的歌曲，只有明确点击播放才切换。
3. 听到下一句开始时按空格，或点击“下一句（空格）”；记录整曲真实毫秒位置，切换当前句和下一句。第一下记录第一句起始时间；支持中间空行作为间奏。输入框中的空格、长按重复及输入法组合不触发打点，暂停/缓冲/跳转期间不记录时间。
4. 可选中句子重新打点，撤销最近操作，逐句输入秒数、试听或统一偏移。已标时间必须非递减，完成全部句子后才能生成同步歌词；允许相同时间的译文。
5. 预览和试听，再保存；支持导出 UTF-8 `.lrc`。未全部打点不能把未打点句子虚构为 0 秒。纯文本仍可直接预览并保存。

保存不重新加载音频源；当前网页的全屏歌词会重新读取。其他已打开的客户端通过既有刷新/重新读取获得新歌词，首批没有跨设备实时推送。自动校准需管理员授权支持歌词的计算节点。

流程参考 [LZL 歌词工具](https://lzltool.com/audio-lrc)，直接使用服务端曲库音频，无需重新上传歌曲。快捷键按本项目约定使用空格切句。


## 校准时间与生成逐字时间

编辑器允许为未保存文本生成时间，也可从站内已审核的[歌词修订草案](agent-platform.md)启动。已有同步歌词且知道偏移量时可以直接预览平移，无需计算节点。校准接口均要求当前曲库授权和 `lyrics:write`，写请求还需客户端标头。计算完成只产生候选。关闭预览、取消任务或计算失败均保留生效歌词。

以下路径相对于 `/api/v1/manage/tracks/{id}/lyrics`。

| 方法与路径 | 行为 |
| --- | --- |
| `POST /alignments` | 提交编辑记录的 `version`、`file_version`、`source_digest`，以及 `mode` 和 `schedule`。纯文本用 `align`，同步歌词用 `calibrate`。可附未保存的 `text`，或 `revision={draft_id,draft_version,preview_digest}`，两者互斥。返回 202 与 `job_id`、`draft_digest`。 |
| `GET /alignments` | 查看本人此曲尚未应用的最近任务。草案界面传 `draft_id`。 |
| `GET /alignments/{job_id}` | 默认 `strategy=align` 逐行合并。传 `strategy=shift` 按建议整体平移，或另传整数 `offset_ms`。使用 `manual` 代替任务 ID 并显式指定平移量，可直接预览已保存歌词。 |
| `POST /alignments/{job_id}/apply` | 提交版本、文件签名、来源摘要、`strategy`、`offset_ms`、`preview_digest` 及 `idempotency_key`。成功返回 `applied_version`。同一请求重试不重复写入，版本或预览变化返回 409，须重新核对。 |

调度与取消通过 `/api/v1/compute/jobs/{job_id}` 的状态、`PATCH /schedule` 和 `POST /cancel` 完成。`schedule.mode` 默认为 `after_episode`。支持分片恢复的节点可选 `after_chunk`。选择 `dedicated` 须提交已授权节点的 `worker_id`。节点清单来自 `GET /api/v1/compute/workers?track_id=…`。Web 按账号在当前浏览器保存上次选择，节点不可用时由用户改选。

修订联动沿用 [歌词文字修订](agent-platform.md#歌词文字修订) 的授权。提交和预览均核对同一账号、曲目、草案版本和批准摘要。Worker 接收修订后的唱词与原行 ID，不接收草案、理由或证据。最终确认在一次事务内保存歌词、历史、草案结果和站内撤销凭据。未完成的计算不改变草案的批准状态。

Worker 协议 V1 的 `lyrics_align` 任务仅含唱词 `lyrics_text` 及顺序对应的 `lyrics_line_ids`。校准时带原时间，`lyrics_lead_ms=0`，播放器视觉提前量不入库。各行 ID 绑定源快照及行序号，重复副歌各有独立 ID。已有 ID 时节点不得再合并同时间行或重排。服务端保留署名、同时间合并的译文及独立翻译和音译层。节点回传 `lyrics_result.bundle.lines` 与同序 `line_diagnostics`，逐项检查行数、`line_id`、正文、置信度、时长、字词顺序和区间。只使用匹配的时间和逐字数据。

预览逐行返回原文与候选、时间、逐字边界、低可信标记和试听区间。建议平移量取非低可信唱词行的新时间减旧时间的中位数，正值延后。原始与去偏后的绝对偏差中位数只衡量候选相对旧时间的变化，不能代表音频真值误差。整体平移同步移动各层行与字词边界，出现负时间则拒绝。逐行对齐按[歌词视图](lyric-view.md)的关联关系移动译文和音译。

确认时在同一事务核对来源、草案与实际候选，保存可编辑文本、结构化 `portable_bundle`、历史和幂等记录。草案同时记为已应用。恢复沿用[单曲历史版本](library-management.md#单曲历史版本)。不修改原音频、导入源或同名歌词文件。
