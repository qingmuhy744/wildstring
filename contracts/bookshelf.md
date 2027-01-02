# 书架与阅读

服务端提供书库授权、扫描、载体上传与范围流、个人同步和公共元数据，Web 与 Android 客户端提供书架入口。

## 书库与权限

每个书库有独立托管根目录、库级存储模式、访问设置和自动配对选项。扫描来源统一保存在 `book_sources`，每个目录一条，拥有稳定来源 ID 和独立监听开关。配置删除不应删除源文件。

`GET /api/v1/book-libraries` 列出本人加入的书库，包括已隐藏的库。每项包含 `id`、`name`、`kind="book"`、`role`、`displayed`、`require_confirmation`、存储模式、自动配对、外部侧车策略 `external_metadata_mode`、扫描忽略规则 `ignore_patterns` 和版本。库管理员可见 `book_rules` 和 `pending_skipped_count`。仅实例所有者可见托管路径 `managed_root` 和来源 `{id, root, watch_enabled}`，其他库管理员只收到 `source_count`。所有者在存储管理中用 `include_disabled=true` 取得全量配置。未加入的书库返回空角色，不授予内容访问权。

`POST /api/v1/book-libraries` 由所有者提交 `{name, source_roots?, paused_source_roots?, managed_root?, storage_mode?, initial_member_id?, auto_pair?, external_metadata_mode?, ignore_patterns?}`，`PUT /api/v1/book-libraries/{library_id}` 由所有者提交 `{name, source_roots?, paused_source_roots?, managed_root?, storage_mode?, auto_pair?, external_metadata_mode?, ignore_patterns?, version}` 更新书库名称、自动配对、扫描来源与每条目录的 `watch_enabled` 自动监听开关（变更 `managed_root` 或 `storage_mode` 需走存储迁移并返回 409 `library_migration_required`）。后台监听循环按 `watch_enabled=1` 目录的文件快照变化自动增量扫描入库，未开启监听的目录仅在手动扫描时纳入。来源可以留空，默认开启自动配对。省略托管目录时使用服务端运行目录下的 `books/<library_id>`。自定义绝对目录须可写且为空，来源须为现存绝对目录。书库与音乐库的托管目录、扫描来源、已保留的迁移目录，以及运行数据、播客和 Web 目录按[共享存储边界](storage-and-podcast-resources.md)校验。硬链接预检和现有库的显式模式迁移使用共享存储契约。

Web 本地书库详情在进入和恢复可见时读取有权查看的任务。扫描或迁移任务在提交、排队和执行期间自动刷新进度，切到后台时暂停，任务完成后停止。

Web 书库配置编辑固定开窗版本。遇版本冲突或响应丢失时重新读取配置并保留草稿。读取结果用于显示名称、自动配对、侧车、忽略规则与来源监听差异。所有者确认后按最新版本覆盖保存，也可以明确放弃草稿后载入最新配置。读取失败时可重新检查，目标已删除时返回列表。

新书库由创建者担任库管理员。传入 `initial_member_id` 时，指定账号是唯一初始成员和库管理员。只有所有者可以建库、删库、配置存储、设置上传确认和增删成员。成员列表与角色使用 `/api/v1/sharing/book/{library_id}/members`，更改或撤销指定账号的角色使用其 `/{user_id}` 子路径。库管理员只可在已有的只读成员和可添加成员间切换角色。`PUT /api/v1/sharing/book/{library_id}/settings` 接收 `{"require_confirmation":true|false}`，仅本地独立副本库可开启。

成员用 `PUT /api/v1/sharing/book/{library_id}/display` 提交 `{"displayed":true|false}`。书架、系列、笔记搜索和助手普通检索只查询本人勾选的授权书库。没有勾选时返回空列表。`library_id` 可临时限定到其中一座书库，省略时恢复联合范围。隐藏保留授权与个人记录，按真实书目 ID 接续或读取时仍核对成员资格。

`GET /api/v1/books` 支持按 `library_id`、`q`（书名、副标题、作者、演播者、系列）、`series_name`（系列名）、`format`（`ebook` / `audiobook` / `audio`）、`progress_status`（`unread` / `in_progress` / `finished`）过滤，并按 `limit`、`offset` 分页，返回 `items`、`total` 与 `has_more`。默认先显示近期继续阅读或收听的书籍，按系列筛选时先显示无卷号条目，再按 `series_index` 升序排列。系列可以同时包含全本电子书和分卷有声书。

传 `sort=title` 按标题升序，优先于近期进度与系列卷号。跳过开头的空白和标点，汉字取无声调拼音，与不区分大小写的拉丁字母混排，同键按书目 ID 固定顺序。数字、符号和无法映射的首字归入末尾的 `#`。例如《三体》在 S，「盗墓笔记」在 D，“紅樓夢”在 H。开启 `group_by_series=true` 时，多本合并的系列按系列名排序并占一个位置，单本按书名。

`GET /api/v1/books/index` 使用与上述标题列表相同的授权、显示范围及 `library_id`、`format`、`progress_status`、`q`、`series_name`、`group_by_series` 筛选。响应 `{kind:"books",total,groups:[{key,offset,count}]}` 覆盖分页前的完整范围。固定返回 A 到 Z 及 # 共 27 组，`offset` 是首个条目的零基序号，空组为 `null` 且 `count=0`。滑轨跳转时保留筛选条件，以对应的 `offset` 请求 `GET /api/v1/books?sort=title`。未授权的指定库返回 404 `book_library_not_found`，无效类型、进度或分页返回 422 `invalid_request`。

列表和 `GET /api/v1/books/{book_id}` 均返回登录用户在该书库的 `role`、`can_withdraw`、`can_edit`、`can_manage`、`can_delete`，以及独立的 `metadata_version`、书目标题、副标题、`authors`、`narrators`、`series_name`、`series_index`、`description`、`tags`、封面及载体状态。只读 `ebook_summary` 提供 `format`、`chapter_count`、`spine_count`、`total_chars`，`audiobook_summary` 提供 `total_duration_ms`、`chapter_count`、`codec_summary`。无对应载体或简介时相应值为 `null`。详情另含出版社、年份、语言、ISBN、`overrides` 和 `locked_fields`。书库筛选或单本请求中，无权访问与不存在均返回 404。响应不暴露服务器物理路径，音乐库选择标头不影响书库访问。

Android 书籍详情在书名下显示已知的有声书总时长。右上角「书籍操作」里的「书籍信息」展示格式、简介和同系列书籍，并可跳转到其他分册。具备对应权限的用户还可选择「编辑书籍」。手机进入全屏编辑，平板打开居中弹窗。有上传权限时，可点书名旁的封面或缺图占位图直接选图，封面独立上传。关闭和保存固定在顶部，有未保存的手工修改时关闭需确认。重新扫描和删除在操作菜单中按权限显示，删除保留二次确认。Web 书目详情的「编辑书籍」打开弹窗，按权限提供字段编辑、封面和载体操作。手动保存成功后关闭，失败或有冲突时保留草稿。在线候选仍需按字段处理，应用后保留其他手工修改。书架卡片和详情顶部共用「书目操作」菜单，具备管理权限时可从中重新扫描或删除书目。Google Drive 书库不显示重新扫描。「问 AI 助手」进入书籍对话。带电子书的书目在助手内读取当前账号的批注，有批注时显示「选择批注」。弹窗支持搜索笔记或划线、按章节筛选和跨章复核已选内容。章节名称来自书目页的电子书目录，目录未就绪时显示章节序号。默认均不选，点击「完成」更新提问上下文，取消或关闭保留上次确认的选择。首问只附带主动勾选的笔记文字，未写笔记的划线则使用所选摘录。用于请求批注的书籍 ID、未选批注与整章正文不随提问发送。

Web 阅读器的「问 AI」默认使用右侧浮窗，打开与关闭时保持正文、工具栏和翻页位置不变。宽窗口可点击「固定」切换为左右分栏，按浏览器和账号记住偏好。窄窗口始终使用浮窗。选段提问默认「防剧透」，以选段结尾为界。未选择文字时按当前页可见文字末尾定位。选择短人名可询问身份、经历和关系。使用模型时，人物卡按这三类列出有出处的事实，点击编号可回看对应原文。长选段保留解释、翻译和概括。出处可以跳转并返回。主动确认「全书讨论」后可使用模型对整本书的知识，不上传整书。切换模式重新开始对话并保留输入。受限模式无法保证生成式回答绝无剧透。

Android 阅读器长按选段后可直接打开阅读助手，手机使用已有阅读面板，平板支持固定到右侧。选段位置复用批注的 Unicode 码点索引。未选段时，从阅读工具栏按当前阅读断点回顾，不使用账号历史最远位置。本地默认查摘录，选择模型后可以提问，人物卡的编号可回到出处。全书讨论需要单独确认。退出面板可以在助手历史中查看已完成的问答。

