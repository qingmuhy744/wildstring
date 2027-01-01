# 曲库管理接口

首批管理页在 schema 11 引入；当前 schema 以 `backend-go/migrations.go` 为准。`/api/v1/manage` 要求 `library:inspect`，写操作另按各接口校验权限，写请求和模型测试还要求 `X-Wildstring-Client: web|android|ios|macos`。Go 服务负责接收请求和执行后台任务。

## 概览与设置

- `GET /overview`：曲目总数、不可用数、音频大小、可用专辑/艺人数、导入源/托管库/运行目录及所在文件系统剩余空间、最近扫描、活动任务、曲库名称、应用/数据库版本，以及与认证状态接口同格式的可选构建信息 `build`。
- `PUT /preferences`：提交 `{name, version}`，持久化当前曲库的显示名称；版本过期返回 409。
- 概览展示当前库的路径和网络部署配置。所有者在「存储与曲库」使用[服务器目录选择器](multiple-libraries.md#曲库与授权)，已有库通过显式迁移切换托管目录。Docker 中返回容器路径和服务端连接地址。

单库概览与[多库汇总](multiple-libraries.md#浏览和写入)都排除回收站。总曲目包含保留的缺失或不可读记录，另外列出不可用数量。专辑和艺人只统计可用曲目，多库汇总的专辑数按库相加。大小来自数据库记录，不递归测量整个卷；剩余空间来自所在文件系统，多个目录可能共用同一磁盘。

## 导入与扫描任务

Android 音乐页仅在能唯一确定当前库且有该库管理权限时，在更多菜单显示扫描操作。使用 `POST /api/v1/manage/library/scan` 和 `X-Wildstring-Library` 指定目标。请求期间禁用重复操作，冲突时提示任务占用，失权时移除入口并刷新权限。

- `POST /jobs`：提交 `{kind: "import"|"scan", full: false|true}`，返回 202 和任务。导入复制新文件并扫描，扫描只检查托管库，`full` 要求重新读取全部标签。[批量重排](#批量重排托管文件)与[音频标签写回](#显式写回托管副本标签)也使用这一接口。
- 音乐库管理卡片的快捷菜单和详情页可为有来源的启用本地库提交扫描。请求通过 `X-Wildstring-Library` 指定目标库。创建库不提交扫描任务。
- `GET /jobs?limit=20&offset=0`、`GET /jobs/{id}`：分页任务历史和单项状态。包含关联导入/扫描记录、当前计数与最多 100 条逐文件错误；不伪造全库处理百分比。
- 状态为 `queued`、`running`、`completed`、`completed_with_errors`、`failed`、`interrupted`。网页任务历史从本功能启用后开始记录；既有 CLI 扫描可在“最近扫描”查看。

任务保存在 PostgreSQL 的 `music_jobs` 中。每个音乐库最多有一个排队或执行中的任务。同库提交相同的任务类型、重扫范围、来源与路径时返回已有任务，其他请求返回 409。后台按创建时间领取任务，并核对发起人的库权限。

Web 管理中心进入概览、导入与整理或任务记录时读取一次，回到前台、提交任务或手动刷新时重新检查。[账号事件](cast-bridge.md)中的 `job.updated` 触发对应任务补读。连接中断时仅在任务活动且页面可见时恢复定时查询，重连后补读。

关闭网页不停止任务。服务重启后继续处理排队任务，之前仍为执行中的记录标为 `interrupted`，可重新提交。实现见[曲库管理](../backend-go/music_management.go)。

## 单曲编辑

- `GET /tracks/{id}/metadata`：返回 `{track_id, album_id, version, observed, overrides, effective}`。
- `PUT /tracks/{id}/metadata`：提交 `{version, overrides}`；`overrides` 为完整的人工覆盖集合，移除键即恢复该字段的文件观测值。
- Android 单曲表单提供 `title`、`artists`、`album`、`album_artists`、`vocalists`、`lyricists`、`composers`、`arrangers`、`track_number`、`disc_number`。完整覆盖字段以 [Overrides](../backend-go/music_edits.go) 为准，客户端只修改选定字段并保留其他人工覆盖。艺人使用真实字符串数组，网页和 Android 每行一位，不切分 AC/DC 等名称。空艺人数组、空专辑/编号允许明确清除；曲号、碟号和总数为 1–99999 整数或 null，标题不能为空。
- `overrides.version` 是版本说明，最多 80 字，空串或 null 清空。它与顶层整数 `version`（编辑版本）独立。`part_number` 是 1–999 的整数，null 清空。导入、重扫及写回遵循[文件名与标签映射](../docs/architecture/metadata-field-mapping.md#编号)。需要为已有文件补录这两个字段时，对目标库执行全量扫描。分轨关系只由分轨接口维护。
- 版本冲突返回 409，未知/跨库 ID 返回 404，未知字段或错误类型返回 422。编辑版本在人工保存或文件观测值变化时递增，未变化的全量重扫不制造冲突。

文件观测值与人工覆盖分别保存；事务中更新 `tracks` 的生效字段、搜索文本和专辑 ID，因此歌曲、艺人、专辑、收藏与普通/规则歌单查询共用生效值。重扫更新观测值再应用覆盖，保留曲目 ID、收藏/歌单引用和收听记录。变更艺人/专辑名称可能改变其派生聚合 ID，不改变歌曲 ID。

Web 手工编辑固定开窗快照。收到 `metadata_version_conflict` 或保存响应丢失时，只读核对最新值并保留草稿。覆盖键的存在与否区分手填同值与恢复文件值。文件观测值变化后恢复文件值需要确认。独立字段无重叠时最多按最新版本自动合并一次，保留未编辑的覆盖键。有序多值字段整体比较。专辑与专辑艺人、碟号与总碟数、曲号与总曲数分别成组确认。选择服务器值时，同一草稿中无冲突的修改继续保存。重新载入最新值需要明确放弃草稿。

首批预览和保存只更新数据库；编辑当前歌曲仅刷新播放器显示，不重新设置音频源。导入源原件始终只读；托管副本已支持显式单曲和批量重组织，写入音频标签须[另行预览确认](#显式写回托管副本标签)。已增加独立保存的歌词编辑与网页逐行打点，见 [歌词编辑接口](lyrics-editing.md)。批量数据库编辑、专辑封面上传与来源候选已实现，见下节及 [元数据来源](metadata-providers.md)。

### 单曲历史版本

从 schema 77 开始，曲目资料与歌词分开记录每次实际变化。旧的 `metadata_history` 不迁入。人工编辑、导入修正、文件夹和专辑批量编辑、候选应用、歌词扫描与恢复、侧车同步、重绑、草案应用与撤回都在同一写事务中留存修改前后状态。纯文件观测值变化不生成覆盖历史。

从 SQLite 迁移时保留曲目、歌词、专辑简介和专辑封面历史的类型、来源、关联记录、版本与摘要。旧封面按内容摘要校验后复制。恢复只作用于快照记录的曲目，缺失原图或快照成员已移出专辑时返回 409。

- `GET /tracks/{id}/history` 需要 `library:inspect` 和当前库授权。可按 `kind=track_metadata|track_lyrics` 过滤，支持 `limit`（默认 20，范围 1–100）和 `offset`。返回 `{items,total,limit,offset}`，按时间倒序列出来源、操作者、版本号和摘要。
- `GET /tracks/{id}/history/{entry_id}` 另返回 `before_snapshot` 和 `after_snapshot`。资料保存完整 `overrides`，歌词保存 `text`、候选选择与便携时间轴。歌词的空字符串与 null 含义见[歌词编辑](lyrics-editing.md)。不匹配的库、曲目或条目返回 404。
- `POST /tracks/{id}/history/{entry_id}/restore` 要求客户端请求头与对应的 `metadata:write` 或 `lyrics:write` 权限。提交 `{target,version}`，其中 `target` 取 `before`（默认）或 `after`，`version` 是当前编辑版本，歌词还须提供当前 `file_version`。冲突返回 409。返回 `{restored,object_kind,track_id,record}`，其中 `record` 为最新编辑记录。
- 恢复仅替换所选类型的覆盖，仍以当前文件作为底层观测值。恢复产生的变化也记为一次编辑，可再选该条的修改前状态重做。每曲每类最多保留 20 条，超过 180 天的记录由后台回收。不写入导入源。

## 批量、封面与文件重组织

以下路径均位于 `/api/v1/manage`，写入需 `metadata:write` 与客户端标识：

- `GET /metadata/folders` 按托管相对路径的直接父目录汇总可用歌曲。支持 `limit`、`offset`，Web 用 `all=true` 一次获取全部摘要，在本地按文件夹、专辑和艺人筛选。每项包含 `track_count`、`album_count`、`album_variants`、`album_artist_variants`、`warning`、`automatic_mixed`、`marked_mixed` 和 `mixed`。列表最多显示五个专辑名，超过时附专辑总数。
- 同一目录超过 10 张专辑或 200 首歌曲时自动识别为混合目录，覆盖超过单批 1000 首上限的情形。库管理员可用 `PUT /metadata/folders/mixed` 提交 `{folder,mixed}` 设置或清除按库、相对目录持久化的人工标记，返回 204。解除人工标记后重新按规模判断。两类标记任一生效时 `mixed=true`、`warning=false`，不计入待核对。此时 `GET /metadata/folders?folder=…` 返回摘要和空的 `tracks`，整组修改返回 409 `mixed_folder`。仍可按专辑分别修改资料。
- `PUT /metadata/folders`、`PUT /metadata/albums`：按文件夹或专辑批量更新元数据。每首曲目只合并请求显式提交的字段，其余手工覆盖及字段来源继续保留。读取选定的可编辑目录或专辑返回每曲版本及实际覆盖键。事务内校验成员与版本，任一曲目失配则整批回滚。Web 按开窗时选定的曲目快照提交。发生冲突时对比变动、移出和新增曲目，用户可选择仍在该组内的原曲目或最新曲目集合。响应丢失时核对目标覆盖键与曲目成员。目录核对要求全部目标仍在原目录，专辑核对要求全部目标属于同一张专辑。封面自动续写还要求该专辑的成员与请求目标完全一致。明确冲突由用户确认范围。专辑只提交改过的字段，单独换封面跳过元数据请求；元数据成功后封面步骤失败时，使用返回的专辑 ID 重试封面。
- `GET /metadata/albums?album_id=…` 的顶层 `description` 和 `album_metadata_version` 只来自该库的独立专辑记录，缺省为 `""` 和 `0`。曲目自己的说明仍见 `tracks[].metadata.description`，不自动提升到专辑。
- `PUT /metadata/albums` 用顶层 `album_description` 提交简介，建议附读取时的 `album_metadata_version`。可省略 `tracks` 和 `overrides`。简介最多 8000 字符，换行统一为 LF，去首尾空白与非法控制字符，空串清空，未提供或 null 不修改。仅旧专辑编辑请求中的 `overrides.description` 视为简介别名（旧 null 清空），同时提供两种写法返回 422。单独保存简介的 `updated` 为 0，曲目覆盖、历史、说明与版本不变。保存后按返回的 `album_id` 重读简介版本。
- 无可用曲目返回 404 `album_not_found`。首次写入接受版本 0 或省略，已有记录可省略版本兼容旧客户端，提供时须匹配，否则返回 409 `album_metadata_version_conflict`。与年份、厂牌等曲目公共字段同传时共用事务，各自校验对应版本。失败保留草稿，重读两类版本后重新确认。
- 编辑或文件标签重扫按原成员的最终有效专辑 ID 判断去向。仅全员移出、唯一目标且目标无非空简介时迁移。部分拆分、多向拆分和合并冲突保留原记录，不复制、不覆盖。若同时提交新简介而改名无法唯一、安全地转移，整批返回 409 `album_metadata_version_conflict`，请分开操作。成功后刷新相关[便携侧车](wildstring-sidecar.md)。
- 迁移时目标继承原简介，版本取原版本与目标原有版本加一的较大值。原 ID 清空简介并将版本加一。相同 ID 再次出现时沿用该版本，旧侧车无法恢复已清空的文字。即使简介为空，编辑也须以读取到的版本为准。
- 专辑元数据读取返回可用曲目 ID 集合的指纹 `membership`。写入成功返回 `updated`、第一首请求曲目所在的 `album_id` 及按请求顺序去重的 `album_ids`。只有一个目标专辑时，同时返回事务内计算的 `destination_track_count` 与 `destination_membership`。拆分时两者为 `null`。目标唯一且成员数等于本次提交数时，Web 可自动续写封面。拆分后须在各专辑分别设置封面。合并扩大范围时，须确认对目标专辑全部曲目应用封面变更。
- `POST /albums/{album_id}/cover` 上传专辑封面并刷新 `.wildstring/` 便携封面。可用 `save_sidecar` 额外写入传统 `cover.jpg`。`DELETE` 同路径移除覆盖封面。两者成功时返回 `album_id`、`updated` 与 `covers`。其中 `covers` 按本次写入的曲目 ID 给出各自生效的 [封面资源标识](local-library-assets.md#封面)，无图为 null。Web 据此更新已入队的曲目，保留播放位置。
- Web 上传时通过表单、删除时通过查询参数传入已确认的 `expected_membership`。写事务内若指纹失配，返回 409 `album_membership_changed`，封面记录、版本和侧车保持原值。Web 保留草稿并只读核对，用户重新确认最新范围后才再次写入。省略指纹时沿用原写入规则。
- `GET /tracks/{track_id}/file-info`（以及面向普通有权限曲库访客的 `GET /api/v1/tracks/{track_id}/file-info`）：读取源文件名（`source_filename`）、当前托管库相对路径（`path`）、建议路径（`suggested_path`）、对齐状态（`in_sync`、`file_exists`）及格式大小信息；宿主机物理路径字段（`absolute_path`、`full_path`、`library_root`、`source_path`）仅对 `owner` 返回真实值，普通账号统一返回 `null`。
- `POST /tracks/{track_id}/reorganize-file`：显式重组织单曲托管文件，核对文件版本并移动音频及同名附属文件，保留曲目 ID 并更新路径映射；路径不变时返回 `already_organized`。

### 分析与分轨

以下路径以 `/api/v1/manage` 为前缀。按曲目所属库校验管理员权限（含担任该库管理员的所有者），可用 `X-Wildstring-Library` 进一步限定库。非管理员返回 403，不可见或跨库返回 404。仅处理本地独立副本库中可用且未进回收站的 FLAC、MP3、M4A/MP4。远端库、硬链接库、文件有额外硬链接、文件版本不符或状态不允许时返回 409。操作不写导入源。

1. `POST /tracks/{track}/split/analyze` 可无正文，或提交 `{"expected_parts":3}`，期望段数为 2–8。返回 `{track_id,title,duration_ms,numbering_default,waveform,mode,segments,trimmed_silences}`。波形为 120 个按峰值归一到 0–1 的 RMS 值。每段含从 1 开始的 `index`、`title`、`version`、`track_number`、`part_number`、`start_ms`、`end_ms`。每段裁去的静音用 `{start_ms,end_ms,duration_ms}` 表示。
   - `silence` 按 20 毫秒窗口检测连续至少 2.5 秒、低于 −45 dBFS 的静音。建议区间跳过静音，保留不足 15 秒的首尾留白。
   - `medley` 在静音不足时按期望段数或标题中的 `+`、`/` 分隔项寻找能量谷底。切点与两端至少相隔 35 秒。名称个数吻合时预填子标题，将公共现场版等后缀填入版本说明。
   - `manual` 表示没有可靠切点。建议仅供编辑，分析不写文件。读取上限为 4 小时的单声道 2 kHz PCM，超时 30 秒。分析失败返回 409 `split_analysis_failed`。
2. `POST /tracks/{track}/split` 提交 `{numbering,segments:[{title,version?,start_ms,end_ms,fade_in_ms?,fade_out_ms?}]}`。时间为整数毫秒，区间左闭右开，必须在曲长内、顺序排列、互不重叠。允许留空隙。共 2–12 段，每段至少 5000 毫秒，标题必填，版本说明可省略。`fade_in_ms` 与 `fade_out_ms` 为可选整数毫秒（默认 0，单向范围 0–15000，且同段之和不得超过段长），违规返回 422 `invalid_split_fade`；其他参数错误返回 422。
   - `subtrack` 保留母曲号，子曲号按 1 至 N 编排。`sequential` 从母曲号顺延，子曲号为空，要求母轨有曲号，同碟后续目标曲号已占用返回 409 `split_track_number_occupied`。分析建议末曲顺延，其他位置用子曲号。
   - 生成独立托管文件：未开启淡化的分段保留原有行为（FLAC/WAV/ALAC 保留采样率、声道和位深，MP3/M4A 复制音频流，实际边界受编码帧限制）；仅对 `fade_in_ms > 0` 或 `fade_out_ms > 0` 的分段应用固定 `qsin` 曲线淡入淡出，无损母带保持原无损编码与采样规格，有损母带按原封装与原码率重编码（无法探测原码率时兜底 192 kb/s）。文件写入独立标题、版本及编号。子轨继承专辑、艺人、封面、流派和发行信息。返回 `{mother_track_id,items}`，子轨按请求顺序排列。母带文件原样保留，目录可[按专辑折叠](library-api.md#版本与分轨折叠)。对已分轨的母轨或子轨再次分轨返回 409 `track_already_split`。
3. `POST /tracks/{track}/unsplit` 用母轨或任一子轨 ID 撤销整组。核对全部子轨归属、可用状态和文件版本，在事务内删除子轨记录并清除母轨关联，提交后清理暂存的子轨文件。组不完整时拒绝并恢复已暂存文件。返回 `{mother_track_id,removed}`，其中 `removed` 是移除的子轨数。

巡检按同碟曲位区分子曲号与版本说明，母子关系也会排除曲序冲突和同名版本误报。隐藏曲、隐藏彩蛋和顺延子轨可超过声明的曲目总数。

### 显式写回托管副本标签

管理中心的「音乐库与导入 → 歌曲信息」使用 `X-Wildstring-Library` 指定一个启用的本地独立副本库。仅该库管理员（含所有者）可操作。`GET /overview` 中 `deployment.source_readonly` 始终为真，`metadata_writeback` 仅在选中本地 `copy` 库时为真。无权限返回 403，不可见的库或曲目返回 404。网盘库和 `gdrive/` 曲目返回 409 `remote_storage_read_only`，硬链接库返回 409 `managed_copy_required`。

1. `POST /api/v1/manage/tag-writeback/preview` 只读预览。指定 `scope` 为 `library`、`album`（搭配 `album_id`）或 `tracks`（搭配 `track_ids`，去重前 1–500 个）。仅处理该库中可用、未移入回收站的歌曲。显式 ID 必须全部命中。无效组合返回 422 `invalid_writeback_scope`。
2. 默认只写非空文字资料。版本说明与子曲号支持清除，预览字段分别为 `subtitle`、`partnumber`。`include_cover`、`include_lyrics` 默认均为假，选中才嵌入当前有效封面或歌词，缺失时保留原内容。见[格式范围](../docs/architecture/metadata-field-mapping.md#6-写回与验证)。
3. 响应包含 `counts`（`total`、`changed`、`unchanged`、`unsupported`、`conflicts`、`errors`）、逐曲 `items`（`id`、`title`、`path`、`status`、变化的 `fields` 与可选原因 `code`）和 SHA-256 `preview_token`。令牌绑定库、范围、选项、歌曲、路径、大小、修改时间、有效资料及版本、所选封面与歌词和差异。预览后外部编辑或变更选项须重新预览。
4. 明确确认后向 `POST /api/v1/manage/jobs` 提交 `{"kind":"tag_writeback","tag_writeback":{"scope":"tracks","track_ids":["a"],"preview_token":"…"}}`，内层保留预览时全部选项。过期返回 409 `tag_preview_changed`，通过则返回 202。与同库其他任务互斥。
5. `GET /api/v1/manage/jobs/{id}` 查看进度与逐曲结果。执行前再核对权限和预览，过期令牌使任务失败。执行中 `result.counts` 以 `written` 代替 `changed`，结束后 `result.items` 区分 `written`、`unchanged`、`unsupported`、`conflict`、`failed`。单曲冲突或失败会使任务以 `completed_with_errors` 结束。已成功的曲目保留结果，重试先重新预览。

### 批量重排托管文件

库管理员用 `X-Wildstring-Library` 指定一个本地音乐库。Google Drive 库隐藏入口并拒绝操作。

1. `POST /api/v1/manage/reorganize-files/preview` 提交 `{folder?,complete_only?}`。省略或留空目录表示全库，`.` 仅表示根目录，其余相对路径只选直接包含的歌曲。使用有效元数据和[单曲命名规则](managed-library.md)。默认 `complete_only=true`，要求专辑艺人或歌曲艺人、专辑和歌名齐全。仅由文件名推断的歌名视为缺失。关闭该选项可使用缺省名称。
2. 预览不写入文件。返回 `counts` 中的 `movable`、`organized`、`missing_metadata`、`conflicts`、`errors`，最多三条 `samples[{old_path,new_path}]`、逐项错误和 `preview_token`。目标已存在、由缺失曲目占用或多首歌指向同一目标时全部跳过，冲突检查涵盖同名附属文件。
3. `POST /api/v1/manage/jobs` 提交 `{kind:"reorganize",reorganize:{folder?,complete_only?,preview_token}}`，返回 202。与导入、扫描和迁移共用同库任务互斥约束。执行时重查权限和可移动清单，版本、路径或范围改变导致令牌不符时以 `reorganize_preview_changed` 结束，请重新预览。通过 `GET /api/v1/manage/jobs/{id}` 查看状态，结果在 `result.counts` 用 `moved` 替代 `movable`，逐项错误最多保留 100 条。
4. [执行器](../backend-go/music_reorganize.go)按曲创建目标硬链接，事务提交路径更新后移除旧链接。提交失败时回收本曲新建的链接。保留曲目 ID、歌单、喜欢、播放记录及只读来源关联。结束时按涉及的新旧专辑目录合并刷新[便携侧车](wildstring-sidecar.md)，仅移除搬空的旧目录。部分失败保留已提交的移动，可再次预览剩余项。服务重启后运行中的任务标记中断，不提供整批回滚和断点续跑。

## 模型连接

模型与检索服务由服务器所有者维护。普通成员只能使用已向其开放的模型，不能读取端点、密钥或全服预算。服务器所有者按账号授予 AI 和后台权限、设置个人每日额度。详见[连接与助手](agent-platform.md#连接与助手)。

旧 `/api/v1/manage/ai` 接口和实例配置文件读取已移除。已有 `ai/.env` 文件不会在数据库升级时自动删除，但运行时不再读取；管理员可依据部署数据保留策略手动清理。

## 自动发现与待整理

管理页新增“导入与整理”，共享现有任务 Worker；默认关闭自动发现。设置、待整理审批、重试和转换边界见 [自动导入接口](automatic-import.md)。

## 账号与访问设置

管理员可管理本地账号、角色、停用与密码重置；所有用户通过账号设置修改自己的密码。设置页增加默认关闭的 Host 白名单，误配置锁定后需直接修改数据库恢复。权限、个人数据隔离和恢复命令见 [账号与访问接口](users-and-access.md)。网页外观提供浅色、深色和跟随系统，保存在浏览器，不属于实例级设置。

书库具有独立的[注册、授权和目录读取接口](bookshelf.md)。便携侧车的计划导出范围见[侧车契约](wildstring-sidecar.md)。
