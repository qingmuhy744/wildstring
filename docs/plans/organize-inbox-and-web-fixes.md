状态：已实施

# 统一「整理」工作台收口、书架待确认提醒与 5 项 Web UX 审计修复（Batch 1）

## 目标

1. 解决「书的待确认文件藏在管理中心 4 层深处」且「整理入口仍放在『我的音乐』分组下」的信息架构问题：
   - 将 **「整理」**（及 **「助手」**）归入独立 **「工作台」** 分组，移出「我的音乐」；
   - 在「整理」中新增 **「待确认文件」** 标签（仅 `owner` / `librarian` 可见），将原本深埋在设置中的 **书库扫描待确认队列**（`BookIntakeQueue`）与 **音乐自动入库待确认队列**（`IntakePanel`）整合进统一收件箱；
   - 在 **「书架」** 顶部增加克制的条件提醒横幅：存在待确认文件时一键直达「整理 → 待确认文件（书库）」。
2. 一并修复全仓只读审计已核实的 **5 项 Web 端问题（W1–W5）**（仅本批次改动范围；Android P1 问题在后续 Batch 2 单列处理）。

## 不碰的边界

- **不修改 `AGENTS.md` 与 `DESIGN.md`**；不改写历史文档与 `.env*`，不触碰 `./runtime/local-test` 数据，不执行 `git commit` 或 `git push`。
- **不删除管理中心现有入口**：保留 `book-libraries-admin.tsx` 中的 `<BookIntakeQueue />` 与 `management.tsx` 中的 `<IntakePanel />` 及既有测试路径。
- **遵循新品牌与命名约定**：继续使用「撒野 / 助手 / 撒野助手 / 整理 / 待确认 / 曲库检查」，不恢复「野弦」或「音乐助手」，不改动 `nav.organize` / `views.drafts` / `views.tasks` 的已有按钮文本以免破坏既有选择器。
- **暂不修改 Android / iOS / macOS 原生代码**（Android 的 2 项 P1 修复单列在 Batch 2）。

## 方案

### Part A — 统一「整理」工作台收口与「书架」待确认提醒

#### 1. 后端：`GET /api/v1/book-libraries` 增加待确认文件计数
- **改动文件**：`backend/src/wildstring/books/router.py`、`contracts/bookshelf.md`、后端测试（如 `backend/tests/test_bookshelf.py`）。
- 当调用者 `user["profile"] in ("owner", "librarian")`（即具备 `books:manage_libraries` 能力）时，利用现有索引 `book_scan_skipped_files(library_id, status, book_id)` 附带查询每个可见书库的 `pending_skipped_count`（只统计 `status='pending'`）；`editor` 与 `listener` 不返回该字段。
- `contracts/bookshelf.md` 同步补充 `pending_skipped_count` 字段说明（仅具备 `books:manage_libraries` 权限的 `owner` 和 `librarian` 返回）。
- 新增后端单元测试，覆盖 `owner` / `librarian` 准确收到 `pending_skipped_count`（`ignored` / `absorbed_description` / `imported_ebook` 不计入）以及 `editor` / `listener` 不暴露该字段。

#### 2. Web 侧栏分组重组
- **改动文件**：`frontend/web/src/library.tsx`、`frontend/web/src/locales/zh-CN.json`、`frontend/web/src/locales/en.json`。
- 将侧栏 `<nav aria-label={t('nav.main')} className="sidebar-navigation">` 整理为清晰三组：
  - **发现**（`nav.discoverGroup`）：`discover`（推荐）、`podcasts`（播客）、`books`（书架）；
  - **工作台**（`nav.workspace` = `"工作台"` / `"Workspace"`）：`assistant`（助手）、`整理`（`nav.organize`）；
  - **我的音乐**（`nav.library`）：`tracks`、`albums`、`artists`、`playlists`、`favorites`、`listening`、`offline`。
