import io

from PIL import Image
from test_personal_library import music
from test_providers import HEADERS

from wildstring.database import Database
from wildstring.library.scanner import scan_library


def _sample_cover(color=(255, 0, 0)):
    buf = io.BytesIO()
    img = Image.new("RGB", (100, 100), color=color)
    img.save(buf, format="JPEG")
    return buf.getvalue()


def test_album_management_metadata_and_cover(settings, authenticated_client):
    music(settings, "CD01/01.一无所有.flac", ["崔健"], ["崔健"], album="新长征路上的摇滚", number=1)
    music(settings, "CD01/02.假行僧.flac", ["崔健"], ["崔健"], album="新长征路上的摇滚", number=2)
    scan_library(settings)

    with authenticated_client(settings) as client:
        albums_res = client.get("/api/v1/albums")
        assert albums_res.status_code == 200
        album_id = albums_res.json()["items"][0]["id"]

        # 1. 检查 metadata_album 返回
        meta_res = client.get(f"/api/v1/manage/metadata/albums?album_id={album_id}")
        assert meta_res.status_code == 200
        data = meta_res.json()
        assert data["album_id"] == album_id
        assert data["primary_title"] == "新长征路上的摇滚"
        assert "崔健" in data["primary_artists"]
        assert len(data["tracks"]) == 2
        assert data["discs"] == [1]

        # 2. 批量修改专辑元数据（省略 tracks，自动应用）
        update_res = client.put(
            "/api/v1/manage/metadata/albums",
            headers=HEADERS,
            json={
                "album_id": album_id,
                "overrides": {
                    "album": "新长征路上的摇滚 (特别版)",
                    "album_artists": ["崔健"],
                    "release_date": "1989-02-01",
                    "label": "中国旅游声像出版社",
                    "catalog_number": "CS-001",
                    "genres": ["摇滚", "独立"],
                },
            },
        )
        assert update_res.status_code == 200

        # 重新获取新 album_id 下的元数据，并核验 update 接口返回的 album_id 已同步更新
        new_albums = client.get("/api/v1/albums").json()["items"]
        new_album_id = new_albums[0]["id"]
        updated_data = client.get(f"/api/v1/manage/metadata/albums?album_id={new_album_id}").json()
        assert update_res.json() == {
            "album_id": new_album_id,
            "album_ids": [new_album_id],
            "destination_track_count": 2,
            "destination_membership": updated_data["membership"],
            "updated": 2,
        }
        assert updated_data["primary_title"] == "新长征路上的摇滚 (特别版)"
        assert updated_data["label"] == "中国旅游声像出版社"
        assert updated_data["catalog_number"] == "CS-001"
        assert "摇滚" in updated_data["genres"]

        # 3. 上传专辑封面
        cover_bytes = _sample_cover()
        upload_res = client.post(
            f"/api/v1/manage/albums/{new_album_id}/cover",
            headers=HEADERS,
            files={"file": ("custom_cover.jpg", cover_bytes, "image/jpeg")},
            data={"save_sidecar": "true"},
        )
        assert upload_res.status_code == 200
        cover_info = upload_res.json()
        assert cover_info["album_id"] == new_album_id
        assert cover_info["tracks_updated"] == 2
        assert "image_sha256" in cover_info

        # 检查是否成功标记 has_cover 和 custom_cover
        check_data = client.get(f"/api/v1/manage/metadata/albums?album_id={new_album_id}").json()
        assert check_data["has_custom_cover"] is True

        # 检查物理目录中是否保存了 cover.jpg (CD01 的上一级或者本级)
        sidecar = settings.library_dir / "CD01" / "cover.jpg"
        if not sidecar.is_file():
            sidecar = settings.library_dir / "cover.jpg"
        assert sidecar.is_file()

        # 4. 删除自定义封面
        del_res = client.delete(
            f"/api/v1/manage/albums/{new_album_id}/cover",
            headers=HEADERS,
        )
        assert del_res.status_code == 200
        after_del = client.get(f"/api/v1/manage/metadata/albums?album_id={new_album_id}").json()
        assert after_del["has_custom_cover"] is False


