"""Disposable Web preview with three synthetic, non-owner accounts. No user data, real library or model configuration."""

import io
import json
import os
import re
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
from starlette.requests import Request
from starlette.responses import Response

from wildstring.books.transcripts import CHAPTER, signature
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


def story(i):
    paragraphs = [
        "海边的小城刚刚醒来。我沿着铁轨向前走，等第一班车开进站台。从这里出发，一直走到海的那一边。",
        "那天下午，邮差带来一封远方的信。里面藏着一张小小的车票。票上的日期，恰好是明天。",
        "从码头回家的路上，我又看见了那艘蓝色的船。风吹起白色的帆，水面上亮起一串细碎的光。",
        "雨落在青石板上，屋檐下的猫伸了个懒腰。巷子深处传来熟悉的脚步声，比钟声还要准时。",
    ]
    return [f"第{i + 1:02}章 · {TITLES[i]}", *[paragraphs[(i + j) % 4] for j in range(4)]]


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
            words = "。".join(story(i - 1))
            voice = subprocess.run(
                [speaker, "-v", "cmn", "--stdout", words],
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
    (folder / f"{STORY}.txt").write_text(
        "\n".join(line for i in range(len(TITLES)) for line in story(i)), encoding="utf-8"
    )
    novella = root / "books_source" / "风铃巷值班簿"
    novella.mkdir()
    (novella / "风铃巷值班簿.txt").write_text(
        """第一章 雨夜换班
台风前一天，白鹭帮唐青把一箱旧信搬进门房。两个朋友从小一起在风铃巷长大，只有唐青还记得巷口旧钟每天慢七分钟。
门房的值班簿摊在桌上，纸面上有几行被雨水打湿的铅笔字。白鹭把窗插好，答应天亮前送出最后一封信。
第二章 站台来客
门房见白鹭带着一只蓝色信封从雨里回来。他说，刚才有位旅客来找林春，猜测这也许就是白鹭的本名。
唐青摇了摇头。她只见过那位旅客一次，没听清他要找的人住在哪一号。
天亮时，白鹭将蓝色信封交给唐青，自己去了车站。
第三章 失物招领
白鹭在失物招领处递上证件。值班员当面核对，确认白鹭本名叫夏听澜。旅客要找的林春住在隔壁。
唐青等在门外。白鹭领回那串小小的铜铃，掂了掂，说正好可以补上巷口缺的那一个。
""",
        encoding="utf-8",
    )
    seed_bookshelf(settings, root, art("#846846"))
    with db.connect(write=True) as conn:
        book = conn.execute(
            "SELECT id FROM books WHERE title=? AND has_audiobook=1 AND has_ebook=1", (STORY,)
        ).fetchone()[0]
        # Fixture timestamps approximate narration by character count. No Worker is contacted.
        for chapter in conn.execute(CHAPTER, (book,)).fetchall():
            i = chapter["chapter_index"]
            lines = story(i)
            step = chapter["duration_ms"] / 1000 / sum(map(len, lines))
            raw = []
            start = 0
            for line in lines:
                end = start + len(line) * step
                raw.append({"text": line, "start": start, "end": end, "speaker": "试音书房"})
                start = end
            conn.execute(
                """INSERT INTO compute_jobs
                (id,book_id,chapter_index,job_type,status,stage,audio_fetch_mode,
                extract_voiceprints,extra_options_json,result_json,created_at,updated_at)
                VALUES(?,?,?,'transcribe','completed','completed','nas_only',0,?,?,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)""",
                (
                    uuid4().hex,
                    book,
                    i,
                    json.dumps(signature(chapter) | {"content_mode": "audiobook"}),
                    json.dumps({"raw": raw}),
                ),
            )
        return book


PROFILES = {"listener": "听众", "editor": "资料编辑员", "librarian": "曲库管理员"}


async def preview_account(settings, book, options, identity, profile):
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
        for chapter, title in enumerate(TITLES):
            lines = story(chapter)
            notes = (
                (
                    f"《{title}》里，哪个细节暗示了时间的变化？",
                    f"把《{title}》和《{TITLES[chapter - 1]}》的场景对照一下。"
                    if chapter % 3
                    else None,
                )
                if chapter
                else ("这封信的寄信人是谁？", "对照开头和结尾的车票，整理伏笔。")
            )
            for index, note in enumerate(notes, 1):
                text = lines[index]
                annotation = {
                    "spine_index": chapter,
                    "start_block_index": index,
                    "start_char_offset": 0,
                    "end_block_index": index,
                    "end_char_offset": len(text),
                    "selected_text": text,
                    "note": note,
                    "color": "sage",
                }
                (await guest.post(base + "/annotations", json=annotation)).raise_for_status()
                if profile == "editor":
                    break
            if profile == "listener":
                break
        return who["id"], "; ".join(f"{k}={v}" for k, v in guest.cookies.items()).encode("ascii")


async def seed_accounts(app, settings, book):
    options = {
        "transport": httpx2.ASGITransport(app=app),
        "base_url": "http://127.0.0.1",
        "headers": {"X-Wildstring-Client": "web"},
    }
    accounts = {}
    async with httpx2.AsyncClient(**options) as owner:
        (
            await owner.post(
                "/api/v1/auth/login",
                json={"username": "admin", "password": settings.admin_password.get_secret_value()},
            )
        ).raise_for_status()
        for profile in PROFILES:
            identity = {"username": "preview-" + profile, "password": secrets.token_urlsafe(24)}
            (
                await owner.post("/api/v1/manage/users", json={**identity, "profile": profile})
            ).raise_for_status()
            accounts[profile] = await preview_account(settings, book, options, identity, profile)
    return accounts


def preview(settings, book):
    app = create_app(settings)
    lifespan = app.router.lifespan_context
    accounts = {}
    selector = "ws_trial_" + uuid4().hex

    @asynccontextmanager
    async def boot(application):
        nonlocal accounts
        async with lifespan(application) as state:
            accounts = await seed_accounts(app, settings, book)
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
            # Only the role names and public user IDs enter the disposable web directory.
            config = {
                "selector": selector,
                "roles": PROFILES,
                "users": {role: account[0] for role, account in accounts.items()},
                "seed": seed,
            }
            script = Path(__file__).with_name("audiobook-preview.js").read_text(encoding="utf-8")
            (settings.web_dir / "assets/preview.js").write_text(
                "const trial = " + json.dumps(config, ensure_ascii=False) + ";\n" + script,
                encoding="utf-8",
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
        # User input only selects a fixture. Never forward a browser credential to this server.
        role = Request(scope).cookies.get(selector, "listener")
        _, cookie = accounts.get(role, accounts["listener"])
        # The disposable app has no provider connections. Only allow local chat, not model setup.
        local_chat = scope["method"] == "POST" and re.fullmatch(
            r"/api/v1/agent/conversations(?:/[^/]+/messages)?", path
        )
        if (
            scope["method"] not in ("GET", "HEAD")
            and not local_chat
            and not path.startswith(
                (
                    "/api/v1/playback/",
                    "/api/v1/listening",
                    "/api/v1/books/",
                    "/api/v1/podcasts/episodes/",
                    "/api/v1/podcasts/queue",
                    "/api/v1/favorites",
                )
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
        return await app(scope, receive, send)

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
