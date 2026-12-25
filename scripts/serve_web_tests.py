"""Serve a disposable, synthetic music library for browser integration tests."""

import io
import os
import secrets
import shutil
import signal
import subprocess
import time
from contextlib import contextmanager, nullcontext
from pathlib import Path
from tempfile import TemporaryDirectory

from mutagen.flac import FLAC
from mutagen.id3 import APIC, TALB, TIT2, TPE1, TPE2, TPOS, TRCK, USLT
from mutagen.mp3 import MP3
from PIL import Image

ROOT = Path(__file__).resolve().parents[1]


def main() -> None:
    with TemporaryDirectory(prefix="wildstring-browser-") as temporary:
        root = Path(temporary)
        zero_music = os.environ.get("WILDSTRING_TEST_ZERO_MUSIC") == "1"
        music = root / "music"
        picture = io.BytesIO()
        Image.new("RGB", (640, 640), "#8f5b39").save(picture, format="PNG")
        source = root / "source"
        source.mkdir()
        web = root / "web"
        if os.environ.get("WILDSTRING_TEST_API_ONLY") != "1":
            # Keep this server's assets stable while another independent check rebuilds dist.
            shutil.copytree(ROOT / "frontend/web/dist", web)
        if not zero_music:
            music.mkdir()
            (source / "broken.flac").write_bytes(b"Not a valid music file")
            for project in ("desktop", "mobile"):
                pending = source / f"待整理-{project}.mp3"
                shutil.copyfile(ROOT / "tests/fixtures/audio/playback.mp3", pending)
                audio = MP3(pending)
                audio.delete()
            (music / "COVER.PNG").write_bytes(picture.getvalue())
            for index, title in enumerate(("晴天测试曲", "夜晚测试曲")):
                path = music / f"{index}.mp3"
                shutil.copyfile(ROOT / "tests/fixtures/audio/playback.mp3", path)
                tags = MP3(path)
                tags["TIT2"] = TIT2(encoding=3, text=[title])
                tags["TALB"] = TALB(encoding=3, text=["合成测试专辑"])
                tags["TPE1"] = TPE1(
                    encoding=3,
                    text=["撒野测试", "客席测试"] if index == 0 else ["撒野测试"],
                )
                tags["TPE2"] = TPE2(encoding=3, text=["撒野测试"])
                tags["TRCK"] = TRCK(encoding=3, text=[str(index + 1)])
                tags["USLT::zho"] = USLT(
                    encoding=3,
                    lang="zho",
                    desc="",
                    text="[00:00]内嵌第一行\n[00:04]内嵌第二行\n[00:08]内嵌第三行",
                )
                if index == 0:
                    tags["APIC:"] = APIC(
                        encoding=3,
                        mime="image/png",
                        type=3,
                        desc="",
                        data=picture.getvalue(),
                    )
                    path.with_suffix(".lrc").write_text(
                        "[00:00]侧车第一行\n[00:03]侧车第二行\n[00:06]侧车第三行\n[00:09]侧车第四行"
                    )
                tags.save()
                if index == 1 and os.environ.get("WILDSTRING_TEST_TRANSCODING") == "1":
                    lossless = path.with_suffix(".flac")
                    subprocess.run(
                        [
                            shutil.which("ffmpeg"),
                            "-nostdin",
                            "-v",
                            "error",
                            "-f",
                            "lavfi",
                            "-i",
                            "sine=frequency=440:duration=25:sample_rate=96000",
                            "-ac",
                            "2",
                            "-c:a",
                            "flac",
                            str(lossless),
                        ],
                        check=True,
                        capture_output=True,
                        timeout=15,
                    )
                    audio = FLAC(lossless)
                    audio["title"] = title
                    audio["artist"] = "撒野测试"
                    audio["album"] = "合成测试专辑"
                    audio["lyrics"] = "[00:00]内嵌第一行\n[00:04]内嵌第二行\n[00:08]内嵌第三行"
                    audio.save()
                    path.unlink()
            if os.environ.get("WILDSTRING_TEST_LARGE_LIBRARY") == "1":
                for index in range(257):
                    path = music / f"multipage-{index:03d}.mp3"
                    shutil.copyfile(ROOT / "tests/fixtures/audio/playback.mp3", path)
                    audio = MP3(path)
                    audio["TIT2"] = TIT2(encoding=3, text=[f"跨页测试曲 {index + 1:03d}"])
                    audio["TALB"] = TALB(encoding=3, text=["跨页连续专辑"])
                    audio["TPE1"] = TPE1(encoding=3, text=["跨页测试艺人"])
                    audio["TPE2"] = TPE2(encoding=3, text=["跨页测试艺人"])
                    audio["TRCK"] = TRCK(encoding=3, text=[str(index + 1)])
                    audio.save()
            if os.environ.get("WILDSTRING_TEST_BROWSE_LIBRARY") == "1":
                # Real scan/API fixture: each populated letter spans more than a page,
                # and Z cannot be reached from the initially loaded window.
                entries = [
                    (
                        f"{prefix}歌曲 {number:03d}",
                        f"{prefix}专辑 {number:03d}",
                        f"{prefix}艺人 {number:03d}",
                        1,
                    )
                    for prefix in ("Alpha", "北京", "夜晚", "最后")
                    for number in range(1, 61)
                ]
                entries.extend(
                    (f"紧凑测试曲 {number:02d}", "紧凑测试专辑", "紧凑测试艺人", number)
                    for number in range(1, 13)
                )
                entries.extend((name, name, name, 1) for name in ("123 数字", "9 数字", "🎵", "☂"))
                for index, (title, album, artist, number) in enumerate(entries):
                    path = music / f"browse-{index:03d}.mp3"
                    shutil.copyfile(ROOT / "tests/fixtures/audio/playback.mp3", path)
                    audio = MP3(path)
                    audio["TIT2"] = TIT2(encoding=3, text=[title])
                    audio["TALB"] = TALB(encoding=3, text=[album])
                    audio["TPE1"] = TPE1(encoding=3, text=[artist])
                    audio["TPE2"] = TPE2(encoding=3, text=[artist])
                    audio["TRCK"] = TRCK(encoding=3, text=[str(number)])
                    audio.save()
            if os.environ.get("WILDSTRING_TEST_DISC_LIBRARY") == "1":
                for index, title in enumerate(("Zeta", "Beta", "Gamma", "Alpha", "Delta", "Echo")):
                    path = music / f"disc-{index}.mp3"
                    shutil.copyfile(ROOT / "tests/fixtures/audio/playback.mp3", path)
                    audio = MP3(path)
                    audio["TIT2"] = TIT2(encoding=3, text=[title])
                    audio["TALB"] = TALB(encoding=3, text=["分碟排序专辑"])
                    audio["TPE1"] = TPE1(encoding=3, text=["测试艺人"])
                    audio["TPE2"] = TPE2(encoding=3, text=["测试艺人"])
                    audio["TRCK"] = TRCK(encoding=3, text=[str(index % 3 + 1)])
                    audio["TPOS"] = TPOS(encoding=3, text=[str(index // 3 + 1)])
                    audio.save()
            if os.environ.get("WILDSTRING_TEST_LIBRARIES") == "1":
                extra_source = root / "classical-source"
                extra_source.mkdir()
                second_root = root / "classical"
                second_root.mkdir()
                path = second_root / "classical.mp3"
                shutil.copyfile(ROOT / "tests/fixtures/audio/playback.mp3", path)
                tags = MP3(path)
                tags["TIT2"] = TIT2(encoding=3, text=["跨库测试曲"])
                tags["TALB"] = TALB(encoding=3, text=["跨库测试专辑"])
                tags.save()
        else:
            sample = source / "零库试听.mp3"
            shutil.copyfile(ROOT / "tests/fixtures/audio/playback.mp3", sample)
            tags = MP3(sample)
            tags["TIT2"] = TIT2(encoding=3, text=["零库首曲"])
            tags["TALB"] = TALB(encoding=3, text=["零库专辑"])
            tags["TPE1"] = TPE1(encoding=3, text=["撒野测试"])
            tags["TPE2"] = TPE2(encoding=3, text=["撒野测试"])
            tags.save()
        api_only = os.environ.get("WILDSTRING_TEST_API_ONLY") == "1"

        if api_only or os.environ.get("WILDSTRING_TEST_BOOKSHELF") == "1":
            seed_bookshelf(root, picture.getvalue())
        if api_only:
            web.mkdir()
            (web / "index.html").touch()
        binary = root / "browser-server"
        subprocess.run(["go", "test", "-c", "-o", str(binary)], cwd=ROOT / "backend-go", check=True)
        fixture = (
            google_drive(root, picture.getvalue())
            if os.environ.get("WILDSTRING_TEST_GDRIVE") == "1"
            else nullcontext()
        )
        with fixture as drive, test_postgres() as dsn:
            env = os.environ.copy()
            env.update(
                WILDSTRING_BROWSER_ROOT=str(root),
                WILDSTRING_TEST_POSTGRES_DSN=dsn,
                WILDSTRING_DRIVE_FIXTURE=drive.base if drive else "",
            )
            import build_identity

            env.update(
                {
                    "WILDSTRING_" + k.upper(): str(v)
                    for k, v in build_identity.resolve_build(
                        ROOT, ROOT / "build-info.json", strict=False
                    ).items()
                    if v is not None
                }
            )
            with subprocess.Popen(
                [str(binary), "-test.run=^TestBrowserFixture$", "-test.v", "-test.timeout=0"],
                env=env,
            ) as server:
                signal.signal(signal.SIGTERM, lambda *_: server.terminate())
                try:
                    if server.wait() not in (0, -signal.SIGTERM):
                        raise SystemExit("Go browser test server failed")
                finally:
                    if server.poll() is None:
                        server.terminate()


@contextmanager
def test_postgres():
    password = secrets.token_hex(16)
    image = os.environ.get("WILDSTRING_GO_PG_IMAGE", "postgres:16-alpine")
    container = subprocess.check_output(
        [
            "docker",
            "run",
            "--rm",
            "-d",
            "--tmpfs",
            "/var/lib/postgresql/data",
            "-e",
            "POSTGRES_PASSWORD",
            "-p",
            "127.0.0.1::5432",
            image,
        ],
        env={**os.environ, "POSTGRES_PASSWORD": password},
        text=True,
    ).strip()
    try:
        port = (
            subprocess.check_output(["docker", "port", container, "5432/tcp"], text=True)
            .strip()
            .split(":")[-1]
        )
        for _ in range(100):
            if not subprocess.call(
                ["docker", "exec", container, "pg_isready", "-h", "127.0.0.1", "-U", "postgres"],
                stdout=subprocess.DEVNULL,
            ):
                break
            time.sleep(0.2)
        else:
            raise SystemExit("Test PostgreSQL did not start")
        yield f"postgres://postgres:{password}@127.0.0.1:{port}/postgres?sslmode=disable"
    finally:
        subprocess.run(
            ["docker", "stop", "-t", "1", container], check=True, stdout=subprocess.DEVNULL
        )


@contextmanager
def google_drive(root, picture):
    from gdrive_test_fixture import drive_fixture

    with drive_fixture() as drive:
        track = root / "cloud-track.mp3"
        shutil.copyfile(ROOT / "tests/fixtures/audio/playback.mp3", track)
        tags = MP3(track)
        tags["TIT2"] = TIT2(encoding=3, text=["云端测试曲"])
        tags["TALB"] = TALB(encoding=3, text=["云端测试专辑"])
        tags.save()
        drive.folder("cloud-music", "Drive Music")
        drive.file("cloud-track", "雾中旅途.mp3", "cloud-music", track.read_bytes())
        drive.folder("cloud-books", "Drive Books")
        drive.file(
            "cloud-ebook",
            "cloud.epub",
            "cloud-books",
            _minimal_epub_bytes("云端读本", "WildString Press", picture),
        )
        tags["TIT2"] = TIT2(encoding=3, text=["云端听书"])
        tags["TALB"] = TALB(encoding=3, text=["云端听书"])
        tags.save()
        drive.file("cloud-audiobook", "story.mp3", "cloud-books", track.read_bytes())
        yield drive


def _minimal_epub_bytes(title: str, author: str, cover: bytes) -> bytes:
    from zipfile import ZipFile

    long_paragraph = (
        "The window opened onto the quiet garden where morning light settled across cedar shelves and cotton paper. "
        * 26
    ).strip()
    buf = io.BytesIO()
    with ZipFile(buf, "w") as archive:
        archive.writestr("mimetype", "application/epub+zip")
        archive.writestr(
            "META-INF/container.xml",
            '<container><rootfiles><rootfile full-path="OEBPS/book.opf"/></rootfiles></container>',
        )
        archive.writestr("OEBPS/images/cover.png", cover)
        archive.writestr(
            "OEBPS/ch1.xhtml",
            '<html xmlns="http://www.w3.org/1999/xhtml"><body>'
            "<h1>Chapter 1 — A Window</h1>"
            f"<p>{long_paragraph}</p>"
            "</body></html>",
        )
        archive.writestr(
            "OEBPS/ch2.xhtml",
            '<html xmlns="http://www.w3.org/1999/xhtml"><body>'
            "<h1>Chapter 2 — The Door</h1>"
            "<p>A second room stood beyond the courtyard with warm analog meters.</p>"
            "</body></html>",
        )
        archive.writestr(
            "OEBPS/nav.xhtml",
            '<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops">'
            '<body><nav epub:type="toc"><ol>'
            '<li><a href="ch1.xhtml">Chapter 1 — A Window</a></li>'
            '<li><a href="ch2.xhtml">Chapter 2 — The Door</a></li>'
            "</ol></nav></body></html>",
        )
        archive.writestr(
            "OEBPS/book.opf",
            "<package><metadata>"
            f"<title>{title}</title>"
            f"<creator>{author}</creator>"
            '<meta name="cover" content="cover-img"/>'
            "</metadata>"
            "<manifest>"
            '<item id="cover-img" href="images/cover.png" media-type="image/png" properties="cover-image"/>'
            '<item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>'
            '<item id="c1" href="ch1.xhtml" media-type="application/xhtml+xml"/>'
            '<item id="c2" href="ch2.xhtml" media-type="application/xhtml+xml"/>'
            "</manifest>"
            '<spine><itemref idref="c1"/><itemref idref="c2"/></spine></package>',
        )
    return buf.getvalue()


def _paired_guide_epub_bytes(title: str, author: str, cover: bytes) -> bytes:
    from zipfile import ZipFile

    chapters = (
        (
            "ch1.xhtml",
            "第一章：阅读与听书同行",
            "欢迎体验撒野自托管书架。这段正文包含重点与批注示例，支持滚动、分页切换、句内划词高亮以及自定义颜色。",
            "在同一本书下可以随时切换电子书阅读与有声书收听；切换歌曲或播客后，底部停靠栏会保持清晰的进度与控制。"
            * 6,
        ),
        (
            "ch2.xhtml",
            "第二章：跨页排版与批注",
            "自托管书架的设计初衷，是让个人收藏的文字与声音回到同一个安静的容器里。",
            "无论是单手握持的手机，还是桌面宽屏与平板电脑，双载体书籍都可以分别保存阅读和听书进度，并在另一端进度更新时提供温和的一键对齐提示。"
            * 6,
        ),
        (
            "ch3.xhtml",
            "第三章：暖纸与声音",
            "合上书页时，最近读到的段落与听到的章节都会保留在书架详情中。",
            "继续阅读与继续收听各自保持精确锚点，不会因为章节结构差异而互相静默覆盖。" * 6,
        ),
    )
    buf = io.BytesIO()
    with ZipFile(buf, "w") as archive:
        archive.writestr("mimetype", "application/epub+zip")
        archive.writestr(
            "META-INF/container.xml",
            '<container><rootfiles><rootfile full-path="OEBPS/book.opf"/></rootfiles></container>',
        )
        archive.writestr("OEBPS/images/cover.png", cover)
        nav_items = []
        manifest_items = []
        spine_items = []
        for idx, (filename, heading, lead, body) in enumerate(chapters, start=1):
            archive.writestr(
                f"OEBPS/{filename}",
                '<html xmlns="http://www.w3.org/1999/xhtml"><body>'
                f"<h1>{heading}</h1>"
                f"<p>{lead}</p>"
                f"<p>{body}</p>"
                "</body></html>",
            )
            nav_items.append(f'<li><a href="{filename}">{heading}</a></li>')
            manifest_items.append(
                f'<item id="c{idx}" href="{filename}" media-type="application/xhtml+xml"/>'
            )
            spine_items.append(f'<itemref idref="c{idx}"/>')
        archive.writestr(
            "OEBPS/nav.xhtml",
            '<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops">'
            f'<body><nav epub:type="toc"><ol>{"".join(nav_items)}</ol></nav></body></html>',
        )
        archive.writestr(
            "OEBPS/book.opf",
            "<package><metadata>"
            f"<title>{title}</title>"
            f"<creator>{author}</creator>"
            '<meta name="cover" content="cover-img"/>'
            "</metadata>"
            "<manifest>"
            '<item id="cover-img" href="images/cover.png" media-type="image/png" properties="cover-image"/>'
            '<item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>'
            f"{''.join(manifest_items)}"
            "</manifest>"
            f"<spine>{''.join(spine_items)}</spine></package>",
        )
    return buf.getvalue()


def seed_bookshelf(root: Path, picture: bytes) -> None:
    book_src = root / "books_source"
    book_managed = root / "books_managed"
    book_managed.mkdir(parents=True, exist_ok=True)
    ebook_dir = book_src / "portable-pages"
    ebook_dir.mkdir(parents=True, exist_ok=True)
    (ebook_dir / "portable-pages.epub").write_bytes(
        _minimal_epub_bytes("Portable Pages", "WildString Press", picture)
    )
    audio_dir = book_src / "rainy-stories"
    audio_dir.mkdir(parents=True, exist_ok=True)
    (audio_dir / "cover.png").write_bytes(picture)
    titles = [
        "第一话：雨夜来信",
        "第二话：长街回声",
        *(f"电台故事 {index:02}" for index in range(3, 23)),
    ]
    for chapter_no, ch_title in enumerate(titles, start=1):
        audio = audio_dir / f"{chapter_no:02}.mp3"
        shutil.copyfile(ROOT / "tests/fixtures/audio/playback.mp3", audio)
        tags = MP3(audio)
        tags["TIT2"] = TIT2(encoding=3, text=[ch_title])
        tags["TALB"] = TALB(encoding=3, text=["雨夜电台故事集"])
        tags["TPE1"] = TPE1(encoding=3, text=["深夜电台"])
        tags["TPE2"] = TPE2(encoding=3, text=["深夜电台"])
        tags["TRCK"] = TRCK(encoding=3, text=[str(chapter_no)])
        tags.save()
    paired_dir = book_src / "wildstring-guide"
    paired_dir.mkdir(parents=True, exist_ok=True)
    (paired_dir / "cover.png").write_bytes(picture)
    (paired_dir / "wildstring-guide.epub").write_bytes(
        _paired_guide_epub_bytes("撒野漫游指南", "撒野编辑部", picture)
    )
    for chapter_no, ch_title in enumerate(
        ("第一章：阅读与听书同行", "第二章：跨页排版与批注"), start=1
    ):
        audio = paired_dir / f"0{chapter_no}.mp3"
        shutil.copyfile(ROOT / "tests/fixtures/audio/playback.mp3", audio)
        tags = MP3(audio)
        tags["TIT2"] = TIT2(encoding=3, text=[ch_title])
        tags["TALB"] = TALB(encoding=3, text=["撒野漫游指南"])
        tags["TPE1"] = TPE1(encoding=3, text=["撒野编辑部"])
        tags["TPE2"] = TPE2(encoding=3, text=["撒野编辑部"])
        tags["TRCK"] = TRCK(encoding=3, text=[str(chapter_no)])
        tags.save()


if __name__ == "__main__":
    main()
