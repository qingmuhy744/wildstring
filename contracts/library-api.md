# 曲库 API v1

下表中的浏览与扫描查询接口只读，管理员和普通用户登录后均可使用。未登录返回 401。专辑编辑历史使用单独的管理权限。部署默认仅绑定宿主机回环地址。认证与串流接口见 [播放与登录](playback-auth-api.md)；管理操作另见 [曲库管理](library-management.md)。

| 方法 | 路径 | 行为 |
| --- | --- | --- |
| GET | `/api/v1/tracks?q=&limit=50&offset=0` | 分页查询当前曲库中 available 的文件；limit 为 1–200，offset 不小于 0 |
| GET | `/api/v1/albums/{album_id}/tracks` | 按专辑分页，支持 `fold_editions=1`，返回各碟统计和偏移 |
| GET | `/api/v1/tracks/{id}` | 按内部曲目 ID 查询，含 available、missing、unreadable 状态；不存在返回 404 |
| GET | `/api/v1/albums?q=&limit=50&offset=0` | 分页查询专辑；limit 为 1–100 |
| GET | `/api/v1/albums/{album_id}` | 单张专辑详情，与专辑曲目列表共用可选参数 `include_unavailable`（默认 `false`）。默认仅聚合可用曲目，全不可用时返回 404。传 `true` 时纳入 `missing` 和 `unreadable`，全不可用仍返回聚合资料和独立简介。无可见成员仍返回 404 |
| GET | `/api/v1/artists?q=&exact=false&role=&limit=50&offset=0` | 分页查询贡献者；limit 为 1–100，role 可限制贡献角色 |
| GET | `/api/v1/browse-index?kind=tracks&q=` | 查询整个筛选结果的名称分组数量和首项偏移；kind 为 tracks、albums 或 artists |
| GET | `/api/v1/scans?limit=20` | 最近扫描记录，limit 为 1–100 |
| GET | `/api/v1/scans/{id}` | 指定扫描结果，不存在返回 404 |

分页结果包含 `items`、`total`、`limit`、`offset`。歌曲和专辑的 q 对标题、艺人、专辑与专辑艺人的归一化文本做字面子串匹配；艺人列表的 q 只匹配贡献者名称。支持中文、Unicode NFKC 与大小写折叠；`%`、`_` 不作为通配符。当前没有拼音搜索、简繁互转、模糊搜索或语义检索。

曲目浏览、播放与推荐结果中的 `label` 和 `catalog_number` 没有值时返回空字符串。编辑资料时仍可用 `null` 明确清空。Android 读取历史响应和本机缓存时同时接受省略字段和显式空值。

## 版本与分轨折叠

