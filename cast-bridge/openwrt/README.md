状态：进行中

# WildString Cast Bridge (OpenWrt ARM64 / Edge CLI)

`wildstring-cast` is the lightweight LAN edge cast bridge for WildString. It handles SSDP DLNA discovery, UPnP SOAP playback control (`AVTransport:1` / `RenderingControl:1`), bounded `/tmp` or memory pre-buffering, local LAN audio proxying without leaking server tokens, and AirPlay 2 / RAOP mDNS probing.

## Quick Phase 0 Hardware Probe (Router / LAN Host)

Copy the static `aarch64-unknown-linux-musl` binary onto your ARM64 OpenWrt router (`chmod +x /tmp/wildstring-cast`) and run:

```sh
# 1. Inspect network interfaces, multicast bind, and cache mount (/tmp vs /overlay)
/tmp/wildstring-cast doctor --interface br-lan

# 2. Discover DLNA MediaRenderer and AirPlay 2 / RAOP advertisements (JSON for capture logs)
/tmp/wildstring-cast discover --interface br-lan --timeout 5
/tmp/wildstring-cast discover --interface br-lan --timeout 5 --json

# 3. Direct Phase 0 DLNA smoke test with a local audio file on the router or test URL
/tmp/wildstring-cast play-url --interface br-lan --device "S260" --url /tmp/sample.mp3 --title "Phase 0 Test"
```

## OpenWrt `procd` Service Setup (Phase 1+ Daemon)

```sh
install -m 0755 wildstring-cast /usr/bin/wildstring-cast
install -m 0755 cast-bridge/openwrt/wildstring-cast.init /etc/init.d/wildstring-cast

/usr/bin/wildstring-cast pair \
  --server https://your-wildstring.example.com \
  --token <CAST_NODE_TOKEN> \
  --name openwrt-living-room \
  --interface br-lan \
  --output /etc/wildstring-cast/config.toml

/etc/init.d/wildstring-cast enable
/etc/init.d/wildstring-cast start
```

The `procd` unit binds `--interface br-lan` by default and pins transient pre-buffering to `/tmp/wildstring-cast-cache` (`--max-cache-mb 64`) so router `/overlay` flash storage is never worn out.
