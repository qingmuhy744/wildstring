"""Transactional snapshots and atomic revert engine for applied agent drafts."""

from __future__ import annotations

import hashlib
import json
import re
import time
from contextlib import suppress
from datetime import UTC, datetime, timedelta
from pathlib import Path
from uuid import uuid4

from fastapi import HTTPException

from wildstring.agent_common import encoded, validate
from wildstring.agent_curation_models import MetadataBatch
from wildstring.agent_models import PlaylistPayload
from wildstring.agent_music_models import LyricsBatchPayload, LyricsPayload
from wildstring.library import album_metadata
from wildstring.library.artwork import CoverSelection, CoverSelections
from wildstring.library.assets import MAX_COVER_BYTES, TrackAssets
from wildstring.library.edits import MetadataEditor, MetadataUpdate, Overrides
from wildstring.library.lyric_edits import LyricsEditor
from wildstring.library.playlists import PlaylistStore
from wildstring.library.repository import now
from wildstring.library.scope import allowed_ids, current_library, library_context

REVERTIBLE_KINDS = frozenset(
    {"metadata", "album_metadata", "metadata_batch", "lyrics", "lyrics_batch", "cover", "playlist"}
)
MCP_REVERTIBLE_KINDS = frozenset(
    {"metadata", "album_metadata", "metadata_batch", "cover", "playlist"}
)
_BOOK_KINDS = frozenset({"book_curation", "book_curation_batch", "book_rule"})
MCP_REVERT_WINDOW = timedelta(days=7)
_SHA256_RE = re.compile(r"[0-9a-f]{64}")


def _conflict_error(conflicts: list[dict]) -> HTTPException:
    return HTTPException(
        409,
        detail={"code": "draft_revert_conflict", "conflicts": conflicts},
    )


def _parse_iso(stamp: str | None) -> datetime | None:
    if not stamp:
        return None
    try:
        parsed = datetime.fromisoformat(stamp)
    except ValueError:
        return None
    if parsed.tzinfo is None:
        return parsed.replace(tzinfo=UTC)
    return parsed


def _check_version(
    domain: str,
    object_id: str,
    expected_logical: int,
    current_physical: int | None,
    alias: dict[tuple[str, str], tuple[int, int]],
) -> tuple[int | None, dict | None]:
    if (domain, object_id) in alias:
        logical_ver, physical_ver = alias[(domain, object_id)]
        if logical_ver != expected_logical:
            return None, {
                "object_id": object_id,
                "reason": "version_conflict",
                "expected_version": expected_logical,
                "current_version": logical_ver,
            }
        return physical_ver, None
    if current_physical != expected_logical:
        return None, {
            "object_id": object_id,
            "reason": "version_conflict",
            "expected_version": expected_logical,
            "current_version": current_physical,
        }
    return current_physical, None


def apply_playlist(service, connection, actor, payload: dict) -> tuple[dict, dict]:
    body = validate(PlaylistPayload, payload)
    before_snapshot = None
    if body.playlist_id:
        store = PlaylistStore(service.repository_for(actor))
        record = store._record(connection, body.playlist_id, body.playlist_version, editable=True)
        before_tracks = [
            row[0]
            for row in connection.execute(
                "SELECT track_id FROM playlist_tracks WHERE playlist_id=? ORDER BY position",
                (body.playlist_id,),
            ).fetchall()
        ]
        before_snapshot = {
            "kind": "playlist",
            "action": "update",
            "playlist_id": body.playlist_id,
            "before_name": record["name"],
            "before_track_ids": before_tracks,
            "before_version": record["version"],
            "applied_version": record["version"] + 1,
        }
    result = service.apply_playlist(connection, actor, payload)
    if before_snapshot is None:
        before_snapshot = {
            "kind": "playlist",
            "action": "create",
            "playlist_id": result["playlist_id"],
            "applied_version": 1,
        }
    return result, before_snapshot


def apply_metadata(service, actor, connection, payload: dict) -> tuple[dict, dict]:
    existing = connection.execute(
        "SELECT version, overrides FROM track_metadata WHERE track_id=?",
        (payload["track_id"],),
    ).fetchone()
    if existing is None:
        raise HTTPException(404, "track_not_found")
    before_overrides = json.loads(existing["overrides"])
    before_version = existing["version"]
    changes = before_overrides | payload["overrides"]
    update = validate(
        MetadataUpdate,
        {"version": payload["metadata_version"], "overrides": changes},
    )
    MetadataEditor(service.repository_for(actor)).save_in_transaction(
        connection,
        payload["track_id"],
        update,
        user_id=actor.user_id,
        source="agent_draft",
    )
    result = {
        "track_id": payload["track_id"],
        "metadata_version": update.version + 1,
    }
    snapshot = {
        "kind": "metadata",
        "track_id": payload["track_id"],
        "before_overrides": before_overrides,
        "before_version": before_version,
        "applied_version": update.version + 1,
    }
    return result, snapshot