- 手机顶部 `<select className="mobile-section">` 过滤 `'intake'` 与 `'tasks'`，统归 `'drafts'` 显示为 `t('nav.organize')`（「整理」）。
- 保留 `nav.organize`（「整理」）、`views.drafts`（「待确认」）、`views.tasks`（「曲库检查」），新增 `views.intake`（`"待确认文件"` / `"Pending Files"`）。

#### 3. 「整理」三标签整合与统一入库待确认队列
- **改动文件**：`frontend/web/src/library.tsx`、`frontend/web/src/intake-panel.tsx`、新建 `frontend/web/src/organize-intake.tsx`、`frontend/web/src/locales/zh-CN.json`、`frontend/web/src/locales/en.json`、相应样式（`workspace.css` / `book-intake.css`）。
- **视图路由与标签**：
  - `View` 联合类型加入 `'intake'`，`organizing = view === 'drafts' || view === 'intake' || view === 'tasks'`；
  - `openOrganize(target, options?)` 支持 `'drafts' | 'intake' | 'tasks'`，并可传入可选跳转上下文（`scope?: 'books' | 'music'`、`bookLibraryId?: string`）；
  - 仅 `canImport`（`owner` 或 `librarian`）在「整理」标签栏中看到：`待确认`、`待确认文件`、`曲库检查`；`editor` 与 `listener` 只看到 `待确认`、`曲库检查`（若非授权账号状态落到 `'intake'`，自动回退到 `'drafts'` 或展示冷静权限提示）。
- **`IntakePanel` 复用改造（`frontend/web/src/intake-panel.tsx`）**：
  - 新增可选参数 `showSettings?: boolean`（默认 `true`，保持 `management.tsx` 原样与管理测试兼容）和可选回调 `onTotalChange?: (total: number) => void`（上报音乐待确认队列条目数，供统一收件箱切换徽标计数使用）。
  - 在「整理 → 待确认文件」中传 `showSettings={false}`，隐藏自动入库参数表单，仅展示待确认条目队列，并提供紧凑的「自动入库设置 ↗」按钮跳往管理中心音乐入库页。
- **统一收件箱组件 `<OrganizeIntake />`（`frontend/web/src/organize-intake.tsx`）**：
  - 顶部提供紧凑媒体范围切换：**书库** 与 **音乐**，各自带 `tabular-nums` (`tnum`) 待处理总数；初始优先采纳外部传入的 `initialScope`，否则在两者都有数时优先展示待处理数 `> 0` 的一侧（若均 `> 0` 或均为 `0`，默认书库或保持清晰切换）。
  - **书库待确认视图**：请求 `GET /api/v1/book-libraries`，过滤出本地书库（`storage_backend !== 'gdrive'`）。多个本地书库时提供紧凑 `<select>` 显示 `书库名 (待确认数)`，默认选中外部传入的 `initialBookLibraryId` 或第一个 `pending_skipped_count > 0` 的本地书库；直接复用 `<BookIntakeQueue libraryId={...} onResolved={...} />`，处置后刷新书库计数与上层状态。若无本地书库则展示冷静空态（`owner` 提供前往「管理中心 → 书库」的按钮，`librarian` 展示清晰说明）。
  - **音乐待确认视图**：请求 `GET /api/v1/libraries` 检查当前或可见本地音乐库（`storage_backend !== 'gdrive'`）。存在可用本地音乐库时渲染 `<IntakePanel showSettings={false} ... />`；零音乐库或当前选中 Google Drive 库时，展示冷静空态/说明（`owner` 可直接跳转「管理中心 → 音乐库 / 入库」），不触发无意义的 `/manage/intake/items` 报错。

