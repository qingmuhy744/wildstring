状态：已确认

# Android 平板整理台与双形态体验

## 目标
在已有 Android 消费体验中加入平板触控审阅、档案结果跳转、阅读位置之前的回顾和分组推送配置。统一播放、阅读和设置控件的触控、明度、排版与动效。

## 不碰的边界
仅改 Android 和本计划。使用已确认接口与合成数据，不改服务端、Web、桌面、规范或契约，不接生产，不发布。手机与只读成员隐藏整理台。试听不改变主队列，敏感凭据只在表单提交时传递。

## 方案
- 复用导航、权限、双栏和已有代理请求，按版本提交建议、保存说话人。归档命中按媒体类型走现有播放或阅读定位。
- 使用选区起点查询前文，手机抽屉或平板并排辅助栏展示，保留原阅读位置。通知目标、订阅、静默和投递各用一组，保留天数归助手偏好。
- 收敛配色、触控区域与矢量图标，手势可中断，减弱动效即时落位。极端标题、空态、大字号和快速切换仅用测试数据验证。

## 验收（L2，按 L3 补 Release）
已用 git grep 反查 AgentContractsTest、AgentWorkspaceTest、AgentInboxTest、BookReaderSelectionTest、BookReaderTextTest、PodcastPlayerLayoutTest、PodcastSpeechTest、SettingsExperienceTest、PlaybackSliderTest、TactileFeedbackTest、LyricGestureTest、LyricViewportTimingTest、CatalogToolbarLayoutTest、NavigationTransitionMatrixTest 和 WildStringScreensTest。同步替换旧通知入口与事件字段、旧定位及布局断言，保留权限、输入、返回、手势与队列断言。
用 MockWebServer 核对载荷及失权路径。Phone 1080×1920 与 Pad 2560×1600 浅深主题模拟器实操，目视检查 Roborazzi 差异后录制，并验证 UI 令牌、check-fast、android-pr-ci 和 android-ci。

## 风险与回滚
跨媒体定位、失权和临时试听重点检查请求归属、音频焦点及返回路径。仅按本地主题提交回退。完成时最后单独删除本计划。
