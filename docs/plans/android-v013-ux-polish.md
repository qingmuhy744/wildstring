状态：已确认

# Wave 9F Android 阅读、整理与分轨

## 目标
落实已确认的 1A、2A、5A、Z1A、Z2A、Z3A，修复 A1–A8 和 #10。

## 不碰的边界
只改 Android，不改版本、发布、其他端与 Home 环境，不推送。最后单独提交移除此计划。

## 方案
保留整理台导航与草稿，目录及阅读问答跨 840dp 切换保态。EPUB、TXT、PDF 共用设备本地热区模型与覆盖编辑层，选词和缩放优先。波形拖动同步切点，试听与全局播放互斥。补配置变化、渠道禁用及错误本地化。

## 验收（L2）
- PadWorkbenchTest 原窄屏隐藏入口、ArchiveNavigationTest 权限、WorkbenchContractsTest 校验需区分入口与已进入的层，补 1280 到 800 的选中项与草稿断言。
- PdfInkTest 原边缘命中与手势模式、BookReaderSelectionTest 选词及工具、BookReaderPanelMotionTest、BookshelfRealBackendTest 检查布局与手势。增加边界、预设、配置隔离与选区测试。
- TrackSplitTest 增加拖动输入与试听验证，新增渠道错误、禁测与书籍格式提示测试。
- check-fast、ui-tokens、test-affected-desktop、android-pr-ci、android-ci，双模拟器三种方向尺寸、浅深色截图及操作检查。

## 风险与回滚
重点防止状态随分栏重新创建、点击抢占选词或双击、试听叠音。按功能回退对应本地提交。
