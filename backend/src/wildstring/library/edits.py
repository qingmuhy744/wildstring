"""File observations and versioned overrides; never writes audio files."""

import json
import re
from pathlib import Path
from uuid import UUID

from fastapi import HTTPException
from pydantic import BaseModel, ConfigDict, Field, model_validator

from wildstring.library.albums import album_key
from wildstring.library.browsing import name_order, track_browse_keys
from wildstring.library.metadata import normalize
from wildstring.library.tag_fields import DETAIL_DEFAULTS, ROLE_FIELDS, valid_date

BASE_FIELDS = ("title", "artists", "album", "album_artists", "track_number", "disc_number")
FIELDS = (*BASE_FIELDS, *DETAIL_DEFAULTS)


def effective_search_text(fields):
    return normalize(
        " ".join(
            [
                fields["title"],
                *fields["artists"],
                fields["album"] or "",
                *fields["album_artists"],
                *[person for key in ROLE_FIELDS.values() for person in fields[key]],
                *fields["genres"],
                *fields["tags"],
            ]
        )
    )


def apply_effective(connection, track_id, *, origins=None):
    row = connection.execute(
        "SELECT t.library_id, t.path, t.album_id AS old_album_id, m.observed, m.overrides FROM tracks t "
        "JOIN track_metadata m ON m.track_id=t.id WHERE t.id=?",
        (track_id,),
    ).fetchone()
    fields = DETAIL_DEFAULTS | json.loads(row["observed"]) | json.loads(row["overrides"])
    fields["album_id"] = album_key(
        row["library_id"], row["path"], fields["album"], fields["album_artists"]
    )
    track_columns = {column[1] for column in connection.execute("PRAGMA table_info(tracks)")}
    if "title_sort" in track_columns:
        fields.update(
            track_browse_keys(
                fields["title"],
                fields.get("album") or "",
                fields["artists"],
                fields["album_artists"],
            )
        )
    old = row["old_album_id"]
    moved = old and old != fields["album_id"]
    if moved:
        from wildstring.album_release_locks import transfer

        transfer(connection, row["library_id"], old, fields["album_id"])
    fields["search_text"] = effective_search_text(fields)
    if "title" in json.loads(row["overrides"]):
        fields["title_source"] = "user"
    from wildstring.library.artists import artist_key

    connection.execute("DELETE FROM track_credits WHERE track_id=?", (track_id,))
    people_columns = {column[1] for column in connection.execute("PRAGMA table_info(people)")}
    people_have_sort = "name_sort" in people_columns
    for role, key in {"artist": "artists", "album_artist": "album_artists", **ROLE_FIELDS}.items():
        for position, person in enumerate(fields[key]):
            identity_key = artist_key(row["library_id"], person)
            normalized = normalize(person)
            if people_have_sort:
                group, sort_key = name_order(person)
                connection.execute(
                    """INSERT OR IGNORE INTO people
                    (id,library_id,name,normalized,name_sort,name_group) VALUES (?,?,?,?,?,?)""",
                    (identity_key, row["library_id"], person, normalized, sort_key, group),
                )
            else:
                connection.execute(
                    "INSERT OR IGNORE INTO people(id,library_id,name,normalized) VALUES (?,?,?,?)",
                    (identity_key, row["library_id"], person, normalized),
                )
            identity = connection.execute(
                "SELECT id FROM people WHERE library_id=? AND normalized=?",
                (row["library_id"], normalized),
            ).fetchone()[0]
            connection.execute(
                "INSERT OR IGNORE INTO track_credits(track_id,person_id,role,position,credited_name) VALUES (?,?,?,?,?)",
                (track_id, identity, role, position, person),
            )
    fields["extra"] = json.dumps({key: fields[key] for key in DETAIL_DEFAULTS}, ensure_ascii=False)
    for key in ("artists", "album_artists"):
        fields[key] = json.dumps(fields[key], ensure_ascii=False)
    fields["id"] = track_id
    if "title_sort" in track_columns:
        connection.execute(
            """UPDATE tracks SET title=:title, title_source=:title_source,
            artists=:artists, album=:album, album_artists=:album_artists,
            track_number=:track_number, disc_number=:disc_number, album_id=:album_id,
            search_text=:search_text, extra=:extra, title_sort=:title_sort,
            title_group=:title_group, album_sort=:album_sort, album_group=:album_group,
            album_artist_sort=:album_artist_sort, track_artist_sort=:track_artist_sort
            WHERE id=:id""",
            fields,
        )
    else:
        connection.execute(
            """UPDATE tracks SET title=:title, title_source=:title_source,
            artists=:artists, album=:album, album_artists=:album_artists,
            track_number=:track_number, disc_number=:disc_number, album_id=:album_id,
            search_text=:search_text,extra=:extra WHERE id=:id""",
            fields,
        )

        return  # Legacy schema 12 backfill predates album metadata.

    if moved:
        if origins is not None:
            origins.setdefault(track_id, old)
        else:
            from wildstring.library import album_metadata

            album_metadata.transfer(connection, row["library_id"], old, fields["album_id"])


