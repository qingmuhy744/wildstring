"""Server-hosted custom ebook fonts (.ttf / .otf) with SFNT validation."""

import hashlib
import os
import re
import struct
import time
from pathlib import Path
from typing import Annotated
from uuid import uuid4

from fastapi import APIRouter, Depends, File, Form, HTTPException, Request, Response, UploadFile
from fastapi.responses import FileResponse

from wildstring.permissions import dependency, scopes_for

MAX_FONT_BYTES = 30 * 1024 * 1024
_CHUNK_BYTES = 1024 * 1024
_CONTROL_RE = re.compile(r"[\x00-\x1f\x7f]+")
_FONT_ID_RE = re.compile(r"^[a-f0-9]{32}$")


def _clean_text(value: str, max_len: int = 80) -> str:
    cleaned = _CONTROL_RE.sub(" ", value)
    return " ".join(cleaned.split())[:max_len]


def _decode_name_record(platform_id: int, encoding_id: int, raw: bytes) -> str:
    try:
        if platform_id == 3 and encoding_id in (1, 10):
            return raw.decode("utf-16-be", errors="ignore")
        if platform_id == 1 and encoding_id == 0:
            return raw.decode("mac_roman", errors="ignore")
        if platform_id == 0:
            return raw.decode("utf-16-be", errors="ignore")
    except (LookupError, UnicodeError):
        return ""
    return ""


def _parse_family_name(name_table: bytes) -> str:
    if len(name_table) < 6:
        return ""
    _fmt, count, string_offset = struct.unpack_from(">HHH", name_table, 0)
    if string_offset > len(name_table) or 6 + count * 12 > len(name_table):
        return ""
    best: tuple[int, str] | None = None
    id_rank = {16: 30, 1: 20, 4: 10}
    for index in range(count):
        platform_id, encoding_id, language_id, name_id, length, offset = struct.unpack_from(
            ">HHHHHH", name_table, 6 + index * 12
        )
        if name_id not in id_rank:
            continue
        start = string_offset + offset
        end = start + length
        if end > len(name_table):
            continue
        decoded = _clean_text(_decode_name_record(platform_id, encoding_id, name_table[start:end]))
        if not decoded:
            continue
        if platform_id == 3 and encoding_id in (1, 10):
            lang_rank = 9 if language_id == 0x0804 else 8 if language_id == 0x0409 else 6
        elif platform_id == 0:
            lang_rank = 4
        elif platform_id == 1 and encoding_id == 0:
            lang_rank = 2
        else:
            continue
        score = id_rank[name_id] * 10 + lang_rank
        if best is None or score > best[0]:
            best = (score, decoded)
    return best[1] if best else ""


def inspect_font(data: bytes) -> tuple[str, str]:
    """Validate SFNT header/table bounds and extract (format, family_name)."""
    if len(data) < 12:
        raise HTTPException(422, "invalid_font_file")
    magic = data[:4]
    if magic in (b"\x00\x01\x00\x00", b"true"):
        fmt = "ttf"
    elif magic == b"OTTO":
        fmt = "otf"
    else:
        raise HTTPException(422, "invalid_font_file")
    num_tables = struct.unpack_from(">H", data, 4)[0]
    if not 1 <= num_tables <= 64 or 12 + num_tables * 16 > len(data):
        raise HTTPException(422, "invalid_font_file")
    tables: dict[bytes, tuple[int, int]] = {}
    for index in range(num_tables):
        tag, _checksum, offset, length = struct.unpack_from(">4sIII", data, 12 + index * 16)
        if offset > len(data) or length > len(data) - offset:
            raise HTTPException(422, "invalid_font_file")
        tables[tag] = (offset, length)
    if b"head" not in tables or b"name" not in tables:
        raise HTTPException(422, "invalid_font_file")
    name_offset, name_length = tables[b"name"]
    family = _parse_family_name(data[name_offset : name_offset + name_length])
    return fmt, family


def _serialize(row) -> dict:
    return {
        "id": row["id"],
        "name": row["name"],
        "family": row["family"],
        "format": row["format"],
        "filename": row["filename"],
        "sha256": row["sha256"],
        "file_size": row["file_size"],
        "created_at": row["created_at"],
    }


def _safe_font_path(fonts_dir: Path, filename: str) -> Path:
    root = fonts_dir.resolve()
    target = (root / filename).resolve()
    if target.parent != root:
        raise HTTPException(404, "font_not_found")
    return target


