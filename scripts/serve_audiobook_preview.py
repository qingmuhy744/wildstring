"""Disposable listener-only Web preview. No user data, real library or model configuration."""

import io
import json
import os
import secrets
import shutil
import subprocess
from contextlib import asynccontextmanager
from pathlib import Path
from tempfile import TemporaryDirectory
from uuid import uuid4

import httpx2
import uvicorn
from mutagen.id3 import APIC, TALB, TIT2, TPE1, TPE2, TRCK
from mutagen.mp3 import MP3
from PIL import Image
from pydantic import SecretStr
from serve_web_tests import ROOT, seed_bookshelf, seed_podcast
from starlette.responses import Response

from wildstring.config import Settings
from wildstring.database import Database
from wildstring.library.catalog import LibraryCatalog, LibraryInput
from wildstring.library.scanner import scan_library
from wildstring.main import create_app
from wildstring.podcast_follows import follow

STORY = "寄往海边的信"
TITLES = """雾里的车站 午后的信 栈桥尽头 雨夜 一张旧地图 无人值守的灯塔 老街 夜班船 海岸线以北的第一场雪 隧道 那架旧钢琴 博物馆的钥匙 落潮时刻 蓝色列车 潮水带来的名字 渔港 迟到的旅人 窗前的灯 远处的回声 在风吹过来之前 晚点十分钟 信封上的邮戳 天台看海 空房间 留声机的秘密 失而复得 老船长 旧城散步 缓慢的夏天 野花 台阶上的猫 白色风车 再见灯塔 图书馆的最后一天 海边的黄昏 返航 尾声""".split()
SONGS = "晨雾 白桦林 山间夜雨 长河 日落之后 温暖的灯 早春来信 海的另一端 林间 阳台的风 湖心 桥下 无边的云 旅人 慢车 玻璃窗 北岛 第三站 穿过田野 听风 渔火 一朵花的时间 萤光 小城晚安".split()
CLIP = ROOT / "tests/fixtures/audio/playback.mp3"


def art(color):
    buf = io.BytesIO()
    Image.new("RGB", (360, 360), color).save(buf, format="PNG")
    return buf.getvalue()


