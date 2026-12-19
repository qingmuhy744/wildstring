"""Real server listening windows and aggregate-only shared-library popularity."""

import time
from typing import Literal

from wildstring.library.repository import now

Scope = Literal["personal", "community"]
Period = Literal["7d", "30d", "90d", "all"]
Metric = Literal["plays", "listened_ms"]


def statistics(repository, scope="personal", period="30d", *, use_browsing_scope=False):
    user = repository.database.user_id if scope == "personal" else None
    library_id = repository.library_id()
    library_selection = (use_browsing_scope, library_id, library_id)
    with repository.database.connect() as connection:
        if period == "all":
            rows = connection.execute(
                "SELECT s.track_id,sum(s.play_count) AS play_count,sum(s.listened_ms) AS listened_ms "
                "FROM user_track_state s JOIN tracks t ON t.id=s.track_id JOIN users u ON u.id=s.user_id "
                "WHERE (? OR t.library_id=?) AND library_selected(t.library_id, ?) "
                "AND t.status='available' AND u.enabled=1 AND (? IS NULL OR s.user_id=?) "
                "GROUP BY s.track_id HAVING sum(s.play_count)>0 OR sum(s.listened_ms)>0",
                (*library_selection, user, user),
            ).fetchall()
        else:
            cutoff = time.time() - {"7d": 7, "30d": 30, "90d": 90}[period] * 86400
            rows = connection.execute(
                "SELECT s.track_id,sum(s.counted) AS play_count,sum(s.reported_ms) AS listened_ms "
                "FROM listening_sessions s JOIN tracks t ON t.id=s.track_id JOIN users u ON u.id=s.user_id "
                "WHERE (? OR t.library_id=?) AND library_selected(t.library_id, ?) "
                "AND t.status='available' AND u.enabled=1 AND s.started_at>=? "
                "AND (? IS NULL OR s.user_id=?) GROUP BY s.track_id "
                "HAVING sum(s.counted)>0 OR sum(s.reported_ms)>0",
                (*library_selection, cutoff, user, user),
            ).fetchall()
    return {
        row["track_id"]: {"play_count": row["play_count"], "listened_ms": row["listened_ms"]}
        for row in rows
    }


def is_english_user(repository) -> bool:
    try:
        with repository.database.connect() as connection:
            row = connection.execute(
                "SELECT language FROM users WHERE id=?", (repository.database.user_id,)
            ).fetchone()
        return bool(row and row["language"] == "en")
    except Exception:
        return False


def rankings(repository, scope="personal", period="30d", metric="plays", limit=20, offset=0):
    stats = statistics(repository, scope, period, use_browsing_scope=scope == "personal")
    field = "play_count" if metric == "plays" else "listened_ms"
    identities = sorted(
        (key for key, values in stats.items() if values[field] > 0),
        key=lambda identity: (-stats[identity][field], -stats[identity]["listened_ms"], identity),
    )
    if is_english_user(repository):
        prefix = "Your " if scope == "personal" else "Library-wide "
        window = (
            "all-time listening stats"
            if period == "all"
            else f"listening in the last {period[:-1]} days"
        )
        reason = prefix + window
    else:
        reason = ("你的" if scope == "personal" else "曲库用户汇总的") + (
            "累计收听统计" if period == "all" else f"近{period[:-1]}天实际收听记录"
        )
    items = []
    for index, identity in enumerate(identities[offset : offset + limit], start=offset + 1):
        track = repository.track(identity)
        if track is not None:
            track.pop("path", None)
            items.append({"rank": index, "track": track, **stats[identity], "reason": reason})
    return {
        "items": items,
        "total": len(identities),
        "limit": limit,
        "offset": offset,
        "scope": scope,
        "period": period,
        "metric": metric,
        "generated_at": now(),
        "evidence": "all_time_aggregate" if period == "all" else "server_session_start_window",
    }
