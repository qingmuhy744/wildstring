状态：已实施

# alpha.12 后端与投放桥审计修复

## 目标

完成投放 WebSocket 的 Host 和 HTTPS 策略、账号 SSE 与 MCP 凭据失效处理、Cast 指令与重连、AirPlay 2 nonce、DLNA 缓存生命周期、OpenWrt 配对、草案创建指纹与 Schema 75，以及富元数据契约和方案文档收口。

## 范围

仅修改 `backend/`、`cast-bridge/`、`contracts/` 与 `docs/`。在当前分支提交，保留本地提交供发布前集成。

## 验收

按 L3 记录跨组件验证。使用共享 UV 和 pre-commit 缓存运行 `make check`、受影响的后端 pytest 与 Rust workspace 测试。覆盖旧库迁移、凭据吊销、代理连接策略、指令重试、音频包计数回绕及 DLNA 会话共享与超限拉流。OpenWrt 打包分发、容器构建与 S260 真机复测由[投放桥 Phase 5](cast-bridge.md)跟踪。
