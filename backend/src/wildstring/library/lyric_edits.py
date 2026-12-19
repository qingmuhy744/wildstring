"""Versioned lyric overrides shared by all players; never modifies music or sidecars."""

import hashlib
import json
import re
from contextlib import suppress

from fastapi import HTTPException
from pydantic import BaseModel, ConfigDict, Field, model_validator

from wildstring.library.assets import TrackAssets
from wildstring.library.lyrics import MAX_TEXT_BYTES, lyric_text, parse_lyrics, validate_lyrics_text

# Only send the sung part to an aligner or review client. A local LRC may
# carry its translations inside the same row, separated by newlines.
_CREDIT = re.compile(
    r"^(?:(?:作?词|作?曲|编曲|制作|出品|监制|录音|混音|母带|和声|合声|和音|配唱|"
    r"电?吉他|木吉他|电?贝斯|贝司|爵士?鼓|鼓手?|弦乐|键盘|钢琴|笛|箫|琵琶|古筝|二胡|唢呐|"
    r"打击乐|采样|合成器|企划|统筹|发行|版权|宣发|视觉|封面|文案|演唱|原唱|翻唱|人声|声乐|"
    r"OP|SP|Lyrics?|Composed|Arranged|Producer|Produced|Mixed|Mastered|Recorded|"
    r"Vocal|Music|Bass|Guitar|Drums?)[^:：]{0,48}[:：]|"
    r"[\[(【]?\s*(?:hook|verse|chorus|bridge|intro|outro|pre-?chorus|interlude|solo)"
    r"\s*(?:\d+\s*)?(?:[\])】]\s*)?[:：]?$|纯音乐[，,\s]*请欣赏$|instrumental$)",
    re.IGNORECASE,
)


def lyric_digest(value) -> str:
    return hashlib.sha256(
        json.dumps(value, sort_keys=True, ensure_ascii=False).encode()
    ).hexdigest()


def lyrics_snapshot(effective: dict) -> tuple[str, list[dict]]:
    digest = lyric_digest(effective)
    lines = []
    for index, line in enumerate(effective["lines"]):
        text = line["text"].partition("\n")[0].strip()
        lines.append(
            {
                "line_id": f"{digest[:16]}-{index + 1}",
                "text": text,
                "time_ms": line["time_ms"],
                "sung": any(c.isalpha() for c in text)
                and not _CREDIT.match(text)
                and not any(
                    marker in text for marker in ("工作室", "录音棚", "Copyright", "版权所有")
                ),
            }
        )
    return digest, lines


def portable_lyrics(effective: dict) -> dict:
    from wildstring.library.online_lyrics import build_portable_lyric_bundle

    return build_portable_lyric_bundle(
        effective, source_id=effective.get("source_id"), source_url=effective.get("source_url")
    )


class LyricsText(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)
    text: str | None = Field(max_length=MAX_TEXT_BYTES)

    @model_validator(mode="after")
    def bounded_lyrics(self):
        self.text = validate_lyrics_text(self.text)
        return self


class LyricsUpdate(LyricsText):
    version: int = Field(ge=1, strict=True)
    file_version: str = Field(pattern=r"^[0-9a-f]{64}$")


class LyricsEditor:
    def __init__(self, repository):
        self.repository = repository
        self.assets = TrackAssets(repository)

    def observed(self, track_id):
        record = self.repository.source(track_id)
        if record is None:
            raise HTTPException(404, "track_not_found")
        stable = {key: value for key, value in record.items() if key != "sha256"}
        lyrics = self.assets.lyrics(track_id, include_override=False)
        signature = json.dumps([stable, lyrics], sort_keys=True, ensure_ascii=False).encode()
        return lyrics, hashlib.sha256(signature).hexdigest()

    def read(self, track_id):
        with self.repository.database.connect() as connection:
            observed, file_version = self.observed(track_id)
            row = connection.execute(
                "SELECT * FROM track_lyrics WHERE track_id=?", (track_id,)
            ).fetchone()
        override = row["text"] if row else None
        effective = parse_lyrics(override, "user") if override is not None else observed
        resolved_candidate = False
        if row and row["selected_candidate"]:
            from wildstring.library.online_lyrics import selected_lyrics

            with self.repository.database.connect() as connection:
                candidate = selected_lyrics(connection, row["selected_candidate"])
                if candidate is not None:
                    effective = candidate
                    resolved_candidate = True
        if not resolved_candidate and row and row["portable_bundle"]:
            from wildstring.library.online_lyrics import display_lyrics

            with suppress(ValueError, KeyError, TypeError):
                effective = display_lyrics(json.loads(row["portable_bundle"]))
        return {
            "track_id": track_id,
            "version": row["version"] if row else 1,
            "file_version": file_version,
            "override": override,
            "selected_candidate": row["selected_candidate"] if row else None,
            "observed": observed,
            "observed_text": lyric_text(observed),
            "effective": effective,
            "source_digest": lyric_digest(effective),
            "text": override if override is not None else lyric_text(effective),
        }

    def preview(self, track_id, body):
        observed, _ = self.observed(track_id)
        return parse_lyrics(body.text, "user") if body.text is not None else observed

    def save(self, track_id, body, *, user_id="admin", source="manual", source_ref=None):
        from wildstring.library.edit_history import write_lyrics

        with self.repository.database.connect(write=True) as connection:
            connection.execute("BEGIN IMMEDIATE")
            _, signature = self.observed(track_id)
            row = connection.execute(
                "SELECT version, text, selected_candidate, portable_bundle FROM track_lyrics WHERE track_id=?",
                (track_id,),
            ).fetchone()
            current_ver = row["version"] if row else 1
            if signature != body.file_version or current_ver != body.version:
                raise HTTPException(409, "lyrics_version_conflict")

            keep_candidate = False
            keep_bundle = False
            if body.text is not None and row and row["selected_candidate"]:
                from wildstring.library.online_lyrics import selected_lyrics

                cand_lyrics = selected_lyrics(connection, row["selected_candidate"])
                if cand_lyrics and lyric_text(cand_lyrics) == body.text:
                    keep_candidate = True
            if body.text is not None and not keep_candidate and row and row["portable_bundle"]:
                with suppress(ValueError, KeyError, TypeError):
                    existing_bundle = json.loads(row["portable_bundle"])
                    if body.text == row["text"] or lyric_text(existing_bundle) == body.text:
                        keep_bundle = True

            write_lyrics(
                connection,
                library_id=self.repository.library_id(connection=connection),
                track_id=track_id,
                user_id=user_id,
                source=source,
                source_ref=source_ref,
                previous=row,
                version=body.version + 1,
                text=body.text,
                selected_candidate=row["selected_candidate"] if keep_candidate else None,
                portable_bundle=row["portable_bundle"] if keep_candidate or keep_bundle else None,
            )
        return self.read(track_id)
