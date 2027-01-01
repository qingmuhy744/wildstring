状态：已确认

# Wave 9G Android 体验精修

## 目标
按已确认的 S1 / H1、M1A、Q1A / H1A / C1B、F1A / F2A / F3A 定稿收口手机与平板体验。

## 不碰的边界
只改 Android 和本计划。沿用既有 API、授权与设计系统，不改版本，不推送。

## 方案
- 导航下透出内容，统一 52dp 播放与接续槽、系统边距和列表末项避让。平板侧栏延伸到底。
- 歌词和封面轻切，按速度和方向识别手势，翻页累加目标，支持减弱动效。
- 复用扫码授权，固定继续顺序，保留音乐工具和历史入口。
- 按段传递毫秒淡化参数，处理错误和重编码提示。

## 验收（按 AGENTS.md §3 定级）
L2 加完整 Android 构建。旧断言及回归入口已按关键词检索。
- PadLayoutTest 的跨栏封面、骨架与 NativePlaybackTest、NativeNavigationTest 的底栏几何，MobileCompletionTest 的接续文案及载入、关闭路径。
- DiscoveryShortcutsLayoutTest、ContinuousCatalogTest、MultiServerUiTest、NativeNavigationTest、RecommendationExperienceTest 和 CastUiTest 的首页歌曲、快捷区与推荐入口，LoginDevicesTest 的扫码入口。
- PlayerSharedTransitionMotionTest、ReaderTapZonesTest、翻页与切歌手势测试，AudioSplitTest、TrackSplitTest、ClientAuditNetworkTest 的分段与请求。
- 跑 check-fast、ui-tokens、test-affected-desktop、android-pr-ci、android-ci、android-screenshots。复核差异后才录制。双模拟器浅深色验证及导出证据。

## 风险与回滚
重点防范列表末项遮挡、手势冲突、入口丢失、跨段串值和失权展示。按模块回退对应变更，保留既有数据。