def apply_lyrics(service, actor, connection, payload: dict, apply_fn) -> tuple[dict, dict]:
    body = validate(LyricsPayload, payload)
    row = connection.execute(
        "SELECT track_id FROM lyric_candidates WHERE id=?", (body.candidate_id,)
    ).fetchone()
    if row is None:
        raise HTTPException(404, "lyric_candidate_not_found")
    track_id = row["track_id"]
    repo = service.repository_for(actor)
    _, file_version = LyricsEditor(repo).observed(track_id)
    previous = connection.execute(
        "SELECT version, text, selected_candidate, portable_bundle "
        "FROM track_lyrics WHERE track_id=?",
        (track_id,),
    ).fetchone()
    result = apply_fn(
        service,
        actor,
        connection,
        "lyrics",
        payload,
        observed_versions={track_id: file_version},
    )
    snapshot = {
        "kind": "lyrics",
        "track_id": track_id,
        "existed": previous is not None,
        "text": previous["text"] if previous else None,
        "selected_candidate": previous["selected_candidate"] if previous else None,
        "portable_bundle": previous["portable_bundle"] if previous else None,
        "before_version": previous["version"] if previous else 1,
        "file_version": file_version,
        "applied_version": result["version"],
    }
    return result, snapshot


def apply_lyrics_batch(service, actor, connection, payload: dict, apply_fn) -> tuple[dict, dict]:
    body = validate(LyricsBatchPayload, payload)
    repo = service.repository_for(actor)
    library_id = repo.library_id()
    if (
        connection.execute(
            "SELECT 1 FROM lyric_scan_batches WHERE id=? AND library_id=?",
            (body.scan_id, library_id),
        ).fetchone()
        is None
    ):
        raise HTTPException(404, "lyric_scan_not_found")
    editor = LyricsEditor(repo)
    pre_snaps: list[dict] = []
    observed_versions: dict[str, str] = {}
    for item in body.items:
        row = connection.execute(
            "SELECT i.track_id FROM lyric_scan_items i JOIN tracks t ON t.id=i.track_id "
            "WHERE i.id=? AND i.batch_id=? AND t.library_id=?",
            (item.item_id, body.scan_id, library_id),
        ).fetchone()
        if row is None:
            raise HTTPException(404, "lyric_scan_item_not_found")
        track_id = row["track_id"]
        if track_id not in observed_versions:
            _, observed_versions[track_id] = editor.observed(track_id)
        file_version = observed_versions[track_id]
        previous = connection.execute(
            "SELECT version, text, selected_candidate, portable_bundle "
            "FROM track_lyrics WHERE track_id=?",
            (track_id,),
        ).fetchone()
        pre_snaps.append(
            {
                "item_id": item.item_id,
                "track_id": track_id,
                "existed": previous is not None,
                "text": previous["text"] if previous else None,
                "selected_candidate": previous["selected_candidate"] if previous else None,
                "portable_bundle": previous["portable_bundle"] if previous else None,
                "before_version": previous["version"] if previous else 1,
                "file_version": file_version,
            }
        )
    result = apply_fn(
        service,
        actor,
        connection,
        "lyrics_batch",
        payload,
        observed_versions=observed_versions,
    )
    versions = result["versions"]
    for snap in pre_snaps:
        snap["applied_version"] = versions[snap["track_id"]]
    return result, {"kind": "lyrics_batch", "scan_id": body.scan_id, "items": pre_snaps}


def _ensure_cover_blob(
    repo, selections: CoverSelections, track_path: str | None, filename: str | None
) -> None:
    """Persist verified sidecar cover bytes into central artwork before replacement overwrites them."""
    if not filename or not _SHA256_RE.fullmatch(filename):
        return
    target_file = selections.folder / filename
    with suppress(OSError):
        with target_file.open("rb") as stream:
            raw_bytes = stream.read(MAX_COVER_BYTES + 1)
        if len(raw_bytes) <= MAX_COVER_BYTES and hashlib.sha256(raw_bytes).hexdigest() == filename:
            return
    if track_path:
        data = TrackAssets(repo)._sidecar_cover_bytes(Path(track_path), filename)
        if data is not None and hashlib.sha256(data).hexdigest() == filename:
            selections.store(data)


