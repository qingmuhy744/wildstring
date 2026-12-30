# WildString 工作约定

## 1. 定位与文档

- 撒野是 AI 原生的自托管音乐与播客播放器，使用 Go、PostgreSQL、Web 与 Android。原生 macOS 和 iOS 客户端暂时归档。动手前读[产品范围](docs/product/scope.md)、[设计总纲](DESIGN.md)和受影响的契约。先核对实现，再区分已实现、实测通过和仍待验证的部分。
- **1.0 前直接替换**。允许不兼容变更，清理旧入口、别名和行为分支，同步调用方、契约、测试和升级说明。为用户已有数据保留必要迁移。删除或改名时用 `git grep` 搜索文档、断言、构建脚本和链接。
- 本文件负责协作与验收。[设计总纲](DESIGN.md)提供界面原则和专题索引，设计值以链接指向的实现为准。[开发文档](docs/development.md)提供环境与运维入口。命令以 [Makefile](Makefile) 为准，schema 以服务端代码为准。文档冲突时按用户要求与实际实现核实，只把尚未决定的产品问题交给用户。
- 修改 `AGENTS.md` 或 `DESIGN.md` 前说明原因，用独立的规范提交与功能实现分开，提交说明和交付汇报都要写清原因。新增或调整 MCP 工具、草案、Prompt 或 Resource 前先按 [MCP 设计规范](docs/architecture/mcp-design.md)完成准入评审，同步相关契约。
- 跨文件重构、批量机械修改和需要反复测试的工作先在 `docs/plans/<主题>.md` 落计划，遵循[模板和状态](docs/plans/README.md)。只在用户显式点名时交给外部 agent。执行前列出受产品规则变化影响的测试与旧断言。
- **计划随 PR 清理**。交付到默认分支的同一条 PR 删除对应活动计划。长期有效的结论先写入契约、规范或发布说明。仍有工作时只保留在研部分和依赖。[文档检查](scripts/check_docs.py)拦截已交付副本和送入主线的已实施副本。历史用 Git 查询，需要引用时链接不可变提交。现行文档直接描述行为。专项方案、阶段性设计和审计报告在首行维护状态，避免把临时批次细节写入长期规范。
- 发版时同步两份 README 的版本入口、产品范围的「当前状态」、CHANGELOG、`docs/releases/` 中的对应版本和各端构建配置、构建号与锁文件。

## 2. 设计与界面原则

**先用样稿对齐。** 交互改版、需要权衡多个方案或调整跨端布局时，先做零副作用的单文件 HTML 样稿或对比页。使用合成内容，提供可触发的关键状态，列出需要决定的差异。用户选定后复用正式组件一次落地。已确认的样稿和定稿直接沿用。修复明确缺陷按复现路径处理。

