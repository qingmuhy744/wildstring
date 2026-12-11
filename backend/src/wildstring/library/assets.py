"""Read embedded art/lyrics or bounded sidecars; only derived thumbnails are written."""

import hashlib
import io
import os
import re
import stat
from collections import OrderedDict
from concurrent.futures import Future
from contextlib import suppress
from dataclasses import dataclass, replace
from pathlib import Path
from tempfile import NamedTemporaryFile
from threading import Lock

from fastapi import HTTPException
from mutagen import File, MutagenError
from mutagen.flac import FLAC
from mutagen.mp3 import MP3
from mutagen.mp4 import MP4
from PIL import Image, ImageOps, UnidentifiedImageError

from wildstring.library.fs import fingerprint, open_parent_directory, open_source
from wildstring.library.lyrics import (
    MAX_TEXT_BYTES,
    decode_text,
    flac_lyric_texts,
    no_lyrics,
    parse_lyrics,
    synced_lines,
)
from wildstring.library.repository import LibraryRepository

MAX_COVER_BYTES = 8 * 1024 * 1024
MAX_PIXELS = 20_000_000
IMAGE_SUFFIXES = (".jpg", ".jpeg", ".png", ".webp")


@dataclass(frozen=True)
class Cover:
    path: Path
    etag: str
    source: str
    stamp: tuple | None


def source_stamp(root: Path, relative: Path):
    try:
        with open_parent_directory(root, relative) as parent:
            if parent is None:
                with open_source(root, relative) as stream:
                    info = os.fstat(stream.fileno())
            else:
                info = os.stat(relative.name, dir_fd=parent, follow_symlinks=False)
            if stat.S_ISREG(info.st_mode):
                return (*fingerprint(info), info.st_ctime_ns, info.st_mode)
    except OSError:
        pass
    return None


def cover_size(size: int) -> int:
    return 96 if size <= 96 else 320 if size <= 320 else 768