#### 4. 「书架」顶部静默条件横幅
- **改动文件**：`frontend/web/src/bookshelf.tsx`、`frontend/web/src/library.tsx`、`locales/*.json`。
- `Bookshelf` 中的 `Library` 类型补充 `pending_skipped_count?: number`，`Bookshelf` Props 补充 `onOpenBookIntake?: (libraryId?: string) => void`。
- 仅在 `!selected && canManage`（且为 `owner` / `librarian`，即 `canUpload || libraries.some((l) => typeof l.pending_skipped_count === 'number')` 且计算得到的 `pendingCount > 0`）时显示：
  - 选中特定本地书库：取该库的 `pending_skipped_count ?? 0`；选中「全部书库」：汇总全部可见本地书库（`storage_backend !== 'gdrive'`）的 `pending_skipped_count`；
  - `pendingCount > 0` 时在书架顶部渲染一条克制横幅（沿用 `.bookshelf-banner.bookshelf-banner-notice`）：简洁文案 + 等宽数字数量（如「有 {{count}} 个扫描跳过的待确认文件」），右侧提供「去处理」按钮，点击调用 `onOpenBookIntake(targetLibraryId)` 直达「整理 → 待确认文件（书库）」并选中对应书库。
  - `pendingCount === 0` 或非管理角色时完全不渲染。

---

### Part B — 5 项已核实 Web 审计修复（W1–W5）

#### W1（P1）Web 播客详情迟到响应竞态与失败页内重试
- **文件**：`frontend/web/src/podcasts.tsx`、`locales/*.json`（如需新增错误/重试文案）。
- 为 `openDetail` 与 `openById` 建立统一的请求序号 `detailRequestSeqRef` 与 `AbortController` `detailAbortRef`：发起新请求、点击返回或组件卸载时中止在途请求并递增序号；迟到成功响应或中止错误不得写回已切换/已返回的状态。
- `visibilitychange` 自动刷新（`podcasts.tsx:502-523`）同样绑定 `AbortController` 并校验返回时当前选中节目 ID 未变化。
- 增加 `detailError` 状态：详情请求失败时不在 3 秒 toast 消失后落入「暂无单集」空态，而在详情单集区显示 `role="alert"` 的平静错误信息（原因 + 下一步）及「重试」按钮重新请求当前节目。

#### W2（P1）Web 电子书上传可写目标预判
- **文件**：`frontend/web/src/bookshelf.tsx`、`locales/*.json`。
- 参照后端 `books/content.py:722-777` 与 `books/router.py:137-143` 规则：
  - 对 `POST /books/upload`（新建书目上传）：
    - 定义 `isLibraryUploadWritable(library)`：Google Drive 库看 `library.ebook_upload_enabled === true`，本地库看 `library.storage_mode === 'copy'`（注意 `gdrive` 库的 `storage_mode` 默认也可能是 `'copy'`，须以 `storage_backend === 'gdrive'` 优先看 `ebook_upload_enabled === true`）。
    - 计算实际写入目标：`selectedWritable = selection && isLibraryUploadWritable(selection)`；当选中「全部书库」（`!selection`）或选中本地 `hardlink` 库时，查找可用本地副本书库 `fallbackLocalCopy = libraries.find((lib) => lib.storage_backend !== 'gdrive' && lib.storage_mode === 'copy')`；若仍无，则仅 `owner` 允许依赖后端 `default_upload_library` 自动创建默认本地书库。
    - 仅当 `canUploadToAnyTarget = Boolean(selectedWritable || fallbackLocalCopy || owner)` 时允许点击上传选择文件（若当前选中 `hardlink` 库但用户有其他本地 `copy` 库，`uploadEbookFile` 显式传入 `fallbackLocalCopy.id` 或与现有省略逻辑保持后端一致落入第一个可用本地副本书库，并在上传完成后切换到目标库或清除原非副本书库筛选，避免上传的新书在原 `hardlink` 筛选下“消失”）。
    - 当 `canUpload && !canUploadToAnyTarget`（例如仅有 `hardlink` 或非所有者可见的 `gdrive` 书库权限的 `librarian`）时，禁用上传按钮并给出平静可读提示（说明需要所有者创建或授权本地副本书库），不再让用户选完文件再固定 403。
  - 对书目详情页的「附加电子书」（`POST /books/{id}/ebook`，`bookshelf.tsx:1842`）：核对后端 `attach_ebook` 仅禁止无权或只读/断连的 Drive 书库（本地 `hardlink` 书目允许附加仅托管电子书），确认当前 `selectedLibrary?.ebook_upload_enabled !== false` 判断在无权 Drive 下已对齐，同时当 `selectedLibrary?.storage_backend === 'gdrive' && selectedLibrary?.ebook_upload_enabled === false` 时保持清晰权限说明。

