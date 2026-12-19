"""Read-only portable sidecar constants and helpers shared by assets and sidecar export."""

import hashlib
import io
import json
import os
import re
from contextlib import suppress
from pathlib import Path

from PIL import Image, UnidentifiedImageError

from wildstring.books.ebooks import normalized_image
from wildstring.library.fs import open_source
from wildstring.library.import_files import digest
from wildstring.library.lyrics import MAX_TEXT_BYTES, parse_lyrics, validate_lyrics_text
from wildstring.library.online_lyrics import display_lyrics, normalize_bundle

DIRECTORY = ".wildstring"
MUSIC = "wildstring.sidecar.music.v1"
BOOK = "wildstring.sidecar.book.v1"
LYRIC_BUNDLE = "wildstring.sidecar.lyrics.v1"
MAX_MANIFEST = 2 * 1024 * 1024
MAX_LYRIC_BUNDLE = 2 * 1024 * 1024
MAX_COVER_BYTES = 8 * 1024 * 1024
_SHA256_RE = re.compile(r"^[0-9a-f]{64}$")
_TRACK_COVER_RE = re.compile(r"^covers/[0-9a-f]{64}\.jpg$")
MARKUP = re.compile(
    r"<\s*(?:/\s*)?(?:script|iframe|object|embed|svg|style|link|meta|html|body|form|input)\b|javascript:",
    re.I,
)
ABSOLUTE_PATH = re.compile(r"^(?:/[A-Za-z0-9._~-]+/|[A-Za-z]:[\\/]|\\\\[^\\]+\\)")


def clean_text(value):
    return (
        isinstance(value, str)
        and len(value) <= 16000
        and "\x00" not in value
        and not MARKUP.search(value)
        and not ABSOLUTE_PATH.search(value)
    )


def read_album_description(manifest, entry):
    from wildstring.library.album_metadata import MAX_DESCRIPTION

    key = entry.get("album_key")
    groups = manifest.get("album_metadata")
    if not isinstance(key, str) or not _SHA256_RE.fullmatch(key) or not isinstance(groups, dict):
        return None
    group = groups.get(key)
    value = group.get("description") if isinstance(group, dict) else None
    return value if clean_text(value) and len(value) <= MAX_DESCRIPTION else None


def read_asset(root, relative, limit):
    try:
        with open_source(root, relative) as stream:
            value = stream.read(limit + 1)
            return value if len(value) <= limit else None
    except OSError:
        return None


def read_manifest(root, folder, schema):
    data = read_asset(root, folder / DIRECTORY / "manifest.json", MAX_MANIFEST)
    if data is None:
        return None
    try:
        manifest = json.loads(data)
    except (ValueError, RecursionError):
        return None
    return manifest if isinstance(manifest, dict) and manifest.get("schema") == schema else None


def _validate_image_bytes(payload: bytes) -> bytes | None:
    if not payload or len(payload) > MAX_COVER_BYTES:
        return None
    try:
        with Image.open(io.BytesIO(payload)) as original:
            if (
                original.format not in {"JPEG", "PNG", "WEBP"}
                or original.width * original.height > 24_000_000
            ):
                return None
            original.load()
        return payload
    except (OSError, ValueError, UnidentifiedImageError, Image.DecompressionBombError):
        return None


def verified_cover_bytes(
    root: Path, folder: Path, rel_name: str, expected_sha: str, *, reencode: bool
) -> bytes | None:
    if rel_name != "cover.jpg" and not _TRACK_COVER_RE.fullmatch(rel_name):
        return None
    if not isinstance(expected_sha, str) or not _SHA256_RE.fullmatch(expected_sha):
        return None
    payload = read_asset(root, folder / DIRECTORY / rel_name, MAX_COVER_BYTES)
    if payload is None or hashlib.sha256(payload).hexdigest() != expected_sha:
        return None
    if reencode:
        try:
            return normalized_image(payload)
        except (OSError, ValueError):
            return None
    return _validate_image_bytes(payload)


def album_folder(relative):
    return (
        relative.parent.parent
        if re.fullmatch(r"(?:CD|Disc)\s*\d+", relative.parent.name, re.I)
        else relative.parent
    )


