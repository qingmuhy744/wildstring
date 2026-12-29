# RSS 与播客库的本地验证

每份集合使用新的临时 PostgreSQL 和媒体目录，只允许连接本机隔离服务。集合先校验夹具标记，再修改成员、节目或存储。请勿对已有用户实例运行，也不要将测试账号、请求记录或结果上传到云端。

| 集合 | 夹具 | 验证范围 |
| --- | --- | --- |
| [catalog-access](catalog-access.postman_collection.json) | [浏览器夹具](../../scripts/serve_web_tests.py)中的默认音乐库与 `radio-test`，启用 `WILDSTRING_TEST_PODCAST=1` 和 `WILDSTRING_TEST_LIBRARIES=1` | 显式成员角色、个人隐藏、RSS 校验、跨库挂载、按库管理、移除单个挂载和撤权 |
| [podcast-personal-settings](podcast-personal-settings.postman_collection.json) | 下述存储夹具及六集模拟 RSS | 首个用户关注 `family` 中的节目，另一用户在获得第二个库的添加权限后挂载同一个 RSS。两个账号分别设置自动下载范围，重复刷新不扩大窗口 |
| [storage-resources](storage-resources.postman_collection.json) | 下述存储夹具 | 授权前拒绝已知单集 ID，获得 `viewer` 后可关注。验证个人缓存、保存引用和共享音频清理 |

存储夹具需要在默认播客库 `family` 中预置 ID 为 `storage-resource-fixture`、标题为 `Storage Resource Fixture` 的节目。预置两份可读取的合成单集音频，`storage-resource-shared` 无引用，`storage-resource-legacy` 已手动保护且资源版本大于 1。所有者在 `family` 具有 `manager` 角色。仓库不包含这套存储夹具的启动脚本。

## 本地模拟

```sh
PORT=18812 node contracts/checks/rss-feed-mock/default.js
```

模拟提供 `/feed.xml`、`/broken.xml`、`/policies.xml` 和 `/audio/{1..6}.mp3`。音频是合成传输字节，实际编码播放另行测试。[Go 播客传输](../../backend-go/podcast_network.go)不使用系统代理。前两份集合还需要在**测试进程**中为 `rss.wildstring.test` 指定指向上述模拟服务的测试传输，保留原始请求 URL。可参照 [Go 播客集成用例](../../backend-go/podcast_integration_test.go) 的本地 HTTP 夹具。不要更改生产网络校验。另可用 [Postman 模拟配置](rss.sim.yaml)提供同一套响应。

## 执行集合

在各自的临时后端就绪后，从仓库根目录执行对应集合。下例使用集合内预设的回环地址和端口。

```sh
postman collection run contracts/checks/catalog-access.postman_collection.json --no-report-events
postman collection run contracts/checks/podcast-personal-settings.postman_collection.json --no-report-events
postman collection run contracts/checks/storage-resources.postman_collection.json --no-report-events
```

也可使用 Newman 运行本地 JSON 文件。完成后关闭各测试进程和模拟服务，移除临时数据库与媒体目录。
