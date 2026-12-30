状态：已确认

# 批量资料核对单页融合

## 目标
以歌曲为决策单位。按有效字段融合来源，封面按需代理，歌词独立。应用和忽略可撤销，自动扫描记住相同内容的拒绝记录。

## 不碰的边界
不写音乐标签、不迁移个人凭据、不改 MCP 审批权限。仅使用隔离的合成数据。原型的模拟控制留在原型里。

## 方案
1. Go 共用有效差异、封面过滤及内容指纹，按歌曲维持待核对范围。
2. 核对接口接受逐字段来源、可选封面和专辑范围。事务写入编辑历史和候选状态，支持撤销。
3. Web 三栏纵向对照。默认逐首操作，多选只批量补缺或忽略。更新契约和双语文案。

## 验收
按 L2 覆盖组件、滚动和焦点、浅深主题与窄窗。Go 和 Web 接口联动另按 L3 检查。已反查 agent_review_test、providers_integration_test、Web metadata-review、metadata-refresh、agent-real、provider-diagnostics、curation、draft-revert 与 Android AgentWorkspaceTest、MobileCompletionTest，替换旧的候选、预建封面和默认批量断言，保留独立草案与权限回归。运行 make check、受影响测试、数据库与浏览器场景，使用隔离体验服务复核四类样本。

## 风险与回滚
同步升级 Web 和 Go，发布前备份数据库和托管目录。遇到版本变化拒绝覆盖后续编辑，回退需一并恢复匹配的数据库与服务版本。
