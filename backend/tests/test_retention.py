"""Retention across the real schema, using synthetic files and users only."""

import json
import os
import time
from datetime import UTC, datetime, timedelta

import pytest
from test_personal_library import HEADERS, music
from test_users import login, new_user

from wildstring import retention
from wildstring.database import Database
from wildstring.library.scanner import scan_library
from wildstring.retention import cleanup_history

ENDPOINT = "/api/v1/manage/history/cleanup"


def ago(days):
    return (datetime.now(UTC) - timedelta(days=days)).isoformat()


@pytest.fixture
def library(settings):
    music(settings, "sample.flac", ["artist"], ["artist"])
    scan_library(settings)
    database = Database(settings.data_dir)
    with database.connect() as db:
        track, library_id = db.execute("SELECT id,library_id FROM tracks").fetchone()
    return database, library_id, track


def draft(db, identity, status, days, *, kind="metadata", payload=None, revert=None):
    stamp = ago(days)
    db.execute(
        """INSERT INTO agent_drafts(id,user_id,kind,title,payload,evidence,before_values,status,
             created_at,updated_at,trace_id,creation_key,revert_values)
           VALUES (?,'admin',?,'title',?,'[]','{}',?,?,?,'trace',?,?)""",
        (
            identity,
            kind,
            json.dumps(payload or {}),
            status,
            stamp,
            stamp,
            "create-" + identity,
            json.dumps(revert) if revert else None,
        ),
    )


def cleanup(database, **expected):
    with database.connect() as db:
        before = list(db.iterdump())
    preview = cleanup_history(database, preview=True)
    with database.connect() as db:
        assert list(db.iterdump()) == before
    assert {k: v for k, v in preview["counts"].items() if v} == expected
    assert cleanup_history(database, preview=False) == preview | {"preview": False}
    with database.connect() as db:
        assert not db.execute("PRAGMA foreign_key_check").fetchall()
    assert not any(cleanup_history(database, preview=False)["counts"].values())
    return preview


def test_cleanup_requires_explicit_mode_and_owner_even_without_libraries(
    settings, authenticated_client
):
    with authenticated_client(settings) as client:
        assert client.post(ENDPOINT, json={"preview": False}).status_code == 403
        for body in ({}, {"preview": "false"}, {"preview": 0}, {"preview": True, "days": 1}):
            assert client.post(ENDPOINT, headers=HEADERS, json=body).status_code == 422
        with retention._LOCK:
            busy = client.post(ENDPOINT, headers=HEADERS, json={"preview": False})
            assert busy.status_code == 409 and busy.json()["detail"] == "history_cleanup_busy"
        with client.app.state.agent_platform.database.connect(write=True) as db:
            draft(db, "expired", "rejected", 31)
        for preview in (True, False):
            response = client.post(ENDPOINT, headers=HEADERS, json={"preview": preview})
            assert response.status_code == 200
            assert response.json()["counts"]["drafts"] == 1
            assert response.json()["preview"] is preview
            assert response.json()["artwork_bytes"] == 0
        new_user(client, profile="librarian")
        client.post("/api/v1/auth/logout", headers=HEADERS)
        assert client.post(ENDPOINT, headers=HEADERS, json={"preview": True}).status_code == 401
        assert login(client).status_code == 200
        for preview in (True, False):
            assert (
                client.post(ENDPOINT, headers=HEADERS, json={"preview": preview}).status_code == 403
            )


