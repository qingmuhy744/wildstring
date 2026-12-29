# 推荐、排行与库外收藏建议

所有端点在 `/api/v1`，要求当前用户登录；写请求继续要求 `X-Wildstring-Client`。响应 `private, no-store`，设置、反馈、批次缓存按用户和曲库隔离。模型与助手使用 `/agent/connections` 的相同连接权限、版本校验和原子每日总调用额度；不会默选第一个付费连接。token 用量仅展示本人，连接使用总量仅返回汇总。

## 推荐首页

`GET /recommendations/home` 汇总当前账号在「内容显示」中勾选且仍有权访问的内容。忽略临时列表筛选，不生成每日歌单、不请求第三方、不改变播放状态。各个继续项缺失时返回 `null`，各列表为空时返回 `[]`。

- `resume_track` 是已同步播放队列中的当前可播放歌曲，`position_ms` 返回已听位置。歌曲已听完、不可见或没有有效位置时位置为零，客户端不自动接管其他设备。
- `resume_episode` 是最近听过且尚未完成的可见单集。`episodes` 按发布时间倒序返回本人关注节目中尚未开始的单集，使用与播放清单相同的单集摘要。
- `resume_book` 根据本人尚未完成的阅读与听书进度选择最近一本，`resume_kind` 指向对应载体。`books` 使用书架摘要，按首次入库时间倒序。没有入库时间的旧书仍可续读、续听和从书架打开，升级不补造日期。
- `albums` 返回按最新曲目入库时间排序的可用专辑摘要。三个列表各最多六项。每日音乐、收听排行、库外推荐与偏好仍按各自接口加载。

## 偏好与一次性生成

`GET/PUT /recommendations/preferences`：PUT 使用当前 `version` 乐观锁，只覆盖提交的字段；保存不调用外部来源或模型。

GET 和 PUT 响应都包含只读的 `source_capabilities`。其中 `sources` 和 `external_sources` 分别是服务器当前允许的本库和库外来源 ID 数组。空数组表示该用途没有可用来源。客户端不把能力字段写回偏好。

Web 与 Android 允许取消已保存但已停用的来源，禁止新选不可用项。服务器允许保留已知的停用值，生成时按最新配置检查联网许可。非法 ID 或把 ListenBrainz 选到库外仍返回 422。改来源时保留用户选择的模型或本地规则。

| 字段 | 默认 / 约束 |
| --- | --- |
| `connection_id` | `local`；或本人/管理员明确共享的实例连接 ID |
| `count` | 20，1–50 |
| `sources` | `personal,community,discovery,revisit`。可加 `apple_music_charts,listenbrainz_artists,lastfm_similar,lastfm_charts,lastfm_tags` |
| `lastfm_tags` | 最多 3 个、每个 1–50 字符 |
| `external_enabled` | false，显式启用库外建议的惰性刷新 |
| `external_refresh_days` | 7；0（手动）、1、3、7、14、30 |
| `external_sources` | `lastfm_charts,lastfm_tags,lastfm_artists`。可选 `apple_music_charts,lastfm_similar` |
| `external_use_ai` | false；开启并选择非 local 连接后，外部批次生成才能调用模型 |
| `external_call_limit` | 6，1–8 次来源网络请求/批，缓存命中不占次数 |

`use_ai/use_lastfm` 是由连接和来源计算出的响应字段。旧版请求传入 `use_ai=true` 但未选择 `connection_id` 时返回 `422 ai_connection_required`，不会读取旧实例 AI 配置；数据库升级会把此前的 AI 推荐偏好迁移为 `local` 并关闭 AI。旧版 `use_lastfm` 仍映射到 `lastfm_similar`。`null` 连接明确表示 local。

`POST /ai/discover`：`{prompt,limit?,connection_id?,sources?}`。`GET /recommendations/daily` 使用保存偏好和今日缓存；`POST /recommendations/daily/refresh` 可无 body，或 `{connection_id?,sources?}` 临时覆盖，数量仍来自保存偏好。一次性参数不修改偏好。未显式传 connection_id 时，已保存连接后续被删除、禁用、撤销共享或端点权限取消，返回 local 结果及 `warnings:[{source:"ai",code:"saved_ai_connection_unavailable"}]`、degraded=true；保留偏好原 ID 供用户修复。显式请求无权/失效连接仍返回 403/404，不更换其他付费连接。此警告同样合并到今日缓存与外部关闭/缓存/刷新响应。

