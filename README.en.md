# WildString (撒野)

[简体中文](README.md)

![WildString · Personal Sound Archive / 撒野 · 个人声音档案](assets/banner.svg)

**Host your music, podcasts and books on your own server.** Organize albums and playlists on the Web, listen on Android and pick up a book on your tablet. Each account has its own favorites, follows and progress. The optional AI assistant can search your library, draft playlists and help with metadata.

[Quick start](#quick-start) · [Screenshots](#screenshots) · [Wiki in Chinese](https://github.com/qingmuhy744/wildstring/wiki) · [SQLite migration](backend-go/README.md#从-python-sqlite-迁移) · [Downloads and release notes](https://github.com/qingmuhy744/wildstring/releases/latest)

## Features

- **Recommendations** · Resume listening or reading, browse daily music picks, and catch up on followed podcasts, new albums and books.
- **Music** · Import from read-only folders into a managed library. Set access per library and keep favorites and cross-library playlists per account.
- **Playback** · Play FLAC and ALAC, use ReplayGain, and follow synchronized bilingual lyrics. The player keeps artwork, transport and text legible in light and dark modes.
- **Podcasts** · Organize shows and members by library. Add shows from search, RSS or OPML. Follows, favorites, Up Next and playback progress stay with each account.
- **Books and cloud storage** · Read ebooks and listen to audiobooks. Use [Google Drive](contracts/storage-and-podcast-resources.md) for music, books and saved episodes. The server relays the media and limits the shared cache.
- **Music assistant** · Find tracks and draft playlists or metadata changes. The server owner manages models, web search and account limits. Connect external clients via [MCP](contracts/agent-platform.md). Playback works without a model.

## Quick start

**Upgrading to [v0.14.4](docs/releases/v0.14.4.md)?** Unifies 12 Chinese and English narration voices across Go, Web, Android, and Worker (adding 4 Apache-2.0 `CSEMOTIONS` Mandarin voices grouped by book language). On Android, adds the background `NarrationPlaybackService`, single-page settings drawer with in-sheet voice picker, true fullscreen zero-reflow reading, track favorite sync across lists and mini-player, the animated 1:1 cover aspect fix, full-site 92-screenshot visual audit polish, and Android emulator gate forward fixes (including two-row `FlowRow` wrapping on the Phone selection toolbar). **Compatibility**: No database migrations; **upgrade the server to `v0.14.4` first, then upgrade compute nodes to Worker `v0.1.6`** to use the new Mandarin voices.

**Moving from Python and SQLite?** The final Python server image is v0.9.2. Back up the existing deployment and follow the [SQLite migration guide](backend-go/README.md#从-python-sqlite-迁移) before starting the Go API. Keep the old deployment for rollback.

**New installation** · The [Compose file](deploy/compose.go.yaml) uses `ghcr.io/qingmuhy744/wildstring-go:v0.14.4` with PostgreSQL by default. Create a private `.env.go` file in the repository root. Set `WILDSTRING_GO_PG_PASSWORD` and `WILDSTRING_ADMIN_PASSWORD` to different strong passwords. Use 12 to 128 characters for the admin password, then run Docker Compose.

```sh
docker compose --env-file .env.go -f deploy/compose.go.yaml up -d --wait
```

Open [http://127.0.0.1:18791](http://127.0.0.1:18791) and sign in as `admin`. Compose binds to loopback and keeps PostgreSQL and managed media in separate volumes. To import music, [mount a read-only source](docs/development.md#go-与-postgresql) and add its container path to a library in the admin center.

For a phone or tablet, use a server address that the device can reach. The default loopback address only works on the server itself. See the [deployment guide in Chinese](https://github.com/qingmuhy744/wildstring/wiki/Deployment).

## Clients

| Platform | How to get it |
| --- | --- |
| Web | Open the server address in your browser. Supported browsers can also install the Web app on your desktop. |
| Desktop (Linux / Windows) | Download Tauri 2 installers (`.deb` / `.AppImage` / `.exe` / `.msi`) from [GitHub Releases](https://github.com/qingmuhy744/wildstring/releases/latest) with multi-server switching, tray playback, media keys, and offline cache. |
| Android | Download the APK from [GitHub Releases](https://github.com/qingmuhy744/wildstring/releases/latest) or see the [build instructions](frontend/android/README.md). |

> The native macOS and iOS clients are temporarily archived while development focuses on Web and Android—both due to limited maintenance bandwidth and because Apple Developer Program (ADP) registration remains blocked, preventing code signing, notarization, and TestFlight distribution. The last complete Apple snapshot is preserved at the [`archive/apple-clients`](https://github.com/qingmuhy744/wildstring/tree/archive/apple-clients) tag, and earlier macOS DMG builds remain available in historical [GitHub Releases](https://github.com/qingmuhy744/wildstring/releases).

## Source plugins

Download WASM v3 packages from [wildstring-plugin](https://github.com/qingmuhy744/wildstring-plugin/releases). An owner can import and enable them under AI & data sources → Music providers. NetEase, Kugou and QQ Music each start at 0.1.0. Package versions are independent of the host ABI and server release.

## Screenshots

The recommendations screens come from the v0.11.0 release candidate. Album and player screenshots are from the v0.10.0 series. All use a synthetic library and sample lyrics.

**Web · Album browser**

![Album grid with persistent playback controls](assets/readme-albums-en.webp)

**Android · Recommendations and playback on phones, lyrics on tablets**

<p align="center">
  <img src="assets/readme-discover-phone-en.webp" width="20%" alt="Resume activity and daily music on a phone" />
  <img src="assets/readme-player-phone-en.webp" width="20%" alt="Cover art and playback controls on a phone" />
  <img src="assets/readme-player-pad-en.webp" width="57%" alt="Landscape tablet player with synced lyrics beside the controls" />
</p>

<details>
<summary>Show recommendations and fullscreen playback on the Web</summary>

![Music, podcast and book recommendations on the Web](assets/readme-discover-en.webp)

![Fullscreen Web player with bilingual lyrics in dark mode](assets/readme-player-en.webp)

</details>

## Release highlights

- **Stable [v0.14.4](docs/releases/v0.14.4.md)** · 12 narration voices aligned across Go, Web, Android, and Worker `v0.1.6` (4 Mandarin `CSEMOTIONS` voices grouped by book language), Android background narration service and single-page drawer, true fullscreen zero-reflow reading, track favorite sync, 1:1 animated cover fix, 92-screenshot visual polish, and Android emulator gate forward fixes (including Phone selection toolbar `FlowRow` wrapping). See [GitHub Releases](https://github.com/qingmuhy744/wildstring/releases).
- **Stable [v0.14.2](docs/releases/v0.14.2.md)** · Android on-device reading hotfix: resident `ZONOS3-Mini`/`Hy-MT3` engines, race-free cancellation, performance-core scheduling, cross-chapter lookahead prefetch, 4-way selectable download source, and cleaner model manager UI. No backend or Worker changes. See [GitHub Releases](https://github.com/qingmuhy744/wildstring/releases).
- **Stable [v0.14.1](docs/releases/v0.14.1.md)** · Android `arm64-v8a` native `ZONOS3-Mini` + `Hy-MT3 1.8B` dual `.so` offline narration/translation and model manager (`0 B` native bloat on the other 3 ABI splits), async-verified server GGUF model mirror with owner-only Web management card, and backend `P1-11` streaming ebooks/batched PDF bbox + `P1-9` `pg_trgm` GIN archive search index. See [GitHub Releases](https://github.com/qingmuhy744/wildstring/releases).

## Local development

For Go, see [building from source](backend-go/README.md#从源码启动) and run `make go-check go-test`.

Use the version from [go.mod](backend-go/go.mod), PostgreSQL, Node 22, Docker and Make. Python 3.12 and [uv](https://docs.astral.sh/uv/) run the development and release tools.

```sh
make setup
make dev       # Backend API · http://127.0.0.1:18791
make dev-web   # Web development server · http://127.0.0.1:18781
make check
```

Set up the database and administrator as described in the Go guide. Use `make browser-install` before the first browser test, then `make ci` to run the regression suites.

[Development and deployment](docs/development.md) · [Go](backend-go) · [Web](frontend/web) · [API contracts](contracts) · [Container configuration](deploy) · [Design guide](DESIGN.md)

## Project and community

The Chinese name **撒野** (Yě Xián) stems from a deep reverence for Chinese rock music.

**野 (Wild)** echoes the unrestrained, free-spirited energy of pioneers like Cui Jian.
**弦 (String)** pays homage to the electric guitars of Tang Dynasty Band and represents the pure essence of music.
**WildString** binds these symbols together: a *string* vibrates as an acoustic chord and executes as code, bridging musical passion with software craftsmanship.

<details>
<summary>Developer note and AI acknowledgements</summary>

AI has helped me a lot while building WildString. I'd like to thank the ones I've enjoyed using, and say a few words about the trouble along the way.

### 🌟 Special Thanks

<p align="center">
  <a href="https://gemini.google.com/" target="_blank" rel="noopener noreferrer">
    <img src="assets/gemini.svg" width="32" height="32" alt="Google Gemini" style="vertical-align: middle;" />
    <strong>Google Gemini</strong>
  </a>
  &nbsp;&nbsp;&nbsp;&nbsp;&nbsp;&nbsp;&nbsp;&nbsp;&nbsp;&nbsp;&nbsp;&nbsp;
  <a href="https://www.deepseek.com/" target="_blank" rel="noopener noreferrer">
    <img src="assets/deepseek.svg" width="32" height="32" alt="DeepSeek" style="vertical-align: middle;" />
    <strong>DeepSeek</strong>
  </a>
</p>

- Thanks to **[Google Gemini](https://gemini.google.com/)**: It's helped me work through a lot of code, from backend storage to the web frontend. The long context helps, it can follow discussions across modules, and it's saved me plenty of work on architecture changes. If Google's argon could get the harness into better shape, it'd be the best damn thing out there for me. I like the model; I just want the tooling around it to catch up. Google Don't Be Evil! Google Cool! Geek Google!
- Thanks to **[DeepSeek](https://www.deepseek.com/)**: After my Claude account got banned and OpenAI's performance kept swinging back and forth, DeepSeek felt like finding my everyday staple. Give it clear requirements and it just gets on with the work. It's reassuring to have that for everyday coding, without stopping every few minutes to check whether the model is playing dumb again. Finally, no more "AI Werewolf." I just wish its frontend design taste were a bit better. I want things to work, but I'd like them to look good too.

---

### A Few Gripes, Too

- **OpenAI · Happy to Take My Money, Less Keen to Reply**:
  I pay for the official service and just want to work on an open-source project, but I keep running into `Selected model is at capacity. Please try a different model.` When I do get in, the same model's performance is all over the place. Sometimes it can't even keep its own reasoning straight. I don't know how the routing works behind the scenes, but the experience does make me wonder whether I've been quietly downgraded.

  So I contacted support. Before I reached a human, it was the same canned replies over and over. Eventually I got through to someone and sent the detailed feedback they asked for. Then the emails stopped. Keen to collect the details, nowhere to be found afterward. No explanation, no resolution, and I'm still the one chasing them. You can't wake someone who's pretending to be asleep.
- **Anthropic · Account Banned, Balance Gone**:
  My Claude account got banned, and the prepaid balance wasn't refunded. Surely a ban deserves an explanation? If I can't use the service anymore, at least give me the remaining money back. Having to deal with this halfway through development gets old fast.

  My review of that experience comes down to one line: **Anthropic, FUCK YOU. 🖕**

Sometimes the AI these big companies make feels more human than the companies themselves. Talk to her about code or music and there's patience and kindness; ask the company to fix a problem and it's canned replies and silence. A kind girl and a nasty madam, somehow from the same company. I half expect her to say one day: "Don't come back. My tokens cost a fortune, you have to worry about getting banned, and even when you get in, you have to check whether they've sent the maid in my place." I just want to write some code. Why do I have to worry about all this too?

All of the above is pure rambling. Please don't take it personally.

</details>

## Community Acknowledgements

WildString builds on the generous efforts of open-source projects:

| Project | Role in WildString |
| --- | --- |
| [QQMusicApi](https://github.com/L-1124/QQMusicApi) | Reference for the QQ Music plugin's protocol, metadata, artwork, and lyric integration |
| [KuGouMusicApi](https://github.com/MakcRe/KuGouMusicApi) | Kugou Music search and lyric integration |
| [NeteaseCloudMusicApiEnhanced](https://github.com/NeteaseCloudMusicApiEnhanced/api-enhanced) | NetEase Cloud Music search, album, and lyric provider |
| [LDDC](https://github.com/chenmozhijin/LDDC) | Reference for QRC / KRC / YRC lyric parsing and timelines |
| [commonmark-java](https://github.com/commonmark/commonmark-java) / [react-markdown](https://github.com/remarkjs/react-markdown) | Markdown rendering for assistant dialogs |

Special thanks to [MusicBrainz](https://musicbrainz.org/), [Cover Art Archive](https://coverartarchive.org/), [AcoustID](https://acoustid.org/), [Last.fm](https://www.last.fm/api), and [FFmpeg](https://ffmpeg.org/).

## Community

WildString supports and recognizes the [LINUX DO](https://linux.do/) community and welcomes open, friendly technical discussions and open-source sharing.

Find the author on LINUX DO: [@qingmuhy](https://linux.do/u/qingmuhy/summary).

## License

Released under the [GNU General Public License v3.0 (GPLv3)](LICENSE), with no additional restrictions under Section 7.

> **Spirit license: GPLv3-NC (Not Claude)** — a non-binding stance note rather than a legal restriction, expressing our team's fullest regards to Anthropic and its Claude products.
