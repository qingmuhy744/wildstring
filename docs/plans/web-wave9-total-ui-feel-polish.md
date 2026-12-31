状态：已确认

# Web 与桌面体验精修

## 目标

按用户锁定的 Wave 9B 方案落实阅读回顾、三类外推、插件扫码、歌词对齐和书籍授权，统一表面、动效、删除保护与窄屏布局。

## 不碰的边界

仅改 frontend/web、scripts/check_ui_tokens.py 和本计划，复用已合入接口，不修改原生端和契约，不推送。

## 方案

复用共享控件、浮层和令牌。先核对 Go schema、旧断言及权限，再按阅读、推送与插件、播放与歌词、公共控件与管理表单分区实现。用隔离曲库和合成边界数据检查桌面与窄窗。

## 验收（按 AGENTS.md §3 定级）

L2 加完整 CI。agent-platform 的旧目标路径与验证、书架选区和删除、source-plugins-gain 凭据、歌词扫描和修订偏移、OAuth scope、command-search-shortcuts 标题、player-polish 和 playback-styles 几何、ui-kit.audit 运动，以及所有监听原生 dialog 的用例均需逐项核对。验证中途反向、取消长按、长名称与 URL、减弱动效和回跳，执行 check-fast、check、ui-tokens、test-ui、audit-ui、bench-web、ci 并留图。

## 风险与回滚

保护阅读坐标、未保存草稿、播放时钟和凭据隐私。按功能回退客户端提交，保留用户数据。