def test_draft_expiry_audit_coupling_and_mcp_window(library):
    database, _, _ = library
    with database.connect(write=True) as db:
        for status, days in (
            ("rejected", 31),
            ("reverted", 31),
            ("applied", 91),
            ("pending", 200),
            ("approved", 200),
            ("preview", 200),
            ("rejected", 29),
            ("reverted", 29),
            ("applied", 89),
        ):
            draft(db, status + str(days), status, days)
        draft(db, "protected", "applied", 98, revert={"applied_at": ago(6)})
        draft(db, "child", "applied", 91, kind="cover")
        draft(
            db, "parent", "applied", 2, kind="metadata_batch", payload={"cover_draft_id": "child"}
        )
        db.executemany(
            "INSERT INTO agent_audit VALUES (?,'admin',?,'apply','song','trace',?)",
            [
                ("attached", "applied91", ago(1)),
                ("old", "other", ago(181)),
                ("recent", "other", ago(179)),
            ],
        )
    cleanup(database, drafts=3, audits=2)
    with database.connect() as db:
        assert {r[0] for r in db.execute("SELECT id FROM agent_drafts")} == {
            "approved200",
            "pending200",
            "preview200",
            "protected",
            "child",
            "parent",
            "rejected29",
            "reverted29",
            "applied89",
        }
        assert db.execute("SELECT id FROM agent_audit").fetchone()[0] == "recent"
        assert (
            db.execute(
                "SELECT id FROM agent_drafts WHERE creation_key='create-applied89'"
            ).fetchone()[0]
            == "applied89"
        )


def test_lyric_scan_limits_apply_to_whole_batches_per_library(library):
    database, library_id, track = library
    with database.connect(write=True) as db:
        db.execute("INSERT INTO libraries(id,root) VALUES ('second','/second')")
        now = time.time()
        db.executemany(
            """INSERT INTO lyric_scan_batches(id,library_id,options,status,total,created_at,updated_at)
               VALUES (?,?,'{}',?,1,1,?)""",
            [(str(i), library_id, "completed", now - i) for i in range(11)]
            + [
                ("elsewhere", "second", "completed", now - 100),
                ("expired", "second", "cancelled", 1),
                ("active", library_id, "running", 1),
                ("paused", library_id, "paused", 1),
                ("review", library_id, "completed", 1),
            ],
        )
        db.execute(
            """INSERT INTO lyric_scan_items(id,batch_id,track_id,title,status,updated_at)
               SELECT id,id,?,'title','ready',1 FROM lyric_scan_batches""",
            (track,),
        )
        draft(
            db, "review-draft", "approved", 60, kind="lyrics_batch", payload={"scan_id": "review"}
        )
    cleanup(database, lyric_scans=2)
    with database.connect() as db:
        expected = {str(i) for i in range(10)} | {"active", "paused", "elsewhere", "review"}
        assert {r[0] for r in db.execute("SELECT id FROM lyric_scan_batches")} == expected
        assert {r[0] for r in db.execute("SELECT batch_id FROM lyric_scan_items")} == expected
        assert {
            r[0]
            for r in db.execute("SELECT id FROM library_job_owners WHERE kind='lyric_scan_batches'")
        } == expected


def test_provider_cascade_skips_actionable_and_draft_referenced_candidates(library):
    database, library_id, track = library
    with database.connect(write=True) as db:
        db.executemany(
            """INSERT INTO provider_jobs(id,track_id,metadata_version,status,created_at,updated_at)
               VALUES (?,?,1,?,1,?)""",
            [
                (name, track, "completed", 1)
                for name in ("expired", "stale", "cover", "batch", "pending", "refresh")
            ]
            + [("new", track, "failed", time.time()), ("active", track, "running", 1)],
        )
        db.execute(
            """INSERT INTO metadata_suggestions(id,job_id,track_id,metadata_version,provider,source_url,fields,status,created_at)
               SELECT id,id,track_id,CASE WHEN id='stale' THEN 0 ELSE 1 END,'fixture','','{"album":"x"}',
                 CASE WHEN id IN ('stale','pending') THEN 'pending' ELSE 'ignored' END,1 FROM provider_jobs"""
        )
        db.execute("INSERT INTO provider_task_reviews(job_id) SELECT id FROM provider_jobs")
        db.execute("INSERT INTO provider_refresh_batches VALUES ('batch', ?, 1, 2)", (library_id,))
        db.execute(
            """INSERT INTO provider_refresh_members VALUES
                      ('batch','refresh','previous','previous',0),('batch','active',?,'active',1)""",
            (track,),
        )
        draft(db, "cover-draft", "pending", 45, kind="cover", payload={"suggestion_id": "cover"})
        draft(
            db,
            "batch-draft",
            "approved",
            45,
            kind="metadata_batch",
            payload={"items": [{"source_suggestion_id": "batch"}]},
        )
    cleanup(database, provider_jobs=2)
    with database.connect() as db:
        expected = {"pending", "active", "new", "batch", "cover", "refresh"}
        assert {r[0] for r in db.execute("SELECT id FROM provider_jobs")} == expected
        assert {r[0] for r in db.execute("SELECT job_id FROM metadata_suggestions")} == expected
        assert {r[0] for r in db.execute("SELECT job_id FROM provider_task_reviews")} == expected
        assert {
            r[0] for r in db.execute("SELECT id FROM library_job_owners WHERE kind='provider_jobs'")
        } == expected