def _track_sha256(
    database,
    root: Path,
    track_id: str | None,
    relative: Path,
    size_bytes: int | None = None,
    mtime_ns: int | None = None,
    cached_sha: str | None = None,
    *,
    hash_fn=digest,
) -> str:
    with open_source(root, relative) as stream:
        before = os.fstat(stream.fileno())
        if (
            isinstance(cached_sha, str)
            and _SHA256_RE.fullmatch(cached_sha)
            and size_bytes == before.st_size
            and mtime_ns == before.st_mtime_ns
        ):
            return cached_sha
        media_hash = hash_fn(stream)
        after = os.fstat(stream.fileno())
        if (before.st_size, before.st_mtime_ns) != (after.st_size, after.st_mtime_ns):
            raise OSError("source_changed_while_hashing")
    if track_id:
        with database.connect(write=True) as db:
            db.execute(
                "UPDATE tracks SET sha256=? WHERE id=? AND size_bytes=? AND mtime_ns=?",
                (media_hash, track_id, after.st_size, after.st_mtime_ns),
            )
    return media_hash


def _bundle_has_markup(value) -> bool:
    if isinstance(value, str):
        return bool(MARKUP.search(value))
    if isinstance(value, list):
        return any(_bundle_has_markup(item) for item in value)
    if isinstance(value, dict):
        return any(_bundle_has_markup(k) or _bundle_has_markup(v) for k, v in value.items())
    return False


def _parse_lyric_bundle_bytes(data: bytes) -> dict | None:
    if len(data) > MAX_LYRIC_BUNDLE:
        return None
    try:
        raw = json.loads(data)
    except (ValueError, RecursionError):
        return None
    if not isinstance(raw, dict) or raw.get("schema") != LYRIC_BUNDLE:
        return None
    if _bundle_has_markup(raw):
        return None
    candidate_input = {key: raw[key] for key in ("kind", "format", "lines", "layers") if key in raw}
    try:
        validated = normalize_bundle({"normalized": candidate_input}, "wildstring-sidecar")
    except ValueError:
        return None
    result = {
        "schema": LYRIC_BUNDLE,
        "kind": validated["kind"],
        "format": validated.get("format", "lrc"),
        "source": validated["source"],
        "lines": validated["lines"],
    }
    if validated.get("layers"):
        result["layers"] = validated["layers"]
    for extra_key, limit in (("source_id", 256), ("source_url", 1024)):
        val = raw.get(extra_key)
        if clean_text(val) and len(val) <= limit:
            result[extra_key] = val
    return result


def find_track_entry(tracks: list, media_hash: str) -> dict | None:
    for item in tracks:
        if isinstance(item, dict) and item.get("sha256") == media_hash:
            return item
    return None


def read_music_sidecar_lyrics(
    database,
    root: Path,
    track_id: str | None,
    relative: Path,
    size_bytes: int,
    mtime_ns: int,
    cached_sha: str | None,
) -> dict | None:
    folder = album_folder(relative)
    manifest = read_manifest(root, folder, MUSIC)
    if manifest is None or not isinstance(manifest.get("tracks"), list):
        return None
    try:
        media_hash = _track_sha256(
            database, root, track_id, relative, size_bytes, mtime_ns, cached_sha
        )
    except OSError:
        return None
    entry = find_track_entry(manifest["tracks"], media_hash)
    if entry is None:
        return None
    bundle_rel = Path("lyrics") / f"{media_hash}.json"
    if entry.get("lyric_bundle_file") == bundle_rel.as_posix():
        raw_bundle = read_asset(root, folder / DIRECTORY / bundle_rel, MAX_LYRIC_BUNDLE)
        if raw_bundle is not None:
            bundle = _parse_lyric_bundle_bytes(raw_bundle)
            if bundle is not None:
                return display_lyrics(bundle)
    lrc_rel = Path("lyrics") / f"{media_hash}.lrc"
    if entry.get("lyric_file") == lrc_rel.as_posix():
        raw_lrc = read_asset(root, folder / DIRECTORY / lrc_rel, MAX_TEXT_BYTES)
        if raw_lrc is not None:
            with suppress(UnicodeDecodeError, ValueError):
                decoded = raw_lrc.decode("utf-8")
                if not MARKUP.search(decoded):
                    valid_text = validate_lyrics_text(decoded)
                    if valid_text is not None:
                        return parse_lyrics(valid_text, "wildstring-sidecar")
    return None
