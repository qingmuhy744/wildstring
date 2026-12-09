状态：已实施

# 全站 12 个主页面桌面统一单行顶栏规范（Batch 3 / 方案 2）

## 目标

彻底解决 Web 桌面端切侧栏主页面时「标题上下跳、播客标题字号偏小、书架/助手页头与通知铃铛 🔔 错位、通知铃铛随内容限宽左右上下乱跳、按钮高度不统一、音乐页双层占高」的问题：
1. **统一全部 12 个主页面的桌面顶部基准**（发现分组：推荐、播客、书架；工作台分组：助手、整理；我的音乐分组：全部歌曲、专辑、艺人、歌单、我喜欢、收听记录，以及离线音乐）——顶部起始位置、单行高度、`<h1>` 字号排版与右上角 🔔 坐标全部锁定同一网格基线，切页零跳动。
2. **统一音乐 6 个主列表页顶栏（方案 2）**：桌面宽屏下将音乐主列表页的 `<h1>` + 统计与 `[音乐库切换] [搜索框] [🔔]` 合并进同一行，多露出列表首屏内容；窄桌面优雅换行不挤压，专辑/艺人/歌单二级详情页与手机端（`<= 760px`）保持各自清晰结构。

## 不碰的边界

- **不修改 `AGENTS.md`、`DESIGN.md`、`.env*`、`runtime/local-test`**；不修改 `backend/` 及 Android / iOS / macOS 原生代码；不执行 `git commit` 或 `git push`，保留工作区已有未提交改动。
- **不破坏手机端兜底布局（`<= 760px`）**：继续保持移动端品牌 + 退出 + `<select class="mobile-section">` + 搜索/铃铛布局与零横向溢出。
- **单页严格只有一个主 `<h1>`**：绝不在 DOM 中同时渲染隐藏或重复的 `<h1>`。

## 方案

### 1. 统一全站桌面顶部几何基准（`@media (min-width: 761px)`）
- **改动文件**：`frontend/web/src/style.css`、`frontend/web/src/workspace.css`、`frontend/web/src/bookshelf.css`、`frontend/web/src/podcasts.css`、`frontend/web/src/browse.css`、`frontend/web/src/recommendations.css`、`frontend/web/src/completion.css`、`frontend/web/src/music-libraries.css`、`frontend/web/src/podcasts.tsx`、`frontend/web/tests/music-libraries.spec.ts`。
- **统一基准变量与顶部起点**：
  - 在桌面端 `<main class="library">` 上定义统一顶栏规范变量：
    - `--shell-top-pad: 20px;`（`padding-top: var(--shell-top-pad)`，替代原先音乐/整理 `30px` 与助手特例 `10px` 的割裂）；
    - `--shell-header-height: 44px;`（单行顶栏固定基准高度与垂直中线）。
  - 彻底清零所有顶层页面首行容器的额外上边距/上内边距：
    - 移除 `bookshelf.css:4-6` `.bookshelf.workspace-page { margin-top: 12px }`（解决当前书架页头比 🔔 低 `12px` 的明显错位）；
    - 移除 `workspace.css:697-705` 对 `.assistant-page` 单独开的 `padding-top: 10px` 与 `margin-top: 8px` 特例；
    - 统一清除 `podcasts.css`（`.library > .podcasts-page` 顶部 padding）、`completion-page` 与其他顶层页容器的多余顶距，确保全站 12 个主页面桌面端均精确起于同一 `y = 20px`。
- **固定右上角 🔔 坐标（全站切页零跳动）**：
  - `<main class="library">` 在桌面端保持 `position: relative`；
  - 移除 `workspace.css:23-31` 中针对 `.completion-page`（`1080px`）、`.podcasts-page`（`1280px`）和 `.assistant-page`（`10px`）调整 🔔 `top` / `right` 的特例；
  - 非音乐页 `.library-context > .topbar-context` 统一固定在 `top: var(--shell-top-pad); right: var(--library-gutter); height: var(--shell-header-height); display: flex; align-items: center; z-index: 50;`；
  - 所有非音乐页首行标题容器（`.assistant-page .workspace-heading`、`.organize-heading`、`.bookshelf-heading`、`.book-detail-topbar`、`.podcasts-header`、`.discovery-hero`、`.offline-page > h1`）均设为 `min-height: var(--shell-header-height); display: flex; align-items: center;` 并预留 `padding-right: 56px`（防止右侧操作按钮触碰 `42px` 🔔）。注意在存在限宽居中容器（如 `.completion-page` `max-width: 1080px` 或 `.podcasts-page` `max-width: 1280px`）超宽视口时，也需确保通知铃铛位置固定于 `right: var(--library-gutter)` 且与页面标题行同高不挡内容（若页头右侧有按钮贴右边缘，必要时确保其右边安全留白或跟随同一对齐参照，切勿左右跳跃）。
- **统一主标题排版与页头操作按钮质感**：
  - 全部 12 个主页面主标题统一使用一致的展示排版：`font-family: var(--font-display); font-size: 28px; font-weight: 600; letter-spacing: -0.8px; line-height: 1.2; margin: 0;`；
  - 将 `frontend/web/src/podcasts.tsx` 顶层主列表视图的 `<h2>{t('podcasts.title')}</h2>` 升级为 `<h1>{t('podcasts.title')}</h1>`（出版方页与二级详情仍用 `<h2>` 保持语义层级），同步更新 `frontend/web/tests/music-libraries.spec.ts:70` 为 `level: 1`；
  - 统一桌面端页头右侧按钮（书架「批量管理 / 上传电子书」、助手「刷新 / 新对话」、播客操作按钮等）高度至 `36px–38px` 并在 `44px` 行内严格垂直居中对齐，保持圆角与间距协调；
  - 核查助手页在统一 `padding-top: 20px` 后，桌面 `1360×900` 下 `.assistant-messages` 可视高度维持 `>= 520px`，无外层纵向滚动条、无横向溢出。