def test_run_cleanup_preserves_active_work_track_fk_and_personal_state(library):
    database, library_id, track = library
    old = ago(91)
    with database.connect(write=True) as db:
        db.execute("UPDATE scan_runs SET finished_at=?", (old,))
        db.execute(
            "INSERT INTO user_track_state(user_id,track_id,loved) VALUES ('admin',?,1)", (track,)
        )
        db.execute(
            "INSERT INTO scan_runs VALUES ('unused',?,'failed',?,?,'{}')", (library_id, old, old)
        )
        db.execute(
            "INSERT INTO scan_errors(run_id,path,code) VALUES ('unused','skip','unreadable')"
        )
        db.executemany(
            "INSERT INTO import_runs VALUES (?,'completed',?,?,'{}','[]')",
            [(name, old, old) for name in ("linked", "active-link", "standalone")],
        )
        db.executemany(
            """INSERT INTO admin_jobs(id,library_id,kind,full,status,created_at,finished_at,import_id)
               VALUES (?,?,'import',0,?,?,?,?)""",
            [
                ("old", library_id, "completed", old, old, "linked"),
                ("busy", library_id, "queued", old, None, "active-link"),
            ],
        )
        db.execute("""INSERT INTO book_libraries(id,name,managed_root,created_at,updated_at)
                      VALUES ('books','test','books',1,1)""")
        db.executemany(
            "INSERT INTO book_scan_jobs(id,library_id,status,finished_at) VALUES (?,'books',?,1)",
            [("closed", "completed"), ("working", "running")],
        )
        db.executemany(
            """INSERT INTO agent_tasks(id,user_id,library_id,status,auth_version,parameters,created_at,updated_at,trace_id)
               VALUES (?,'admin',?,?,1,'{}',?,?,'t')""",
            [(str(i), library_id, "succeeded", ago(i), ago(i)) for i in range(21)]
            + [
                (status, library_id, status, old, old)
                for status in ("paused_budget", "cancel_requested", "queued", "failed")
            ],
        )
    cleanup(database, runs=8)
    with database.connect() as db:
        assert (
            db.execute("SELECT loved FROM user_track_state WHERE track_id=?", (track,)).fetchone()[
                0
            ]
            == 1
        )
        assert db.execute("SELECT count(*) FROM scan_runs").fetchone()[0] == 1
        assert not db.execute("SELECT 1 FROM scan_errors").fetchone()
        assert [r[0] for r in db.execute("SELECT id FROM import_runs")] == ["active-link"]
        assert [r[0] for r in db.execute("SELECT id FROM admin_jobs")] == ["busy"]
        assert [r[0] for r in db.execute("SELECT id FROM book_scan_jobs")] == ["working"]
        assert {r[0] for r in db.execute("SELECT id FROM agent_tasks")} == {
            *(str(i) for i in range(20)),
            "paused_budget",
            "cancel_requested",
            "queued",
        }


