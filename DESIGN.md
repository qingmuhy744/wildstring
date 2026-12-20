# DESIGN.md — WildString (撒野)

## 1. Product Overview & Brand Identity

- **Product Name**: WildString (撒野)
- **Tagline**: 个人声音档案 (Personal Sound Archive)
- **Category**: AI-native, self-hosted music & podcast player across Web and Android (native macOS and iOS clients are temporarily archived).
- **Core Value**: A calm, personal, archival listening space for a user's own music collection and subscribed podcasts, paired with a grounded AI music assistant for natural-language track discovery, playlist curation, and metadata organization.
- **Brand Persona**: Warm, literary, tactile, archival, and unhurried—like album liner notes printed on warm cotton paper, paired with classic analog audio equipment (vinyl turntables, cassette tapes, and bakelite FM radios) and modern typographic clarity.

---

## 2. Aesthetic Direction & Design Principles

1. **Warm Archival Paper & Olive Ink (Not Cold Tech SaaS)**
   - Rejects pure `#000000` / `#FFFFFF` and generic neon purple/blue streaming aesthetics.
   - Uses warm unbleached paper (`#F6F3ED`), soft olive-grey stone (`#EEEEE5`), warm carbon (`#181614` / `#211E1B`), and terracotta coral (`#BC5438` / `#E98A6D`).
2. **Editorial Hierarchy**
   - Page titles, album headers, and daily curation titles use a refined Serif display voice (`Songti SC`, `Source Han Serif SC`, `Newsreader`, `Iowan Old Style`) to evoke printed liner notes and broadsheets.
   - Catalog tables, controls, and metadata use crisp system Sans-Serif with strict tabular numerals (`font-variant-numeric: tabular-nums`) for timestamps, track numbers, and audio specs.
3. **Information De-noising & State Clarity**
   - Visual emphasis belongs only to what is **currently playing** or **in progress**.
   - Completed podcast episodes are visually muted (greyed-out title + subtle checkmark + `"已听完"`) with no full-width progress bar clutter.
   - In-progress podcast episodes highlight remaining time (`"剩 N 分钟"`) in warm terracotta with a slim proportional progress bar.
4. **Safe & Forgiving Interactions**
   - Primary actions (`播放全部`, `继续收听`) are prominent warm-coral pills.
   - Destructive or low-frequency actions (`取消订阅`, `从歌单移除`, `不感兴趣`) are tucked inside `⋯` overflow or context menus, never placed directly adjacent to primary playback buttons.
5. **Honest Analog Tactility**
   - Fullscreen playback supports **Cover**, **Vinyl**, **Cassette** (for music), and **Retro Bakelite Radio + Broadsheet** (for podcasts).
   - Decorative motion (turntable rotation, tape reels, radio dial backlight) is strictly driven by real `isPlaying` state and respects `prefers-reduced-motion`.
   - The radio play control may pair with a short synthesized power-switch click (≤120 ms, Web Audio, no audio assets). It is strictly opt-in, off by default, and saved per account in the browser.
   - The radio VU window shows one sample-peak LEVEL ramp (instant attack, smooth release) with a 2px bright hold marker recording the displayed ramp’s maximum on the same track. The marker follows a rising ramp immediately when it catches up and never falls inside the displayed ramp. The ramp releases toward the current sample peak using a time-normalized exponential factor of `0.9^(elapsedSeconds × 60)`. The `AnalyserNode` tap on the shared playback graph down-mixes the output; both readings map −60 dBFS..0 dBFS to 0..1. A dBFS scale above the track marks −40, −20, −10, −3 and 0 with 3px short ticks at their true positions. Numeric labels use 11px tabular monospace and share a single baseline; omit labels as space narrows rather than staggering or redistributing the ticks. Keep −40, −20 and 0 readable at narrow widths; show −10 only above the 760px Web breakpoint and when the meter container is wider than 172px, and use an unlabelled tick for −3. Align scale and peak marker to the same track width. At viewport widths ≤380px, the radio control columns use 1fr / 1fr / 48px with a 6px gap and 4px meter horizontal padding to preserve readable labels at the supported minimum width. Each new displayed maximum resets the marker’s 500 ms hold; after the hold it decays on the normalized dB scale retaining 74% per second, bounded below by the displayed ramp; sampled absolute amplitude ≥1 turns it red for 1 second after the latest full-scale sample. The ramp only enters red near 0 dBFS. Release uses elapsed time so refresh rate does not change the ballistics. Pause, buffering, errors and reduced motion reset the readings and warning, including when reduced motion changes during playback. Reveal the ramp and position the peak marker using `transform` only; never animate layout or `clip-path`.

---

## 3. Color System & Theme Tokens

WildString supports two themes: **Light (Warm Paper — Daylight)** and **Dark (Warm Carbon — Night)**. Android follows the system, or a saved light or dark choice.

### 3.1 Light Theme (Warm Paper & Daylight Olive)

