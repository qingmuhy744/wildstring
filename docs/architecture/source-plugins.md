# 数据源插件

实现、测试与独立发版位于 [wildstring-plugin](https://github.com/qingmuhy744/wildstring-plugin)。主仓库维护[协议](../../contracts/plugin-abi-v3.md)、宿主与配置管理。服务端只接受 WASM v3，插件运行不依赖外部解释器。

## Web 导入与维护

在管理中心的「AI 与数据源 → 音乐数据源」选择匹配当前接口的 ZIP。所有者应核对来源、域名白名单与校验和。新包和升级包安装后默认禁用，检查配置后再开启。凭据保存在服务端私有目录，导出不含用户凭据。

## 包结构与生命周期

- 接口由 `api_version` 决定。ZIP 文件名含 `api3`。`version` 是各音源的 SemVer，合集的日期标签仅标识发布批次。索引和 SHA256SUMS 随包发布。
- 升级要同时匹配来源 ID 与当前配置版本。同接口的新包必须有更高版本号。从 Python v2 迁至 WASM v3 时可以安装编号更小的新包，保留配置和凭据引用。
- [历史合集](https://github.com/qingmuhy744/wildstring-plugin/releases/tag/v0.1.0)保留旧版下载。旧 v2 记录仅供迁移，不会执行 Python 代码。

## 入口契约

见 [ABI v3](../../contracts/plugin-abi-v3.md)。主服务通过 [WASM 宿主](../../backend-go/plugin_wazero.go)处理网络访问，管理接口见 [插件管理](../../backend-go/plugin.go)。集成测试使用合成插件与隔离的上游响应。
