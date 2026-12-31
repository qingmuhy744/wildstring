状态：已确认

# 0.12.x 上传去重、错误反馈与 Android 清理

## 目标
管理上传同库去重，播放与写入失败给出明确且安全的下一步。减少 Android Lint 警告和安装包大小，稳定焦点与动画采样。

## 不碰的边界
保留投稿、云盘和跨库独立行为。只覆盖[错误反馈](error-feedback.md)中已确认的播放器、直连、歌单、书籍搜索及批量下载。不自动切输出、改音量或重放写入。不动崩溃同步落盘、局域网配置、依赖、复数与屏宽规则、Docker、基准图、版本和远端。

## 方案
- 校验可用内容摘要和托管文件，沿用上传流与清理。复用页面已有错误、重试和焦点状态。
- 依据 Debug/Release Lint 报告修正指定项，审查资源引用并实测同源缩减前后各 ABI 大小。
- 设备键盘操作等待真实窗口，动画按可验证的起止条件采样，不放宽阈值。

## 验收（按 AGENTS.md §3 定级）
L3。git grep 已定位 music_management_test、sharing_test、ws_test 的重复上传，阅读与播客相关 Web 用例，Android NativePlaybackTest、MobileCompletionTest、BookshelfRealBackendTest、BookReaderSelectionTest、ClientAuditNetworkTest、CatalogBrowseLayoutTest 及其他 sendKeySync 入口。先核实去重、失败关窗与焦点旧行为，再验证实际结果。运行静态检查、隔离 PostgreSQL、Playwright、Android PR 和 R8 完整检查、截图与模拟器定向抽检。

## 风险与回滚
关注误判重复、已成功请求重复写入、旧错误泄漏、资源误删与测试掩盖抖动。按功能独立回退，无数据库迁移。