| Token | Hex | Role & Usage |
| :--- | :--- | :--- |
| `--bg` / `canvas` | `#F6F3ED` | Primary page canvas (warm unbleached paper) |
| `--surface-subtle` / `sidebar` | `#EEEEE5` | Left navigation sidebar, inspector drawer, inner grouping cards inside modals/forms, secondary chrome |
| `--surface` / `panel` | `#FAF9F4` | Cards, track rows, hero panels, bottom transport bar, modals, popovers |
| `--surface-input` / `raised` | `#FFFDF8` | Search inputs, active form fields, slider thumbs, elevated modals |
| `--bg-hover` | `#E4E7DB` | Hover state for buttons, chips, and interactive surfaces |
| `--row-active` / `accentSoft` | `#DDE2D0` | Selected sidebar item & currently playing track row background |
| `--border` | `#DEDED2` | Hairline dividers (`1px`), card borders, inactive progress tracks |
| `--border-strong` | `#C9CBBD` | Secondary button borders and input outlines |
| `--text` / `ink` | `#2A2B25` | Primary body text, track titles, active headings |
| `--muted` | `#626457` | Secondary text, artist/album names, inactive nav labels |
| `--faint` | `#6A6E5B` | Timestamps, table column headers, completed podcast episodes (≥ 4.5:1 on canvas, panel and sidebar; use `--muted` on `--row-active`) |
| `--accent` | `#BC5438` | Primary terracotta coral (play buttons, active indicators, progress fill) |
| `--accent-text` / `accentDeep` | `#9F422B` | High-contrast terracotta for text links, badges, and active icons |
| `--olive` | `#57492F` | Warm archival olive-brown for recommendation reasons & editorial tags |
| `--olive-soft` | `#E4E7DB` | Soft sage pill background for AI/editorial badges |
| `--on-accent` | `#FFFAF3` | Text and icons placed on top of `--accent` buttons |
| `--success` | `#496332` | Success status text and icons |
| `--warning` | `#80591E` | Warning status text and icons |
| `--danger` | `#A64027` | Destructive actions (`取消订阅`, `删除`) |
| `--danger-container` | `#F5D8CE` | Muted fill behind danger chips/actions |
| `--on-danger-container` | `#7A2815` | Text/icon on `--danger-container` |
| `--accent-container` | `#F5DDD4` | Tonal accent fill (accent-container semantics, badges); pairs with an ink `#3A160B` (`on-accent-container`) |
| `--tag-bg` | `#E0E5D6` | Neutral tag and chip fill |
| `--accent-hover` | `#A8472E` | Hover state for primary accent controls |
| `--accent-tint` | `--accent` at 14% | Currently playing podcast episode row fill |
| `--modal-backdrop` | `rgb(24 22 20 / 34%)` | Scrim behind native `<dialog>` modals (paired with `backdrop-filter: blur(4px)`) |
| `--modal-shadow` | `0 12px 32px rgb(24 22 20 / 14%), 0 2px 6px rgb(24 22 20 / 8%)` | Restrained elevation shadow for Web dialogs and popovers |

### 3.2 Dark Theme (Warm Carbon & Warm Coral)

Dark shares the hue family of Light: every neutral sits at hue 25°–35° with 6%–10% saturation (warm brown-black), matching the terracotta accent. Olive/sage appears only as a text colour, never as a surface fill — an olive fill at night reads as muddy grey-green.

| Token | Hex | Role & Usage |
| :--- | :--- | :--- |
| `--bg` / `canvas` | `#181614` | Primary page canvas (warm carbon black) |
| `--sidebar` | `#1D1A18` | Left navigation sidebar & right inspector background |
| `--surface` / `panel` | `#211E1B` | Cards, track rows, hero panels, bottom transport bar, modals, popovers |
| `--surface-subtle` / `raised` | `#2A2622` | Elevated cards, menus, inner grouping cards inside modals/forms |
| `--surface-input` | `#131110` | Search inputs and form fields (recessed below the canvas) |
| `--bg-hover` | `#34302A` | Hover state for rows and secondary controls |
| `--row-active` / `accentSoft` | `#2B2521` | Currently playing track row fill |
| `--nav-active` / `oliveSoft` / `--tag-bg` | `#2E2924` | Selected sidebar navigation pill, selected chip, AI badge and neutral tag fill (warm taupe) |
| `--border` | `#3A352F` | Hairline dividers (`1px`) and card strokes |
| `--text` / `ink` | `#E8E3D9` | Primary warm parchment text |
| `--muted` | `#AAA59A` | Secondary metadata text (artist, album, descriptions) |
| `--faint` | `#9A948A` | Timestamps, disabled/completed episode text, section kickers (≥ 4.5:1 on canvas, sidebar, panel, raised, row-active and tag; use `--muted` on `--bg-hover`) |
| `--accent` / `--accent-text` / `accentDeep` | `#E98A6D` | Warm coral accent for buttons, active waveform, and progress bars |
| `--accent-hover` | `#F0A48A` | Hover highlight for primary accent controls |
| `--accent-container` | `#43302A` | Tonal accent fill (queue/play-all buttons, accent badges); text on it uses `#FFDBCC` (9.6:1). Replaces the solid maroon `#5A2E22` |
| `--olive` | `#B4C09E` | Soft sage-olive **text** for recommendation reasons (`reason`) |
| `--on-accent` | `#211B17` | Dark ink icon/text on `--accent` primary buttons |
| `--success` | `#B2C69A` | Success status text and icons |
| `--warning` | `#E5BD7C` | Warning status text and icons |
| `--danger` | `#F2A392` | Error banners and destructive menu items |
| `--danger-container` | `#3F241E` | Muted fill behind danger chips/actions |
| `--on-danger-container` | `#F2A392` | Text/icon on `--danger-container` |
| `--accent-tint` | `--accent` at 14% | Currently playing podcast episode row fill and selected states that need warmth |
| `--modal-backdrop` | `rgb(13 12 11 / 60%)` | Scrim behind native `<dialog>` modals (paired with `backdrop-filter: blur(4px)`) |
| `--modal-shadow` | `0 18px 44px rgb(0 0 0 / 45%), 0 2px 8px rgb(0 0 0 / 28%)` | Restrained elevation shadow for Web dialogs and popovers |

Dark has no `--border-strong`; secondary button and input outlines use `--border`. Verified contrast: `--text` ≥ 10.2:1, `--muted` ≥ 5.3:1 and `--olive` ≥ 6.8:1 on every surface above; `--accent` ≥ 5.2:1.