def observe(connection, track_id, metadata, *, origins=None):
    observed = json.dumps(
        DETAIL_DEFAULTS
        | {key: metadata[key] for key in (*BASE_FIELDS, "title_source")}
        | metadata.get("details", {}),
        sort_keys=True,
        ensure_ascii=False,
    )
    previous = connection.execute(
        "SELECT observed FROM track_metadata WHERE track_id=?", (track_id,)
    ).fetchone()
    changed = previous is not None and json.loads(previous["observed"]) != json.loads(observed)
    connection.execute(
        """INSERT INTO track_metadata(track_id, observed) VALUES (?, ?)
        ON CONFLICT(track_id) DO UPDATE SET observed=excluded.observed,
        version=track_metadata.version + ?""",
        (track_id, observed, int(changed)),
    )
    apply_effective(connection, track_id, origins=origins)


class Overrides(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)
    title: str | None = Field(default=None, min_length=1, max_length=1000)
    artists: list[str] | None = Field(default=None, max_length=50)
    album: str | None = Field(default=None, max_length=1000)
    album_artists: list[str] | None = Field(default=None, max_length=50)
    track_number: int | None = Field(default=None, ge=1, le=99999)
    disc_number: int | None = Field(default=None, ge=1, le=99999)
    artist_credit: str | None = Field(default=None, max_length=1000)
    album_artist_credit: str | None = Field(default=None, max_length=1000)
    composers: list[str] | None = Field(default=None, max_length=50)
    lyricists: list[str] | None = Field(default=None, max_length=50)
    arrangers: list[str] | None = Field(default=None, max_length=50)
    vocalists: list[str] | None = Field(default=None, max_length=50)
    genres: list[str] | None = Field(default=None, max_length=50)
    tags: list[str] | None = Field(default=None, max_length=50)
    track_total: int | None = Field(default=None, ge=1, le=99999)
    disc_total: int | None = Field(default=None, ge=1, le=99999)
    release_date: str | None = None
    original_date: str | None = None
    label: str | None = Field(default=None, max_length=500)
    catalog_number: str | None = Field(default=None, max_length=500)
    external_ids: dict | None = Field(default=None, max_length=20)
    description: str | None = Field(default=None, max_length=4096)

    @model_validator(mode="before")
    @classmethod
    def sanitize_null_values(cls, data):
        if not isinstance(data, dict):
            return data
        clean = dict(data)
        if "genres" in clean and clean["genres"] is None:
            clean["genres"] = []
        if "tags" in clean and clean["tags"] is None:
            clean["tags"] = []
        if "description" in clean and clean["description"] is None:
            clean["description"] = ""
        return clean

    @model_validator(mode="after")
    def validate_values(self):
        for key in self.model_fields_set:
            value = getattr(self, key)
            if (
                key
                in (
                    "title",
                    "artists",
                    "album_artists",
                    "artist_credit",
                    "album_artist_credit",
                    "description",
                    "external_ids",
                    "tags",
                    "genres",
                    *ROLE_FIELDS.values(),
                )
                and value is None
            ):
                raise ValueError("Required metadata cannot be null")
            if (
                key in ("release_date", "original_date")
                and value is not None
                and valid_date(value) is None
            ):
                raise ValueError("Invalid date")
            if key == "external_ids" and value is not None:
                from wildstring.library.tag_fields import ID_TAGS

                if set(value) - set(ID_TAGS):
                    raise ValueError("Unknown external identity")
                for kind, identity in value.items():
                    names = identity if isinstance(identity, list) else [identity]
                    if (kind in {"artists", "album_artists", "works"}) != isinstance(
                        identity, list
                    ):
                        raise ValueError("Invalid external identity shape")
                    if len(names) > 50 or any(
                        not isinstance(name, str) or str(UUID(name)) != name.lower()
                        for name in names
                    ):
                        raise ValueError("Invalid external identity")
            if isinstance(value, str):
                if (
                    not value.strip()
                    and key not in {"artist_credit", "album_artist_credit", "description"}
                ) or "\x00" in value:
                    raise ValueError("Empty or invalid metadata")
                setattr(self, key, value.strip())
            if isinstance(value, list):
                if any(not text.strip() or len(text) > 1000 or "\x00" in text for text in value):
                    raise ValueError("Invalid artist value")
                setattr(self, key, list(dict.fromkeys(text.strip() for text in value)))
        return self


