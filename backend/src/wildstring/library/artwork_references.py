"""Shared content-addressed music artwork across all libraries."""

import json
import os
import re
import stat
import time
from contextlib import suppress
from pathlib import Path

from wildstring.library.fs import open_parent_directory

ARTWORK_GRACE_SECONDS = 600


def referenced_artwork(
    connection, *, excluded_drafts=(), excluded_history=(), exported_tracks=(), library_id=None
) -> set[str]:
    """Return live keys, optionally projecting a cleanup plan or a completed sidecar export."""
    rows = connection.execute(
        """WITH drafts AS (
             SELECT payload, revert_values, status FROM agent_drafts
             WHERE kind IN ('cover','metadata_batch')
               AND (:library IS NULL OR library_id=:library)
               AND id NOT IN (SELECT value FROM json_each(:drafts))
               AND status IN ('pending','approved','preview','applied')
           ), history AS (
             SELECT before_snapshot,after_snapshot FROM edit_history
             WHERE object_kind='cover' AND (:library IS NULL OR library_id=:library)
               AND id NOT IN (SELECT value FROM json_each(:history))
           )
           SELECT a.filename FROM artwork_choices a JOIN tracks t ON t.id=a.track_id
             WHERE (:library IS NULL OR t.library_id=:library)
               AND (coalesce(a.source_url,'') NOT IN ('upload','wildstring-sidecar')
                    OR a.track_id NOT IN (SELECT value FROM json_each(:exported)))
           UNION
           SELECT coalesce(json_extract(payload,'$.image_sha256'),
                           json_extract(payload,'$.cover_snapshot.image_sha256'))
           FROM drafts WHERE status<>'applied'
           UNION
           SELECT json_extract(item.value,'$.filename')
           FROM drafts, json_each(coalesce(json_extract(revert_values,'$.targets'),
                                            json_extract(revert_values,'$.cover.targets'))) item
           WHERE status='applied'
           UNION
           SELECT json_extract(item.value,'$.filename') FROM history,
               json_each(before_snapshot,'$.tracks') item
           UNION
           SELECT json_extract(item.value,'$.filename') FROM history,
               json_each(after_snapshot,'$.tracks') item""",
        {
            "library": library_id,
            "drafts": json.dumps(list(excluded_drafts)),
            "history": json.dumps(list(excluded_history)),
            "exported": json.dumps(list(exported_tracks)),
        },
    )
    return {key for (key,) in rows if key and re.fullmatch(r"[0-9a-f]{64}", key)}


def cleanup_artwork(database, candidates: set[str], *, exported_tracks=()) -> None:
    """Remove only blobs whose last reference was released by this operation."""
    if not candidates:
        return
    with database.connect(scoped=False) as connection:
        protected = referenced_artwork(connection, exported_tracks=exported_tracks)
    root = database.path.parent
    cutoff = time.time() - ARTWORK_GRACE_SECONDS
    for key in candidates - protected:
        relative = Path("artwork") / key
        with suppress(OSError), open_parent_directory(root, relative) as descriptor:
            target = key if descriptor is not None else root / relative
            info = os.stat(target, dir_fd=descriptor, follow_symlinks=False)
            if stat.S_ISREG(info.st_mode) and info.st_mtime < cutoff:
                os.unlink(target, dir_fd=descriptor)
