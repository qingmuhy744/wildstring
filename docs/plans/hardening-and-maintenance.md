状态：已确认

# 后端、容器和开发流程收尾

## 目标

统一外部请求、用量和关机边界，保证缓存完整、孤立数据可回收。缩小容器更新，消除重复构建。完成验证后单独拆分设计规范与验收约定。

## 不碰的边界

以 `08d8b158` 为基础，仅本地提交，不访问 Home、用户真实媒体和已有实例，不推送、合并或发版。只使用隔离测试库、临时卷和合成数据。保留仍在推进的计划和正式版本记录。

## 方案

1. 模型与 Drive 跟随全局代理，模型可强制直连。统一家庭日界、请求退款、预览取消、原子缓存、生命周期、回收和跨库核对，更新客户端与契约。
2. 分隔系统、媒体包、二进制和静态资源，收紧上下文，按变更层估算增量。
3. 复用 CI 构建，分离 PR、主线与视觉门禁；统一 Make、Paseo、预提交及受影响测试选择。
4. 清理已完成方案，检查交付残留。验证以上改动后再拆分 DESIGN、更新 AGENTS 与审计技能，独立提交。

## 验收（按 AGENTS.md §3 定级）

按 L3 跑隔离 PostgreSQL Go race、Web 与 Android 受影响路径、构建及截图验证、工具测试、容器构建与烟测。最终复跑文档检查及工具测试。

- `git grep -nE 'UTC|daily_call_budget|search-settings/test|driveHTTPClient|[cC]overCache|applyReviewItem' -- '*test*'` 核对日界、代理、退款、跨库、并发与缓存断言。
- `git grep -nE 'android-screens|docker-test|docker_delta|test_affected|ci_changed_areas|web_ci_shard' -- scripts/tests` 核对分片、过滤和任务入口。
- `git grep -nE 'DESIGN.md|docs/plans/|android-record-screens' -- '*.md' scripts` 检查章节、锚点、旧命令和历史引用。

## 风险与回滚

使用本地替身上游和受控时钟。回收只处理超过宽限且已无引用的数据。按主题逆序撤销提交，旧计划可从 Git 查询。时区切换不猜测历史汇总的逐次调用时间。
