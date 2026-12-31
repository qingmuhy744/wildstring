# 撒野界面设计总纲

WildString 是自托管的个人声音档案。用户在 Web 和 Android 上听音乐、追播客、阅读和听书。助手使用真实曲库与用户获准访问的内容。能力和权限边界见[产品范围](docs/product/scope.md)与[账号契约](contracts/users-and-access.md)。

改界面先读本页，再按任务选读一个专题。设计值在代码中维护，验收方法见[工作约定](AGENTS.md#3-验收分级)。

## 从任务开始

- 首屏让人看见当前内容、播放状态和下一步。每个区域只突出一个主操作。播放、继续、返回直接可达，低频操作归入有名称的菜单，删除与取消关注远离播放键。
- 标题、署名和封面说明对象。进度、选择与错误说明状态。删掉重复标题、标语、无信息量的徽标和常驻教程。收起面板释放空间，已生效的条件仍可见、可撤销。
- 先排长标题、多位署名、缺图、计数增位和大字号。说明区可收缩和换行，操作区保持完整热区，空间不足按组换行。用布局容器与显式间距对齐中心、基线和两端。
- 每个窗格只保留一层导航。按窗口可用空间选择分栏或逐层进入。旋转、分屏、刷新和切换主题保留选中项、输入草稿与浏览位置。退回列表仍能找到刚才操作的对象。
- Web 优先照顾桌面键鼠与窄窗口，手机日常体验由 Android 承担。登录与外部授权需要在手机浏览器顺利完成。播放器、浮层、通知既要可见，也要给列表末项、键盘和系统安全区留出空间。

## 四端功能分工与双形态验收

| 端 | 主任务与边界 |
| --- | --- |
| Web | 完整内容消费和管理中心。多列批量编辑、资料核对与重度管理在这里完成。 |
| Tauri 桌面 | 100% 复用 Web 界面，禁止另建页面分支。外壳只承担多服独立会话、托盘常驻、系统媒体键与本机音频 Range 缓存回放。 |
| Android 手机（可用窗口宽度小于 840 dp） | 单手消费、扫码授权、个人设置与线性马达触感。次级查找、对照用拇指可达的半屏底部抽屉（`ModalBottomSheet`）。 |
| Android 平板（可用窗口宽度至少 840 dp） | 主从并排，查找与对照优先放入可关闭、独立滚动的右侧辅助栏，左侧主内容保持可见可操作。禁止拉宽手机单列或用遮罩代替双栏。原生审校按触控双栏设计。 |

Android 仅在对应页面的更多菜单「⋯」放置轻量触发动作，如扫描当前音乐库、本地书库或发起单集转写。无权限时隐藏，不搬入多列管理表格。按窗口宽度切换布局，分屏、旋转后保留人物、查询词和选中对象。

**每次 Android 界面变更均须双尺寸验收。** 同时核验 Phone（1080×1920）与 Pad（2560×1600）的浅色、深色渲染图，并在两种模拟器上实际操作。检查至少 48 dp 的触控热区、软键盘弹出时的输入和列表可达性、旋转及分屏后的状态恢复。截图通过仍需验证点击、返回和播放定位。

## 设计值从哪里读

| 关注点 | Web | Android |
| --- | --- | --- |
| 主题、前景与表面 | [Tailwind v4 主题与日夜令牌](frontend/web/src/ui/tokens.css) | [WildStringColors](frontend/android/app/src/main/java/com/wildstring/app/ui/designsystem/WildStringColors.kt) |
| 字体、间距、尺寸与形状 | [主题令牌](frontend/web/src/ui/tokens.css)与[控件规则](frontend/web/src/ui/controls.css) | [WildStringSizes 与间距](frontend/android/app/src/main/java/com/wildstring/app/ui/designsystem/WildStringSizes.kt)、[WildStringShapes](frontend/android/app/src/main/java/com/wildstring/app/ui/designsystem/WildStringShapes.kt) 与 Material 字体样式 |
| 动效与触发位置 | [motion](frontend/web/src/ui/motion.ts)、[浮层](frontend/web/src/ui/overlays.tsx)及[浮层样式](frontend/web/src/ui/overlays.css) | [WildStringMotion](frontend/android/app/src/main/java/com/wildstring/app/ui/designsystem/WildStringMotion.kt) 与 `MaterialTheme.motionScheme` |
| 主题装配与入口 | [Web 根组件](frontend/web/src/main.tsx)和[公共组件导出](frontend/web/src/ui/index.ts) | [Appearance](frontend/android/app/src/main/java/com/wildstring/app/ui/Appearance.kt) 将语义映射交给 [WildStringApp](frontend/android/app/src/main/java/com/wildstring/app/ui/WildStringApp.kt) 中的 `MaterialTheme` |

Android 的应用主题（WildStringTheme）由上表最后一行装配。查找实现从 `WildStringApp` 进入。新增视觉角色先更新对应平台的集中定义，再让组件引用。页面特有断点留在该布局的实现与边界测试。文档只描述选择依据和验收底线。

### 视觉层次

用间距和表面色差分组，共用背景且边界不清时再加细分隔。品牌强调色留给主操作、进行中的内容和选择。提示、警告和危险取各自的语义前景与背景，按合成后的实际表面检查日夜模式。保留封面、作者图片与书页本色，正文和连续列表使用稳定底色。

界面用系统无衬线，正文阅读服从用户排版偏好。标识符可用等宽字体。时间、序号、排名、计数和音质用等宽数字（`tabular-nums`、`tnum`）。用字号与字重建立层次，标题平衡换行，正文便于扫读。

依次选用封面、控件和面板的形状角色。内外边平行且等距时按外圆角减间距形成同心圆角。并列、间距不等或独立圆形控件保留本身形状。播放三角等不对称图形可在固定热区内做光学校正。

## 组件使用规则

**Web 必须复用 [src/ui](frontend/web/src/ui/)**。表单用 `Button`、`Input`、`Select`、`Switch`，同行操作交给 `ControlRow` 统一尺寸和基线。页签用 `Tabs`。弹窗、抽屉、菜单和提示分别用 `ModalShell`、`Drawer`、`AnchoredMenu`、`ContextMenu`、`Tooltip`。页面不新增原生选择器、裸弹窗或自行处理全站焦点和滚动锁。遵守主题文件声明的层叠顺序，局部样式只承担内容布局。

**Android 必须复用 [ui/designsystem](frontend/android/app/src/main/java/com/wildstring/app/ui/designsystem/)**。优先使用[已有组合控件](frontend/android/app/src/main/java/com/wildstring/app/ui/designsystem/WildStringComponents.kt)和主题化的 Material 组件。尺寸、圆角、颜色与运动取相应角色。页面不散写颜色、形状构造器与动画参数。路由交给 [Navigation 3](frontend/android/app/src/main/java/com/wildstring/app/ui/LibraryNavigation.kt) 管理。

新需求先扩展共享组件能够表达的状态。数据、权限和选中范围只有一个来源，主操作、菜单、快捷键与读屏复用同一个判断。新增例外需要可复现的理由和回归用例。[令牌检查](scripts/check_ui_tokens.py)只允许缩小历史例外。

## 无障碍底线

- 正文和元数据在两种主题的实际表面上对比度至少 4.5:1。Web 功能文字至少 11px，中文正文、控件、状态和元数据至少 12px。允许放大与系统字体缩放，关键动作不截断。
- Android 热区至少 48×48dp，桌面至少 28×28px。小图标向空白处扩展热区，不与相邻目标重叠。触屏不依赖悬停发现关键操作。
- 悬停、按下、键盘焦点、禁用、选中与正在播放可区分。键盘焦点清晰且不被裁剪，退出浮层归还触发器。输入法组词、文本编辑和顶层浮层先处理输入。
- 图标有名称。播放、收藏、静音、缓冲和选择报告状态与可执行动作。进度可朗读当前位置与总时长。文字或图标同时传达状态，颜色只作辅助。

## 边界状态

| 情况 | 界面响应 |
| --- | --- |
| 身份恢复与加载 | 验证完成前保持中性。首次加载保留等尺寸占位，刷新沿用旧内容并阻止重复提交。 |
| 空或无匹配 | 分清尚无内容与筛选无结果。给出导入、关注、浏览或清除筛选中的一个有效动作。 |
| 部分失败 | 在失败区域说明原因和下一步，可恢复时提供重试。保留草稿、已加载内容和其他可用区域，统计失败不显示假零。 |
| 权限不足 | 隐藏明确无权使用的管理入口。中途失权停止对应操作、清理私密数据，提示联系管理员或切换账号。 |
| 离线、模型或外部服务不可用 | 标出受影响的功能，保留本地浏览与播放。显示真实降级结果，避免自动重试产生付费调用。 |

Web 区域状态使用 `EmptyState`，短时操作结果使用 [Feedback 与 Sonner](frontend/web/src/ui/feedback.tsx)。重要错误留在可操作的位置。异常带有效诊断编号时提供复制，只复制已校验的编号，避免暴露路径、密钥和原始响应。详见[诊断契约](contracts/diagnostics.md)。

## 动效与连续性

1. 高频点击立即反馈。按下只改变目标自身，周围布局和命中区保持稳定。菜单从触发点展开，抽屉沿原方向退回，关联对象使用连续的共享转场。
2. 跟手位移保留当前位置和速度，允许中途反向。需要固定节奏时使用已有进退曲线。尺寸与间距由同一个进度驱动，动画终点等于最终布局。
3. Web 主要改变变换与透明度。Android 由主题运动方案驱动，预测返回取消后恢复原页。手势跟随和普通返回共用落点，避免最后一帧再挪动。
4. 系统或应用减弱动效时，转场一帧到位。保留焦点、状态和操作反馈。用[连续性检查](docs/design/motion.md)验证锚点、落位和中断。

## 专题索引

| 任务 | 阅读 |
| --- | --- |
| Web 侧栏、设置、授权、弹窗、表格、右键、多选 | [桌面与管理](docs/design/desktop-and-management.md) |
| 手机和平板导航、曲库、推荐、搜索、助手 | [导航与内容浏览](docs/design/navigation-and-catalog.md) |
| 播放条、歌词、队列、输出与进度 | [播放器](docs/design/player.md) |
| 书架、阅读、听书、PDF、笔迹与识别 | [书籍与手写](docs/design/books-and-ink.md) |
| 节目、单集、待播、探索与接续 | [播客](docs/design/podcast.md) |
| 动效选择、固定锚点、按帧检查与高频更新 | [交互与动效](docs/design/motion.md) |
