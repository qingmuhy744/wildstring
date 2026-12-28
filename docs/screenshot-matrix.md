# 截图矩阵与定向用例

按[项目约定](../AGENTS.md)选择验收范围，按[设计规范](../DESIGN.md)判断布局与交互。先选与用户问题相符的用例，明确要看哪个画面、操作后应发生什么。截图矩阵目前集中在**播客接续**，其他任务直接使用下列定向用例或补测相应路径。

## 按任务找证据

- **Web 导航与焦点**。[管理中心](../frontend/web/tests/settings-navigation.spec.ts)检查宽窄窗切换、焦点、逐帧位置、权限与返回。[长列表与弹窗](../frontend/web/tests/browse-real.spec.ts)检查滚动恢复、滚轮边界和嵌套关闭。[表单焦点](../frontend/web/tests/helpers.ts)和[播放按钮](../frontend/web/tests/podcast-presentation.spec.ts)提供采样示例。
- **PWA**。[独立窗口与更新](../frontend/web/tests/desktop-pwa.spec.ts)使用隔离浏览器配置，分别检查安装后安全区、重复入口和更新时的播放连续性。离线使用[离线音乐用例](../frontend/web/tests/playlist-offline.spec.ts)。
- **Android 手机与平板**。[导航返回](../frontend/android/app/src/androidTest/java/com/wildstring/app/NativeNavigationTest.kt)检查原位置与播放状态。[平板分屏](../frontend/android/app/src/androidTest/java/com/wildstring/app/PadLayoutTest.kt)检查切换窗口后选中内容和可见单集。[实体键鼠](../frontend/android/app/src/androidTest/java/com/wildstring/app/ContinuousCatalogTest.kt)和[输入法与触控](../frontend/android/app/src/androidTest/java/com/wildstring/app/CatalogInputGestureTest.kt)分别验证。
- **Android 位置与动效**。复用 [MotionAssertions](../frontend/android/app/src/sharedTest/kotlin/com/wildstring/app/MotionAssertions.kt)，参照[正文位置](../frontend/android/app/src/androidTest/java/com/wildstring/app/BookReaderSelectionTest.kt)和[分段控件边界](../frontend/android/app/src/androidTest/java/com/wildstring/app/BookPlayerActionsTest.kt)。注意设备测试可能关闭动画，流畅度另在开启动画时检查。

