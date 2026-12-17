"""Delegate MCP operations to the same permission-checked domain services as UI."""

import json
import time
from collections import Counter
from datetime import UTC, datetime, timedelta

from fastapi import HTTPException

from wildstring.agent_common import validate
from wildstring.agent_diagnostics import legacy_task
from wildstring.agent_music_models import ADMIN_TOOLS, DEFINITIONS
from wildstring.library.edits import MetadataEditor
from wildstring.library.lyric_edits import LyricsEditor
from wildstring.library.metadata import normalize
from wildstring.library.online_lyrics import display_lyrics
from wildstring.library.tag_fields import DETAIL_DEFAULTS
from wildstring.lyric_quality import preview, quality
from wildstring.management import JobRequest

_ARRAY_METADATA_FIELDS = frozenset(
    {"genres", "tags", "composers", "lyricists", "arrangers", "vocalists"}
)


def _list_metadata_values(service, actor, body) -> dict:
    requested = list(dict.fromkeys(body.fields))
    repository = service.repository_for(actor)
    library_id = repository.library_id()
    if library_id is None:
        return {
            "library_id": None,
            "tracks_total": 0,
            "fields": {
                field: {
                    "items": [],
                    "total_distinct": 0,
                    "tracks_with_value": 0,
                    "truncated": False,
                }
                for field in requested
            },
        }
    with repository.database.connect() as db:
        rows = db.execute(
            "SELECT extra FROM tracks WHERE library_id = ? AND status = 'available'",
            (library_id,),
        ).fetchall()
    counts: dict[str, Counter[str]] = {field: Counter() for field in requested}
    tracks_with_value: Counter[str] = Counter()
    array_fields = [field for field in requested if field in _ARRAY_METADATA_FIELDS]
    want_label = "label" in requested
    want_year = "release_year" in requested
    for row in rows:
        try:
            extra = json.loads(row["extra"] or "{}")
        except ValueError:
            continue
        if not isinstance(extra, dict):
            continue
        for field in array_fields:
            raw_values = extra.get(field)
            if not isinstance(raw_values, list):
                continue
            unique_values = list(
                dict.fromkeys(
                    item.strip() for item in raw_values if isinstance(item, str) and item.strip()
                )
            )
            if unique_values:
                tracks_with_value[field] += 1
                counts[field].update(unique_values)
        if want_label:
            raw_label = extra.get("label")
            if isinstance(raw_label, str) and raw_label.strip():
                tracks_with_value["label"] += 1
                counts["label"][raw_label.strip()] += 1
        if want_year:
            raw_date = extra.get("release_date")
            if (
                isinstance(raw_date, str)
                and len(raw_date) >= 4
                and raw_date[:4].isascii()
                and raw_date[:4].isdigit()
            ):
                tracks_with_value["release_year"] += 1
                counts["release_year"][raw_date[:4]] += 1
    norm_q = normalize(body.q)
    fields_out = {}
    for field in requested:
        ranked = sorted(
            (
                (val, cnt)
                for val, cnt in counts[field].items()
                if not norm_q or norm_q in normalize(val)
            ),
            key=lambda item: (-item[1], item[0]),
        )
        fields_out[field] = {
            "items": [{"value": val, "count": cnt} for val, cnt in ranked[: body.limit]],
            "total_distinct": len(ranked),
            "tracks_with_value": tracks_with_value[field],
            "truncated": len(ranked) > body.limit,
        }
    return {
        "library_id": library_id,
        "tracks_total": len(rows),
        "fields": fields_out,
    }


