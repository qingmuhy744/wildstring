# DESIGN.md — WildString (撒野)

## 1. Product Overview & Brand Identity

- **Product Name**: WildString (撒野)
- **Tagline**: 个人声音档案 (Personal Sound Archive)
- **Category**: AI-native, self-hosted music & podcast player across Web and Android (native macOS and iOS clients are temporarily archived).
- **Core Value**: A calm, personal, archival listening space for a user's own music collection and subscribed podcasts, paired with a grounded AI music assistant for natural-language track discovery, playlist curation, and metadata organization.
- **体验目标** 首屏能看见内容、当前播放状态和下一步操作。音乐、播客和有声书使用同一套播放结构。书籍正文保留读者自己的排版偏好。

## 2. 界面原则

1. 内容优先。封面保留原图比例，标题靠字重和间距区分。时间、曲号和计数使用等宽数字。次要信息用中性灰。
2. 每个区域保留一个明确主操作。常用控件直接可用，低频与破坏性操作放进更多菜单。完成状态用文字与图标，播放中用图标和进度，避免只靠颜色表达含义。
3. 桌面优先支持鼠标、键盘和窗口缩放。Android 遵守系统导航、触控、返回、焦点和输入法习惯。让同一任务在窄窗顺序展开，在宽窗并排工作。
4. 读取中保留已有内容，首次加载使用等尺寸占位。区分内容为空、未授权、离线、失败和正在重试。身份恢复完成前保持中性加载状态。
5. 选择、搜索结果、滚动位置、队列和播放会话跨窗口变化保留。切换主题或展开详情不重建播放器。

### 布局前先确定任务和边界

- **首屏**。先列出用户进来最想完成的事，通常保留 1–2 个高频动作。首屏若有超过 3 处同等突出的控件或色块，逐项确认其必要性。按任务、使用证据和误触代价排序，保留读屏、键盘和触控所需的入口。
- **按需展开**。与当前内容相关的低频操作就近放到有名称的图标或「更多」里。收起后释放占位，明确保留或清除哪些筛选条件。隐藏输入框时若仍有筛选生效，显示可撤销的状态。收起执行中的任务时，说明它是否继续，并保留查看状态和处理失败的入口。
- **单层导航**。同一窗格内由一层顶栏负责当前任务。手机从浏览进入详情时，用返回、当前标题和本页操作替换全局顶栏。普通详情可保留底部导航与迷你播放器，沉浸阅读和全屏播放让出全局导航空间。平板和 Web 可保留服务于跨区切换的侧栏，避免在详情窗格重复一套全局入口。
- **从最挤的场景倒推**。先用长标题、多位署名、无封面、数量增位、权限变化和大字号中与当前任务相关的组合决定折行与收纳顺序，再回看普通内容。按可用窗口适配，分屏跨断点时允许重新布局，保持当前内容、操作可达性和上下文。窗口与平台规则见 §5.3。

### 内容与操作分区

- 登录后的视觉焦点来自当前内容。专辑用封面，播客用节目图，阅读器用正文和画布。品牌橙用于当前选择与主操作，导航和低频操作保持中性。没有封面时保留原来的占位与可用操作。
- Web 的专辑与节目详情在可用内容宽度达到 840px 时并排显示资料和列表，资料栏占约三分之一，宽度 244–320px，封面随栏宽缩放。较窄窗口用横向紧凑头部。长标题、简介、来源和操作组可换行，短窗口不把较高内容固定在屏幕外。Android 横屏专辑在导航栏外可用宽度达到 760dp 时使用 240–300dp 资料栏，较窄时保持紧凑头部。播客平板保留订阅栏，避免再分出第三栏。
- 外观设置用跟随系统、浅色、深色三个可直接选择的预览。每项保留文字、选中标记和键盘焦点。预览内的封面、列表仅示意主题，不请求私人媒体。快速切换和登录页沿用紧凑控件。

### 连续浏览与辅助信息

- **位置可预期**。切换内容时，播放键、进度、分类入口各自有稳定的位置。空间不足先压缩装饰与空白，给主操作保留完整热区。出现或收起迷你播放器时，列表和提示按实际占用高度避让。
- **内容先行**。封面附近优先显示名称和署名，用较轻的文字说明数量、时长。当前项与指针悬停分开表达。键盘焦点使用可见的轮廓，指针移入图片时只轻微强调封面与标题，不移动内容。
- **分区有主次**。短任务保留原页面，资料和操作按用途分组。大屏把辅助信息留在阅读侧，播放侧维持原有尺寸。小屏一次只处理一个任务，关闭后回到原位。设置列表用间距和局部表面色区分归属，右侧只放必要的简短状态。
- **登录由本人确认**。网页和平板保持密码入口，选中扫码登录后才显示二维码、核对码与返回操作。手机从「我的 → 登录设备」扫码，确认前展示账号、服务器、目标设备、连接方式和核对码。区分本机与其他登录，退出前说明影响范围。拒绝、过期、取消和临时失败各有明确反馈与重试路径。

## 3. 颜色与表面

支持日间、夜间和跟随系统。两端以语义令牌选色。封面、作者图片和书页本身保留内容色。

| 令牌 | 日间 | 夜间 | 用途 |
| --- | --- | --- | --- |
| `--bg` | `#FAFAFA` | `#121212` | 窗口底色 |
| `--surface` | `#FFFFFF` | `#1D1D1D` | 内容面板、弹窗、表单 |
| `--surface-subtle` | `#F2F2F1` | `#292929` | 分组、选中行 |
| `--text` | `#202020` | `#F3F3F3` | 正文与标题 |
| `--muted` | `#656565` | `#B6B6B6` | 作者、时间与次要信息 |
| `--border` | `#E5E5E4` | `#373737` | 必要的细分隔线与封面轮廓 |
| `--accent` | `#AF4525` | `#F39270` | 主操作、进度、焦点和选中图标 |
| `--on-accent` | `#FFF9F5` | `#271A14` | 主操作前景 |
| `--accent-container` | `#FBE8DE` | `#442D24` | 需强调的选中表面 |
| `--on-accent-container` | `#8D351A` | `#FFC8AE` | 选中表面文字 |
| `--success` | `#496332` | `#B2C69A` | 成功 |
| `--warning` | `#80591E` | `#E5BD7C` | 需要注意的状态 |
| `--danger` | `#A64027` | `#F2A392` | 错误和破坏性操作 |

### 3.1 视觉层次

新增布局默认采用 4 的间距步长（Web 用 px，Android 用 dp）。图标与文字、同组操作、不同区块的起始间距分别用 4、8、16，优先沿用所在区域的既有节奏。系统控件内边距、触控区、安全区和光学校正按各自规则处理。字号阶梯见 §4，嵌套圆角见 §7。

列表与分栏优先用间距分组。相邻区块共享背景时，允许一条细分隔线。面板、按钮、封面基础圆角分别为 16、10、8（Web 用 px，Android 用 dp）。主播放键圆形。卡片内避免重复嵌套同级卡片。Web 管理设置卡片内边距为 20px。

### 3.2 透明度与合成

将播放器背景和前景封面分层。背景使用缩小后的图像和主题遮罩，封面、控件与文字保持清晰。暗色封面在夜间用细轮廓分辨边界。无图、降级或对比不足时使用实色。仅在浮层需要表达空间关系时使用轻微模糊，长列表行和正文保持不透明。封面变化时更新一次背景，进度变化只刷新对应控件。

## 4. Typography & Scannable Hierarchy

### Font Stacks
- **Interface and display** use the platform sans-serif family. Reserve custom reading fonts for the book itself.
- **UI & Catalog Sans (`--font-sans`)**:
  `-apple-system, BlinkMacSystemFont, "PingFang SC", "Hiragino Sans GB", "Noto Sans CJK SC", "Inter", system-ui, sans-serif`
  - Used for: Navigation, track lists, buttons, chips, form controls, and settings.
- **Technical & Time Mono (`--font-mono`)**:
  `"SF Mono", "JetBrains Mono", ui-monospace, Menlo, monospace` with `font-variant-numeric: tabular-nums`
  - Used for: Track durations (`3:42`), podcast remaining time (`-33:27`), rank badges (`01`, `02`), playback speed pills (`1.5×`), and audio quality badges (`FLAC · 96kHz`).