#### W3（P2）零音乐库时「每日推荐」空态收口
- **文件**：`frontend/web/src/discover.tsx`、`frontend/web/src/library.tsx`、`locales/*.json`。
- 在 `Discover` 中基于已加载的音乐库列表 `/libraries`（可在 `library.tsx` 复用或由 `Discover` 加载并随库变更刷新，并接受 `owner: boolean` 与 `onOpenMusicLibraries?: () => void`）：
  - 当音乐库列表加载完成且 `libraries.length === 0` 时，不继续展示必然触发 `409 music_library_required` 的每日推荐刷新按钮、推荐偏好保存表单以及必败的 AI 找歌提交动作，而是渲染平静明确的结构化空态；
  - `owner` 显示「前往管理音乐库」主操作按钮（跳往管理中心创建或配置音乐库）；非 `owner` 显示「请联系所有者创建或授权音乐库」的清晰说明。
  - 当 `libraries.length > 0` 时保留现有完整「每日推荐」与 AI 找歌交互及已有测试选择器。

#### W4（P2）Web「共享当前播放进度」排除播客队列
- **文件**：`frontend/web/src/discover.tsx`、`frontend/web/src/personal-settings.tsx`、`locales/*.json`。
- 复用 `playback-sync.tsx` 中已有的播客单集判定（`episodeId(track.id)`，即 `podcast_ep_` / `track.podcast_id` 检查，按 `playback-sync.tsx` 现有导出函数保持一致）：
  - `canShareMusicQueue = Boolean(player.current) && player.queue.length > 0 && !player.queue.some((track) => episodeId(track.id))`；
  - 保留按钮标题 `t('discoverPage.devices.shareCurrent')`（「共享当前播放进度」），避免破坏既有 Playwright 用例；
  - 当当前播放或队列包含播客单集时禁用该按钮，并在卡片内就地显示一条平静提示，说明当前播放的是播客内容，跨设备续听请使用下方同页的「播客单集接续」设置，不再提交必报 422 的请求。

#### W5（P2）Web 播客底栏与全屏播放器可点回当前节目
- **文件**：`frontend/web/src/player.tsx`、`frontend/web/src/podcast-stage.tsx`、`frontend/web/src/now-playing.tsx`、`frontend/web/src/library.tsx`、`locales/*.json` 及必要 CSS。
- 在 `library.tsx` 提供 `openPodcastShow(podcastId: string)`：先关闭全屏播放器（`setLyricsOpen(false)`）、关闭队列与管理/个人设置遮罩，再设置目标播客（注意即使用户当前已在 `podcasts` 视图浏览另一个节目或同一 `focusPodcastId`，也要确保 `onFocusHandled` 后再次触发能稳定重新聚焦到该 `podcastId`）并切至 `'podcasts'` 视图。
- `library.tsx` 将 `onOpenPodcast={openPodcastShow}` 传入 `<PlayerBar />` 与 `<NowPlaying />`，再由 `<NowPlaying />` 传入 `<PodcastStage />`。
- 在 `player.tsx:2129-2131`：当 `current?.podcast_id && onOpenPodcast` 时，用 `.now-playing-link` 按钮渲染当前播客节目名（视觉对齐音乐曲目的艺人/专辑链接，具备清晰 `aria-label` 与聚焦态），点击打开当前节目详情。
- 在 `podcast-stage.tsx`：禁止在 `Radio` 封面 `<button>` 内嵌套 `<button>`（避免无障碍违规）；将 `.newspaper-byline`（`podcast-stage.tsx:508`）等独立位置的当前节目名称改造为语义化可点击按钮（或在不嵌套的前提下补齐安全跳转入口），点击后自动收起全屏播放台并打开对应节目详情。

