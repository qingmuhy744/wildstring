状态：进行中

# WildString Cast Bridge (OpenWrt ARM64 / Edge CLI)

`wildstring-cast` is the lightweight LAN edge cast bridge for WildString. It handles SSDP DLNA discovery, UPnP SOAP playback control (`AVTransport:1` / `RenderingControl:1`), bounded `/tmp` or memory pre-buffering, local LAN audio proxying without leaking server tokens, pure-Rust AirPlay 2 / RAOP mDNS discovery and streaming (`symphonia` + `alac-encoder` + PTP/HAP), and interactive speaker compatibility diagnostics (`wildstring-cast diag`).

## Quick Phase 0 Hardware Probe (Router / LAN Host)

Copy the static `aarch64-unknown-linux-musl` binary onto your ARM64 OpenWrt router (`chmod +x /tmp/wildstring-cast`) and run:

```sh
# 1. Inspect network interfaces, multicast bind, and cache mount (/tmp vs /overlay)
/tmp/wildstring-cast doctor --interface br-lan

# 2. Discover DLNA MediaRenderer and AirPlay 2 / RAOP advertisements (JSON for capture logs)
/tmp/wildstring-cast discover --interface br-lan --timeout 5
/tmp/wildstring-cast discover --interface br-lan --timeout 5 --json

# 3. Direct Phase 0 DLNA or AirPlay 2 smoke test with a local audio file or test URL
/tmp/wildstring-cast play-url --interface br-lan --device "小爱" --url /tmp/sample.mp3 --title "Phase 0 Test"
/tmp/wildstring-cast play-url --interface br-lan --airplay 192.168.21.123:7000 --url /tmp/sample.flac --volume 20
```

## Speaker Compatibility Diagnostics (`diag`)

Use `wildstring-cast diag` to inspect speaker protocol descriptors, safely probe control quirks (such as UPnP `Pause` state transitions, `SetNextAVTransportURI` faults, or AirPlay 2 `/info`, transient pairing, and PTP lock), and optionally run a repeatable multi-format playback matrix from either a local directory or a remote `manifest.json` URL (downloaded into bounded `/tmp` cache with SHA-256 verification):

```sh
# 1. Inspect device descriptors + control quirks cleanly (JSON + saved report)
/tmp/wildstring-cast diag --interface br-lan --device "小爱" --probe-controls --output /tmp/diag-xiaoai.json

# 2. Run a local format matrix directory (uses manifest.json if present, else scans sorted audio files)
/tmp/wildstring-cast diag --interface br-lan --airplay 192.168.21.123:7000 --probe-controls \
  --matrix-dir /tmp/cast-diag-samples --volume 20 --wait 11 --output /tmp/diag-s260.json

# 3. Download a hosted 9-format TTS sample pack via remote manifest.json (SHA-256 verified)
/tmp/wildstring-cast diag --interface br-lan --location http://192.168.21.138:9999/a3db8222-193e-48ca-bb3e-bec0627e5778.xml \
  --probe-controls --matrix-url https://your-host.example/cast-diag-samples/manifest.json --volume 20 --wait 11
```

## OpenWrt `procd` Service Setup (Phase 1+ Daemon)

Set `CAST_NODE_TOKEN` to the node token generated in WildString settings.

```sh
install -m 0755 wildstring-cast /usr/bin/wildstring-cast
install -m 0755 cast-bridge/openwrt/wildstring-cast.init /etc/init.d/wildstring-cast

/usr/bin/wildstring-cast pair \
  --server https://your-wildstring.example.com \
  --token "$CAST_NODE_TOKEN" \
  --name openwrt-living-room \
  --interface br-lan \
  --config /etc/wildstring-cast/config.toml

/etc/init.d/wildstring-cast enable
/etc/init.d/wildstring-cast start
```

The `procd` unit binds `--interface br-lan` by default and pins transient pre-buffering to `/tmp/wildstring-cast-cache` (`--max-cache-mb 64`) so router `/overlay` flash storage is never worn out.
