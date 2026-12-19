# 曲库管理接口

首批管理页在 schema 11 引入；当前 schema 以 `backend/src/wildstring/database.py` 为准。`/api/v1/manage` 要求 `library:inspect`，写操作另按各接口校验权限，写请求和模型测试还要求 `X-Wildstring-Client: web|android|ios|macos`。共用当前 Python 服务，不增加独立任务服务。

## 概览与设置

- `GET /overview`：曲目总数、不可用数、音频大小、可用专辑/艺人数、导入源/托管库/运行目录及所在文件系统剩余空间、最近扫描、活动任务、曲库名称、应用/数据库版本，以及与认证状态接口同格式的可选构建信息 `build`。
- `PUT /preferences`：提交 `{name, version}`，持久化当前曲库的显示名称；版本过期返回 409。
- 概览展示当前库的路径和网络部署配置。所有者在「存储与曲库」使用[服务器目录选择器](multiple-libraries.md#曲库与授权)，已有库通过显式迁移切换托管目录。Docker 中返回容器路径和服务端连接地址。

概览总曲目包含保留的缺失/不可读记录，另外列出不可用数量；专辑/艺人只汇总可用曲目。大小来自数据库记录，不递归测量整个卷；剩余空间来自所在文件系统，多个目录可能共用同一磁盘。

## 导入与扫描任务

- `POST /jobs`：提交 `{kind: "import"|"scan", full: false|true}`，返回 202 和任务。导入复制新文件并扫描；扫描只检查托管库，`full` 要求重新读取全部标签。
- 音乐库管理卡片的快捷菜单和详情页可为有来源的启用本地库提交扫描。请求通过 `X-Wildstring-Library` 指定目标库。创建库不提交扫描任务。
- `GET /jobs?limit=20&offset=0`、`GET /jobs/{id}`：分页任务历史和单项状态。包含关联导入/扫描记录、当前计数与最多 100 条逐文件错误；不伪造全库处理百分比。
- 状态为 `queued`、`running`、`completed`、`completed_with_errors`、`failed`、`interrupted`。网页任务历史从本功能启用后开始记录；既有 CLI 扫描可在“最近扫描”查看。

任务写入 SQLite 后再交给工作线程。每个运行目录通过 `admin-worker.lock` 选出一个消费者，实际导入/扫描沿用 `library-scan.lock` 与 CLI 互斥。同库只有一个排队或执行中的任务：相同请求返回已有任务，其他请求返回 409；等待 CLI 时仍为排队状态。

关闭网页不停止任务。服务重启后排队任务继续，丢失执行进程的任务及其关联运行记录标记中断，不自动重放；可重新提交一次任务。单进程正常关闭会等待工作线程最多 5 秒，较长任务在进程退出后由下次启动识别为中断。尚无取消、定时计划或分阶段断点续传。

工作线程检查运行目录的文件系统标识；目录丢失或被替换时停止领取任务，恢复原目录或重启服务后再处理。运行中的普通数据库连接不创建缺失的数据库，避免存储失联后误建空库；只有服务初始化显式创建数据库。

## 单曲编辑

- `GET /tracks/{id}/metadata`：返回 `{track_id, album_id, version, observed, overrides, effective}`。
- `PUT /tracks/{id}/metadata`：提交 `{version, overrides}`；`overrides` 为完整的人工覆盖集合，移除键即恢复该字段的文件观测值。
- Android 单曲表单提供 `title`、`artists`、`album`、`album_artists`、`vocalists`、`lyricists`、`composers`、`arrangers`、`track_number`、`disc_number`。完整覆盖字段以 [Overrides](../backend/src/wildstring/library/edits.py) 为准，客户端只修改选定字段并保留其他人工覆盖。艺人使用真实字符串数组，网页和 Android 每行一位，不切分 AC/DC 等名称。空艺人数组、空专辑/编号允许明确清除；编号为 1–99999 整数或 null，标题不能为空。
- 版本冲突返回 409，未知/跨库 ID 返回 404，未知字段或错误类型返回 422。编辑版本在人工保存或文件观测值变化时递增，未变化的全量重扫不制造冲突。

文件观测值与人工覆盖分别保存；事务中更新 `tracks` 的生效字段、搜索文本和专辑 ID，因此歌曲、艺人、专辑、收藏与普通/规则歌单查询共用生效值。重扫更新观测值再应用覆盖，保留曲目 ID、收藏/歌单引用和收听记录。变更艺人/专辑名称可能改变其派生聚合 ID，不改变歌曲 ID。

Web 手工编辑固定开窗快照。收到 `metadata_version_conflict` 或保存响应丢失时，只读核对最新值并保留草稿。覆盖键的存在与否区分手填同值与恢复文件值。文件观测值变化后恢复文件值需要确认。独立字段无重叠时最多按最新版本自动合并一次，保留未编辑的覆盖键。有序多值字段整体比较。专辑与专辑艺人、碟号与总碟数、曲号与总曲数分别成组确认。选择服务器值时，同一草稿中无冲突的修改继续保存。重新载入最新值需要明确放弃草稿。

首批预览和保存只更新数据库；编辑当前歌曲仅刷新播放器显示，不重新设置音频源。导入源原件始终只读；托管副本已支持显式单曲重组织，音频内嵌标签写回仍未实现。已增加独立保存的歌词编辑与网页逐行打点，见 [歌词编辑接口](lyrics-editing.md)。批量数据库编辑、专辑封面上传与来源候选已实现，见下节及 [元数据来源](metadata-providers.md)。

### 单曲历史版本

从 schema 77 开始，曲目资料与歌词分开记录每次实际变化。旧的 `metadata_history` 不迁入。人工编辑、导入修正、文件夹和专辑批量编辑、候选应用、歌词扫描与恢复、侧车同步、重绑、草案应用与撤回都在同一写事务中留存修改前后状态。纯文件观测值变化不生成覆盖历史。

- `GET /tracks/{id}/history` 需要 `library:inspect` 和当前库授权。可按 `kind=track_metadata|track_lyrics` 过滤，支持 `limit`（默认 20，范围 1–100）和 `offset`。返回 `{items,total,limit,offset}`，按时间倒序列出来源、操作者、版本号和摘要。
- `GET /tracks/{id}/history/{entry_id}` 另返回 `before_snapshot` 和 `after_snapshot`。资料保存完整 `overrides`，歌词保存 `text`、候选选择与便携时间轴。歌词的空字符串与 null 含义见[歌词编辑](lyrics-editing.md)。不匹配的库、曲目或条目返回 404。
- `POST /tracks/{id}/history/{entry_id}/restore` 要求客户端请求头与对应的 `metadata:write` 或 `lyrics:write` 权限。提交 `{target,version}`，其中 `target` 取 `before`（默认）或 `after`，`version` 是当前编辑版本，歌词还须提供当前 `file_version`。冲突返回 409。返回 `{restored,object_kind,track_id,record}`，其中 `record` 为最新编辑记录。
- 恢复仅替换所选类型的覆盖，仍以当前文件作为底层观测值。恢复产生的变化也记为一次编辑，可再选该条的修改前状态重做。每曲每类最多保留 20 条，超过 180 天的记录由后台回收。不写入导入源。

## 批量、封面与文件重组织

以下路径均位于 `/api/v1/manage`，写入需 `metadata:write` 与客户端标识：

- `PUT /metadata/folders`、`PUT /metadata/albums`：按文件夹或专辑批量更新元数据。每首曲目只合并请求显式提交的字段，其余手工覆盖及字段来源继续保留。读取选定目录或专辑返回每曲版本及实际覆盖键。事务内校验成员与版本，任一曲目失配则整批回滚。Web 按开窗时选定的曲目快照提交。发生冲突时对比变动、移出和新增曲目，用户可选择仍在该组内的原曲目或最新曲目集合。响应丢失时核对目标覆盖键与曲目成员。目录核对要求全部目标仍在原目录，专辑核对要求全部目标属于同一张专辑。封面自动续写还要求该专辑的成员与请求目标完全一致。明确冲突由用户确认范围。专辑只提交改过的字段，单独换封面跳过元数据请求；元数据成功后封面步骤失败时，使用返回的专辑 ID 重试封面。
- `GET /metadata/albums?album_id=…` 的顶层 `description` 和 `album_metadata_version` 只来自该库的独立专辑记录，缺省为 `""` 和 `0`。曲目自己的说明仍见 `tracks[].metadata.description`，不自动提升到专辑。
- `PUT /metadata/albums` 用顶层 `album_description` 提交简介，建议附读取时的 `album_metadata_version`。可省略 `tracks` 和 `overrides`。简介最多 8000 字符，换行统一为 LF，去首尾空白与非法控制字符，空串清空，未提供或 null 不修改。仅旧专辑编辑请求中的 `overrides.description` 视为简介别名（旧 null 清空），同时提供两种写法返回 422。单独保存简介的 `updated` 为 0，曲目覆盖、历史、说明与版本不变。保存后按返回的 `album_id` 重读简介版本。
- 无可用曲目返回 404 `album_not_found`。首次写入接受版本 0 或省略，已有记录可省略版本兼容旧客户端，提供时须匹配，否则返回 409 `album_metadata_version_conflict`。与年份、厂牌等曲目公共字段同传时共用事务，各自校验对应版本。失败保留草稿，重读两类版本后重新确认。
- 编辑或文件标签重扫按原成员的最终有效专辑 ID 判断去向。仅全员移出、唯一目标且目标无非空简介时迁移。部分拆分、多向拆分和合并冲突保留原记录，不复制、不覆盖。若同时提交新简介而改名无法唯一、安全地转移，整批返回 409 `album_metadata_version_conflict`，请分开操作。成功后刷新相关[便携侧车](wildstring-sidecar.md)。
- 迁移时目标继承原简介，版本取原版本与目标原有版本加一的较大值。原 ID 清空简介并将版本加一。相同 ID 再次出现时沿用该版本，旧侧车无法恢复已清空的文字。即使简介为空，编辑也须以读取到的版本为准。
- 专辑元数据读取返回可用曲目 ID 集合的指纹 `membership`。写入成功返回 `updated`、第一首请求曲目所在的 `album_id` 及按请求顺序去重的 `album_ids`。只有一个目标专辑时，同时返回事务内计算的 `destination_track_count` 与 `destination_membership`。拆分时两者为 `null`。目标唯一且成员数等于本次提交数时，Web 可自动续写封面。拆分后须在各专辑分别设置封面。合并扩大范围时，须确认对目标专辑全部曲目应用封面变更。
- `POST /albums/{album_id}/cover` 上传专辑封面并刷新 `.wildstring/` 便携封面。可用 `save_sidecar` 额外写入传统 `cover.jpg`。`DELETE` 同路径移除覆盖封面。Web 上传时通过表单、删除时通过查询参数传入已确认的 `expected_membership`。写事务内若指纹失配，返回 409 `album_membership_changed`，封面记录、版本和侧车保持原值。Web 保留草稿并只读核对，用户重新确认最新范围后才再次写入。省略指纹时沿用原写入规则。
- `GET /tracks/{track_id}/file-info`（以及面向普通有权限曲库访客的 `GET /api/v1/tracks/{track_id}/file-info`）：读取源文件名（`source_filename`）、当前托管库相对路径（`path`）、建议路径（`suggested_path`）、对齐状态（`in_sync`、`file_exists`）及格式大小信息；宿主机物理路径字段（`absolute_path`、`full_path`、`library_root`、`source_path`）仅对 `owner` 返回真实值，其余角色（`librarian`、`editor`、`listener`）统一返回 `null`。
- `POST /tracks/{track_id}/reorganize-file`：显式重组织单曲托管文件，在扫描锁下移动音频及同名附属文件，保留曲目 ID 并更新路径映射；路径不变时返回 `already_organized`。

单曲重组织不具备持久批量任务、备份补偿或断点恢复保证；这些仍是 [后续设计目标](../docs/architecture/metadata-repair.md)。

## 模型连接

模型连接通过 `/api/v1/agent/connections` 列出、创建、编辑、测试和撤销；个人连接只供本人使用，实例连接由 owner 创建并可明确共享。密钥只保存在服务端，读取接口不回传原始密钥。连接协议、权限、预算与验证边界见[助手研究契约](../docs/architecture/assistant-research.md)。

旧 `/api/v1/manage/ai` 接口和实例配置文件读取已移除。已有 `ai/.env` 文件不会在数据库升级时自动删除，但运行时不再读取；管理员可依据部署数据保留策略手动清理。

## 自动发现与待整理

管理页新增“导入与整理”，共享现有任务 Worker；默认关闭自动发现。设置、待整理审批、重试和转换边界见 [自动导入接口](automatic-import.md)。

## 账号与访问设置

管理员可管理本地账号、角色、停用与密码重置；所有用户通过账号设置修改自己的密码。设置页增加默认关闭的 Host 白名单，误配置锁定后需直接修改数据库恢复。权限、个人数据隔离和恢复命令见 [账号与访问接口](users-and-access.md)。网页外观提供浅色、深色和跟随系统，保存在浏览器，不属于实例级设置。

书库具有独立的[注册、授权和目录读取接口](bookshelf.md)。便携侧车的计划导出范围见[侧车契约](wildstring-sidecar.md)。
