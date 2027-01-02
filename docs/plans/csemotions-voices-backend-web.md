状态：已确认

# 电子书十二款音色与 Web 分组

## 目标
沿用 V1 的十二个 ID 和 G1 的双语分组。偏好继续只同步三个字段。

## 不碰的边界
仅改 Go、书架契约和 Web。保留默认音色、布局与 Worker 协议，不改 Android、声纹资产和环境文件。

## 方案
扩充共享白名单，记录声纹来源与映射。Web 复用 Select，按书籍语言排列两个带名称的组，触发器只显示名称。

## 验收（L2）
- books_speech_test.go 和 worker_ebook_test.go 保留 warm_narrator 默认值、三字段、原有缓存与任务断言，补四个 ID、非法 ID 和节点领取。
- ebook-narration-and-widescreen.spec.ts 保留既有偏好三字段与翻译断言，补双语组序、选项持久化和窄屏。Android 相关断言由对应工作树维护。
- 运行 check-fast、Go vet、隔离 PG race、ui-tokens、test-ui、audit-ui、test-affected-desktop、阅读器双尺寸 Playwright 与浅深截图。

## 风险与回滚
只调整列表顺序，不重置用户选择。检查浮层滚动和键盘。可按提交回退，数据库结构不变。