def test_album_update_reports_split_and_expanded_destinations(settings, authenticated_client):
    music(settings, "Disc 1/01.flac", ["艺人"], ["艺人"], album="多碟专辑")
    music(settings, "Disc 2/02.flac", ["艺人"], ["艺人"], album="多碟专辑")
    music(settings, "Disc 3/03.flac", ["艺人"], ["艺人"], album="既有专辑")
    scan_library(settings)
    with authenticated_client(settings) as client:
        endpoint = "/api/v1/manage/metadata/albums"
        albums = {
            item["title"]: item["id"] for item in client.get("/api/v1/albums").json()["items"]
        }
        original = client.get(endpoint, params={"album_id": albums["多碟专辑"]}).json()
        tracks = [
            {"track_id": item["track_id"], "version": item["metadata_version"]}
            for item in original["tracks"]
        ]
        split = client.put(
            endpoint,
            headers=HEADERS,
            json={
                "album_id": original["album_id"],
                "tracks": tracks,
                "overrides": {"album_artists": []},
            },
        )
        assert split.status_code == 200, split.text
        result = split.json()
        assert result["updated"] == 2
        assert len(set(result["album_ids"])) == 2
        assert result["album_id"] == result["album_ids"][0]
        assert result["destination_track_count"] is None
        assert result["destination_membership"] is None
        for album_id, expected in zip(result["album_ids"], tracks, strict=True):
            detail = client.get(endpoint, params={"album_id": album_id}).json()
            assert [track["track_id"] for track in detail["tracks"]] == [expected["track_id"]]
        merged = client.put(
            endpoint,
            headers=HEADERS,
            json={
                "album_id": result["album_id"],
                "overrides": {"album": "既有专辑", "album_artists": ["艺人"]},
            },
        )
        assert merged.status_code == 200, merged.text
        assert merged.json() == {
            "album_id": albums["既有专辑"],
            "album_ids": [albums["既有专辑"]],
            "destination_track_count": 2,
            "destination_membership": client.get(
                endpoint, params={"album_id": albums["既有专辑"]}
            ).json()["membership"],
            "updated": 1,
        }


def test_album_cover_write_checks_membership_without_side_effects(settings, authenticated_client):
    music(settings, "Disc 1/01.flac", ["艺人"], ["艺人"], album="封面目标")
    music(settings, "Disc 2/02.flac", ["艺人"], ["艺人"], album="另一专辑")
    scan_library(settings)
    database = Database(settings.data_dir)

    def cover_state():
        with database.connect() as db:
            rows = db.execute(
                """SELECT t.id,t.has_cover,m.version,a.filename,a.version
                FROM tracks t JOIN track_metadata m ON m.track_id=t.id
                LEFT JOIN artwork_choices a ON a.track_id=t.id ORDER BY t.id"""
            ).fetchall()
        files = {
            path: path.read_bytes()
            for path in settings.library_dir.rglob("*")
            if path.is_file() and (path.suffix == ".jpg" or ".wildstring" in path.parts)
        }
        return list(map(tuple, rows)), files

    with authenticated_client(settings) as client:
        endpoint = "/api/v1/manage/metadata/albums"
        albums = {
            item["title"]: item["id"] for item in client.get("/api/v1/albums").json()["items"]
        }
        album_id = albums["封面目标"]
        cover_path = f"/api/v1/manage/albums/{album_id}/cover"
        params = {"album_id": album_id}
        old_membership = client.get(endpoint, params=params).json()["membership"]
        legacy = client.post(
            cover_path,
            headers=HEADERS,
            files={"file": ("old.jpg", _sample_cover(), "image/jpeg")},
            data={"save_sidecar": "true"},
        )
        assert legacy.status_code == 200, legacy.text
        moved = client.put(
            endpoint,
            headers=HEADERS,
            json={"album_id": albums["另一专辑"], "overrides": {"album": "封面目标"}},
        )
        assert moved.status_code == 200, moved.text
        latest = client.get(endpoint, params=params).json()
        membership = latest["membership"]
        assert membership == moved.json()["destination_membership"]
        assert membership != old_membership
        assert len(latest["tracks"]) == 2
        before = cover_state()
        assert any(path.name == "cover.jpg" for path in before[1])
        replacement = {"file": ("new.jpg", _sample_cover((0, 0, 255)), "image/jpeg")}
        stale_upload = client.post(
            cover_path,
            headers=HEADERS,
            files=replacement,
            data={"save_sidecar": "true", "expected_membership": old_membership},
        )
        assert stale_upload.status_code == 409
        assert stale_upload.json()["detail"] == "album_membership_changed"
        assert cover_state() == before
        stale_delete = client.delete(
            cover_path, headers=HEADERS, params={"expected_membership": old_membership}
        )
        assert stale_delete.status_code == 409
        assert stale_delete.json()["detail"] == "album_membership_changed"
        assert cover_state() == before
        upload = client.post(
            cover_path,
            headers=HEADERS,
            files=replacement,
            data={"save_sidecar": "true", "expected_membership": membership},
        )
        assert upload.status_code == 200, upload.text
        assert upload.json()["tracks_updated"] == 2
        assert all(row[3] == upload.json()["image_sha256"] for row in cover_state()[0])
        delete = client.delete(
            cover_path, headers=HEADERS, params={"expected_membership": membership}
        )
        assert delete.status_code == 200, delete.text
        assert all(row[3] is None for row in cover_state()[0])


