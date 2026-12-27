状态：已实施

# Android 实体键鼠、悬浮输入法与语音输入

## 目标

同一段操作能在键盘、触摸板、触屏和语音之间接续。先保证不丢字、不误发、不误翻页、不误控播放，再改善滚动和键盘效率。以安卓平板配触摸板键盘为首要场景，兼顾手机和窄分屏。本轮先打通高频路径，按验证结果补齐其余适配。

## 不碰的边界

- 先处理已明确的输入与阅读问题。实体配件与第三方输入法的实际表现留给真机核对。
- 语音输入先按用户在系统或第三方输入法里听写处理。沿用原有文本框，不新增录音权限、常驻麦克风、语音唤醒、语音命令或转写服务。语音输入法自行处理麦克风、候选词和权限。
- 触摸板、鼠标、触屏、手写笔都能在同一会话中使用。接入键盘不改变终端权限，不强制改变窗口布局或要求系统隐藏软键盘。
- 保留[现有外接键鼠操作](sidebar-pad-input.md)、[文字阅读器返回顺序](android-reader-back-focus.md)和[终端分工](media-rbac.md#终端分工)。不改 Web、服务端、账号授权和媒体格式。

## 第一版实现

- 书架和阅读器支持当前范围查找。书架、播客探索、章节筛选保留预编辑文本，等选词后更新结果。音乐保留原入口。
- 登录页不随底部输入法高度归零强制回到顶部。曲库索引和听书控制按底部实际占用让位。
- 主助手中实体 Enter 换行，明确点击发送或输入法提交发送动作才提交。候选阶段的输入法发送动作不提交。超限会保留文字，便签可暂存本地草稿。服务端提交失败后可修改重试。
- PDF 触摸板和滚轮复用已有的页面滚动。正文和分栏差异见[书架契约](../../contracts/bookshelf.md)。外设、语音和焦点交接列入[真机清单](android-input-trial.md)。

## 方案

### 三条优先验证的使用路径

| 使用场景 | 操作顺序 | 首要验收结果 |
| --- | --- | --- |
| 边读 PDF 边记笔记 | 触摸板双指滚到下一页 → 用笔批注 → 悬浮输入法听写便签 → 键盘改词、保存 → 回正文 | 滚动不落笔，笔迹仍在原页。重开便签文字无缺漏，返回正文后页码、缩放和位置正确 |
| 边听边问 | 播放音乐、播客或有声书 → 在助手或阅读问答中听写 → 选中一句改写 → 显式发送 → 返回 | 只发送一次最终确认的文字。候选确认、停顿和结束听写不发送，原播放队列不变 |
| 从搜索到编辑 | 拼音或听写查找书架笔记 → 触摸板选择结果 → 打开编辑 → 切窄分屏或接拔键盘 → 取消或保存 | 输入词、光标、选区和未提交草稿不因设备变化丢失。关闭后回到原结果和滚动位置 |

### 优先验证和改进

P0 优先检查无法完成操作、误触和内容丢失。P1 检查效率与设备切换，若复现无法阅读、误发送或丢稿，提升至 P0。以下条目需要验证后再定改法。

| 优先级 | 检查点 | 现有依据与拟验收行为 |
| --- | --- | --- |
| P0 | 输入与快捷键冲突 | [全局按键](../../frontend/android/app/src/main/java/com/wildstring/app/MainActivity.kt)已有编辑器判断。先验中文选词、空格、回车、方向键、翻页键、Esc 和系统返回。编辑或有候选词时不得误触播放、翻页、退出或发送。焦点在按钮或滑杆时只执行该控件的动作 |
| P0 | 悬浮键盘遮挡与页面跳动 | [登录页](../../frontend/android/app/src/main/java/com/wildstring/app/ui/WildStringApp.kt)、[歌词编辑](../../frontend/android/app/src/main/java/com/wildstring/app/ui/LibraryManagementTools.kt)和 [PDF 批注](../../frontend/android/app/src/main/java/com/wildstring/app/ui/PdfNotes.kt)均用底部占用高度决定部分布局。分别核对是否正在编辑、输入法是否可见、窗口实际被占多少。悬浮移动时不整页跳动、不滚回顶部、不重复加底部空白。输入框、当前行和保存／发送操作可通过滚动或调整面板露出 |
| P0 | 听写改写与提交 | [主助手](../../frontend/android/app/src/main/java/com/wildstring/app/ui/AgentWorkspace.kt)支持发送按钮及输入法发送动作。用分段上屏、整句回改、补标点、中间插入、撤销、取消听写和发送失败验证最终文本。保留明确的发送动作，不能用文本变化、键盘关闭、焦点离开或静音判断用户已经确认 |
| P0 | 长文本与草稿 | [听书提问](../../frontend/android/app/src/main/java/com/wildstring/app/ui/ListeningRecap.kt)和 [PDF 便签](../../frontend/android/app/src/main/java/com/wildstring/app/ui/PdfSticky.kt)当前会拒绝超限的整次文本变更。用接近上限的草稿再听写一整句。应保留原文，明确提示超限并允许修正，不能静默丢句或截断后自动提交。验证保存后重开、断网重试与切换输入方式 |
| P1 | 触摸板和鼠标阅读 PDF | [单页视图](../../frontend/android/app/src/main/java/com/wildstring/app/ui/PdfPageView.kt)与[连续页面](../../frontend/android/app/src/main/java/com/wildstring/app/ui/PdfPageStrip.kt)的拖动路径有手指判断，需单独验证指针滚动。左键命中正文和工具，双指和滚轮平滑滚动，跨页连续，反向操作可打断。右键、悬停和滚动不得落笔、选错相邻页或改变书写工具 |
| P1 | 混合输入下的搜索 | [音乐搜索](../../frontend/android/app/src/main/java/com/wildstring/app/ui/LibraryChrome.kt)保留预编辑文字，[书架](../../frontend/android/app/src/main/java/com/wildstring/app/ui/BookshelfScreen.kt)直接读取搜索文本。对比音乐、书目、笔记、播客与章节。预编辑不触发无效远端查询或空结果闪烁，已提交文字保持原有实时或手动搜索方式。旧结果不得覆盖新词，清空后不回填 |
| P1 | 听写与音频焦点 | 分别验证原先播放、暂停、听写途中手动暂停或切换内容。记录输入法实际是否触发音频焦点变化。系统短暂降音或暂停时，按原播放意图恢复，不强制重播、不重复上报。键盘出现本身不触发暂停 |
| P1 | 键盘和指针导航 | [曲库](../../frontend/android/app/src/main/java/com/wildstring/app/ui/CatalogInput.kt)已有次键操作，先保留现有 Ctrl+F、Ctrl+P 和菜单行为。复核 Tab、Shift+Tab、复制粘贴、全选、撤销、右键、菜单键和 Shift+F10。左右分栏、歌词、播放队列、弹窗分别测试，滚动只作用于目标区域。菜单关闭后焦点回到原项，滚动或切换触控后焦点可见。只关最上层，正文无浮层时一次返回退出 |

**判断依据**。安卓分别提供[窗口可见性与占用信息](https://developer.android.com/reference/android/view/WindowInsets)和[文本预编辑、提交接口](https://developer.android.com/reference/android/view/inputmethod/InputConnection)。当系统未提供可靠的悬浮位置时，以手动滚动和可达的操作区兜底，不猜测键盘坐标。触摸板事件可能表现为[鼠标来源](https://developer.android.com/reference/android/view/InputDevice#SOURCE_TOUCHPAD)，验收要同时看实际操作和[滚动事件](https://developer.android.com/reference/android/view/MotionEvent#ACTION_SCROLL)。

### 本批选择与后续选项

- **查找范围**。正文用 Ctrl+F 打开本书搜索，在书架沿用书目或笔记范围，在音乐里查曲库。弹窗和编辑器优先处理自己的按键。
- **多行助手输入**。本批保留实体 Enter 换行，未新增 Ctrl+Enter 快捷键。歌词、笔记和批注中的换行不触发发送。
- **触摸板扩展操作**。先验证双指竖向滚动和次键菜单，再决定是否增加横向切页、捏合缩放或更多页面的右键菜单。保留系统返回和现有触控入口。新增入口或改变手势前给出两套交互方案。

## 验收

本批与权限改动一起按 [L3](../../AGENTS.md) 验收，遵循 [DESIGN.md](../../DESIGN.md) 的键盘、焦点和窗口要求及[截图矩阵](../screenshot-matrix.md)。先用合成数据复现，再为有证据的问题补回归。

- **实体设备**。优先使用常用平板、配套键盘触摸板及日常输入法，补手机。平板横屏、竖屏和窄分屏分别试键盘接入、断开、接入时仍显示软键盘。对比停靠、悬浮及输入法支持时的分离布局。拖动悬浮键盘经过输入框、候选栏、选区、便签与底部按钮。特别检查接入实体键盘后能否在不拔键盘的情况下调出输入法进行听写，以及蓝牙或键盘断开后能否接着编辑。实机记录型号、系统、输入法版本和操作顺序，不记录私人文字、剪贴板、语音或凭据。
- **语音实测**。用测试短句「海边的风很轻」改成「海边的风非常轻柔。」再用实体键盘补第二行。核对改写后只保留一份、光标可继续编辑、保存重开一致。测试拒绝麦克风、打断、取消、无网络和重试，区分输入法未返回文字与应用收到后丢字。输入法听写入口不可用时仍能手工编辑。
- **已有自动化入口**。已用 `git grep` 核对下表。实施时先查旧断言，优先扩展现有用例。模拟文本提交不代表语音识别实测，注入鼠标滚轮不代表实体触摸板实测。

| 对应故障 | 可复用的 Android 测试 |
| --- | --- |
| 输入时误控播放、菜单关闭失焦、滚轮误点 | `NativePlaybackTest`、`ContinuousCatalogTest`、`PadLayoutTest` |
| 中文预编辑、光标插入、重复查询、误发送 | `CatalogInputGestureTest`、`AgentWorkspaceTest`、`BookReaderSelectionTest` |
| PDF 跨页漂移、笔迹误触、便签保存或返回异常 | `PdfInputFrameTest`、`PdfContinuousScrollTest`、`BookshelfRealBackendTest` |
| 临时失焦后误恢复播放或多次上报 | `PodcastTransportServiceTest`，另补音乐和有声书场景 |

## 风险与回滚

按输入场景拆分验证，复用已有快捷键、滚动、文本编辑和音频焦点处理。避免全局拦键、重复处理滚动或用固定偏移补偿悬浮键盘。若改变布局或过渡，补浅深色截图和逐帧验收。按改动点独立回退，不改变原有书籍、笔记和进度数据。

## 后续反馈

继续按「页面、设备与输入方式、操作顺序、预期和实际结果」补充。缺少实机证据的条目保留待验证状态。后续按实机反馈评估扩展快捷键与手势。