def seed(settings, root):
    db = Database(settings.data_dir)
    db.initialize()
    settings.music_dir.mkdir()
    settings.library_dir.mkdir()
    LibraryCatalog(db, settings).save(
        LibraryInput(
            name="试听曲库",
            source_roots=[str(settings.music_dir)],
            managed_root=str(settings.library_dir),
            default_access=True,
        )
    )
    albums = [("晨光", "#ab7652"), ("夏末", "#607965"), ("守夜人", "#555478")]
    for index, title in enumerate(SONGS):
        album, color = albums[index // 8]
        path = settings.library_dir / f"{index}.mp3"
        shutil.copyfile(CLIP, path)
        tags = MP3(path)
        tags.delete()
        tags["TIT2"] = TIT2(encoding=3, text=[title])
        tags["TALB"] = TALB(encoding=3, text=[album])
        tags["TPE1"] = TPE1(encoding=3, text=["小岛乐团"])
        tags["TPE2"] = TPE2(encoding=3, text=["小岛乐团"])
        tags["TRCK"] = TRCK(encoding=3, text=[str(index % 8 + 1)])
        tags["APIC:"] = APIC(encoding=3, mime="image/png", type=3, desc="", data=art(color))
        tags.save()
    scan_library(settings)
    seed_podcast(settings, art("#89563d"))
    folder = root / "books_source" / STORY
    folder.mkdir(parents=True)
    (folder / "cover.png").write_bytes(art("#345d63"))
    # Only this preview's numbered, synthesized clips are cached. Never scan a user's folder.
    cache = ROOT / ".cache/audiobook-preview/voice-v1"
    speaker, ffmpeg = shutil.which("espeak-ng"), shutil.which("ffmpeg")
    for i, title in enumerate(TITLES, 1):
        path = folder / f"{i:02}.mp3"
        clip = cache / path.name
        if speaker and ffmpeg and not clip.exists():
            cache.mkdir(parents=True, exist_ok=True)
            words = f"第{i}章。{title}。海边的小城刚刚醒来，一封远方的信，随着早班车到了车站。信里藏着一张船票，上面的日期正好是明天。"
            voice = subprocess.run(
                [speaker, "-v", "cmn", "--stdout", words * 3],
                capture_output=True,
                check=True,
                timeout=15,
            )
            subprocess.run(
                [ffmpeg, "-nostdin", "-v", "error", "-i", "-", "-b:a", "56k", str(path)],
                input=voice.stdout,
                check=True,
                timeout=15,
            )
            shutil.copyfile(path, clip)
        else:
            shutil.copyfile(clip if clip.is_file() else CLIP, path)
        tags = MP3(path)
        tags.delete()
        tags["TIT2"] = TIT2(encoding=3, text=[f"第 {i:02} 章 · {title}"])
        tags["TALB"] = TALB(encoding=3, text=[STORY])
        tags["TPE1"] = TPE1(encoding=3, text=["试音书房"])
        tags["TRCK"] = TRCK(encoding=3, text=[str(i)])
        tags.save()
    seed_bookshelf(settings, root, art("#846846"))
    with db.connect(scoped=False) as conn:
        return conn.execute(
            "SELECT id FROM books WHERE title=? AND has_audiobook=1", (STORY,)
        ).fetchone()[0]


async def listener(app, settings, book):
    options = {
        "transport": httpx2.ASGITransport(app=app),
        "base_url": "http://127.0.0.1",
        "headers": {"X-Wildstring-Client": "web"},
    }
    identity = {"username": "preview", "password": secrets.token_urlsafe(24)}
    async with httpx2.AsyncClient(**options) as owner:
        (
            await owner.post(
                "/api/v1/auth/login",
                json={"username": "admin", "password": settings.admin_password.get_secret_value()},
            )
        ).raise_for_status()
        (
            await owner.post("/api/v1/manage/users", json={**identity, "profile": "listener"})
        ).raise_for_status()
    async with httpx2.AsyncClient(**options) as guest:
        who = (await guest.post("/api/v1/auth/login", json=identity)).raise_for_status().json()
        follow(Database(settings.data_dir), who["id"], "radio-test", True, admitted=True)
        base = f"/api/v1/books/{book}"
        chapters = (await guest.get(base + "/audiobook")).raise_for_status().json()["chapters"]
        session = uuid4().hex
        version = 0
        for seq, (index, fraction) in enumerate(((0, 1), (2, 0.42), (4, 0.17)), 1):
            body = {
                "session_id": session,
                "device_id": "preview",
                "sequence": seq,
                "base_version": version,
                "chapter_index": index,
                "chapter_position_ms": round(chapters[index]["duration_ms"] * fraction),
                "playback_rate": 1,
                "completed": False,
            }
            version = (
                (await guest.put(base + "/listening-progress", json=body))
                .raise_for_status()
                .json()["version"]
            )
        return who["id"], "; ".join(f"{k}={v}" for k, v in guest.cookies.items()).encode("ascii")


def preview(settings, book):
    app = create_app(settings)
    lifespan = app.router.lifespan_context
    cookie = b""

    @asynccontextmanager
    async def boot(application):
        nonlocal cookie
        async with lifespan(application) as state:
            uid, cookie = await listener(app, settings, book)
            seed = {
                "bookId": book,
                "tracks": [],
                "index": -1,
                "quality": "original",
                "volume": 0.45,
                "playbackRate": 1,
                "mode": "sequential",
                "position": 0,
            }
            # This script runs only in the disposable copy of the production Web bundle.
            (settings.web_dir / "assets/preview.js").write_text(
                """
const key='wildstring:playback:__UID__';
if (!localStorage.getItem(key) || location.search.includes('trial=book')) {
  localStorage.setItem(key,JSON.stringify(__STATE__));
  if(!location.search)history.replaceState(null,'','/?view=tracks');
  const watch=new MutationObserver(()=>{
    const toggle=document.querySelector('.book-player-bar .player-options button[aria-expanded].icon-button:last-of-type');
    if (toggle) {
      watch.disconnect();
      if(toggle.getAttribute('aria-expanded')==='false')toggle.click();
    }
  });
  watch.observe(document.documentElement,{childList:true,subtree:true});
  setTimeout(()=>watch.disconnect(),12000);
}
""".replace("__UID__", uid).replace("__STATE__", json.dumps(seed)),
                encoding="utf8",
            )
            index = settings.web_dir / "index.html"
            index.write_text(
                index.read_text()
                .replace(
                    '<script type="module"',
                    '<script src="/assets/preview.js"></script><script type="module"',
                )
                .replace("<title>撒野 WildString</title>", "<title>撒野 · 听书试用</title>")
            )
            yield state

    app.router.lifespan_context = boot

    async def handle(scope, receive, send):
        if scope["type"] == "lifespan":
            return await app(scope, receive, send)
        if scope["type"] != "http":
            return await send({"type": "websocket.close", "code": 1000})
        path = scope["path"]
        # Only the disposable listener session is used. No credential, setup or management routes.
        if scope["method"] not in ("GET", "HEAD") and not path.startswith(
            (
                "/api/v1/playback/",
                "/api/v1/listening",
                "/api/v1/books/",
                "/api/v1/podcasts/episodes/",
                "/api/v1/podcasts/queue",
                "/api/v1/favorites",
            )
        ):
            return await Response(status_code=403)(scope, receive, send)
        if path.startswith(("/api/v1/manage/", "/api/v1/agent/tools/", "/mcp", "/oauth")):
            return await Response(status_code=404)(scope, receive, send)
        scope = {
            **scope,
            "headers": [
                (k, v) for k, v in scope["headers"] if k not in (b"cookie", b"authorization")
            ]
            + [(b"cookie", cookie)],
        }
        await app(scope, receive, send)

    return handle


if __name__ == "__main__":
    with TemporaryDirectory(prefix="wildstring-audiobook-preview-") as temp:
        root = Path(temp)
        settings = Settings(
            _env_file=None,
            environment="test",
            data_dir=root / "data",
            library_dir=root / "music",
            music_dir=root / "source",
            podcasts_dir=root / "podcasts",
            web_dir=root / "web",
            admin_password=SecretStr(secrets.token_urlsafe(32)),
            cookie_secure=False,
            connection_policy="mixed",
            podcast_identity_auto_backfill=False,
        )
        shutil.copytree(ROOT / "frontend/web/dist", settings.web_dir)
        book = seed(settings, root)
        uvicorn.run(
            preview(settings, book),
            host="127.0.0.1",
            port=int(os.environ.get("PASEO_PORT") or "18789"),
            access_log=False,
        )