class MetadataUpdate(BaseModel):
    model_config = ConfigDict(extra="forbid")
    version: int = Field(ge=1, strict=True)
    overrides: Overrides


class MetadataEditor:
    def __init__(self, repository):
        self.repository = repository

    def read(self, track_id):
        with self.repository.database.connect() as connection:
            row = connection.execute(
                """SELECT m.*, t.path, t.album_id FROM track_metadata m
                JOIN tracks t ON t.id=m.track_id WHERE t.id=? AND t.library_id=?""",
                (track_id, self.repository.library_id()),
            ).fetchone()
            if row is None:
                raise HTTPException(404, "track_not_found")
            origins = {
                r[0]: r[1]
                for r in connection.execute(
                    "SELECT field,source FROM metadata_origins WHERE track_id=?", (track_id,)
                )
            }
            source_row = connection.execute(
                "SELECT source_path FROM imported_files WHERE target_root=? AND target_path=? LIMIT 1",
                (str(self.repository.root), row["path"]),
            ).fetchone()
        observed, overrides = (
            DETAIL_DEFAULTS | json.loads(row["observed"]),
            json.loads(row["overrides"]),
        )
        source_path = source_row["source_path"] if source_row else row["path"]
        source_stem = Path(source_path).stem
        clean_stem = (
            re.sub(r"^(?:(?:未编号|\d{1,3})[\s.\-_]+)", "", source_stem).strip() or source_stem
        )
        return {
            "track_id": track_id,
            "path": row["path"],
            "album_id": row["album_id"],
            "source_path": source_row["source_path"] if source_row else None,
            "source_filename": Path(source_path).name,
            "source_stem": clean_stem,
            "version": row["version"],
            "observed": observed,
            "overrides": overrides,
            "origins": origins,
            "effective": observed | overrides,
        }

    def save(self, track_id, body, *, user_id="admin", source="manual", source_ref=None):
        with self.repository.database.connect(write=True) as connection:
            connection.execute("BEGIN IMMEDIATE")
            self.save_in_transaction(
                connection,
                track_id,
                body,
                user_id=user_id,
                source=source,
                source_ref=source_ref,
            )
        return self.read(track_id)

    def save_in_transaction(
        self,
        connection,
        track_id,
        body,
        *,
        user_id="admin",
        source="manual",
        source_ref=None,
        merge=False,
        origins=None,
    ):
        """Validate and write under a caller-owned transaction (e.g. proposal application)."""
        from wildstring.library.edit_history import record_metadata_change

        library_id = self.repository.library_id(connection=connection)
        row = connection.execute(
            """SELECT m.version,m.overrides FROM track_metadata m JOIN tracks t
            ON t.id=m.track_id WHERE t.id=? AND t.library_id=?""",
            (track_id, library_id),
        ).fetchone()
        if row is None:
            raise HTTPException(404, "track_not_found")
        if row["version"] != body.version:
            raise HTTPException(409, "metadata_version_conflict")
        before = json.loads(row["overrides"])
        after = body.overrides.model_dump(exclude_unset=True)
        if merge:
            after = before | after
        record_metadata_change(
            connection,
            library_id=library_id,
            track_id=track_id,
            user_id=user_id,
            source=source,
            source_ref=source_ref,
            before_overrides=before,
            after_overrides=after,
            before_version=body.version,
            after_version=body.version + 1,
        )
        connection.execute(
            "UPDATE track_metadata SET overrides=?, version=version+1 WHERE track_id=?",
            (
                json.dumps(after, ensure_ascii=False),
                track_id,
            ),
        )
        for key in set(before) | set(after):
            if key not in after:
                connection.execute(
                    "DELETE FROM metadata_origins WHERE track_id=? AND field=?", (track_id, key)
                )
            elif key not in before or before[key] != after[key]:
                connection.execute(
                    "INSERT OR REPLACE INTO metadata_origins VALUES (?,?,?)",
                    (track_id, key, source),
                )
        apply_effective(connection, track_id, origins=origins)
