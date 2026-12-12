状态：已确认

# v0.9.0-alpha.14 播放与阅读体验、专辑简介

## 目标

让专辑简介独立编辑、审阅、撤销与携带，统一列表和详情。阅读器跳过无正文分组，同时保留旧锚点。统一两端专辑头部与交互反馈。

## 不碰的边界

仅使用隔离合成库，不动真实曲库、导入源与生产服务器。不重建 `albums` 主表，不推断曲目简介。Web 不引入 `vaul`。保持 `WildStringApp` 的 `catalogContent` 固定组合槽，黑胶与磁带禁用流体背景。

## 方案

- 阶段 1。Schema 76 增加按库和派生专辑 ID 存储的简介及版本。列表批量水合发行日期、厂牌、流派与标签，详情加简介与版本。管理端兼容旧专辑框提交，独立锁与逐曲覆盖分离。改名及重扫先记原身份，批末仅在全员同向迁移、无目标简介冲突时转移。按专辑身份将简介写到每个相关目录的便携 manifest，按哈希关联恢复。见[曲库](../../contracts/library-api.md)、[管理](../../contracts/library-management.md)、[侧车](../../contracts/wildstring-sidecar.md)。
- [书架](../../contracts/bookshelf.md)按语义块识别标题分组，逆序求首个可读目标和末个正文完读点，保留原始 spine 与块索引、图片封面、卷首语和续段。
- 阶段 2。Web 与 Android 按 [DESIGN](../../DESIGN.md) §5.3、§5.5 实现紧凑专辑头部、折叠简介、目录跳转及前后章导航，恢复历史进度仍认原锚点。Web 专辑编辑单独比对简介版本与保存结果，冲突保留草稿，隔离进度和歌词更新。Android 收紧索引与书架工具栏，调整阅读区和章节底栏，引入可打断的共享播放器转场、Cover 氛围与静态回退。

### 补充确认的投放与 Android 体验

