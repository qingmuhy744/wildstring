# 数据源插件

实现、测试与独立发版位于 [wildstring-plugin](https://github.com/qingmuhy744/wildstring-plugin)。主仓库维护[协议](../../contracts/plugin-abi-v3.md)、宿主与配置管理。服务端接受 ABI v3 的 WASM 和原生二进制包，插件运行不依赖外部解释器。

## Web 导入与维护

在管理中心的「AI 与数据源 → 音乐数据源」选择匹配当前接口的 ZIP。所有者应核对来源、域名白名单与校验和。新包和升级包安装后默认禁用，检查配置后再开启。凭据保存在服务端私有目录，导出不含用户凭据。

支持 [扫码登录](../../contracts/plugin-abi-v3.md#插件扫码登录) 的插件由所有者主动发起授权。服务端保留短期扫码会话，浏览器只收到公开二维码和状态。备份新凭据时须同时保护数据库和媒体根下的 `plugin-secrets` 目录，两者组合可解密文件。

## 包结构与生命周期

- 接口由 `api_version` 决定。ZIP 文件名含 `api3`。`version` 是各音源的 SemVer，合集的日期标签仅标识发布批次。索引和 SHA256SUMS 随包发布。
- 升级要同时匹配来源 ID 与当前配置版本。同接口通常要求更高包版本。首批以 ABI 编号的 3.0.0 包允许显式替换为独立编号的 0.x 系列。从 Python v2 迁至 WASM v3 时可以安装编号更小的新包，保留配置和凭据引用。
- [历史合集](https://github.com/qingmuhy744/wildstring-plugin/releases/tag/v0.1.0)保留旧版下载。旧 v2 记录仅供迁移，不会执行 Python 代码。

## WASM 运行时

进程共享 wazero 编译缓存，同一插件复用二进制内容一致的已校验模块。每次调用重新创建 Runtime、宿主绑定和 16 MiB 限额的来宾实例，退出时在后台任务结束后关闭缓存与空闲连接。HTTP 连接池按代理模式和地址分开，每次调用单独检查目标主机和重定向白名单。测试替身使用独立的临时连接池。

前台交互按剩余间隔等待，批量任务最多每秒复查一次暂停和冷却状态。最小请求间隔与 429 行为见 [ABI v3](../../contracts/plugin-abi-v3.md)。

## 入口契约

见 [ABI v3](../../contracts/plugin-abi-v3.md)。主服务通过 [WASM 宿主](../../backend-go/plugin_wazero.go)处理网络访问，管理接口见 [插件管理](../../backend-go/plugin.go)。集成测试使用合成插件与隔离的上游响应。
