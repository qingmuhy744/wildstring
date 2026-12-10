"""Read embedded art/lyrics or bounded sidecars; only derived thumbnails are written."""

import hashlib
import io
import os
import re
from contextlib import suppress
from pathlib import Path
from tempfile import NamedTemporaryFile

from fastapi import HTTPException
from mutagen import File, MutagenError
from mutagen.flac import FLAC
from mutagen.mp3 import MP3
from mutagen.mp4 import MP4
from PIL import Image, ImageOps, UnidentifiedImageError

from wildstring.library.fs import fingerprint, open_source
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


class TrackAssets:
    def __init__(self, repository: LibraryRepository):
        self.repository = repository
        self.cache = repository.database.path.parent / "covers"

    def source(self, track_id: str) -> tuple[Path, object]:
        record = self.repository.source(track_id)
        if record is None:
            raise HTTPException(404, "track_not_found")
        if record["status"] != "available":
            raise HTTPException(409, "track_unavailable")
        relative = Path(record["path"])
        try:
            with open_source(self.repository.root, relative) as source:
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

    def candidates(self, relative: Path, stems: list[str], suffixes: tuple[str, ...]):
        ranks = {
            (stem.casefold() + suffix): (index, extension)
            for index, stem in enumerate(stems)
            for extension, suffix in enumerate(suffixes)
        }
        try:
            with os.scandir(self.repository.root / relative.parent) as entries:
                names = [
                    entry.name
                    for entry in entries
                    if entry.name.casefold() in ranks and entry.is_file(follow_symlinks=False)
                ]
        except OSError:
            return
        for name in sorted(names, key=lambda item: (*ranks[item.casefold()], item)):
            yield relative.parent / name

    def read_sidecar(self, relative: Path, limit: int) -> bytes | None:
        try:
            with open_source(self.repository.root, relative) as source:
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
        if not data or len(data) > MAX_COVER_BYTES:
            return None
        size = 96 if size <= 96 else 320 if size <= 320 else 768
        key = hashlib.sha256(data).hexdigest()
        target = self.cache / f"{key}-{size}.jpg"
        try:
            if target.is_file():
                return target.read_bytes()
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
        return result

    def _sidecar_cover_bytes(
        self, relative: Path, expected_sha: str | None = None, *, media_hash: str | None = None
    ) -> bytes | None:
        from wildstring.library.sidecar import (
            MUSIC,
            album_folder,
            read_manifest,
            verified_cover_bytes,
        )

        folder = album_folder(relative)
        manifest = read_manifest(self.repository.root, folder, MUSIC)
        if manifest is None:
            return None
        if expected_sha is not None:
            if (
                manifest.get("cover_file") == "cover.jpg"
                and manifest.get("cover_sha256") == expected_sha
            ):
                if data := verified_cover_bytes(
                    self.repository.root, folder, "cover.jpg", expected_sha, reencode=False
                ):
                    return data
            for item in manifest.get("tracks") or ():
                if (
                    isinstance(item, dict)
                    and item.get("cover_sha256") == expected_sha
                    and isinstance(item.get("cover_file"), str)
                ):
                    if data := verified_cover_bytes(
                        self.repository.root,
                        folder,
                        item["cover_file"],
                        expected_sha,
                        reencode=False,
                    ):
                        return data
            return None
        if media_hash:
            for item in manifest.get("tracks") or ():
                if (
                    isinstance(item, dict)
                    and item.get("sha256") == media_hash
                    and isinstance(item.get("cover_file"), str)
                    and isinstance(item.get("cover_sha256"), str)
                ):
                    if data := verified_cover_bytes(
                        self.repository.root,
                        folder,
                        item["cover_file"],
                        item["cover_sha256"],
                        reencode=False,
                    ):
                        return data
        if manifest.get("cover_file") == "cover.jpg" and isinstance(
            manifest.get("cover_sha256"), str
        ):
            return verified_cover_bytes(
                self.repository.root, folder, "cover.jpg", manifest["cover_sha256"], reencode=False
            )
        return None

    def cover(
        self, track_id: str, size: int = 320, *, inherit: bool = True
    ) -> tuple[bytes, str] | None:
        current = self.repository.for_track(track_id)
        if current.root != self.repository.root:
            return TrackAssets(current).cover(track_id, size, inherit=inherit)
        record = self.repository.source(track_id)
        with self.repository.database.connect() as connection:
            choice = connection.execute(
                "SELECT filename FROM artwork_choices WHERE track_id=?", (track_id,)
            ).fetchone()
        if choice and choice[0] and re.fullmatch("[a-f0-9]{64}", choice[0]):
            if record is not None:
                data = self._sidecar_cover_bytes(Path(record["path"]), choice[0])
                if data is not None and (result := self.thumbnail(data, size)):
                    return result, "chosen"
            with suppress(OSError):
                data = (self.repository.database.path.parent / "artwork" / choice[0]).read_bytes()
                if result := self.thumbnail(data, size):
                    return result, "chosen"
        result = self.local_cover(track_id, size)
        if result:
            return result
        if record is not None:
            data = self._sidecar_cover_bytes(
                Path(record["path"]), None, media_hash=record.get("sha256")
            )
            if data is not None and (sidecar_result := self.thumbnail(data, size)):
                return sidecar_result, "sidecar"
        if not inherit:
            return None
        with self.repository.database.connect() as connection:
            siblings = connection.execute(
                "SELECT id FROM tracks WHERE id<>? AND album_id=(SELECT album_id FROM tracks WHERE id=?) AND status='available' "
                "ORDER BY (has_cover=1 OR EXISTS(SELECT 1 FROM artwork_choices a WHERE a.track_id=tracks.id AND a.filename IS NOT NULL)) DESC, "
                "coalesce(disc_number,1), coalesce(track_number,99999), id LIMIT 20",
                (track_id, track_id),
            ).fetchall()
        for sibling in siblings:
            try:
                if result := self.cover(sibling[0], size, inherit=False):
                    return result[0], "album"
            except HTTPException:
                continue
        return None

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

    def _local_cover_raw(self, track_id: str) -> tuple[bytes, str] | None:
        record = self.repository.source(track_id)
        if record is not None and record["storage_backend"] == "gdrive":
            with suppress(OSError):
                with (self.cache / f"remote-{track_id}.jpg").open("rb") as stream:
                    data = stream.read(MAX_COVER_BYTES + 1)
                if self._valid_image_bytes(data):
                    return data, "embedded"
            return None
        relative, audio = self.source(track_id)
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
        for path in self.candidates(
            relative,
            [relative.stem, "cover", "folder", "front", relative.parent.name],
            IMAGE_SUFFIXES,
        ):
            data = self.read_sidecar(path, MAX_COVER_BYTES)
            if data is not None and self._valid_image_bytes(data):
                return data, "directory"
        parent_name = (
            relative.parent.name.casefold().replace(" ", "").replace("_", "").replace("-", "")
        )
        if parent_name.startswith(("cd", "disc")) and relative.parent != relative.parent.parent:
            parent_rel = relative.parent
            for path in self.candidates(
                parent_rel, ["cover", "folder", "front", parent_rel.parent.name], IMAGE_SUFFIXES
            ):
                data = self.read_sidecar(path, MAX_COVER_BYTES)
                if data is not None and self._valid_image_bytes(data):
                    return data, "directory"
        return None

    def raw_cover(self, track_id: str) -> bytes | None:
        """Read unresized direct cover bytes for one track without sibling album inheritance."""
        current = self.repository.for_track(track_id)
        if current.root != self.repository.root:
            return TrackAssets(current).raw_cover(track_id)
        record = self.repository.source(track_id)
        with self.repository.database.connect() as connection:
            choice = connection.execute(
                "SELECT filename FROM artwork_choices WHERE track_id=?", (track_id,)
            ).fetchone()
        if choice and choice[0] and re.fullmatch("[a-f0-9]{64}", choice[0]):
            if record is not None:
                data = self._sidecar_cover_bytes(Path(record["path"]), choice[0])
                if data is not None and self._valid_image_bytes(data):
                    return data
            with suppress(OSError):
                artwork_file = self.repository.database.path.parent / "artwork" / choice[0]
                with artwork_file.open("rb") as stream:
                    data = stream.read(MAX_COVER_BYTES + 1)
                if hashlib.sha256(data).hexdigest() == choice[0] and self._valid_image_bytes(data):
                    return data
        found = self._local_cover_raw(track_id)
        if found is not None:
            return found[0]
        if record is not None:
            data = self._sidecar_cover_bytes(
                Path(record["path"]), None, media_hash=record.get("sha256")
            )
            if data is not None and self._valid_image_bytes(data):
                return data
        return None

    def local_cover(self, track_id: str, size: int = 320) -> tuple[bytes, str] | None:
        found = self._local_cover_raw(track_id)
        if found is not None:
            raw, source_kind = found
            if result := self.thumbnail(raw, size):
                return result, source_kind
        return None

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
