状态：已确认

# 音频探刀、无损分轨和同曲位版本

## 目标
在本地独立托管副本库分析、生成和撤销分轨。以版本说明和子曲号互通标签，按需折叠消费列表。

## 不碰的边界
只改后端、相关契约和架构文档。只读来源、硬链接、远端库、回收站均不参与分轨。无客户端改动。

## 方案
1. 扩展元数据、扫描和标签往返，保留重扫时的分轨关联。巡检区分同曲位版本与重复曲号。
2. 低采样率 RMS 分析推荐静音剪除区间或串烧谷底。复用副本校验和事务，生成独立文件与双向关联，允许组内任一 ID 撤销。
3. 在目录分页前按专辑、碟号、曲号、子曲号、标题折叠，默认仍返回所有物理记录。同步接口与标签映射。

## 验收（按 AGENTS.md §3 定级）
后端按 L3 的数据库和竞态风险验收。检索旧断言涉及 agent_tasks_test、agent_review_test、music_writeback{,_integration}_test、music_organize_import_test、music_conversion_test、music_portable_test、music_reorganize_test、parity_shapes_test、provider_diff_test。保留真冲突、普通标题、未折叠分页与既有标签保真断言，补充新字段、合成音频、权限、编号冲突、折叠和还原回归。运行 make check-fast、make check、make test-tools 和 make go-test-pg GO_TEST_FLAGS='-count=1 -race'。

## 风险与回滚
分轨文件先暂存，失败清理，不改母带。撤销校验组关系和文件归属。MP3/M4A 流拷贝存在帧边界，FLAC 校验采样与位深。交付前删除计划。
