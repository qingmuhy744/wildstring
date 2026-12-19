# Cast Bridge 真机协议与格式互通调研

核验日期：2026-12-11。方式：在 OpenWrt ARM64 真机路由器的 `br-lan` 局域网中运行静态编译的 `aarch64-unknown-linux-musl` CLI，并结合 UPnP SOAP 查询、`/info` bplist 解析与 `tcpdump` 抓包实测（所有临时产物与样本仅放 `/tmp`，`/overlay` 零写入）。同时交叉核对了 [al-one/hass-xiaomi-miot#1192](https://github.com/al-one/hass-xiaomi-miot/issues/1192)、[jellyfin/jellyfin-plugin-dlna#39](https://github.com/jellyfin/jellyfin-plugin-dlna/issues/39) 与 [hanxi/xiaomusic](https://github.com/hanxi/xiaomusic) 的公开社区记录，并与 [投放桥方案](../plans/cast-bridge.md) 及 [AAC 实时转码与缓存设计](../architecture/playback-transcoding.md) 对齐。

## 测试台与网络前提

| 项目 | 实测值 |
| --- | --- |
| 边缘测试宿主 | OpenWrt ARM64（`br-lan` `192.168.21.1`），`/overlay` 1.9G（已用 153.7M，测试全程无增长），`/tmp` tmpfs 493.1M |
| DLNA 客户端产物 | `wildstring-cast`（`3.2M` `aarch64-unknown-linux-musl` 静态二进制，`PR #253` Phase 1 实现） |
| AirPlay 2 探针产物 | 基于 [airplay2-rs](https://github.com/lmcgartland/airplay2-rs) 修补编译的 `airplay2-probe`（`4.9M` `aarch64-unknown-linux-musl`） |
| 二层组播与防火墙边界 | 小爱音箱最初连在另一隔离网段（`192.168.71.117`，`fw4` `wan` 区域 `input=REJECT`）时 SSDP 单播回包被拦；迁入同一 `br-lan`（`192.168.21.0/24`）后 SSDP 与 mDNS 均秒级发现设备 |

## 设备一：小爱音箱-7972（DLNA）

- **设备标识**：`friendlyName=小爱音箱-7972`、`manufacturer=Mi, Inc.`、`modelName=S12`（DHCP 主机名 `MiAiSoundbox-LX06`、`192.168.21.138:9999`、`dlna:a3db8222-193e-48ca-bb3e-bec0627e5778`）。
- **UPnP 服务清单**：`AVTransport:1`（`/AVTransport/control`）、`RenderingControl:1`（`/RenderingControl/control`，Volume `0..100` 步进 `1`）、`ConnectionManager:1`（`/ConnectionManager/control`），以及小米扩展服务 `Queue:1`、`Playlist:1`、`QPlay:1`、`Favorites:1`。
- **能力探测反馈**：
  - `ConnectionManager:1#GetProtocolInfo` 仅返回通配 `Source=http-get:*:*:*` / `Sink=http-get:*:*:*`，无法通过 UPnP 查询真实编码白名单。
  - `GetCurrentConnectionIDs` 与 `GetCurrentConnectionInfo(ConnectionID=0)` 均返回空响应体。
- **HTTP 拉流行为（`tcpdump` 实测）**：
  - 向 `LanProxy`（无文件扩展名 `/stream/<token>`）发起 3 次 `User-Agent: xiaoai` 请求：首次 `Range: bytes=0-`（试探），第二次 `Range: bytes=363248-`（精确读取 363,376 字节 MP3 末尾 128 字节 ID3v1 标签），第三次 `Range: bytes=0-` 收到 `HTTP/1.1 206 Partial Content` 并完整收完 `seq 1:363740`（`363` 字节响应头 + `363,376` 字节音频，`Flags [FP.]` 正常结束）。

### 音频格式与编码矩阵

测试条件：前置校验 `<CurrentVolume>25</CurrentVolume>`、`<CurrentMute>0</CurrentMute>`，经由 `wildstring-cast play-url` 通过无后缀 `LanProxy` URL 推送（`-wait 8`，播后发送 `AVTransport:1#Stop`）。

| 序号 | 样本 | 编码与参数 | 推送 `Content-Type` | CLI 与 UPnP 实测 | 实测听感 |
| --- | --- | --- | --- | --- | --- |
| 1 | `01_mp3.mp3` | MP3 (`libmp3lame`), 44.1 kHz, 2ch, 192k | `audio/mpeg` | `EXIT=0`, `Playing`, `dur=7000ms`, `pos=1000→3000→5000→0` | **有声音**（用户确认） |
| 2 | `02_m4a_faststart.m4a` | AAC-LC (M4A `+faststart`), 44.1 kHz, 2ch, 192k | `audio/mp4` | `EXIT=0`, `Playing`, `dur=7000→0ms`, `pos=1000→3000→5000→0` | **有声音**（用户确认） |
| 3 | `03_m4a_fmp4_48k.m4a` | AAC-LC (fMP4 流, `frag_keyframe+empty_moov+default_base_moof`), 48 kHz, 2ch, 192k | `audio/mp4` | `EXIT=0`, `Playing`, `dur=8000ms`, `pos=1000→3000→5000→7000` | **有声音**（用户确认） |
| 4 | `04_aac_adts.aac` | AAC-LC (裸 ADTS), 44.1 kHz, 2ch, 192k | `audio/aac` | `EXIT=0`, `Playing`, `dur=6000ms`, `pos=1000→3000→5000→7000` | **有声音**（用户确认） |
| 5 | `05_flac.flac` | FLAC 16-bit, 44.1 kHz, 2ch | `audio/flac` | `EXIT=0`, `Playing`, `dur=5000ms`, `pos=1000→3000→0→2000` | **有声音**（用户确认） |
| 6 | `06_wav.wav` | PCM `s16le` WAV, 44.1 kHz, 2ch | `audio/wav` | `EXIT=0`, `Playing`, `dur=5000ms`, `pos=1000→3000→0→2000` | **有声音**（用户确认） |
| 7 | `07_opus.opus` | Opus (Ogg), 48 kHz, 2ch, 128k | `audio/opus` | `EXIT=0`, `Playing`, `dur=5000ms`, `pos=1000→3000→0→2000` | **有声音**（用户确认） |
| 8 | `xiaoai_01_flac_24_48k.flac` | FLAC 24-bit, 48 kHz, 2ch | `audio/flac` | `EXIT=0`, `Playing`, `dur=8000ms`, `pos=1000→3000→5000→7000` | **有声音**（用户确认） |
| 9 | `xiaoai_02_flac_24_96k.flac` | FLAC 24-bit, 96 kHz, 2ch | `audio/flac` | `EXIT=0`, `Playing`, `dur=9000ms`, `pos=1000→3000→5000→7000` | **有声音**（用户确认） |

> [!NOTE]
> `hanxi/xiaomusic` 文档记录部分 `LX06` 固件不支持 FLAC 需转为 MP3；本次在本机 `小爱音箱-7972`（`CurrentVolume=25`、`SetMute=0`）实测中，**9/9 全部格式（含 16-bit/44.1 kHz 与 24-bit/48 kHz / 96 kHz FLAC，以及 48 kHz fMP4 AAC）均实听确认正常出声**。这也验证了小爱可直接使用 WildString 现有的 M4A / 48 kHz fMP4 转码流及无损直出；此前早期音量 `15` 且叠加 `-4 dB` 衰减的音乐样本则是响度过低被环境音遮蔽。

### 已验证的控制层怪癖与适配方案

1. **`Pause` 后上报 `STOPPED`**：发送 `AVTransport:1#Pause` 返回 `200 OK`，但随后 `GetTransportInfo` 返回 `STOPPED`、`RelTime=00:00:00`，而紧接着 `Play` 仍能续播（与 [al-one/hass-xiaomi-miot#1192](https://github.com/al-one/hass-xiaomi-miot/issues/1192) 中提到的 HA 暂停状态异常一致）。
2. **单曲播完自动循环而非停止**：短曲目播到尾后状态保持 `PLAYING`、`RelTime` 归零重跑（M4A 上还观察到末次轮询 `TrackDuration` 归零为 `0:00:00`），必须靠控制端主动推进切歌或发 `Stop`。
3. **`SetNextAVTransportURI` 返回 `500 / UPnPError 401 Invalid Action`**：尽管 `AVTransport1.xml` 声明了该动作，实际调用返回 `401`。另实测 `Seek(REL_TIME, 0:00:08)` 可正常定位到 `00:00:09`。

`cast-dlna` 的 `DlnaPlaybackController` 已据此按通用渲染器行为完成适配（不针对小爱设备名硬编码）：在控制器主动暂停期间对渲染器回报的 `STOPPED` 与 `0` 进度保持 `Paused` 状态；在未预载下一曲且确认发生曲末进度回绕（非用户主动向后 `Seek`）时自动推进队列或对末曲发 `Stop`；记录单设备 `SetNextAVTransportURI` 失败状态以避免后续切歌重复预备与无谓 `500` 请求。

## 设备二：漫步者 EDIFIER S260（AirPlay 2）

- **工作模式隔离**：切换到 AirPlay 2 模式后仅发布 `_airplay._tcp.local.` 与 `_raop._tcp.local.`（`192.168.21.123:7000`），不暴露 DLNA `MediaRenderer`。
- **mDNS TXT 与 `/info` bplist 快照**：
  - `manufacturer=Edifier International Limited`、`model=EDF100122`、`deviceID=6C:16:29:02:6B:D9`、`firmwareRevision=56.0`（`firmwareBuildDate=20240729`）、`hardwareRevision=1.0.0`。
  - `sdk=AirPlay;2.7.1`、`PTPInfo=PTP-AirPlay;2.7.1`、`protocolVersion=1.1`、`sourceVersion=366.0`。
  - `features=0x445F8A00,0x801C340`（`0x0801c340445f8a00`）、`flags=0x4`：启用 `bit48:transient_pairing`、`bit41:ptp_clock`、`bit40:buffered_audio`、`bit16:audio_aac_lc`、`bit19:audio_alac`、`bit20:audio_pcm`；`cn=0,1`、`et=0,4`、`tp=UDP`；`supportedAudioFormatsExtended` 为 `[18, 22, 23]`。
  - `volumeControlType=3`：支持统一软件音量控制，且实测音量由 AirPlay 发送端指令同步控制（设备端普通遥控不反向调整发送端流音量）。

### AirPlay 2 协议栈实测定位的 3 处关键修正

直接运行未修补的上游 `airplay2-rs` 会卡死无声，实机抓包与源码修改后以下 3 处修复在 S260 上实测出声：

1. **PTP 时钟从端同步（`airplay-timing/src/ptp.rs`）**：修正 `DelayResp` 偏移符号为 `((t1 - t2) + (t4 - t3)) / 2`；同时因 S260 在交互中不回复 `DelayReq`（`delay_resp_count == 0`），按匹配的 `Sync` / `Follow_Up` 序列号采用单向偏移 `t1 - t2` 完成时钟锁定。
2. **RTCP 时钟同步包编码（`airplay-audio/src/rtp.rs`）**：`PT=87`（`0xD7`）包头 bytes `2..4` 需写入固定长度字 `[0x00, 0x06]`（而非递增序号），且 `ptp_clock_ns` 需写入原始 64-bit 大端纳秒值（`to_be_bytes()`，而非拆分秒+小数）；`PT=84`（`0xD4`）包头长度为 `[0x00, 0x07]` 且当前时间戳偏移减 `22050`。
3. **音频发送时间戳窗口（`airplay-audio/src/streamer.rs`）**：发送 PTP 同步包时传入 `cur_rtp_ts = rtp_ts.wrapping_sub(latency_min.max(22050))` 与 `earliest_rtp_ts = rtp_ts.wrapping_sub(11025)`。

### AirPlay 2 音频格式矩阵（OpenWrt ARM64）

以下为统一带序号 TTS 样本在 `--airplay2 --ptp --ptp-slave --force-transient --volume 0.20 --duration 5.5` 下的 8 格式实测记录（**7/8 格式实听确认有声**，仅 8 号 Opus 因解码器缺失失败；此前同批另实听确认过 `test_music.mp3` 的 `--volume 0.55` / `0.20` 与无编号 FLAC/fMP4）：

| 序号 | 样本 | 编码与参数 | `airplay2-probe` 实测输出与性能 | 实测听感 |
| --- | --- | --- | --- | --- |
| 1 | `s260_01_mp3_44k.mp3` | MP3, 44.1 kHz, 2ch, 192k | `EXIT=0`, `0.8s→5.8s`, 无阻塞/抖动警告 | **有声音**（用户确认） |
| 2 | `s260_02_m4a_faststart_44k.m4a` | AAC-LC M4A `+faststart`, 44.1 kHz, 2ch, 192k | `EXIT=0`, `0.8s→5.8s`, 无阻塞/抖动警告 | **有声音**（用户确认） |
| 3 | `s260_03_m4a_fmp4_48k.m4a` | AAC-LC fMP4, 48 kHz, 2ch, 192k | `EXIT=0`, 播满 `5.5s`，触发内联重采样警告（`Decode took 11.25–21.98ms`, `JITTER burst +8.511ms/-7.652ms`） | **有声音**（用户确认） |
| 4 | `s260_04_aac_adts_44k.aac` | AAC-LC ADTS, 44.1 kHz, 2ch, 192k | `EXIT=0`, `0.8s→5.8s`, 无阻塞/抖动警告 | **有声音**（用户确认） |
| 5 | `s260_05_flac_16_44k.flac` | FLAC 16-bit, 44.1 kHz, 2ch | `EXIT=0`, `0.8s→5.8s`, 无阻塞/抖动警告 | **有声音**（用户确认） |
| 6 | `s260_06_flac_24_96k.flac` | FLAC 24-bit, 96 kHz, 2ch | `EXIT=0`, 严重重采样阻塞（`Decode took 33.77–40.23ms`, `JITTER burst +17.051ms`, `Sender thread fell behind by 9.36ms, resetting deadline`） | **有声音**（用户确认） |
| 7 | `s260_07_wav_16_44k.wav` | PCM `s16le` WAV, 44.1 kHz, 2ch | `EXIT=0`, `0.8s→5.8s`, 无阻塞/抖动警告 | **有声音**（用户确认） |
| 8 | `s260_08_opus_48k.opus` | Opus (Ogg), 48 kHz, 2ch, 128k | **`EXIT=1`**，`symphonia_format_ogg` 可识别流但创建解码器失败（`unsupported feature: core (codec):unsupported codec`） | 失败未出声 |

### 对 Phase 2（`cast-airplay2`）的架构与许可影响

1. **发包与解码/重采样线程必须解耦**：在 OpenWrt ARM64 上，同步在发送循环里做 `48 kHz / 96 kHz → 44.1 kHz` 重采样会直接阻塞 UDP RTP 节拍（单次解码耗时 `17–40ms`，远超 `7.982ms` 发包间隔）；Phase 2 需要将解码/重采样放入前置缓冲线程或 RingBuffer（或配合服务端按 `44.1 kHz` 转码）。
2. **Opus 支持边界**：`symphonia 0.5` 默认 `all` 特性不含 Opus 解码器；若源曲库存在 Opus/Ogg 音频需由边缘按 `libopus` 扩展或复用服务端转码链路转成 AAC/FLAC/WAV 后投送。
3. **纯 Rust 方案与 GPLv3 兼容**：[仓库许可证](../../LICENSE) 为 GPLv3，与 `airplay2-rs` 的 `GPL-3.0-or-later` 一致；如果只保留 `symphonia` + `alac-encoder` 路径（不引入非 GPL 兼容的 `fdk-aac`）并合入上述 3 处 PTP/RTCP 修复，可继续维持纯 Rust + `rustls` 无 C FFI / OpenSSL 的 `~5 MB` 静态 musl 产物形态。

## 设备三：极米 Z9X 4K 高亮版（被动发现快照）

仅记录 `wildstring-cast discover --interface br-lan --timeout 5 --json` 被动探测结果，本次未作播放实测：

- **DLNA**：`192.168.21.247:2012`（`jimi` `AV Renderer Device`）显式声明 `codecs: ["aac","aiff","flac","lpcm","mp3","ogg","wav"]`、`can_next_uri: true`；同 IP `9958` 另有 `我的小电视`（`XGIMI TV` / `Bilibili Inc.`）渲染器，声明 `codecs: ["lpcm","mp3","wav"]`。
- **AirPlay**：`_airplay._tcp` `7001` 与 `_raop._tcp` `7002`（`model=AppleTV3,2`, `srcvers=220.68`, `pw=false`, `tp=TCP,UDP`, `cn=0,1,2,3`, `et=0,3,5`）。

## 纯 Rust 双协议合并与 `wildstring-cast diag` 诊断实测

在合并 `cast-dlna` + 纯 Rust `cast-airplay2`（零 `fdk-aac` / C FFI / OpenSSL）并加入 `wildstring-cast diag` 子命令后，`aarch64-unknown-linux-musl` Release 静态二进制实测如下：

- **产物规格**：`5,182,784` 字节（`~4.94 MB`，SHA-256 `bfe3bcbacd9bbac3df3757fa854a9ce62416e91504289ec9e98b13ee68d810a8`），内置 DLNA、`cast-airplay2`（异步解耦 `symphonia` 解码 + 三次样条重采样 + `alac-encoder` + PTP/HAP）与 `diag` 诊断链路。
- **`小爱音箱-7972` 真机 `diag` 实测**（`openwrt-sh` 路由器本地 `uhttpd` 提供 `--matrix-url http://127.0.0.1:18089/manifest.json`，`/tmp` 缓存校验 SHA-256，`--probe-controls --volume 20 --wait 11`）：
  - **控制探测**：`SetAVTransportURI=true`、`Play=true`、`Pause=true`（回读 `CurrentTransportState=Stopped`）、`Resume=true`、`Seek=true`、`SetNextAVTransportURI=false`（`UPnP SOAP fault 401: Invalid Action`）、`Stop=true`；精准复现与验证前文记录的两项小爱 UPnP 特性。
  - **外链测试包拉取播放**：`01_mp3_44k`（`9000 / 9000 ms`）、`03_m4a_fmp4_48k`（`10000 / 10000 ms`）、`07_flac_24_96k`（`9000 / 9000 ms`）全部进入 `Playing` 并 `PASS`，路由器 `/overlay` 保持 `153.7M`（零增长）。
- **漫步者 EDIFIER S260 解耦管线真机复测边界**：本轮交叉编译后真机验证期间，漫步者 S260 已切换至蓝牙模式使用，因此纯 Rust `cast-airplay2` 解耦重采样管线暂仅通过工作区单元测试（覆盖 44.1 / 48 / 96 kHz ALAC 重采样与 S260 PTP/RTCP `PT=87` 线缆报文格式）；真机 `diag` 含 `max_encode_us` 与 `packets_sent` 的复测待后续切换回 AirPlay 2 后补齐。
