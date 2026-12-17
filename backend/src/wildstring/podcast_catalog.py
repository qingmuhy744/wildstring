"""Per-show browsing. Select order and membership without materializing RSS descriptions."""

import json
import re
from sqlite3 import Connection, Row
from typing import Literal

from fastapi import HTTPException
from pydantic import BaseModel, Field

from wildstring.library.browsing import name_order
from wildstring.podcast_download_settings import date_value

SNIPPET_LENGTH = 160


class EpisodeBatch(BaseModel):
    episode_ids: list[str] = Field(min_length=1)


class EpisodeAction(EpisodeBatch):
    action: Literal["save", "release", "favorite", "unfavorite", "complete", "uncomplete"]
    versions: dict[str, int] = Field(default_factory=dict)
    device_id: str = Field(default="web", min_length=1, max_length=128)


class EpisodeSelection(BaseModel):
    scope: Literal["all", "downloaded", "saved"] = "all"
    filter: Literal["all", "unplayed", "favorited"] = "all"
    sort: Literal["pub_date", "episode_number", "duration", "title"] = "pub_date"
    order: Literal["asc", "desc"] = "desc"
    q: str = ""


class EpisodePageQuery(EpisodeSelection):
    after: str | None = None
    limit: int = Field(25, ge=1, le=100)


def episode_number(row: Row) -> int:
    if row["episode_number"] is not None:
        return row["episode_number"]
    match = re.search(r"#\s*(\d+)|第\s*(\d+)\s*期", row["title"])
    return int((match[1] or match[2])[:18]) if match else 0


def select_episodes(
    db: Connection,
    show: str,
    user: str,
    query: EpisodeSelection,
    *,
    after: str | None = None,
    limit: int | None = None,
) -> tuple[list[Row], int, int, Row | None]:
    term = query.q.strip().casefold()
    db.create_function("podcast_casefold", 1, str.casefold)
    rows = db.execute(
        """
        SELECT e.id,e.pub_date,e.episode_number,e.title,e.created_at,e.duration_seconds,
               e.download_status,COALESCE(pr.version,0) AS progress_version,pr.last_listened_at,COALESCE(pr.position_seconds,0) AS position_seconds,
               COALESCE(pr.completed,0) AS completed,COALESCE(r.manual,0) AS resource_saved,
               COALESCE(r.automatic,0) AS resource_automatic,c.episode_id IS NOT NULL AS resource_playback_cached,
               f.episode_id IS NOT NULL AS favorite,
               CASE WHEN :term='' THEN 1 ELSE instr(podcast_casefold(e.title),:term)
                    OR instr(podcast_casefold(e.description),:term) END AS matches
        FROM podcast_episodes e
        LEFT JOIN podcast_progress pr ON pr.episode_id=e.id AND pr.user_id=:user
        LEFT JOIN podcast_episode_favorites f ON f.episode_id=e.id AND f.user_id=:user
        LEFT JOIN podcast_resource_refs r ON r.episode_id=e.id AND r.user_id=:user
        LEFT JOIN podcast_playback_cache c ON c.episode_id=e.id AND c.user_id=:user
        WHERE e.podcast_id=:show
        """,
        {"user": user, "show": show, "term": term},
    ).fetchall()

    # A stable final key also covers identical dates, missing dates and tied episode numbers.
    rows.sort(
        key=lambda row: (
            date_value(row["pub_date"]) or 0,
            episode_number(row),
            row["created_at"],
            row["id"],
        ),
        reverse=True,
    )
    resume = max(
        (row for row in rows if not row["completed"] and row["position_seconds"]),
        key=lambda row: date_value(row["last_listened_at"]) or 0,
        default=None,
    )
    if not resume and rows:
        resume = next((row for row in rows if not row["completed"]), rows[0])

    if query.sort == "pub_date":
        if query.order == "asc":
            rows.reverse()
    else:
        order_key = {
            "episode_number": episode_number,
            "duration": lambda row: row["duration_seconds"],
            "title": lambda row: name_order(row["title"])[1],
        }[query.sort]
        rows.sort(key=order_key, reverse=query.order == "desc")

    # Locate the cursor before filtering. Marking the last visible episode completed or
    # removing its favorite must not skip the following episode.
    page = []
    count = saved_count = 0
    for row in rows:
        saved = (
            row["resource_saved"] or row["resource_automatic"] or row["resource_playback_cached"]
        )
        saved_count += saved
        if (
            row["matches"]
            and (
                query.scope == "all"
                or (query.scope == "downloaded" and row["download_status"] == "downloaded")
                or (query.scope == "saved" and saved)
            )
            and (
                query.filter == "all"
                or (query.filter == "unplayed" and not row["completed"])
                or (query.filter == "favorited" and row["favorite"])
            )
        ):
            count += 1
            if after is None and (limit is None or len(page) <= limit):
                page.append(row)
        if row["id"] == after:
            after = None
    if after is not None:
        raise HTTPException(422, "invalid_episode_cursor")

    return page, count, saved_count, resume


def episode_page(db: Connection, show: str, user: str, query: EpisodePageQuery) -> dict:
    page, count, saved_count, resume = select_episodes(
        db, show, user, query, after=query.after, limit=query.limit
    )
    next_cursor = None
    if len(page) > query.limit:
        page.pop()
        next_cursor = page[-1]["id"]
    selected = {row["id"]: row for row in page}
    if resume:
        selected[resume["id"]] = resume
    episodes = {}
    for detail in db.execute(
        """
        SELECT id,podcast_id,guid,substr(description,1,:length) AS description,
               length(description)>:length AS description_truncated,audio_url,season_number
        FROM podcast_episodes WHERE id IN (SELECT value FROM json_each(:ids))
        """,
        {"length": SNIPPET_LENGTH, "ids": json.dumps(list(selected))},
    ):
        item = selected[detail["id"]]
        episodes[item["id"]] = {**item, **detail, "loved": item["favorite"]}
    return {
        "episodes": [episodes[row["id"]] for row in page],
        "total": count,
        "saved_episodes": saved_count,
        "next_cursor": next_cursor,
        "resume_episode": episodes[resume["id"]] if resume else None,
    }