选择模型并发送问题时，服务端按授权读取本版选段和相关前文。阅读问答及引用位置沿用账号会话保存，个人批注不会自动发送。阅读记录可在助手历史中查看，追问和重试在阅读器内进行。见[阅读范围与引用](agent-platform.md#阅读范围与引用)。

`PATCH /api/v1/books/{book_id}/metadata` 支持编辑书名、作者、演播、系列、卷号、简介、副标题、出版社、年份、语言、ISBN-10、ISBN-13 和标签。后七项默认收起，Web 从「更多信息」展开，Android 从「更多字段」展开。标签为同书库成员可见的共享分类，一本书可有多个标签。Android 书目关键词包含标签，筛选项由当前可见书目提取，按书库和完整标签名过滤。用户保存的字段进入覆盖和锁定记录，支持通过托管目录便携侧车导出。显式清空的可空锁定项在侧车中保存为 `null`。

书目版本从 1 开始，记录元数据、人工覆盖和锁定字段的写入，以及扫描、修复、配对或便携侧车引起的相应变化。个人进度、书签和批注使用各自的状态，书目元数据版本不变。PATCH 可附 `metadata_version`，在同一写事务内校验，失配返回 409 `book_metadata_version_conflict`。省略版本的旧调用方继续使用现有写入规则。Web 手工编辑和在线候选应用携带开窗版本，失败后通过详情只读核对。独立字段最多自动合并一次，系列名与卷号成组确认。同字段冲突逐组选择后保存，无冲突的草稿字段继续保留。候选应用保留未提交的其他字段。候选与手工草稿重叠时先确认。空 PATCH 仍校验指定的版本，版本和侧车保持原值。

候选应用成功后，Web 对照手工草稿的原基线与服务端新值。剩余草稿与远端变更重叠时立即展示差异，用户选择后才提交手工修改。放弃手工草稿时，已保存的候选字段继续生效。

书库角色逐级包含前一级权限。`viewer` 可阅读、收听并管理自己的进度、书签、批注和手写。`contributor` 可添加电子书。`editor` 可维护公共资料、封面和章节标题、检索元数据、给已有书目附加电子书和发起章节转写。`manager` 可扫描和修复、整理待确认文件、管理规则、配对和拆分、确认或退回投稿、处理冲突及维护回收站。所有者访问书库内容也需要对应的成员角色。

### 管理书目与书库

Web「管理中心 → 媒体库 → 书架与回收站 → 书库与存储」默认显示库列表。卡片进入管理详情，更多操作按钮与桌面右键共用快捷菜单。所有者在独立页内表单新建或编辑，创建和保存后回到目标库的详情。创建后由用户决定是否扫描。详情提供库概览、扫描与待确认文件或 Drive 同步、成员授权、迁移及删除。使用「在书架中打开」按目标库筛选书目，空库也保留当前筛选。

`POST /api/v1/books/{book_id}/rescan` 需要库管理员权限。`POST /api/v1/books/{book_id}/trash` 将书移至回收站，`GET /api/v1/books/trash` 列出本人有权管理的回收站书目，`POST /api/v1/books/{book_id}/restore` 恢复书目及其个人数据。投稿人在他人使用前可通过 `POST /api/v1/books/{book_id}/withdraw` 撤回自己添加的书。其他账号已经产生进度、书签或批注时返回 409 `book_already_used`，清除记录后仍保留使用标记。

只有兼任本库管理员的实例所有者可用 `DELETE /api/v1/books/{book_id}` 永久删除书目。删除书目返回 204，级联删除账号进度、书签和批注，清理托管副本、电子书缓存，以及 Drive 的服务端索引和服务器热缓存。保留导入源与 Drive 原文件，后续扫描可再次导入。

单书重扫读取该书关联的导入文件、所属分盘目录或直传托管副本，沿用本地修复的元数据与进度保留规则，并刷新封面与便携侧车。已有章节无法安全匹配时按修复冲突返回。Drive 单书重扫返回 409 `remote_storage_local_operation`。

`DELETE /api/v1/book-libraries/{library_id}` 仅所有者可调用，需客户端标头。它删除书库、书目、托管目录与缓存，保留导入源。扫描或迁移占用时返回 409。托管路径与导入源重叠或包含挂载点时拒绝清理。宿主机路径、建库删库、存储迁移与访问授权均由所有者管理。

`DELETE /api/v1/books/{book_id}/progress` 可带 `kind=reading|listening`，省略时清除两种载体的当前账号进度。 `POST /api/v1/books/{book_id}/progress/complete` 将该书可用载体的当前账号进度标为完成。两者需要 `personal:write`、书库访问和客户端标头，返回 204，保留书签、批注与其他账号状态。

`DELETE /api/v1/books/{book_id}/carriers/{carrier}` 接受 `ebook` 或 `audiobook`，需要客户端标头并限兼任本库管理员的所有者。双载体书返回 200 和 `{id, removed_carrier, requeued_skipped}`。更新保留原书 ID、元数据、封面及另一载体的全部账号数据，并清除自动配对键。电子书移除会清理托管文件、独占解析缓存、阅读进度、阅读书签与批注，包括 PDF 笔迹、识别文字和便签。有声书移除会清理托管文件、音轨章节、收听进度与音频书签。单载体书调用返回 409 `book_carrier_removal_invalid`。

本地移除更新托管便携侧车。若被移除的本地电子书来自已注册、可安全读取的 TXT 导入源，且文件当前未通过扫描准入规则，文件立即回到该书的待确认队列，此时 `requeued_skipped` 为 `true`。忽略规则和专用侧车文件名仍生效。Drive 移除仅清理对应载体的服务端索引及缓存。导入源保持只读，符合准入规则的载体以后可以再次扫描入库。

#### 批量书目操作

`POST /api/v1/books/batch` 要求登录和 `X-Wildstring-Client`。提交 `{book_ids, action, metadata?, carrier?}`。每次请求接受 1–100 个 ID，重复 ID 按首次出现位置去重。请求拒绝额外字段。批量修改书目或载体前检查全批归属。混用多个库返回 422 `library_required`，含无权访问或不存在的目标返回 404 `book_not_found`。

| 动作 | 权限 | 行为 |
| --- | --- | --- |
| `metadata` | `editor` 或 `manager` | 必须提交 `metadata`，至少提供 `authors`、`narrators`、`series_name`、`publisher`、`language`、`tags` 之一。仅写入并锁定提交的字段。本地书目更新便携侧车。标签默认替换，`tags_mode=add\|remove` 要求提供 `tags`，按每本书现有标签追加或移除并保序去重。 |
| `rescan` | `manager` | 沿用单书重扫。远端书目跳过，原因是 `remote_library`。 |
| `remove_carrier` | 兼任本库管理员的所有者 | 必须提交 `carrier=ebook\|audiobook`。沿用单载体移除和 TXT 回流规则。单载体书目跳过，原因是 `single_carrier`。 |
| `delete` | 兼任本库管理员的所有者 | 沿用单书删除。 |
| `mark_complete`、`clear_progress` | `personal:write` | 标记可用载体已读或清除进度，仅作用于当前账号。 |

通过整批检查后逐项核对操作权限。导入源保持只读。返回 `{action, total, succeeded, skipped, failed, requeued_skipped_count}`，其中 `total` 是去重后的数量，`succeeded` 是成功 ID 列表，`skipped` 与 `failed` 为 `{book_id, reason}` 列表。不可见和不存在均报告 `book_not_found`，失败原因使用错误码。单项失败后继续处理其他项。

Web 书架可对已加载的当前筛选结果多选。Shift 点击选中区间，切换书库或筛选条件、退出选择时清空选择。批量操作按当前账号权限显示，删除和移除载体需确认。删除正在收听的书或移除其有声书时停止对应播放器。

### 本地扫描与修复

`DISC`、`CD1`、`CD2`、`Disc 01` 及带副标题的分盘目录（如 `CD01 七星鲁王宫`、`Disc 2 - 深入`、`DISC - Bonus`，不含无编号无分隔的普通书名如 `Disc World`、`CD2015`）归并到上层书目目录，使用上层书名、封面和书目资料；直接位于书库根目录（`source_root`）下的 `CD1/` 等目录保持各自成书，不向根目录折叠。Google Drive 书库按云端父目录归属，不执行本地分盘折叠与系列推断；本地来源目录整体移动或改名不会自动删除旧书记录。多文件音频在所有盘号、轨号组合有效且唯一时按盘轨排序，盘号优先读标签，其次来自目录，未分盘按第一盘处理。整组有缺轨号或重复盘轨时按相对路径自然排序。中文标签尝试保守恢复 UTF-8 或 GB18030 误解码，明显损坏时使用可读文件名或目录名。作者和演播分别读取明确角色标签及目录资料。

多文件有声书中，无内嵌章节的音轨若共享同一清洗、归一化后的非空标题标签，且组内文件名主干不同，默认章名取各自的文件名主干。唯一标题标签和内嵌章名继续保留。

伴随文本仅从 `desc.txt` 读取简介、从 `reader.txt` 读取演播，文件名匹配忽略大小写。单份资料读取上限为 64 KiB，支持 UTF-8、GB18030、Big5 和带 BOM 的 UTF-16。识别出的卷、册、部、季目录为书目补齐系列名和卷号，已锁定或手动覆盖的字段优先。

扫描与监听共用 TXT 准入规则。已跟踪的 TXT 继续处理。普通 TXT 位于有声书目录（含分盘目录及归并书目目录）或含非隐藏、非符号链接子目录的目录时，首次入库需达到 16 KiB，或在前 16 KiB 解码文本中出现至少一条语义章节标题。独立叶子目录的普通 TXT 可直接扫描入库。直传沿用上传规则。

本地库的 `external_metadata_mode` 默认是 `sanitized`。扫描读取 `metadata.opf` 和 Audiobookshelf `metadata.json`，将 `series: ["系列 #1.5"]` 的首个有效条目映射到系列名与卷号，将 `publishedYear` 映射到年份。外部简介转成纯文本，纯转码器签名被丢弃；多卷系列中仅包含系列父目录名的 ABS 作者列表也被丢弃。`off` 跳过这两种外部侧车，`desc.txt`、`reader.txt` 和 WildString 便携侧车仍可使用。已锁定或手动覆盖的字段优先。关闭兼容性对后续读取生效。

`ignore_patterns` 默认是空列表，最多 64 条，每条去掉首尾空白后须为 1–200 字符，按大小写不敏感去重。扫描和监听用同一个 glob 判定，匹配来源相对路径或文件名。编辑时省略这两个配置字段会保留原值。规则匹配的文件不参与扫描准入，新规则匹配的既有待处理项转为已忽略。

### 扫描待确认文件

短 TXT 被扫描门禁跳过时进入待确认队列，归属目录唯一书目时关联该书。记录包含最多 800 个字符的原文预览及清洗预览，清洗会去除 BBCode、图片引用和常见试听或版权免责声明。文件大小与修改时间均未变化时保留人工处置，源文件消失或已在扫描中导入时清理待处理项。扫描和队列处置只读取来源目录。

以下端点要求书库管理员权限，写入需 `X-Wildstring-Client`。

- `GET /api/v1/book-libraries/{library_id}/skipped-files` 支持 `status=pending|ignored|absorbed_description|imported_ebook|all`（默认 `pending`）、`book_id`、`limit`（1–100，默认 25）和 `offset`。返回 `{items, total, pending_count}`，计数按书目筛选，`total` 还受状态筛选。项目提供 ID、书目 ID、状态、原因、大小、预览、更新时间与 `relative_path`。
- `POST /api/v1/book-libraries/{library_id}/skipped-files/{item_id}/resolve` 接收 `action` 并返回 `{id, status, book_id}`。用 `absorb_description` 将编辑后的 `description` 或预览保存为简介，写入覆盖与锁定字段并导出便携侧车，`book_id` 默认取关联书目。用 `import_ebook` 将仍可安全打开的已注册来源 TXT 按书库存储模式导入，显式提供同库 `book_id` 时配对，省略时创建独立书目。用 `ignore` 忽略该项，附带 `add_pattern` 可加入书库规则并忽略其他匹配的待处理项。Drive 书库调用本地处置返回 409 `remote_storage_local_operation`。

- `POST /api/v1/book-libraries/{library_id}/skipped-files/batch-resolve` 接收 `{item_ids, action}`，接受 1–100 个 ID，重复 ID 按首次出现位置去重，拒绝额外字段。仅限本地书库，书库写锁内逐项处置。`ignore` 忽略所选项，`absorb_description` 使用自动关联的同库书目与清洗预览（为空时用原文预览），`import_ebook` 复用大小和修改时间校验并导入独立电子书，应用目录元数据并导出侧车。已处置、无关联书目、简介无效分别跳过，原因为 `already_resolved`、`book_required`、`description_invalid`。响应为 `{action, total, succeeded, skipped, failed}`，跳过和失败项包含 `{item_id, reason}`。

Web「整理 → 待确认文件」汇总可访问的本地书库队列，书架在当前筛选范围内有待确认文件时提供直达入口。Web 管理中心可维护规则并按状态查看、预览和处置文件，可多选当前页待处理项进行批量处置。具备书库管理权限的账号在有该书待处理项时可从单书详情直接处置。

本地封面依次匹配 `cover`、`folder`、`front`、实际目录名和书名，文件名与图片扩展名均忽略大小写，并跳过隐藏文件和符号链接。扫描封面的上限为 64 MiB 与 8000 万像素，按 EXIF 方向缩放至 1600×1600 以内。HTTP 封面上传及 EPUB、MOBI、AZW3 内嵌图片上限为 8 MiB 与 2400 万像素。

`GET /api/v1/books/{book_id}/cover` 按书库成员资格读取 JPEG，书目不可见或缺图时返回 404。响应遵循[封面缓存](local-library-assets.md#封面缓存)约定，弱 `ETag` 按托管路径、文件大小和修改时间生成。`If-None-Match` 命中返回 304，无需读取图片内容。

`POST /api/v1/book-libraries/{library_id}/repair` 与 `POST /api/v1/book-libraries/{library_id}/scan?repair=true` 等价，均需书库管理权限和客户端标头。本地修复重新排序旧有声书，以同源文件和章内偏移迁移续听位置、音频书签及校对标题。修复和单书重扫将仍等于重复标题标签的旧章名更新为文件名主干，并保留已校对的不同章名。旧分盘条目可归并到同一个书目，已有多份同账号续听位置、多个电子书载体或手动字段冲突时报告该项无法安全合并。TXT 重解析按全书字符偏移迁移阅读进度、阅读书签与批注。发现源已替换或一个批注跨越新章节、现有单章节锚点无法表达时保留该书旧位置和目录，并报告该项需要人工核对。修复可重复执行，源文件保持只读。发生章节重排或重解析时旧进度会话需要重新读取检查点。

修复与单书重扫对每本书完整重算自动元数据，保留已锁定字段和手动覆盖。先读取载体内置字段，电子书提供的标题和作者可补充或覆盖音频提取结果。来源缺少字段时清空旧值，标题回退至载体或目录名。随后应用目录系列推断、书库当前允许的外部侧车、伴随文本，再应用摘要匹配的源便携侧车。关闭外部侧车兼容后，来自 `metadata.opf` 和 `metadata.json` 的旧自动值随重算消失。已入库 EPUB 可读取包内元数据并沿用已有解析缓存。重算后更新托管目录的 `.wildstring/manifest.json`。

Android 书架仅在选定一个本地书库且当前账号拥有该库管理权限时，在更多菜单显示扫描操作。扫描完成后按响应汇总新增、更新和失败数。全部书库、远端库与无管理权限的成员隐藏入口。

`GET /api/v1/book-libraries/{library_id}/scans` 返回扫描任务，工作过程中按书目更新 `scanned_files`、`added_books`、`updated_books`、`paired_books` 与 `sidecars_applied`。状态为 `running`、`completed`、`completed_with_errors` 或 `failed`。本地扫描和修复的 POST 响应还提供失败数 `errors` 及最近错误码 `error_message`。扫描占用返回 409 `scan_busy`，目录迁移占用返回 409 `library_migration_busy`。请求头或响应头提供的 `X-Wildstring-Trace-Id` 可关联诊断记录里的书库、书目、操作与冲突。硬链接的来源和托管目录须处于容器内同一个挂载卷，同一物理盘上的两个独立 bind mount 也会导致 `hardlink_cross_device`。书库管理页显示当前托管目录与存储模式，迁移表单默认选中当前模式，变更模式或填写目标目录后可提交。

### Google Drive 书库

所有者在「管理中心 → 媒体库 → 书架与回收站 → 书库与存储」选择 Google Drive，按[共享存储契约](storage-and-podcast-resources.md#google-drive-媒体存储)绑定目录和设置服务器热缓存。书库列表提供 `storage_backend`，所有者可查看绑定、授权状态、最近同步时间与热缓存占用。成员角色与自动配对沿用书架规则。

首次同步扫描所选目录，后续按变更同步。EPUB、TXT、MOBI 和 AZW3 的章节与图片在服务端解析并保存。PDF 的目录、检索、分行和页面渲染由服务端按版本读取原件。电子书下载和有声书播放使用同源端点，支持 Range。客户端无需 Drive 凭据。音频探测逐个暂存文件，读取标签、时长和内嵌章节后释放临时文件。已解析的 EPUB、TXT、MOBI 和 AZW3 正文在云端原件缺失后仍可阅读。下载原件、收听缺失音轨或渲染尚未缓存的 PDF 页面需先恢复文件并同步。

所有者在 Web 书架选定已连接的 `drive.file` 托管书库后，具备该库添加权限才能上传电子书。选择只读 Drive 书库时隐藏两项上传操作。电子书仍使用 `POST /api/v1/books` 或 `POST /api/v1/books/{id}/ebook`。通过「编辑书籍 → 上传电子书」附加原文时，文件存入对应的有声书文件夹。配对与拆分仅转移服务端载体引用和个人状态，Drive 上的原文件保留在原处。

`POST /api/v1/book-libraries/{library}/audiobooks` 只允许兼任该库管理员的所有者向可写 Drive 书库上传，每次提交一本书。以 multipart 的一个或多个 `file` 字段提交 MP3、M4A、M4B、FLAC、OGG、Opus 或 WAV 音轨。服务端在绑定目录下创建独立文件夹，逐轨上传，按文件名自然排序，成功返回 201 和 `{id}`。账号角色不足返回 403，Drive 只读返回 409，无法识别音频返回 422 `audiobook_invalid`。上传失败时尝试清理本次创建的目录，原有文件不变。也可直接同步已有的 Drive 目录。仅当子目录内有唯一一本电子书且书库启用了自动配对，才尝试与同目录的有声书自动配对。

## 载体、上传与阅读协议

Web 和 Android 写入 `listening-progress` 时可用 `X-Wildstring-Handoff` 标记 `playing`、`paused`、`seek`、`ended` 或 `off`。只有有效暂停发起[跨设备接续](../docs/architecture/client-continuity.md)，定位不刷新暂停时间，省略请求头或关闭接续不发起提示。阅读进度不参与。已隐藏或不存在的章节不接续。

同一本书可含电子书、有声书或两者。扫描同库识别配对，同文件夹已有外部上传书籍或候选歧义时保持独立，多文件有声书目录追加文件增量保留书目与进度；有管理权限的账号可显式配对（迁移并清理被并入目录的托管副本与侧车）或拆分。章节和媒体请求按书籍真实所属库授权，未授权时返回 404。有声书独立播放和记录进度，音乐和播客继续使用各自的队列、接续和统计。

`POST /api/v1/books` 以 multipart 提交 `file`，必须明确指定 `library_id`。缺少目标返回 422 `library_selection_required`，没有合适的库时不会自动建库或选择其他人的库。`POST /api/v1/books/{id}/ebook` 向现有书目附加电子书，由书目决定目标库，额外指定的库必须一致。成功直传返回 201 `{id}`。开启上传确认后，库管理员仍直接入库，其他有权上传者收到 202 `{status:"pending",submission_id}`。管理员可预览原件，按投稿版本确认或说明退回原因，确认时再次核对提交者权限和文件摘要。详情和决定使用 `/api/v1/sharing/submissions/{id}` 及其子路径。

上传电子书和封面、下载有界缩略图也支持[独立媒体授权](agent-platform.md#媒体数据通道)。电子书上传接受 EPUB、TXT、PDF 和无 DRM 的 MOBI、AZW3，书籍封面单独上传。硬链接库不接受直传，返回 409 `book_upload_library_required`。音频扩展名、音视频 MIME、音频特征字节或 EPUB 内音频均返回 422 `audio_upload_forbidden`，不支持的电子书格式返回 422 `unsupported_ebook_format`。本地有声书通过只读扫描来源进入书库。

公共书目元数据基础来源（`Apple iTunes` 含电子书与有声书、`Open Library`、`Google Books`）由 `GET /api/v1/books/metadata/sources` 与 仅所有者可用的 `PUT /api/v1/books/metadata/sources` 管理启用状态（默认启用 `itunes` 与 `openlibrary`，`google_books` 默认不启用）；`GET /api/v1/books/{book_id}/metadata/search` 支持按逗号分隔的 `sources` 或单 `provider` 检索，并透传 Fake-IP 拒绝（422 `remote_url_fake_ip`）与上游限流（429 `book_metadata_rate_limited`）。

### MOBI 与 AZW3

支持无 DRM 的 MOBI 与 AZW3，单本文件与解压上限均为 64 MiB，超出返回 413 `ebook_too_large`。本地扫描、监听、硬链接预检、独立副本、上传确认、重扫和 Drive 同步识别 `.mobi` 和 `.azw3`，扩展名忽略大小写。它们按电子书准入，短 TXT 待确认规则保持原样。下载 MIME 分别为 `application/x-mobipocket-ebook` 和 `application/vnd.amazon.ebook`。

服务端以纯 Go 读取 PalmDB、独立 PalmDOC、MOBI6/7 和 KF8。支持无压缩与 PalmDOC LZ77、UTF-8 与 CP1252。双头书优先读取 KF8 的 HTML 主流与骨架、片段，缺少骨架时使用可用 NCX、分页和一至三级标题。EXTH 503 书名优先于内置完整书名和 PalmDB 名，100 可重复提供作者，101、103、104、106、524 分别映射出版社、纯文本简介、ISBN、出版日期和语言。保留可编辑的 `published_year`，完整日期另见只读 `source_published_date`（YYYY-MM-DD）。内嵌封面按首图记录与 EXTH 201 定位，缺少偏移时尝试首个图片记录。既有封面和目录封面优先。JPEG、PNG、GIF、WebP 插图统一转为 JPEG，控制记录和外链不作为插图读取。

上传拒绝时返回 422。加密内容为 `drm_protected_ebook`，Huff/CDIC 为 `unsupported_mobi_huff_cdic`，其余未知压缩、版本、编码分别为 `unsupported_mobi_compression`、`unsupported_mobi_version`、`ebook_encoding_unsupported`。损坏容器或正文为 `invalid_mobi`，块数超限为 `mobi_too_large`，不可用图片为 `book_image_invalid`，音视频记录为 `audio_upload_forbidden`。批量扫描按单文件计错并继续，其余书目可正常入库。

### 电子书章节与资源

`GET /api/v1/books/{book_id}/ebook/chapters/{spine}` 返回 `{spine_index,title,blocks}`，`GET /api/v1/books/{book_id}/ebook/assets/{key}` 读取块引用的本书图片。新增格式的 `format` 使用 `mobi` 或 `azw3`。章节位置同时用于正文向量、`search_archive`、`ebook/recall` 和 `get_book_text`。助手仍需 `books:text`，沿用[阅读范围与防剧透规则](agent-platform.md#阅读范围与引用)。

EPUB、TXT、MOBI、AZW3 阅读内容以章节 manifest 和服务端净化后的语义块返回。块包含 `block_index`、`tag`、`runs`（支持行内 `bold` / `italic` / `code` 样式与 `child.tail` 保序）、`text`、`char_len` 和可选 `image_key`。原 EPUB 的脚本、外部样式和远程资源不交给阅读器执行或加载，压缩归档与 `spine` 条目受解压上限约束。缓存图像与音频流使用同一书库授权。滚动与分页使用同一个 `(spine_index, block_index, char_offset)` 阅读锚点。

`GET /api/v1/books/{book_id}/ebook/manifest` 逐章返回 `is_group` 与可空 `target_spine_index`。TXT 仅季或卷层级的单标题块、EPUB、MOBI、AZW3 仅含标题块的页面在后面有可读章时视作分组。连续分组指向之后首个非空可读章的原始 `spine_index`。普通章、无标题续段、卷首正文、纯图封面与无后继的尾页返回 false 和 null。客户端目录与顺序导航可跳转到目标，恢复、搜索、书签、批注仍使用原锚点，不重排或删除章节。

顶层 `last_readable_spine_index` 返回最后一个可读章的原始索引，无可读章为 null。提交 `completed=true` 的门槛为该章末块，忽略尾部空页与纯分组标题，手动标完读也定位到该章。全书无可读内容沿用末页兜底。

TXT manifest 中的 `level` 表示语义层级，1 对应季、部、篇，2 对应卷或册，3 对应章、回、节、话、幕、序章、尾声等。无标题前置段和自动续段使用 0，仍通过原始 `spine_index` 连续阅读。章节目录与计数优先使用有语义标题的条目，全书无语义标题时展示可读分段。EPUB 的无标题纯图封面显示为「封面」。manifest 的 `content_revision` 用于区分同一文件经不同版本解析后的章节缓存。

在 Android 阅读器中，手机目录从底部打开，平板沿用侧栏。打开时定位到当前章附近。选择目录项从目标章开头继续阅读，清除先前的临时跳转记录。搜索、标注、对齐和问答引用仍支持返回。当前阅读会话按账号、书目和原文版本缓存最近三章，关书或重新载入时释放。正文显示无需等待离线缓存写入。

### 电子书朗读偏好

`GET /api/v1/books/{book}/tts-preferences` 读取当前账号和本书的偏好。向同一路径 `PUT` JSON 更新，省略的字段保持原值。两者均返回 200 和全部三个字段。算力模式属于设备本地设置，不由服务端同步。书架会话读写均需登录，写请求携带 `X-Wildstring-Client`。无权访问、已回收或没有电子书载体返回 404 `book_not_found`，未知字段（含 `engine_mode`）或非法取值返回 422 `invalid_request`。

| 字段 | 默认值 | 取值 |
| --- | --- | --- |
| `voice_id` | `warm_narrator` | 最长 64 字符，限下表的 12 个标准 ID |
| `speed` | 1.0 | 0.5 到 2.0，含端点。原速音频由客户端调速播放 |
| `target_lang` | `null` | `zh-CN` 或 `en`，显式传 `null` 清除默认翻译目标 |

#### 标准声纹（V1）

`book_tts_preferences` 按账号和书目只同步上表三个偏好字段（D7A），不回传 `engine_mode`。偏好和单次朗读使用相同的 `voice_id`，服务端向节点原样转发。两处传入未知 ID 均返回 422 `invalid_request`。

8 款为 Zyphra 官方预设，另 4 款中文声纹来自 `ATH-MaaS/CSEMOTIONS`（Apache-2.0），取自 [kyoro1123/baybook 的固定版本](https://github.com/kyoro1123/baybook/tree/08f3acbe16ff38150d1826379477c64141d25bfe)。每份 CSEMOTIONS 声纹为 896 B 的 NPY 文件（128 B 文件头 + 192 个小端 `float32` 值）。下表的声纹名用于映射，接口仅传标准 ID。

| 分组 | `voice_id` | 中文名 | 英文名 | 特点 | 来源与声纹名 |
| --- | --- | --- | --- | --- | --- |
| 中文 | `zh_male_1` | 文学男声 | Literary Male | 普通话 · 文学朗读 | CSEMOTIONS `male005` |
| 中文 | `zh_female_1` | 文学女声 | Literary Female | 普通话 · 细腻叙事 | CSEMOTIONS `female005` |
| 中文 | `zh_male_2` | 播报男声 | Broadcast Male | 普通话 · 日常播报 | CSEMOTIONS `male004` |
| 中文 | `zh_female_2` | 播报女声 | Broadcast Female | 普通话 · 日常播报 | CSEMOTIONS `female004` |
| 中文 | `warm_narrator` | 温暖旁白 | Warm Narrator | 活力男声 | Zyphra Haoran |
| 中文 | `bright_narrator` | 明亮旁白 | Bright Narrator | 活力女声 | Zyphra Meilin |
| 英文 | `calm_narrator` | 沉静旁白 | Calm Narrator | 英式男声 | Zyphra Rupert |
| 英文 | `deep_narrator` | 低沉旁白 | Deep Narrator | 美式男声 | Zyphra Wyatt |
| 英文 | `gentle_storyteller` | 温柔讲述 | Gentle Storyteller | 美式女声 | Zyphra Savannah |
| 英文 | `clear_reader` | 清晰朗读 | Clear Reader | 英式女声 | Zyphra Imogen |
| 英文 | `lively_storyteller` | 生动讲述 | Lively Storyteller | 活力男声 | Zyphra Jett |
| 英文 | `soft_reader` | 轻声朗读 | Soft Reader | 轻声女声 | Zyphra Willow |

阅读器按「中文音色（6）」和「英文音色（6）」分组（G1），各组内顺序如上。优先展示与书籍正文语言相符的一组，无法从正文判断时参考书名。另一组仍可选择，排序不改变默认音色或已保存的偏好。

### 端侧模型镜像

登录后 `GET /api/v1/models/on-device` 返回 `{packs,attribution}`。朗读包 `zonos3-mini` 来自 `Zyphra/ZONOS3-Mini`，翻译包 `hy-mt3-1.8b-q4_k_m` 来自 `tencent/Hy-MT3-1.8B-GGUF`，两包均为 `Apache-2.0`。选型与双源下载设计致谢 `kyoro1123/baybook`（GPL-3.0）。`GET /api/v1/models/on-device/{pack_id}/files/{filename}` 只提供已核验文件，支持 HEAD、Range、If-Range 和 ETag，未就绪返回 404 `model_not_cached_on_server`。

仅服务器所有者可在 `/api/v1/manage/on-device-models/{pack_id}` 查询状态（GET）、预取或续传（POST 追加 `/prefetch`）、清理（DELETE）。写操作需 `X-Wildstring-Client`。媒体卷 `cache/model-mirror/` 可随缓存排除备份。启动和下载后的后台核验显示 `verifying`，下载和核验期间禁止清理。预取前可用空间需达到剩余字节数加 512 MiB，否则返回 507 `model_storage_error`。固定版本、字段与状态见[模型镜像契约](../docs/architecture/model-mirror.md)。

### 段落朗读和翻译

以下接口与阅读正文使用相同的成员授权。请求必须使用本版章节的零基整数 `spine_index` 和 `block_index`。服务端自行取出该段，去掉控制字符和多余空白，保留 `don’t`、`——`、`…` 等自然停顿和连写。位置缺失、负数、未知字段或超范围参数返回 422 `invalid_request`，找不到块返回 404 `book_block_not_found`，清洗后超过 4,000 个字符返回 422 `ebook_block_too_large`。仅获授权的节点朗读与翻译结果进入全书共享缓存；个人对话模型回退译文按账号隔离，**客户端不得上传本机生成的音频或译文**，请求体也不接收原文。

- 只读成员（`viewer`）可读取已缓存的朗读音频和共享节点译文，但未命中缓存时触发节点任务、预取或模型回退需要 `editor` 或 `manager` 角色，否则返回 403 `permission_denied`。
- 服务端 TTS 音频存放在媒体卷 `cache/ebook-tts/`，记录 `size_bytes` 与 `last_accessed_at`，受环境变量 `WILDSTRING_EBOOK_TTS_CACHE_MAX_MB`（默认 `1024` MiB）容量上限与 LRU 淘汰约束。同键替换时删除旧音频文件；永久删除书目、删除书库或移除电子书载体时同步删除磁盘音频；启动与定期清理回收遗留的临时文件和孤儿音频。

`POST /api/v1/books/{book}/ebook/tts` 除位置外可传 `voice_id`、`speed`（同上，只对本次生效）、`prefetch`（0–3，默认 0）和 `wait_ms`（0–15000，默认 8000）。纯图片或清洗后的空段返回 422 `empty_tts_block`。

- 按书目、清洗后 UTF-8 正文的 SHA-256 与音色查询音频。缓存命中立即返回 200 并刷新 `last_accessed_at`。未命中时由 `editor` 或 `manager` 唤醒有权处理本库的在线朗读节点。等待期间由完成事件立即唤醒并返回 200。
- 成功体为 `{status:"ready",cache_key,audio_url,duration_ms,format,source}`，`format` 是 `ogg`、`opus` 或 `wav`，`source` 为 `cache` 或 `worker`。改变语速复用音频。具编辑权限时，即使命中缓存，也可按 `prefetch` 后台为后续非空且不超限段落去重预取，可跨章，跳过已有缓存和冷却期内的失败段。
- 未命中且无可用节点时返回 503 `tts_worker_unavailable`。近期已失败段落处于 60 秒负缓存冷却期内时直接返回 502 `ebook_worker_failed`。
- `GET /api/v1/books/{book}/ebook/tts/audio/{cache_key}` 按书目和键再次鉴权并刷新 `last_accessed_at`。支持 HEAD、`Accept-Ranges: bytes`、206 和 416。无权访问、键与书不匹配或媒体缺失返回 404 `tts_audio_not_found`。

`POST /api/v1/books/{book}/ebook/translate` 除位置外必须传 `target_lang`（`zh-CN` 或 `en`）。图片或空段返回 422 `empty_translation_block`。先查本书共享节点译文（`user_id IS NULL`），再查本人个人模型译文（`user_id = 当前账号`），命中无需模型权限或编辑角色。未命中时要求 `editor` 或 `manager`，优先选择有权处理本库的在线翻译节点，最多等待 15 秒。没有节点时，使用本人可访问的站内对话模型，只提交这一段，要求仅输出忠实简洁的译文，结果仅存入本人范围，不写入全书共享缓存。沿用站内 AI 授权和配额，额度耗尽返回 429。无可用提供方返回 503 `translation_provider_unavailable`，模型译文无效返回 502 `invalid_translation`。成功返回 200 `{status:"ready",translation,source,model}`，`source` 为 `cache`、`worker` 或 `model`。

两种节点任务仍在排队或运行时，等待到期返回 202 `{status:"queued",job_id}`。排队超过 5 分钟或无匹配在线节点时自动过期为 `ebook_worker_offline` 并返回 502 `ebook_worker_failed`。可用相同段落参数重试，任务继续运行，同键在途请求复用任务。客户端不通过通用任务接口读取私有段落。

#### Worker Protocol V1

所有者通过 `PUT /api/v1/podcasts/transcription-workers/{worker_id}/book-libraries` 授权。节点携带独立 Bearer 令牌、`X-WildString-Worker-Protocol: 1` 和 `protocol_version: 1`，向 `POST /api/v1/transcription/worker/claim` 声明 `capabilities.job_types`，可用 `wait_sec=0..25` 长轮询。新交互请求优先并立即唤醒节点。领取返回任务 ID、类型、租期、清洗后的 `text` 和下表字段。

| 类型 | capabilities 附加字段 | 领取附加字段 | complete 附加字段 |
| --- | --- | --- | --- |
| `ebook_tts` | `ebook_tts:true`、`tts_model`，例如 `Zyphra/ZONOS3-Mini` | `voice_id,tts_model` | `tts_model,format,duration_ms,audio_base64` |
| `ebook_translate` | `ebook_translate:true`、`translation_model` | `target_lang,translation_model` | `translation_model,translation` |

节点用 `POST /api/v1/podcasts/transcription-jobs/{job_id}/progress` 续租，向同任务的 `/complete` 提交原 `job_type` 与结果，凭 `Idempotency-Key` 幂等重交，失败走 `/fail`。原速音频用标准 Base64，解码后不超过 16 MiB，时长须为正整数，校验 RIFF/WAVE 或 Ogg Opus/Vorbis 头。超限为 413 `ebook_audio_too_large`。音频先在事务外写入临时文件并改名落盘，提交成功后淘汰超额缓存并删除被替换的旧文件。无效能力、数据或模型不匹配为 422 `invalid_ebook_tts_capability`、`invalid_ebook_translate_capability`、`invalid_ebook_audio`、`invalid_translation`、`tts_model_mismatch`、`translation_model_mismatch`。撤权、降级为只读成员、段落变化或租约失效返回 403 或 409 并立即结束失效租约，节点丢弃结果。完整声明、调度与重试见[计算契约](compute.md#电子书段落朗读与翻译)，存储与授权边界见[阅读架构](../docs/architecture/ebook-reading.md)。

### 正文、笔记与逐字稿搜索

以下 GET 接口共用查询参数 `q`（1 至 200 字）和 `mode`。默认 `hybrid`，显式 `keyword` 只查关键词，不向节点发送查询。响应含 `items` 和 `semantic_available`。每条结果的 `match_kind` 为 `exact`（关键词命中）或 `semantic`（仅按语义召回）。

| 范围 | 路径 | 结果与定位 |
| --- | --- | --- |
| TXT、EPUB、MOBI、AZW3 正文 | `/api/v1/books/{book_id}/ebook/search` | 最多 50 条，用 `spine_index`、`block_index`、`char_offset` 定位摘录 `excerpt`。 |
| PDF 文字层 | `/api/v1/books/{book_id}/ebook/pdf/{sha256}/search` | 最多 100 条，返回从零开始的 `page`、`excerpt` 和 `rects`。语义命中定位到页，无精确字框时矩形数组为空。 |
| 个人笔记 | `/api/v1/books/notes/search` | 汇总本人勾选书库的批注、划线、书签与已同步的手写识别文字，优先人工校正。可用 `library_id` 限定单库。合并后按 `offset`、`limit` 分页，默认 50 条，最多 100 条，附 `total` 和 `has_more`。 |
| 有声书逐字稿 | `/api/v1/books/{book_id}/audiobook/transcripts/search` | 跨章查找与当前音频签名、分章边界一致的最近成功稿件，优先校订层，跳过隐藏章。最多 50 条，返回 `chapter_index`、章内秒数 `start` 和 `end` 及 `text`。 |

**前文回顾** 使用 `GET /api/v1/books/{book}/ebook/recall?q=吴承瀚&spine_index=2&block_index=9&char_offset=40`。按书籍成员资格校验，外部 Bearer 另需 `books:text`。去首尾空白后查询须为 1–120 个 Unicode 码点。三项坐标从零开始，必须指向已有章节、正文块和块内码点位置，允许块尾。无效参数返回 `422 invalid_request`，不可见返回 404。

只在光标前逐块按原文匹配，匹配和摘录均不越过光标，不调用模型或向量服务。返回 `{query,total_before,first_mention,recent_mentions}`。每次出现包含 `spine_index,chapter_title,block_index,char_offset,match_length,excerpt`，长度和偏移以码点计。最早一次单列，其余按由近到远返回最多三次。无结果时最早一次为 `null`，最近列表为 `[]`。

服务端按当前账号、已勾选书库和内容版本筛选向量，等待查询向量后重新核对权限。笔记和识别文字另需本人开启 `allow_worker_note_processing`。Web 书架的「笔记」页与 Android 共用该授权，修改时保留识别文字同步偏好。没有本人授权时，笔记内容和笔记查询都不发送给节点。没有可用索引、没有已授权的在线 `text_embed` 节点、等待超时或只查关键词时，`semantic_available` 为 `false`，保留原有关键词检索。

查询向量可用时，服务端按关键词原始次序与向量余弦相似度次序做倒数排名融合（RRF）。每路从第 1 名起按 `1 / (60 + 排名)` 计分，命中同一笔记、正文段落、PDF 页或章内起点时合计，两路同分优先保留关键词次序。同一段落或页的多个精确命中保留各自定位，只有第一条叠加该位置最高的语义分。此时 `semantic_available` 为 `true`，即使没有额外语义命中。

Web 与 Android 在笔记、电子书正文、PDF 文字层和有声书逐字稿结果返回后显示本次采用的检索方式，编辑查询或请求失败时清除旧提示。PDF 阅读器里的手写笔记和目录仍按关键词匹配，手写识别文字的语义搜索在书架「笔记」。听书时点击逐字稿搜索结果跳到对应章节和时间，可返回原位置，保持播放或暂停状态。

### 有声书章节与音轨

Web 的迷你播放器同一时间只显示一种内容，最右侧列表入口按当前类型显示音乐队列、播客待播或本书章节。点击封面展开、收起、查看列表均不切换内容。切换到其他播放内容时保留听书断点。当前为有声书时，本机播放快照只保存书籍标识和播放器设置，刷新后重新核对账号权限与断点，保持暂停。

Web 的书目详情、全屏目录与底栏列表共用有声书章节列表。章名已有序号时不再另加编号，纯数字标题与章序一致时按章号展示，不改写原始标题。播放器目录打开时定位到当前章，搜索和筛选时保留原始标题匹配。底栏章节列表在按钮上方弹出，单独滚动，主页面保持原宽。选章、点击外部或按 Escape 都能关闭。电子书阅读器里的章节入口仍使用模态弹窗。

Web 详情页展示整本收听进度。底栏和展开播放器共用本次会话的进度范围，默认本章。有多个可播放章节时可切换到整本，切换不改变音频位置。整本按可见章时长累加，章界归到下一可见章，隐藏章不计。指针拖动时显示目标章与章内时间，松手才定位，保留播放或暂停状态。存档仍以章号和章内毫秒为准。具备系列名和卷序的书目才显示系列连播选项。

Web 恢复听书时先加载章节断点，再以文件内章首加章内进度定位。定位期间可以取消起播。只有核对音频实际位置后才允许播放并上报进度。首次定位未生效时再尝试一次，仍未到达则保持暂停、保留断点并提供重试。旧播客队列的自动定位不算用户操作，手动拖动仍会取消未完成的接续。

Web 和 Android 支持通过 [Cast Bridge](cast-bridge.md#队列与媒体权限) 投放，Android 也能直连 DLNA 并优先使用已下载的音轨。每次下发一章，ID 为 `book_ch_<book_id>_<chapter_index>`。可选的 `stream_path` 指向同源音轨，`clip_start_ms` 和 `clip_end_ms` 表示文件内章界。投放按 1× 播放，切换输出保留章节和章内位置。客户端沿用 `/api/v1/books/{id}/listening-progress` 同步 `chapter_position_ms`，遇到 409 提示恢复。桥和直连端在章节及相邻边界均不预载或自动切歌。客户端只在匹配当前章节的 `stop_reason="ended"` 时按隐藏章和系列规则显式发送下一条 `play_queue`。

`GET /api/v1/books/{book_id}/audiobook` 需要书库成员资格，返回 `total_duration_ms`、`chapters` 和 `files`。章节保留章序号、音轨序号和时段，另含可空的 `section_title` 与布尔 `hidden`。音轨公开 `file_index`、`relative_name`、`duration_ms`、`codec`、`file_size`、`start_book_ms`。

以下路径相对 `/api/v1/books/{book_id}/audiobook`，写入均校验书库授权和客户端标头，本地书库保存时刷新便携侧车。侧车超过便携格式大小上限时返回 422 `sidecar_manifest_too_large` 并回滚本次更改。

| 方法和路径 | 所需权限 | 请求与结果 |
| --- | --- | --- |
| `PATCH /chapters/{chapter_index}` | `editor` 或 `manager` | 提供 `title`、`section_title`、`hidden` 中至少一项。空字符串或 `null` 清空分组。返回章节序号和这三个字段。 |
| `PATCH /chapters/batch` | `editor` 或 `manager` | `{items}` 含 1 至 5,000 项。每项含唯一的 `chapter_index` 及至少一个改动字段。任何章节不存在时整批返回 404。成功时返回完整清单。 |
| `POST /chapters/reset-from-tracks` | `manager` | 每条音轨生成一章，以文件名主干命名，覆盖原章节区间、分组及隐藏标记。成功时返回完整清单。 |
| `POST /files/reorder` | `manager` | `{file_indices}` 须为全部音轨序号的完整排列，非法排列返回 422。保留同一音轨内章节顺序、标题、分组与隐藏标记。Google Drive 书库返回 409 `remote_storage_local_operation`。成功时返回完整清单。 |

重排与重置按原音轨和毫秒位置迁移所有账号的收听进度和音频书签。进度版本递增，旧会话须重新读取检查点。便携侧车按文件摘要和章内区间恢复章节元数据。修复和单书重扫按源文件排序规则重建，匹配相同音轨区间的章节继续使用库内的分组与隐藏标记。

Web 提供双栏章节与音轨管理器，窄屏使用「章节 / 音轨」标签切换。Web 和 Android 的详情及播放器目录按书内分组筛选，20 章起提供搜索与当前章节定位。Android 在章节标题区按需展开搜索，收起时清空关键词并保留分组和隐藏章节选择。隐藏章默认折叠，展开后可手动点播。连播和下一章跳过隐藏章，末尾只有隐藏章时可正常完成。剩余时长合计当前章剩余的音频和后续可连播章节。

## 助手阅读书籍

普通书库成员可用 [Agent 分页工具](agent-platform.md#分页阅读)查看已勾选书库的目录、电子书正文、PDF 文字层及就绪的有声书逐字稿。章节和页码沿用阅读器的零起索引，未完成的书默认封顶到本人当前章节或页。双载体不会直接互换电子书和听书的章节编号。仅用户明确要求后文或全书总结时传 `allow_spoilers:true`。

站内助手继承当前账号的权限，外部凭据读取目录需 `library:read`，正文、PDF 文字层和听书逐字稿需 `books:text`，本人批注、书签、PDF 文字便签和手写识别结果需 `notes:read`，查询本人进度需 `personal:read`。以上权限不授予资料编辑或书库管理能力。

## AI 书目整理

[Agent 工具](agent-platform.md#权限及工具)使用独立书库授权，桌面和手机 Web 也使用同一套校验。当前音乐库选择不影响书架检索。

| 工具                      | 输入与返回                                                                                                                                                                     |
| ------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------ |
| `list_book_libraries`     | 返回可访问的书库 ID、名称、存储后端、配对与外部侧车策略及书目数量。                                                                                                            |
| `list_books`              | 可按 `book_library_id`、`q` 和 `format=all\|ebook\|audiobook\|both` 筛选，分页返回书目和载体摘要。                                                                             |
| `get_book_detail`         | 传入 `book_id`，返回公开元数据和 SHA-256 `state_digest`。有声章节使用 `chapter_offset`、`chapter_limit`，默认 100，最多 200 条，返回 `chapters_total` 和 `has_more_chapters`。 |
| `list_book_skipped_files` | 可按 `book_library_id`、`book_id` 和 `status` 筛选，默认只查 `pending`，也可查询处置后的状态或 `all`。返回相对路径和文本预览。                                                 |

前三项需要工具 scope `library:read` 和对应书库的成员资格。`list_books` 和 `list_book_libraries` 按显示范围检索。待确认文件需要 `library:manage` 和对应书库的管理员权限。仅满足两项时可查看待确认计数或详情中的待确认文本，单书详情最多附带 100 条关联项。书架工具与草案快照使用书目 ID、相对文件名和公开元数据，响应中不含物理存储路径。

`book_curation` 草案接受 `{book_id,state_digest?,metadata?,chapters?,skipped_files?}`。元数据允许手动编辑支持的书目字段（含书名 `title`，不可置空为 `null`；`book_curation_batch` 单项同此规则，与仅作用于系列名的 `book_rule` 及多选统一覆写的 `POST /api/v1/books/batch` 区分），变更的字段自动锁定。章节变更按唯一的 `chapter_index` 指定标题、分组和隐藏状态。待确认文件用 `{item_id,action,description?,add_pattern?}` 表示，只支持 `absorb_description` 和 `ignore`，且需要本地书库与管理权限。一份草案最多修改一次简介。被吸收的文本显示在简介差异中，忽略规则可同时处置库内其他匹配项。 `book_curation_batch` 限同一书库，跨库创建返回 422 `library_required`。已有草案按每个目标的最新成员资格校验，失去任一库权限后整批不可见。

`state_digest` 由服务端计算，覆盖元数据、人工覆盖与锁定字段、全部有声书章节的状态及关联或未归属待确认文件的状态。创建时校验客户端提供的摘要，缺省时取当前值，应用时在事务内重算。摘要失配返回 409 `book_curation_conflict`。本地便携侧车超过大小上限时返回 422 `sidecar_manifest_too_large` 并回滚应用。只读导入源保持原样。

`POST /api/v1/agent/books/{book_id}/curation-draft` 需要 Cookie 会话、`X-Wildstring-Client`、书目可见性和 `editor` 或 `manager`。传入 `{connection_id,instructions?,max_calls?,locale?}`，说明至多 1,000 字符，模型调用预算为 1 至 8 次，默认 4 次，语言为 `zh` 或 `en`。模型只能读取当前书与获准查看的待确认文件，最多创建一份待确认草案。返回 `{draft,summary,tool_calls,trace_id}`，没有改动时 `draft` 为 `null`。Web 有已启用模型连接时才显示单书入口，确认后刷新书目、播放器目录及待确认队列。

## PDF 原版阅读

服务端识别 PDF 并用第一页生成封面。每个物理页占用一个从零开始的 spine 序号，章节标题为从一开始的页码。沿用阅读进度接口，块和字符偏移固定为 0，进度按当前页号除以总页数计算。PDF 无重排正文，不参与有声书原文对齐。

Android 有可用模型时，点「问 AI」后可用手指或笔框选文字、框选图片，或问本页。文字为空时预览裁图，支持直接选择图片处理插图和文字层错误的页面。点开预览可展开，点「重新框选」可更换范围。选好后点「赏析」「译成白话」「解读图片」或输入问题才请求模型。图片需要支持视觉输入的模型。可以继续追问或切换临时会话。见[阅读范围与引用](agent-platform.md#阅读范围与引用)。

- `POST /api/v1/books/{book_id}/ebook/pdf/{sha256}/{page}/excerpt` 预览选区，请求体为 `{left,top,right,bottom,image}`。坐标使用原页左上角为原点的归一化有效矩形，整页为 `[0,0,1,1]`。按原件版本和书库权限读取，无模型调用。文字预览保留换行，最多返回 8001 字以提示超过提问上限。图片预览返回长边不超过 2048 像素的 JPEG。均不带用户批注。
- 目录和批注共用三横杠入口，可点按或左右滑动切换。点目录与批注面板的「添加便签」，在原页点按放置。也可用平板顶栏或手机更多菜单里的同名操作。每张便签可输入文字或手写，点标记可重新编辑或确认删除。批注页支持按页码及便签文字摘要筛选，点条目跳回对应页并打开便签。保存后按账号同步，打开目录与批注、重新打开阅读器或回到前台刷新。便签与原页笔迹、识别结果相互独立。
- Android 用手写笔放置便签直接进入书写，用手指放置默认输入文字，空白时可切换。手写便签支持小窗和全屏。两种尺寸共用画板，预览和已保存笔迹在同一画布上用 Jetpack Ink 绘制。手写笔落笔立即显示，手指按下时保留首点，移动时显示笔迹，单点抬手也能保存。平板横屏可在右侧分栏，翻动左侧原文保留便签的初始页码。双指平移缩放，点倍率切换放大与适配。Esc 先退出全屏，Ctrl+Z 撤销、Ctrl+Shift+Z 重做、Ctrl+S 保存。关闭有修改的便签可以保留草稿，保存才写到服务端。
- 草稿按服务器、账号和书籍版本保存在设备上。可借助已安装的中英文手写识别语言包提取搜索文字，也可手动输入关键词。在本机的批注与书内搜索中按便签摘要或已保存的识别结果查找。识别文字按便签版本匹配，修改笔迹后需要重新识别。
- 同一 PDF 路径下，`GET /stickies` 按页返回本账号本版的标记与文字摘要（前 100 字），`GET /{page}/stickies/{id}` 读取单张。写入 `PUT /{page}/stickies/{id}`，客户端提供 UUID、归一化锚点 `x,y`、`version`、`text` 和 `strokes`。初次版本为零，后续更新内容保留原锚点。文字最多 8000 字，文字和笔迹恰有一种非空。手写使用与原页相同的 Google Ink 编码和容量限制，便签宽高比固定为 2:1。`DELETE /{page}/stickies/{id}?version=...` 删除。版本冲突返回 409。读写需个人数据权限、书库可见性及对应版本，写入要求客户端标头。

Web 和 Android 从详情或阅读器的「目录」入口按需读取 GET /api/v1/books/{book_id}/ebook/pdf/{sha256}/outline。返回 PDF 内嵌书签，按原始顺序列出 title、level 和从零开始的 spine_index。保留同页多个标题，只允许跳到文档内部的有效页面，不执行外部动作。按页定位，多个标题共用同一目标页时只突出页码。读取使用页面接口的书库授权和原件版本核验。目录从托管文件读取，已有 PDF 不用重新入库。无可用书签时返回空数组，两端保留页码跳转，不把物理页列表当作章节。

- 读取 manifest 后，使用其 sha256 和从零开始的页序号访问 GET /api/v1/books/{book_id}/ebook/pdf/{sha256}/{page}/page.jpg，按需呈现原版页面。文件上限 256 MiB，最多 5000 页。需要书库读取权限。
- 放大时用同路径 GET /detail.png 从原件重绘可见区域。edge 是目标整页长边像素数（1 至 24576）。left、top、right、bottom 是相对左上角的归一化裁切边界。只渲染所选区域，每边最多 4096 像素且最多 1200 万像素。预览和高清图共用页面坐标，高清请求失败仍可看预览。
- GET /lines 返回按页面坐标归一化的文字行矩形数组，每项为左、上、右、下，不含正文。相邻字框按行合并，扫描件无文字层时返回空数组。两个端点与页面读取共用书库授权和文件版本校验。
- [PDF 文字层搜索](#正文笔记与逐字稿搜索)按 `sha256` 缓存提取结果到 `book_cache/pdf-text/`。关键词取前 50 个匹配页，每条最多 32 个归一化高亮矩形。扫描版 PDF 无文字层时返回空列表。
- GET /api/v1/books/{book_id}/ebook/pdf/{sha256}/ink-pages 返回当前账号在这一版本中有批注的页，按页码升序列出从零开始的 page、笔迹版本 version 和笔数 count。使用与单页读取相同的授权，不返回其他用户的笔迹或统计。清空笔迹后该页从列表消失，单页版本仍保留。
- 同一路径下的 GET /ink 和 PUT /ink 分别读取、替换当前账号当前页的笔迹（Schema 87 起采用 `format="google_ink_v1"`）。每个页面初始 version 为 0。提交 `format`、`version` 与 `strokes`，成功返回新的 version；清空 `strokes` 会一并删除该页已同步的识别笔记。版本冲突返回 409，禁止静默覆盖。文件换版后旧 URL 不可读。沿用个人数据读写权限和客户端标头。
- 每笔包含 `tool`（`pen` 或 `marker`）、`family`（`pressure_pen`、`highlighter`、`marker` 或 `dashed_line`）、24 位 RGB 整数 `color`、以页宽 1/800 为单位的 `size`（0.5 至 40）、`epsilon`、`opacity`（0 至 1），以及 base64 编码的 Google Ink `CodedStrokeInputBatch`（支持 gzip，解压上限 256 KiB）字段 `inputs`。坐标系为页宽 800 单位、页高 `800 * height / width`。每页最多 512 笔、64000 点，单笔最多 4096 点。`GET /ink?include_geometry=1` 额外返回解码后的 800 单位坐标系 `points` 与 `pressures` 供 Web 只读渲染。共享书库不共享个人笔迹。
- `GET /ink-notes`、`PUT /{page}/ink-note` 与 `DELETE /{page}/ink-note` 读写当前账号在本版的 PDF 识别文字与人工校正。`mode="auto"` 仅在 `sync_recognized_notes=true` 时允许写入，拒绝过期 `ink_version`（409 `ink_note_stale_version`），且不覆盖已有的 `manual_text`。`mode="manual"` 保存或清空 `manual_text`。
- `GET /api/v1/books/note-settings` 与 `PUT /api/v1/books/note-settings` 分别控制 `sync_recognized_notes`（识别文字同步）与 `allow_worker_note_processing`（外部 Worker 节点处理个人笔记，默认均为 `false`，彼此独立）。
- [跨书笔记搜索](#正文笔记与逐字稿搜索)中的手写结果含当前版本的 `sha256`、`page`、`ink_version` 和可空的 `bboxes`。
- Android 平板接受手写笔，手指负责浏览。手机和 Web 不接收手写笔输入。手机也可对已有笔迹进行识别和校正。客户端通过独立图层呈现，下载保留原 PDF。跨设备查看可重新打开页面。
- 平板笔栏可拖动和收起，工具从手柄向有空间的一侧展开。笔栏跨页保持原位及展开状态。点击当前笔或长按任意笔打开参数和试写区，试写支持连续多笔，点清空重置。笔栏底部可管理文具盒。内置圆珠笔、钢笔、签字笔、荧光笔、铅笔、毛笔、马克笔和虚线笔，可复制、命名、排序和控制显示。单笔、文具盒、阅读偏好分别恢复默认并支持撤销。恢复文具盒保留自建笔，重置偏好不清除缓存、进度和笔迹。每支笔在本机独立记录颜色、粗细和透明度，书写笔另有平滑度、压感开关及灵敏度。橡皮擦支持整笔和局部擦除。默认荧光笔横划后停顿 350 毫秒拉直，优先吸附附近文字行，找不到可靠行框时沿起笔高度。大幅偏离可继续自由画。设置可选择自动、停笔、自由模式，独立调整文字吸附开关、吸附距离和停顿时间。
- 书写笔可选原笔、自然、稳笔、笔锋。开启停笔规整后可识别直线、矩形、椭圆和箭头，保存为普通笔迹。手写笔设置中的悬停笔尖预览默认关闭，可以手动开启。悬停、按住侧键落笔擦除、倾斜和预测取决于系统提供的事件。预测结果只用于当前预览，取消的输入不写入笔迹。
- 矩形和自由套索只选择当前页的个人笔迹，触及选区的线段按整笔选中。成组移动、复制、删除分别占一次历史操作，保留压感和透明度。双指缩放与手指浏览仍可用。
- 平板阅读器的本书批注列表按页合并服务端摘要和本机草稿，提供页码、缩略图及跳转。放大书写框由手指定位，手写笔写入原页面的同一笔迹图层，共用撤销记录。
- 识别手写时由用户前往「设置 → 缓存与下载 → 手写识别语言包」主动下载中文或英语模型，下载任务归属应用生命周期，离开设置后继续执行。本机按行识别书写笔迹，不识别 PDF 正文和荧光笔。识别索引按账号、书、文件摘要和页隔离保存在 `noBackupFilesDir/pdf-notes`，清理 PDF 缓存、关闭缓存或移除语言包都不会删除已有笔记或人工校正；仅开启同步开关后才向服务端写入识别文字，且不覆盖人工校正。
- Android 书架「笔记」同时搜索本机识别文字和服务端笔记，按当前账号和所选书库限制范围，同一书籍、PDF 版本和页码的手写结果合并显示。笔迹保存成功后，开启空闲识别且已安装中文包的平板会按页安排识别，翻页、退出阅读器不取消已安排的任务。本机识别、校正或删除后刷新当前搜索，无需开启识别文字同步。旧笔迹可在本书「批注」中手动识别。
- 选区可转成文字供校对和复制，弹窗支持「收起并继续」（返回键与点外部等效）和「取消识别」，进度通过顶栏「目录与批注」角标反馈并在完成时轻提示查看。用户长按拖动手柄时，向接受拖放的应用提供选区透明 PNG 的临时只读 URI 或识别后的纯文本，不包含 PDF 底图。
- Android 使用 Jetpack Ink 实时书写与回显。正文的在写笔迹与已保存批注在同一页画布内绘制，翻页时笔迹跟随落笔页。历史采样参与保存，预测点仅用于预览。划掉擦除独立开启，默认关闭，在同一个窄带内横向来回划两趟，命中的短笔迹可一次撤销。
- Android 在应用私有目录按登录身份、书、文件版本和页码原子保存待同步笔迹，翻页和退出等待本地写入。后台合并提交，切页和进入后台时立即触发同步。上传失败保留草稿，重新打开相同版本时重试，冲突须显式选择是否放弃本地修改。清理 PDF 原件缓存不删除待同步笔迹。
- Android 平板的书籍详情默认显示目录，横屏使用独立滚动的左右栏。平板横竖屏切换保留目录、查询和列表位置。双载体可切换有声章节与阅读目录。手机按需打开底部目录。无内嵌目录时可查看缩略图和按页码跳转。阅读器缩放菜单提供整页、适宽、实际大小和自定义比例。
- Android 在当前会话的内存中复用最近打开的电子书目录。详情页和阅读器共享同一文件版本的目录，空目录也可复用，读取失败可以重试。重新选书会核对文件版本，打开阅读器仍要检查授权和版本。
- Android 在书库授权通过后按服务器登录身份、书和文件摘要隔离原件缓存。自动缓存可以改为仅 Wi-Fi 或不缓存，也可调整容量、清理当前账号的原件。完整下载并验证摘要后本地渲染和预取相邻页，超过容量或原件不可用时继续通过服务端页面接口阅读。缓存不能代替打开书籍时的授权和版本检查。页面图片和笔迹分开加载，笔迹就绪前禁写，预取不更新阅读进度。
- Android 平板 PDF 可单指竖向跨页滚动，松手后按住可停止。以视口中线所在页更新页码，滚动结束才更新阅读进度。笔迹按实际落笔页保存。
- Android 默认支持单指横滑或轻点左右边缘翻页。点中间切换沉浸阅读，隐藏顶栏和页码，保留可收起的平板笔栏。普通模式点页码跳页。可横向平移时滑动优先浏览当前页。手写笔和触屏双指操作不翻页。触摸板双指竖滑和鼠标滚轮按系统增量平移，平板连续模式可跨页。手机、便签分栏等单页模式先滚动当前页，到边缘再累计滚轮刻度翻页。鼠标主键可点击和拖动，悬停、次键和滚轮不落笔。
- Android 外接键盘按 Ctrl+F 时，书架聚焦当前书目或笔记的搜索框，EPUB、TXT 和 PDF 阅读页聚焦本书搜索。编辑器、弹窗与选区优先处理输入。书架与章节搜索等待输入法提交后更新结果，键盘搜索动作收回焦点并保留关键词。
- 便签和听书提问接受整句听写，超限时保留输入并提示修改。便签支持本地草稿，输入法展开时点保存即保存当前可见内容。
- 双指操作结束后，默认在整页或适宽目标的相对误差不超过 5% 时吸附。双击在适宽与整页间切换，适宽与整页基本重合时改用两倍放大。点边缘默认先沿页高逐屏移动，到边界后再点才换页。向前翻入上一页时衔接页底，其他翻页从新页顶部开始。双击和逐屏阅读可分别关闭。阅读手势设置可调整翻页方式、单侧边缘范围、最短滑动距离和缩放吸附范围（设为零关闭），可重置。

## 个人状态与同步

`GET /api/v1/books/{book_id}/chapter-progress` 要求 `personal:read` 和书库访问权。返回当前账号的 `reading` 与 `listening` 字典，键分别为电子书 spine 序号和音频章节序号。每章含 `completed`，阅读记录含 `block_index`、`char_offset`、章内比例 `fraction`，收听记录含章内毫秒数 `position_ms`。两种载体独立。已接受的断点和章内记录在同一事务写入，重复请求、冲突和手动标记整本完成都不会补写未访问章节。到达章尾后保留完成记录，重听或回读更新位置。清除进度同时清除对应载体的逐章记录。

升级仅迁移可确认的断点。`incomplete` 列出记录不完整的载体（`reading` 或 `listening`），这些载体对缺失章节显示「无记录」，新记录按实际位置区分打开、进行中和已完成。读取失败时保留目录和可用断点。音频文件重排按内容摘要、相对名和文件内起止点匹配，电子书按解析缓存和章节匹配。客户端打开目录或回到前台时重新获取。Android 离线时每章暂存一个最新位置，恢复同步时按访问顺序补传，最后访问的章节作为续读或续听位置。旧章节补传不发起接续。服务端版本已变化时沿用既有冲突处理。

书目列表和详情返回同一份账号级状态。没有已存档的载体时，对应摘要为 `null`。`progress_status` 为 `unread`、`in_progress` 或 `finished`，`resume_kind` 为最近进行中的 `reading`、`listening` 或 `null`。阅读摘要 `reading_progress` 包含 `spine_index`、`chapter_title`、`overall_ratio`、`completed`、`updated_at`。有声摘要 `listening_progress` 包含 `chapter_index`、`chapter_title`、`chapter_position_ms`、`book_position_ms`、`total_duration_ms`、`overall_ratio`、`playback_rate`、`completed`、`updated_at`。

Web 在另一个载体有较新且明显不同的位置时提供对齐操作。详情打开后，收听操作在用户点击时才展示选择。按章节标题或序号匹配，匹配不到的情况下按全书比例估算。用户选择跳转时写入目标载体的新进度。

Web 与 Android 在同章内支持跨段选字。Android 在当前页或滚动视口内长按后拖动选区手柄。跨段批注分别保存起止块编号及块内 Unicode 码点偏移，结束位置不包含在选区内。首行缩进只影响显示，不插入空格。

阅读器按服务器和账号在本机保存字体、字号、行距、段距、首行缩进、版心宽度（Android 为页边距）和纸张明暗。Android 的 EPUB 和 TXT 还可自选纸色，按浅色和深色分别记忆，恢复默认排版时保留纸色。平板伴读条点章节进入完整播放器，收起不暂停。翻页方式仍随单书进度同步。

批注颜色支持 `amber`、`terracotta`、`sage`、`stone` 和六位十六进制色 `#rrggbb`。服务端将十六进制颜色保存为小写，拒绝其他写法。客户端编辑既有批注时默认保留其颜色。Android 选中文字后在选区旁显示复制、四色高亮和写批注操作。

读取和写入取当前认证账号。阅读与听书进度分别使用 `reading-progress` 与 `listening-progress` 子路径。写入携带 `session_id`、`device_id`、`base_version`、`sequence`、`intent` 及对应位置；阅读已完成后再开新会话重读时可使用 `intent="restart"` 重置完成标记。阅读位置使用章节、块和字符偏移（支持零块空章节），有声书位置使用章节和章内毫秒数，服务端计算书内毫秒数，并记录倍速。新会话匹配基准版本才接管，当前会话按递增序号保存，过期会话写入返回 409 并附当前状态。同步原则见[播客进度契约](podcast-progress.md)。书签与批注支持创建和删除（`DELETE /bookmarks/{id}`、`DELETE /annotations/{id}`），按账号持久化，均不进入[便携侧车](wildstring-sidecar.md)。

## 系列聚合与扫描疑点

`GET /api/v1/books/series` 接受与书目列表相同的过滤与分页参数。匹配范围内所有非空系列均返回摘要，包括只有一册的系列。系列按最近阅读或收听时间降序（无进度排在最后），再按系列名的大小写折叠值升序。摘要包含 `book_count`、载体、作者、演播者、进度、`latest_progress_at`、前三册的 `sample_titles`、`has_cover` 和 `cover_book_id`。样本与封面选择按全集在前、卷号升序、标题和 ID 排列。无封面时 `has_cover=false`、`cover_book_id=null`。

`GET /api/v1/books` 默认平铺。传入 `group_by_series=true` 且未指定 `series_name` 时，在分页前将同名（忽略大小写）且匹配至少两册的系列合并为 `entry_kind="series"` 摘要，其余条目为 `{"entry_kind":"book","book":{...}}`。此时 `total` 和 `has_more` 基于合并结果。若本页折叠的系列中有进行中的书，响应顶层的 `resume_book` 返回其中最近的书目摘要，按尚未完成的阅读或收听时间比较。Web 将其与可见单本一同选出续读或续听入口，无需再查平铺列表。指定 `series_name` 时返回平铺成员，按无卷号、卷号升序、`sort_title`、ID 排列。

本地扫描可穿透单目录外壳。自动分卷识别要求同一来源、同一父目录及清理后同名的至少两个不同卷号。匹配系列名的全集 TXT 可以作为无卷号成员。扫描响应新增 `affected_book_ids`（本次受影响书目 ID 去重排序）和 `ai_candidate_count`（以这些书为种子筛查，最多 30 条）。本次无变化时计数为 0。疑点来自标题噪音、署名缺失、未归入已有系列的候选、待确认文件和同目录互补载体。筛查全程在本地执行，不调用模型。

Web 有声书播放器默认开启「系列连播」（偏好键 `wildstring:book-series-autoplay`）。末章自然播完时，仅当存在同书库、含音频载体、`series_index` 严格大于当前且唯一最小、演播者集合归一化完全一致的系列成员时才自动切换到下一册继续播放；其余情况静默停在末章结尾。

### 书库系列规则（Schema 70）

`/api/v1/book-libraries/{library_id}/rules` 要求 `manager` 与该库可见性。GET 返回 `{rules, version, updated_at}`。PUT 接收整份 `rules`、`version` 和可选的 `apply_to_existing`（默认 false），返回更新后的规则、版本、时间戳，以及本次实际更新的书目数 `applied_count` 和保护跳过计数 `skipped.{locked_protected,sidecar_protected}`。仅保存规则时这三项计数均为 0。版本过期返回 409 `library_version_conflict`。

`rules.series_aliases` 最多 256 项，每个名称 1–200 字符，服务端规范化键并拒绝重复键，展开别名链并保留终点名称的展示大小写，环返回 422 `book_rule_alias_cycle`。`rules.noise_words` 最多 64 个字面词，每词 1–60 字符。目录编号与兄弟匹配先于清洗，清洗仅影响系列名称。人工覆写、任一系列字段的锁和 sidecar 来源保护整对系列字段。

POST `rules/preview` 接收 `{rules, apply_to_existing}`。响应含 `scope=series_only`、`excludes`、规范化的 `rules`、`valid`、`changes[{book_id,title,before,after}]`、`skipped.{locked_protected,sidecar_protected}` 与 `preview_digest`。`after.series_origin` 给出应用后的来源（`rule` 或 `scan`），撤销规则时与系列字段一起写回。预览只读取数据库，排除标题、sidecar 内容、未扫描文件和目录外壳歧义。批量应用须提交相同模式的摘要。书库版本、候选书快照或最近成功扫描发生变化时应重新预览。摘要失配返回 409 `book_rule_preview_stale`。规则和现有书目在同一事务内更新。

## 阅读位置与同步反馈

阅读器以不晚于最后可读位置、排除目录分组及已知空块的顺序翻页和计数。序言、封面有可读内容时占一个位置。目录、书签、搜索、批注和历史仍使用原始 spine 索引。目录、笔记与全文搜索只有在成功后才展示对应空态。同步失败提示重试，权限不足提示切换账号或联系所有者，删除失败保留原条目。

## 有声书跟读

Web 播放条的封面或章节名展开双栏播放器，书名返回书籍详情。收起播放器保留同一条音频会话。目录按现有章节顺序和访问记录展示。没有电子书时可以生成并跟读逐字稿，点击带时间的发言定位到本章内，手动浏览后可回到当前句。

已配对时另有「原文」。优先匹配服务端返回的对齐章节，也可手动选章，跨章演播时可切到下一段原文。补齐或换版后，检查配对原文或重新匹配即可复用现有稿件，无需重新转写。后端采用两阶段确定性对齐：先做全局唯一 8 字短语与严格递增序列（LIS）快匹配，不足时在 3-gram IDF 加权候选窗口内做局部 5-gram / 3-gram 容错精对齐（容忍一定程度的中文同音错字及一轨跨多章／多轨合一章）；证据不足时诚实返回 `insufficient` 而不瞎猜。Web 与 Android 共用服务端返回的 `paragraph_anchors` 为已对齐段落提供时间锚点与点击跳听，未匹配段落保留原文，不对缺失段落推算时间，不覆盖电子书或改写阅读断点。

Android 手机上从播放器顶部点击或左右滑动切换封面、逐字稿和「问 AI」。「章节」打开独立的底部目录，宽屏在播放器右侧切换。听书逐字稿只显示起始时间和有意义的角色名，匿名编号不占一行。逐字稿使用本章任务，允许具有编辑权限的用户在已授权的本地或 Google Drive 书库发起生成。当前句高亮、点击跳转和恢复跟读沿用播客组件。整本进度按可见音轨时长累加，落在章节边界时定位到下一可见章节。音轨时长不全或正在播放隐藏章节时只提供本章进度。整本切换只改变定位方式，存储和跨设备接续仍按章记录。

Web 和 Android 的阅读与听书「问 AI」仅在有可用模型连接时展示。听书支持回顾近期情节或提出一个具体问题，点击发送时按当前章内位置确定截止点。引用默认折叠，点开可回听并返回原位置，保留播放或暂停状态。回退至截止点之前、切换章节或离开问答页后清除旧结果。位置限制不等于实际听过，跳过的前文也可能入选。

- `POST /api/v1/books/{book_id}/audiobook/recap` 需要书库成员资格和已启用的模型连接。提交 `chapter_index`、`position_ms`、`connection_id`，可附 `question`（最多 500 字，留空回顾）和 `locale`（`zh` 或 `en`）。只用音频签名仍一致的成功稿件，优先校订层。从当前位置向前最多五分钟，必要时延伸至上一可见章末尾，保留窗口内已结束的句子。最多 60 段、共 3200 字，每段最多 240 字。模型只接收问题和标有章节的编号片段，不带书名、电子书、历史、工具或联网搜索。返回 `summary` 和去重后的引用 `passages`（`chapter_index`、`start_ms`、`text`）。无片段时不调用模型。没有可核对的编号时只展示片段，摘要为空。
- `GET /api/v1/books/{book_id}/audiobook/transcripts/{chapter_index}` 读取从零开始的章节。需要书库成员资格。返回任务状态（含 `version`）、授权节点是否已配置和可用稿件。时间码以章首为零，单位为秒。
- `GET /api/v1/books/{book_id}/audiobook/transcripts/{chapter_index}/reference?reference_book_id=...&reference_spine=...` 为已完成转写的有声章节定位配对（或手动指定参考书的）电子书章节锚点，返回 `status`、`reference_book_id`、`reference_book_title`、`reference_revision`、`chapters`、命中段落锚点 `anchors`、`aligned_spine` 与单章段落时间锚点 `paragraph_anchors`（`{block_index, segment_index, start_ms, end_ms}`，供 Web 与 Android 共用，不插值缺失段落）；PDF 参考书返回 `status="unsupported"`，无匹配或证据不足时保留带时间逐字稿并允许手选章节。
- `POST /api/v1/books/{book_id}/audiobook/transcribe` 需要 `editor` 或 `manager`，`chapters` 一次接受 1 至 500 个章节索引。整批检查可见性和隐藏状态，任一无效则不入队。重复索引只计一次。默认跳过已有稿件，`force=true` 可重新转写。进行中的任务始终跳过。新稿成功前仍可读上次成功稿，失败或取消不清除旧稿。提交成功后，旧版本校对不能套用到新稿。支持 `content_mode`，默认为 `audiobook`。返回 `queued` 与 `skipped`。可从[通用任务接口](compute.md)取消当前任务。
- 本地与 Drive 书库共用[章节任务及节点授权](compute.md#有声书章节)。在同库手动配对或拆分时，录音、转写任务、稿件和已应用的校对一起迁移。按原任务撤销时核验新书目和稿件版本。章节重建或移除载体会随对应章节记录删除任务和稿件。书架权限独立于音乐库。详情见[有声书逐字稿校对](agent-platform.md#有声书逐字稿校对)。