找歌的 `limit` 默认为 20，取值范围 1–50。提示写明「两首」「12 首」「3 songs」或「3 tracks」时，实际首数取提示和 `limit` 中较小的值。服务端先合并来源，再按当前账号有权播放的曲目资料识别提示中的艺人、作曲、作词、编曲、歌名、专辑和流派。同一字段的多个名称可任选其一，跨字段须同时满足。支持「排除」「不要」「别放」「不想听」等排除条件。年份和年代按发行日期匹配，缺失时不推断。

「收藏」「喜欢的」使用本人的收藏状态。「没听过」要求没有上次播放时间，即使短暂播放未计次也算听过。「最近没听」包括从未播放和上次播放已超过 30 天的歌曲。筛选后最多向模型提供 80 首，模型仅可返回其中的曲目 ID。模型失败时按同样的条件和首数返回本地结果。找歌的 `warning` 用 `empty_library` 表示没有可播放歌曲，`no_local_matches` 表示没有符合条件的候选，`ai_unavailable_local_fallback` 表示模型调用失败。

每日推荐结合已启用的来源、本人的收藏、收听次数和反馈排序。接受与听完提高优先级，跳过、近三天听过和上一批出现过的曲目降低优先级。同一批次内减少同艺人、同专辑重复，按有效的 MusicBrainz 录音 ID 去重。对歌曲选择「不感兴趣」会排除该曲。「少推荐此艺人」从当前批次隐藏点选的歌曲，并降低该艺人作品在后续推荐中的优先级。

`GET /recommendations/daily/cached` 只读取当前用户、当前曲库最近一次已生成的每日推荐。允许返回前一天或更早的批次，照常过滤已失效与不感兴趣的曲目；从未生成时返回 204。此读取不会生成、刷新、调用模型或联网补充候选。四端的心动模式随机使用该批次。Android 还可读取同账号、同曲库已有的手机缓存。

每日推荐保留 `id,date,engine,items`，发现保留 `title,mode,items`。两者新增 `connection_id,source_status,warnings,degraded`；item 是 `{track,reason,source_ids,signals:[{source,reason}]}`。每日批次有 `generated_at`。`warnings` 是 `{source,code,region?}`，Apple Music 部分榜单失败时带地区代码 `cn`、`hk` 或 `tw`，来源/模型失败返回本地结果和真实降级信息。

`source_status`：`{id,status,matched,candidate_count?,unmatched?,cached?,error_code?}`。状态是 `ok|disabled|empty|unavailable`。本库来源有本地命中才 ok；库外来源有真实外部候选即 ok，未匹配本库不等于来源失败。`community` 只指本实例用户汇总，不是 Last.fm 全球用户。

## 可选联网来源

个人推荐默认不选 Apple Music 和 ListenBrainz。用户按用途选择，所有者需先在[联网资料](metadata-providers.md)中允许相应来源。两者和 MusicBrainz 均不需要新密钥、Last.fm 配置或个人授权。请求不携带账号、收听记录、文件路径或鉴权信息，沿用实例代理、限流、请求预算和缓存。保存偏好不会触发请求。