def _capture_cover_targets(
    connection,
    repo,
    selections: CoverSelections,
    library_id: str,
    targets,
    *,
    metadata_items_ids: frozenset[str] = frozenset(),
) -> list[dict]:
    snapshots = []
    ensured_files: set[str] = set()
    for target in targets:
        row = connection.execute(
            "SELECT t.path, t.has_cover, m.version, a.filename, a.source_url, a.mode "
            "FROM tracks t JOIN track_metadata m ON m.track_id=t.id "
            "LEFT JOIN artwork_choices a ON a.track_id=t.id "
            "WHERE t.id=? AND t.library_id=?",
            (target.track_id, library_id),
        ).fetchone()
        if row is None:
            raise HTTPException(404, "track_not_found")
        filename = row["filename"]
        if filename is not None and filename not in ensured_files:
            _ensure_cover_blob(repo, selections, row["path"], filename)
            ensured_files.add(filename)
        snapshots.append(
            {
                "track_id": target.track_id,
                "had_choice": row["filename"] is not None,
                "filename": row["filename"],
                "source_url": row["source_url"],
                "mode": row["mode"],
                "before_has_cover": bool(row["has_cover"]),
                "before_version": target.metadata_version,
                "applied_version": target.metadata_version + 1,
                "metadata_reverted_by_items": target.track_id in metadata_items_ids,
            }
        )
    return snapshots


def apply_curation(
    service, actor, connection, kind: str, payload: dict, apply_fn
) -> tuple[dict, dict]:
    selections = CoverSelections(service.providers)
    repo = service.repository_for(actor)
    library_id = repo.library_id()
    if kind == "cover":
        body = validate(CoverSelection, payload)
        cover_plan = selections.validate_in_transaction(connection, body)
        cover_targets = _capture_cover_targets(
            connection, repo, selections, library_id, cover_plan[1]
        )
        result = apply_fn(service, actor, connection, kind, payload, cover_plan=cover_plan)
        return result, {"kind": "cover", "targets": cover_targets}
    body = validate(MetadataBatch, payload)
    item_snaps = []
    for item in body.items:
        row = connection.execute(
            "SELECT version, overrides FROM track_metadata WHERE track_id=?",
            (item.track_id,),
        ).fetchone()
        if row is None:
            raise HTTPException(404, "track_not_found")
        item_snaps.append(
            {
                "track_id": item.track_id,
                "before_overrides": json.loads(row["overrides"]),
                "before_version": item.metadata_version,
                "applied_version": item.metadata_version + 1,
            }
        )
    cover_snap = None
    cover_plan = None
    if body.cover_draft_id:
        child = service.draft(actor, body.cover_draft_id, connection)
        if (
            child["kind"] != "cover"
            or child["status"] not in {"pending", "approved", "preview"}
            or body.cover_snapshot is None
            or child["payload"] != body.cover_snapshot.model_dump(exclude_unset=True)
        ):
            raise HTTPException(409, "cover_candidate_changed")
        cover_plan = selections.validate_in_transaction(connection, body.cover_snapshot)
        cover_targets = _capture_cover_targets(
            connection,
            repo,
            selections,
            library_id,
            cover_plan[1],
            metadata_items_ids=frozenset(item.track_id for item in body.items),
        )
        cover_snap = {
            "cover_draft_id": body.cover_draft_id,
            "cover_draft_version": child["version"],
            "targets": cover_targets,
        }
    result = apply_fn(service, actor, connection, kind, payload, cover_plan=cover_plan)
    return result, {"kind": "metadata_batch", "items": item_snaps, "cover": cover_snap}


def _check_draft_access(
    connection,
    actor,
    raw,
    visible_libs: set[str],
    *,
    enforce_current_library: bool = False,
) -> None:
    if raw is None or raw["user_id"] != actor.user_id:
        raise HTTPException(404, "draft_not_found")
    kind = raw["kind"]
    if kind == "playlist" and raw["library_id"] is None:
        return
    if kind in _BOOK_KINDS:
        from wildstring import agent_book_curation

        if kind == "book_rule":
            agent_book_curation.rule_library(connection, actor, raw["library_id"])
        return
    if enforce_current_library:
        ctx = current_library.get()
        if ctx and ctx.library_id and raw["library_id"] != ctx.library_id:
            raise HTTPException(404, "draft_not_found")
    if raw["library_id"] not in visible_libs:
        raise HTTPException(404, "draft_not_found")


