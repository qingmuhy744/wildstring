状态：已确认

# 上传后定向整理与投放桥交付

## 目标
上传汇总能直接核对本次新入库曲目或扫描歌词。工作台、下载、通知和接力共享账号事件连接。投放桥独立构建静态二进制和多架构镜像。

## 不碰的边界
不改版本、Worker、Home、正式部署及原有助手运行流和 MCP 传输。不增加控制端 WebSocket、事件回放或全局设置。仅本地提交与隔离验证。

## 方案
- 按账号与库保留成功上传 ID，排除重复和失败。定向歌词扫描在预览和创建时校验目标，资料沿用批次接口。
- 写入生效后按账号发布失效提示，页面读授权 REST 快照。健康连接停用相应定时请求，恢复时补读，断线走原间隔。接力事件同步更新 Web、Android 和契约。
- 投放桥按[专项方案](cast-bridge.md)独立构建及验证。镜像非特权运行，使用临时缓存，发布动作仅在发布事件中执行。

## 验收（按 AGENTS.md §3 定级）
L3。git grep 已定位 sharing、lyric-scans、management、agent-platform、playback-sync、cast-output、podcast、ui-refinements、provider-diagnostics 测试的旧上传与计时断言，以及 ClientAuditNetworkTest 的接力事件名。复核账号隔离、断开恢复、重复与失权，检查助手和 MCP 独立流。运行 make check、UI 令牌、工具、隔离 PostgreSQL、浏览器与性能基准、Android 受影响测试和 Rust 检查。实测可用架构，单列硬件缺口。

## 风险与回滚
错误范围会混入其他曲目或账号。以服务端验证及授权快照为准。只读构建和运行样本隔离，按上传、事件两端及投放桥分组回退，无用户数据迁移。
