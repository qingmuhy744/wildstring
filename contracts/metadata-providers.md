# 联网资料、指纹识别与 Last.fm（0.2.2–0.2.3）

所有写操作需要登录与 `X-Wildstring-Client`。管理 API 仅管理员；个人 Last.fm API 使用当前登录账号，不接受其他用户 ID。默认关闭联网。

迁移时保留已查询的曲目标记。启用自动查询后，只有尚未标记的可用曲目会进入队列。Last.fm 的 JSON 错误码 33 在 HTTP 403 和 200 响应中均映射为 `lastfm_error_33`，供联网诊断和[推荐结果](recommendations.md)使用。普通 HTTP 403 保留通用错误。

| 方法与路径（相对 `/api/v1`） | 用途 |
| --- | --- |
| GET /manage/providers | 读取公开设置、版本、代理、Last.fm／AcoustID 是否配置及指纹工具是否可用；不返回密钥或代理 URL |
| PUT /manage/providers | 乐观版本检查保存设置；enabled、auto_new、musicbrainz、lastfm、apple_music、listenbrainz、caa、acoustid、priority、public_url、proxy_mode；可选 api_key/api_secret/acoustid_api_key/proxy_url 更新私密配置 |
| POST /manage/providers/query | `{track_ids: [...]}`，每次 1–100 首；持久排队，活跃任务不重复创建 |
| POST /manage/providers/refresh | `{scope: track/album/library/tracks, id?, track_ids?, mode: missing/all, force: boolean}`。默认 missing、不强制联网。track 和 album 必须带 id，tracks 只带 track_ids，library 不带两者。返回 batch_id、queued、already_active、total |
| GET /manage/providers/refresh/{batch_id} | 读取所选库内的批次进度与逐曲结果。queued 和 running 均为 0 时停止检查 |
| GET /manage/providers/tasks | 按曲目合并当前库的查询记录，支持 `view=queue/history/active/attention`、`batch_id` 与分页。批次仅筛选任务，`job_count` 保留该曲全部查询数，`suggestion_count` 为有效待核对建议数 |
| GET /manage/providers/jobs | 当前曲库等待／运行数量与最近 20 个逐曲任务，用于后台进度和打开建议 |
| GET /manage/providers/tracks/{id} | 最近任务、有效候选字段、来源、版本和封面候选。`display` 供卡片展示标题、艺人和专辑，只有 `fields` 可填入 |
| POST /manage/providers/suggestions/{id}/apply | `{version, fields: [...]}`，选择要替换的字段；元数据变化返回 409，已应用返回 404 |
| POST /manage/providers/suggestions/{id}/cover | `{version}`，明确确认此候选封面，下载/解码/版本检查通过后保存 |
| GET /lastfm | 当前用户连接、同步开关、授权状态、队列计数；不返回 session key |
| POST /lastfm/authorize | 返回 Last.fm 官方授权 URL；管理员须配置公开回调地址和应用凭据 |
| GET /lastfm/callback | 公共授权回调；一次性随机 state 绑定用户，校验有效期与账号启用状态 |
| PUT /lastfm | `{version, scrobble, now_playing}`，当前用户同步偏好，默认关闭 |
| DELETE /lastfm | 断开当前账号、删除本地会话凭据、取消待发；不会撤销 Last.fm 上已有记录 |

所有者通过 `apple_music` 和 `listenbrainz` 分别允许两个推荐来源。首次配置时两项跟随联网总开关，旧配置未记录单项开关时也沿用总开关。PUT 省略单项时保留其原值。关闭总开关会阻止所有推荐来源的外发请求。两项不参与自动补资料或曲目标签优先级。用户在[推荐偏好](recommendations.md)里另行选择，选中本库榜单不会打开库外建议。

### 指定歌曲补全资料与封面

对所选音乐库有编辑权限的用户可提交 `{"scope":"tracks","track_ids":["a","b"]}`。传入 1–500 个非空 ID，每个最多 128 字节，按首次出现去重。格式或数量错误返回 422 `invalid_refresh_scope`。库内必须全部命中可用且未移入回收站的曲目。未命中或混入其他库曲目返回 404 `track_not_found`，不创建部分批次。未开启联网资料或当前没有可用资料来源时返回 409 `providers_disabled`。