- 阶段 1B 按[投放桥契约](../../contracts/cast-bridge.md)让 CastHub 与 Rust Bridge 识别 `podcast_ep_<episode_id>`，按节点所属账号读取单集流和节目封面。覆盖已保存音频、代理缓存和 Range。阶段 2 由 Web 和 Android 接入播客投屏，保留队列位置和续播进度。
- Rust Bridge 与 Android 直连 DLNA 在原有探针外增加 `upnp:rootdevice` 和 `ssdp:all`，按服务类型前缀兼容 AVTransport、RenderingControl 的不同版本，忽略无传输服务的设备。起播读回真实音量与静音状态。小爱 S12 暂停后报告 STOPPED 时保留位置，恢复时快速重装当前流并定位，直接 Play 失败或超时也走此路径。阶段 2 Android 直连发现与拉流地址选择避开 VPN 网卡，旧服务端 `GET /api/v1/cast/devices` 返回 404 时仍可直连和本机播放。
- 阶段 2 Android 统一音乐「专辑 / 歌曲 / 艺人」顶部工具栏与左缘，专辑排序左对齐。去掉曲目行右侧静态 `GraphicEq` 和错位左竖条，保留左侧动态波形和底色。字母条取消水波纹，增加棘轮触感与高斯波浪微浮，参数见 [DESIGN §5.3](../../DESIGN.md#53-narrow-screens--native-clients)。在 390dp 宽度检查 AI 助手顶栏，避免操作挤压。离线保存页重排为三个卡片区域。

### MCP 准入评审

按 [§4](../architecture/mcp-design.md) 和[平台契约](../../contracts/agent-platform.md)评审。原流程读取一张专辑再创建、应用 metadata_batch 共三次，需提交每曲版本，仍只能写出多份歌曲说明，无法单独撤销简介。新流程 get_album_tracks → create_draft(album_metadata) → apply_draft 同为三次，自动应用时两次。独立版本、差异、撤销快照决定单独 kind，沿用工具、幂等键与授权策略，不扩 Prompt 或 Resource。单个简介一次索引读取，默认摘要与成员数无关，详情按需展开，曲目沿用分页。

基线 owner 全 scope，Core.tool_catalog 的 tools 对象与 create_draft.inputSchema 按紧凑 UTF-8 JSON 分别为 62398、15580 字节。只增加三字段联合分支，预算增量各小于 1 KiB，交付实测，排除私有快照。读取沿用 library:read，创建、应用和撤销沿用整理角色与 drafts:write、drafts:apply。按只读、破坏、幂等、开放世界排序，上述三工具及 revert_draft 的提示依次为 1010、0101、0110、0100。stdio 与 /mcp 同测成功摘要、完整差异、分页、撤销、跨库 404、版本与摘要 409 后重读、422 issues 后修正。

### 阶段 1 实测

后端与契约已实施，Web 与 Android 接入留在阶段 2。按上述口径从隔离库的 Streamable HTTP `tools/list` 读取 66 个工具，目录 62945 字节（+547），创建草案 Schema 16064 字节（+484）。stdio 和 HTTP 均验证了三字段白名单、分页、默认摘要、完整差异、越库掩码、错误定位、审批与版本冲突、应用和撤销。

16 曲合成专辑，64 个汉字的简介，按紧凑 UTF-8 统计 `create_draft` 参数、默认结果和 `get_draft` 结果，单位为字节。结果取 `structuredContent.result`，不含协议封装。

| 路径 | 参数 | 默认结果 | 完整结果 |
| --- | ---: | ---: | ---: |
| 逐曲版本与 metadata_batch.shared_overrides | 1404 | 461 | 14883 |
| album_metadata | 368 | 444 | 827 |
| album_metadata，8000 个汉字 | 24176 | 444 | 24635 |

版本失配和超长输入的 MCP 工具错误结果分别为 85 和 393 字节（含工具错误封装）。旧路径仅用于量化逐曲修改的成本，不能表示独立专辑简介。

## 验收（按 AGENTS.md §3 定级）

整体 L3，分阶段记录，不能以阶段 1 代替客户端验收。已反查以下测试。

| 范围 | 断言与入口 |
| --- | --- |
| 阶段 1 | make check 与 pytest -n 6。backend/tests 下 test_combined_feature_migrations 更新版本断言，test_album_management、test_library、test_rich_metadata、test_music_sidecar 检查隔离、聚合、迁移与往返，test_agent_application、test_mcp_music、test_mcp_bridge、test_mcp_http 覆盖授权与草案，test_bookshelf 覆盖分组、锚点与完读。 |
| 阶段 1B | make check、pytest -n 6（test_cast_hub、test_podcasts、test_storage_resources 等）、cargo test --manifest-path cast-bridge/Cargo.toml --workspace。覆盖节点权限与媒体请求、同源路径、发现与服务版本、初始音量及暂停恢复。阶段 2 再验 cast-output.spec.ts、Android 投放与网络测试、S12 实机。 |
| Web | frontend/web/tests/bookshelf.spec.ts:1425-1426 将点击第一卷后仍见卷标题改为实际正文目标，manual-edit-conflict.spec.ts 更新专辑冲突核对。make test-affected，桌面与窄窗浅深主题、手机兜底、长文本及全部边界状态，播放、切页、返回和逐帧采样。 |
| Android | JVM BookshelfCatalogTest、AndroidLayoutTest、CatalogWindowTest 核对分组、排版与窗口。设备 CatalogBrowseLayoutTest、CatalogToolbarLayoutTest、CatalogInputGestureTest、ContinuousCatalogTest、PadLayoutTest、BookshelfRealBackendTest、BookReaderPanelMotionTest 核对滚动、对齐、阅读与返回。Phone 和 Pad 逐图检查，MotionAssertions 先证旧实现失败，再验连续、落位静止与减少动态效果。 |
| 集成 | 两端完成后 make ci、make android-ci，按范围 make test-native-plugin 与隔离容器 make docker-up docker-smoke。设备与发布门禁另记。 |

## 风险与回滚

拆分或目标有简介时保留原记录，避免覆盖。升级前备份数据库和托管侧车，回滚时停写并成套恢复，禁止仅回拨 user_version。客户端缺少新字段时按原目录和静态布局降级。