def _validate_cover_targets(
    connection,
    selections: CoverSelections,
    library_id: str,
    targets: list[dict],
    alias: dict[tuple[str, str], tuple[int, int]],
    conflicts: list[dict],
) -> dict[str, int]:
    physical_versions: dict[str, int] = {}
    verified_files: set[str] = set()
    for target in targets:
        filename = target["filename"]
        if target["had_choice"] and filename not in verified_files:
            selections.image(filename)
            verified_files.add(filename)
        row = connection.execute(
            "SELECT t.status, m.version FROM tracks t JOIN track_metadata m ON m.track_id=t.id "
            "WHERE t.id=? AND t.library_id=?",
            (target["track_id"], library_id),
        ).fetchone()
        if row is None or row["status"] != "available":
            conflicts.append(
                {
                    "object_id": target["track_id"],
                    "reason": "track_unavailable",
                    "expected_version": target["applied_version"],
                    "current_version": None,
                }
            )
            continue
        physical, conflict = _check_version(
            "track_metadata",
            target["track_id"],
            target["applied_version"],
            row["version"],
            alias,
        )
        if conflict:
            conflicts.append(conflict)
        else:
            physical_versions[target["track_id"]] = physical
    return physical_versions


def _restore_cover_targets(
    connection,
    targets: list[dict],
    physical_versions: dict[str, int],
    alias: dict[tuple[str, str], tuple[int, int]],
    *,
    bump_metadata: bool = True,
) -> list[str]:
    reverted_ids: list[str] = []
    for target in targets:
        track_id = target["track_id"]
        if target["had_choice"]:
            connection.execute(
                "INSERT INTO artwork_choices(track_id,filename,source_url,mode) VALUES (?,?,?,?) "
                "ON CONFLICT(track_id) DO UPDATE SET filename=excluded.filename,"
                "source_url=excluded.source_url,mode=excluded.mode,version=artwork_choices.version+1",
                (track_id, target["filename"], target["source_url"], target["mode"] or "chosen"),
            )
        else:
            connection.execute("DELETE FROM artwork_choices WHERE track_id=?", (track_id,))
        connection.execute(
            "UPDATE tracks SET has_cover=? WHERE id=?",
            (1 if target["before_has_cover"] else 0, track_id),
        )
        if bump_metadata and not target.get("metadata_reverted_by_items"):
            connection.execute(
                "UPDATE track_metadata SET version=version+1 WHERE track_id=?",
                (track_id,),
            )
            alias[("track_metadata", track_id)] = (
                target["before_version"],
                physical_versions[track_id] + 1,
            )
        reverted_ids.append(track_id)
    return reverted_ids


def _validate_and_check_lyric_item(
    connection,
    repo,
    library_id: str,
    item: dict,
    alias: dict[tuple[str, str], tuple[int, int]],
    conflicts: list[dict],
) -> tuple[int | None, bool]:
    track_id = item["track_id"]
    trow = connection.execute(
        "SELECT status FROM tracks WHERE id=? AND library_id=?",
        (track_id, library_id),
    ).fetchone()
    if trow is None or trow["status"] != "available":
        conflicts.append(
            {
                "object_id": track_id,
                "reason": "track_unavailable",
                "expected_version": item["applied_version"],
                "current_version": None,
            }
        )
        return None, False
    _, current_file_version = LyricsEditor(repo).observed(track_id)
    if current_file_version != item["file_version"]:
        return None, True
    lrow = connection.execute(
        "SELECT version FROM track_lyrics WHERE track_id=?", (track_id,)
    ).fetchone()
    current_lyrics_ver = lrow["version"] if lrow else 1
    physical, conflict = _check_version(
        "track_lyrics", track_id, item["applied_version"], current_lyrics_ver, alias
    )
    if conflict:
        conflicts.append(conflict)
        return None, False
    return physical, False


