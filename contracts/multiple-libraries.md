# 内容库、成员与个人订阅

多库沿用同一个数据库和账号会话；全新空实例以 0 个音乐库冷启动（不预建默认音乐库），`WILDSTRING_MUSIC_DIR` 仅作只读目录快捷入口，导入源只读，音乐按各库设置复制或硬链接到托管目录。升级实例无损保留旧库、曲目、歌单和进度。

## 曲库与授权

`GET /api/v1/libraries` 返回当前用户加入的启用音乐库，包含 `role`、`displayed`、`require_confirmation`。所有者使用 `?include_disabled=true` 获取存储配置，包括自己未加入的库。此时空角色表示没有成员资格。
`POST /api/v1/libraries`、`PUT /api/v1/libraries/{id}`、`DELETE /api/v1/libraries/{id}` 仅所有者可调用，写入要求客户端标头。
配置体为 `{name,source_roots:[绝对目录]}`，新建可指定 `storage_mode`（`copy` 或 `hardlink`，首库也可直接自选）；修改另携带 `version`，可用 `enabled` 停用任意库（停用不删除托管文件）。`GET /api/v1/libraries` 按名称和 ID 顺序返回结果。
新库托管目录默认由服务端生成，可指定独立可写目录。未入库且无待整理（`intake_items`）或已导入记录、且未在迁移中的空本地库可通过 `PUT` 原地切换 `storage_mode`；已有数据的库切换 `storage_mode` 或变更 `managed_root` 必须走显式迁移（`409 library_migration_required`）。目录不能与导入源重叠。重复、父子重叠来源拒绝配置。
`DELETE /api/v1/libraries/{id}` 成功返回 204，仅删除非忙碌且路径安全的音乐库（忙碌返回 `409 library_busy`，`managed_root` 位于保留/危险目录返回 `409 library_managed_path_conflict`）。事务内先[转移歌单、喜欢和播放记录](personal-library.md#永久删库和失效歌曲)，再清理曲目和无法转移的收听会话。提交后删除托管副本或远端缓存，只读导入源保持不动。
当实例没有可用音乐库时，播客、书架、个人歌单与播放进度、AI 连接与检索、社区数据源插件、全服诊断/转码及所有者概览/任务只读页（`library_configured: false`）均正常可用。

### 成员与显示范围

按成员权限或存储方式建库，曲风和音质用标签或筛选区分。只换目录时优先迁移库路径，避免丢失曲目标识。一个库只管理音乐、书籍、播客共享目录中的一种内容。只有服务器所有者能建库。音乐和书籍可在创建时传 `initial_member_id` 指定一人为唯一库管理员，省略则创建者为库管理员。没有合适的书库时提示联系所有者，用户选择目标前不上传。

创建账号时，仅将 `library_ids` 指定的启用音乐库授予该账号只读权限。省略或传空数组均不加入任何音乐库。书库与播客目录也需要明确授权。

第 9 号迁移为已有 `owner` 在所有既有音乐库、书库和默认播客目录 `family` 写入 `manager` 成员记录。其他账号的服务器身份统一为 `user`，已有库授权统一为 `viewer`。旧书库的 `all` 或 `public` 访问规则只为当时已有的普通账号补齐只读成员。旧 SQLite 离线导入采用相同授权规则。后续重启保留手动调整，不再补授权。

下列路径以 `/api/v1` 为前缀。`{kind}` 为 `music`、`book`、`podcast`，`{id}` 为库标识，播客共享目录为 `family`。使用[四档库角色](users-and-access.md#角色与身份)。

| 操作 | 请求与结果 |
| --- | --- |
| 获取本人工作区 | `GET /sharing` 返回 `spaces`、`submissions`、`podcasts`，库清单含被隐藏的库和可用封面 |
| 获取存储清单 | `GET /sharing/storage` 仅所有者可用，返回 `spaces` 及 `members`、`member_count`、`size_bytes`。远端库计本机缓存，本地库统计媒体，不含数据库及通用缓存 |
| 查询成员 | `GET /sharing/{kind}/{id}/members` 返回 `members`。所有者可见启用账号，空角色表示未加入。库管理员可见本库成员 |
| 授权 | `PUT /sharing/{kind}/{id}/members/{user}` 提交 `{"role":"viewer"}` 等单一角色。库管理员只能在已有成员的 `viewer` 与 `contributor` 间切换 |
| 撤权 | `DELETE /sharing/{kind}/{id}/members/{user}`，仅服务器所有者可用 |
| 设置入库确认 | `PUT /sharing/{kind}/{id}/settings` 提交 `{"require_confirmation":true}`，仅所有者可用 |
| 改变自己的显示偏好 | `PUT /sharing/{kind}/{id}/display` 提交 `{"displayed":false}`。隐藏不撤权、不改变个人歌单或播放队列 |

### 入库与退回

- `POST /manage/library/upload?library_id=…` 与 `POST /books` 均要求指定库，书籍请求在表单中传 `library_id`。成员只向本地复制库上传。Drive 另需所有者身份和对应授权。分享公开播客用 `POST /podcasts/{show}/share`。成功入库返回资源，待确认或有冲突则返回 202 和 `submission_id`、`status`。
- 入库确认默认关闭。开启后，库管理员本人直接入库，其他有添加权的成员需等待该库管理员处理。音乐按下方规则跳过重复项或转入待整理。资料编辑能改稿，只有库管理员能确认或退回，管理员改过的版本也可由本人确认。
- `GET /sharing/submissions/{id}` 提供当前版本和可用操作。`GET /sharing/submissions/{id}/preview` 允许查看可用原件，未知类型按二进制返回，预览不影响批准资格。
- `POST /sharing/submissions/{id}/{action}` 传 `version`。确认 `approve`、撤回 `withdraw` 无其他参数，退回 `return` 填 `reason`，编辑 `edit`、重新提交 `resubmit` 和解决冲突 `resolve` 填 `title`。处理过期版本返回 409。发布前重新检查作者权限。变更库开关不批量发布旧投稿。

### 添加音乐

Web 从本地多选、选择文件夹或拖入文件后，按曲目逐个发送 `multipart/form-data` 至 `POST /manage/library/upload?library_id=…`。每次只提交一首，重试与取消不回滚已成功的曲目。

- 表单传 `intent=add` 及音频 `file`（原文件名，最多 500 MiB）。仅支持已授权的本地复制库。库管理员从此入口添加同样遵守只新增规则。其他成员即使省略 `intent` 也只能新增。禁止提交 `relative_path`、`override_*` 或单独上传歌词。管理中心和 Drive 的库管理员导入不传此标记，保留原有路径和覆盖字段。
- 每首可附一份 `lyrics` 与一份 `cover`。Web 只在同次选择的同目录内匹配，文件名忽略大小写。歌词依次找同名 `.lrc`、`.lryc`、`.txt`（最多 512 KiB）。封面依次找同名、`cover`、`folder`、`front`，每种名称依次找 `.jpg`、`.jpeg`、`.png`（最多 8 MiB）。服务端检查名称、类型与内容，文件超限返回 413 `file_too_large`，无效附件返回 422 `invalid_lyrics` 或 `invalid_cover`。入库沿用[歌词优先级](lyrics-editing.md)和内嵌封面优先规则。
- 同库对已入库、待确认和待整理的音频按文件字节摘要查重。内容相同即使改名也返回 200 `{"status":"duplicate"}`，不替换原有资料、歌词或封面。同名不同内容返回 202 `conflict`，解决时保留原曲并为新版本分配独立标识。其余按入库确认设置返回 202 `pending` 或 200 `imported`。
- 待确认和待整理的音频与附件一起暂存，退回后保留供重新提交。发布时一起导入托管库，发布或撤回后移除整份暂存文件。

### 目录与存储

Web 音乐库配置保存遇版本冲突或响应丢失时，先只读核对并保留当前草稿。核对结果显示名称、扫描来源及各来源监听、启停等差异。覆盖需要所有者按最新版本明确保存。若库启停状态已变化，先选择最终状态。可以明确放弃草稿后载入最新配置，读取失败时可重新检查。目标已删除或失去访问时返回列表。
管理页的「当前音乐库」只用于概览、歌曲信息、任务、导入整理和当前音乐库设置，位于标签内容内；用户、全服设置和诊断不受此选择影响。

`GET /api/v1/libraries/folders?path=绝对路径` 仅所有者可用，只返回服务器子目录、当前路径和上级路径，不读取文件内容。子目录条目包含 `name` 和 `path`，浏览时不列出隐藏目录、符号链接，拒绝穿越、链接和非目录路径。响应中的 `can_create` 和 `creation_blocked_reason` 说明当前目录是否允许新建。选择目录不创建、不移动文件；Docker 只可见容器内挂载路径。

省略 `path` 时返回常用位置。可选参数 `purpose` 接受 `music_source`、`music_managed`、`book_source`、`book_managed`，其他值返回 422。快捷条目包含非空 `name`、`path` 和供客户端本地化的 `kind`（`music_source`、`music_managed_root`、`book_managed_root`、`managed_storage`、`home`、`server_root`）。目录必须存在且可读，路径各层均不得为符号链接，同一路径只显示一次。按用途列出对应来源或托管目录，以及可用的用户主目录和服务器根目录。书库来源和两种托管用途均排除默认音乐来源及其子目录。音乐托管目录无法浏览时，可列出运行数据目录之外的配置存储位置。省略 `purpose` 时兼容旧客户端，依次列出可用的默认音乐来源、音乐库托管目录或配置存储位置、书库托管目录及服务器根目录。

Web 目录选择器从最后一条非空扫描来源或已填写的托管目录打开。迁移目标字段为空时从当前托管目录的父目录打开。首次定位遇到 404 `folder_not_found` 时，逐级浏览上级目录，找到后提示回退。手动打开路径直接显示该次结果。表单字段只有确认选择时才写回。导入源内的相对路径浏览使用独立接口。

`POST /api/v1/libraries/folders` 仅所有者可用，要求客户端标头，体为 `{parent_path:绝对目录,name:单层文件夹名称}`。只在已存在的可写父目录创建一个空文件夹，成功返回 201 及新目录的浏览结果；不创建多层路径，不覆盖同名目录或文件（409）。名称不允许隐藏目录、路径分隔符、控制字符或 `.` / `..`（422）。已配置的所有只读导入来源及其子目录拒绝新建（403），穿越和符号链接父目录拒绝操作。网页创建后进入新目录，可继续选择；保存音乐库及迁移仍校验可写性和重叠关系。

### 浏览和写入

音乐、书籍和播客目录在「设置 → 内容显示」分别勾选。省略库参数时，普通列表、搜索、推荐和助手检索使用该类已勾选且有权访问的库。全部隐藏时显示空列表。同类显示多个库时，发现页提供封面入口，点封面临时进入单库，返回恢复原范围。音乐支持查询参数 `library_id` 或请求头 `X-Wildstring-Library`，书籍按 `library_id` 筛选。`all` 不是有效库标识。同名、同文件仍保留不同曲目 ID，搜索和播放不合并，重复项在导入或待整理中处理。

上传、管理、扫描、审核、清理及批量编辑必须锁定单库。若操作的是单个对象，可通过对象 ID 确定目标库。跨库歌单和喜欢属于个人资料。

单个对象的读取和写入按真实所属库再次授权，不能凭传入另一个库绕过。
角色能力与库授权同时成立，才允许导入、编辑、播放、封面和下载。未授权对象返回 404。
后台工作保留提交用户和目标库，执行时重新检查；AI/MCP 使用同一范围。MCP 库级工具可传可选 `library_id` 明确目标库；账号有多个可访问库且工具无法从对象推断目标时，缺少 `library_id` 返回 422 `library_selection_required`，不再静默回落到默认库。传入不可见或不存在的库返回 404，传入对象属于其他库时同样拒绝。

歌单归当前账号，普通歌单可以引用多个获授权库的曲目。详情、统计、封面与播放仅包含
当前有权限的可用曲目；撤权不删除私人引用，重新授权后恢复。逐首移动跳过隐藏曲目，整份排序只重排可见曲目并保留隐藏引用的原位置。移动或删除隐藏曲目返回 404。整份排序可提交全部可用或全部可见曲目，包含失权条目、重复或缺项时返回 409，顺序与版本不变。
收藏继续使用原有个人记录，提供跨可访问库的统一入口。

## 播客

`GET /api/v1/podcasts` 返回个人订阅和勾选的共享目录节目。`?followed=true` 只返回本人关注。公开 RSS 订阅直接归个人，主动分享才进入目录。`PUT /api/v1/podcasts/{id}/follow` 接收 `{"followed":true}` 或 `false`。从目录关注后独立保留，目录撤权或 `DELETE /api/v1/sharing/podcasts/{show}` 下架不影响个人订阅。

`GET /api/v1/podcasts/catalog-settings` 返回 `allow_user_subscriptions`、`version` 和当前账号能否添加新源的 `can_add`。所有者用 `PUT` 管理全局开关和 `blocked_user_ids`。普通账号默认可通过 `POST /api/v1/podcasts` 自行订阅。已有访问权的节目的关注和取关不受添加新源限制。

节目自动下载按当前用户与节目独立，未听范围只读取本人进度；播放缓存使用每用户网络偏好。手动与自动保存分开记录，一个用户对同一音频仍计一个引用。具体版本、保留、迁移与访问边界见 [存储与资源契约](storage-and-podcast-resources.md)。
听完不删除共享文件；只有零引用、未保护且未使用的音频才参与管理员清理。
旧音频与新音频适用同一套引用、保留期限和手动保护规则；具体 API、保留期和租约见[存储与共享资源契约](storage-and-podcast-resources.md)。
