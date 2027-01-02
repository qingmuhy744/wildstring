状态：已确认

# Android 沉浸阅读和系统栏

## 目标
按 F1 与 P1 修复沉浸阅读、朗读正文重排、浮条遮挡和系统栏色差。

## 不碰的边界
仅修改 Android，不改接口和播放统计，不发布。设备截图保留在临时目录。

## 方案
系统栏显隐兼顾横屏播放，正文滚入顶栏区域，稳定分页边界。朗读高亮只绘制背景和竖线，复用选文动作，播放和错误归入同一张卡片。安全区内移，背景延伸到系统栏并关闭系统对比度遮罩。

## 验收（按 AGENTS.md §3 定级）
L2 加 Android Release。更新 BookReaderSelectionTest 旧 72dp、段首按钮、错误与回连断言，检查 BookReaderPanelMotionTest 顶栏进出、PadLayoutTest 搜索位置、TrackFavoritesTest 与 WildStringScreensTest 系统栏和浮条，复核 BookshelfRealBackendTest 对顶栏的依赖。Phone、Pad 双主题截图测量，验证全屏、选文、段落切换、缺模型和自定义纸色。

## 风险与回滚
重点核对阅读坐标、手势热区、横屏冲突和安全区变化。按本地提交回退，交付前删除计划。