def test_book_rule_preview_keeps_its_latest_completed_scan(library):
    from wildstring.books.service import preview_rules

    database, _, _ = library
    with database.connect(write=True) as db:
        db.execute("""INSERT INTO book_libraries(id,name,managed_root,created_at,updated_at)
                      VALUES ('books','test','books',1,1)""")
        db.executemany(
            "INSERT INTO book_scan_jobs(id,library_id,status,finished_at) VALUES (?,'books',?,?)",
            [("older", "completed", 1), ("current", "completed", 2), ("error", "failed", 3)],
        )
        books = db.execute("SELECT * FROM book_libraries").fetchone()
        preview = preview_rules(db, books, {}, False)
        draft(db, "rules", "approved", 1, kind="book_rule", payload=preview)
        db.execute("UPDATE agent_drafts SET library_id='books' WHERE id='rules'")
    cleanup(database, runs=2)
    with database.connect() as db:
        assert preview_rules(db, books, {}, False)["preview_digest"] == preview["preview_digest"]


def test_read_and_unread_retention_preserves_active_deliveries(library):
    database, _, _ = library
    with database.connect(write=True) as db:
        db.execute("""INSERT INTO agent_telegram_targets(id,user_id,name,chat_id,secret_ref,proxy_mode,created_at)
                      VALUES ('target','admin','name','1','ref','direct','2000-01-01')""")
        for name, created, read, delivery in [
            ("read", ago(50), ago(31), "sent"),
            ("unread", ago(50), None, "sent"),
            ("recent-read", ago(100), ago(1), None),
            ("retry", ago(91), None, "retry_wait"),
            ("old", ago(91), None, None),
            ("orphan", ago(91), None, None),
        ]:
            db.execute(
                """INSERT INTO agent_events(id,user_id,kind,dedupe_key,title,summary,severity,trace_id,counts,created_at)
                   VALUES (?,'admin','task.completed',?,'title','summary','info','trace','{}',?)""",
                (name, name, created),
            )
            if name != "orphan":
                db.execute(
                    "INSERT INTO agent_notifications(id,event_id,user_id,read_at,created_at) VALUES (?,?,'admin',?,?)",
                    (name, name, read, created),
                )
            if delivery:
                db.execute(
                    """INSERT INTO agent_deliveries(id,event_id,target_id,target_version,status,next_attempt_at,trace_id)
                       VALUES (?,?,'target',1,?,?,'trace')""",
                    (name, name, delivery, created),
                )
    cleanup(database, notifications=7)
    with database.connect() as db:
        assert {r[0] for r in db.execute("SELECT id FROM agent_notifications")} == {
            "unread",
            "recent-read",
        }
        assert {r[0] for r in db.execute("SELECT id FROM agent_deliveries")} == {"retry", "unread"}
        assert {r[0] for r in db.execute("SELECT id FROM agent_events")} == {
            "retry",
            "unread",
            "recent-read",
        }


