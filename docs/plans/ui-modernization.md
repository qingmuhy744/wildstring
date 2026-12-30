状态：已实施

# WildString 1.0 界面与动效统一

## 目标

让 Web 与 Android 的同类操作可预测、位置稳定。共用语义令牌和界面原语，用自动化测试发现对齐、越界、转场和返回位置回归。以提交 `0ba90172` 为对照。视觉与手感参考已确认的本地样板，工程约定见 [DESIGN.md](../../DESIGN.md)。

## 不碰的边界

不访问或更新 Home。仅在本地隔离服务、合成媒体、模拟器与 JVM 测试上验证。不推送、合并、发布或变更正式签名。保留媒体、账户权限、数据契约和原有交互能力。画廊只进入开发和测试构建。常规 CI 不启动模拟器。无旧跳转、控件兼容双轨，保留数据和必要的持久化迁移。

## 方案

依次完成下列阶段，每阶段提交后通过对应门禁再开始下一阶段。规范修改单独提交。

1. P1 使用 Tailwind v4、Vite 和 CSS 层收敛主题、字体、控件与动效。集中实现 Button、Select、Input、Switch、ControlRow、AnchoredMenu、ContextMenu、ModalShell、Drawer、Tabs、Tooltip、EmptyState，统一 MotionConfig 与 Sonner。提供开发画廊、静态存量棘轮和运行时几何检查。
2. P2 逐组迁移 Web 真实页面，替换选择器、弹窗、菜单和反馈。统一操作组、播放条和多选条，删除旧样式、旧调用与重复断言，收紧 Web 基线。
3. P3 统一 Android 主题、组件、形状和运动，覆盖封面共享转场，使用 Navigation 3 管理手机与平板的返回栈、滚动恢复和预测返回。更新依赖校验与锁，收紧 Android 基线。
4. P4 固化 JVM Roborazzi 和 Web 几何、浅深主题和动效回归。整理规范，核对指标、合成体验服务与 Dev 包。

## 验收（按 AGENTS.md §3 定级）

- 每阶段运行 `make check`、受影响测试。P1 在组件画廊测布局约束、键盘、焦点、嵌套滚动、空/加载/错误/权限、明暗主题、窄窗、逐帧及减弱动态效果。验证生产包不含画廊，新增违规会被拒绝。
- P2 按 L2 覆盖实际页面、长文本、窄屏、视口边角、滚轮、播放、切页与返回。登录和 OAuth 补手机兜底。触及播放时钟或长列表按要求对比 `make bench-web`。
- P3 在手机和平板验证底栏和侧栏、各入口、阅读与播放、嵌套跳转、返回与手势取消。通过 MotionAssertions 验证可中断、落位和减弱动效。记录旧实现反例。执行 Android 编译、单测、Lint、模拟器定向回归。
- P4 按 L3 跑 `make ci`、`make android-ci`、隔离 PostgreSQL Go 竞态回归、截图差异测试与定向设备回归，按影响面验证隔离容器。对照变更前后统计与验收证据，明确未覆盖范围。
- 初始计数用 Git 跟踪的 Web src 样式行数、TSX 元素起始标签和 Android main Kotlin 调用次数。Web 有 26165 行 CSS、108 个 select、40 个 dialog，Android 有 55 个 tween、7 个 spring、175 个 RoundedCornerShape、71 个 Color 十六进制调用。交付区分集中定义和散落调用。

### 回归入口

- `make check` 校验新旧控件和动效调用，Web 与 Android 的页面例外基线均为空。Web 只在共享 `ModalShell` 内声明原生弹窗，Android 动效、形状和颜色的定义收拢到设计系统。
- `make test-ui` 检查组件与动效，`make audit-ui` 检查页面布局、实际主题与窄屏登录。两项均由本地 CI 和 Web 分片执行。
- `make android-screens` 在 JVM 比对两种设备、两种主题下的七个核心屏幕。基准图与更新方法见 [Android 开发说明](../../frontend/android/README.md#jvm-视觉回归)。设备上的手势取消和逐帧检查独立保留。

## git grep 旧断言清理清单

- `git grep -nE 'selectOption\(|combobox|option:checked|HTMLSelectElement|toHaveValue' -- frontend/web/tests` 逐项核对选择、提交、可见文案和禁用断言。检查设置分类、歌单、批量核对、播放音质、书架、播客和管理。
- `git grep -nE 'openModalDialog|dialog\[|showModal|close-dialog|dialog-title|tooltip|contextmenu|toast' -- frontend/web` 核对模态焦点、Esc、未保存确认、背景锁、触发点、提示时序和操作结果。
- `git grep -nE 'MotionAssertions|nav-mine|nav-assistant|assertIsSelected|navigationDepth|predictiveBack|onBackPressed|SharedTransitionLayout' -- frontend/android/app/src` 核对原生导航、播放、书架、阅读、助手、返回栈和运动断言。更新 JVM、设备测试与截图。
- `git grep -nE 'RoundedCornerShape|Color\(0x|tween\(|spring\(' -- frontend/android/app/src/main` 核对语义用途。同步搜索契约、工作流与开发脚本中的旧入口、测试名和路径。

## 风险与回滚

全局规则可能改变旧页面优先级。按层隔离，分批核对。保留真实失败断言，检查棘轮不能以新增抵消删除。弹窗嵌套、键盘选择、返回栈所有权和共享转场分别设回归。Navigation 3 若发生无法解决的 Kotlin 或 Compose BOM 编译阻塞，暂停报告具体错误，不降级。按阶段逆序撤销独立提交并同步还原锁文件和基线。隔离实例使用独立数据卷和端口。
