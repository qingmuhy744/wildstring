状态：已确认

# Tauri 桌面播放器

## 目标
用同一份 Web 构建提供多服登录、托盘后台播放、媒体键和可控的本地音频回放。

## 不碰的边界
不修改服务端、Worker、Android、MCP、现有发版流程和浏览器导航。所有验证使用隔离本机合成服务，不访问生产实例。

## 方案
- 无 GUI 依赖的 Rust 核心在随机回环端口托管构建产物并转发请求，隔离每个服务的凭据和缓存，校验本机控制请求。只缓存完整授权音频，本机支持 Range。
- 薄壳管理窗口、托盘与原生媒体控件。仅桌面模式装载 Web 控制入口，沿用播放器与表单原语。
- 路径限定的独立工作流在三个操作系统验证，Linux 和 Windows 打包。正式发布单独安排。

## 验收（L3）
- 已用 `git grep` 核对 `mediaSession`、`serviceWorker`、`/auth/logout`、`/stream`。原有 desktop-pwa、playback、bookshelf、播客及登录设备断言保持。扩展桌面控制与 CI 路径覆盖。
- 核心跑 fmt、Clippy、单测与隔离 HTTP 端到端。验证双服会话、离线 Range、缓存淘汰、跨站拒绝、上传与事件流。执行 check-fast、check、ui-tokens、test-tools、test-ui、audit-ui、ci，记录 GUI 与跨平台验证界限。

## 风险与回滚
切换账号或服务器须阻断旧内容复用，退出后清理授权缓存。桌面组件独立，回滚对应提交不影响现有安装与服务端数据。