def execute(service, actor, name, arguments):
    _, scope, _, model = DEFINITIONS[name]
    actor.require(scope, admin=name in ADMIN_TOOLS)
    body = validate(model, arguments)
    if name == "get_inspection_rules":
        from wildstring.library.inspection import catalog

        return catalog()
    if name == "list_metadata_values":
        return _list_metadata_values(service, actor, body)
    if name == "inspect_library":
        values = body.model_dump()
        identities = values.pop("track_ids")
        return service.inspect(actor, identities, **values)
    if name == "get_album_tracks":
        repository = service.repository_for(actor)
        album = repository.album(body.album_id)
        if album is None:
            raise HTTPException(404, "album_not_found")
        result = repository.tracks(album_id=body.album_id, limit=body.limit, offset=body.offset)
        with service.database.connect() as db:
            from wildstring.album_release_locks import read

            release_lock = read(db, service.library_id, body.album_id)
            records = {
                row["track_id"]: row
                for row in db.execute(
                    """SELECT m.track_id,m.version,m.observed,m.overrides FROM track_metadata m
                JOIN tracks t ON t.id=m.track_id WHERE t.library_id=? AND t.album_id=?
                AND t.id IN (SELECT value FROM json_each(?))""",
                    (
                        service.library_id,
                        body.album_id,
                        json.dumps([track["id"] for track in result["items"]]),
                    ),
                )
            }
        items = []
        for track in result["items"]:
            record = records.get(track["id"])
            if record is None:
                raise HTTPException(404, "track_not_found")
            overrides = json.loads(record["overrides"])
            items.append(
                service.projection(track)
                | {
                    "metadata_version": record["version"],
                    "metadata": {
                        "effective": DETAIL_DEFAULTS | json.loads(record["observed"]) | overrides,
                        "overrides": overrides,
                    },
                }
            )
        result["items"] = items
        return result | {"album": album, "release_lock": release_lock}
    if name in {"get_album_release_lock", "set_album_release_lock", "clear_album_release_lock"}:
        from wildstring.album_release_locks import ReleaseLockInput, clear, read, save

        library_id = service.library_id
        if name == "get_album_release_lock":
            if library_id is None:
                return {"album_id": body.album_id, "locked": False}
            with service.database.connect() as db:
                return read(db, library_id, body.album_id) or {
                    "album_id": body.album_id,
                    "locked": False,
                }
        if library_id is None:
            raise HTTPException(409, "music_library_required")
        with service.database.connect(write=True) as db:
            db.execute("BEGIN IMMEDIATE")
            if name == "set_album_release_lock":
                result = save(
                    db,
                    library_id,
                    body.album_id,
                    ReleaseLockInput(
                        provider=body.provider,
                        release_id=body.release_id,
                        source_url=body.source_url,
                        snapshot=body.snapshot,
                        version=body.version,
                    ),
                )
                return result | {"locked": True}
            return clear(db, library_id, body.album_id, body.version)
    if name in {"get_cover_candidates", "get_cover_preview"}:
        return cover_tool(service, name, body)
    if name == "list_drafts":
        return service.drafts(
            actor,
            limit=body.limit,
            offset=body.offset,
            status=body.status,
            summary=body.summary,
        )
    if name == "reject_draft":
        rejected = service.approve_draft(actor, body.draft_id, body.version, reject=True)
        return service.draft_tool_summary(rejected) if body.summary else rejected
    if name == "revert_draft":
        reverted = service.revert_draft(actor, body.draft_id, body.version, via_mcp=True)
        return service.draft_tool_summary(reverted) if body.summary else reverted
    if name == "list_tasks":
        return service.tasks(actor, limit=body.limit, offset=body.offset, summary=body.summary)
    if name == "get_task":
        return service.task(
            actor,
            body.task_id,
            result_offset=body.result_offset,
            result_limit=body.limit,
            group_by_issue=body.group_by_issue,
            issue=body.issue,
            only_issues=body.only_issues,
        )
    if name == "get_library_summary":
        return service.library_summary(actor)
    if name == "list_music_libraries":
        from wildstring.library.scope import allowed_ids

        with service.database.connect() as db:
            visible = allowed_ids(db, actor.user_id)
            if not visible:
                return {"items": [], "total": 0}
            rows = db.execute(
                "SELECT id, name, enabled, storage_backend FROM libraries ORDER BY rowid"
            ).fetchall()
            counts = {
                row["library_id"]: (row["track_count"], row["album_count"])
                for row in db.execute(
                    "SELECT library_id, count(*) AS track_count, "
                    "count(DISTINCT album_id) AS album_count "
                    "FROM tracks WHERE status='available' GROUP BY library_id"
                ).fetchall()
            }
        items = [
            {
                "id": row["id"],
                "name": row["name"],
                "enabled": bool(row["enabled"]),
                "storage_backend": row["storage_backend"] or "local",
                "track_count": counts.get(row["id"], (0, 0))[0],
                "album_count": counts.get(row["id"], (0, 0))[1],
            }
            for row in rows
            if row["id"] in visible
        ]
        return {"items": items, "total": len(items)}
    if name == "get_playlist":
        from wildstring.library.playlists import PlaylistStore

        store = PlaylistStore(service.repository_for(actor))
        store.ensure_default()
        playlist = store.get(body.playlist_id)
        tracks = store.tracks(body.playlist_id, q=body.q, limit=body.limit, offset=body.offset)
        tracks["items"] = [service.projection(track) for track in tracks["items"]]
        return {"playlist": playlist, **tracks}
    if name == "resume_task":
        actor.require("library:read")
        task = service.task(actor, body.task_id)
        if task["parameters"].get("use_ai") and task["parameters"].get("connection_id"):
            service.connection_for(actor, task["parameters"]["connection_id"], background=True)
        return service.resume_task(actor, body.task_id)
    if name in {
        "get_import_settings",
        "set_import_settings",
        "discover_imports",
        "list_intake_items",
        "get_intake_item",
        "submit_library_task",
        "list_library_tasks",
        "get_library_task",
    }:
        return intake_tool(service, name, body)
    providers = service.providers
    sources = providers.sources
    if name == "get_lyrics_for_review":
        from wildstring.agent_lyrics_review import read

        return read(service.repository_for(actor), body)
    if name == "get_lyrics_quality":
        actor.require("library:read")
        record = LyricsEditor(service.repository_for(actor)).read(body.track_id)
        effective = display_lyrics(record["effective"])
        lines = effective["lines"]
        omitted = max(0, len(lines) - 10)
        excerpt = lines[:5] + lines[-5:] if omitted else lines
        return {
            "track_id": body.track_id,
            "version": record["version"],
            "file_version": record["file_version"],
            "quality": quality(record["effective"]),
            "source": effective.get("source"),
            "lines": preview({"lines": excerpt}),
            "omitted_middle_lines": omitted,
            "truncated": omitted > 0,
        }
    if name == "get_lyric_candidates":
        result = sources.results(body.track_id)
        return {
            "items": [
                {key: value for key, value in candidate.items() if key != "normalized"}
                | {
                    "quality": candidate["quality"],
                    "preview": preview(candidate["normalized"], 5),
                }
                for candidate in result["items"]
            ],
            "jobs": result["jobs"],
        }
    if name == "request_lyrics_lookup":
        return sources.enqueue_lyrics(body.track_id)
    scans = sources.scans
    if name == "get_lyric_scan_settings":
        return scans.settings()
    if name == "set_lyric_scan_settings":
        return scans.settings(body)
    if name == "submit_lyric_scan":
        return scans.create(body)
    if name == "list_lyric_scans":
        library_id = service.library_id
        if library_id is None:
            return {"items": [], "total": 0, **body.model_dump()}
        with service.database.connect() as db:
            rows = db.execute(
                "SELECT id FROM lyric_scan_batches WHERE library_id=? ORDER BY created_at DESC,id LIMIT ? OFFSET ?",
                (library_id, body.limit, body.offset),
            ).fetchall()
            total = db.execute(
                "SELECT count(*) FROM lyric_scan_batches WHERE library_id=?", (library_id,)
            ).fetchone()[0]
        return {
            "items": [scans.read(row[0], limit=0) for row in rows],
            "total": total,
            **body.model_dump(),
        }
    if name == "get_lyric_scan":
        return scans.read(body.task_id, offset=body.offset, limit=body.limit)
    if name == "control_lyric_scan":
        return scans.control(body.task_id, body.action)
    loudness = providers.loudness
    if name == "get_loudness":
        return loudness.detail(actor.user_id, body.track_id)
    if name == "request_loudness_analysis":
        for identity in body.track_ids:
            if service.repository_for(actor).track(identity) is None:
                raise HTTPException(404, "track_not_found")
        return {
            "items": [
                {"track_id": identity, **loudness.enqueue(identity)}
                for identity in dict.fromkeys(body.track_ids)
            ]
        }
    if name == "get_gain_settings":
        return loudness.settings(actor.user_id)
    if name == "set_gain_settings":
        return loudness.save_settings(actor.user_id, body)
    if name == "adjust_gain":
        return loudness.adjust(actor.user_id, body.track_id, body.adjustment)
    return web_tool(service, actor, name, body)