### Type Scale
- **Hero / Page Title**: `24px–28px`, `font-weight: 500–600`, `line-height: 1.25`, system sans.
- **Section Heading**: `15px–16px`, `font-weight: 600`, Sans-Serif.
- **Track / Episode Title**: `13px–14px`, `font-weight: 400` (default) / `600` (currently playing), single-line truncated (`text-overflow: ellipsis`).
- **Secondary Metadata (Artist / Album / Date)**: `12px`, `color: var(--muted)`.
- **Recommendation Reason / Tag**: `11px` (`12px` for Chinese), `color: var(--olive)`.
- **Micro Kicker / Table Header**: `11px`, `font-weight: 600`, `letter-spacing: 0.05em`, `color: var(--faint)`.

### 电子书正文

- 正文默认衬线，字号 18（Web 用 px，Android 用 sp），可调 14–24。行高默认 1.7 倍，段距默认 0.5em。章标题用正文的 1.3 倍、半粗体，和正文共用左边界。
- 普通段落首行默认缩进 2 个字宽，可选 0、1、2。标题、列表、引文、已有缩进的段落和分页续段不追加缩进。缩进只影响排版，复制与批注保留原文。
- Android 文字阅读器在排版内提供白纸、暖纸（#F5ECD9）、青灰（#E2EBE6）、夜墨（#222424）和自选纯色。正文按纸色亮度选择字色，选中状态同时用描边和勾号表示。调色不移动阅读位置，不改变 PDF 原页。
- 平板伴读条在阅读区底部居中，最大宽度 420dp。40dp 进度环、章节和时间组成一个入口，点按进入完整播放器调整进度。保留播放暂停与收起，收起后仍能继续听。书页与声音各自保留位置。
- 版心居中。Web 正文最大宽度可选 36、42、48rem，默认 42rem。Android 双侧页边距可选 16、24、36dp，默认 24dp。滚动和分页共用字体、段距与边距，调整后保留当前阅读位置。

---

## 5. Layout, Grid & Spatial Architecture

### 5.1 平台分工与主导航

- 手机底部保留推荐、音乐、电台、书架。顶栏进入个人空间和助手。播放、阅读、搜索、下载和单项编辑在当前内容附近完成。
- 平板沿用内容顺序，在侧栏分开内容与个人工具。宽窗并排提供列表和详情、歌词和打点、资料分组和阅读批注。缩窄后保留选中项及编辑状态。
- Web 和 PWA 集中提供全库管理、批量整理、存储、权限与任务。自定义侧栏顺序优先于默认分组，区分个人设置与服务器管理。不同平台按窗口组织入口，权限始终由服务端判断。
- 全局播放器与导航独立。打开专辑、艺人、歌词和通知时保留正在播放的队列与位置。

- **桌面导航** 常规窗口与 900×720px 窄窗均需可操作。高度不超过 1080px 时导航按钮按可用高度在 28–40px 调整。高度不超过 820px 可隐藏分组小标题，保留所有入口和键盘可达性。
- Web 侧栏同组相邻入口间留 3px，紧凑窗口留 2px。当前页用浅暖色底、同色系图标和加粗文字，悬停只给未选项目轻量中性反馈。键盘焦点用独立的内侧焦点环，移开鼠标后仍能辨认当前位置。
- **Left Sidebar (`228px–240px` fixed)**:
  - Top brand header (`撒野`) + global search trigger (`搜索音乐`, `⌘ K` / `Ctrl + K`).
  - Grouped navigation:
    - `发现`: `推荐`, `播客`, `书架`
    - `我的音乐`: `全部歌曲`, `专辑`, `艺人`, `歌单`, `我喜欢`, `收听记录`, `离线音乐`
    - `工具`: `助手`, `整理`
  - Bottom pinned area: `管理中心` (for managers), `个人设置`, `快捷键 ?` (opens the two-column non-scrolling shortcut help modal with macOS physical key notes where applicable; also linked from Personal Settings → About), compact appearance cycle toggle + `退出 ↗`.
- **Web 与 PWA 个人设置和管理中心** 从侧栏直接进入上次访问的子页，按当前站点和账号在本机分别记忆。首次进入或子页不可用时，个人设置显示「账号与安全」，管理中心显示「概览」或首个有权访问的分类。通知、书库、曲库及授权回调指定的目标优先。宽度大于 760px 时在左侧切换分类，其他宽度在顶部下拉选择。切换分类或子页时返回入口与分类控件保持原位，浏览器历史只保留本次进入的一条记录，返回一次回到来处。
- **Web 同行操作**。同一工具栏并排的按钮、选择器和输入框按组统一外框高度和圆角，文字与图标垂直居中。页面主操作采用 44px，紧凑筛选采用 40px。纯图标热区和行内文本链接单独处理。组内同级控件保持一致间距，空间不足按组换行。
- **Web 歌曲列表** 的右键菜单与行尾更多操作共用动作、授权和选择范围。鼠标右键、触控板双指点击在命中位置打开，靠近窗口边缘时避让。输入框、选中文字与列表外空白保留浏览器菜单。Ctrl 或 ⌘ 单击切换选中，Shift 单击连续选择。多选操作条浮在底部播放器上方，给末行留出可滚动空间，进入和退出多选均保持曲目位置。歌单的整单操作放在更多菜单。
- **Main Content Area (`flex: 1`, `background: var(--bg)`)**:
  - Content max-width `1180px` (`860px` for reading-heavy podcast detail panes), `24px` horizontal padding.
- **Right Inspector & Queue Overlay**:
  - **Right Inspector Drawer (`336px` collapsible)**: Displays synchronized **Lyrics (`歌词`)** alongside the current catalog page without leaving it.
  - **Playback Queue (`播放队列`)**: Opens from the bottom transport bar as a dismissible overlay without shifting or resizing the catalog page behind it (on Web, a fixed right overlay panel over a dismissible scrim).
- **Web 和 PWA 播放条**。使用 `var(--surface)` 和 1px 顶部分隔，常规窗口最小高度 92px，宽度不超过 760px 时最小高度 144px。控件按组换行，系统底部安全区另计。两种运行模式都用 `--player-bar-height` 的实际测量值安排侧栏底边、页面尾部和队列，确保最后一项可滚动至播放条上方。
  - **当前内容**。48×48px 封面、曲名或单集标题，以及可交互的艺人或节目署名。标题与次行间隔 4px，长文字截断，播放按钮不受影响。
  - **播放控制**
    - Music mode: `Shuffle`, `Previous`, `Play/Pause` (`38×38` `--accent` circle), `Next`, `Repeat`.
    - Podcast mode: `Sleep Timer` (`moon` icon), `-15s`, `Play/Pause` (`38×38` `--accent` circle), `+30s`, `Playback Rate Pill` (`1.0×` / `1.5×` bordered capsule).
    - Progress row: Elapsed time (`12:34`), **Buffered Scrubbing Bar** (`5px` track height, `--accent` 28% buffered range, `--accentDeep` played range, `14×14` white thumb with `2px` coral stroke), and Total/Remaining time (`-33:27` for podcasts).
  - **Right controls** include volume, lyrics, queue and output selection. Desktop volume pairs a mute button with a 120px slider and a fixed-width, tabular percentage. Keep the group visible in the bottom bar and fullscreen controls. When space is tight, move the group to a second row within the controls. An unreported device volume reads “—”.

- **Web 与 PWA 全屏音乐**。收藏按钮独占标题行末尾，艺人和专辑共用下一整行。保留多艺人展开入口。切换长短曲名时，封面、收藏、播放键和进度条保持原位。

- **Web 播放进度与音量**：窗口失焦时，仍用主题强调色表示已播放区间与当前音量，保持数值可读。焦点环只表示键盘焦点。保留原生滑杆的键盘与辅助技术语义，强制颜色模式沿用系统控件。暂停与失焦都不等于禁用。

### 5.2 Accessibility Floor

