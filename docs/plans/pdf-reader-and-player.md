状态：已实施

# PDF 原版阅读和 Android 平板标注试用

## 目标

Web、Android 手机与平板按原版页阅读 PDF 并同步页码和本人笔迹。仅 Android 平板提供手写笔标注。EPUB、TXT 继续使用文字标注。歌曲详情把更多操作移到标题栏，宽屏音乐、播客与听书将收起、投放移到左侧安全边距，保持封面和控制区对齐。

## 范围与方案

- 服务端按页生成受书库权限保护的页面图，客户端使用相同版面，沿用阅读进度接口。笔迹以账号、书目、原件版本和页号隔离，归一化页面坐标。写入不修改原件，手指用于浏览。
- 不做鼠标和手指书写、OCR、文字重排、外部模型、厂商笔身振感或 Worker 调整。加密文件明确提示。
- 本次发布撒野 v0.9.1-rc.3，保留 Home 当前版本。使用隔离库与合成 PDF 验证。核对旧库升级、损坏输入、越权、换版、翻页、断点、缩放与多端显示。回滚时使用升级前的数据库快照，并保留原件。

## 回归中发现的问题

- 本地全量测试遇到修订审批时歌词校准区重复出现。校准面板和同级技术详情使用了相同的 React key，独立标识两个节点。复测 lyrics-revision.spec.ts，保留面板唯一性断言。

## 验收

按 L3 核对后端、Web 及 Android。已反查 test_bookshelf.py、bookshelf.spec.ts、BookshelfRealBackendTest、TrackInfoNavigationTest、NativePlaybackTest、PodcastTabTransitionTest 与 BookPlayerLayoutTest，保留更多操作的语义入口并核对宽屏导航位置。手写笔实机体验单独标注。
