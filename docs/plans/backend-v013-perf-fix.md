状态：已确认

# Wave 9G 后端性能与连接池

## 目标
消除失败转码占槽、封面网络请求持锁、单连接池自等待，降低播放、读书和后台空转开销。

## 不碰的边界
仅改 backend-go，排除 plugin.go、plugin_qr.go、plugin_test.go、plugin_auth_test.go。保留 HTTP、SSE 和 Worker 的响应、权限、状态码与业务规则，不改版本、客户端、契约或数据结构。只做本地提交。

## 方案
1. 转码用延迟清理和流中止错误，按容量触发淘汰，槽位变化发通知。
2. 节目和目录图片先查缓存，按键合并并限流，事务外下载，条件写入。
3. 存储路径与 Worker 复用调用方查询连接和上下文，分析先释放连接。
4. 书籍读取按需投影章节、笔记标题和轻量字段。直放省略歌词与封面，播放探测只取 FLAC 流信息。
5. 自动补全空轮退避并响应导入和手动唤醒。歌词本地跳过有界批处理，保留外部请求间隔。

## 验收（按 AGENTS.md §3 定级）
后端专项按 L3 的 PostgreSQL 竞态覆盖和指定门禁验收。无产品规则变化。核对 TestTranscodeCacheHTTP 的 429、失败与复用，TestPodcastArtworkOfflineAndRefresh 的离线缓存，TestMusicSplitPostgres、TestWorkerV1AudioTasks、TestBookEmbeddingsProtocol、TestBookScanAutoPairFixture 的权限与结果，补充中途失败、慢上游和单连接回归。复核 TestNoteSettingsInkNotesAndSearchParity、TestBookAudiobookFixture、TestProvidersAndLastfmPostgres、TestLyricScanQuality 的章节、进度、查询与跳过断言，补充热路径回归。
执行 go -C backend-go vet ./...、make go-test-pg GO_TEST_FLAGS='-count=1 -race'、make check-fast、文档和差异检查。最后独立删除本计划。

## 风险与回滚
关注错误共享、取消、封面 URL 变更和等待超时，测试验证权限与旧响应不变。无需迁移，可按模块回退提交。
