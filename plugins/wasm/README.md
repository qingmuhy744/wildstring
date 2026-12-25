# WildString WASM v3 参考插件

此目录包含遵循 [`contracts/plugin-abi-v3.md`](../../contracts/plugin-abi-v3.md) 的参考数据源插件，编译目标为 `wasm32-wasip1`，供 Go（`wazero`）与 Rust（`wasmi`）后端共用验收。

## 前置依赖

- Rust 工具链与 `wasm32-wasip1` target：`rustup target add wasm32-wasip1`
- `zip` 命令行工具

## 网易云音乐参考插件 (`netease/`)

移植自 Python v2 适配器 `plugins/community_adapters.py` 的 `NeteasePlugin` 与 `plugins/node-runtime/netease.cjs`：

- `search`：`POST https://interface.music.163.com/eapi/cloudsearch/pc`（`eapi`：MD5 + AES-128-ECB）
- `metadata`：`POST https://music.163.com/weapi/v3/song/detail` 与 `POST https://music.163.com/weapi/v1/album/{id}`（`weapi`：双层 AES-128-CBC + RSA-1024）
- `lyrics`：`POST https://interface.music.163.com/eapi/song/lyric/v1`，返回 `{ "format": "lrc" | "yrc", "original", "translation", "romanization" }` 或 `null`
- `ping`：返回 `"pong"`

构建（自包含，可通过 `CARGO_TARGET_DIR` 与 `DIST_DIR` 指定输出目录，方便只读源码树构建）：

```bash
./plugins/wasm/netease/build.sh
```

输出：`plugins/wasm/netease/dist/wildstring-netease-3.0.0.zip`（包含 `manifest.json` 与 `plugin.wasm`）。

## 酷狗音乐参考插件 (`kugou/`)

移植自 Python v2 适配器 `plugins/community_adapters.py` 的 `KuGouPlugin` 与 `plugins/node-runtime/kugou.cjs`：

- `search`：`GET https://gateway.kugou.com/v2/search/song`（Android MD5 签名）
- `metadata`：`POST https://gateway.kugou.com/kmr/v2/audio`
- `lyrics`：`GET https://lyrics.kugou.com/v1/search` + `GET https://lyrics.kugou.com/download`（纯 Rust XOR + zlib 解码 KRC），返回 `{ "format": "krc" | "lrc", "original", "translation", "romanization" }` 或 `null`
- `ping`：返回 `"pong"`

构建：

```bash
./plugins/wasm/kugou/build.sh
```

输出：`plugins/wasm/kugou/dist/wildstring-kugou-3.0.0.zip`。
