状态：已实施

# 推荐来源恢复与迁移对照

## 目标

对照 Python v0.9.2 恢复 Go 服务的 Apple Music 榜单和 ListenBrainz 相似艺人。本库、库外、管理设置、Web 及 Android 使用同一套来源能力。对照两个版本排查其余迁移遗漏，区分故障、预期差异与待实测项。

## 不碰的边界

仅使用合成资料与模拟上游，不接触用户曲库、密钥、第三方音频或真实收听数据。不改 MCP 能力、发布版本或线上实例。审计其他领域时先记录证据。

## 方案

- 先扩展现有推荐的真实服务端和模拟上游测试，验证保存、回读、刷新、断网、权限和请求预算。回归入口包括 Go recommendations、providers 集成测试，Web recommendations-unified、i18n、provider-diagnostics 和 Android RecommendationContractsTest、RecommendationExperienceTest、MobileCompletionTest。
- 服务端从固定来源清单导出本库及库外能力。管理员在联网资料中控制来源，个人偏好独立保留。保存时不联网，使用时重查授权。
- Web 和 Android 复用既有设置及来源说明，按能力显示，能移除已不可用的偏好。同步接口契约和状态说明。
- 对照推荐、资料、助手、歌词、播客和后台任务，按用户操作、实现和测试列出迁移差异。

## 验收

按 L3 验收。运行 `make check`、`make test-affected`、`make ci`、`make android-ci` 和隔离容器的 `docker-up docker-smoke`。Go 全量测试另在独立 PostgreSQL 上开启竞态检查。Web 全量复测按套件拆为独立分片，覆盖 612 项浏览器用例。Android 有 436 项 JVM 测试和 25 次定向设备检查，后者按手机、平板与语言场景分别计次。

首次 Web 全量运行用到了更新地区提示前的构建，英文断言未通过，另有一次管理页读取曲库失败。新构建分片全量和定向复查均通过。管理页当时只观察到连接错误，未确定根因。容器复查时隔离项目误用了另一套临时配置，恢复与测试卷匹配的配置后再次启动和检查通过。

## 实测与交付范围

- 对照旧版的 3 种 422。用真实 Go HTTP 路由和 PostgreSQL 验证两项本库选择、Apple Music 库外选择、管理开关、停用后回读偏好与临时刷新。`TestSQLiteMusicExtras` 验证旧偏好一次性导入 PostgreSQL 后只改数量仍能保存。
- `TestOnlineRecommendationSources` 模拟地区榜、MusicBrainz 和 ListenBrainz。验证保存时零外部调用、同一录音不同名称、一个地区不可用、标签 ID、禁用艺人名检索、缓存不消耗预算、库外想听与忽略、仅选停用来源时保留本库和上次清单。`TestRecommendationsHTTP` 验证 Last.fm 及排行的指标过滤。
- Web 与 Android 在同一权限边界下验证。Web 核对了中英文来源显示、管理员开关和个人偏好。Android 手机和平板覆盖本地模型选择、无权时缓存清理、播放返回和真实接口。布局复查包括两种主题与窄窗口。
- [迁移检查](migration-coverage.md)列出其他缺口。本次使用模拟外部资料，没有连接真实第三方账号、评估推荐质量、在真机或独立安装的 PWA 上测试，也没有升级用户实例。

## 风险与回滚

不保存上游凭据到推荐偏好，不给其他账号发送私有信号。来源失败时保留本地结果和可用来源。回滚前先取消旧服务无法识别的来源，保留原始偏好备份。