- **Text contrast**: body and metadata text must reach 4.5:1 against the surface it sits on, in both themes. `--accent` is for fills, progress and large icons; accent-coloured text uses `--accent-text`. On `--row-active` use `--muted`, not `--faint`.
- **Type size**: functional text is at least 11px. Chinese body copy, control labels, metadata and state labels are at least 12px; micro kickers and table headers may use 11px.
- **Touch targets**: interactive controls are at least 48×48dp on Android. Visually smaller controls (such as the `32×32` `⋯` button) expand their hit area on touch platforms. Desktop controls are at least 28×28.
- **Focus**: on Web every focusable control shows a 2px `--accent` focus ring with a 2px offset. The ring is never removed without a replacement. For native `<dialog>.showModal()` dialogs on Web, dialogs with a primary text/search input focus `[data-initial-focus]`; read/settings dialogs place programmatic initial focus on `<dialog tabindex="-1">` (suppressing programmatic outline on the non-interactive dialog shell via `dialog[tabindex='-1']:focus { outline: none }`) so pointer opens never flash a focus ring on the close (`×`) button, while closing restores trigger focus and pressing `Tab` highlights interactive controls with the `2px --accent` ring. Android supports touch and external keyboards. Show the focused control, keep it in view, and restore focus when an overlay closes (§5.3 and §6.7).
- **Playback state**: play/pause, favorite, shuffle, repeat and mute expose their current state to assistive technology (`aria-pressed` on Web and `selected` / `stateDescription` on Android). Progress sliders announce elapsed and total time.
- **Colour is never the only signal**: completed episodes keep the checkmark and `已听完`; in-progress episodes keep `剩 N 分钟`; errors keep their text.

### 5.3 Narrow Screens & Native Clients

