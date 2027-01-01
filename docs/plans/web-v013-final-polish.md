状态：已实施

# Wave 9G Web 体验精修

## 目标

按已定稿的 S1、H1、M1A、W1A 和 F1A–F3A 统一桌面与手机浏览器播放条、接续、换图、歌词、分页、登录设备与分轨。

## 不碰的边界

仅改 frontend/web 和本计划。保留服务端接续与分轨契约、桌面外壳、Android 和发版配置。仅本地提交，最后删除计划。

## 方案

- 共用实测避让和玻璃表面，桌面全高侧栏，手机保留顶部导航。接续沿用授权、去重和撤回逻辑。
- 解码后替换封面，用位置变换移动播放列，用视图快照翻页，减弱动效直接到位。
- 从个人设置直达设备。分段保存毫秒值，按源格式显示提示，沿用服务端校验。

## 验收（按 AGENTS.md §3 定级）

L2。已反查以下旧断言和回归入口，先测旧布局和动效再修改。

- screens.audit、playback、agent-platform、player-polish、ui-design-standards、bookshelf 的条高、宽度、控件和避让；playback-sync、podcast-progress 的区域、提示文案、关闭和载入。
- playback-styles、lyric-gestures、bookshelf 的封面、歌词布局和页锚点；login-devices、personal-settings、collections 的设备入口与首页；track-split 的请求、编辑、滚动及撤销。
- 运行 check-fast、check、ui-tokens、test-ui、audit-ui、bench-web、test-affected-desktop 和手机冒烟。浅深色证据导出到 /tmp/wave9g-web-evidence/。

## 风险与回滚

关注窄窗挤压、换图乱序、连续翻页与旧服务端不识别新字段。保持默认零秒直切，可按功能提交回退。