---

## 验收（按 AGENTS.md §3 定级：L2）

1. **静态与代码检查**：
   - 核查所有修改涉及的 `git grep` 引用与 i18n 键值对齐（覆盖既有与新增测试）；
   - 运行 `make check` 全部检查通过；
   - 在当前工作区原地运行 `make build-web` 更新 `frontend/web/dist`。
2. **后端自动化测试**：
   - 运行受影响后端测试（含 `backend/tests/test_bookshelf.py`、推荐、播客与播放状态相关测试），新增并验证 `GET /api/v1/book-libraries` 对 `owner` / `librarian` 与 `editor` / `listener` 返回 `pending_skipped_count` 的边界。
3. **Web 端到端与手机兜底（Playwright）**：
   - 新增/更新 Playwright 专项覆盖：
     - 侧栏分组调整（「工作台」包含「助手」与「整理」）与「整理 → 待确认文件」书库/音乐切换；
     - 「书架」待确认文件横幅出现条件（有待确认时显示并点击直达目标书库、数量为 0 或非管理角色不显示）；
     - 播客详情迟到响应不撤销返回/切换，加载失败展示页内报错与重试按钮并可成功重试；
     - 无可写副本书库的 `librarian` 在书架看到上传禁用态与明确说明（不弹选择框撞 403）；
     - 零音乐库账号打开「推荐 → 每日推荐」展示空态（所有者/非所有者文案分化）；
     - 播放播客时「个人设置 → 下载与接续」禁用「共享当前播放进度」并提示播客接续设置；
     - 播客播放期间点击底栏节目名与全屏播客舞台节目入口均能收起全屏并打开对应播客节目详情。
   - 跑通 `make test-affected` 以及 `library-navigation` / `bookshelf` / `podcasts` / `recommendations-unified` / `playback-sync` / `completion` / `agent-platform` / `management` 等受影响 spec（含桌面与 `mobile` 兜底）。
4. **视觉验收（必做）**：
   - 对所有受影响界面分别在 **桌面 `1360×900`**、**窄桌面 `1024×720`** 与 **手机兜底 `390×844`** 捕获 **浅色 / 深色** 截图并逐张肉眼检查：
     - 侧栏三分组对齐与窄屏高度、无异常换行/截断；
     - 「整理」三标签及「待确认文件（书库/音乐切换、多库选择器、零库空态）」间距与排版；
     - 「书架」待确认文件横幅、「每日推荐」零音乐库空态、「播客详情」失败重试态、「个人设置 → 下载与接续」播客提示、「底栏/全屏播客台」可点节目名样式；
     - 全场景无横向溢出（`scrollWidth <= innerWidth`）、无文本重叠、数字使用 `tabular-nums`。
5. **收尾状态**：
   - 全部验证通过后，将本文件第一行更新为 `状态：已实施`，如实汇报改动清单、实测命令与结果、截图观察结论及未覆盖范围。

## 风险与回滚

- **风险**：侧栏分组调整、按钮文案微调或共享控制按钮禁用逻辑可能影响既有 Playwright 辅助函数 `helpers.ts`、`settings-navigation.spec.ts`、`completion.spec.ts`、`playback-sync.spec.ts`、`management.spec.ts`、`bookshelf.spec.ts`。
- **缓解与回滚**：先保留 `整理 / 待确认 / 曲库检查 / 共享当前播放进度` 等既有可达标识与 `Management` 内 `IntakePanel` 默认行为，只增量扩展；改造前用 `git grep` 反查并同步相关测试；工作区保持未提交状态，可按文件独立回退。