**Android Material mapping**: `background`/`surface` = `canvas`; `surfaceContainerLowest` = `--surface-input`; `surfaceContainerLow` = `--sidebar`; `surfaceContainer` = `panel`; `surfaceContainerHigh` = `raised`; `surfaceContainerHighest` = `--bg-hover`; `surfaceVariant` and `secondaryContainer` = `--nav-active`; `primaryContainer` = `--accent-container`; `tertiary` = `--accent-text`; `tertiaryContainer` = `--accent-container`; `error` = `--danger`; `errorContainer` = `--danger-container`; `onError` / `onTertiary` / `onErrorContainer` = `--on-accent` / `--on-accent` / `--on-danger-container`; `inverseSurface` / `inverseOnSurface` = dark: `raised` / `--text`, light: `--text` / `canvas` (status Snackbars stay warm instead of Material's pale inverse bar); `outlineVariant` = `--border`; `onSurface` = `--text`; `onSurfaceVariant` = `--muted`.

---

## 4. Typography & Scannable Hierarchy

### Font Stacks
- **Editorial Display (`--font-display`)**:
  `"Songti SC", "STSong", "Noto Serif CJK SC", "Source Han Serif SC", "Iowan Old Style", "Newsreader", Georgia, serif`
  - Used for: Brand title (`撒野`), page headers (`24px–28px`, medium weight), daily recommendation hero title (`今天，听点喜欢的`), fullscreen song/podcast titles, and podcast broadsheet articles.
- **UI & Catalog Sans (`--font-sans`)**:
  `-apple-system, BlinkMacSystemFont, "PingFang SC", "Hiragino Sans GB", "Noto Sans CJK SC", "Inter", system-ui, sans-serif`
  - Used for: Navigation, track lists, buttons, chips, form controls, and settings.
- **Technical & Time Mono (`--font-mono`)**:
  `"SF Mono", "JetBrains Mono", ui-monospace, Menlo, monospace` with `font-variant-numeric: tabular-nums`
  - Used for: Track durations (`3:42`), podcast remaining time (`-33:27`), rank badges (`01`, `02`), playback speed pills (`1.5×`), and audio quality badges (`FLAC · 96kHz`).

### Type Scale
- **Hero / Page Title**: `24px–28px`, `font-weight: 500–600`, `line-height: 1.25`, Display Serif.
- **Section Heading**: `15px–16px`, `font-weight: 600`, Sans-Serif.
- **Track / Episode Title**: `13px–14px`, `font-weight: 400` (default) / `600` (currently playing), single-line truncated (`text-overflow: ellipsis`).
- **Secondary Metadata (Artist / Album / Date)**: `12px`, `color: var(--muted)`.
- **Recommendation Reason / Tag**: `11px` (`12px` for Chinese), `color: var(--olive)`.
- **Micro Kicker / Table Header**: `11px`, `font-weight: 600`, `letter-spacing: 0.05em`, `color: var(--faint)`.

### 电子书正文

- 正文默认衬线，字号 18（Web 用 px，Android 用 sp），可调 14–24。行高默认 1.7 倍，段距默认 0.5em。章标题用正文的 1.3 倍、半粗体，和正文共用左边界。
- 普通段落首行默认缩进 2 个字宽，可选 0、1、2。标题、列表、引文、已有缩进的段落和分页续段不追加缩进。缩进只影响排版，复制与批注保留原文。
- 版心居中。Web 正文最大宽度可选 36、42、48rem，默认 42rem。Android 双侧页边距可选 16、24、36dp，默认 24dp。滚动和分页共用字体、段距与边距，调整后保留当前阅读位置。

---

## 5. Layout, Grid & Spatial Architecture

### 5.1 Desktop & Web Shell (Three-Zone + Bottom Bar)
- **Window Minimum**: `1100px × 720px`
- **Left Sidebar (`228px–240px` fixed)**:
  - Top brand header (`撒野`) + global search trigger (`搜索音乐`, `⌘ K` / `Ctrl + K`).
  - Grouped navigation:
    - `发现`: `推荐`, `播客`, `书架`
    - `工作台`: `助手`, `整理`
    - `我的音乐`: `全部歌曲`, `专辑`, `艺人`, `歌单`, `我喜欢`, `收听记录`, `离线音乐`
  - Bottom pinned area: `管理中心` (for managers), `个人设置`, `快捷键 ?` (opens the two-column non-scrolling shortcut help modal with macOS physical key notes where applicable; also linked from Personal Settings → About), compact appearance cycle toggle + `退出 ↗`.
- **Main Content Area (`flex: 1`, `background: var(--bg)`)**:
  - Content max-width `1180px` (`860px` for reading-heavy podcast detail panes), `24px` horizontal padding.
- **Right Inspector & Queue Overlay**:
  - **Right Inspector Drawer (`336px` collapsible)**: Displays synchronized **Lyrics (`歌词`)** alongside the current catalog page without leaving it.
  - **Playback Queue (`播放队列`)**: Opens from the bottom transport bar as a dismissible overlay without shifting or resizing the catalog page behind it (on Web, a fixed right overlay panel over a dismissible scrim).
- **Bottom Transport Bar (`112px` height, `background: var(--surface)`, `1px` top border)**:
  - **Left (`26%`, max `330px`)**: `48×48` rounded artwork (`6px` radius), track/episode title, clickable artist/show subtitle, favorite heart icon.
  - **Center (`max-width: 560px`)**:
    - Music mode: `Shuffle`, `Previous`, `Play/Pause` (`38×38` `--accent` circle), `Next`, `Repeat`.
    - Podcast mode: `Sleep Timer` (`moon` icon), `-15s`, `Play/Pause` (`38×38` `--accent` circle), `+30s`, `Playback Rate Pill` (`1.0×` / `1.5×` bordered capsule).
    - Progress row: Elapsed time (`12:34`), **Buffered Scrubbing Bar** (`5px` track height, `--accent` 28% buffered range, `--accentDeep` played range, `14×14` white thumb with `2px` coral stroke), and Total/Remaining time (`-33:27` for podcasts).
  - **Right controls** include volume, lyrics, queue and output selection. Desktop volume pairs a mute button with a 120px slider and a fixed-width, tabular percentage. Keep the group visible in the bottom bar and fullscreen controls. When space is tight, move the group to a second row within the controls. An unreported device volume reads “—”.

- **Web 播放进度与音量**：窗口失焦时，仍用主题强调色表示已播放区间与当前音量，保持数值可读。焦点环只表示键盘焦点。保留原生滑杆的键盘与辅助技术语义，强制颜色模式沿用系统控件。暂停与失焦都不等于禁用。

### 5.2 Accessibility Floor

- **Text contrast**: body and metadata text must reach 4.5:1 against the surface it sits on, in both themes. `--accent` is for fills, progress and large icons; accent-coloured text uses `--accent-text`. On `--row-active` use `--muted`, not `--faint`.
- **Type size**: functional text is at least 11px. Chinese body copy, control labels, metadata and state labels are at least 12px; micro kickers and table headers may use 11px. Only purely decorative lettering, such as non-informational markings on analog artwork, may be smaller. This exception never applies to actions, playback times, counts, audio formats or status information.
- **Touch targets**: interactive controls are at least 48×48dp on Android. Visually smaller controls (such as the `32×32` `⋯` button) expand their hit area on touch platforms. Desktop controls are at least 28×28.
- **Focus**: on Web every focusable control shows a 2px `--accent` focus ring with a 2px offset. The ring is never removed without a replacement. For native `<dialog>.showModal()` dialogs on Web, dialogs with a primary text/search input focus `[data-initial-focus]`; read/settings dialogs place programmatic initial focus on `<dialog tabindex="-1">` (suppressing programmatic outline on the non-interactive dialog shell via `dialog[tabindex='-1']:focus { outline: none }`) so pointer opens never flash a focus ring on the close (`×`) button, while closing restores trigger focus and pressing `Tab` highlights interactive controls with the `2px --accent` ring. Android is touch-first and do not target keyboard focus (see §5.3).
- **Playback state**: play/pause, favorite, shuffle, repeat and mute expose their current state to assistive technology (`aria-pressed` on Web and `selected` / `stateDescription` on Android). Progress sliders announce elapsed and total time.
- **Colour is never the only signal**: completed episodes keep the checkmark and `已听完`; in-progress episodes keep `剩 N 分钟`; errors keep their text.

### 5.3 Narrow Screens & Native Clients

- **Web breakpoints**: Web is a desktop-first, cross-platform player and management console. The native Android app handles everyday phone browsing, playback and assistant conversations. The shell reflows at `1100px`, `980px`, `760px` and `700px` for split desktop windows, tablets and narrow-screen fallback. Below `760px`, the sidebar collapses and the layout is single-column. Use `1360×900` and narrow desktop reflow as the Web acceptance baseline. At `390px`, check only login and MCP OAuth 2.1 authorization for external AI clients (`mcp-oauth`). Both flows must remain usable without horizontal overflow down to `320px`. Management pages, bulk editors and fullscreen player skins are reviewed against the desktop baseline.
- **Android AVD & input**: Local emulators and test profiles enable physical hardware keyboard input (`hw.keyboard = yes`) only so developers can type into fields while debugging in Android Studio Running Devices and standalone windows; this is a development convenience, not a product requirement. The reference testing baseline pins two standard profiles: Phone (1080×1920) and Pad (2560×1600).
- **Android Phone / Pad**: Classify the current available window as Pad when its shorter dimension is at least `600dp`; smaller split windows and folded foldables use Phone. Rotation of a phone does not turn it into Pad. Both layouts are touch-first and share navigation, ViewModel, playback and selection state. Android does not adapt for external keyboards, mice or trackpads (no hover states, shortcuts, focus rings or right-click menus), or foldable postures (tabletop/book). Cross-app drag is limited to deliberate exports of selected PDF ink and recognized text. Split windows are covered because Pad is decided from the available window. Preserve drafts and scroll anchors when the window changes; do not key pages by layout mode.
- **Navigation**: Android Phone uses the Material bottom `NavigationBar`; Pad uses a `NavigationRail`. On Phone the mini player sits above the bottom navigation. On Pad the global player and its progress track span the safe width below the rail and content. Center the cover on the rail and align the title with the content heading. Tap the cover or title to expand the player. Pin global Notifications (with unread badge) and Settings to the bottom of the Pad `NavigationRail` (allowing vertical scroll when window height is constrained), removing the redundant top-level `CatalogTopBar` on Pad's primary tabs (`发现`, `音乐`, `电台`, `书架`, `AI 助手`, `我的`). On Pad Music root, place the quick search trigger on the trailing edge of the `专辑 / 歌曲 / 艺人` tab bar; show a contextual top bar on Pad only when drilled into a sub-page (`canGoBack`) or during multi-selection. Phone retains `CatalogTopBar`. Web keeps the transport bar at the bottom of the viewport.
- **Android width thresholds**: Two window widths, all measured on the available window and aligned with Material window size classes: `600dp` makes Pad (rail navigation); `840dp` is the expanded width where two panes sit side by side, which equals `760dp` of content beside the `80dp` rail, so every split-pane and column rule below uses `760dp` content width. Between `600dp` and `840dp` Pad keeps a single pane with hierarchical navigation. Catalog lists and grids stop growing at `1180dp` and centre, the same reading width as the Web shell.
- **Android catalog and search**: Keep absolute server item positions and the same scroll state across layouts. Albums use two equal columns on Phone; Pad keeps the adaptive cover grid with a minimum cover width of `140dp`. Covers are square with `16dp` gaps, album titles occupy at most two lines and artist names truncate after one. Loading placeholders follow the same grid. Default album and artist browsing omits total counts; show result counts only for an active search. Album sort controls and track-row overflow icons use the secondary text colour, retaining the existing palette and `48dp` touch targets. The alphabet rail keeps its own column and content gap, fading while idle and restoring emphasis on scrolling or touch. On Pad, artists and playlists use cards of at least `260dp`; track lists show artist, album and tabular duration columns when content width reaches `760dp`. Narrower lists retain the stacked metadata row. All row menus retain `48dp` touch targets.
- **Android music tabs** — Align the top toolbars and leading edges of 专辑、歌曲、艺人. Keep album sorting left-aligned and start the alphabet rail below the tools. Highlight the playing track with a tinted background and one animated waveform on the left. Omit the edge stripe and trailing static equalizer. Disable the rail ripple (`indication = null`). On API 34+ use `SEGMENT_FREQUENT_TICK` on letter changes at least `22ms` apart. Let adjacent letters rise slightly with a Gaussian falloff. Respect system haptics and keep the waveform and rail still under reduced motion.
- **Android podcast and assistant**: On Pad with at least `760dp` content width (after navigation and insets), show a `260dp` subscription column beside podcast details, or a `240dp` conversation column beside chat. In Pad split-pane podcast view, omit the redundant back-navigation row in the right show detail pane while retaining the trailing `⋮` overflow action above the episode list. Present the unified podcast queue dialog on wide Pad (`≥ 840dp`) as a centered rounded modal workbench (`maxWidth = 1000dp`, `maxHeight = 760dp`) split into two panes (`待播单集` left, `新集规则` right), keeping the centered single-pane segmented view on Phone and narrow windows. Narrower windows retain hierarchical podcast navigation and the chat history dialog. The selected show/conversation stays shared across modes; each pane scrolls independently. Limit episode and chat reading width to `760dp`, centered in the remaining pane. With no selected podcast, keep subscription actions available and show one selection prompt in the detail pane.
- **Android player and queue**: Treat the safe drawing area as wide from `840dp` width and `480dp` height. When a wide fullscreen player (music or podcast) has at least `840dp` width and `600dp` height, open the queue as a refined full-height right-side floating panel (`width = 400dp`, matching the player's safe vertical stage height with `16dp` vertical and `24dp` trailing inset, `20dp` rounded corners, soft elevation shadow, warm archival surface, flat seamless rows without nested card-in-card chrome, track covers, subtle hairline dividers, and a light drag handle); enter and exit share one `240ms` `FastOutSlowIn` transform-and-fade transition (one frame under reduced motion); its close button, Back, the transport queue control and tapping outside dismiss it, and it overlays the player without shifting or resizing the stage, controls, or lyrics behind it. Narrower or shorter windows use a bottom sheet. Lyrics stay in place and the transport queue control is the entry point. Queue rows retain their drag handles, insertion feedback, edge scrolling, and accessible move actions.
- **Android podcast player**: Phones switch Cover and Article with one shared 240ms ease: the content cross-fades with a slight scale while the control area morphs continuously (button sizes, secondary rows and the speed/queue chips animate together) instead of swapping. Article mode uses a compact reading bar (progress, ±15/30s and play/pause); previous/next, speed and queue move into a `⋮` menu. On Phone, keep the Cover, Notes and Transcript tabs centred between the actions. On wide screens, keep the cover and full-size controls visible alongside the reading pane. Motion follows the app preference and Android system animation settings.
- **Android podcast cover balance**: Centre the artwork, episode title and show line as one group in the space between the header and controls. The group is at most `400dp` wide; measure the title (at most three lines), show line and their gaps first, then give the square artwork the remaining height, bounded by the group width. Keep `18dp` from artwork to title, `6dp` from title to show and `8dp` vertical group padding. Do not reserve blank space for an absent notice or impose a percentage height cap on the artwork. A visible sync or playback notice takes its actual space above the safe bottom edge; controls and notices remain reachable before artwork size is considered.
- **Android shared playback controls**: The compact mini bar ends with play/pause, output and queue or chapters. From 840dp on Pad, reserve equal leading and trailing space around the centre transport. Keep artwork and title on the leading edge, media-specific transport centred, and secondary actions, output and queue or chapters at the end. Use the compact layout if controls would overlap. In fullscreen playback, group collapse and output on the leading side, sleep and any additional actions on the trailing side. Keep this header with the playback column on wide screens. Align title and transport within a centred column up to `400dp` wide. Place favorites beside the title where supported. Keep play in the centre. For spoken audio, put backward/forward jumps immediately beside play and previous/next episodes or chapters at the ends. Preserve the landscape cassette deck keys in §6.9.
- **Android podcast alignment**: Group the episode favorite with its title. Keep the title, show credit and transport on the same reading measure as the cover where height permits. On Pad, place back, output and sleep controls over the playback column. Keep Notes and Transcript inside the reading column, aligned to its content inset. Give timestamps a separate column with tabular numerals. On Phone, keep the content tabs stable and the favorite reachable in reading modes.
- **Podcast transport feedback (all clients)**: Play, pause and buffering share one fixed icon slot inside the existing button. Cross-fade and scale the incoming icon from `0.88` to `1` over the shared `240ms` ease, without animating the outer button or restarting the transition when buffering ends. On reduced motion, replace the icon in the first frame and show a still loading indicator. The accessible action describes the current command, including pause/cancel while playback is being prepared. Mini players use the same slot instead of inserting a separate spinner that pushes adjacent controls.
- **Web transport glyph sizes**: Keep the slot at `24px`, `25px` in fullscreen controls and `20px` in receiver keys. Centre the 24px buffering SVG inside the fullscreen slot so the ring lands on whole pixels in the 54px button. The buffering ring makes one revolution in `900ms`; reduced motion keeps it still.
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

- 手指单击、双击、平移、缩放与笔输入分流。适宽下默认逐屏阅读，保留约 15% 的重叠内容，触底后下一次操作再换页。双击优先保持点击处的阅读行，减少动态效果时立即到位。
- 临时笔迹与正式笔迹在同一绘制帧交接，抬笔无空帧、重影或透明度跳变。只用公开 Android 接口，使用历史采样，预测只作预览，拒绝手掌与被取消的输入。悬停、压力、倾斜、侧键按实际支持启用。保持笔迹与页面同坐标，试写复用正式书写的笔触逻辑。
- 验收覆盖小字、折钩、轻重压、快写、荧光重叠、手掌先后接触、翻页和缩放。屏幕录制与模拟采样用于复核显示连续性，硬件手感需真机判断。参考 [手写笔质量指南](https://developer.android.com/develop/adaptive-apps/quality-guidelines/adaptive-app-quality/experiences/stylus) 和 [Ink 笔迹交接](https://developer.android.com/reference/androidx/ink/authoring/InProgressStrokesView)。

#### 专辑详情、目录与阅读

- Web 专辑头部桌面封面 120×120px、Serif 标题 28px，窄窗为 80×80px、24px，取消 34px 标题。曲数并入副标题，删除重复的 `.collection-stat`。下方按「年份 · 厂牌 · 流派」排一行，缺项连分隔符省略，`tags` 不铺第二排胶囊。简介最大宽 760px，默认两行，仅溢出时提供可访问的展开与收起，无简介零留白。
- Android Phone 顶栏显示「专辑」，88dp 封面旁显示 17sp Serif 专辑名。Pad 用 120dp 封面与 26sp Serif 专辑名，顶栏只留导航和操作。专辑名和简介各最多两行。点按封面、标题区、简介或 ⓘ 打开可滚动的专辑详情，保持曲目位置。长按名称或使用面板内的复制按钮复制完整文字。专辑操作栏保留播放、排序和整张下载，编辑简介、多选、专辑提问放在详情内。
- Android 曲库的歌曲行尾只显示 ⓘ，播放与多选手势保持独立。详情内提供常用快捷操作和更多歌曲操作。全屏音乐播放器保留更多操作，旁边提供同一资料入口。
- 音乐目录 `ALPHABET_RAIL_WIDTH = 28dp`、`gap = 4dp`，去掉左竖线，与 16dp 网格左缘协调。索引从排序区下方开始，拖动热区按 §5.2 向空白处扩展，不盖住卡片或排序按钮。
- 书架搜索与上传等高 56dp，Phone 上传用 56×56dp 图标按钮。紧凑筛选单行横滚。阅读器安全区内 `contentTopInset = 56dp + 16dp`，章节底栏等宽三栏，中栏保持居中，长标题截断。
- Android 有声书播放器的倍速、系列连播和章节入口排成一行。空间不足时保留倍速数字，系列连播和章节可改用带无障碍名称的图标。章节校对入口放在书架详情的行尾菜单里。

#### Web 模态弹窗与滚动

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

- Keep the request ID separate from the message. For expected failures such as sign-in, permissions, invalid input, conflicts, duplicates or quotas, give the user the next useful action. Omit references and copy controls. Hide actions known to be unavailable and handle permissions changing during use.
- For unexpected service, model or background task failures with a valid reference, offer a quiet **Copy diagnostic ID** action next to the failure. Keep the ID out of ordinary text, notifications and automatic announcements. If copying fails, allow manual selection. Do not invent a reference for an offline request.
- Keep full references available in dedicated diagnostics and diagnostic exports. Copy only the validated ID. Never include credentials, file paths, request content or raw responses.

### 5.5 Motion Continuity

#### 微交互与动效心法（Motion & Interaction Craft）

- 先判断能否被手势打断。可打断用 spring，从当前速度和位置接续。其余入场与退场用 ease-out，退场比入场快约 20%，同屏位移用 ease-in-out。常规动效 150–250ms，以上沿为限。高频操作优先即时反馈，保留已有明确指定的播放器时序。
- 按钮 `:active` 微按压，不移位或缩小命中区。浮层由触发点附近以 `scale(0.95–0.96)` 配合透明度展开。Web 遵守 §7，减少动态效果时直接到终态。React 进度条局部订阅，歌词仅更新高亮变化行，逐帧值不驱动页面或列表重渲染。
- Android 启用 Material 3 `MotionScheme.expressive()`，Spatial 物理弹簧控制几何，Effects 控制透明度等有界属性。同组几何共用进度，弹簧收敛即静止。用 `SharedTransitionLayout` 在 MiniPlayer 与全屏播放器间连续展开封面与标题，保持 `WildStringApp` 的 `catalogContent` 组合槽固定，返回时保留列表位置。
- 仅 Cover 皮肤在 Android 13+ 用 AGSL `RuntimeShader` 从封面采样低饱和暖调慢流背景。暂停、后台或减少动态效果立即停止帧驱动，Android 12 及以下回退静态模糊。Vinyl 与 Cassette 禁用此效果。逐帧验收转场时冻结背景，另验停止条件。


A transition reads as one movement only if every element that takes part in it, and the layout around them, changes continuously from the first frame to the last. A screenshot or a before/after comparison cannot show a second jump, so this is verified frame by frame.

- **One curve per transition.** Elements that move together share one duration and easing (the Android player uses `240ms` with the `FastOutSlowIn` curve). Staggered starts are allowed; separate durations are not.
- **Presence, not count.** An item that enters or leaves animates width, spacing and opacity from one `0..1` progress value. Layout that depends on how many items are visible (`SpaceEvenly`, equal-weight rows, `wrap`) must follow that progress instead of the count; otherwise the remaining items are re-spaced in the single frame where the finished item is removed. The final layout must equal the count-based one.
- **Both axes.** An element that exits by shrinking in one axis keeps its size in the other until it is removed, then the whole row jumps. Animate the axis that decides the container's size, or animate both.
- **One owner of the size.** While a parent's size is animating (a control bar changing height), the container that hosts the content does not run a second size animation behind it; fix the slot's edges from layout and fade or scale only the content.
- **Still after landing.** Once the duration plus the entry delay has passed, no element moves and no pixel of the animated area changes. A late repaint, a re-measure or a re-spacing is a defect, even if each state looks correct.
- **Reduced motion.** With the app preference or the system animation setting off, the layout lands in the first frame.

Acceptance for any change to a transition: record the animated edges per frame and check them against these rules; screenshots complement that check and do not replace it. Android steps the Compose clock by hand and checks the series with `MotionAssertions` (`app/src/sharedTest`), which is unit-tested on the JVM and reused by instrumented tests such as `PodcastTabTransitionTest`. Web has no shared sampler yet: sample the edges per frame in the test (on Web, `requestAnimationFrame` with `getBoundingClientRect()`), apply the same rules, and say in the delivery what was measured. Add a shared helper when the first transition on that platform needs one.

#### Web 播放时的按需更新

- 保持运动连续，避免为匀速旋转逐帧改写父容器的样式。优先用 CSS 或 Web Animations 驱动旋转层的 `transform`，保持反光、投影和读数稳定。暂停、缓冲、播放失败、视图隐藏或开启减少动态效果时停止装饰性旋转，恢复时沿用停下的角度。
- 进度订阅只交给实际显示进度的控件。磁带卷盘需要进度，封面和黑胶的旋转不需要。页面隐藏时停止可见性相关的绘制，保留音频播放、进度同步、投放和睡眠定时器。切回后先按当前媒体位置校准画面。
- 区分窗口失焦与页面隐藏。并排工作时可见的播放器仍显示真实状态。切换皮肤、展开或收起歌词、窗口重新获得焦点都不应重启音频。
- 听书和播客的时间更新仅驱动播放条、当前章节、跟读和系统媒体控件。切换到其他列表时，保留焦点和可见区附近的行，播放计时不得触发无关列表整页更新。已听完的行通过标记和字重区分，保留文本对比度。
- 比较性能时固定曲目、窗口、主题和播放状态，分别观察收起、黑胶、封面与磁带，以及无歌词、逐行与逐字歌词。分别记录主线程耗时、绘制与实际设备能耗。首屏解析与持续播放分开评估，不能用单个进程的 CPU 百分比推断 GPU 利用率。

---

## 6. Core Component Specifications

### 6.1 Track List & Card Rows (Web Track Table)
- **Header Bar**: Sticky column headers (`歌曲`, `艺人`, `专辑`, `时长`) on `var(--surface)` with `1px` bottom border.
- **Row Styling**:
  - Rounded card row (`10px` radius, `padding: 8px 12px`, `6px` vertical gap) with `var(--surface)` fill and `1px solid var(--border)`.
  - **Currently Playing State**: Fill shifts to `var(--row-active)` (theme values from §3), border tints to `var(--accent)` at 45% opacity, with a `3px` vertical `--accent` pill indicator on the left edge and a `speaker.wave.2.fill` icon on the right.
  - Artist and Album names are interactive links that navigate directly to the Artist or Album detail view.

### 6.2 Daily Recommendations & Rankings (`每日推荐` / `收听排行`)
- **Top Segmented Switcher**: `每日推荐 | 收听排行` (`220px` width). When `收听排行` is active, right-aligned segmented pickers switch Scope (`我的 | 大家`) and Period (`7 天 | 30 天 | 全部`).
- **Compact Daily Hero Card**:
  - `16px` radius panel (`var(--surface)` with `1px` border).
  - **Left**: `84×84` **2×2 Cover Mosaic** (`12px` outer radius, `6px` inner cell radius, `4px` gap) composed from the first 4 recommended tracks.
  - **Center**: Date badge capsule (`11月3日 · 今日推荐`), optional `AI 整理` sage capsule, display serif title (`今天，听点喜欢的`), and source breakdown subtitle (`15 首 · 6 首来自收藏与常听，9 首来自曲库探索`).
  - **Right**: Prominent `播放全部` coral button above secondary compact buttons (`换一批`, `保存歌单…`, `挑选歌曲`).
- **Web 找歌预览**：生成后收起请求表单，保留原文。可编辑歌单名、首数、总时长、试听与保存放在曲目滚动区上方。候选行以 64px 为最小高度，封面 44px，双行显示歌名与艺人、理由。列表按窗口高度的 44% 向下取整到完整行，显示 3–7 行的空间，短歌单按内容收缩。可用宽度不超过 600px 时收起编号和时长，封面改为 40px；不超过 360px 时收起封面。移除放入行菜单，调序入口在悬停、键盘聚焦或触屏时显示。
- **Per-Track Recommendation Reason**:
  - Each track row displays its specific provenance (`来自红心曲目的同专辑作品`, `探索曲库中尚未听过的歌曲`) in `var(--olive)` directly beneath the track title, using the Recommendation Reason / Tag size from §4.

### 6.3 Podcasts (`电台`) — Two-Pane Master-Detail
- **Left Sub-pane (`260px`)**:
  - Header (`我的订阅` / `全部节目`), rounded search input (`搜索节目`), and subscribed show cards (`44×44` cover, title, author, `99 未听 · 100 集`, coral checkmark).
- **Right Detail Header**:
  - `92×92` show artwork (`12px` radius), `24px` title, author, and positive availability copy: `共 100 集 · ` + coral `还有 99 集可听`.
  - Header action buttons:
    - Unified `待播列表` button opening the pending queue sheet/dialog (the ordered queue only, with `▶ 播放全部` and item-level play/remove controls). The per-show `新集自动待播` rule has no row of its own: it lives in the `已关注 ⌄` menu on the show page (a `新集待播` header with the three choices `自动加到队尾`, `自动加到最前`, `仅关注`, current one checked, then `自动下载` and a red `取消关注`), and the button shows the active rule as `已关注 · 队尾` (the quiet default `仅关注` adds no suffix). The rules tab remains the central management entry; redundant auto-limit spinbox/stepper stays out of the primary UI.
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
- Warm canvas header with result counter (`共 N 项匹配`), primary `播放歌曲` button when track matches exist, `10px`-radius elevated search input (`var(--surface-input)` with focus accent ring), and category filter capsules (`全部`, `歌曲`, `专辑`, `艺人` with counts).
- Unified results view displaying interactive Track cards, Album grid cards (`148px` cover + `10px` card frame), and Artist horizontal cards (`48×48` circular avatar + album/track counts + chevron).

### 6.5 AI Music Assistant (`音乐助手`)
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

### 6.7 Music Vinyl Player

- With no valid saved music player style, default to Vinyl. Preserve an existing explicit Cover, Vinyl, or Cassette choice; changing this default must not overwrite it. Podcast playback keeps its own presentation.
- Vinyl sits on the theme canvas from §3, with restrained dark olive grooves and a slender tonearm. The disc uses `#2E2A25`, `#0F0D0B`, and `#221E1A` (warm black), with warm `#C8BFB2` hairline grooves whose opacity drifts between 3% and 8% so the disc reads as pressed rather than printed. There is no center dot or spindle: the circular artwork occupies 58% of the disc diameter on Android and approximately 44% on Web. Keep the grooves, sheen and stylus outside the artwork. Use the display face for the track title, tabular figures for time and audio quality, and the theme accent for the primary play control.
- On a wide Android player, let the visual and controls use available space up to 480dp, with lyrics alongside and the queue presented as in §5.3; preserve the safe area and adapt to shorter windows without fixed-height filler.
- The disc and arm reflect actual playback, including buffering and failure; stop decorative motion while inactive or when reduced motion is requested. Keep cover preview, lyrics, queue, transport and existing style choices accessible in the native layout.
- Keep Vinyl on the theme canvas without a full-screen blurred artwork layer. Anchor the disc shadow below the rotating layer with the same upper-left light as the arm. For Cover and Cassette, reuse static artwork effects until the artwork or theme changes.
- A fixed room-light sheen rests on the disc while the grooves rotate beneath it, as two point-symmetric soft wedges, each about 30° wide with a smooth rise and fall (0% at the edges, at most 12% warm white on the centre line, no hard edges or hairlines). Radially they fade out near the label and at the rim, peaking between 55% and 85% of the disc radius; the disc fill carries no second static highlight, so the wedges are the only light source. The wedges never rotate with the platter. Three irregular smooth dark track-separation rings interrupt the grooves, each spanning approximately 4% of the disc radius. A 2px dark pressed rim and 1px faint bright edge seat the centre artwork into the label area; the disc edge stays subdued instead of looking moulded. Light falls from the upper left, with the arm and pivot casting restrained shadows 3px toward the lower right. The arm is a slim matte warm-metal bar (`#4A443D` → `#B4AA9C` → `#5A534A`, soft centre highlight, never chrome or green) or capsule on a warm-black pivot (`#26221F`) with a warm-black headshell (`#2B2723` → `#5A524A`) carrying a theme-accent stylus tip, pivoting between rest and engaged over the outer grooves. A soft contact shadow sits under the disc and does not rotate; the disc rim is a dark pressed edge with at most a 10% hairline highlight, never a bright ring.

### 6.9 Android Cassette Player

- Cassette is one of the music player styles alongside Cover and Vinyl; Vinyl stays the default, and an explicit style choice is preserved. The switch lives in the player `⋯` menu and the appearance settings.
- The body is drawn at a `1 : 0.62` width-to-height ratio with corner radii of `6%` width and `10%` height. The shell runs `#6F7860` → `#39422E` → `#192015`, carries at most `12%` warm-white sheen from the upper left, a `1.2dp` bevel (lit top-left, dark bottom-right) and a contact shadow to the lower right, matching the vinyl light direction.
- The window sits at `14.2%` of the width and `46.5%` of the height, spans `71.6%` × `34.5%`, and is seated in a `16dp` rounded well. Four screws at `1.7%` of the width radius sit in the corners; a trapezoid head plate spans `28%–72%` of the width at `83%` of the height with one slim head opening and two alignment holes.
- The label paper runs `#ECE2CB` → `#E6D9BE` under a `1.2%`-of-width accent rule. At `≥180dp` show the brand line `撒野 / WILDSTRING`; the title always shows. The second line puts `DISC n · TRACK nn` in Caveat handwriting on the left and the artist, right-aligned, on the right; a missing artist stays blank rather than reading "unknown". Two `1dp` rules at `22%` ink separate the lines. Type scales with the cassette width and clamps: brand `6–9sp`, title `9–17sp`, note `9–15sp`.
- Tape packs use radii of `0.30–0.46` of the window height and conserve tape area (square interpolation between the two radii), so the supply pack shrinks as the take-up pack grows. Tape speed is constant, so angular speed is inversely proportional to the radius (reference `0.388` of the window height); angles accumulate instead of sharing one phase, so a changing radius never jumps. The two strands are outer tangents of the packs, offset by half the tape width and joined by a short fading arc where the outer layer peels off.
- Seeking winds both packs in the seek direction: a `0.9s` extra spin that eases out (at most `1.1×`). Pause and reduced motion stop it.
- Portrait pins the cassette to the top and crops the square canvas to the `1 : 0.62` body. Below it sits a fixed-height lyric frame; the loading skeleton, synced lyrics and the empty state share that frame so the cassette, title and controls never move when lyrics arrive or a track changes.
- With no lyrics, show one short public-domain verse about freedom plus its attribution. Chinese and English decks hold 47 and 39 verses; a shuffled deck shows every verse once before repeating, one verse per track, with a `400ms` crossfade (instant under reduced motion).
- Landscape deck (cassette style only): shown in a landscape window, including naturally rotated tablets. On phones it can also be entered from the menu `横屏` item, or by the prompt after the phone has been held sideways on a stand for `4s` even with auto-rotate off. It is a full-bleed gradient surface (`#2B2822` → `#211F1A` dark, `#E9E6DA` → `#DAD6C7` light) with `18dp` padding. The left column holds the cassette (body `1 : 0.62`, up to `58%` of the width and `480dp`), a `4dp` gap, the inline one-line progress and a `6dp` gap above six `54dp` keys at `9dp` radius (previous, play/pause, next, queue, favorite, sleep); the keys wrap into two rows when needed. The right column holds the compact title and lyrics, with playback mode, more actions and collapse controls at the top. The queue follows §5.3 without replacing the lyrics. Keys travel `3dp` in `90ms` while pressed and spring back; state shows in the icon colour, not a latch. A manually entered landscape session hides system bars with swipe-to-reveal; natural tablet rotation retains them and respects the safe area. Back closes the queue first, then leaves manually entered landscape or collapses the player.
- Lying flat or shaking the phone never triggers the landscape prompt. The prompt hides after `10s`, and the phone must be put upright again before it can appear once more.

---

## 7. Guardrails for UI Generation (Do's & Don'ts)

- **DO** use the exact warm paper (`#F6F3ED`) / olive stone (`#EEEEE5`) / warm carbon (`#181614`) / terracotta (`#BC5438` & `#E98A6D`) palette across all screens.
- **DO** keep border radii consistent: `16px` for hero panels and Web dialogs (`var(--surface)` body, `var(--modal-backdrop)` + `blur(4px)`, `var(--modal-shadow)`, circular close button, and `--surface-subtle` `12px`-radius grouping sub-cards for multi-section setting/tool dialogs with clear primary / secondary / danger hierarchy), `14px` for cards, `10px–12px` for track/episode rows, `999px` (capsule) for filter chips and primary pill CTAs. When nesting rounded shapes with `gap < 32px`, follow `inner radius = outer radius - gap` (for values `> 2px`) so concentric corners align cleanly.
- **DO** style native Web form controls consistently: native checkboxes and radios use `accent-color: var(--accent)`; native `<select>` controls use `appearance: none` with `var(--select-chevron)` at `right 12px center` and `padding-right: 36px` (local rules use `background-color` and preserve trailing padding, never clobbering the chevron with `background:` / `padding:` shorthands or `appearance: auto`).
- **DO** maintain strict visual and baseline alignment across side-by-side cards, table columns, and action bars; apply `1px–2px` optical centering adjustments for play triangles inside circles and icons beside text.
- **DO** ship every interactive surface with complete states (`Hover` and visible keyboard `Focus` on Web only, `Active`, layout-matched `Loading`, actionable `Empty`, and inline `Error` / permission feedback). System and error messages must stay calm and specific ("what failed + what to do next"), without exclamation marks or filler copy.
- **DO** grey out completed podcast episodes and hide their progress bars so only partially played episodes show progress bars.
- **DON'T** clutter high-frequency listening views with marketing slogans, redundant helper paragraphs, or decorative secondary badges—if a screen needs explanatory text to be understood, fix the layout hierarchy instead.
- **DON'T** introduce cold blue, neon purple, or pure black (`#000000`) backgrounds, or stack heavy drop shadows on bordered cards; rely on spacing, `1px solid var(--border)` strokes, and subtle surface tonal shifts for depth.
- **DON'T** use olive or sage as a surface, chip or button fill in the dark theme; use `--nav-active`, `--accent-container` or `--accent-tint`. Olive remains a text colour.
- **DON'T** animate layout properties (`top`, `left`, `width`, `height`) on Web or attach unthrottled scroll listeners; animate only `transform` and `opacity` and always respect `prefers-reduced-motion`. Native clients may animate size where §5.3 asks for it, under the continuity rules in §5.5.
- **DON'T** place destructive buttons (`取消订阅`, `删除`) next to primary `播放` / `继续收听` buttons; always place them inside the `⋯` menu.