- `apple_music_charts` 在本库推荐和库外建议中分别启用。按名次轮流合并 [Apple Music 公开榜单](https://rss.marketingtools.apple.com/)的中国大陆、香港、台湾歌曲。每区一次请求，同一歌曲 ID 或同名同艺人的记录合并，保留各地名称参与本库匹配及各榜单来源依据。部分地区失败时保留其余结果。
- `listenbrainz_artists` 仅供本库推荐。取本人收藏或听过的可用歌曲的首位署名艺人，优先使用标签里的 MusicBrainz 艺人 ID。缺失时，若管理员启用了 MusicBrainz，向其[艺人搜索](https://musicbrainz.org/doc/MusicBrainz_API/Search)提交艺人名，仅采用名称或别名归一化后唯一命中的 ID。向 [ListenBrainz Labs](https://labs.api.listenbrainz.org/similar-artists) 只提交 ID 和算法名。按艺人 ID 在本库匹配，无 ID 的本库录音按署名匹配。来源统计只计算本库命中的歌曲，不把艺人关系解释为单曲相似度。
- 本库只使用当前账号有权播放的候选。榜单须唯一匹配本库录音才能作为本库依据。本库和联网来源命中的曲目遵守相同的找歌条件，`matched` 统计筛选后各来源命中的曲目数。每日批次的 `engine` 按命中情况附加 `+apple_music`、`+listenbrainz` 或 `+lastfm`。无种子、无唯一艺人、管理员关闭来源或请求失败时保留本库结果，具体原因见 `warnings`。仅选联网来源且所选来源全部失败时临时使用本地规则。主动清空来源、正常查询但无命中时保持空结果。

## 排行榜

`GET /recommendations/rankings?scope=personal|community&period=7d|30d|90d|all&metric=plays|listened_ms&limit=20&offset=0`，limit 最大 100。仅所选指标大于零的曲目参与排名和分页计数。

响应 `{items:[{rank,track,play_count,listened_ms,reason}],total,limit,offset,scope,period,metric,generated_at,evidence}`。近期使用服务端收听 session 的开始时间窗口和实际 counted/reported_ms；all 才使用累计聚合值。个人排行与曲库浏览范围一致。只返回曲目与汇总，不返回其他账号 ID、用户名或个人播放明细。

## 库外建议

- `GET /recommendations/external`：未启用返回 disabled；手动模式无批次时返回 manual；启用后仅本页首次/过期才惰性刷新。切歌、基础播放、本库曲目 GET 不查询此来源。
- `POST /recommendations/external/refresh`：`{}` 或 `{connection_id}`，使用保存的外部来源/AI开关；关闭 external_enabled 时返回 409。
- `POST /recommendations/external/feedback`：`{external_id,action:want|dismiss|clear}`，返回 `{ok:true}`。只操作本账号当前批或已保存的历史条目，未知 ID 404。

响应 `{id,items,wanted_items,generated_at,next_refresh_at,status,cached,stale,warnings,degraded,source_status,connection_id,scope}`。status 是 `disabled|manual|ready|empty|unavailable`；scope 固定 `new_to_library_not_new_release`，表示发现尚未收藏的音乐，不声称是新发行。

条目 `{external_id,name,artists,album,source_url,reason,evidence:[{source,summary,url}],local_track,local_versions,wanted}`。external_id 为 `lastfm:` 或 `apple_music:` 加艺人和标题归一化摘要。跨来源重复曲目沿用已有反馈 ID，显示来源以 evidence 为准。无专辑资料时 album=null。source_url 只提供 Apple Music 或 Last.fm 的 HTTPS 资料页，无法确认则为空。按标题、署名艺人以及候选提供的专辑匹配所选可见曲库中的可用录音。未指定库时按账号勾选的显示库匹配。任意一首匹配即可排除一条新推荐。一个可播放版本通过 local_track 返回，多个版本通过 local_versions 返回。

want 保存当时安全元数据，换批后仍出现在 items 和独立 wanted_items。默认列表隐藏其中已收录的条目，「想听」仍显示并提供播放或选择版本。dismiss 跨批在模型筛选前生效。读取缓存会重新匹配并更新收藏条目的提示。带候选索引的批次可重算来源统计，首次换批以前的旧统计保留生成时的数值。want 清单不执行下载、导入或文件操作。

Last.fm 可选来源包括 chart.getTopTracks（公共热门榜）、tag.getTopTracks（按标签计数排序，不能声称近期播放榜）、track.getSimilar（关系）、artist.getSimilar/artist.getTopTracks（关联艺人与热门歌曲）。均使用服务器 Last.fm 应用 API key，不表示已经读取用户授权的 Last.fm 个人历史。来源候选先轮转再限量，模型只能返回已提供的 external_id，事实字段全部取来源数据，拒绝伪造 ID 后以规则选择降级。

Last.fm 的[应用密钥规则](https://support.last.fm/t/api-keys-will-require-pro-from-1st-december/121030)适用于实例配置的 API Key。Web 仅对 `lastfm_error_33` 显示密钥所属账号需要 Pro 的提示。超时、未启用和普通 HTTP 403 不推断为订阅限制。

每批来源请求共约 25 秒，每次最多 5 秒，模型另有最多 30 秒的预算。本库最多发出 6 次请求，库外按 `external_call_limit` 计数。Apple Music 各地区与其他来源共享预算。缓存命中不计次数。

公开榜单缓存 6 小时，其他推荐查询缓存 24 小时，失败缓存 5 分钟。配置版本参与缓存键，写入时清理过期项并把推荐缓存限制在 300 条。库外来源全部失败时保留已有清单及生成时间，标注 `stale` 和本次失败原因。启用自动刷新时 15 分钟后可按需重试。手动模式只由用户发起刷新。
