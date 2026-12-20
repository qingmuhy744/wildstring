"""Server-hosted custom ebook fonts validation, permissions, caching and cleanup."""

from __future__ import annotations

import struct

from test_multiple_libraries import HEADERS, listener

from wildstring.books import fonts as fonts_module


def _build_sfnt(magic: bytes, family: str, *, platform_id: int = 3, language_id: int = 0x0804):
    """Build a minimal valid SFNT TTF/OTF binary carrying head and name tables."""
    encoded = family.encode("utf-16-be") if platform_id == 3 else family.encode("mac_roman")
    # name table: format(2), count(2), stringOffset(2) + 1 nameRecord(12) + string bytes
    name_record = struct.pack(
        ">HHHHHH", platform_id, 1 if platform_id == 3 else 0, language_id, 1, len(encoded), 0
    )
    name_table = struct.pack(">HHH", 0, 1, 6 + len(name_record)) + name_record + encoded
    head_table = b"\x00" * 54

    header_len = 12 + 2 * 16
    head_offset = header_len
    name_offset = head_offset + len(head_table)
    # Table tags sorted lexicographically: 'head' before 'name'
    entries = struct.pack(">4sIII", b"head", 0, head_offset, len(head_table)) + struct.pack(
        ">4sIII", b"name", 0, name_offset, len(name_table)
    )
    return struct.pack(">4sHHHH", magic, 2, 32, 1, 0) + entries + head_table + name_table


def test_reader_font_lifecycle_validation_permissions_and_etag(
    authenticated_client, settings, monkeypatch
):
    with authenticated_client(settings) as api:
        ttf_bytes = _build_sfnt(b"\x00\x01\x00\x00", "霞鹜文楷测试")
        otf_bytes = _build_sfnt(b"OTTO", "Source Serif Demo", language_id=0x0409)

        # Empty list for owner
        initial = api.get("/api/v1/reader-fonts", headers=HEADERS)
        assert initial.status_code == 200, initial.text
        assert initial.json() == {"items": [], "can_manage": True}

        # Reject invalid / woff2 files
        bad = api.post(
            "/api/v1/reader-fonts",
            headers=HEADERS,
            files={"file": ("broken.woff2", b"wOF2" + b"\x00" * 64, "font/woff2")},
        )
        assert bad.status_code == 422
        assert bad.json()["detail"] == "invalid_font_file"

        # Upload TTF with auto-extracted CJK family name
        up_ttf = api.post(
            "/api/v1/reader-fonts",
            headers=HEADERS,
            files={"file": ("lxgw.ttf", ttf_bytes, "font/ttf")},
        )
        assert up_ttf.status_code == 201, up_ttf.text
        ttf = up_ttf.json()
        assert ttf["name"] == "霞鹜文楷测试"
        assert ttf["family"] == "霞鹜文楷测试"
        assert ttf["format"] == "ttf"
        assert ttf["file_size"] == len(ttf_bytes)

        # Duplicate SHA-256 rejected with 409
        dup = api.post(
            "/api/v1/reader-fonts",
            headers=HEADERS,
            files={"file": ("copy.ttf", ttf_bytes, "font/ttf")},
        )
        assert dup.status_code == 409
        assert dup.json()["detail"] == "font_already_exists"

        # Upload OTF with custom display name override
        up_otf = api.post(
            "/api/v1/reader-fonts",
            headers=HEADERS,
            data={"name": "自定义衬线"},
            files={"file": ("serif.otf", otf_bytes, "font/otf")},
        )
        assert up_otf.status_code == 201, up_otf.text
        otf = up_otf.json()
        assert otf["name"] == "自定义衬线"
        assert otf["family"] == "Source Serif Demo"
        assert otf["format"] == "otf"

        # Oversize upload rejected cleanly
        monkeypatch.setattr(fonts_module, "MAX_FONT_BYTES", 32)
        too_big = api.post(
            "/api/v1/reader-fonts",
            headers=HEADERS,
            files={"file": ("big.ttf", _build_sfnt(b"\x00\x01\x00\x00", "BigFont"), "font/ttf")},
        )
        assert too_big.status_code == 422
        assert too_big.json()["detail"] == "font_too_large"
        monkeypatch.undo()

        # Listener can list & download with ETag/304, but cannot upload or delete
        reader_client, _ = listener(api, [])
        listed = reader_client.get("/api/v1/reader-fonts", headers=HEADERS)
        assert listed.status_code == 200
        assert listed.json()["can_manage"] is False
        assert {item["id"] for item in listed.json()["items"]} == {ttf["id"], otf["id"]}

        denied_up = reader_client.post(
            "/api/v1/reader-fonts",
            headers=HEADERS,
            files={"file": ("x.ttf", _build_sfnt(b"\x00\x01\x00\x00", "Nope"), "font/ttf")},
        )
        assert denied_up.status_code == 403
        denied_del = reader_client.delete(f"/api/v1/reader-fonts/{ttf['id']}", headers=HEADERS)
        assert denied_del.status_code == 403

        downloaded = reader_client.get(f"/api/v1/reader-fonts/{ttf['id']}/file", headers=HEADERS)
        assert downloaded.status_code == 200
        assert downloaded.content == ttf_bytes
        etag = downloaded.headers["etag"]
        assert etag == f'"{ttf["sha256"]}"'
        cached = reader_client.get(
            f"/api/v1/reader-fonts/{ttf['id']}/file",
            headers={**HEADERS, "If-None-Match": etag},
        )
        assert cached.status_code == 304

        # Delete removes DB row and disk file
        disk_path = settings.data_dir / "reader_fonts" / ttf["filename"]
        assert disk_path.is_file()
        deleted = api.delete(f"/api/v1/reader-fonts/{ttf['id']}", headers=HEADERS)
        assert deleted.status_code == 200
        assert not disk_path.exists()
        assert api.get(f"/api/v1/reader-fonts/{ttf['id']}/file", headers=HEADERS).status_code == 404
        remaining = api.get("/api/v1/reader-fonts", headers=HEADERS).json()["items"]
        assert [item["id"] for item in remaining] == [otf["id"]]
