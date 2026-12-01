# 曲库管理接口

首批管理页在 schema 11 引入；当前 schema 以 `backend/src/wildstring/database.py` 为准。`/api/v1/manage` 要求 `library:inspect`，写操作另按各接口校验权限，写请求和模型测试还要求 `X-Wildstring-Client: web|android|ios|macos`。共用当前 Python 服务，不增加独立任务服务。

## 概览与设置

- `GET /overview`：曲目总数、不可用数、音频大小、可用专辑/艺人数、导入源/托管库/运行目录及所在文件系统剩余空间、最近扫描、活动任务、曲库名称与应用/数据库版本。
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

- `GET /tracks/{id}/metadata`：返回 `{track_id, version, observed, overrides, effective}`。
- `PUT /tracks/{id}/metadata`：提交 `{version, overrides}`；`overrides` 为完整的人工覆盖集合，移除键即恢复该字段的文件观测值。
- 可编辑字段为 `title`、`artists`、`album`、`album_artists`、`track_number`、`disc_number`。艺人使用真实字符串数组，网页每行一位，不切分 AC/DC 等名称。空艺人数组、空专辑/编号允许明确清除；编号为 1–99999 整数或 null，标题不能为空。
- 版本冲突返回 409，未知/跨库 ID 返回 404，未知字段或错误类型返回 422。编辑版本在人工保存或文件观测值变化时递增，未变化的全量重扫不制造冲突。

文件观测值与人工覆盖分别保存；事务中更新 `tracks` 的生效字段、搜索文本和专辑 ID，因此歌曲、艺人、专辑、收藏与普通/规则歌单查询共用生效值。重扫更新观测值再应用覆盖，保留曲目 ID、收藏/歌单引用和收听记录。变更艺人/专辑名称可能改变其派生聚合 ID，不改变歌曲 ID。

首批预览和保存只更新数据库；编辑当前歌曲仅刷新播放器显示，不重新设置音频源。导入源原件始终只读；托管副本已支持显式单曲重组织，音频内嵌标签写回仍未实现。已增加独立保存的歌词编辑与网页逐行打点，见 [歌词编辑接口](lyrics-editing.md)。批量数据库编辑、专辑封面上传与来源候选已实现，见下节及 [元数据来源](metadata-providers.md)。

## 批量、封面与文件重组织

以下路径均位于 `/api/v1/manage`，写入需 `metadata:write` 与客户端标识：

- `PUT /metadata/folders`、`PUT /metadata/albums`：按文件夹或专辑批量更新元数据。每首曲目只合并请求显式提交的字段，其余手工覆盖及字段来源继续保留。字段与版本由输入模型校验。
- `POST /albums/{album_id}/cover`：上传专辑封面，自动刷新 `.wildstring/` 便携封面，支持可选 `save_sidecar` 额外向专辑根目录写入传统 `cover.jpg`；`DELETE` 同路径移除覆盖封面。它不等于向音频内嵌标签写图。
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