def test_album_update_with_null_and_empty_fields(settings, authenticated_client):
    music(settings, "CD01/01.落泪的戏子.flac", ["郑智化"], ["郑智化"], album="落泪的戏子", number=1)
    scan_library(settings)

    with authenticated_client(settings) as client:
        albums_res = client.get("/api/v1/albums")
        album_id = albums_res.json()["items"][0]["id"]

        # 测试即使传了 null 的 genres 和 description，或者空值，也能正常保存无 422
        res = client.put(
            "/api/v1/manage/metadata/albums",
            headers=HEADERS,
            json={
                "album_id": album_id,
                "overrides": {
                    "album": "落泪的戏子 (修复版)",
                    "album_artists": ["郑智化"],
                    "release_date": "1993",
                    "original_date": None,
                    "genres": None,
                    "description": None,
                    "label": None,
                    "catalog_number": None,
                },
            },
        )
        assert res.status_code == 200
        assert res.json()["album_id"] != album_id

        # 验证返回的新 album_id 可以直接用于上传封面，且不会报错 404 album_not_found
        new_album_id = res.json()["album_id"]
        cover_bytes = _sample_cover()
        upload_res = client.post(
            f"/api/v1/manage/albums/{new_album_id}/cover",
            headers=HEADERS,
            files={"file": ("new_cover.jpg", cover_bytes, "image/jpeg")},
            data={"save_sidecar": "true"},
        )
        assert upload_res.status_code == 200
        assert upload_res.json()["album_id"] == new_album_id
        assert upload_res.json()["tracks_updated"] == 1
        assert res.json()["updated"] == 1


def test_album_detail_includes_unavailable_members_only_on_request(settings, authenticated_client):
    for n in (1, 2):
        music(settings, f"{n}.flac", ["Singer"], ["Band"], number=n)
    scan_library(settings)
    with authenticated_client(settings) as client:
        album_id = client.get("/api/v1/albums").json()["items"][0]["id"]
        assert client.put(
            "/api/v1/manage/metadata/albums",
            headers=HEADERS,
            json={
                "album_id": album_id,
                "album_description": "Album note",
                "overrides": {"label": "Studio", "genres": ["Rock"]},
            },
        ).is_success
        url = f"/api/v1/albums/{album_id}"
        expected = client.get(url).json()
        assert expected["track_count"] == 2 and expected["genres"] == ["Rock"]
        assert expected["description"] == "Album note" and expected["label"] == "Studio"
        with Database(settings.data_dir).connect(write=True) as db:
            db.execute("UPDATE tracks SET status='missing' WHERE album_id=?", (album_id,))
        assert client.get(url).status_code == 404
        assert client.get(url, params={"include_unavailable": True}).json() == expected
