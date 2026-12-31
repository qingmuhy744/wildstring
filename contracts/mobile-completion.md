# 0.3.0 手机使用闭环（开发契约）

本文约束共享播放快照、每日推荐与 AI 找歌的现行接口；跨设备接续实现边界见 [客户端接续](../docs/architecture/client-continuity.md)，推荐与 Agent 的扩展边界分别见 [推荐契约](recommendations.md) 和 [Agent 契约](agent-platform.md)。

## 新增接口约定

以下路径相对 `/api/v1`；登录、账号隔离、曲库权限和 `X-Wildstring-Client` 与现有接口一致。普通用户不能调用 `/manage`。离线保存不改变导入源或托管音频。

- `GET /playback/state`：本用户最近共享播放快照。初始 version=0，空 track_ids，index=0、position_ms=0、mode=sequential。响应包含 version、device_id、track_ids、index、position_ms、mode、updated_at；不返回其他用户状态。
- `PUT /playback/state`：`{version, device_id, track_ids, index, position_ms, mode, playback_state?}`；mode 为 sequential/repeat_all/repeat_one/shuffle；playback_state 为 playing/paused/ended/unknown，省略时为 unknown。只允许真实、可用、本曲库 ID；最多 10000 首，版本冲突 409。服务器管理 `paused_at`，拒绝客户端发送该字段以及 handoff_eligible/handoff_supported 等只读字段。响应额外提供 `playback_state, paused_at, handoff_supported:true, handoff_eligible`；仅服务器最近 30 分钟内的 paused 记录和非空可用队列返回 handoff_eligible=true。同设备连续暂停保存保留 paused_at，恢复播放则清空，不能用普通更新时间推断暂停。旧记录迁移为 unknown；旧快照可手动载入。新客户端对旧服务端省略新增写入字段，且不根据旧协议记录触发提示；两端不自动控制另一台设备。
- `GET /recommendations/daily`：当前用户以 Asia/Shanghai（UTC+8）日界计算的当日推荐，返回 `{id,date,items:[{track,reason}],engine}`。同日缓存稳定，曲目仅来自本曲库，可用 ID 去重；小曲库自动减少数量。
- `GET /recommendations/daily/cached`：只读当前用户在本曲库已生成的最近一批推荐，允许返回之前日期的批次；从未生成时返回 204。
- `POST /recommendations/daily/refresh`：主动换一批，与普通变更请求校验一致。请求可为空对象。
- `GET/PUT /recommendations/preferences`：`{version,use_ai,use_lastfm,count}`，默认 AI 和外部相似查询关闭、count=20（范围 1–50）、初始 version=1。修改偏好保留已生成的当日集合，主动换批才重新生成；读取时剔除失效或明确不感兴趣的歌曲。engine 为 local、ai、local+lastfm 或 ai+lastfm。外部增强失效时继续提供本地推荐；密钥只由管理员在现有设置中配置。
- `POST /recommendations/feedback`：`{event_id,track_id,action}`；action 为 dismiss_track/less_artist/accept/skip/complete。UUID 事件幂等，网络失败不当作主动跳过。不修改歌曲文件、收藏或其他用户偏好。
- `POST /ai/discover`：`{prompt,limit}`，返回 `{title,items:[{track,reason}],mode,warning?}`，mode=ai/local。大模型最多接收 80 个本地候选的标题、艺人、专辑、日期、词曲编角色、类型、时长、收藏与播放次数；不发送路径、歌词、音频或账号身份。大模型仅从有界本地候选中选择，服务端校验 ID；无法使用模型时明确返回本地回退。预览不会建立歌单，保存复用现有普通歌单接口。

接口字段确需调整时，先通知其他实现者并更新本文，避免各端自行猜测。

- `GET /manage/providers/suggestions/{id}/cover-preview` 的访问范围、去重、失效处理和大图摘要见[封面预览](metadata-providers.md#封面预览)。

## 客户端验收范围

- Android：普通歌单改名、删除、移除与拖动排序，规则歌单创建与编辑；元数据编辑、联网刷新与建议确认、封面候选；歌词编辑与逐行打点；导入/扫描/待整理/任务入口；创作人角色浏览、收听统计及排序。
- Web：播放队列与位置恢复、循环和随机、按列表顺序连续播放、睡眠定时、离线保存、AI 找歌与歌单预览、每日推荐及反馈、跨设备继续。
- Web 与 Android（以及已归档的 macOS 和 iOS）的音乐列表点播与从头播放最多装入 100 首。来源至多 100 首时保留完整顺序及所点位置；更长的来源自所点位置向后取至多 100 首。队列标明播完进入心动模式。起播所需曲目读取失败时保留旧队列与进度。多选、整集合离线与播客另按各自契约处理。
- Web 点播可用的已加载歌曲时先起播，再按相同的筛选和排序补齐队列。补齐失败、总数或已加载段的顺序发生变化时提示用户，保留已起播的歌曲、进度和已装入的队列。重新点歌、手动编辑或替换队列、授权变化时取消旧请求。补齐时沿用原队列条目标识，切歌、投放和暂停接续均按最新队列定位当前曲目。
- 各端心动模式首次接续优先选择刚播放的队列以外的每日推荐，随机排序。睡眠停止和用户选择的循环模式优先。跨设备共享具体的队列、播放位置与模式；接收超过 100 首的快照时，从已保存的位置向后恢复至多 100 首，保留当前曲目的进度和暂停状态。心动续播策略仅在本机生效。手动向已满的音乐队列添加歌曲时提示上限，保留原队列。
- 睡眠定时支持分钟数和播完本曲停止；重置、取消及后台暂停行为明确。
- 完整离线保存与最近播放片段缓存分开；显示下载状态、容量与失败，可暂停/继续或重试和删除；断网可浏览及播放已完成内容；退出或换账号清除私密内容；在线遇到权限撤销时失效处理。浏览器离线壳仅缓存静态资源，不让 Service Worker 缓存通用认证 API。
- 所有变更先即时反馈，失败恢复或明确保留待重试状态，重复点击不重复提交。元数据建议确认后应用，管理入口只向管理员展示。

### 接续状态通知

复用登录账号的 `GET /api/v1/events` SSE 连接。服务端在影响接续的写入提交后发送 `playback.changed`，仅含 `kind` 和 `version`。版本属于各自媒体，不能用来跨书或跨集比较。通知不携带标题、路径、正文或播放命令。

前台接收端复用已有的 `GET /api/v1/playback/state` 核对暂停资格、设备和版本，继续遵守关闭、询问和自动恢复设置。本机播放、准备播放或投放期间不借通知替换本机内容。接收端重连、回前台和定时检查仍会用 HTTP 取最新快照，涵盖漏报和旧服务端。事件只加快发现，不能直接触发出声或改写当前播放位置。