def _restore_lyric_item(
    connection,
    item: dict,
    physical: int,
    alias: dict[tuple[str, str], tuple[int, int]],
) -> None:
    track_id = item["track_id"]
    if item["existed"]:
        connection.execute(
            "INSERT INTO track_lyrics(track_id,text,version,selected_candidate,portable_bundle) "
            "VALUES (?,?,?,?,?) ON CONFLICT(track_id) DO UPDATE SET "
            "text=excluded.text,version=excluded.version,"
            "selected_candidate=excluded.selected_candidate,portable_bundle=excluded.portable_bundle",
            (
                track_id,
                item["text"],
                physical + 1,
                item["selected_candidate"],
                item["portable_bundle"],
            ),
        )
    else:
        connection.execute(
            "INSERT INTO track_lyrics(track_id,text,version,selected_candidate,portable_bundle) "
            "VALUES (?,NULL,?,NULL,NULL) ON CONFLICT(track_id) DO UPDATE SET "
            "text=NULL,version=excluded.version,selected_candidate=NULL,portable_bundle=NULL",
            (track_id, physical + 1),
        )
    alias[("track_lyrics", track_id)] = (item["before_version"], physical + 1)


def _revert_one_in_tx(
    service,
    actor,
    connection,
    raw,
    stamp: str,
    *,
    alias: dict[tuple[str, str], tuple[int, int]],
    via_mcp: bool,
) -> tuple[str | None, list[str]]:
    snapshot = json.loads(raw["revert_values"])
    kind = raw["kind"]
    repo = service.repository_for(actor)
    library_id = raw["library_id"]
    audited_ids: list[str] = []
    music_refresh_ids: list[str] = []

    if kind == "album_metadata":
        album_id = snapshot["album_id"]
        music_refresh_ids = album_metadata.track_ids(connection, library_id, album_id)
        current = album_metadata.read(connection, library_id, album_id)
        physical, conflict = _check_version(
            kind,
            album_id,
            snapshot["applied_version"],
            current["version"] if music_refresh_ids else None,
            alias,
        )
        if conflict:
            raise _conflict_error([conflict])
        saved = album_metadata.save(
            connection, library_id, album_id, snapshot["before_description"], physical
        )
        alias[(kind, album_id)] = (snapshot["before_version"], saved["version"])
        audited_ids.append(album_id)

    elif kind == "metadata":
        track_id = snapshot["track_id"]
        row = connection.execute(
            "SELECT t.status, m.version FROM tracks t JOIN track_metadata m ON m.track_id=t.id "
            "WHERE t.id=? AND t.library_id=?",
            (track_id, library_id),
        ).fetchone()
        if row is None or row["status"] != "available":
            raise _conflict_error(
                [
                    {
                        "object_id": track_id,
                        "reason": "track_unavailable",
                        "expected_version": snapshot["applied_version"],
                        "current_version": None,
                    }
                ]
            )
        physical, conflict = _check_version(
            "track_metadata", track_id, snapshot["applied_version"], row["version"], alias
        )
        if conflict:
            raise _conflict_error([conflict])
        MetadataEditor(repo).save_in_transaction(
            connection,
            track_id,
            MetadataUpdate(
                version=physical,
                overrides=Overrides.model_validate(snapshot["before_overrides"]),
            ),
            user_id=actor.user_id,
            source="agent_revert",
            merge=False,
        )
        alias[("track_metadata", track_id)] = (snapshot["before_version"], physical + 1)
        audited_ids.append(track_id)
        music_refresh_ids.append(track_id)

    elif kind == "cover":
        selections = CoverSelections(service.providers)
        conflicts: list[dict] = []
        cover_versions = _validate_cover_targets(
            connection, selections, library_id, snapshot["targets"], alias, conflicts
        )
        if conflicts:
            seen: set[tuple[str, str]] = set()
            deduped = []
            for item in conflicts:
                key = (item["object_id"], item["reason"])
                if key not in seen:
                    seen.add(key)
                    deduped.append(item)
            raise _conflict_error(deduped)
        reverted = _restore_cover_targets(
            connection, snapshot["targets"], cover_versions, alias, bump_metadata=True
        )
        audited_ids.extend(reverted)
        music_refresh_ids.extend(reverted)

    elif kind == "metadata_batch":
        conflicts = []
        item_versions: dict[str, int] = {}
        for item in snapshot["items"]:
            track_id = item["track_id"]
            row = connection.execute(
                "SELECT t.status, m.version FROM tracks t JOIN track_metadata m ON m.track_id=t.id "
                "WHERE t.id=? AND t.library_id=?",
                (track_id, library_id),
            ).fetchone()
            if row is None or row["status"] != "available":
                conflicts.append(
                    {
                        "object_id": track_id,
                        "reason": "track_unavailable",
                        "expected_version": item["applied_version"],
                        "current_version": None,
                    }
                )
                continue
            physical, conflict = _check_version(
                "track_metadata", track_id, item["applied_version"], row["version"], alias
            )
            if conflict:
                conflicts.append(conflict)
            else:
                item_versions[track_id] = physical

        cover_info = snapshot.get("cover")
        cover_versions: dict[str, int] = {}
        if cover_info:
            child_id = cover_info["cover_draft_id"]
            child_row = connection.execute(
                "SELECT id, status FROM agent_drafts WHERE id=?", (child_id,)
            ).fetchone()
            if child_row is None or child_row["status"] != "applied":
                conflicts.append(
                    {
                        "object_id": child_id,
                        "reason": "draft_state_conflict",
                        "expected_version": cover_info.get("cover_draft_version"),
                        "current_version": None,
                    }
                )
            else:
                selections = CoverSelections(service.providers)
                cover_versions = _validate_cover_targets(
                    connection,
                    selections,
                    library_id,
                    cover_info["targets"],
                    alias,
                    conflicts,
                )
        if conflicts:
            seen: set[tuple[str, str]] = set()
            deduped = []
            for item in conflicts:
                key = (item["object_id"], item["reason"])
                if key not in seen:
                    seen.add(key)
                    deduped.append(item)
            raise _conflict_error(deduped)

        editor = MetadataEditor(repo)
        origins = {}
        for item in snapshot["items"]:
            track_id = item["track_id"]
            phys = item_versions[track_id]
            editor.save_in_transaction(
                connection,
                track_id,
                MetadataUpdate(
                    version=phys,
                    overrides=Overrides.model_validate(item["before_overrides"]),
                ),
                user_id=actor.user_id,
                source="agent_revert",
                merge=False,
                origins=origins,
            )
            alias[("track_metadata", track_id)] = (item["before_version"], phys + 1)
            audited_ids.append(track_id)
            music_refresh_ids.append(track_id)

        album_metadata.finish_moves(connection, library_id, origins)
        if cover_info:
            reverted_cover_ids = _restore_cover_targets(
                connection, cover_info["targets"], cover_versions, alias, bump_metadata=True
            )
            music_refresh_ids.extend(reverted_cover_ids)
            child_id = cover_info["cover_draft_id"]
            connection.execute(
                "UPDATE agent_drafts SET status='reverted',version=version+1,"
                "reverted_at=?,updated_at=?,revert_values=NULL WHERE id=?",
                (stamp, stamp, child_id),
            )
            connection.execute(
                "INSERT INTO agent_audit VALUES (?,?,?,?,?,?,?)",
                (
                    uuid4().hex,
                    actor.user_id,
                    child_id,
                    "revert",
                    child_id,
                    raw["trace_id"],
                    stamp,
                ),
            )
            service.settle_draft_notifications(
                connection, child_id, stamp=stamp, mark_applied_read=True
            )

    elif kind == "lyrics":
        conflicts = []
        physical, file_changed = _validate_and_check_lyric_item(
            connection, repo, library_id, snapshot, alias, conflicts
        )
        if conflicts:
            raise _conflict_error(conflicts)
        if file_changed or physical is None:
            raise HTTPException(409, "lyrics_file_changed")
        _restore_lyric_item(connection, snapshot, physical, alias)
        audited_ids.append(snapshot["track_id"])
        music_refresh_ids.append(snapshot["track_id"])

    elif kind == "lyrics_batch":
        conflicts = []
        physical_by_track: dict[str, int] = {}
        file_changed = False
        for item in snapshot["items"]:
            physical, changed = _validate_and_check_lyric_item(
                connection, repo, library_id, item, alias, conflicts
            )
            if changed:
                file_changed = True
            elif physical is not None:
                physical_by_track[item["track_id"]] = physical
        if conflicts:
            seen_conflicts: set[tuple[str, str]] = set()
            deduped_conflicts = []
            for item in conflicts:
                key = (item["object_id"], item["reason"])
                if key not in seen_conflicts:
                    seen_conflicts.add(key)
                    deduped_conflicts.append(item)
            raise _conflict_error(deduped_conflicts)
        if file_changed:
            raise HTTPException(409, "lyrics_file_changed")
        for item in snapshot["items"]:
            track_id = item["track_id"]
            _restore_lyric_item(connection, item, physical_by_track[track_id], alias)
            connection.execute(
                "UPDATE lyric_scan_items SET status='restored',updated_at=? WHERE id=? AND status='applied'",
                (time.time(), item["item_id"]),
            )
            audited_ids.append(track_id)
            music_refresh_ids.append(track_id)

    elif kind == "playlist":
        pid = snapshot["playlist_id"]
        prow = connection.execute(
            "SELECT id, user_id, kind, version FROM playlists WHERE id=?", (pid,)
        ).fetchone()
        if prow is None or prow["user_id"] != actor.user_id or prow["kind"] != "manual":
            raise _conflict_error(
                [
                    {
                        "object_id": pid,
                        "reason": "playlist_unavailable",
                        "expected_version": snapshot["applied_version"],
                        "current_version": prow["version"] if prow else None,
                    }
                ]
            )
        physical, conflict = _check_version(
            "playlist", pid, snapshot["applied_version"], prow["version"], alias
        )
        if conflict:
            raise _conflict_error([conflict])
        if snapshot["action"] == "create":
            connection.execute("DELETE FROM playlist_tracks WHERE playlist_id=?", (pid,))
            connection.execute("DELETE FROM playlists WHERE id=?", (pid,))
            alias.pop(("playlist", pid), None)
        else:
            before_ids = list(snapshot["before_track_ids"])
            if before_ids:
                present = {
                    r[0]
                    for r in connection.execute(
                        "SELECT id FROM tracks WHERE id IN (SELECT value FROM json_each(?))",
                        (encoded(before_ids),),
                    ).fetchall()
                }
                missing = [tid for tid in before_ids if tid not in present]
                if missing:
                    raise _conflict_error(
                        [
                            {
                                "object_id": pid,
                                "reason": "playlist_track_missing",
                                "expected_version": snapshot["applied_version"],
                                "current_version": physical,
                            }
                        ]
                    )
            connection.execute(
                "UPDATE playlists SET name=?,version=version+1,updated_at=? WHERE id=?",
                (snapshot["before_name"], stamp, pid),
            )
            connection.execute("DELETE FROM playlist_tracks WHERE playlist_id=?", (pid,))
            connection.executemany(
                "INSERT INTO playlist_tracks VALUES (?,?,?)",
                [(pid, tid, index) for index, tid in enumerate(before_ids)],
            )
            alias[("playlist", pid)] = (snapshot["before_version"], physical + 1)
        audited_ids.append(pid)

    connection.execute(
        "UPDATE agent_drafts SET status='reverted',version=version+1,"
        "reverted_at=?,updated_at=?,revert_values=NULL WHERE id=?",
        (stamp, stamp, raw["id"]),
    )
    for object_id in audited_ids:
        connection.execute(
            "INSERT INTO agent_audit VALUES (?,?,?,?,?,?,?)",
            (
                uuid4().hex,
                actor.user_id,
                raw["id"],
                "revert",
                object_id,
                raw["trace_id"],
                stamp,
            ),
        )
    service.settle_draft_notifications(connection, raw["id"], stamp=stamp, mark_applied_read=True)
    service.emit(
        connection,
        actor.user_id,
        "draft.reverted",
        f"revert:{raw['id']}",
        "草案已撤销",
        raw["title"],
        draft_id=raw["id"],
        trace_id=raw["trace_id"],
        read=not via_mcp,
    )
    return library_id, list(dict.fromkeys(music_refresh_ids))


