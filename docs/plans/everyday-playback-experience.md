状态：已确认

# 日常听歌的队列、搜索与浏览位置

## 目标

双端点播可见歌曲立即出声，后台窗口保留前后文。插歌、切歌和搜索不丢用户的选择。Web 搜索分组独立显示，刷新恢复首屏范围内的位置。

## 不碰的边界

不改变播客续播、账号与授权边界、显式批量上限、现有外观与设置。不操作生产、远程分支、标签或发布。

## 方案

- 复用两端的队列条目和播放请求代次。自动窗口最多 100 首，点歌时保留前文，靠边按需移动。保护当前和手动插入的条目。搜索立即插播并保留原队列。音乐模式与播客分开。
- Web 搜索并行显示固定分组，本次输入的提前回车最多消费一次。当前历史项的滚动按登录会话和路由隔离，首屏可用时限幅恢复。
- 先验证旧行为，再按职责提交，契约随实现更新。

## 验收（按 AGENTS.md §3 定级）

L3。已用 git grep 反查长列表按选中位置截断、满队拒绝、切歌重置、搜索整组等待与历史滚动断言。重点复核 Web multipage-real、recommendations-unified、collections、command-search-shortcuts、browse-real、completion、cast-output、playback-sync 及 Android ContinuousCatalogTest、MobileCompletionTest、PodcastQueueTest。验证快切、手动改队、投放与暂停，确保播客不继承音乐模式。

运行静态检查、隔离 Playwright、Web 基准和 CI、Android JVM、设备测试编译、截图和 Lint。用合成曲库记录慢请求与首屏结果，注明真机验证范围。

## 风险与回滚

关注补齐期间错播、跨页重播、迟到的回车以及错误恢复位置。按平台和功能回退对应提交。无数据库迁移。