已排队或运行的曲目复用当前任务并纳入本批次。Web [上传完成后](multiple-libraries.md#添加音乐)按返回的 `batch_id` 打开[批量核对](agent-platform.md#专辑批量核对)。等待建议时显示任务进度，首批建议生成后加载供用户核对。提交批次不直接改写资料或封面。

### 有效建议与拒绝记忆

入库、统计、核对、采用与清理共用有效差异规则。忽略空值、日期精度降低及无变化字段。普通文本去首尾空白、执行 NFKC 和大小写折叠后比较。数组去除空项和重复项并保留顺序。外部标识保留大小写。只有原值为空时才默认勾选补缺，已有值与人工值冲突时由用户决定。没有文字差异且没有有效封面的记录不计入待核对。Web 任务页空闲时停止轮询。

同曲目、同 `input_fingerprint` 下，`content_hash` 用来源、规范化字段与封面地址计算 SHA-256，不含任务 ID、建议 ID 或时间。`force=false` 不再写入已忽略的相同内容。新内容、查询依据变化或 `force=true` 主动重查可再次产生候选。已结束任务可清理，保留已忽略候选以供后续匹配。旧拒绝记录首次匹配时回填指纹。

### 封面预览

`GET /manage/providers/suggestions/{id}/cover-preview` 每次校验歌曲访问与编辑权，返回 JPEG 缩略图。`?size=original` 返回经规范化的保存版大图。两者的 `X-Cover-SHA256` 均指向保存版图片；响应为 `private, no-store`。服务端按封面 URL 哈希短时复用下载结果，同一批的重复 URL 通过 `match.cover_providers` 汇总来源。忽略后，即使这些来源的返回顺序变化，也不再推送同一张纯封面建议。客户端按图片摘要合并不同 URL 的相同图片。

上游 404 或 410、原图或保存版与本地当前封面字节相同时，标记封面无效并返回 410。其他文字建议保留。临时故障可重试。预览不修改已有资料和封面，不创建草案，也不写入音频文件。采用时校验预览摘要，见[批量核对接口](agent-platform.md#专辑批量核对)。

代理模式 `environment` 默认、`custom` 或 `direct`。手动地址支持 `http://[user:password@]host:port`；留空字段不变，改为直连可停止使用。环境支持大小写 HTTP_PROXY / HTTPS_PROXY、ALL_PROXY 回退及 NO_PROXY。仅 HTTP 代理端点；HTTPS 目标通过 CONNECT。代理错误只回传固定错误码。

0.2.3：`priority` 必须是包含 `musicbrainz`、`lastfm` 各一次的数组，默认顺序为 MusicBrainz 在前。AcoustID 是录音识别步骤，启用它必须同时启用 MusicBrainz、配置应用 Key 且 fpcalc 可用。公开设置新增 `acoustid_configured`、`fingerprint_available`，均为只读状态。

候选新增 `match` 对象；指纹匹配时含 `method=acoustid`、`score`、`acoustid_id`，普通文字查询为空对象。候选按当前来源优先级和指纹相似度显示，同一录音的不同发行版分开保留。强制刷新绕过联网响应缓存；missing 模式不推荐已有字段或人工留空字段，仍不自动应用。详细边界见 [元数据刷新](https://github.com/qingmuhy744/wildstring/blob/2c769ec31604dca3242b8e7424916047cd5bd9d0/docs/archive/metadata-refresh-0.2.3.md)。

`POST /listening` 新增可选 `started_at`（Unix 秒）和 `state`（playing/paused/ended）；旧客户端省略 state 时仍累计本地记录，不推送正在播放。服务端核对开始时间、会话归属和实际累计，Last.fm 还要求曲长大于 30 秒且实际收听达到半曲/240 秒较短值。现有心跳间隔 5 秒。新客户端对 0.2.1 后端的收听请求会因额外字段返回 422，请同步升级服务端到 0.2.2；基础播放接口未改变。离线重启跨设备恢复不在本版范围。

元数据响应新增 composers/lyricists/arrangers/vocalists 等数组，external_ids 的 recording/release_track/release/release_group 是不同标识；artists/album_artists/works 标识为数组。`GET /artists`、`/artists/{id}/tracks` 和 `/artists/{id}/albums` 可传 role=artist/album_artist/vocalist/lyricist/composer/arranger，按歌曲去重统计。