def router(database, settings, auth):
    api = APIRouter()
    book_reader = Annotated[dict, Depends(dependency(auth, "books:read"))]
    font_manager = Annotated[dict, Depends(dependency(auth, "books:upload_ebook"))]
    fonts_dir = settings.data_dir / "reader_fonts"

    @api.get("/reader-fonts")
    def list_fonts(user: book_reader):
        with database.connect(scoped=False) as db:
            rows = db.execute(
                "SELECT id,name,family,format,filename,sha256,file_size,created_at "
                "FROM reader_fonts ORDER BY created_at DESC, id DESC"
            ).fetchall()
        return {
            "items": [_serialize(row) for row in rows],
            "can_manage": "books:upload_ebook" in scopes_for(user),
        }

    @api.post("/reader-fonts", status_code=201, dependencies=[Depends(auth.require_client)])
    async def upload_font(
        user: font_manager,
        file: Annotated[UploadFile, File()],
        name: Annotated[str | None, Form()] = None,
    ):
        chunks: list[bytes] = []
        total = 0
        limit = MAX_FONT_BYTES
        try:
            while True:
                chunk = await file.read(_CHUNK_BYTES)
                if not chunk:
                    break
                total += len(chunk)
                if total > limit:
                    raise HTTPException(422, "font_too_large")
                chunks.append(chunk)
        finally:
            await file.close()
        data = b"".join(chunks)
        fmt, family = inspect_font(data)
        digest = hashlib.sha256(data).hexdigest()
        fallback = Path(file.filename or "").stem
        display_name = _clean_text(name or "") or family or _clean_text(fallback) or "Custom Font"
        font_id = uuid4().hex
        stored_name = f"{font_id}.{fmt}"
        fonts_dir.mkdir(parents=True, exist_ok=True)
        final_path = _safe_font_path(fonts_dir, stored_name)
        tmp_path = fonts_dir / f".tmp-{uuid4().hex}"
        with database.connect(scoped=False) as db:
            if db.execute("SELECT 1 FROM reader_fonts WHERE sha256=?", (digest,)).fetchone():
                raise HTTPException(409, "font_already_exists")
        try:
            with open(tmp_path, "wb") as stream:
                stream.write(data)
                stream.flush()
                os.fsync(stream.fileno())
            os.replace(tmp_path, final_path)
            now_ts = time.time()
            with database.connect(write=True) as db:
                db.execute(
                    "INSERT INTO reader_fonts(id,name,family,format,filename,sha256,file_size,uploaded_by,created_at) "
                    "VALUES (?,?,?,?,?,?,?,?,?)",
                    (
                        font_id,
                        display_name,
                        family,
                        fmt,
                        stored_name,
                        digest,
                        total,
                        user["id"],
                        now_ts,
                    ),
                )
        except Exception as error:
            tmp_path.unlink(missing_ok=True)
            final_path.unlink(missing_ok=True)
            if "UNIQUE" in str(error).upper():
                raise HTTPException(409, "font_already_exists") from error
            raise
        return {
            "id": font_id,
            "name": display_name,
            "family": family,
            "format": fmt,
            "filename": stored_name,
            "sha256": digest,
            "file_size": total,
            "created_at": now_ts,
        }

    @api.delete("/reader-fonts/{font_id}", dependencies=[Depends(auth.require_client)])
    def delete_font(font_id: str, _user: font_manager):
        if not _FONT_ID_RE.match(font_id):
            raise HTTPException(404, "font_not_found")
        with database.connect(write=True) as db:
            row = db.execute(
                "DELETE FROM reader_fonts WHERE id=? RETURNING filename",
                (font_id,),
            ).fetchone()
        if row is None:
            raise HTTPException(404, "font_not_found")
        _safe_font_path(fonts_dir, row["filename"]).unlink(missing_ok=True)
        return {"ok": True}

    @api.get("/reader-fonts/{font_id}/file")
    def font_file(font_id: str, request: Request, _user: book_reader):
        if not _FONT_ID_RE.match(font_id):
            raise HTTPException(404, "font_not_found")
        with database.connect(scoped=False) as db:
            row = db.execute(
                "SELECT filename,format,sha256 FROM reader_fonts WHERE id=?",
                (font_id,),
            ).fetchone()
        if row is None:
            raise HTTPException(404, "font_not_found")
        path = _safe_font_path(fonts_dir, row["filename"])
        if not path.is_file():
            raise HTTPException(404, "font_not_found")
        etag = f'"{row["sha256"]}"'
        headers = {
            "ETag": etag,
            "Cache-Control": "private, max-age=31536000, immutable",
        }
        inm = request.headers.get("if-none-match", "")
        if inm:
            candidates = {item.strip().removeprefix("W/") for item in inm.split(",")}
            if etag in candidates or "*" in candidates:
                return Response(status_code=304, headers=headers)
        media_type = "font/ttf" if row["format"] == "ttf" else "font/otf"
        return FileResponse(path, media_type=media_type, headers=headers)

    return api
