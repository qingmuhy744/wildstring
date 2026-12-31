状态：已确认

# Android 阅读与音频版本

## 目标

稳定电子书分页与阅读坐标，支持专辑内切版、编辑版本、预听切点和管理分轨。

## 不碰的边界

只改 Android，保留现有键盘与无障碍操作。音频处理交给服务器，试听不写队列与历史。保持版本号不变。

## 方案

- 固定正文上下预留，工具栏作为浮层。按选区、回顾、菜单与分页状态派发点击。
- 专辑浏览和播放统一请求折叠结果，按主行切版。编辑在现有 overrides 基础上提交变更。
- 以管理员权限与本地库状态控制入口。复用独立播放器与现有设计组件，手机底部抽屉、平板双栏。按毫秒编辑并在提交前校验分段，撤销必须确认。

## 验收（L2，补 L3 双尺寸与 Release）

已用 git grep 反查 BookReaderSelectionTest、BookshelfRealBackendTest、CatalogWindowTest、SongAlbumNavigationTest、ContinuousCatalogTest、NativeNavigationTest、PadLayoutTest、SourceGainWorkspaceTest。替换标题从 72 变到 16 的旧断言，保留伴读不挡字和键盘能力。验证 15%、50%、85% 点击、逐帧位移和总页数、折叠队列、编辑保留、分轨请求与冲突。运行 check-fast、ui-tokens、android-pr-ci、android-ci，双模拟器用合成内容导出浅深截图。

## 风险与回滚

重点核对切歌后身份、账号与库权限、试听释放及边界毫秒取整。按主题回退本地提交。完成后最后单独删除此计划。
