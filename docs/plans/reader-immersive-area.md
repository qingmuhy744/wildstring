状态：已实施

# Android 电子书全屏正文可用高度

## 目标与边界
EPUB 和 TXT 隐藏顶栏后回收工具栏空间，保留安全区与正文边距。滚动及分页均适用，不改变 PDF、阅读进度格式或系统栏策略。

## 方案
正文按最终可用高度排版，位移和顶栏共用过渡进度。滚动保留段落内偏移，分页按已有字符锚点找回阅读位置。工具面板、选区和伴听控件仍独立。

## 验收与回滚
按 L2 在手机、平板上检查浅深色。扩展 BookReaderSelectionTest 的正文位置断言，覆盖切换、返回和减少动态效果。复查 BookReaderPanelMotionTest、PadLayoutTest 及 BookshelfRealBackendTest 的外框与正文区别。按 DESIGN.md 验证首行边距。回退本次修改可还原旧布局，无需迁移数据。