### 2. 音乐 6 个主列表页合并进统一单行顶栏（方案 2）
- **改动文件**：`frontend/web/src/library.tsx`、`frontend/web/src/style.css`、`frontend/web/src/browse.css`、`frontend/web/src/music-libraries.css`。
- **区分音乐主列表页 vs 二级详情页**：
  - 在 `library.tsx` 定义：`isMusicOverview = !specialView && !album && !selectedArtist && !playlist`（准确覆盖「我的音乐」全部 6 个主视图：`tracks`、`albums`、`artists`、`playlists`、`favorites`、`listening`）。
  - **当 `isMusicOverview` 为真时**：
    - 将 `<div className="topbar-heading">`（含 `<h1>{title}</h1>`、可选 `subtitle` 与 `.collection-stat`）直接放入 `<header className="topbar topbar-music-overview">` 左侧，与右侧 `.topbar-actions`（`LibrarySwitcher` + `.search` + 🔔）同处一栏；
    - 同步隐藏/不渲染下方重复的 `<section className="collection-heading">`，保证整页有且仅有 **1 个 `<h1>`**，且曲目/专辑/艺人网格首屏上提；
    - **宽桌面（`>= 1060px`）**：`topbar-music-overview` 单行对齐，左侧 `<h1>` + 统计与右侧 `[音乐库切换] [搜索框] [🔔]` 均在 `44px` 垂直中线上，`<h1>` 与 🔔 坐标与非音乐页完全对齐（误差 `<= 2px`）；
    - **窄桌面（`761px–1059px`）**：允许 `.topbar-music-overview` 优雅换行（首行保持 `<h1>` + 统计与右上角 🔔，`LibrarySwitcher` + `.search` 自然折到第二行并左对齐），避免搜索框宽度被挤压破版，同时 🔔 仍稳稳钉住右上角不偏移；
    - **手机端（`<= 760px`）**：保持现有顶栏（移动品牌+退出 → 切页 `<select>` → 搜索/切库 + 🔔），并将 `.topbar-heading` 排在操作区下方，保证小屏视觉顺序自然且无横向溢出。
  - **当进入音乐二级详情页（`album || selectedArtist || playlist`）时**：
    - `.topbar` 保持 `top: 20px` 与统一 `44px` 高度（🔔 坐标依然不变）；
    - 下方保留原有的 `<section className="collection-heading album-heading">` 呈现 `← 返回`、封面、标题、副标题与曲目统计，不挤压大标题与封面展示。

## 验收（按 AGENTS.md §3 定级：L2）

1. **Playwright 几何对齐与跨页回归测试**：
   - 在 `frontend/web/tests/mobile-title-and-errors.spec.ts`（或新增专项测试）覆盖 `1360×900` 桌面端遍历检查全部 12 个主页面（推荐、播客、书架、助手、整理、离线音乐、全部歌曲、专辑、艺人、歌单、我喜欢、收听记录）：
     - 每页恰好有 `1` 个可见 `<h1>`（无隐藏重复 `<h1>`）；
     - 通知铃铛 🔔 的 `boundingBox()` `x` / `y` 坐标在 12 个页面间保持一致（误差 `<= 2px`）；
     - 各页主标题 `<h1>` 顶部 `y` 坐标与行内垂直中线一致（误差 `<= 2px`），且页头右侧按钮与 🔔 垂直居中对齐、零重叠；
     - 在 `1024×720` 窄桌面下检查音乐主列表页与非音乐页无挤压、无重叠、无横向溢出，助手页 `.assistant-messages` 在 `1360×900` 高度 `>= 520px` 且无整页纵向滚动；
     - 验证专辑/艺人/歌单详情页与书目/播客详情页展示和返回正常、通知弹层完整展开；
     - 验证手机 `390×844` 兜底路径无横向溢出且功能完整。
   - 同步更新 `frontend/web/tests/music-libraries.spec.ts:70` 并跑通 `make test-affected`（桌面 + `mobile` 兜底）及相关专项（`mobile-title-and-errors`、`music-libraries`、`bookshelf`、`bookshelf-batch`、`podcast-publishers`、`podcast-opml`、`podcast-search`、`agent-platform`、`organize-inbox-and-web-fixes`、`ui-design-standards`）。
2. **视觉验收（必做）**：
   - 在 `1360×900`、`1024×720`、`390×844` 实拍并逐张查看浅深主题截图，至少覆盖：书架、助手、整理、播客、推荐、全部歌曲、窄桌面全部歌曲换行态、专辑详情页及通知弹层展开态。
3. **构建与收尾**：
   - 在工作区原地运行 `make build-web` 更新 `frontend/web/dist`；
   - 将本方案首行更新为 `状态：已实施`，并复跑 `make check` 与 `git diff --check` 全部通过。

## 风险与回滚

- **风险**：取消非音乐页 `.library-context` 中 🔔 的居中对齐跟随后，超宽屏下部分居中内容（如推荐 1080px / 播客 1280px）最右边缘和固定于 `right: var(--library-gutter)` 的 🔔 距离关系需保持协调；此外窄桌面（`761px–1059px`）音乐页搜索框与库切换器换行时不能与右上角固定元素冲突。
- **缓解与回滚**：在 CSS 中使用清晰的 Flex/Grid 规则处理音乐页窄桌面换行（🔔 作为动作区末项留位或靠右），并通过 `1360×900` 和 `1024×720` 自动化坐标断言 + 逐张截图核验；全部修改留在工作区未提交状态，可随时按文件回退。