def _refresh_sidecars(service, actor, by_library: dict[str | None, list[str]]) -> None:
    if not by_library:
        return
    from wildstring.library.sidecar import refresh_music_tracks

    for lib_id, track_ids in by_library.items():
        if not track_ids:
            continue
        with library_context(actor.user_id, lib_id):
            refresh_music_tracks(service.repository_for(actor), list(dict.fromkeys(track_ids)))


def revert_draft(service, actor, identity: str, version: int, *, via_mcp: bool = False) -> dict:
    actor = service.refresh_actor(actor)
    actor.require("drafts:apply")
    with service.database.connect(write=True) as connection:
        connection.execute("BEGIN IMMEDIATE")
        service.check_application_actor(actor, connection)
        visible = allowed_ids(connection, actor.user_id)
        raw = connection.execute("SELECT * FROM agent_drafts WHERE id=?", (identity,)).fetchone()
        _check_draft_access(connection, actor, raw, visible, enforce_current_library=via_mcp)
        if raw["kind"] not in _BOOK_KINDS | {"playlist"} and actor.profile != "owner":
            raise HTTPException(403, "admin_required")
        if raw["status"] == "reverted":
            raise HTTPException(409, "draft_already_reverted")
        if raw["version"] != version:
            raise HTTPException(409, "draft_version_conflict")
        if raw["status"] != "applied":
            raise HTTPException(409, "draft_not_applied")
        if via_mcp:
            if raw["kind"] not in MCP_REVERTIBLE_KINDS:
                raise HTTPException(403, "draft_revert_session_required")
            if not raw["revert_values"]:
                raise HTTPException(409, "draft_not_revertible")
            snap = json.loads(raw["revert_values"])
            applied_at = _parse_iso(snap.get("applied_at") or raw["updated_at"])
            if applied_at is None or datetime.now(UTC) - applied_at > MCP_REVERT_WINDOW:
                raise HTTPException(409, "draft_revert_window_expired")
        if not raw["revert_values"]:
            raise HTTPException(409, "draft_not_revertible")

        stamp = now()
        alias: dict[tuple[str, str], tuple[int, int]] = {}
        with library_context(actor.user_id, raw["library_id"]):
            lib_id, track_ids = _revert_one_in_tx(
                service, actor, connection, raw, stamp, alias=alias, via_mcp=via_mcp
            )

    if track_ids:
        _refresh_sidecars(service, actor, {lib_id: track_ids})
    with library_context(actor.user_id, raw["library_id"]):
        return service.draft(actor, identity)