class TrackAssets:
    def __init__(self, repository: LibraryRepository):
        self.repository = repository
        self.cache = repository.database.path.parent / "covers"
        self._covers = OrderedDict()
        self._pending = {}
        self._cover_lock = Lock()

    def source(self, track_id: str) -> tuple[Path, object]:
        return self._read_audio(self.repository.source(track_id))

    def _read_audio(self, record) -> tuple[Path, object]:
        if record is None:
            raise HTTPException(404, "track_not_found")
        if record["status"] != "available":
            raise HTTPException(409, "track_unavailable")
        relative = Path(record["path"])
        try:
            with open_source(Path(record["library_root"]), relative) as source:
                before = os.fstat(source.fileno())
                if (before.st_size, before.st_mtime_ns) != (
                    record["size_bytes"],
                    record["mtime_ns"],
                ):
                    raise HTTPException(409, "file_changed_rescan_required")
                audio = File(source)
                if fingerprint(os.fstat(source.fileno())) != fingerprint(before):
                    raise HTTPException(409, "file_changed_rescan_required")
                return relative, audio
        except (OSError, MutagenError, ValueError, TypeError, IndexError, OverflowError) as error:
            raise HTTPException(409, "asset_source_unavailable") from error

    def candidates(self, relative: Path, stems: list[str], suffixes: tuple[str, ...], *, root=None):
        ranks = {
            (stem.casefold() + suffix): (index, extension)
            for index, stem in enumerate(stems)
            for extension, suffix in enumerate(suffixes)
        }
        try:
            with os.scandir(
                (self.repository.root if root is None else root) / relative.parent
            ) as entries:
                names = [
                    entry.name
                    for entry in entries
                    if entry.name.casefold() in ranks and entry.is_file(follow_symlinks=False)
                ]
        except OSError:
            return
        for name in sorted(names, key=lambda item: (*ranks[item.casefold()], item)):
            yield relative.parent / name

    def read_sidecar(self, relative: Path, limit: int, *, root=None) -> bytes | None:
        try:
            with open_source(self.repository.root if root is None else root, relative) as source:
                before = os.fstat(source.fileno())
                if before.st_size > limit:
                    return None
                data = source.read(limit + 1)
                if len(data) <= limit and fingerprint(os.fstat(source.fileno())) == fingerprint(
                    before
                ):
                    return data
        except OSError:
            return None
        return None

    def thumbnail(self, data: bytes, size: int) -> bytes | None:
        result = self._thumbnail(data, cover_size(size))
        return result[0] if result else None

    def _thumbnail(self, data: bytes, size: int) -> tuple[bytes, Path] | None:
        if not data or len(data) > MAX_COVER_BYTES:
            return None
        key = hashlib.sha256(data).hexdigest()
        target = self.cache / f"{key}-{size}.jpg"
        try:
            if target.is_file():
                return target.read_bytes(), target
            with Image.open(io.BytesIO(data)) as original:
                if (
                    original.format not in {"JPEG", "PNG", "WEBP"}
                    or original.width * original.height > MAX_PIXELS
                ):
                    return None
                original.thumbnail((size, size), Image.Resampling.LANCZOS)
                image = ImageOps.exif_transpose(original).convert("RGB")
                output = io.BytesIO()
                image.save(output, format="JPEG", quality=85, optimize=True)
                result = output.getvalue()
        except (OSError, ValueError, UnidentifiedImageError, Image.DecompressionBombError):
            return None
        # Content hashes deduplicate shared album art; atomic replacement is safe across requests.
        self.cache.mkdir(parents=True, exist_ok=True)
        temporary = None
        try:
            with NamedTemporaryFile(dir=self.cache, delete=False) as stream:
                temporary = Path(stream.name)
                stream.write(result)
            temporary.replace(target)
        finally:
            if temporary is not None:
                temporary.unlink(missing_ok=True)
        return result, target

    def _portable_art(self, root, relative, choice, media_hash):
        from wildstring.library.sidecar import DIRECTORY, MUSIC, album_folder, read_manifest

        folder = album_folder(relative)
        manifest_path = folder / DIRECTORY / "manifest.json"
        stamp = source_stamp(root, manifest_path)
        chosen, sidecar = [], []
        manifest = read_manifest(root, folder, MUSIC) if stamp is not None else None
        if manifest is not None:
            filename, sha = manifest.get("cover_file"), manifest.get("cover_sha256")
            album = ("cover.jpg", sha) if filename == "cover.jpg" and isinstance(sha, str) else None
            if album and choice and sha == choice:
                chosen.append(album)
            tracks = manifest.get("tracks")
            for item in tracks if isinstance(tracks, list) else ():
                if not isinstance(item, dict):
                    continue
                filename, sha = item.get("cover_file"), item.get("cover_sha256")
                if (
                    not isinstance(filename, str)
                    or not isinstance(sha, str)
                    or not (
                        filename == "cover.jpg"
                        or re.fullmatch(r"covers/[a-f0-9]{64}\.jpg", filename)
                    )
                ):
                    continue
                if choice and sha == choice:
                    chosen.append((filename, sha))
                if media_hash and item.get("sha256") == media_hash:
                    sidecar.append((filename, sha))
            if album:
                sidecar.append(album)
        stamps = tuple(
            (filename, sha, source_stamp(root, folder / DIRECTORY / filename))
            for filename, sha in dict.fromkeys(chosen + sidecar)
        )
        return folder, chosen, sidecar, (stamp, stamps)

    def _sidecar_cover_bytes(
        self,
        relative: Path,
        expected_sha: str | None = None,
        *,
        media_hash: str | None = None,
        root: Path | None = None,
    ) -> bytes | None:
        from wildstring.library.sidecar import verified_cover_bytes

        base = self.repository.root if root is None else root
        folder, chosen, sidecar, _ = self._portable_art(base, relative, expected_sha, media_hash)
        candidates = chosen if expected_sha is not None else sidecar
        for filename, sha in candidates:
            if data := verified_cover_bytes(base, folder, filename, sha, reencode=False):
                return data
        return None

    def _directory_art(self, root, relative):
        yield from self.candidates(
            relative,
            [relative.stem, "cover", "folder", "front", relative.parent.name],
            IMAGE_SUFFIXES,
            root=root,
        )
        parent_name = (
            relative.parent.name.casefold().replace(" ", "").replace("_", "").replace("-", "")
        )
        if parent_name.startswith(("cd", "disc")) and relative.parent != relative.parent.parent:
            yield from self.candidates(
                relative.parent,
                ["cover", "folder", "front", relative.parent.parent.name],
                IMAGE_SUFFIXES,
                root=root,
            )

    def _local_art(self, track_id, record, size, candidates):
        if record is not None and record["storage_backend"] == "gdrive":
            with suppress(OSError):
                if image := self._thumbnail(
                    (self.cache / f"remote-{track_id}.jpg").read_bytes(), size
                ):
                    return image, "embedded"
            return None
        _, audio = self._read_audio(record)
        embedded = []
        if isinstance(audio, FLAC):
            embedded = [p.data for p in sorted(audio.pictures, key=lambda p: p.type != 3)]
        elif isinstance(audio, MP3) and audio.tags:
            embedded = [
                p.data for p in sorted(audio.tags.getall("APIC"), key=lambda p: p.type != 3)
            ]
        elif isinstance(audio, MP4):
            embedded = (audio.tags or {}).get("covr", [])
        for data in embedded:
            if result := self._thumbnail(data, size):
                return result, "embedded"
        root = Path(record["library_root"])
        for path in candidates:
            data = self.read_sidecar(path, MAX_COVER_BYTES, root=root)
            if data is not None and (result := self._thumbnail(data, size)):
                return result, "directory"
        return None

    def _find_cover(self, track_id, record, size, root, choice, candidates, portable):
        from wildstring.library.sidecar import verified_cover_bytes

        folder, chosen, sidecar, _ = portable
        for filename, sha in chosen:
            data = verified_cover_bytes(root, folder, filename, sha, reencode=False)
            if data is not None:
                if result := self._thumbnail(data, size):
                    return result, "chosen"
                break
        if choice:
            data = self.read_sidecar(
                Path("artwork") / choice, MAX_COVER_BYTES, root=self.cache.parent
            )
            if data is not None and (result := self._thumbnail(data, size)):
                return result, "chosen"
        if local := self._local_art(track_id, record, size, candidates):
            return local
        for filename, sha in sidecar:
            data = verified_cover_bytes(root, folder, filename, sha, reencode=False)
            if data is not None:
                if result := self._thumbnail(data, size):
                    return result, "sidecar"
                break
        return None

    def _cached_cover(self, track_id, record, size):
        root, relative = Path(record["library_root"]), Path(record["path"])
        choice = record["artwork_choice"]
        if not choice or not re.fullmatch("[a-f0-9]{64}", choice):
            choice = None
        remote = record["storage_backend"] == "gdrive"
        media_stamp = (
            source_stamp(self.cache, Path(f"remote-{track_id}.jpg"))
            if remote
            else source_stamp(root, relative)
        )
        candidates = () if remote else tuple(self._directory_art(root, relative))
        portable = self._portable_art(root, relative, choice, record["sha256"])
        key = (
            track_id,
            size,
            root,
            relative,
            record["size_bytes"],
            record["mtime_ns"],
            record["status"],
            record["storage_backend"],
            record["sha256"],
            media_stamp,
            choice,
            source_stamp(self.cache.parent, Path("artwork") / choice) if choice else None,
            tuple((path, source_stamp(root, path)) for path in candidates),
            portable[3],
        )
        with self._cover_lock:
            if key in self._covers:
                cached = self._covers[key]
                if cached is None or (
                    cached.stamp is not None
                    and source_stamp(self.cache, Path(cached.path.name)) == cached.stamp
                ):
                    self._covers.move_to_end(key)
                    return cached
                del self._covers[key]
            pending = self._pending.get(key)
            leader = pending is None
            if leader:
                pending = self._pending[key] = Future()
        if not leader:
            return pending.result()
        try:
            resolved = self._find_cover(track_id, record, size, root, choice, candidates, portable)
            cover = None
            if resolved:
                (data, path), source = resolved
                cover = Cover(
                    path,
                    f'"{hashlib.sha256(data).hexdigest()}"',
                    source,
                    source_stamp(self.cache, Path(path.name)),
                )
            with self._cover_lock:
                self._covers[key] = cover
                if len(self._covers) > 1024:
                    self._covers.popitem(last=False)
            pending.set_result(cover)
            return cover
        except BaseException as error:
            pending.set_exception(error)
            raise
        finally:
            with self._cover_lock:
                del self._pending[key]

    def cover_file(self, track_id: str, size: int, *, inherit: bool = True, record=None):
        if record is None:
            record = self.repository.source(track_id)
        if record is None:
            raise HTTPException(404, "track_not_found")
        if result := self._cached_cover(track_id, record, cover_size(size)):
            return result
        if not inherit:
            return None
        with self.repository.database.connect() as connection:
            siblings = connection.execute(
                "SELECT id FROM tracks WHERE id<>? AND album_id=? AND status='available' "
                "AND library_visible(library_id) "
                "ORDER BY (has_cover=1 OR EXISTS(SELECT 1 FROM artwork_choices a WHERE a.track_id=tracks.id AND a.filename IS NOT NULL)) DESC, "
                "coalesce(disc_number,1), coalesce(track_number,99999), id LIMIT 20",
                (track_id, record["album_id"]),
            ).fetchall()
        for sibling in siblings:
            try:
                if result := self.cover_file(sibling[0], size, inherit=False):
                    return replace(result, source="album")
            except HTTPException:
                continue
        return None

    def cover(
        self, track_id: str, size: int = 320, *, inherit: bool = True
    ) -> tuple[bytes, str] | None:
        result = self.cover_file(track_id, size, inherit=inherit)
        return (result.path.read_bytes(), result.source) if result else None

    @staticmethod
    def _valid_image_bytes(data: bytes) -> bool:
        if not data or len(data) > MAX_COVER_BYTES:
            return False
        try:
            with Image.open(io.BytesIO(data)) as original:
                if (
                    original.format not in {"JPEG", "PNG", "WEBP"}
                    or original.width * original.height > MAX_PIXELS
                ):
                    return False
                original.load()
            return True
        except (OSError, ValueError, UnidentifiedImageError, Image.DecompressionBombError):
            return False

    def _local_cover_raw(self, track_id: str, *, record=None) -> tuple[bytes, str] | None:
        if record is None:
            record = self.repository.source(track_id)
        if record is None:
            raise HTTPException(404, "track_not_found")
        if record["storage_backend"] == "gdrive":
            with suppress(OSError):
                with (self.cache / f"remote-{track_id}.jpg").open("rb") as stream:
                    data = stream.read(MAX_COVER_BYTES + 1)
                if self._valid_image_bytes(data):
                    return data, "embedded"
            return None
        relative, audio = self._read_audio(record)
        embedded = []
        if isinstance(audio, FLAC):
            embedded = sorted(audio.pictures, key=lambda picture: picture.type != 3)
        elif isinstance(audio, MP3) and audio.tags:
            embedded = sorted(audio.tags.getall("APIC"), key=lambda picture: picture.type != 3)
        elif isinstance(audio, MP4):
            for picture in (audio.tags or {}).get("covr", []):
                raw = bytes(picture)
                if self._valid_image_bytes(raw):
                    return raw, "embedded"
        for picture in embedded:
            if self._valid_image_bytes(picture.data):
                return picture.data, "embedded"
        root = Path(record["library_root"])
        for path in self._directory_art(root, relative):
            data = self.read_sidecar(path, MAX_COVER_BYTES, root=root)
            if data is not None and self._valid_image_bytes(data):
                return data, "directory"
        return None

    def raw_cover(self, track_id: str) -> bytes | None:
        """Read unresized direct cover bytes for one track without sibling album inheritance."""
        from wildstring.library.sidecar import verified_cover_bytes

        record = self.repository.source(track_id)
        if record is None:
            raise HTTPException(404, "track_not_found")
        root, relative = Path(record["library_root"]), Path(record["path"])
        choice = record["artwork_choice"]
        if not choice or not re.fullmatch("[a-f0-9]{64}", choice):
            choice = None
        folder, chosen, sidecar, _ = self._portable_art(root, relative, choice, record["sha256"])
        if choice:
            for filename, sha in chosen:
                data = verified_cover_bytes(root, folder, filename, sha, reencode=False)
                if data is not None:
                    if self._valid_image_bytes(data):
                        return data
                    break
            with suppress(OSError):
                artwork_file = self.repository.database.path.parent / "artwork" / choice
                with artwork_file.open("rb") as stream:
                    data = stream.read(MAX_COVER_BYTES + 1)
                if hashlib.sha256(data).hexdigest() == choice and self._valid_image_bytes(data):
                    return data
        found = self._local_cover_raw(track_id, record=record)
        if found is not None:
            return found[0]
        for filename, sha in sidecar:
            data = verified_cover_bytes(root, folder, filename, sha, reencode=False)
            if data is not None:
                if self._valid_image_bytes(data):
                    return data
                break
        return None

    def local_cover(self, track_id: str, size: int = 320) -> tuple[bytes, str] | None:
        record = self.repository.source(track_id)
        if record is None:
            raise HTTPException(404, "track_not_found")
        candidates = self._directory_art(Path(record["library_root"]), Path(record["path"]))
        result = self._local_art(track_id, record, cover_size(size), candidates)
        return (result[0][0], result[1]) if result else None

    def lyrics(self, track_id: str, *, include_override: bool = True) -> dict:
        current = self.repository.for_track(track_id)
        if current.root != self.repository.root:
            return TrackAssets(current).lyrics(track_id, include_override=include_override)
        record = self.repository.source(track_id)
        remote = record is not None and record["storage_backend"] == "gdrive"
        relative, audio = (Path(record["path"]), None) if remote else self.source(track_id)
        if include_override:
            with self.repository.database.connect() as connection:
                row = connection.execute(
                    "SELECT text,selected_candidate,portable_bundle FROM track_lyrics WHERE track_id=?",
                    (track_id,),
                ).fetchone()
                if row is not None and row["selected_candidate"]:
                    from wildstring.library.online_lyrics import selected_lyrics

                    selected = selected_lyrics(connection, row["selected_candidate"])
                    if selected is not None:
                        return selected
            if row is not None and row["portable_bundle"]:
                import json

                from wildstring.library.online_lyrics import display_lyrics

                with suppress(ValueError, KeyError, TypeError):
                    return display_lyrics(json.loads(row["portable_bundle"]))
            if row is not None and row["text"] is not None:
                return parse_lyrics(row["text"], "user")
            if row is None:
                record = self.repository.source(track_id)
                if record is not None:
                    from wildstring.library.sidecar import read_music_sidecar_lyrics

                    sidecar_lyrics = read_music_sidecar_lyrics(
                        self.repository.database,
                        self.repository.root,
                        track_id,
                        relative,
                        record["size_bytes"],
                        record["mtime_ns"],
                        record.get("sha256"),
                    )
                    if sidecar_lyrics is not None:
                        return sidecar_lyrics
        if remote:
            with self.repository.database.connect() as connection:
                row = connection.execute(
                    "SELECT remote_text FROM track_lyrics WHERE track_id=?", (track_id,)
                ).fetchone()
            return parse_lyrics(row[0], "embedded") if row and row[0] else no_lyrics()
        for path in self.candidates(relative, [relative.stem], (".lrc", ".lryc")):
            data = self.read_sidecar(path, MAX_TEXT_BYTES)
            text = decode_text(data) if data is not None else None
            if text is not None:
                result = parse_lyrics(text, "sidecar_lrc")
                if result["kind"] != "none":
                    return result
        tags = getattr(audio, "tags", None) or {}
        texts = []
        if isinstance(audio, FLAC):
            texts = flac_lyric_texts(tags)
        elif isinstance(audio, MP3) and audio.tags:
            for frame in sorted(audio.tags.getall("SYLT"), key=lambda item: item.type != 1):
                if frame.format == 2 and frame.text:
                    return synced_lines(
                        [(timestamp, text.strip()) for text, timestamp in frame.text], "embedded"
                    )
            texts = [frame.text for frame in audio.tags.getall("USLT")]
        elif isinstance(audio, MP4):
            texts = tags.get("\xa9lyr", [])
        plain = None
        for text in texts:
            result = parse_lyrics(str(text), "embedded")
            if result["kind"] == "synced":
                return result
            if result["kind"] == "plain" and plain is None:
                plain = result
        if plain is not None:
            return plain
        for path in self.candidates(relative, [relative.stem], (".txt",)):
            data = self.read_sidecar(path, MAX_TEXT_BYTES)
            text = decode_text(data) if data is not None else None
            if text is not None:
                result = parse_lyrics(text, "sidecar_text")
                if result["kind"] != "none":
                    return result
        return no_lyrics()
