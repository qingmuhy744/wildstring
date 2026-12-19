# 推荐、排行与库外收藏建议

所有端点在 `/api/v1`，要求当前用户登录；写请求继续要求 `X-Wildstring-Client`。响应 `private, no-store`，设置、反馈、批次缓存按用户和曲库隔离。模型与助手使用 `/agent/connections` 的相同连接权限、版本校验和原子每日总调用额度；不会默选第一个付费连接。token 用量仅展示本人，连接使用总量仅返回汇总。

## 偏好与一次性生成

`GET/PUT /recommendations/preferences`：PUT 使用当前 `version` 乐观锁，只覆盖提交的字段；保存不调用外部来源或模型。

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

`GET /recommendations/daily/cached` 只读取当前用户、当前曲库最近一次已生成的每日推荐。允许返回前一天或更早的批次，照常过滤已失效与不感兴趣的曲目；从未生成时返回 204。此读取不会生成、刷新、调用模型或联网补充候选。四端的心动模式随机使用该批次。Android 还可读取同账号、同曲库已有的手机缓存。

每日推荐保留 `id,date,engine,items`，发现保留 `title,mode,items`。两者新增 `connection_id,source_status,warnings,degraded`；item 是 `{track,reason,source_ids,signals:[{source,reason}]}`。每日批次有 `generated_at`。`warnings` 是 `{source,code}`，来源/模型失败返回本地结果和真实降级信息。

`source_status`：`{id,status,matched,candidate_count?,unmatched?,cached?,error_code?}`。状态是 `ok|disabled|empty|unavailable`。本库来源有本地命中才 ok；库外来源有真实外部候选即 ok，未匹配本库不等于来源失败。`community` 只指本实例用户汇总，不是 Last.fm 全球用户。

## 可选联网来源

Apple Music 和 ListenBrainz 默认关闭。用户按用途选择，管理员需先启用[联网资料](metadata-providers.md)。两者和 MusicBrainz 均不需要新密钥、Last.fm 配置或个人授权。请求不携带账号、收听记录、文件路径或鉴权信息，沿用实例代理、限流、请求预算和缓存。保存偏好不会触发请求。

- `apple_music_charts` 在本库推荐和库外建议中分别启用。按名次轮流合并 [Apple Music 公开榜单](https://rss.marketingtools.apple.com/)的中国大陆、香港、台湾歌曲。每区一次请求，同一歌曲 ID 或同名同艺人的记录合并，保留各地名称参与本库匹配及各榜单来源依据。部分地区失败时保留其余结果。
- `listenbrainz_artists` 仅供本库推荐。取本人收藏或听过的可用歌曲的首位署名艺人，优先使用标签里的 MusicBrainz 艺人 ID。缺失时，若管理员启用了 MusicBrainz，向其[艺人搜索](https://musicbrainz.org/doc/MusicBrainz_API/Search)提交艺人名，仅采用名称或别名归一化后唯一命中的 ID。向 [ListenBrainz Labs](https://labs.api.listenbrainz.org/similar-artists) 只提交 ID 和算法名。按艺人 ID 在本库匹配，无 ID 的本库录音按署名匹配。来源统计只计算本库命中的歌曲，不把艺人关系解释为单曲相似度。
- 本库命中与原有候选一起执行不感兴趣过滤、找歌约束和排序。每日批次的 `engine` 按命中情况附加 `+apple_music`、`+listenbrainz` 或 `+lastfm`。无种子、无唯一艺人、管理员关闭来源或请求失败时保留本库结果，具体原因见 `warnings`。

## 排行榜

`GET /recommendations/rankings?scope=personal|community&period=7d|30d|90d|all&metric=plays|listened_ms&limit=20&offset=0`，limit 最大 100。仅所选指标大于零的曲目参与排名和分页计数。

响应 `{items:[{rank,track,play_count,listened_ms,reason}],total,limit,offset,scope,period,metric,generated_at,evidence}`。近期使用服务端收听 session 的开始时间窗口和实际 counted/reported_ms；all 才使用累计聚合值。个人排行与曲库浏览范围一致。只返回曲目与汇总，不返回其他账号 ID、用户名或个人播放明细。

## 库外建议

- `GET /recommendations/external`：未启用返回 disabled；手动模式无批次时返回 manual；启用后仅本页首次/过期才惰性刷新。切歌、基础播放、本库曲目 GET 不查询此来源。
- `POST /recommendations/external/refresh`：`{}` 或 `{connection_id}`，使用保存的外部来源/AI开关；关闭 external_enabled 时返回 409。
- `POST /recommendations/external/feedback`：`{external_id,action:want|dismiss|clear}`，返回 `{ok:true}`。只操作本账号当前批或已保存的历史条目，未知 ID 404。

响应 `{id,items,wanted_items,generated_at,next_refresh_at,status,cached,stale,warnings,degraded,source_status,connection_id,scope}`。status 是 `disabled|manual|ready|empty|unavailable`；scope 固定 `new_to_library_not_new_release`，表示发现尚未收藏的音乐，不声称是新发行。

条目 `{external_id,name,artists,album,source_url,reason,evidence:[{source,summary,url}],local_track,local_versions,wanted}`。external_id 为 `lastfm:` 或 `apple_music:` 加艺人和标题归一化摘要。跨来源重复曲目沿用已有反馈 ID，显示来源以 evidence 为准。无专辑资料时 album=null。source_url 只提供 Apple Music 或 Last.fm 的 HTTPS 资料页，无法确认则为空。按标题、署名艺人以及候选提供的专辑匹配所选可见曲库中的可用录音。「全部曲库」按所有可访问的库匹配。任意一首匹配即可排除一条新推荐。一个可播放版本通过 local_track 返回，多个版本通过 local_versions 返回。

want 保存当时安全元数据，换批后仍出现在 items 和独立 wanted_items。默认列表隐藏其中已收录的条目，「想听」仍显示并提供播放或选择版本。dismiss 跨批在模型筛选前生效。读取缓存会重新匹配并更新收藏条目的提示。带候选索引的批次可重算来源统计，首次换批以前的旧统计保留生成时的数值。want 清单不执行下载、导入或文件操作。

Last.fm 可选来源包括 chart.getTopTracks（公共热门榜）、tag.getTopTracks（按标签计数排序，不能声称近期播放榜）、track.getSimilar（关系）、artist.getSimilar/artist.getTopTracks（关联艺人与热门歌曲）。均使用服务器 Last.fm 应用 API key，不表示已经读取用户授权的 Last.fm 个人历史。来源候选先轮转再限量，模型只能返回已提供的 external_id，事实字段全部取来源数据，拒绝伪造 ID 后以规则选择降级。

Last.fm 的[应用密钥规则](https://support.last.fm/t/api-keys-will-require-pro-from-1st-december/121030)适用于实例配置的 API Key。Web 仅对 `lastfm_error_33` 显示密钥所属账号需要 Pro 的提示。超时、未启用和普通 HTTP 403 不推断为订阅限制。

来源网络总预算约 25 秒，单次含 provider 锁/限速等待最多 5 秒，模型最多 30 秒且不能放大连接本身的超时。端点最长约 55 秒加少量本地处理，客户端用长请求策略并禁止自动重试付费 POST。公共来源候选缓存 6/24 小时、失败缓存 5 分钟，配置版本参与 key，修改代理/凭据后不会命中旧失败。表最多 300 条并清理过期；来源失败可保留陈旧批次并显示警告，15 分钟后允许惰性重试。未启用外部功能不会后台预热或收费。
