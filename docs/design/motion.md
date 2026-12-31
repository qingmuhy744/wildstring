# 交互与动效

[设计总纲](../../DESIGN.md) · [Web 运动配置](../../frontend/web/src/ui/motion.ts) · [Android 运动配置](../../frontend/android/app/src/main/java/com/wildstring/app/ui/designsystem/WildStringMotion.kt)

## 选择运动方式

| 操作 | 行为 |
| --- | --- |
| 按下、重复点击 | 即时给出局部反馈，视觉可缩放，热区固定。频繁操作避免重复大幅动画。 |
| 菜单与提示 | 菜单从触发器或右击点展开，翻转后更新原点。首个提示短暂等待，相邻提示立即切换，离开后取消未触发的提示。 |
| 页签、手势、共享封面 | 弹簧从当前位置和速度接续。快速改选不排队，取消手势连续回到起点。 |
| 面板与抽屉 | 弹窗从中心轻微缩放淡入，抽屉沿同一轴进出。退场结束前保持背景锁与焦点边界。 |
| 尺寸变化 | 尺寸、间距、透明度共用进度，只有一个布局控制者。折行与等分随可用空间连续变化。动画结束时几何与静态布局相同。 |

Web 使用根部 `MotionConfig` 和主题的 `prefers-reduced-motion`，交互反馈主要改变 `transform` 与 `opacity`。Android 结合系统和应用偏好选择运动方案，关闭动效时一帧到位。

Android 触感由 [LocalTactileFeedback](../../frontend/android/app/src/main/java/com/wildstring/app/ui/TactileFeedback.kt) 统一处理，遵循应用和系统开关。手指滑过字母索引或拖动播放进度条时，跨过刻度才反馈，密集刻度共用节流。普通滚动、自动跟随和播放时钟更新保持安静。加入收藏时先轻后重，设备无法播放双拍时沿用单次轻触。取消收藏、换档和提交只反馈一次。

手机助手从尾侧进入，音乐整页从底部进入，底页列表与迷你栏留在原位。平板音乐共享封面与标题，播客和有声书共享封面。手势结束只完成余下路径。队列、播客阅读区和播放控件使用同一舞台进度。切换播放、暂停与缓冲时图标在固定槽内变化。

## 页面与加载

- 顶层同级入口（侧栏、底栏）首帧直接换页。各栈保留位置，画面、焦点和读屏树不保留上一页。
- 场景容器在限宽、内边距和加载分支之外铺满不透明底色，覆盖宽屏两侧。下钻时前景整页实心滑入，返回时移出，露出停在原位的父页。全屏播放器同样保持实心。
- 禁止 `fadeIn + KeepUntilTransitionsFinished` 叠画。Android 页面只用 `WildStringMotion` 的转场原语。中帧同时检查正文、两侧留白和固定导航，见[转场矩阵](../../frontend/android/app/src/test/java/com/wildstring/app/NavigationTransitionMatrixTest.kt)。
- 同一账号和授权范围内回访优先显示最近内容，刷新时保留可用数据。首次无数据才启动骨架延时，快速完成、失败或离开即取消。Android 复用 `delayedSkeleton`，Web 复用 `LoadingPlaceholder`，不延迟真实内容和错误提示。

## 连续性检查

固定窗口、字体缩放、安全区和初始滚动位置。从操作前开始采样，覆盖运动过程和结束后的稳定帧。正常模式检查起点、方向、可中断性和终点，落位后不得二次跳动。减弱动效单独检查首帧到位。采样不足时记录时间戳、帧数与原始坐标。

| 场景 | 固定锚点 | 允许变化 |
| --- | --- | --- |
| 曲库标签、索引、计数和加载 | 首项起始边和中心、工具行下沿、操作热区 | 内容变宽，空间不足时次要操作整组换行 |
| 同模式切歌、播放、暂停、缓冲 | 主键四边、封面槽、进度轨道 | 图标、封面、标题、进度值 |
| 菜单、弹窗、队列及 PDF 工具 | 背景首个可见对象或原页同一点 | 浮层运动，关闭后检查原位置、焦点和选择 |
| 排版阅读全屏切换 | 同一段原文仍在可见区 | 可用高度与分页改变，退出恢复原位置 |

Web 用 `requestAnimationFrame` 记录元素矩形，复用 [assertLayoutInvariants](../../frontend/web/tests/helpers.ts) 和[画廊用例](../../frontend/web/tests/ui-kit.audit.ts)。Android 推进 Compose 时钟，用 [MotionAssertions](../../frontend/android/app/src/sharedTest/kotlin/com/wildstring/app/MotionAssertions.kt) 检查边缘轨迹。截图差异用于核对静态落点。

## 播放期间的更新

进度按可见区域局部订阅。时钟变化只更新进度、变动的高亮行、跟读和系统媒体控制。封面、目录和整页不随时钟重绘。隐藏后停掉可见性计时，恢复后核对真实媒体时间。拖动、暂停、切歌和投放后确认没有重复上报。涉及播放时钟或长列表时按[验收分级](../../AGENTS.md#3-验收分级)运行基准对照。