def revert_drafts_batch(service, actor, draft_ids: list[str]) -> dict:
    if actor.credential_id is not None:
        raise HTTPException(403, "draft_revert_session_required")
    actor = service.refresh_actor(actor)
    actor.require("drafts:apply")
    if len(set(draft_ids)) != len(draft_ids):
        raise HTTPException(422, "duplicate_draft_id")

    refresh_by_lib: dict[str | None, list[str]] = {}
    ordered_ids: list[str] = []
    lib_by_id: dict[str, str | None] = {}

    with service.database.connect(write=True) as connection:
        connection.execute("BEGIN IMMEDIATE")
        service.check_application_actor(actor, connection)
        visible = allowed_ids(connection, actor.user_id)
        rows = []
        for draft_id in draft_ids:
            raw = connection.execute(
                "SELECT * FROM agent_drafts WHERE id=?", (draft_id,)
            ).fetchone()
            _check_draft_access(connection, actor, raw, visible, enforce_current_library=False)
            if raw["kind"] not in _BOOK_KINDS | {"playlist"} and actor.profile != "owner":
                raise HTTPException(403, "admin_required")
            if raw["status"] == "reverted":
                raise HTTPException(409, "draft_already_reverted")
            if raw["status"] != "applied":
                raise HTTPException(409, "draft_not_applied")
            if not raw["revert_values"]:
                raise HTTPException(409, "draft_not_revertible")
            rows.append(raw)

        def _batch_sort_key(row):
            snap = json.loads(row["revert_values"])
            max_ver = 0
            if snap.get("kind") == "metadata_batch":
                vers = [int(i.get("applied_version", 0)) for i in snap.get("items", [])]
                if snap.get("cover"):
                    vers.extend(
                        int(t.get("applied_version", 0)) for t in snap["cover"].get("targets", [])
                    )
                max_ver = max(vers, default=0)
            elif snap.get("kind") == "lyrics_batch":
                max_ver = max(
                    (int(i.get("applied_version", 0)) for i in snap.get("items", [])), default=0
                )
            elif snap.get("kind") == "cover":
                max_ver = max(
                    (int(t.get("applied_version", 0)) for t in snap.get("targets", [])), default=0
                )
            else:
                max_ver = int(snap.get("applied_version", 0) or 0)
            return (row["updated_at"], max_ver, row["id"])

        rows.sort(key=_batch_sort_key, reverse=True)
        stamp = now()
        alias: dict[tuple[str, str], tuple[int, int]] = {}
        for raw in rows:
            with library_context(actor.user_id, raw["library_id"]):
                lib_id, track_ids = _revert_one_in_tx(
                    service, actor, connection, raw, stamp, alias=alias, via_mcp=False
                )
            ordered_ids.append(raw["id"])
            lib_by_id[raw["id"]] = lib_id
            if track_ids:
                refresh_by_lib.setdefault(lib_id, []).extend(track_ids)

    _refresh_sidecars(service, actor, refresh_by_lib)
    items = []
    for draft_id in ordered_ids:
        with library_context(actor.user_id, lib_by_id[draft_id]):
            items.append(service.draft(actor, draft_id))
    return {"reverted_ids": ordered_ids, "items": items}