def intake_tool(service, name, body):
    management = service.management
    intake = management.intake
    if name == "get_import_settings":
        return intake.preferences()
    if name == "set_import_settings":
        result = intake.configure(body)
        management.next_discovery = 0
        return result
    if name == "discover_imports":
        from itertools import islice

        observed = []
        for path in islice(intake.paths(), body.offset, body.offset + body.limit):
            try:
                observed.append(intake.public(intake.observe(path, True)))
            except OSError:
                observed.append(
                    {
                        "source_path": path.as_posix(),
                        "state": "waiting",
                        "issues": ["source_missing"],
                        "can_approve": False,
                    }
                )
        return {"items": observed, **body.model_dump(), "has_more": len(observed) == body.limit}
    if name == "list_intake_items":
        return intake.items(**body.model_dump())
    if name == "get_intake_item":
        return intake.public(intake.item(body.item_id))
    if name == "submit_library_task":
        job = management.submit(JobRequest(**body.model_dump()), automatic=True)
        return legacy_task(service, job["id"])[0]
    if name == "get_library_task":
        management.job(body.task_id)  # Enforce the same library boundary first.
        return legacy_task(service, body.task_id)[0]
    result = management.jobs(**body.model_dump())
    result["items"] = [legacy_task(service, item["id"])[0] for item in result["items"]]
    return result