- **Web breakpoints**: Web is a desktop-first, cross-platform player and management console. The native Android app handles everyday phone browsing, playback and assistant conversations. The shell reflows at `1100px`, `980px`, `760px` and `700px` for split desktop windows, tablets and narrow-screen fallback. Below `760px`, the sidebar collapses and the layout is single-column. Use `1360×900` and narrow desktop reflow as the Web acceptance baseline. At `390px`, check only login and MCP OAuth 2.1 authorization for external AI clients (`mcp-oauth`). Both flows must remain usable without horizontal overflow down to `320px`. Management pages, bulk editors and fullscreen player skins are reviewed against the desktop baseline.
- **Android input** Verify focus movement, activation, search, playback and text entry on Phone (1080×1920) and Pad (2560×1600) with `hw.keyboard = yes`. Keep focus visible when scrolling or dismissing an overlay.
- **Android Phone / Pad**: Classify the current available window as Pad when its shorter dimension is at least `600dp`; smaller split windows and folded foldables use Phone. Rotation of a phone does not turn it into Pad. Both layouts are touch-first and share navigation, ViewModel, playback and selection state. Both layouts support the keyboard actions in §6.7.
- **Navigation**: Android Phone has four equal icon-only tabs (48dp minimum target height, 24dp icons). Use a compass, paired notes, radio waves and an open book. Keep the music and radio silhouettes distinct from the nearby queue and cast controls. Use the warm primary color and a filled shape for the selected tab. Keep all four centers fixed. Touch leaves the background unchanged, including on a held press. Preserve pointer hover and the keyboard focus outline. Long press reveals the localized name without switching tabs. Expose the same name and selection to screen readers. Above the tabs, use an inset, rounded mini player (10dp horizontal margin, 52dp minimum height, 48dp actions). Show progress around music and podcast artwork. Preserve the aspect ratio of book covers. Apply the system bottom inset once and clear the measured controls when displaying continuation prompts. Pad uses a `NavigationRail`. On Pad the global player and its progress track span the safe width below the rail and content. Center the cover on the rail and align the title with the content heading. Tap the cover or title to expand the player. Pin global Notifications (with unread badge) and Settings to the bottom of the Pad `NavigationRail` (allowing vertical scroll when window height is constrained), removing the redundant top-level `CatalogTopBar` on Pad's primary tabs (`发现`, `音乐`, `电台`, `书架`, `AI 助手`, `我的`). On Pad Music root, place the quick search trigger on the trailing edge of the `专辑 / 歌曲 / 艺人` tab bar; show a contextual top bar on Pad only when drilled into a sub-page (`canGoBack`) or during multi-selection. Phone uses `CatalogTopBar` on primary tabs and a single contextual bar in details. Web keeps the transport bar at the bottom of the viewport.
- **Android width thresholds**: Choose Phone or Pad by the available shorter dimension first. On Pad, use a single pane with hierarchical navigation below `840dp` of available width. At `840dp` the `80dp` rail leaves `760dp` for two panes. Use the actual content width after the rail and insets. Fullscreen players use their own safe-area rules below. Catalog lists and grids stop growing at `1180dp` and centre, the same reading width as the Web shell.
- **Android catalog and search**: Keep absolute server item positions and the same scroll state across layouts. Albums use two equal columns on Phone; Pad keeps the adaptive cover grid with a minimum cover width of `140dp`. Covers are square with `16dp` gaps, album titles occupy at most two lines and artist names truncate after one. Loading placeholders follow the same grid. Default album and artist browsing omits total counts; show result counts only for an active search. Album sort controls and track-row overflow icons use the secondary text colour, retaining the existing palette and `48dp` touch targets. The alphabet rail keeps its own column and content gap, fading while idle and restoring emphasis on scrolling or touch. On Pad, artists and playlists use cards of at least `260dp`; track lists show artist, album and tabular duration columns when content width reaches `760dp`. Narrower lists retain the stacked metadata row. All row menus retain `48dp` touch targets.
- **曲库操作与导航**：Web 和 Android 在列表总数不超过 5 项时隐藏首字母索引并让出空间。图标与文字组成的主操作保持单行，忙碌与完成状态按最长文案预留宽度。Web 的紧凑外观开关用同尺寸的显示器、太阳、月亮表达系统、浅色、深色，保留键盘焦点与读屏名称。
- **手机音乐**：工具行保留 48dp 触控区，主按钮采用原生视觉高度，色块与上下内容留出间隙。手机曲库的标签栏、角色栏、列表和字母索引共用页面底色，切换标签或收起索引时保持一致。选中项局部高亮，平板网格保留独立卡片。艺人列表在标签下方固定一行可横滑的角色胶囊，间距 8dp，当前项实色高亮并保持可见。手机尾端固定向下箭头可展开全部角色，平板直接点选。角色切换、加载和字母索引显隐都不移动筛选栏。手机艺人详情保留紧凑角色菜单。底部四个目的地仅在切换时触发一次选择反馈，遵守系统与应用的触感设置。
- **曲库操作的等待反馈**。播放全部、从头播放与下载的文案和宽度在准备期间保持不变。请求持续超过 320ms 时，在对应按钮的图标位置显示进度。手机歌曲根页的准备反馈放在圆形播放键内，准备中禁用重复起播。逐帧检查按钮两轴、排序、下载和工具栏下沿，允许位移为 0px。
- **手机助手**。从顶栏或内容里的提问入口打开全屏助手，原页面留在底层，封面、标题、曲目行高和滚动位置保持不变。助手连同自己的播放区从尾侧进入，返回沿原路退出。进场 240ms，退场 200ms，使用同一位置进度。系统侧滑时跟手，取消时从当前位置回到助手。减少动态效果时一帧完成。平板侧栏仍直接切换工作区。
- **手机通知**。进入时保留当前账号的列表或筛选空态，后台同步不挪动内容。首次没有数据快照时，等待超过 320ms 才显示静态占位。列表顶部下拉刷新，指示器位于筛选行末端，不遮挡或推移选项，读屏用户可直接调用「刷新通知」。标记已读等操作保留独立反馈。平板保留刷新按钮。
- **Android music tabs** — Align the first action of Albums, Songs and Artists at the same leading inset and vertical centre in the first toolbar row. Keep the role strip outside the indexed results so its trailing control stays fixed. On the phone Songs tab, group a 36dp circular play icon with “Play from start” and a localized, grouped song count on two lines in one tap target. Keep sorting at the trailing edge. If space runs out, move sorting to the next row. Tapping play rebuilds the queue in display order. On tablets, keep sorting first and group the count and play action at the trailing edge. Start the alphabet rail below the tools. Highlight the playing track with a tinted background and one animated waveform on the left. Omit the edge stripe and trailing static equalizer. Disable the rail ripple (`indication = null`). On API 34+ use `SEGMENT_FREQUENT_TICK` on letter changes at least `22ms` apart. Let adjacent letters rise slightly with a Gaussian falloff. Respect system haptics and keep the waveform and rail still under reduced motion.
- 手机上从顶栏或书架更多菜单打开「我的」后，返回箭头和系统返回都回到原页面及原来位置。「我的」页不再显示人像入口，保留按权限可用的助手、通知和设置。各入口先关闭本层，再返回上一级。平板沿用侧栏导航。
- **Android podcast and assistant**: On Pad with at least `760dp` content width (after navigation and insets), show a `260dp` subscription column beside podcast details, or a `240dp` conversation column beside chat. In Pad split-pane podcast view, omit the redundant back-navigation row in the right show detail pane while retaining the trailing `⋮` overflow action above the episode list. Present the unified podcast queue dialog on wide Pad (`≥ 840dp`) as a centered rounded modal workbench (`maxWidth = 1000dp`, `maxHeight = 760dp`) split into two panes (`待播单集` left, `新集规则` right), with a bottom sheet on phones and a single list in narrow Pad windows. Keep “新集规则” at the trailing edge. When empty, allow picking episodes directly. Expand the latest two episodes of a sole followed show or offer discovery if there are no follows. Align the empty history message with the conversation column title. Narrower windows retain hierarchical podcast navigation and the chat history dialog. The selected show/conversation stays shared across modes; each pane scrolls independently. Limit episode and chat reading width to `760dp`, centered in the remaining pane. With no selected podcast, keep subscription actions available and show one selection prompt in the detail pane.
- **Android player and queue**: Treat the safe drawing area as wide from `840dp` width and `480dp` height. When a wide fullscreen player (music or podcast) has at least `840dp` width and `600dp` height, open the queue as a refined full-height right-side floating panel (`width = 400dp`, matching the player's safe vertical stage height with `16dp` vertical and `24dp` trailing inset, `20dp` rounded corners, soft elevation shadow, neutral surface, flat seamless rows without nested card-in-card chrome, track covers, subtle hairline dividers, and a light drag handle); enter and exit share one `240ms` `FastOutSlowIn` transform-and-fade transition (one frame under reduced motion); its close button, Back, the transport queue control and tapping outside dismiss it, and it overlays the player without shifting or resizing the stage, controls, or lyrics behind it. Narrower or shorter windows use a bottom sheet. Lyrics stay in place and the transport queue control is the entry point. Queue rows retain their drag handles, insertion feedback, edge scrolling, and accessible move actions.
- **手机播放模式**。轻点依次切换顺序、列表循环、单曲循环和随机。长按时，在手指上方用约 116 × 48dp 的浮件显示一个图标、名称和四格刻度。以按下位置为起点，向右每 26dp 预选下一项，跨档留 3dp 回差。仅在换档时轻触反馈，松手一次提交。滑回起点或手势中断不改模式。长按后原地松开可直接点选四个模式，返回或点空白处关闭。浮件不挤动播放控件。
- **手机播放音质**。从音质标签打开短底部面板。当前音源和播放偏好分开呈现，有损原音不标作升档。原音独占一行，AAC 码率共享单位，四档等宽并列，大字或窄窗放不下时改为两列。点选后收起并反馈已保存的偏好。平板保留单选对话框。
- **手机音乐播放器**。轻点封面切换歌词，长按查看大图。播放器「更多」把喜欢放在歌名旁，加入歌单、离线保存、查看歌词或返回封面、睡眠定时等宽排列。专辑、艺人和歌曲详情逐行直达。「播放工具」收纳下一首播放、加入队列、横屏模式和播放增益。「歌曲管理」收纳刷新歌词及有权限的编辑操作。二级列表在当前面板内切换，返回先回上层。定时生效时，才在「更多」旁显示剩余分钟或单曲结束标识。队列以选歌和排序为主，播放或暂停放在队列「更多」中，与清空分开。
- **手机设置与登录**。账号与服务器独立显示。收听分组包含播放与歌词、播客、缓存与下载。应用分组包含外观与语言、助手偏好与通知、关于。分组行只显示名称，账号保留身份摘要。平板扫码登录缺少地址时聚焦服务器输入框，在输入框下方说明如何获取二维码。
- **播客署名**。来源作者与已关联的出品方并列，同名合并为一个可浏览的署名。未关联时省略该行，有编辑权限时从节目「更多」设置。
- **手机离线保存**。先展示占用和下载任务，接着列出歌曲。右上角齿轮打开单独的下载设置页，按存储与下载行为组织选项。返回时保留原列表位置。单个任务直接在歌曲行操作，同一操作可用于两首及以上时才显示对应的批量按钮。
- **平板歌曲详情**。从全屏音乐播放器的歌曲信息入口打开，按上面的宽屏播放断点使用右侧面板。宽 400dp，距尾侧 24dp，上下各 16dp，圆角 20dp。标题和常用动作固定，中间内容单独滚动。点外部、关闭按钮或系统返回只关闭面板，保留封面、歌词位置与播放进度。窄窗和普通曲库入口使用底部面板。
- **Android podcast player**: Phones switch Cover and Article with one shared 240ms ease: the content cross-fades with a slight scale while the control area morphs continuously (button sizes, secondary rows and the speed/queue chips animate together) instead of swapping. Article mode uses a compact reading bar (progress, ±15/30s and play/pause); previous/next, speed and queue move into a `⋮` menu. On Phone, keep the Cover, Notes and Transcript tabs centred between the actions. On wide screens, keep the cover and full-size controls visible alongside the reading pane. Place Notes and Transcript side by side on a translucent rounded track in the reading header. Use equal touch targets without a gap, size both to the longer label and move only the inset selection indicator. Let the date wrap below the tabs if space runs out. Motion follows the app preference and Android system animation settings.
- **Android podcast cover balance**: Centre the artwork, episode title and show line as one group in the space between the header and controls. The group is at most `400dp` wide; measure the title (at most three lines), show line and their gaps first, then give the square artwork the remaining height, bounded by the group width. Keep `18dp` from artwork to title, `6dp` from title to show and `8dp` vertical group padding. Do not reserve blank space for an absent notice or impose a percentage height cap on the artwork. A visible sync or playback notice takes its actual space above the safe bottom edge; controls and notices remain reachable before artwork size is considered.
- **Android shared playback controls**: The compact mini bar ends with play/pause, output and queue or chapters. From 840dp on Pad, reserve equal leading and trailing space around the centre transport. Keep artwork and title on the leading edge, media-specific transport centred, and secondary actions, output and queue or chapters at the end. Use the compact layout if controls would overlap. In fullscreen playback, group collapse and output on the leading side and contextual actions on the trailing side. Keep this header with the playback column on wide screens. Align title and transport within a centred column up to `400dp` wide. Place favorites beside the title where supported. Keep play in the centre. For spoken audio, put backward/forward jumps immediately beside play and previous/next episodes or chapters at the ends. Keep keyboard controls consistent with §6.7.
- **Android podcast alignment**: Group the episode favorite with its title. Keep the title, show credit and transport on the same reading measure as the cover where height permits. On Pad, place back, output and sleep controls over the playback column. Keep Notes and Transcript inside the reading column, aligned to its content inset. Give timestamps a separate column with tabular numerals. On Phone, keep the content tabs stable and the favorite reachable in reading modes.
- **Podcast transport feedback (all clients)**: Play, pause and buffering share one fixed icon slot inside the existing button. Cross-fade and scale the incoming icon from `0.88` to `1` over the shared `240ms` ease, without animating the outer button or restarting the transition when buffering ends. On reduced motion, replace the icon in the first frame and show a still loading indicator. The accessible action describes the current command, including pause/cancel while playback is being prepared. Mini players use the same slot instead of inserting a separate spinner that pushes adjacent controls.
- **Web transport glyph sizes**: Keep the slot at `24px`, `25px` in fullscreen controls and `20px` in compact controls. Centre the 24px buffering SVG inside the fullscreen slot so the ring lands on whole pixels in the 54px button. The buffering ring makes one revolution in `900ms`; reduced motion keeps it still.
- **Android settings**: On Pad at `840dp` safe width, show a `260dp` category column beside the selected settings content, with independent scrolling and the mini player below both columns. Initially select account and servers; keep the selection when the window changes size. Below that width use the existing hierarchical phone pages. The category column uses concise labels without descriptions or trailing arrows.
- **Action groups** wrap as whole controls; the primary action stays first and is never clipped. Secondary and destructive actions move into `⋯`.
- **Safe areas**: native bottom bars, mini players and sheets respect system insets; content never sits under the status bar, home indicator or gesture area.
- **Native tokens** use the same names and values as §3 (the Android `Appearance` colours mirror them); a value changes in `DESIGN.md` first, then in each client.

#### Android 二级页面与输入

- 窗口按 §5.3 的可用宽度分级。手机用分组单栏，短字段可并排。平板表单居中，简短表单正文最大 560dp，单栏设置最大 720dp，长列表和对照编辑最大 1040dp。宽窗有两个实际任务时才分栏。键盘出现后保留保存和返回入口，操作不可拉伸成整屏宽条。
- 编辑首屏优先展示对象和常用字段，文件说明与低频字段按需展开。多值姓名用独立项目或逐行输入，保留姓名中的标点。无变化时禁用保存，关闭有改动的编辑器先确认，保存失败保留草稿。权限不足不显示编辑操作。
- 列表按压即时反馈，歌曲播放、艺人／专辑跳转、更多操作分别响应，避免大面积扩散波纹。多选、焦点和播放状态独立。表头和数据同列对齐，隐藏当前专辑内重复的专辑列；保留跨艺人信息。排行时间及指标筛选紧邻，短时长显示秒数。

#### Android PDF 与手写

- 统一使用 Jetpack Ink 实时绘制与回显引擎，并使用 Google Ink 压缩 `CodedStrokeInputBatch` 格式持久化笔迹（移除旧自研画布与试用开关）。
- 顶栏与工具栏以浮层覆盖在页面上，中间单击只显隐阅读控件且正文坐标零位移；独立全屏按钮显式切换沉浸全屏，保留双击适宽与整页。搜索与放大书写使用可区分的独立图标。
- 目录、本书批注与书内搜索相邻。平板横屏书内搜索固定为右栏，保持 PDF 页面与高亮可见，保留返回原页入口；手机使用底部面板。书内搜索诚实区分未识别、识别中、部分失败和确无匹配。
- 放大书写框与原页使用同一坐标，原页以低饱和半透明虚线框标明放大区域；工具栏紧缩为浮层胶囊并停靠在笔栏对侧，去掉常驻操作说明和厚重横栏。采用增量拖动消除右边缘粘滞，提供「↵ 换行」回到本段批注起笔横坐标。
- 手写识别语言包（中文、英语）集中放在「设置 → 缓存与下载 → 手写识别语言包」管理，下载任务归属应用生命周期，离开设置继续执行，书写、搜索或弹窗均不自动下载。清理普通缓存保留语言包和已识别笔记。
- 手写转文字弹窗按「选语言 / 识别中 / 完成 / 失败」四态切换，操作集中于底部。识别期间返回键和点外部按「收起并继续」处理，顶栏「批注」角标显示进度并在完成时轻提示查看；显式「取消识别」才中止任务。
- 向其他应用拖出时只携带选中的笔迹或识别文字，保留原页和笔迹。划掉擦除默认关闭，误擦可一步撤销。

- 手指单击、双击、平移、缩放与笔输入分流。适宽下轻点边缘逐屏阅读，保留约 15% 的重叠内容，到边界再点才换页。平板竖向单指拖动可跨页，页间距 8dp，短页保留居中留白。松手后惯性滚动，按下即停，减少动态效果时不启动惯性。跨过视口中线切换页码，停稳再记进度。双击优先保持点击处的阅读行，减少动态效果时立即到位。
- 临时笔迹与正式笔迹在同一绘制帧交接，抬笔无空帧、重影或透明度跳变。只用公开 Android 接口，使用历史采样，预测只作预览，拒绝手掌与被取消的输入。悬停、压力、倾斜、侧键按实际支持启用。保持笔迹与页面同坐标，试写复用正式书写的笔触逻辑。
- 验收覆盖小字、折钩、轻重压、快写、荧光重叠、手掌先后接触、翻页和缩放。屏幕录制与模拟采样用于复核显示连续性，硬件手感需真机判断。参考 [手写笔质量指南](https://developer.android.com/develop/adaptive-apps/quality-guidelines/adaptive-app-quality/experiences/stylus) 和 [Ink 笔迹交接](https://developer.android.com/reference/androidx/ink/authoring/InProgressStrokesView)。

#### 专辑详情、目录与阅读

- Web 专辑分栏按 §2 布局。紧凑头部封面 120×120px、系统字体标题 28px，窄窗为 80×80px、24px，取消 34px 标题。曲数并入副标题，删除重复的 `.collection-stat`。下方按「年份 · 厂牌 · 流派」排一行，缺项连分隔符省略，`tags` 不铺第二排胶囊。简介最大宽 760px，默认两行，仅溢出时提供可访问的展开与收起，无简介零留白。
- Android Phone 顶栏显示「专辑」，88dp 封面旁显示 17sp 系统字体专辑名。Pad 紧凑头部用 120dp 封面，按 §5.3 的可用宽度分栏，均用 26sp 系统字体专辑名，顶栏只留导航和操作。专辑名和简介各最多两行。点按封面、标题区、简介或 ⓘ 打开可滚动的专辑详情，保持曲目位置。长按名称或使用面板内的复制按钮复制完整文字。专辑操作栏保留播放、排序和整张下载，编辑简介、多选、专辑提问放在详情内。
- Android 曲库的歌曲行尾使用更多菜单，保留单曲资料与编辑入口，播放与多选手势保持独立。手机全屏音乐播放器通过「更多 → 歌曲详情」查看资料，平板保留原歌曲信息入口。
- 音乐目录 `ALPHABET_RAIL_WIDTH = 28dp`、`gap = 4dp`，去掉左竖线，与 16dp 网格左缘协调。索引从排序区下方开始，拖动热区按 §5.2 向空白处扩展，不盖住卡片或排序按钮。
- Android 手机书架首页只占一行 64dp。左侧「书目／笔记」兼作标题，右侧为搜索、筛选和更多。搜索原位展开，收起恢复浏览位置。更多菜单中按权限提供上传、助手、通知、个人空间和设置，未读标记在收起时也可见。底部播放器和导航保持原位。平板保留等高 56dp 搜索与上传、书目和笔记切换，紧凑窗口保留筛选。平板选择项默认可见高度 36dp，触控范围遵循 §5.2。筛选面板内按需显示书库、格式、进度、标签、系列与系列折叠。应用后在原位展示生效条件，取消或返回不改变已应用条件。宽屏直接平铺各项，空间不足时单行横滚。笔记模式只显示适用的书库条件。区分空书架与筛选无匹配，后者可以一次清除筛选和搜索词。
- 手机书架弹窗的菜单贴着当前选项右边缘展开。全选书库显示「全部书库」，范围仍由内容显示设置限定。进入系列后在返回行保留系列名和册数，顶栏不重复系列名。
- Android 书架按共享标签分类，一本书可有多个标签。书目按标签名搜索，筛选时从当前书库的已有标签中选一个精确匹配。手机沿用筛选面板，平板沿用筛选行，不在书卡堆叠标签。笔记模式只保留适用的书库筛选，搜索提示随模式更新。
- 「笔记」检索只在确实没有匹配且范围内有 PDF 时给出手写识别提示。缺少对应语言包时可前往设置，返回后保留关键词。已安装时指向书中「批注」的识别和校正操作。本机笔记可先显示，识别完成后原地刷新。区分搜索失败与没有匹配，网络异常保留可用的本机结果。
- Android 书架的快捷操作固定在书名右侧。两种进度并存时左侧为书本、右侧为耳机，最近使用的方式只改变进度强调色，按钮不换位。图标 20dp，圆底 36dp，独立触控区 48dp。点书名或封面查看详情，点图标直接继续。平板书目与系列卡跨行等高，默认 112dp，封面垂直居中。下方最多保留两行进度或载体与状态，书名和作者各占一行，无作者的书名可用两行。大字号时网格统一增高并按可用宽度减少列数，加载占位沿用同一尺寸。Android 阅读器退出时恢复进入前的页面和浏览位置，书架、系列或笔记直达正文时不额外插入详情页。
- Android EPUB / TXT 在安全区内保留 16dp 正文顶边距，普通阅读另外为顶栏留 56dp，全屏阅读收回这段高度。滚动与分页均保留当前位置，切换时正文随顶栏连续移动，关闭动画时直接落位。章节底栏等宽三栏，中栏保持居中，长标题截断。
- 手机书籍详情单独使用一层顶栏，返回箭头、书籍详情、更多操作同排。书名下保留载体、总时长与进度状态；简介、格式和其他资料从「更多 → 书籍信息」查看。手机与平板的 PDF 目录在书籍信息下方直接展开，与音频章节并存时可切换。平板保留分栏与书架侧栏。
- 有声书的封面（宽屏为章节）、逐字稿和可用的问答共用半透明圆角分段控件。选项等宽，选中项使用内嵌胶囊，切换时文字和控件不位移。空间不足时独立居中一行，触控范围遵循第 5.2 节。
- Android 有声书章节达到 20 章时，在详情和播放器的章节标题区显示搜索图标。默认不占用输入行，展开后聚焦，收起时清除关键词并保留分组与隐藏章节选择。
- Android 有声书播放器的倍速、系列连播和章节入口排成一行。空间不足时保留倍速数字，系列连播和章节可改用带无障碍名称的图标。章节校对入口放在书架详情的行尾菜单里。

#### Web 模态弹窗与滚动

- 全站 Web 模态弹窗使用独立窗口顶栏，高 36–40px。标题水平居中，字号 13–14px。顶栏与正文用极淡的分隔线或留白区分，左右等量预留空间。封面、对象名称、切换器与业务操作放在下一行。关闭键不占用内容列，窗口不添加无功能的黄绿按钮。
- 关闭键位于左上角，红点左缘距窗口约 16px，直径 12px，底色 `#FF5F57`，内描边 `inset 0 0 0 0.5px rgba(0, 0, 0, 0.14)`。桌面默认只显示红点。悬停或键盘聚焦时显出深红圆头叉号，触屏常显。按参考图在 28 × 28 视框内使用从 9 到 19 的两条对角线，笔宽 4，颜色 `#B90000`，红点可带轻微高光。透明点击区桌面至少 32px，触屏 44px，保留键盘焦点环和可访问名称。
- 关闭键、Esc 和取消共用退出判断，编辑草稿有改动时先确认。单曲编辑默认「简洁」，封面与下方标签、输入框、折叠组、底部提示左对齐，右侧放「简洁 / 对照」切换器。简洁模式显示八个常用字段和按需展开的其余字段，仅在变化时提示原值和恢复。对照模式以字段、原值和编辑值三列核对。切换保留草稿与正在查看的字段。

- 打开模态弹窗时保持背景页面静止。标题栏、底栏、关闭按钮与遮罩上的滚动不传给页面，也不代替正文滚动。关闭最后一层后恢复页面滚动，保留原位置与触发控件焦点。打开与关闭时避免滚动条宽度变化导致内容横移。
- 短内容按需收缩。长内容优先使用一个可滚动的正文区，标题和主要操作保持可达。正文到达边界时背景保持静止。确需并排阅读的分栏可独立滚动。
- 嵌套时仅最上层接收交互，关闭子弹窗后仍锁定背景。普通非模态菜单、工具提示和并排面板沿用各自的滚动规则。

### 5.4 Boundary State Patterns

| State | Pattern |
| :--- | :--- |
| Loading | Layout-matched placeholder (rows or cards at their final height); no full-page spinner; keep already loaded content visible during refresh. |
| Empty | One calm sentence naming what is missing plus one action that fixes it (import, browse, subscribe). No illustration or slogan. |
| Error | `role="alert"`, `--danger` text, one sentence of what failed plus what to do next, with a `重试` control when retrying can help. Keep the surrounding page usable. |
| Permission denied | Same shape as Error without retry: state what is not allowed and who can change it (library owner) or which account to switch to. |
| Offline / AI unavailable | Basic browsing and playback continue; only the affected feature shows the Error pattern. |

#### Diagnostic references

- 手机和平板从「设置 → 关于 → 开发者选项」查看日志开关状态。默认关闭。只在开启后展示详细记录、预览和清空，用户先预览再复制或分享。崩溃和调试日志分开，空状态只说明记录是否存在。

- Keep the request ID separate from the message. For expected failures such as sign-in, permissions, invalid input, conflicts, duplicates or quotas, give the user the next useful action. Omit references and copy controls. Hide actions known to be unavailable and handle permissions changing during use.
- For unexpected service, model or background task failures with a valid reference, offer a quiet **Copy diagnostic ID** action next to the failure. Keep the ID out of ordinary text, notifications and automatic announcements. If copying fails, allow manual selection. Do not invent a reference for an offline request.
- Keep full references available in dedicated diagnostics and diagnostic exports. Copy only the validated ID. Never include credentials, file paths, request content or raw responses.

### 5.5 Motion Continuity

#### 位置与空间回收的自动化断言

同一布局内比较时，固定窗口、字体缩放、安全区和初始滚动位置。用触发前一帧作基准，从操作开始采样到落位后。固定项逐帧位移目标为 **0px**，检查指定边缘或中心相对基准的最大偏移，不能只比较首尾或相邻两帧。坐标统一到同一参考系，必要的取整误差在用例中注明。内容本身滚动时以所在窗格或工具行为参照。

| 操作 | 固定项 | 允许变化与返回检查 |
| --- | --- | --- |
| 切换专辑、歌曲、艺人，或索引、计数、加载状态变化 | 首行操作的起始边和垂直中心，艺人栏展开按钮的末端位置 | 不同标签的文字可改变宽度，次要操作可整组换行 |
| 切换播放、暂停、缓冲，或同一播放模式下切歌 | 播放按钮命中区四边、封面槽和进度轨道的位置 | 图标、封面内容、标题和进度值可变。缺图、换行不挤动控件 |
| 展开浮层队列、菜单、临时面板，或单击显隐 PDF 工具栏 | 背景内容的可见锚点，如首条可见曲目或 PDF 页上的同一点 | 浮层可以移动。关闭后核对滚动位置、输入焦点与原选择 |
| EPUB / TXT 切换全屏 | 保留原文位置 | 对照 §5.3 测正文首行与安全区的实际间距、可用高度和返回后的原文位置。分页可重排，原文锚点应仍可见 |

固定侧栏或跨断点会改变可用空间，分别验收两端布局与状态延续。对有意移动的部分检查轨迹连续、同组同步、落位后静止和减少动态效果。断言落在用户看到或点击的对象上，外框不动仍需核对内部正文、图像或按钮。

#### 微交互与动效心法（Motion & Interaction Craft）

- 先判断能否被手势打断。可打断用 spring，从当前速度和位置接续。其余入场与退场用 ease-out，退场比入场快约 20%，同屏位移用 ease-in-out。常规动效 150–250ms，以上沿为限。高频操作优先即时反馈，保留已有明确指定的播放器时序。
- 按钮 `:active` 微按压，不移位或缩小命中区。浮层由触发点附近以 `scale(0.95–0.96)` 配合透明度展开。Web 遵守 §7，减少动态效果时直接到终态。React 进度条局部订阅，歌词仅更新高亮变化行，逐帧值不驱动页面或列表重渲染。
- Android 使用 Material 3 默认 `MotionScheme`，Spatial 物理弹簧控制几何，Effects 控制透明度等有界属性。同组几何共用进度，弹簧收敛即静止。手机音乐播放器从列表或迷你栏打开时，封面、歌名、操作和不透明底色随整页从底部上推，进场 240ms，退场 200ms。下拉松手后只移动剩余距离，取消从当前位置回弹。底页和迷你栏保持原位，露出时控件已可见。平板音乐保留 `SharedTransitionLayout` 共享封面与标题。各端保持列表位置，关闭动效时直接到位。


A transition reads as one movement only if every element that takes part in it, and the layout around them, changes continuously from the first frame to the last. A screenshot or a before/after comparison cannot show a second jump, so this is verified frame by frame.

- **One curve per transition.** Elements that move together share one duration and easing (the Android player uses `240ms` with the `FastOutSlowIn` curve). Staggered starts are allowed; separate durations are not.
- **Presence, not count.** An item that enters or leaves animates width, spacing and opacity from one `0..1` progress value. Layout that depends on how many items are visible (`SpaceEvenly`, equal-weight rows, `wrap`) must follow that progress instead of the count; otherwise the remaining items are re-spaced in the single frame where the finished item is removed. The final layout must equal the count-based one.
- **Both axes.** An element that exits by shrinking in one axis keeps its size in the other until it is removed, then the whole row jumps. Animate the axis that decides the container's size, or animate both.
- **One owner of the size.** While a parent's size is animating (a control bar changing height), the container that hosts the content does not run a second size animation behind it; fix the slot's edges from layout and fade or scale only the content.
- **Still after landing.** Once the duration plus the entry delay has passed, no element moves and no pixel of the animated area changes. A late repaint, a re-measure or a re-spacing is a defect, even if each state looks correct.
- **Reduced motion.** With the app preference or the system animation setting off, the layout lands in the first frame.

Acceptance for any change to a transition: record the animated edges per frame and check them against these rules; screenshots complement that check and do not replace it. Android steps the Compose clock by hand and checks the series with `MotionAssertions` (`app/src/sharedTest`), which is unit-tested on the JVM and reused by instrumented tests such as `PodcastTabTransitionTest`. On Web, sample the relevant bounds with `requestAnimationFrame` and `getBoundingClientRect()`. Reuse the form-focus helper for focus checks. For other transitions, start from the playback-button example in `frontend/web/tests/podcast-presentation.spec.ts` and include the pre-action baseline.

#### Web 播放时的按需更新

- 进度更新只驱动可见进度、当前高亮、跟读和系统媒体控制。封面及目录不跟随播放时钟重绘。页面隐藏后暂停可见性相关的计时，重新显示时从真实媒体时间恢复。
- 基准测试固定曲目、窗口、主题和播放位置。覆盖收起和展开、纯封面、歌词、播客逐字稿和长队列。检查暂停重复上报、长任务、渲染行数与频繁布局测量。

## 6. Core Component Specifications

### 6.1 Track List & Card Rows (Web Track Table)
- **Header Bar**: Sticky column headers (`歌曲`, `艺人`, `专辑`, `时长`) on `var(--surface)` with `1px` bottom border.
- **Row Styling**:
  - Rounded card row (`10px` radius, `padding: 8px 12px`, `6px` vertical gap) with `var(--surface)` fill and `1px solid var(--border)`.
  - **Currently Playing State**: Fill shifts to `var(--row-active)` (theme values from §3), border tints to `var(--accent)` at 45% opacity, with a `3px` vertical `--accent` pill indicator on the left edge and a `speaker.wave.2.fill` icon on the right.
  - Artist and Album names are interactive links that navigate directly to the Artist or Album detail view.

### 6.2 全媒体推荐

- Web、手机和平板以「推荐」作为页面标题。首屏从有内容的「继续体验」开始，展示可继续的音乐、播客和阅读或听书。卡片显示标题、作者或进度，操作直达对应内容。没有进度时这一组不占位。
- 每日音乐保留整单播放、换一批、保存和挑选，首屏仅预览少量歌曲，可展开完整列表。继续支持收听排行与库外推荐。保留一个推荐偏好入口。只在有具体推荐理由时附在歌曲资料中，省去重复的「本地探索」标签。
- 关注播客更新、最近加入的专辑和书籍各自按内容显隐。横向列表在手机上露出下一项，桌面与平板按可用宽度排列。专辑封面保持正方形，书封保留纵向比例。版面沿用正文左右轴线和平台标题层级。加载失败在受影响区域保留重试，空首页引导用户查看内容显示或添加内容。
- 首页助手入口兼顾听与读。仅音乐可用的自然语言选歌保留明确音乐语义。首页不常驻库封面或库数量。同类显示多个库时，可在全部歌曲和书架的筛选中临时指定一个库，清除或返回后恢复「内容显示」的选择。
- **Web 找歌预览**：生成后收起请求表单，保留原文。可编辑歌单名、首数、总时长、试听与保存放在曲目滚动区上方。候选行以 64px 为最小高度，封面 44px，双行显示歌名与艺人、理由。列表按窗口高度的 44% 向下取整到完整行，显示 3–7 行的空间，短歌单按内容收缩。可用宽度不超过 600px 时收起编号和时长，封面改为 40px；不超过 360px 时收起封面。移除放入行菜单，调序入口在悬停、键盘聚焦或触屏时显示。

### 6.3 Podcasts (`电台`) — Two-Pane Master-Detail
- 手机电台首页的待播入口预览单集，右侧直接播放。点标题打开底部面板，短列表按内容收起高度，长列表在可用高度的 88% 内滚动。面板标题、右侧「新集规则」和关闭按钮保持可达。单集时仅显示播放或暂停、单集信息和适用操作，省去播放全部、序号与排序手柄。多集保留播放全部和拖动排序。起播或暂停后留在列表，规则返回恢复列表位置。关闭面板保持电台浏览位置，平板沿用分栏或单栏对话框。
- **Left Sub-pane (`260px`)**:
  - Header (`我的订阅` / `全部节目`), rounded search input (`搜索节目`), and subscribed show cards (`44×44` cover, title, author, `99 未听 · 100 集`, coral checkmark).
- **Right Detail Header**:
  - `92×92` show artwork (`12px` radius), `24px` title, author, and positive availability copy: `共 100 集 · ` + coral `还有 99 集可听`.
  - Header action buttons:
    - Unified `待播列表` button opening the pending queue sheet/dialog (the ordered queue with item-level play/remove controls and play-all for multiple items). The per-show `新集自动待播` rule has no row of its own: it lives in the `已关注 ⌄` menu on the show page (a `新集待播` header with the three choices `自动加到队尾`, `自动加到最前`, `仅关注`, current one checked, then `自动下载` and a red `取消关注`), and the button shows the active rule as `已关注 · 队尾` (the quiet default `仅关注` adds no suffix). The rules tab remains the central management entry; redundant auto-limit spinbox/stepper stays out of the primary UI.
    - No global queue playback in the show page: the pending queue is shared by every show, so its `播放` action lives only on the radio home `待播列表` banner (shown when the queue is non-empty). The show page carries only actions for the current show.
  - Primary coral pill button (`▶ 继续收听` or `▶ 播放最新一集`) paired on the same row with the `已关注 ⌄` (or `关注节目`) pill; on Phone the primary pill takes the remaining row width, and on Pad both pills group compactly from the leading edge. Desktop pairs the row with a circular `44×44` `⋯` button housing `分享节目` and destructive `取消订阅`; Android places `⋮` (`分享节目` / `取消关注`) at the trailing end of the show detail top bar so it stays reachable while scrolling.
  - Collapsible 2-line show description with `展开简介` link.
- **Episode Filter, Sort & Grouping**:
  - Filter pills: `全部`, `未听完`, and `已收藏` (solid dark pill when active; when `已收藏` is selected, only favorited episodes are shown).
  - Right-aligned sort dropdown (`从新到旧 ⌄` / `从旧到新 ⌄`).
  - Time section headers: `本周` and `更早`.
  - Automatic title cleanup strips redundant trailing show-name brackets (e.g., `【王局拍案播客】`).
- **Episode Row States (Three Distinct Visual Tiers)**:
  1. **Currently Playing (`current`)**: Full-row warm tint (`--accent-tint`), left animated/colored `waveform` icon, bold ink title, subtitle `日期 · N分钟 · 正在播放` (in coral), inline queue button shows disabled `正在播放`.
  2. **In Progress / Unplayed**: Left bordered circular play button, normal ink title, subtitle `日期 · 剩 N 分钟` (coral highlight), and a slim `3.5px` coral progress bar at the bottom of the row if in progress. Inline queue button displays `+ 待播` or `✓ 已待播` (accent pressed style; clicking toggles queue status).
  3. **Completed (`completed` from the accepted server progress)**: Do not infer completion from position or remaining duration; old bookmarks keep their recorded completion state. Visual muting with row opacity `0.62`, muted grey play circle, **greyed-out title (`var(--podcast-subtle)` / `var(--faint)`)**, inline `✓ 已听完` status tag right after the title, muted subtitle `日期 · N分钟 · 已听完`, and **no bottom progress bar**.
- **Inline queue action stability (all clients)**: `+ 待播`, `✓ 已待播` and disabled `正在播放` share one action slot. Its width fits the widest localized label at the current font scale plus the platform's existing padding (`8dp` on each side on Android); its minimum height follows §5.2. The slot's size and metadata wrapping stay unchanged when these states switch. Keep title and metadata free to wrap for different content and font scales; do not force every episode card to one fixed height.
- **Episode Context Menu (`RowMenu`) & Dialog Actions**:
  - `播放单集`, `下一集播放`, `加入待播` (or toggle via inline quick button).
  - `标为已听完` / `标为未听`: manual completion toggle immediately persisting progress and toggling row muting.
  - `单集收藏` / `取消收藏`: single-episode favorite toggle with heart icon (`<Icon name="heart" />`), updating favorited state and ensuring server audio cleanup protection.
  - `保存到服务器` / `取消个人保存`.
- **Podcast Episode Dialog (`PodcastEpisodeDialog`)**:
  - Modal view with show cover, title, metadata (pub date, duration, online/downloaded availability), rich description, and action buttons (`播放单集`, `下一集播放`, `加入待播`, `下载音频`, `保存到服务器`, `单集收藏` / `取消收藏`).
- **Android podcast exploration**: On Pad with at least `760dp` available content width, keep equally weighted result and preview panes with a `16dp` gap and independent scrolling. Automatically preview the first result after loading; this never adds or follows a show. The result list stays in place when selecting another show. Use native touch targets from §5.2 and preserve the selected card, search draft and result scroll position when resizing. Narrower windows use list-to-preview navigation, with Back returning to the results before closing exploration; in the wide layout the close action always exits exploration. A pasted RSS address uses one centered preview with a maximum reading width of `760dp`. Preview artwork uses the existing `92dp` show-header size. On Pad, place confirmation directly after a short preview; long previews scroll within the pane while keeping confirmation available. Keep search and region controls available in both modes.
- **Podcast Discovery & Chart Caching**:
  - 1-hour TTL in-memory caching and silent prefetch on idle (800ms debounce) for discovery charts, ensuring zero-latency reopen without loading flash.

### 6.4 Search (`搜索`)
- Neutral header with result counter (`共 N 项匹配`), primary `播放歌曲` button when track matches exist, `10px`-radius elevated search input (`var(--surface-input)` with focus accent ring), and category filter capsules (`全部`, `歌曲`, `专辑`, `艺人` with counts).
- Unified results view displaying interactive Track cards, Album grid cards (`148px` cover + `10px` card frame), and Artist horizontal cards (`48×48` circular avatar + album/track counts + chevron).

### 6.5 AI Music Assistant (`音乐助手`)
- Web 独立助手页与页面共用背景，加载和就绪时均保留可访问的页面名称，省去大标题和工作区外框。宽窗用一条细竖线分隔历史与消息。最近对话、新对话、模型、更多操作、刷新和通知在同一行居中对齐。窄窗可以收起历史，首次在 640px 及以下打开时默认收起。
- 消息保留左侧标记、简短署名和时间。独立助手的输入区用柔和底色和轻阴影区分正文与常驻播放器，聚焦时显示轮廓。输入区圆角 22px，内边距 8px，发送按钮按嵌套圆角规则处理。阅读器内的对话沿用阅读面板布局。
- Conversational interface grounded in real library track IDs.
- Supports model connection selector, natural-language queries ("找几首适合雨天夜晚听的器乐"), inline playable track cards with one-click `播放全部` or `保存为歌单`, and graceful degradation when AI connections are offline.

### 6.6 Lyrics View (`歌词`)
- **Web 歌词时钟**：逐行歌词按下一行时间点更新，播放位置变化时重新校准。只在当前可见行有逐字时间且正在播放时连续更新字级高亮。暂停、缓冲、隐藏时停止逐帧工作。拖动进度、变速、切换输出和恢复播放后，按实际媒体时间重新定位，保留手动浏览和恢复跟随行为。纯文本与无歌词状态不启动同步循环。
- **Only the current line is emphasized** (see §2, item 3): played and upcoming lines share one muted color; word-level karaoke tinting is confined to the active line, never accumulated on lines already sung.
- **Android bilingual lyrics** use a centered medium-weight source line at `17sp` with `24sp` line height. Translations and optional romanization follow at regular `14sp` with `20sp` line height. Scale both sizes and line heights with the lyric preference. Keep `4dp` within a group and `28dp` between groups. The current group's secondary lines gain a gentle emphasis.
- Balance long lines and keep the same wraps for playback, word highlighting and seek preview. Synced lyrics reserve equal side gutters of at least `48dp`, wide enough for the timestamp plus `8dp`. Plain lyrics use `12dp` on each side. Language controls stay above the scroll area.
- **Position is content-driven**: the current line centers only within the scrollable range (`clamp(lineCenter − H/2, 0, maxScroll)`); short lyrics are centered as a block and never scroll; the first lines start from the top.
- **Follow recovery is shared across pointer types**: 2 s after manual browsing stops while playing; paused playback suspends the timer. Pointer-specific behavior is limited to line taps and seek confirmation.
- Cross-platform rules and per-platform implementation status: [`contracts/lyric-view.md`](contracts/lyric-view.md).

### 6.7 封面播放器与输入

- 音乐显示静态方形封面、标题、艺人、进度和播放控件。播客和有声书根据内容换用节目说明、逐字稿或章节。图片损坏时保留相同的几何尺寸和可识别的缺省图标。
- 窄窗口优先展示当前内容，展开队列或正文后仍能直接暂停。大窗口采用[主内容与辅助窗格](https://developer.android.com/develop/adaptive-apps/guides/canonical-layouts)并排布局，播放器与歌词、章节、队列各自可操作。通知和简单表单使用限宽浮层。
- 外接键盘可用 Tab 和 Shift+Tab 顺序移动焦点，用方向键在相关控件内导航。Enter 激活，Esc 逐层关闭并归还焦点。Android 的 Ctrl+F 进入搜索，Ctrl+P 控制播放。无控件消费空格时允许暂停或继续。翻页键只作用于阅读内容。输入、选区编辑、对话框优先消费自己的按键。参考 [Compose 焦点顺序](https://developer.android.com/develop/ui/compose/touch-input/focus/focus-traversal)。
- Android 外接键鼠与软键盘分别验收。曲库歌曲、专辑、歌单和可打开的艺人或专辑名支持鼠标右键、菜单键与 Shift+F10。按命中目标复用已有菜单，不能触发播放、跳页或多选。左键与 Enter 保持主操作，滚轮滚动列表。输入框和已打开的菜单优先处理自己的事件。
- 进度条支持拖动、取消与方向键调整，预览时间与实际播放时钟分开。读屏报告可读的时长，拖动结束只提交一次。交互参考 [React Aria Slider](https://react-aria.adobe.com/Slider) 和 [Vidstack Time Slider](https://vidstack.io/docs/player/components/sliders/time-slider/)。
- PWA 独立窗口保留系统安全区、返回和离线入口。应用壳只缓存静态文件。下载的媒体按账号隔离。更新通过用户主动操作应用，播放中禁止自动刷新。参考 [web.dev 的更新指南](https://web.dev/learn/pwa/update)。

## 7. Guardrails for UI Generation (Do's & Don'ts)

- **DO** keep border radii consistent: `16px` for hero panels and Web dialogs (`var(--surface)` body, `var(--modal-backdrop)` + `blur(4px)`, `var(--modal-shadow)`, circular close button, and `--surface-subtle` `12px`-radius grouping sub-cards for multi-section setting/tool dialogs with clear primary / secondary / danger hierarchy), `14px` for cards, `10px–12px` for track/episode rows, `999px` (capsule) for filter chips and primary pill CTAs. When nesting rounded shapes with `gap < 32px`, follow `inner radius = outer radius - gap` (for values `> 2px`) so concentric corners align cleanly.
- **DO** style native Web form controls consistently: native checkboxes and radios use `accent-color: var(--accent)`; native `<select>` controls use `appearance: none` with `var(--select-chevron)` at `right 12px center` and `padding-right: 36px` (local rules use `background-color` and preserve trailing padding, never clobbering the chevron with `background:` / `padding:` shorthands or `appearance: auto`).
- **DO** maintain strict visual and baseline alignment across side-by-side cards, table columns, and action bars; apply `1px–2px` optical centering adjustments for play triangles inside circles and icons beside text.
- **DO** ship every interactive surface with complete states (`Hover` on pointer devices and visible keyboard `Focus` on both platforms, `Active`, layout-matched `Loading`, actionable `Empty`, and inline `Error` / permission feedback). System and error messages must stay calm and specific ("what failed + what to do next"), without exclamation marks or filler copy.
- **DO** grey out completed podcast episodes and hide their progress bars so only partially played episodes show progress bars.
- **DON'T** clutter high-frequency listening views with marketing slogans, redundant helper paragraphs, or decorative secondary badges—if a screen needs explanatory text to be understood, fix the layout hierarchy instead.
- **DON'T** introduce cold blue, neon purple, or pure black (`#000000`) backgrounds, or stack heavy drop shadows on bordered cards; rely on spacing, `1px solid var(--border)` strokes, and subtle surface tonal shifts for depth.
- **DON'T** animate layout properties (`top`, `left`, `width`, `height`) on Web or attach unthrottled scroll listeners; animate only `transform` and `opacity` and always respect `prefers-reduced-motion`. Native clients may animate size where §5.3 asks for it, under the continuity rules in §5.5.
- **DON'T** place destructive buttons (`取消订阅`, `删除`) next to primary `播放` / `继续收听` buttons; always place them inside the `⋯` menu.