- 先读[专题索引](DESIGN.md#专题索引)。Web 用 [src/ui](frontend/web/src/ui/)，Android 用 [ui/designsystem](frontend/android/app/src/main/java/com/wildstring/app/ui/designsystem/)。按[代码入口](DESIGN.md#设计值从哪里读)查色彩、字号、形状、间距、时序和断点。新增样式角色先更新集中定义。
- 保留一个清晰的主任务，去掉重复说明与装饰。按钮用容器和明确间距，图标做光学校正，计数使用等宽数字。考虑长文本、缺图、窄窗、大字号与键盘。满足[无障碍底线](DESIGN.md#无障碍底线)及[边界状态](DESIGN.md#边界状态)。
- 保持语义结构、单一数据源和清晰组件边界。用户、读屏、自动化及 MCP 客户端看到一致的业务状态。文案、国际化键、结构或接口变化都要同步反查相关测试，断言角色、操作结果与业务状态。

## 3. 验收分级

选择覆盖影响面的最高级别。先用自动化确认行为和几何，再把人工注意力放在需要判断的视觉变化上。交付说明级别、实际命令、结果、复核范围和缺口。

| 级别 | 适用范围 | 必做 |
| --- | --- | --- |
| L0 | 文档、注释、无行为与界面变化的重构 | `make check`。改工具或文档检查时加 `make test-tools`。 |
| L1 | 单页小修、文案、交互或复用现有原语，布局结构不变 | `make check-fast`、`make test-affected-desktop`，Web 加 `make test-ui`，Android 加 `make android-screenshots`（`:app:verifyRoborazziDebug`）。适用门禁通过即可，无需每次人工逐图复查。 |
| L2 | 新页面、布局结构、共享组件、设计令牌、导航或播放器交互 | 按第 2 节先对齐样稿，执行 L1。Web 加 `make audit-ui` 和几何断言，Android 核对 Roborazzi 像素差异。人工只复核本次新增或变化页的 1–2 张关键截图，或报警差异图。走通相关操作、返回与异常恢复。 |
| L3 | 跨端、依赖升级或发布 | 执行适用的 L2 项和完整 `make ci`。按影响面加 `make android-ci`、`make go-test-pg GO_TEST_FLAGS='-count=1 -race'`、容器构建及冒烟、镜像增量核验和真机或模拟器抽检。发版另遵守[发布流程](docs/releasing.md)。 |

### 按风险补测

- 共享规则先 `git grep` 找调用面。Web 自动化覆盖常规和窄桌面、浅深主题、长文案、加载、空、错误与权限不足。手机浏览器重点补登录与 MCP OAuth 授权。浏览器使用隔离合成曲库。Web 视觉附件见 `browser-visual-ui` 和 `browser-visual-evidence`，Android 的失败差异图见 `android-roborazzi-diffs`。差异必须定位，确认设计变化后才能更新基准。
- 涉及转场、进出或尺寸动画时，按[连续性检查](docs/design/motion.md#连续性检查)逐帧验证边缘、热区、中断和落位。减弱动效应一帧到位。Android 使用 `MotionAssertions`。修复回归时先在旧实现上证明判据可以捕获故障。说明测量对象和无法覆盖的路径。
- 修改 Web 弹窗时用真实滚轮验证短长正文、边界、标题、关闭键、底栏、遮罩、嵌套关闭和焦点恢复，复用[弹窗用例](frontend/web/tests/ui-kit.audit.ts)。修改播放时钟、进度、长列表或暂停上报时，运行 `make bench-web` 对比同一合成场景的重复写入、长任务和渲染行数。投放、接续和离线另走对应路径。
- JVM 截图验证静态布局。系统手势、输入法、手写、媒体服务和真实设备性能需对应环境验证。无法执行时明确缺口，不以局部通过推断全站通过。

### 代码即规范与测试金字塔

1. 由类型系统、接口契约、`check_ui_tokens.py` 棘轮、`assertLayoutInvariants` 与 Roborazzi 守住可执行的规则。规则变化时改实现和断言，不在文档重复粘贴参数，不靠放宽阈值消除失败。
2. 新增用例先描述它能捕获的具体故障。纯逻辑优先用快速 Go、Node、JVM 单测。数据一致性、授权和事务走隔离集成测试。视觉状态走 `test-ui`、`audit-ui` 或 Roborazzi。跨端主链路及只有真实浏览器或设备能复现的交互才用重型 Playwright 或模拟器用例。
3. 优先扩展已有用例，相同规则参数化。跨层覆盖要各自防住独立故障，如服务端拒绝越权、客户端失权清理。合并或移除用例前确认权限、重复操作和状态变化仍受保护。

## 4. 环境与命令

- Go 版本以 [go.mod](backend-go/go.mod) 为准，数据库使用 PostgreSQL。Web 用 Node 22 与 npm 锁文件。Android 使用 JDK 21。工具使用 Python 3.12 与 [uv 锁文件](scripts/uv.lock)。本地开发、导入、容器、备份与 TLS 见[开发入口](docs/development.md)。
- 用 `make help` 按任务找命令。`make setup` 初始化依赖与 Git 钩子。Paseo 工作树用 `make env sync`，共享 uv 与 pre-commit 缓存。Go 执行 gofmt、go vet 与测试，脚本执行 Ruff、Bandit 与 pytest。修改依赖同步锁文件和校验清单。
- `make check-fast` 对相对 main 的变更文件运行 hooks，并检查 Go 和 UI 令牌。`make check` 做全仓检查。`make test-affected-desktop` 选择相关后端、工具与桌面浏览器测试，`make test-affected` 还覆盖匹配的手机冒烟。`make go-test-pg` 自动创建并回收隔离 PostgreSQL。无测试 DSN 时 `make go-test` 会提示跳过集成测试。
- `make ui-tokens` 检查静态预算，清除存量后用 `make ui-tokens-tighten` 收紧。`make test-ui` 验组件与交互，`make audit-ui` 验页面和几何。开发服务器的 `/__ui-kit` 可集中检查控件。
- `make android-pr-ci` 覆盖 Debug、单测、截图差异、设备测试编译和 Lint。主线、发布与影响 R8 的构建配置变更执行 `make android-ci`。单独比对用 `make android-screenshots`，确认基准变动后用 `make android-screenshots-record` 并复核 Git 差异。Gradle 升级从官方 Maven 补齐 Linux 变体校验，包括 aapt2。
- 常规 CI 不启动模拟器。保留每周定时回归与 Release 的按改动范围并行设备回归，正式签名 R8 包始终安装冒烟。本地使用 Phone（1080×1920）与 Pad（2560×1600），开启物理键盘 `hw.keyboard = yes`。
- 容器使用 `make docker-build docker-up docker-smoke`。发布前用 `make docker-delta` 比较同架构的压缩层。只有通过主线常规 CI 的目标提交可打标签。

## 5. 数据、AI 与安全

- 导入源（如 `data/`）只读；导入时复制到应用托管曲库，并整理目录与文件名。播放、整理和未来写回只针对托管副本，不移动或修改导入源；用户修正与 AI 建议先存数据库，显式操作才写回副本标签。
- AI 工具与 MCP 操作真实曲目 ID，遵守与普通 API 相同的权限、库授权和校验。模型不可用不应阻断基础播放。
- Docker 数据放入持久卷，默认只监听宿主机回环地址。停止命令不删除数据卷。
- 凭据仅放在未跟踪的 `.env*`、签名密钥文件或 CI secrets 中；不读取其内容用于输出，不打印令牌，不提交本地音乐、运行数据和构建缓存。来源不明的未跟踪文件（工具缓存、草稿、交接文档）先问清归属，不擅自提交或删除。

## 6. 提交与交付

- PR 使用 GitHub 的 Rebase and merge（`gh pr merge --rebase`）。分支落后时先 rebase 到目标分支，等所需检查通过后合入。
- 保留用户已有修改。提交前检查 diff、敏感信息与大文件；推送后核验远程提交和 Actions 结果。
- 提交说明的最后一段不要写 `Co-Authored-By:`。`make setup` 安装的 `commit-msg` 钩子会拒绝这一行。已有历史提交不改写。GitHub 合并或 Dependabot 在服务端补上的 `Co-authored-by` 不经过本机钩子。