def web_tool(service, actor, name, body):
    actor.require("library:read")
    settings = service.search_settings(actor)
    if name == "get_search_settings":
        return settings
    if not settings["enabled"]:
        raise HTTPException(409, "search_disabled")
    settings["deadline"] = time.monotonic() + 65
    if name == "search_web":
        with service.database.connect(write=True) as db:
            db.execute(
                "DELETE FROM agent_web_sources WHERE user_id=? AND run_id IS NULL AND retrieved_at<?",
                (actor.user_id, (datetime.now(UTC) - timedelta(days=1)).isoformat()),
            )
        result = service.research_tool(actor, settings, name, body.model_dump(), {}, None)
        return result | {"untrusted_content": True}
    with service.database.connect() as db:
        row = db.execute(
            "SELECT * FROM agent_web_sources WHERE id=? AND user_id=? AND retrieved_at>?",
            (body.source_id, actor.user_id, (datetime.now(UTC) - timedelta(days=1)).isoformat()),
        ).fetchone()
    if not row:
        raise HTTPException(404, "web_source_not_found")
    source = {
        key: row[key] for key in ("id", "title", "url", "summary", "published_at", "retrieved_at")
    }
    return service.research_tool(
        actor, settings, name, body.model_dump(), {source["id"]: source}, None
    ) | {"untrusted_content": True}


def cover_tool(service, name, body):
    from wildstring.agent_sources import evidence_url
    from wildstring.library.artwork import CoverSelections

    selections = CoverSelections(service.providers)
    if name == "get_cover_preview":
        import base64

        with service.database.connect() as db:
            row = selections.candidate(db, body.suggestion_id)
        _, thumbnail = service.providers.cover_data(row["cover_url"])
        return {
            "suggestion_id": row["id"],
            "metadata_version": row["current_version"],
            "image": {"mime_type": "image/jpeg", "data": base64.b64encode(thumbnail).decode()},
        }
    MetadataEditor(service.repository).read(body.track_id)
    with service.database.connect() as db:
        rows = db.execute(
            "SELECT s.*,m.version AS current_version FROM metadata_suggestions s "
            "JOIN track_metadata m ON m.track_id=s.track_id WHERE s.track_id=? AND s.cover_url IS NOT NULL "
            "AND s.status!='ignored' ORDER BY s.created_at DESC LIMIT 30",
            (body.track_id,),
        ).fetchall()
    return {
        "items": [
            {
                "id": row["id"],
                "track_id": row["track_id"],
                "provider": row["provider"],
                "source_url": evidence_url(row["source_url"]),
                "metadata_version": row["metadata_version"],
                "current_metadata_version": row["current_version"],
                "stale": row["metadata_version"] != row["current_version"],
                "fields": json.loads(row["fields"]),
                "match": json.loads(row["match"]),
            }
            for row in rows
        ],
        "total": len(rows),
    }
