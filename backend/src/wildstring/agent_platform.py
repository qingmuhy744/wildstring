"""Permission-checked tools shared by the UI, MCP bridge and bounded model loops."""

import json
import secrets
import sqlite3
from collections import Counter
from contextlib import nullcontext
from uuid import uuid4

from fastapi import HTTPException

from wildstring import (
    agent_book_curation,
    agent_book_transcript,
    agent_lyrics_review,
    agent_podcast_review,
)
from wildstring.agent_ai import Assistant
from wildstring.agent_application import Application, record_application
from wildstring.agent_automation import Automation
from wildstring.agent_book_models import DEFINITIONS as BOOK_TOOLS
from wildstring.agent_book_models import SKIPPED_TOOL
from wildstring.agent_common import (
    LIBRARY_TARGET_REQUIRED,
    REQUIRED_TOOL_FIELDS,
    TOOLS,
    TRACK_FILTER_LENGTHS,
    TRACK_SEARCH_ROLES,
    Actor,
    AgentInputError,
    digest,
    encoded,
    future,
    input_error,
    tool_definition,
    tool_definitions,
    validate,
)
from wildstring.agent_diagnostics import DEFINITIONS as DIAGNOSTIC_TOOLS
from wildstring.agent_diagnostics import execute as execute_diagnostic
from wildstring.agent_models import SCOPES, DraftCreate, PlaylistPayload
from wildstring.agent_music_models import ADMIN_TOOLS, NETWORK_TOOLS
from wildstring.agent_music_models import DEFINITIONS as MUSIC_TOOLS
from wildstring.agent_notifications import Notifications
from wildstring.agent_research import Research
from wildstring.agent_review import Review
from wildstring.library import album_metadata
from wildstring.library.edits import MetadataEditor, MetadataUpdate
from wildstring.library.playlists import PlaylistStore
from wildstring.library.repository import now
from wildstring.permissions import profile_for, scopes_for

BOOK_DRAFTS = {agent_book_transcript.KIND, "book_curation", "book_curation_batch", "book_rule"}
TRANSCRIPT_REVIEW = agent_podcast_review.KIND
LYRICS_REVISION = agent_lyrics_review.KIND
REVIEWS = {TRANSCRIPT_REVIEW, LYRICS_REVISION, agent_book_transcript.KIND}
NON_MUSIC_DRAFTS = BOOK_DRAFTS | {TRANSCRIPT_REVIEW}
PREVIEW_REQUIRED = frozenset(
    {"cover", "album_metadata", "metadata_batch", "lyrics_batch", LYRICS_REVISION}
    | NON_MUSIC_DRAFTS
)
DESTRUCTIVE_TOOLS = frozenset(
    {
        "create_draft",
        "apply_draft",
        "reject_draft",
        "revert_draft",
        "cancel_task",
        "clear_album_release_lock",
        "set_album_release_lock",
        "set_gain_settings",
        "adjust_gain",
        "set_import_settings",
        "discover_imports",
        "set_lyric_scan_settings",
        "control_lyric_scan",
        "resume_task",
    }
)


def _check_arguments_dict(arguments: object) -> dict:
    if not isinstance(arguments, dict):
        raise input_error("$", "dict_type", "Input should be a valid dictionary")
    if len(encoded(arguments).encode()) > 100000:
        raise input_error("$", "value_error", "Arguments exceed maximum allowed size")
    return arguments