def test_version_limits_and_only_unreferenced_aged_blobs(library):
    database, library_id, track = library
    folder = database.path.parent / "artwork"
    folder.mkdir(exist_ok=True)
    for key in "abcdef0123":
        path = folder / (key * 64)
        path.write_bytes(b"art")
        if key != "f":
            os.utime(path, times=(1, 1))
    (folder / "other").write_bytes(b"unknown")
    (folder / ("9" * 64)).symlink_to(folder / "other")
    with database.connect(write=True) as db:
        db.execute("INSERT INTO artwork_choices(track_id,filename) VALUES (?,?)", (track, "a" * 64))
        draft(db, "pending", "pending", 100, kind="cover", payload={"image_sha256": "b" * 64})
        for key, age in [("c", 5), ("d", 100)]:
            draft(
                db, key, "applied", age, kind="cover", revert={"targets": [{"filename": key * 64}]}
            )
        db.executemany(
            """INSERT INTO edit_history(id,library_id,object_kind,object_id,user_id,source,before_snapshot,after_snapshot,created_at)
               VALUES (?,?,?,?,'admin','manual',?,'{}',?)""",
            [(str(i), library_id, "track_metadata", track, "{}", ago(i)) for i in range(21)]
            + [("lyrics", library_id, "track_lyrics", track, "{}", ago(100))]
            + [
                (
                    "cover-" + key,
                    library_id,
                    "cover",
                    track,
                    json.dumps({"tracks": [{"filename": key * 64}]}),
                    ago(days),
                )
                for key, days in [("e", 179), ("0", 181)]
            ],
        )
    preview = cleanup_history(database, preview=True)
    assert preview["artwork_bytes"] == 15
    assert (folder / ("d" * 64)).exists() and (folder / ("0" * 64)).exists()
    cleanup(database, drafts=1, edit_history=2, artwork=5)
    assert {path.name for path in folder.iterdir()} == {*(key * 64 for key in "abcef9"), "other"}
    with database.connect() as db:
        assert {r[0] for r in db.execute("SELECT id FROM edit_history")} == {
            *(str(i) for i in range(20)),
            "lyrics",
            "cover-e",
        }


def test_expired_parent_hides_notice_and_invalidates_cached_inbox(settings, authenticated_client):
    with authenticated_client(settings) as client:
        service = client.app.state.agent_platform
        with service.database.connect(write=True) as db:
            draft(db, "expired", "reverted", 31, kind="playlist")
            service.emit(
                db, "admin", "draft.reverted", "draft", "Test", "Expired", draft_id="expired"
            )
            service.emit(db, "admin", "task.completed", "independent", "Other", "Retained")
        before = service.notifications(service.current_actor("admin"))
        assert before["total"] == 2
        cleanup(service.database, drafts=1)
        after = service.notifications(service.current_actor("admin"))
        assert [row["title"] for row in after["items"]] == ["Other"]
        assert (
            client.get(
                "/api/v1/agent/notifications", params={"cursor": before["next_cursor"]}
            ).status_code
            == 410
        )


def test_sql_failure_rolls_back_and_unlocks_for_preview(settings, authenticated_client):
    with authenticated_client(settings) as client:
        database = client.app.state.agent_platform.database
        with database.connect(write=True) as db:
            draft(db, "expired", "rejected", 31)
            db.execute(
                "INSERT INTO agent_audit VALUES ('audit','admin','expired','apply','song','trace','2000-01-01')"
            )
            db.execute("""CREATE TRIGGER abort_delete BEFORE DELETE ON agent_audit
                          BEGIN SELECT RAISE(ABORT,'synthetic failure'); END""")
        response = client.post(ENDPOINT, headers=HEADERS, json={"preview": False})
        assert (
            response.status_code == 503
            and response.json()["detail"] == "history_cleanup_unavailable"
        )
        preview = client.post(ENDPOINT, headers=HEADERS, json={"preview": True}).json()
        assert preview["counts"]["drafts"] == preview["counts"]["audits"] == 1


def test_hourly_cleanup_uses_worker_without_a_model(library, settings, monkeypatch):
    from types import SimpleNamespace
    from unittest.mock import Mock

    from wildstring import agent_automation
    from wildstring.agent_platform import AgentPlatform
    from wildstring.auth import Auth
    from wildstring.library.repository import LibraryRepository

    database, _, _ = library
    with database.connect(write=True) as db:
        draft(db, "expired", "rejected", 31)
    service = AgentPlatform(
        LibraryRepository(database, settings.library_dir), Auth(database, settings)
    )
    clock = Mock(side_effect=[0, 3600])
    monkeypatch.setattr(agent_automation, "time", SimpleNamespace(monotonic=clock))
    monkeypatch.setattr(service.stop_event, "is_set", Mock(side_effect=[False, True]))
    service.wake.set()
    service.work()
    with database.connect() as db:
        assert not db.execute("SELECT 1 FROM agent_drafts").fetchone()