Web 的 `make test-affected-desktop` 依据变更选择用例，核对实际运行名单。[Web 测试分组](../scripts/web_suites.py)列出各套件的隔离数据。Android 按[开发说明](development.md#android-本地与远程设备调试)选择模拟器和测试类，普通构建不提供设备证据。命令入口见 [Makefile](../Makefile)。

## 播客接续截图

- `make shots ARGS="web --list"` 或 `make shots ARGS="android --list"` 只列状态。可用 `--state` 按页面、状态或二者组合筛选。先核对清单，再用 `make shots ARGS="web --quick --state settings"` 等命令采集。筛选限制归档范围，底层测试仍会走完整流程。
- 查看 `artifacts/shots/<platform>/index.md` 和对应 PNG。每次采集会替换该平台目录。比较改前改后或两台设备时，先将上一轮保存到独立目录，标明提交、设备和状态。不要混用旧产物。
- `quick` 行要求当前选择和设备的截图齐全。缺图或执行失败时返回非零。`manual` 行由执行者按需单独复查，缺少证据标为未验证。`--window` 只打印窗口检查说明。逐张确认标注的目标确实在画面内，未被浮层或播放器遮挡。对比主题时使用相同数据和操作状态。
- 矩阵列名和顺序供[截图脚本](../scripts/agent_shot.sh)解析。新增自动行要核对实际测试触发点和产物映射。文件名为 `<page>-<state>-<theme>-<width>.png`，宽度标记仅表示该用例的采样范围。

## 矩阵

| platform | page | state | themes | widths | layer | how | shows |
| --- | --- | --- | --- | --- | --- | --- | --- |
| web | podcasts-show | normal | light,dark | 1360,390 | quick | frontend/web/tests/podcast-progress.spec.ts::续听界面桌面与手机浅深主题视觉证据 | 节目页，续听进行中的单集行与进度徽标 |
| web | podcasts-show | resume-notice | light,dark | 1360,390 | manual | 在节目页播放已完成单集，先等提示条出现再截图 | 检查行内完成状态和页面提示是否重复 |
| web | podcasts-show | all-completed | light,dark | 1360,390 | manual | podcast-player.spec.ts 已标完第 2 集，但只截项目默认宽度；需要手工在节目页把全部单集标为听完后截图 | 全部单集已听完时的节目页，无续听入口 |
| web | podcasts-show | loading | light,dark | 1360,390 | manual | 断开测试 API 或在 devtools 里延迟 `/api/v1/podcasts` 响应后截图 | 节目页骨架/加载态 |
| web | podcasts-show | empty | light,dark | 1360,390 | manual | 用无单集的节目 fixture 打开节目页 | 空单集列表与下一步操作 |
| web | podcasts-show | error | light,dark | 1360,390 | manual | 让 `/api/v1/podcasts` 返回 5xx 后打开节目页 | 平静的错误说明与重试 |
| web | resume-dialog | ask | light,dark | 1360,390 | quick | frontend/web/tests/podcast-progress.spec.ts::续听界面桌面与手机浅深主题视觉证据 | 「播客单集进度」询问弹窗 |
| web | podcasts-show | conflict | light,dark | 1360,390 | quick | frontend/web/tests/podcast-progress.spec.ts::续听界面桌面与手机浅深主题视觉证据 | 节目页冲突提示（用本机进度）与播放条 |
| web | settings | podcast-resume | light,dark | 1360,390 | quick | frontend/web/tests/podcast-progress.spec.ts::续听界面桌面与手机浅深主题视觉证据 | 个人设置里的播客单集接续选项 |
| web | settings | podcast-resume-error | light,dark | 1360,390 | quick | frontend/web/tests/podcast-progress.spec.ts::续听界面桌面与手机浅深主题视觉证据 | 个人设置保存失败时的错误提示 |
| android | podcasts-show | normal | light,dark | phone,pad | quick | PodcastResumeUiTest | 节目页，续听单集行 |
| android | podcasts-show | resume-notice | light,dark | phone,pad | quick | PodcastResumeUiTest | 同步失败时浮动提示 |
| android | podcasts-show | all-completed | light,dark | phone,pad | manual | 模拟器上手动把全部单集标为听完后 `adb exec-out screencap -p > x.png` | 全部单集已听完的节目页 |
| android | player | conflict | light,dark | phone,pad | quick | PodcastResumeUiTest | 播放页冲突提示「用本机进度」 |
| android | player | takeover | light,dark | phone,pad | quick | PodcastResumeUiTest | 使用本机进度后，冲突提示已消失 |
| android | episode-menu | normal | light,dark | phone,pad | quick | PodcastResumeUiTest | 单集操作菜单（进行中单集） |
| android | episode-menu | completed | light,dark | phone,pad | quick | PodcastResumeUiTest | 单集操作菜单（已完成单集，出现「标为未听」） |
| android | ask-dialog | ask | light,dark | phone,pad | quick | PodcastResumeUiTest | 开始收听前的询问弹窗 |
| android | settings | podcast-resume | light,dark | phone,pad | quick | PodcastResumeUiTest | 播客设置页的续听方式 |

## 设备与覆盖范围

Android 通过 [PodcastResumeUiTest](../frontend/android/app/src/androidTest/java/com/wildstring/app/PodcastResumeUiTest.kt) 每次只采当前设备。用 `ANDROID_SERIAL` 指定隔离模拟器，分别运行 Phone 和 Pad。未运行的尺寸在报告中单列。具体屏幕与实体键盘配置遵守[项目约定](../AGENTS.md)。Web 这组用例附带手机宽度截图，其他页面沿用既有验收分级。