曲目包含版本说明 `version`、子曲号 `part_number` 和母轨 ID `split_source_id`，缺省均为 null。`split_children` 按生成顺序列出子轨 ID，缺省为 `[]`。详见[分轨与撤销](library-management.md#分析与分轨)。

`GET /api/v1/albums/{album_id}/tracks?fold_editions=1` 与 `GET /api/v1/tracks?album_id=…&fold_editions=1` 在筛选后、分页前折叠。未指定专辑或未启用折叠时，仍返回全部匹配的物理曲目。专辑播放队列可按折叠后的 `total` 逐页获取。每个 `discs[]` 的 `track_count`、`duration_ms` 和从零开始的 `offset` 均以展示行计算。

- 母轨列出的所有子轨都在同库、当前结果内可用且指回母轨时，隐藏母轨。第一首子轨附带 `split_group: {mother_track,child_ids}`。缺少子轨时保留母轨。
- 同库、同碟、同正曲号、同子曲号且标题相同的版本只显示一行。缺省碟号按 1，缺省子曲号按 0。优先使用版本说明带「纯享」或「剪辑」的曲目，其他版本放入 `alternates`。候选项与母轨均含可直接点播的 `id`、`title`、`duration_ms` 和 `version`。

## 专辑资料

专辑列表、艺人专辑列表与详情按同一范围的成员曲目聚合。每页一次批量读取成员。`release_date` 取最小非空日期，缺失为 null。`label` 忽略空值，非空厂牌规范化后一致才返回，否则为 `""`。`genres`、`tags` 为字符串数组，缺失为 `[]`。按 NFKC、大小写折叠及空白归一化去重，按归一化键稳定排序，展示保留代表值。

仅详情带独立的 `description` 和 `metadata_version`，无记录时分别为 `""`、`0`。清空后版本仍递增。列表不带简介。曲目说明及版本与此无关。编辑见[曲库管理](library-management.md)。

### 专辑编辑历史

管理端在可访问且有可用曲目的专辑上查询历史，需要 `library:inspect`。以下路径均相对 `/api/v1/manage/albums/{album_id}/history`。恢复还需要 `metadata:write` 和 `X-Wildstring-Client` 请求头。历史条数与保存期限见[清理规则](history-retention.md#保留规则)。

- `GET` 可用 `kind=album_metadata|cover` 筛选，默认合并两类。按时间倒序返回分页摘要，`limit` 默认为 20，范围为 1–100，`offset` 从 0 开始。摘要含操作者、时间、来源、关联 ID 及简介预览或封面变更曲数。
- `GET /{entry_id}` 补充 `before_snapshot`、`after_snapshot`。简介快照为 `{description}`，封面快照为 `{tracks:[{track_id,filename}]}`。只记录自定义封面发生变化的曲目，`filename` 为内容的 SHA-256，null 表示使用本地默认封面。整张专辑改名迁移时，历史按[简介迁移规则](library-management.md)随专辑转移，未曾填写简介的专辑也可迁移封面历史。
- `GET /{entry_id}/cover?target=before|after&track_id=…` 返回对应的 JPEG 缩略图。省略曲目 ID 时返回该侧第一张自定义封面，无匹配图返回 404。
- `POST /{entry_id}/restore` 请求体包含 `target`（`before` 或 `after`，默认 `before`）以及当前版本。简介传 `version`，取自 `GET /api/v1/manage/metadata/albums?album_id=…` 的 `album_metadata_version`。封面传同一响应的 `cover_version`，它由可用成员、各曲目的资料版本和封面哈希生成。版本冲突、快照中的曲目已离开专辑或封面文件缺失、校验失败时返回 409，整次操作回滚。
- 恢复仅覆盖对应简介或快照列出的曲目封面，刷新便携侧车，返回 `{restored:true,object_kind,album_id}`。封面恢复还返回 `updated` 和与[专辑封面写入](library-management.md#批量封面与文件重组织)相同的 `covers` 映射。实际变更写入新历史，`source=restore` 且 `source_ref` 指向被恢复的记录，可再次恢复该次操作前的内容。原有音频和传统目录封面文件不随历史恢复而改写。

## 名称排序与字母定位

歌曲、专辑、艺人以及某艺人的歌曲／专辑，在按名称浏览时共用服务端排序：数字组在前，随后 A–Z，最后 `#`。中文由 [Go 排序实现](../backend-go/browse_keys.go) 使用 go-pinyin 和常用多音词规则生成无声调拼音；全角字符、大小写和拉丁字母音调统一后参与排序。多音字依赖词典的固定选择，保证分页和索引一致，不承诺所有人名和作品名的读音都正确。标点开头、无法转为上述首字母的文字归入 `#`。组内按拼音／归一化名称排序，最后以内部 ID 打破同名，展示标签保持原样。

以下集合保持原有次序：专辑内歌曲按碟号、曲号排列（含艺人页面附加 album_id 的歌曲）；手工歌单按用户排列；播放次数、收听时长、最近听过按对应指标倒序。客户端仅在按名称浏览时显示字母栏。

`GET /api/v1/artists` 接受最长 1024 字符的 `q`。默认按名称子串分页。传 `exact=true` 时在分页前按规范化名称精确匹配，空白或缺省 `q` 返回空页。两种模式均遵守 `role`、可用状态与 `X-Wildstring-Library` 的库范围。

`/tracks`、`/albums/{id}/tracks`、`/artists/{id}/tracks` 均接受 `sort=title|track_number|play_count|listened_ms|last_played_at`，默认 `title`。专辑默认排序和 `track_number` 排序依次比较碟号、曲号（缺省排在最后）、子曲号、标题排序键和 ID；选择统计排序时优先按当前登录用户的对应指标倒序，再按专辑曲序处理相同指标。普通用户与管理员的统计独立，非法 sort 返回 422。统计排序仍支持相同的 limit／offset 分页，不使用字母索引。

已登录的 `GET /api/v1/auth/status` 返回 `capabilities: ["rich_metadata_filters"]`，用于识别以下富元数据筛选能力。

曲目列表（含某位艺人的曲目）与 `kind=tracks` 的字母索引支持 `tag`、`genre`（各最多 128 字符）及 `label`（最多 256 字符）。多个条件与所选曲库、可用性、人物及角色约束取交集，按规范化后的值精确匹配，空白值不筛选。按筛选结果继续分页、字母定位或构建播放队列时沿用同一组查询参数。曲目响应包含 `label`（厂牌）和 `catalog_number`（目录编号），缺失时为空字符串。

关键词搜索包含标签。Schema 74 升级仅为已有标签的曲目重建搜索文本，沿用元数据编辑时的词序与规范化规则。

`GET /api/v1/browse-index` 返回当前**完整筛选结果**的索引，不受已加载分页影响。例如：

```json
{
  "kind": "tracks",
  "total": 133,
  "groups": [
    {"key": "0–9", "offset": null, "count": 0},
    {"key": "A", "offset": 0, "count": 12},
    {"key": "B", "offset": null, "count": 0}
  ]
}
```

示例省略了后续组；实际始终返回 28 组，依次为 `0–9`（en dash，U+2013）、`A` 至 `Z`、`#`。`offset` 是零起始偏移，空组为 `null`，`count` 为该组数量。客户端可用对应曲库分页接口及 `offset` 直接跳到未加载的分组。

筛选参数与被定位的曲库接口保持一致：

| 定位的列表 | 索引请求 |
| --- | --- |
| 全部歌曲 | `/api/v1/browse-index?kind=tracks&q=关键词` |
| 全部专辑 | `/api/v1/browse-index?kind=albums&q=关键词` |
| 艺人列表 | `/api/v1/browse-index?kind=artists&role=artist&q=关键词` |
| 某艺人的歌曲 | `/api/v1/browse-index?kind=tracks&artist_id=内部ID&role=artist&q=关键词` |
| 某艺人的专辑 | `/api/v1/browse-index?kind=albums&artist_id=内部ID&role=artist&q=关键词` |

`role` 可选 `artist`、`album_artist`、`vocalist`、`lyricist`、`composer`、`arranger`，不传即原列表接口的全部贡献角色；如果列表选了角色，索引也必须带相同角色。`q` 最长 256 字符。艺人不存在返回 404；不合法 kind／role 返回 422。专辑内曲目和歌单没有名称索引：传入任何 `album_id`，或者对 `kind=artists` 传入 `artist_id`，返回 400 `browse_index_not_supported`。

曲目返回原始展示标签、标题来源、相对路径、时长、格式、采样率、声道、封面存在标记、可空的封面资源标识 `cover_id` 与文件大小，不返回宿主机根目录、锁文件或内部搜索文本。封面与歌词接口见 [本地资源](local-library-assets.md)。

扫描记录含 ID、状态、开始/结束时间、计数与最多 100 个错误明细；`counts.errors` 保留完整错误数量。错误码为 `metadata_invalid`、`file_unreadable`、`file_changed`、`directory_unreadable` 或 `root_unavailable`。

扫描状态为 `running`、`completed`、`completed_with_errors`、`failed` 或 `interrupted`。扫描由 `make scan` / `make docker-scan` 运行，不在 HTTP 进程的临时 BackgroundTasks 中执行。

内部 ID 在同一根目录、相对路径不变的重扫、标签更新及缺失后恢复中保留。外部重命名/移动当前按旧文件缺失、新文件导入处理；未实现 Navidrome 的 PID 移动识别。