class Core:
    @staticmethod
    def _tool_visible(actor, tool, effective_scopes=None) -> bool:
        if tool["scope"] not in actor.scopes:
            return False
        if actor.profile != "owner" and (
            tool["name"] in ADMIN_TOOLS | {"get_metadata_suggestions", "request_metadata_refresh"}
            or tool["scope"] == "diagnostics:read"
        ):
            return False
        if tool["scope"] == "web:search" and "library:read" not in actor.scopes:
            return False
        if tool["name"] == SKIPPED_TOOL:
            resolved = scopes_for(actor) if effective_scopes is None else effective_scopes
            return "books:manage_libraries" in resolved
        return True

    @classmethod
    def tool_allowed(cls, actor, name: str) -> bool:
        tool = tool_definition(name)
        return tool is not None and cls._tool_visible(actor, tool)

    @classmethod
    def tool_catalog(cls, actor):
        effective_scopes = scopes_for(actor)
        return [
            {
                "name": tool["name"],
                "description": tool["description"],
                "inputSchema": tool["input_schema"],
                "annotations": {
                    "readOnlyHint": tool["read_only"],
                    "destructiveHint": tool["name"] in DESTRUCTIVE_TOOLS,
                    "idempotentHint": tool["read_only"] or tool["name"] == "apply_draft",
                    "openWorldHint": tool["name"]
                    in NETWORK_TOOLS
                    | {
                        "request_metadata_refresh",
                        "test_external_services",
                        "submit_inspection",
                        "create_draft",
                    },
                },
            }
            for tool in tool_definitions()
            if cls._tool_visible(actor, tool, effective_scopes)
        ]

    def actor(self, request, *, session_only=False):
        authorization = request.headers.get("authorization", "")
        if authorization and not session_only:
            if not authorization.startswith("Bearer ws_") or len(authorization) > 256:
                raise HTTPException(401, "agent_credential_invalid")
            with self.database.connect() as connection:
                row = connection.execute(
                    "SELECT c.*,u.profile,u.version AS auth_version FROM agent_credentials c JOIN users u ON u.id=c.user_id WHERE c.token_hash=? AND c.revoked_at IS NULL AND c.expires_at>? AND u.enabled=1 AND u.password_hash IS NOT NULL",
                    (digest(authorization[7:]), now()),
                ).fetchone()
            if row is None:
                raise HTTPException(401, "agent_credential_invalid")
            return Actor(
                row["user_id"],
                row["auth_version"],
                frozenset(json.loads(row["scopes"])).intersection(scopes_for(row)),
                row["id"],
                profile=row["profile"],
            )
        user = self.auth.require_session(request)
        return self.current_actor(user["id"])

    def current_actor(self, user_id, *, scopes=None, credential_id=None):
        with self.database.connect() as connection:
            row = connection.execute(
                "SELECT * FROM users WHERE id=? AND enabled=1 AND password_hash IS NOT NULL",
                (user_id,),
            ).fetchone()
        if row is None:
            raise HTTPException(403, "agent_authorization_revoked")
        return Actor(
            user_id,
            row["version"],
            frozenset(SCOPES if scopes is None else scopes).intersection(scopes_for(row)),
            credential_id,
            profile=profile_for(row),
        )

    def refresh_actor(self, actor):
        if not actor.credential_id:
            return self.current_actor(actor.user_id, scopes=actor.scopes, credential_id=None)
        with self.database.connect() as connection:
            row = connection.execute(
                "SELECT u.*, c.scopes AS credential_scopes "
                "FROM users u JOIN agent_credentials c ON c.user_id=u.id "
                "WHERE u.id=? AND u.enabled=1 AND u.password_hash IS NOT NULL "
                "AND c.id=? AND c.revoked_at IS NULL AND c.expires_at>?",
                (actor.user_id, actor.credential_id, now()),
            ).fetchone()
        if row is None:
            raise HTTPException(403, "agent_authorization_revoked")
        return Actor(
            actor.user_id,
            row["version"],
            actor.scopes.intersection(scopes_for(row)).intersection(
                json.loads(row["credential_scopes"])
            ),
            actor.credential_id,
            profile=profile_for(row),
        )

    def repository_for(self, actor):
        return self.repository.for_user(actor.user_id)

    def log(self, event, actor=None, **fields):
        if "status" in fields:
            fields["stage"] = fields.pop("status")
        if "tool" in fields:
            fields["operation"] = fields.pop("tool")
        if "error_code" in fields:
            fields["code"] = fields.pop("error_code")
        if self.diagnostics is not None:
            from wildstring.diagnostics import record_event

            record_event(
                event,
                sink=self.diagnostics,
                **({"user_id": actor.user_id} if actor else {}),
                **fields,
            )

    def credentials(self, actor):
        with self.database.connect() as connection:
            rows = connection.execute(
                "SELECT * FROM agent_credentials WHERE user_id=? AND oauth_grant_id IS NULL ORDER BY created_at DESC",
                (actor.user_id,),
            ).fetchall()
        return [self.credential_public(row) for row in rows]

    @staticmethod
    def credential_public(row):
        return {
            key: json.loads(row[key]) if key == "scopes" else row[key]
            for key in ("id", "name", "scopes", "created_at", "expires_at", "revoked_at", "version")
        }

    def create_credential(self, actor, body):
        if {"books:review", "books:text"}.intersection(
            body.scopes
        ) and "books:write" not in scopes_for(actor):
            raise HTTPException(403, "permission_required")
        if "lyrics:review" in body.scopes and "lyrics:write" not in scopes_for(actor):
            raise HTTPException(403, "permission_required")
        if (
            "diagnostics:read" in body.scopes
            and actor.profile != "owner"
            or "library:manage" in body.scopes
            and "books:manage_libraries" not in scopes_for(actor)
        ):
            raise HTTPException(403, "admin_required")
        identity, token = uuid4().hex, "ws_" + secrets.token_urlsafe(32)
        with self.database.connect(write=True) as connection:
            connection.execute(
                "INSERT INTO agent_credentials(id,user_id,name,token_hash,scopes,created_at,expires_at) VALUES (?,?,?,?,?,?,?)",
                (
                    identity,
                    actor.user_id,
                    body.name,
                    digest(token),
                    encoded(body.scopes),
                    now(),
                    future(body.expires_in_days * 86400),
                ),
            )
            row = connection.execute(
                "SELECT * FROM agent_credentials WHERE id=?", (identity,)
            ).fetchone()
        return self.credential_public(row) | {"token": token}

    def revoke_credential(self, actor, identity):
        with self.database.connect(write=True) as connection:
            result = connection.execute(
                "UPDATE agent_credentials SET revoked_at=?,version=version+1 WHERE id=? AND user_id=?",
                (now(), identity, actor.user_id),
            )
            if not result.rowcount:
                raise HTTPException(404, "agent_credential_not_found")
        return {"ok": True}

    @staticmethod
    def projection(track):
        keys = (
            "id",
            "title",
            "artists",
            "album",
            "album_id",
            "album_artists",
            "track_number",
            "disc_number",
            "duration_ms",
            "format",
            "has_cover",
            "loved",
            "play_count",
            "listened_ms",
            "last_played_at",
            "tags",
            "genres",
            "label",
            "catalog_number",
            "composers",
            "lyricists",
            "arrangers",
            "vocalists",
        )
        return {key: track[key] for key in keys if key in track}

    def get_track(self, actor, identity):
        actor.require("library:read")
        repository = self.repository_for(actor)
        track = repository.track(identity)
        if track is None:
            raise HTTPException(404, "track_not_found")
        result = self.projection(track)
        metadata = MetadataEditor(repository).read(identity)
        result["metadata_version"] = metadata["version"]
        result["metadata"] = {
            key: metadata[key] for key in ("observed", "overrides", "effective", "origins")
        }
        result["has_lyrics"] = self.lyrics_present(identity)
        return result

    def lyrics_present(self, identity):
        # Read using the existing bounded resolver so embedded and sidecar lyrics count.
        from wildstring.library.assets import TrackAssets

        try:
            result = TrackAssets(self.repository).lyrics(identity)
            return result.get("kind") != "none"
        except HTTPException:
            return False

    def _inspection_track(self, actor, repository, identity, *, check_lyrics):
        if check_lyrics:
            return self.get_track(actor, identity)
        track = repository.track(identity)
        if track is None:
            raise HTTPException(404, "track_not_found")
        track["metadata_version"] = MetadataEditor(repository).read(identity)["version"]
        track["has_lyrics"] = None
        return track

    def inspect(
        self,
        actor,
        identities=None,
        limit=100,
        *,
        offset=0,
        album_id=None,
        rules=None,
        only_issues=False,
        severity=None,
        index=None,
    ):
        from wildstring.library.inspection import RULES, cached_inspection_index

        actor.require("library:read")
        if rules is not None and (not isinstance(rules, list) or set(rules) - RULES.keys()):
            raise input_error(
                "rules", "value_error", "Input should be a list of known inspection rule codes"
            )
        if severity not in {None, "info", "warning"}:
            raise input_error("severity", "literal_error", "Input should be 'info' or 'warning'")
        if not 1 <= limit <= 5000:
            raise HTTPException(422, "inspection_limit")
        repository = self.repository_for(actor)
        check_lyrics = (rules is None or "missing_lyrics" in rules) and severity != "warning"
        note = "结构与缺失检查仅供核对；纯音乐无歌词可能正常，同名歌曲不代表重复音频。"
        if identities is not None and (
            not isinstance(identities, list)
            or len(identities) > 5000
            or len(set(identities)) != len(identities)
        ):
            raise HTTPException(422, "inspection_limit")
        index = index or cached_inspection_index(repository)

        if not only_issues and severity is None:
            if identities is None:
                page = repository.tracks(limit=limit, offset=offset, album_id=album_id)
                page_ids = [track["id"] for track in page["items"]]
                total = page["total"]
            else:
                total = len(identities)
                page_ids = identities[offset : offset + limit]
            results = []
            for identity in page_ids:
                track = self._inspection_track(
                    actor, repository, identity, check_lyrics=check_lyrics
                )
                if album_id is not None and track.get("album_id") != album_id:
                    raise HTTPException(422, "inspection_album_mismatch")
                findings = index.findings(track, track["has_lyrics"])
                if rules is not None:
                    findings = [finding for finding in findings if finding["code"] in rules]
                results.append(
                    {
                        "track_id": identity,
                        "title": track["title"],
                        "album_id": track["album_id"],
                        "album": track["album"],
                        "artists": track["artists"],
                        "metadata_version": track["metadata_version"],
                        "issues": [finding["code"] for finding in findings],
                        "findings": findings,
                    }
                )
            return {
                "items": results,
                "total": total,
                "limit": limit,
                "offset": offset,
                "has_more": offset + len(results) < total,
                "grouping_complete": not index.truncated,
                "note": note,
            }

        if identities is not None:
            candidates = []
            for identity in identities:
                track = self._inspection_track(
                    actor, repository, identity, check_lyrics=check_lyrics
                )
                if album_id is not None and track.get("album_id") != album_id:
                    raise HTTPException(422, "inspection_album_mismatch")
                candidates.append(track)
        else:
            library_id = repository.library_id()
            candidates = []
            if library_id is not None:
                with repository.database.connect() as connection:
                    rows = connection.execute(
                        "SELECT t.id, t.title, t.artists, t.album, t.album_id, "
                        "t.track_number, t.disc_number, t.has_cover, m.version AS metadata_version "
                        "FROM personal_tracks t "
                        "JOIN track_metadata m ON m.track_id = t.id "
                        "WHERE t.library_id = ? AND t.status = 'available' "
                        "AND (? IS NULL OR t.album_id = ?) "
                        "ORDER BY LOWER(t.title), t.id",
                        (library_id, album_id, album_id),
                    ).fetchall()
                for row in rows:
                    candidates.append(
                        {
                            "id": row["id"],
                            "title": row["title"],
                            "artists": json.loads(row["artists"]),
                            "album": row["album"],
                            "album_id": row["album_id"],
                            "track_number": row["track_number"],
                            "disc_number": row["disc_number"],
                            "has_cover": bool(row["has_cover"]),
                            "metadata_version": row["metadata_version"],
                        }
                    )

        filtered = []
        issue_counts: Counter[str] = Counter()
        for track in candidates:
            has_lyrics = (
                track["has_lyrics"]
                if "has_lyrics" in track
                else self.lyrics_present(track["id"])
                if check_lyrics
                else None
            )
            findings = index.findings(track, has_lyrics)
            if rules is not None:
                findings = [finding for finding in findings if finding["code"] in rules]
            if severity is not None:
                findings = [finding for finding in findings if finding["severity"] == severity]
            for finding in findings:
                issue_counts[finding["code"]] += 1
            if only_issues and not findings:
                continue
            filtered.append(
                {
                    "track_id": track["id"],
                    "title": track["title"],
                    "album_id": track["album_id"],
                    "album": track["album"],
                    "artists": track["artists"],
                    "metadata_version": track["metadata_version"],
                    "issues": [finding["code"] for finding in findings],
                    "findings": findings,
                }
            )
        page_items = filtered[offset : offset + limit]
        return {
            "items": page_items,
            "total": len(filtered),
            "scanned_tracks": len(candidates),
            "issue_counts": dict(issue_counts.most_common()),
            "limit": limit,
            "offset": offset,
            "has_more": offset + len(page_items) < len(filtered),
            "grouping_complete": not index.truncated,
            "note": note,
        }

    def library_summary(self, actor):
        from wildstring.library.inspection import cached_inspection_index

        actor.require("library:read")
        repository = self.repository_for(actor)
        library_id = repository.library_id()
        note = "快速摘要不扫描磁盘歌词文件；检查 missing_lyrics 请用 submit_inspection(rules=['missing_lyrics']) 或 inspect_library(rules=['missing_lyrics'], only_issues=True)。"
        if library_id is None:
            return {
                "tracks_total": 0,
                "albums_total": 0,
                "artists_total": 0,
                "missing_cover": 0,
                "missing_release_date": 0,
                "albums_missing_cover": 0,
                "albums_missing_release_date": 0,
                "issue_counts": {},
                "grouping_complete": True,
                "note": note,
            }
        with repository.database.connect() as connection:
            summary = connection.execute(
                "SELECT count(*) AS tracks_total, "
                "COALESCE(SUM(CASE WHEN has_cover = 0 THEN 1 ELSE 0 END), 0) AS missing_cover, "
                "COALESCE(SUM(CASE WHEN NULLIF(json_extract(extra, '$.release_date'), '') IS NULL THEN 1 ELSE 0 END), 0) AS missing_release_date "
                "FROM personal_tracks WHERE library_id = ? AND status = 'available'",
                (library_id,),
            ).fetchone()
            album_summary = connection.execute(
                "SELECT count(*) AS albums_total, "
                "COALESCE(SUM(CASE WHEN max_cover = 0 THEN 1 ELSE 0 END), 0) AS albums_missing_cover, "
                "COALESCE(SUM(CASE WHEN has_date IS NULL THEN 1 ELSE 0 END), 0) AS albums_missing_release_date "
                "FROM ("
                "SELECT album_id, MAX(has_cover) AS max_cover, "
                "MIN(NULLIF(json_extract(extra, '$.release_date'), '')) AS has_date "
                "FROM personal_tracks WHERE library_id = ? AND status = 'available' "
                "GROUP BY album_id)",
                (library_id,),
            ).fetchone()
            rows = connection.execute(
                "SELECT t.id, t.title, t.artists, t.album, t.track_number, t.has_cover, "
                "m.version AS metadata_version "
                "FROM personal_tracks t JOIN track_metadata m ON m.track_id = t.id "
                "WHERE t.library_id = ? AND t.status = 'available'",
                (library_id,),
            ).fetchall()
        artists_total = repository.artists(limit=1)["total"]
        index = cached_inspection_index(repository)
        issue_counts: Counter[str] = Counter()
        for row in rows:
            findings = index.findings(
                {
                    "id": row["id"],
                    "title": row["title"],
                    "artists": json.loads(row["artists"]),
                    "album": row["album"],
                    "track_number": row["track_number"],
                    "has_cover": bool(row["has_cover"]),
                    "metadata_version": row["metadata_version"],
                },
                None,
            )
            for finding in findings:
                issue_counts[finding["code"]] += 1
        return {
            "library_id": library_id,
            "tracks_total": int(summary["tracks_total"] or 0),
            "albums_total": int(album_summary["albums_total"] or 0),
            "artists_total": artists_total,
            "missing_cover": int(summary["missing_cover"] or 0),
            "missing_release_date": int(summary["missing_release_date"] or 0),
            "albums_missing_cover": int(album_summary["albums_missing_cover"] or 0),
            "albums_missing_release_date": int(album_summary["albums_missing_release_date"] or 0),
            "issue_counts": dict(issue_counts.most_common()),
            "grouping_complete": not index.truncated,
            "note": note,
        }

    def retire_stale_book_rule_drafts(self, db, user_id, library_id):
        return agent_book_curation.retire_stale_drafts(
            self, db, user_id, None, books=[], rule_library_id=library_id
        )

    def check_draft_payload(self, actor, kind, payload):
        if kind == LYRICS_REVISION:
            actor.require("lyrics:review")
            return agent_lyrics_review.check(self.repository_for(actor), payload)
        if kind == agent_book_transcript.KIND:
            return agent_book_transcript.check(self, actor, payload)
        if kind == TRANSCRIPT_REVIEW:
            return agent_podcast_review.check(self, actor, payload)
        if kind == "book_rule":
            return agent_book_curation.check_rule(self, actor, payload)
        if kind == "book_curation_batch":
            return agent_book_curation.check_batch(self, actor, payload)
        if kind == "book_curation":
            return agent_book_curation.check(self, actor, payload)
        repository = self.repository_for(actor)
        if kind in {"cover", "metadata_batch"}:
            from wildstring.agent_curation import check

            return check(self, actor, kind, payload)
        if kind in {"intake", "lyrics", "lyrics_batch"}:
            from wildstring.agent_music_drafts import check

            return check(self, actor, kind, payload)
        if kind == "playlist":
            from wildstring.library.scope import current_library, visible_libraries

            context = current_library.get()
            scope_user_id = context.user_id if context else self.database.user_id
            body = validate(PlaylistPayload, payload)
            if body.operation == "patch":
                adds = body.add_track_ids or []
                removes = body.remove_track_ids or []
                unique_ids = list(dict.fromkeys((*adds, *removes)))
                with self.database.connect(scoped=False) as connection:
                    visible_json = json.dumps(sorted(visible_libraries(connection, scope_user_id)))
                    if unique_ids:
                        found = connection.execute(
                            "SELECT count(*) FROM tracks "
                            "WHERE id IN (SELECT value FROM json_each(?)) "
                            "AND library_id IN (SELECT value FROM json_each(?)) "
                            "AND status='available'",
                            (json.dumps(unique_ids), visible_json),
                        ).fetchone()[0]
                        if found != len(unique_ids):
                            raise HTTPException(404, "track_not_found")
                    store = PlaylistStore(repository)
                    record = store._record(connection, body.playlist_id)
                    if record["kind"] != "manual":
                        raise HTTPException(409, "playlist_kind_immutable")
                    if body.playlist_version != record["version"]:
                        raise HTTPException(409, "playlist_version_conflict")
                    physical_count = connection.execute(
                        "SELECT count(*) FROM playlist_tracks WHERE playlist_id=?",
                        (body.playlist_id,),
                    ).fetchone()[0]
                    visible_ids = [
                        row[0]
                        for row in connection.execute(
                            "SELECT pt.track_id FROM playlist_tracks pt "
                            "JOIN tracks t ON t.id=pt.track_id "
                            "WHERE pt.playlist_id=? "
                            "AND t.library_id IN (SELECT value FROM json_each(?)) "
                            "AND t.status='available' "
                            "ORDER BY pt.position LIMIT 5000",
                            (body.playlist_id, visible_json),
                        ).fetchall()
                    ]
                visible_set = set(visible_ids)
                if set(removes) - visible_set:
                    raise HTTPException(404, "playlist_track_not_found")
                effective_adds = [tid for tid in adds if tid not in visible_set]
                effective_removes = [tid for tid in removes if tid in visible_set]
                name_changed = body.name is not None and body.name != record["name"]
                if not (effective_adds or effective_removes or name_changed):
                    raise HTTPException(422, "playlist_patch_empty")
                if physical_count - len(effective_removes) + len(effective_adds) > 5000:
                    raise HTTPException(422, "playlist_track_limit")
                return body.model_dump(exclude_none=True), {
                    "name": record["name"],
                    "track_count": len(visible_ids),
                    "operation": "patch",
                }
            if len(body.track_ids) != len(set(body.track_ids)):
                raise HTTPException(422, "duplicate_track_id")
            if any(not isinstance(identity, str) for identity in body.track_ids):
                raise HTTPException(404, "track_not_found")
            before = {}
            with self.database.connect(scoped=False) as connection:
                visible_json = json.dumps(sorted(visible_libraries(connection, scope_user_id)))
                if body.track_ids:
                    found = connection.execute(
                        "SELECT count(*) FROM tracks "
                        "WHERE id IN (SELECT value FROM json_each(?)) "
                        "AND library_id IN (SELECT value FROM json_each(?)) "
                        "AND status='available'",
                        (json.dumps(body.track_ids), visible_json),
                    ).fetchone()[0]
                    if found != len(body.track_ids):
                        raise HTTPException(404, "track_not_found")
                if body.playlist_id:
                    store = PlaylistStore(repository)
                    record = store._record(connection, body.playlist_id)
                    if record["kind"] != "manual":
                        raise HTTPException(409, "playlist_kind_immutable")
                    if body.playlist_version != record["version"]:
                        raise HTTPException(409, "playlist_version_conflict")
                    before = {
                        "name": record["name"],
                        "track_ids": [
                            row[0]
                            for row in connection.execute(
                                "SELECT pt.track_id FROM playlist_tracks pt "
                                "JOIN tracks t ON t.id=pt.track_id "
                                "WHERE pt.playlist_id=? "
                                "AND t.library_id IN (SELECT value FROM json_each(?)) "
                                "AND t.status='available' "
                                "ORDER BY pt.position LIMIT 5000",
                                (body.playlist_id, visible_json),
                            ).fetchall()
                        ],
                    }
            return body.model_dump(exclude_none=True), before
        actor.require("drafts:write", admin=True)
        if kind == "album_metadata":
            return self.review_album_metadata(repository, payload)
        expected = {"track_id", "metadata_version", "overrides"}
        if set(payload) != expected:
            issues = [
                {"field": f"payload.{key}", "type": "missing", "message": "Field required"}
                for key in sorted(expected - set(payload))
            ] + [
                {
                    "field": f"payload.{key}",
                    "type": "extra_forbidden",
                    "message": "Extra inputs are not permitted",
                }
                for key in sorted(set(payload) - expected)
            ]
            raise AgentInputError.from_issues(issues)
        body = validate(
            MetadataUpdate,
            {"version": payload["metadata_version"], "overrides": payload["overrides"]},
        )
        record = MetadataEditor(repository).read(payload["track_id"])
        if record["version"] != body.version:
            raise HTTPException(409, "metadata_version_conflict")
        from wildstring.album_release_locks import ALBUM_FIELDS
        from wildstring.album_release_locks import read as read_release_lock

        with self.database.connect() as connection:
            row = connection.execute(
                "SELECT album_id FROM tracks WHERE id=? AND library_id=?",
                (payload["track_id"], self.library_id),
            ).fetchone()
            if row and read_release_lock(connection, self.library_id, row["album_id"]):
                if ALBUM_FIELDS.intersection(body.overrides.model_fields_set):
                    raise HTTPException(409, "album_release_lock_requires_source")
        return {
            "track_id": payload["track_id"],
            "metadata_version": body.version,
            "overrides": body.overrides.model_dump(exclude_unset=True),
        }, record["effective"]

    @staticmethod
    def _creation_fingerprint(kind, library_id, title, payload):
        return digest(
            json.dumps([kind, library_id, title, payload], sort_keys=True, separators=(",", ":"))
        )

    def _existing_creation_draft(self, actor, creation_key, fingerprint, connection):
        row = connection.execute(
            "SELECT * FROM agent_drafts WHERE user_id=? AND creation_key=?",
            (actor.user_id, creation_key),
        ).fetchone()
        if row is None:
            return None
        existing = row["creation_fingerprint"]
        # Older rows contain only the normalized draft, which may have been edited.
        if existing is None and row["version"] == 1:
            existing = self._creation_fingerprint(
                row["kind"],
                None if row["kind"] in BOOK_DRAFTS else row["library_id"],
                row["title"],
                json.loads(row["payload"]),
            )
        if existing != fingerprint:
            raise HTTPException(409, "draft_idempotency_conflict")
        return self.draft(actor, row["id"], connection)

    def create_draft(
        self,
        actor,
        body,
        trace_id=None,
        *,
        auto_apply=True,
        application_key=None,
        notify_pending=True,
        cover_preview=False,
        rule_version=None,
    ):
        actor.require("drafts:write")
        creation_key = body.idempotency_key
        if body.kind in REVIEWS and not body.evidence:
            raise input_error("evidence", "missing", "Review requires evidence")
        library_id = None if body.kind in NON_MUSIC_DRAFTS else self.library_id
        fingerprint = self._creation_fingerprint(body.kind, library_id, body.title, body.payload)
        if creation_key:
            with self.database.connect() as connection:
                existing = self._existing_creation_draft(
                    actor, creation_key, fingerprint, connection
                )
                if existing is not None:
                    return existing
        if body.kind == "cover" and set(body.payload) - {
            "suggestion_id",
            "metadata_version",
            "source_track_id",
            "source_metadata_version",
            "targets",
        }:
            raise HTTPException(422, "cover_snapshot_server_owned")
        if body.kind == "metadata_batch" and "cover_snapshot" in body.payload:
            raise HTTPException(422, "cover_snapshot_server_owned")
        try:
            payload, before = self.check_draft_payload(actor, body.kind, body.payload)
        except HTTPException as exc:
            if creation_key and exc.status_code == 409:
                with self.database.connect() as connection:
                    existing = self._existing_creation_draft(
                        actor, creation_key, fingerprint, connection
                    )
                    if existing is not None:
                        return existing
            raise
        from wildstring.diagnostics import trace_id as current_trace

        identity, trace_id = uuid4().hex, trace_id or current_trace()
        if body.kind in BOOK_DRAFTS:
            library_id = before["library_id"]
        if body.kind not in NON_MUSIC_DRAFTS | {"playlist"} and library_id is None:
            raise HTTPException(409, "music_library_required")
        with self.database.connect(write=True) as connection:
            connection.execute("BEGIN IMMEDIATE")
            if body.kind in REVIEWS | {"book_rule"}:
                self.check_application_actor(actor, connection)
            if body.kind == "book_rule":
                library = agent_book_curation.rule_library(connection, actor, library_id)
                if library["version"] != payload["version"] or (
                    rule_version is not None and library["version"] != rule_version
                ):
                    if creation_key:
                        existing = self._existing_creation_draft(
                            actor, creation_key, fingerprint, connection
                        )
                        if existing is not None:
                            return existing
                    raise HTTPException(409, "book_rule_preview_stale")
            try:
                connection.execute(
                    "INSERT INTO agent_drafts(id,user_id,library_id,kind,title,payload,evidence,before_values,created_at,updated_at,trace_id,idempotency_key,creation_key,creation_fingerprint,status) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                    (
                        identity,
                        actor.user_id,
                        library_id,
                        body.kind,
                        body.title,
                        encoded(payload),
                        encoded([e.model_dump() for e in body.evidence]),
                        encoded(before),
                        now(),
                        now(),
                        trace_id,
                        application_key,
                        creation_key,
                        fingerprint,
                        "preview" if cover_preview else "pending",
                    ),
                )
            except sqlite3.IntegrityError:
                connection.rollback()
                if creation_key:
                    existing = self._existing_creation_draft(
                        actor, creation_key, fingerprint, connection
                    )
                    if existing is not None:
                        return existing
                raise
        result = (
            self.maybe_apply_created_draft(actor, identity)
            if auto_apply and not cover_preview
            else self.draft(actor, identity)
        )
        if result["status"] == "pending" and notify_pending:
            with self.database.connect(write=True) as connection:
                connection.execute("BEGIN IMMEDIATE")
                if self.draft(actor, identity, connection)["status"] == "pending":
                    self.emit(
                        connection,
                        actor.user_id,
                        "draft.pending",
                        f"draft:{identity}:1",
                        "草案待确认",
                        body.title,
                        draft_id=identity,
                        trace_id=trace_id,
                    )
        return result

    def draft(self, actor, identity, connection=None):
        if connection is None:
            with self.database.connect() as connection:
                return self.draft(actor, identity, connection)
        row = connection.execute(
            "SELECT * FROM agent_drafts WHERE id=? AND user_id=? AND (kind IN ('book_transcript_review','book_curation','book_curation_batch','book_rule','podcast_transcript_review') OR (kind='playlist' AND library_id IS NULL) OR library_id=?)",
            (identity, actor.user_id, self.repository.library_id()),
        ).fetchone()
        if row is None or (row["status"] == "preview" and actor.credential_id):
            raise HTTPException(404, "draft_not_found")
        if row["kind"] == agent_book_transcript.KIND:
            actor.require("books:review")
        if row["kind"] == LYRICS_REVISION:
            actor.require("lyrics:review")
        if row["kind"] == TRANSCRIPT_REVIEW:
            agent_podcast_review.require_manager(connection, actor)
        elif row["kind"] == "book_rule":
            agent_book_curation.rule_library(connection, actor, row["library_id"])
        elif row["kind"] in {agent_book_transcript.KIND, "book_curation", "book_curation_batch"}:
            agent_book_curation.require_curation_draft_access(connection, actor, row)
        return self.draft_public(row, actor)

    @staticmethod
    def draft_public(row, actor):
        from wildstring.permissions import scopes_for

        keys = set(row.keys())
        result = {
            key: row[key]
            for key in row.keys()
            if key
            not in {
                "user_id",
                "library_id",
                "approved_by",
                "before_values",
                "revert_values",
                "idempotency_key",
                "creation_key",
                "creation_fingerprint",
            }
        }
        for key in ("payload", "evidence", "result"):
            result[key] = json.loads(result[key]) if result[key] else None
        result["before"] = json.loads(row["before_values"])
        if result["kind"] in PREVIEW_REQUIRED:
            result["preview_digest"] = digest(encoded(result["payload"]))
        if result["kind"] in {"book_curation", "book_curation_batch"} and (
            "books:manage_libraries" not in scopes_for(actor)
        ):
            before = result["before"]
            payload = result["payload"]
            batch = result["kind"] == "book_curation_batch"
            for snapshot in before["items"] if batch else [before]:
                for item in snapshot.get("skipped_files", []):
                    item.pop("cleaned_preview", None)
            for change in payload["items"] if batch else [payload]:
                for item in change.get("skipped_files", []):
                    if item["action"] == "absorb_description":
                        # Stored drafts do not distinguish overrides from copied previews.
                        item.pop("description", None)
        revert_values_raw = row["revert_values"] if "revert_values" in keys else None
        has_snapshot = bool(revert_values_raw)
        result["revertible"] = bool(row["status"] == "applied" and has_snapshot)
        result["mcp_revertible"] = Core._is_mcp_revertible(
            row["kind"],
            row["status"],
            has_snapshot,
            row["updated_at"],
            revert_values_raw=revert_values_raw,
        )
        result.setdefault("reverted_at", None)
        return result

    @staticmethod
    def _is_mcp_revertible(
        kind: str,
        status: str,
        has_snapshot: bool,
        updated_at: str | None,
        *,
        applied_at: str | None = None,
        revert_values_raw: str | None = None,
    ) -> bool:
        from datetime import UTC, datetime

        from wildstring.agent_revert import MCP_REVERT_WINDOW, MCP_REVERTIBLE_KINDS, _parse_iso

        if status != "applied" or not has_snapshot or kind not in MCP_REVERTIBLE_KINDS:
            return False
        stamp = applied_at
        if stamp is None and revert_values_raw:
            try:
                snapshot = json.loads(revert_values_raw)
            except (ValueError, TypeError):
                snapshot = None
            if isinstance(snapshot, dict):
                stamp = snapshot.get("applied_at")
        parsed = _parse_iso(stamp or updated_at)
        return parsed is not None and datetime.now(UTC) - parsed <= MCP_REVERT_WINDOW

    @staticmethod
    def draft_result_summary(result):
        if not isinstance(result, dict):
            return result
        omitted = {
            "track_ids",
            "metadata_versions",
            "versions",
            "book_ids",
            "library_ids",
            "superseded_draft_ids",
            "rules",
        }
        summary = {key: value for key, value in result.items() if key not in omitted}
        track_ids = result.get("track_ids")
        metadata_versions = result.get("metadata_versions")
        versions = result.get("versions")
        if isinstance(track_ids, list):
            summary["track_count"] = len(track_ids)
        elif isinstance(metadata_versions, dict):
            summary["track_count"] = len(metadata_versions)
        elif isinstance(versions, dict):
            summary["track_count"] = len(versions)
        if isinstance(result.get("book_ids"), list):
            summary["book_count"] = len(result["book_ids"])
        if isinstance(result.get("library_ids"), list):
            summary["library_count"] = len(result["library_ids"])
        if isinstance(result.get("superseded_draft_ids"), list):
            summary["superseded_count"] = len(result["superseded_draft_ids"])
        return summary

    @staticmethod
    def draft_tool_summary(draft: dict) -> dict:
        summary = {
            "id": draft["id"],
            "kind": draft["kind"],
            "title": draft["title"],
            "status": draft["status"],
            "version": draft["version"],
            "approved_version": draft.get("approved_version"),
            "created_at": draft["created_at"],
            "updated_at": draft["updated_at"],
            "trace_id": draft["trace_id"],
            "result": Core.draft_result_summary(draft.get("result")),
            "revertible": bool(draft.get("revertible", False)),
            "mcp_revertible": bool(draft.get("mcp_revertible", False)),
            "reverted_at": draft.get("reverted_at"),
        }
        if "preview_digest" in draft:
            summary["preview_digest"] = draft["preview_digest"]
        if draft["status"] in {"pending", "approved"}:
            kind, payload = draft["kind"], draft["payload"]
            if kind == "metadata_batch" and "cover" in draft["before"]:
                metadata_ids = {item["track_id"] for item in payload["items"]}
                cover_ids = {item["track_id"] for item in draft["before"]["cover"]["items"]}
                summary["track_count"] = len(metadata_ids | cover_ids)
            elif kind in {"metadata_batch", "lyrics_batch"}:
                summary["track_count"] = len(payload["items"])
            elif kind == "cover" and "targets" in payload:
                summary["track_count"] = len(payload["targets"])
            elif kind == "playlist" and "track_ids" in payload:
                summary["track_count"] = len(payload["track_ids"])
            elif kind == "book_curation_batch":
                summary["book_count"] = len(payload["items"])
            elif kind == LYRICS_REVISION:
                summary.update(track_id=payload["track_id"], patch_count=len(payload["patches"]))
            elif kind == agent_book_transcript.KIND:
                summary.update(
                    book_id=payload["book_id"],
                    chapter_index=payload["chapter_index"],
                    patch_count=len(payload["patches"]),
                )
            elif kind == TRANSCRIPT_REVIEW:
                summary.update(
                    episode_id=payload["episode_id"],
                    review_scope=payload["review_scope"],
                    patch_count=len(payload["patches"]),
                    alias_count=len(payload["speaker_aliases"]),
                )
        return summary

    @staticmethod
    def draft_summary(row):
        keys = set(row.keys())
        has_snapshot = (
            bool(row["has_revert_snapshot"])
            if "has_revert_snapshot" in keys
            else ("revert_values" in keys and bool(row["revert_values"]))
        )
        revert_applied_at = row["revert_applied_at"] if "revert_applied_at" in keys else None
        summary = {
            "id": row["id"],
            "kind": row["kind"],
            "title": row["title"],
            "status": row["status"],
            "version": row["version"],
            "approved_version": row["approved_version"],
            "created_at": row["created_at"],
            "updated_at": row["updated_at"],
            "trace_id": row["trace_id"],
            "result": Core.draft_result_summary(json.loads(row["result"]))
            if row["result"]
            else None,
            "revertible": bool(row["status"] == "applied" and has_snapshot),
            "mcp_revertible": Core._is_mcp_revertible(
                row["kind"],
                row["status"],
                has_snapshot,
                row["updated_at"],
                applied_at=revert_applied_at,
                revert_values_raw=row["revert_values"] if "revert_values" in keys else None,
            ),
            "reverted_at": row["reverted_at"] if "reverted_at" in keys else None,
        }
        for count in ("track_count", "book_count", "patch_count", "alias_count"):
            if count in keys and row[count] is not None:
                summary[count] = row[count]
        return summary

    def drafts(self, actor, limit=50, offset=0, status=None, *, summary=False):
        from wildstring.library.scope import current_library, visible_libraries
        from wildstring.permissions import scopes_for

        context = current_library.get()
        scope_user_id = context.user_id if context else self.database.user_id
        books_readable = int("books:read" in scopes_for(actor))
        visible = """ FROM agent_drafts WHERE user_id=? AND (
            (kind IN ('book_transcript_review','book_curation','book_curation_batch') AND ?=1 AND (kind!='book_transcript_review' OR ?=1) AND
                COALESCE(json_array_length(CASE WHEN agent_drafts.library_id IS NULL
                    THEN json_extract(agent_drafts.before_values,'$.library_ids')
                    ELSE json_array(agent_drafts.library_id) END), 0) > 0
                AND NOT EXISTS (
                    SELECT 1 FROM json_each(CASE WHEN agent_drafts.library_id IS NULL
                        THEN json_extract(agent_drafts.before_values,'$.library_ids')
                        ELSE json_array(agent_drafts.library_id) END) AS target
                    WHERE NOT EXISTS (
                        SELECT 1 FROM book_libraries l
                        WHERE l.id=target.value AND (?='owner' OR l.default_access='all' OR EXISTS (
                            SELECT 1 FROM book_library_access a
                            WHERE a.user_id=agent_drafts.user_id AND a.library_id=l.id
                        ))
                    )
                ))
            OR (kind='book_rule' AND ? IN ('owner','librarian') AND EXISTS (
                SELECT 1 FROM book_libraries l WHERE l.id=agent_drafts.library_id AND
                (?='owner' OR l.default_access='all' OR EXISTS (SELECT 1 FROM book_library_access a
                WHERE a.library_id=l.id AND a.user_id=agent_drafts.user_id))))
            OR (kind='playlist' AND library_id IS NULL)
            OR (kind='podcast_transcript_review' AND ?=1)
            OR (kind NOT IN ('book_transcript_review','book_curation','book_curation_batch','book_rule','podcast_transcript_review')
                AND (kind!='lyrics_revision' OR ?=1)
                AND library_id IN (SELECT value FROM json_each(?))))
            AND status!='preview' AND (? IS NULL OR status=? OR (?='history'
            AND status IN ('approved','applied','rejected','reverted')))"""
        columns = (
            "id,kind,title,status,version,approved_version,created_at,updated_at,"
            "trace_id,result,reverted_at,(revert_values IS NOT NULL) AS has_revert_snapshot,"
            "json_extract(revert_values,'$.applied_at') AS revert_applied_at,"
            """CASE WHEN status IN ('pending','approved') THEN
                CASE
                  WHEN kind='metadata_batch' AND json_type(before_values,'$.cover.items')='array'
                  THEN (SELECT count(*) FROM (
                      SELECT json_extract(value,'$.track_id') FROM json_each(payload,'$.items')
                      UNION
                      SELECT json_extract(value,'$.track_id') FROM json_each(before_values,'$.cover.items')
                  ))
                  WHEN kind IN ('metadata_batch','lyrics_batch') THEN json_array_length(payload,'$.items')
                  WHEN kind='cover' THEN json_array_length(payload,'$.targets')
                  WHEN kind='playlist' THEN json_array_length(payload,'$.track_ids')
                END
            END AS track_count,
            CASE WHEN status IN ('pending','approved') AND kind='book_curation_batch'
                 THEN json_array_length(payload,'$.items') END AS book_count,
            CASE WHEN kind IN ('book_transcript_review','podcast_transcript_review','lyrics_revision')
                 THEN json_array_length(payload,'$.patches') END AS patch_count,
            CASE WHEN kind='podcast_transcript_review'
                 THEN json_array_length(payload,'$.speaker_aliases') END AS alias_count"""
            if summary
            else "*"
        )
        with self.database.connect(scoped=False) as connection:
            visible_json = json.dumps(sorted(visible_libraries(connection, scope_user_id)))
            params = (
                actor.user_id,
                books_readable,
                int("books:review" in actor.scopes),
                actor.profile,
                actor.profile,
                actor.profile,
                int("library:manage" in actor.scopes),
                int("lyrics:review" in actor.scopes),
                visible_json,
                status,
                status,
                status,
            )
            rows = connection.execute(
                f"SELECT {columns}"
                + visible
                + """ ORDER BY CASE WHEN status IN ('pending','approved')
                THEN 0 ELSE 1 END,updated_at DESC,id DESC LIMIT ? OFFSET ?""",
                (*params, limit, offset),
            ).fetchall()
            total = connection.execute("SELECT count(*)" + visible, params).fetchone()[0]
            items = [
                self.draft_summary(row) if summary else self.draft_public(row, actor)
                for row in rows
            ]
        return {"items": items, "total": total, "limit": limit, "offset": offset}

    def patch_draft(self, actor, identity, body):
        actor.require("drafts:write")
        existing = self.draft(actor, identity)
        if (
            existing["kind"] == "cover"
            and body.payload is not None
            and set(body.payload)
            - {
                "suggestion_id",
                "metadata_version",
                "source_track_id",
                "source_metadata_version",
                "targets",
            }
            and body.payload != existing["payload"]
        ):
            raise HTTPException(422, "cover_snapshot_server_owned")
        if (
            existing["kind"] == "metadata_batch"
            and body.payload is not None
            and "cover_snapshot" in body.payload
            and body.payload != existing["payload"]
        ):
            raise HTTPException(422, "cover_snapshot_server_owned")
        proposal = body.payload if body.payload is not None else existing["payload"]
        if existing["kind"] in REVIEWS and body.evidence == []:
            raise input_error("evidence", "missing", "Review requires evidence")
        if existing["kind"] == "book_rule":
            if proposal.get("library_id") != existing["payload"]["library_id"]:
                raise HTTPException(422, "book_rule_library_mismatch")
            proposal = {
                key: value
                for key, value in proposal.items()
                if key not in {"base_rules", "version", "preview", "preview_digest"}
            }
        payload, before = self.check_draft_payload(actor, existing["kind"], proposal)
        with self.database.connect(write=True) as connection:
            connection.execute("BEGIN IMMEDIATE")
            existing = self.draft(actor, identity, connection)
            if existing["kind"] == "book_rule":
                library = agent_book_curation.rule_library(connection, actor, payload["library_id"])
                if library["version"] != payload["version"]:
                    raise HTTPException(409, "book_rule_preview_stale")
            if (
                existing["status"] in {"applied", "reverted", "preview"}
                or existing["version"] != body.version
            ):
                raise HTTPException(409, "draft_version_conflict")
            connection.execute(
                "UPDATE agent_drafts SET payload=?,before_values=?,library_id=CASE WHEN kind IN ('book_transcript_review','book_curation','book_curation_batch','book_rule') THEN ? ELSE library_id END,title=?,evidence=?,version=version+1,status='pending',approved_version=NULL,approved_by=NULL,result=NULL,updated_at=? WHERE id=?",
                (
                    encoded(payload),
                    encoded(before),
                    before.get("library_id"),
                    body.title if body.title is not None else existing["title"],
                    encoded([e.model_dump() for e in body.evidence])
                    if body.evidence is not None
                    else encoded(existing["evidence"]),
                    now(),
                    identity,
                ),
            )
        return self.draft(actor, identity)

    def approve_draft(self, actor, identity, version, *, reject=False, preview_digest=None):
        actor.require("drafts:write")
        with self.database.connect(write=True) as connection:
            connection.execute("BEGIN IMMEDIATE")
            record = self.draft(actor, identity, connection)
            if record["kind"] in BOOK_DRAFTS:
                self.check_application_actor(actor, connection)
                needs_management = record["kind"] == "book_rule"
                if not reject and not needs_management:
                    payload = record["payload"]
                    changes = (
                        payload["items"] if record["kind"] == "book_curation_batch" else [payload]
                    )
                    needs_management = any(item.get("skipped_files") for item in changes)
                agent_book_curation.book_user(
                    actor,
                    "books:manage_libraries" if needs_management else "books:write",
                )
            elif record["kind"] == LYRICS_REVISION:
                self.check_application_actor(actor, connection)
                if not reject:
                    if actor.credential_id:
                        raise HTTPException(403, "draft_approval_required")
                    agent_lyrics_review.check_current(self.repository_for(actor), record["payload"])
            elif record["kind"] == TRANSCRIPT_REVIEW:
                self.check_application_actor(actor, connection)
                if not reject:
                    agent_podcast_review.require_current_version(connection, record["payload"])
            elif record["kind"] != "playlist" and actor.profile != "owner":
                raise HTTPException(403, "admin_required")
            if (
                not reject
                and record["kind"] in PREVIEW_REQUIRED
                and preview_digest != record["preview_digest"]
            ):
                raise HTTPException(409, "draft_preview_required")
            if record["version"] != version or record["status"] in {
                "applied",
                "reverted",
                "preview",
            }:
                raise HTTPException(409, "draft_version_conflict")
            stamp = now()
            connection.execute(
                "UPDATE agent_drafts SET status=?,approved_version=?,approved_by=?,updated_at=? WHERE id=?",
                (
                    "rejected" if reject else "approved",
                    None if reject else version,
                    None if reject else actor.user_id,
                    stamp,
                    identity,
                ),
            )
            if reject:
                self.settle_draft_notifications(connection, identity, stamp=stamp)
        return self.draft(actor, identity)

    def apply_draft(self, actor, identity, body, *, accept=False, via_tool=False):
        actor = self.refresh_actor(actor)
        actor.require("drafts:apply")
        existing = self.draft(actor, identity)
        if existing["kind"] == LYRICS_REVISION and (via_tool or actor.credential_id):
            raise HTTPException(403, "draft_apply_session_required")
        locked_version = existing["version"]
        lock = (
            agent_book_curation.write_lock(self, actor, existing)
            if existing["kind"] == "book_curation"
            else agent_book_curation.write_lock_batch(self, actor, existing)
            if existing["kind"] == "book_curation_batch"
            else agent_book_curation._books(self).write(
                existing["payload"]["library_id"], operation="book_rule"
            )
            if existing["kind"] == "book_rule"
            else nullcontext()
        )
        try:
            with lock, self.database.connect(write=True) as connection:
                connection.execute("BEGIN IMMEDIATE")
                self.check_application_actor(actor, connection)
                record = self.draft(actor, identity, connection)
                if (
                    record["kind"] not in NON_MUSIC_DRAFTS | {"playlist", LYRICS_REVISION}
                    and actor.profile != "owner"
                ):
                    raise HTTPException(403, "admin_required")
                raw = connection.execute(
                    "SELECT * FROM agent_drafts WHERE id=?", (identity,)
                ).fetchone()
                if record["status"] == "reverted":
                    raise HTTPException(409, "draft_already_reverted")
                if body.version != record["version"] or (
                    record["kind"] in BOOK_DRAFTS and raw["version"] != locked_version
                ):
                    raise HTTPException(409, "draft_version_conflict")
                if record["status"] == "applied":
                    if raw["idempotency_key"] != body.idempotency_key:
                        raise HTTPException(409, "draft_already_applied")
                    return record
                if (
                    record["kind"] == "book_rule"
                    and record["status"] == "rejected"
                    and (record["result"] or {}).get("reason") == "book_rule_preview_stale"
                ):
                    raise HTTPException(409, "book_rule_preview_stale")
                automatic = not accept and self.automatic_application_allowed(
                    actor, record, connection
                )
                if accept or automatic:
                    if record["status"] not in {"pending", "approved"} and not (
                        accept and record["status"] == "preview"
                    ):
                        raise HTTPException(409, "draft_approval_required")
                    if (
                        accept
                        and record["kind"] in PREVIEW_REQUIRED
                        and body.preview_digest != record["preview_digest"]
                    ):
                        raise HTTPException(409, "draft_preview_required")
                    connection.execute(
                        "UPDATE agent_drafts SET status='approved',approved_version=?,approved_by=? WHERE id=?",
                        (record["version"], actor.user_id, identity),
                    )
                elif (
                    record["status"] != "approved"
                    or record["approved_version"] != record["version"]
                ):
                    raise HTTPException(409, "draft_approval_required")
                from wildstring import agent_revert

                payload = record["payload"]
                books = []
                revert_snapshot = None
                if record["kind"] == "playlist":
                    result, revert_snapshot = agent_revert.apply_playlist(
                        self, connection, actor, payload
                    )
                elif record["kind"] == "book_rule":
                    result = agent_book_curation.apply_rule(self, actor, connection, payload)
                elif record["kind"] == "book_curation":
                    result, book = agent_book_curation.apply(self, actor, connection, payload)
                    books = [book]
                elif record["kind"] == "book_curation_batch":
                    result, books = agent_book_curation.apply_batch(
                        self, actor, connection, payload
                    )
                elif record["kind"] == LYRICS_REVISION:
                    result, revert_snapshot = agent_lyrics_review.apply(
                        connection, self.repository_for(actor), actor.user_id, identity, payload
                    )
                elif record["kind"] == agent_book_transcript.KIND:
                    result, revert_snapshot = agent_book_transcript.apply(
                        connection, actor, payload
                    )
                elif record["kind"] == TRANSCRIPT_REVIEW:
                    result, revert_snapshot = agent_podcast_review.apply(connection, payload)
                elif record["kind"] == "album_metadata":
                    album_id = payload["album_id"]
                    saved = album_metadata.save(
                        connection,
                        raw["library_id"],
                        album_id,
                        payload["description"],
                        payload["metadata_version"],
                        user_id=actor.user_id,
                        source="agent_draft",
                        source_ref=identity,
                    )
                    result = {"album_id": album_id, "metadata_version": saved["version"]}
                    revert_snapshot = {
                        "kind": "album_metadata",
                        "album_id": album_id,
                        "before_description": record["before"]["description"],
                        "before_version": payload["metadata_version"],
                        "applied_version": saved["version"],
                    }
                    refresh_ids = album_metadata.track_ids(connection, raw["library_id"], album_id)
                elif record["kind"] in {"cover", "metadata_batch"}:
                    from wildstring.agent_curation import apply

                    result, revert_snapshot = agent_revert.apply_curation(
                        self, actor, connection, record["kind"], payload, apply, draft_id=identity
                    )
                elif record["kind"] in {"intake", "lyrics", "lyrics_batch"}:
                    from wildstring.agent_music_drafts import apply

                    if record["kind"] == "lyrics":
                        result, revert_snapshot = agent_revert.apply_lyrics(
                            self, actor, connection, payload, apply, draft_id=identity
                        )
                    elif record["kind"] == "lyrics_batch":
                        result, revert_snapshot = agent_revert.apply_lyrics_batch(
                            self, actor, connection, payload, apply, draft_id=identity
                        )
                    else:
                        result = apply(self, actor, connection, record["kind"], payload)
                else:
                    result, revert_snapshot = agent_revert.apply_metadata(
                        self, actor, connection, payload, draft_id=identity
                    )
                result["application_mode"] = "automatic" if automatic else "manual"
                if automatic:
                    result["policy_version"] = self.application_policy(actor, connection)["version"]
                object_ids = (
                    result.get("book_ids")
                    or result.get("track_ids")
                    or [
                        result.get("episode_id")
                        or result.get("book_id")
                        or result.get("album_id")
                        or result.get("playlist_id", result.get("track_id", result.get("item_id")))
                        or result.get("library_id")
                    ]
                )
                if books or record["kind"] == "book_rule":
                    superseded = agent_book_curation.retire_stale_drafts(
                        self,
                        connection,
                        actor.user_id,
                        identity,
                        books=books,
                        rule_library_id=result.get("library_id")
                        if record["kind"] == "book_rule"
                        else None,
                    )
                    if superseded:
                        result["superseded_draft_ids"] = superseded
                record_application(
                    self,
                    connection,
                    actor.user_id,
                    record,
                    object_ids,
                    result,
                    revert_snapshot,
                    idempotency_key=body.idempotency_key,
                    read=not automatic and not actor.credential_id,
                )
                for book in books:
                    agent_book_curation.export(self, connection, book)
        except sqlite3.IntegrityError:
            raise HTTPException(409, "agent_idempotency_conflict") from None
        if record["kind"] not in NON_MUSIC_DRAFTS | {"playlist", "intake"}:
            from wildstring.library.sidecar import refresh_music_tracks

            refresh_music_tracks(
                self.repository_for(actor),
                refresh_ids if record["kind"] == "album_metadata" else object_ids,
            )
        return self.draft(actor, identity)

    def revert_draft(self, actor, identity, version, *, via_mcp=False):
        from wildstring import agent_revert

        return agent_revert.revert_draft(self, actor, identity, version, via_mcp=via_mcp)

    def revert_drafts_batch(self, actor, draft_ids):
        from wildstring import agent_revert

        return agent_revert.revert_drafts_batch(self, actor, draft_ids)

    def apply_playlist(self, connection, actor, payload):
        body = validate(PlaylistPayload, payload)
        identity = body.playlist_id or uuid4().hex
        store = PlaylistStore(self.repository_for(actor))
        if body.operation == "patch":
            record = store._record(connection, identity, body.playlist_version, editable=True)
            if record["kind"] != "manual":
                raise HTTPException(409, "smart_playlist_tracks_readonly")
            adds = body.add_track_ids or []
            removes = body.remove_track_ids or []
            for track_id in (*adds, *removes):
                if (
                    connection.execute(
                        "SELECT 1 FROM tracks WHERE id=? AND library_visible(library_id) AND status='available'",
                        (track_id,),
                    ).fetchone()
                    is None
                ):
                    raise HTTPException(404, "track_not_found")
            old = connection.execute(
                "SELECT p.track_id,library_visible(t.library_id) AND t.status='available' AS visible "
                "FROM playlist_tracks p JOIN tracks t ON t.id=p.track_id "
                "WHERE p.playlist_id=? ORDER BY p.position",
                (identity,),
            ).fetchall()
            visible_existing = {row[0] for row in old if row[1]}
            remove_set = set(removes)
            if remove_set - visible_existing:
                raise HTTPException(404, "playlist_track_not_found")
            kept = [row[0] for row in old if not (row[1] and row[0] in remove_set)]
            kept_set = set(kept)
            track_ids = kept + [tid for tid in adds if tid not in kept_set]
            if len(track_ids) > 5000:
                raise HTTPException(422, "playlist_track_limit")
            new_name = body.name if body.name is not None else record["name"]
            connection.execute(
                "UPDATE playlists SET name=?,version=version+1,updated_at=? WHERE id=?",
                (new_name, now(), identity),
            )
            connection.execute("DELETE FROM playlist_tracks WHERE playlist_id=?", (identity,))
            connection.executemany(
                "INSERT INTO playlist_tracks VALUES (?,?,?)",
                [(identity, track_id, index) for index, track_id in enumerate(track_ids)],
            )
            return {"playlist_id": identity}
        track_ids = body.track_ids
        if body.playlist_id:
            record = store._record(connection, identity, body.playlist_version, editable=True)
            if record["kind"] != "manual":
                raise HTTPException(409, "smart_playlist_tracks_readonly")
            old = connection.execute(
                "SELECT p.track_id,library_visible(t.library_id) AND t.status='available' AS visible "
                "FROM playlist_tracks p JOIN tracks t ON t.id=p.track_id "
                "WHERE p.playlist_id=? ORDER BY p.position",
                (identity,),
            ).fetchall()
            replacements = iter(body.track_ids)
            track_ids = [row[0] if not row[1] else next(replacements, None) for row in old]
            track_ids = [track for track in track_ids if track is not None] + list(replacements)
        if len(track_ids) > 5000:
            raise HTTPException(422, "playlist_track_limit")
        for track_id in body.track_ids:
            if (
                connection.execute(
                    "SELECT 1 FROM tracks WHERE id=? AND library_visible(library_id) AND status='available'",
                    (track_id,),
                ).fetchone()
                is None
            ):
                raise HTTPException(404, "track_not_found")
        if body.playlist_id:
            connection.execute(
                "UPDATE playlists SET name=?,version=version+1,updated_at=? WHERE id=?",
                (body.name, now(), identity),
            )
            connection.execute("DELETE FROM playlist_tracks WHERE playlist_id=?", (identity,))
        else:
            connection.execute(
                "INSERT INTO playlists(id,library_id,name,kind,created_at,updated_at,user_id) VALUES (?,?,?,'manual',?,?,?)",
                (
                    identity,
                    None,
                    body.name,
                    now(),
                    now(),
                    actor.user_id,
                ),
            )
        connection.executemany(
            "INSERT INTO playlist_tracks VALUES (?,?,?)",
            [(identity, track_id, index) for index, track_id in enumerate(track_ids)],
        )
        return {"playlist_id": identity}

    def execute_tool(self, actor, name, arguments, *, request_authenticated=False):
        tool = tool_definition(name) if request_authenticated else None
        # Personal-library reads can initialize favorites. Network tools can fetch or cache data.
        if (
            tool is None
            or not tool["read_only"]
            or name in NETWORK_TOOLS
            or name in {"get_personal_library", "get_playlist"}
        ):
            actor = self.refresh_actor(actor)
        from wildstring.library.scope import actor_library_scope

        arguments = _check_arguments_dict(arguments)
        if name in BOOK_TOOLS:
            return agent_book_curation.execute(self, actor, name, arguments)
        if name in agent_podcast_review.DEFINITIONS:
            return agent_podcast_review.execute(self, actor, name, arguments)
        if name == "create_draft" and arguments.get("kind") in NON_MUSIC_DRAFTS:
            summary = arguments.get("summary", True)
            if not isinstance(summary, bool):
                raise input_error("summary", "bool_type", "Input should be a valid boolean")
            draft_args = {k: v for k, v in arguments.items() if k != "summary"}
            created = self.create_draft(actor, validate(DraftCreate, draft_args))
            return self.draft_tool_summary(created) if summary else created
        scoped_arguments = dict(arguments)
        library_id = scoped_arguments.pop("library_id", None)
        if library_id is not None and (
            not isinstance(library_id, str) or not 1 <= len(library_id) <= 128
        ):
            raise input_error(
                "library_id",
                "string_type" if not isinstance(library_id, str) else "value_error",
                "Input should be a string between 1 and 128 characters",
            )
        with actor_library_scope(
            self.database,
            actor,
            scoped_arguments,
            library_id=library_id,
            require_selection=name in LIBRARY_TARGET_REQUIRED,
        ):
            return self.execute_scoped_tool(actor, name, scoped_arguments)

    def execute_scoped_tool(self, actor, name, arguments):
        if name in MUSIC_TOOLS:
            from wildstring.agent_music_tools import execute

            arguments = _check_arguments_dict(arguments)
            return execute(self, actor, name, arguments)
        if name not in TOOLS:
            raise HTTPException(404, "agent_tool_not_found")
        _, scope, _, properties = TOOLS[name]
        actor.require(scope)
        arguments = _check_arguments_dict(arguments)
        extra_keys = sorted(set(arguments) - set(properties))
        if extra_keys:
            raise AgentInputError.from_issues(
                [
                    {
                        "field": key,
                        "type": "extra_forbidden",
                        "message": "Extra inputs are not permitted",
                    }
                    for key in extra_keys
                ]
            )
        required = REQUIRED_TOOL_FIELDS.get(name, ())
        missing_keys = sorted(set(required) - set(arguments))
        if missing_keys:
            raise AgentInputError.from_issues(
                [
                    {"field": key, "type": "missing", "message": "Field required"}
                    for key in missing_keys
                ]
            )
        for key, value in arguments.items():
            expected = properties[key]
            valid_type = (
                (isinstance(value, str) and len(value) <= 2048)
                if expected == "string"
                else (isinstance(value, int) and not isinstance(value, bool))
                if expected == "integer"
                else isinstance(value, bool)
                if expected == "boolean"
                else (isinstance(value, list) and len(value) <= 5000)
                if expected == "array"
                else isinstance(value, dict)
                if expected == "object"
                else False
            )
            if not valid_type:
                raise input_error(
                    key, f"{expected}_type", f"Input should be a valid {expected} within bounds"
                )
        repository = self.repository_for(actor)
        limit = arguments.get("limit", 50)
        offset = arguments.get("offset", 0)
        if not isinstance(limit, int) or isinstance(limit, bool) or not 1 <= limit <= 100:
            raise input_error(
                "limit",
                "less_than_equal"
                if isinstance(limit, int) and limit > 100
                else "greater_than_equal",
                "Input should be an integer between 1 and 100",
            )
        if not isinstance(offset, int) or isinstance(offset, bool) or not 0 <= offset <= 1000000:
            raise input_error(
                "offset",
                "value_error",
                "Input should be an integer between 0 and 1000000",
            )
        if name == "request_metadata_refresh":
            actor.require("library:read", admin=True)
            ids = arguments.get("track_ids")
            force = arguments.get("force", False)
            if not isinstance(ids, list) or not 1 <= len(ids) <= 100:
                raise input_error(
                    "track_ids",
                    "too_long" if isinstance(ids, list) and len(ids) > 100 else "value_error",
                    "track_ids must contain 1..100 track IDs",
                )
            if not isinstance(force, bool):
                raise input_error("force", "bool_type", "Input should be a valid boolean")
            for identity in ids:
                if not isinstance(identity, str) or repository.track(identity) is None:
                    raise HTTPException(404, "track_not_found")
            from wildstring.providers import Providers

            providers = getattr(self, "providers", None) or Providers(self.repository)
            return providers.enqueue(ids, force=force, track_batch=True)
        if name == "get_metadata_suggestions":
            actor.require("library:read", admin=True)
            identity = arguments.get("track_id")
            if not isinstance(identity, str) or repository.track(identity) is None:
                raise HTTPException(404, "track_not_found")
            from wildstring.agent_sources import evidence_url
            from wildstring.library.edits import FIELDS

            with self.database.connect() as connection:
                rows = connection.execute(
                    "SELECT id,provider,source_url,fields,metadata_version,status,created_at,match FROM metadata_suggestions WHERE track_id=? ORDER BY created_at DESC LIMIT 30",
                    (identity,),
                ).fetchall()
            result = []
            for row in rows:
                source_url = evidence_url(row["source_url"])
                fields = json.loads(row["fields"])
                result.append(
                    {
                        "id": row["id"],
                        "track_id": identity,
                        "provider": row["provider"],
                        "source_url": source_url,
                        "fields": {key: value for key, value in fields.items() if key in FIELDS},
                        "metadata_version": row["metadata_version"],
                        "status": row["status"],
                        "created_at": row["created_at"],
                        "match": json.loads(row["match"]),
                    }
                )
            return {"items": result, "total": len(result)}
        if name in DIAGNOSTIC_TOOLS:
            return execute_diagnostic(self, actor, name, arguments)
        if name.startswith("search_"):
            query = arguments.get("q", "")
            if not isinstance(query, str) or len(query) > 256:
                raise input_error("q", "string_type", "q must be a string up to 256 characters")
            filters: dict[str, object] = {}
            if name == "search_tracks" and "album_id" in arguments:
                album_id = arguments["album_id"]
                if not isinstance(album_id, str) or not 1 <= len(album_id) <= 128:
                    raise input_error(
                        "album_id",
                        "string_type",
                        "album_id must be a string between 1 and 128 characters",
                    )
                filters["album_id"] = album_id
            if name in {"search_tracks", "search_albums"}:
                if "artist_id" in arguments:
                    artist_id = arguments["artist_id"]
                    if not isinstance(artist_id, str) or not 1 <= len(artist_id) <= 128:
                        raise input_error(
                            "artist_id",
                            "string_type",
                            "artist_id must be a string between 1 and 128 characters",
                        )
                    filters["artist_id"] = artist_id
                for flag in ("missing_cover", "missing_release_date"):
                    if flag in arguments:
                        if not isinstance(arguments[flag], bool):
                            raise input_error(flag, "bool_type", "Input should be a valid boolean")
                        filters[flag] = arguments[flag]
            if name == "search_tracks":
                for key, length in TRACK_FILTER_LENGTHS.items():
                    if key in arguments:
                        value = arguments[key]
                        if not isinstance(value, str):
                            raise input_error(key, "string_type", "Input should be a valid string")
                        if len(value) > length:
                            raise input_error(key, "string_too_long", f"Maximum length is {length}")
                        filters[key] = value
                if "role" in arguments:
                    role = arguments["role"]
                    if role not in TRACK_SEARCH_ROLES:
                        raise input_error(
                            "role", "literal_error", "Expected " + ", ".join(TRACK_SEARCH_ROLES)
                        )
                    filters["role"] = role
            method = {
                "search_tracks": repository.tracks,
                "search_albums": repository.albums,
                "search_artists": repository.artists,
            }[name]
            result = method(q=query, limit=limit, offset=offset, **filters)
            if name == "search_tracks":
                result["items"] = [self.projection(track) for track in result["items"]]
            return result
        if name == "get_track":
            identity = arguments.get("track_id")
            if not isinstance(identity, str) or len(identity) > 128:
                raise input_error(
                    "track_id", "string_type", "track_id must be a string up to 128 characters"
                )
            return self.get_track(actor, identity)
        if name == "get_personal_library":
            kind = arguments.get("kind")
            if kind == "playlists":
                return PlaylistStore(repository).listing(limit=limit, offset=offset)
            tracks = repository.tracks(
                limit=limit,
                offset=offset,
                played_only=kind == "history",
                sort="last_played_at" if kind == "history" else "title",
            )
            if kind == "favorites":
                store = PlaylistStore(repository)
                store.ensure_default()
                favorites = next(
                    row for row in store.listing(limit=100)["items"] if row["kind"] == "favorites"
                )
                tracks = store.tracks(favorites["id"], limit=limit, offset=offset)
            elif kind != "history":
                raise input_error(
                    "kind",
                    "literal_error",
                    "Input should be 'playlists', 'favorites' or 'history'",
                )
            tracks["items"] = [self.projection(track) for track in tracks["items"]]
            return tracks
        if name == "inspect_library":
            return self.inspect(actor, arguments.get("track_ids"), limit)
        if name == "get_application_policy":
            actor.require("drafts:write")
            if arguments:
                raise AgentInputError.from_issues(
                    [
                        {
                            "field": key,
                            "type": "extra_forbidden",
                            "message": "Extra inputs are not permitted",
                        }
                        for key in sorted(arguments)
                    ]
                )
            return self.application_policy(actor)
        if name == "create_draft":
            summary = arguments.get("summary", True)
            draft_args = {k: v for k, v in arguments.items() if k != "summary"}
            created = self.create_draft(actor, validate(DraftCreate, draft_args))
            return self.draft_tool_summary(created) if summary else created
        if name == "get_draft":
            return self.draft(actor, arguments.get("draft_id"))
        if name == "apply_draft":
            from wildstring.agent_models import Apply

            identity = arguments["draft_id"]
            summary = arguments.get("summary", True)
            applied = self.apply_draft(
                actor,
                identity,
                validate(
                    Apply, {k: v for k, v in arguments.items() if k not in {"draft_id", "summary"}}
                ),
                via_tool=True,
            )
            return self.draft_tool_summary(applied) if summary else applied
        if name == "submit_inspection":
            from wildstring.agent_models import Inspection

            return self.submit_task(actor, validate(Inspection, arguments))
        if name == "cancel_task":
            return self.cancel_task(actor, arguments.get("task_id"))
        return self.notifications(actor, limit=limit, offset=offset)


class AgentPlatform(Core, Application, Review, Notifications, Automation, Assistant, Research):
    def __init__(self, repository, auth, transport=None):
        import threading

        from wildstring.agent_stream import RunEventBroker

        self.repository = repository
        self.database = repository.database
        self.auth = auth
        self.transport = transport
        self.run_events = RunEventBroker()
        self.book_curation_jobs = {}
        self.book_curation_jobs_lock = threading.Lock()
        self.chat_progress = {}
        self.chat_progress_lock = threading.Lock()
        self.diagnostics = None
        self.stop_event = threading.Event()
        self.wake = threading.Event()
        self.thread = None

    @property
    def library_id(self):
        return self.repository.library_id()

    def router(self):
        from wildstring.agent_routes import agent_router

        return agent_router(self)
