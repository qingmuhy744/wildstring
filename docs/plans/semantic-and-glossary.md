状态：已确认

# 书籍语义检索、播客词表与人物检索

## 目标
在原有关键词检索上融合授权范围内的书籍与笔记向量。通过已有计算节点完成编码。转写时提供可审阅的热词，确认人物后支持跨集定位。

## 不碰的边界
只读核对 Worker 协议。无个人授权不外发笔记。只用 pgvector，数据库缺扩展时启动失败。无在线节点或超时保留关键词结果。保持 MCP、Android UI、Dockerfile.go 和版本不变。本地隔离验收。

## 方案
统一 PostgreSQL 16 镜像。复用任务领取、授权、续租和完成协议，优先交互查询。文档按来源版本增量处理，删除、变更和撤权使旧行失效，查询重查当前权限。沿用搜索结果定位与播放组件。播客热词由本地规则提取。

## 验收（按 AGENTS.md §3 定级）
L3。用 `git grep -E 'postgres:16|semantic_available|text_embed|hotwords_json|voiceprint_only'` 核对镜像、离线搜索断言、Worker 能力和人物检索测试。保留无授权、离线、失权和过期任务回归，增加真实 PostgreSQL 上的模拟节点往返与 Web 端到端用例。执行 check-fast、check、ui-tokens、test-tools、go-test-pg 竞态、test-ui、audit-ui、ci 和链接检查。

## 风险与回滚
升级前备份数据库，确认扩展与书库授权。服务端与数据库恢复到同一备份点。未完成推理不发布部分索引或宣称语义命中。
