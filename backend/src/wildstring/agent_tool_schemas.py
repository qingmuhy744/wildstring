"""Self-describing tool inputs; shared constraints mirror service validation."""

import json

from pydantic import BaseModel, ConfigDict, Field

from wildstring.agent_book_models import (
    BookCurationBatchPayload,
    BookCurationPayload,
    BookRuleProposal,
    BookTranscriptReview,
)
from wildstring.agent_common import TRACK_FILTER_LENGTHS, TRACK_SEARCH_ROLES
from wildstring.agent_curation_models import MetadataBatch
from wildstring.agent_models import AlbumMetadataPayload, Evidence, PlaylistPayload
from wildstring.agent_music_models import (
    IntakePayload,
    LyricsBatchPayload,
    LyricsPayload,
    LyricsRevision,
)
from wildstring.agent_podcast_review import KIND as TRANSCRIPT_REVIEW
from wildstring.agent_podcast_review import TranscriptReview
from wildstring.library.artwork import CoverProposal
from wildstring.library.edits import Overrides


class MetadataPayload(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)
    track_id: str = Field(min_length=1, max_length=128)
    metadata_version: int = Field(ge=1)
    overrides: Overrides


def compact_schema(model):
    """Skip generated display titles and null defaults, preserving validation rules."""
    schema = model.model_json_schema()
    pending = [schema]
    while pending:
        node = pending.pop()
        if isinstance(node, dict):
            if isinstance(node.get("title"), str):
                del node["title"]
            if node.get("default") is None:
                node.pop("default", None)
            pending.extend(node.values())
        elif isinstance(node, list):
            pending.extend(node)
    return schema


def describe(name, schema):
    properties = schema["properties"]
    for key, value in properties.items():
        if value["type"] == "string":
            value["maxLength"] = 2048
        if key.endswith("_id") and key != "trace_id":
            value.update(minLength=1, maxLength=128)
        if key == "limit":
            value.update(minimum=1, maximum=100, default=50)
        elif key == "offset":
            value.update(minimum=0, maximum=1000000, default=0)
        elif key == "q":
            value.update(maxLength=256, default="")
        elif key == "version":
            value.update(minimum=1)
        elif key == "max_tracks":
            value.update(minimum=1, maximum=5000, default=500)
        elif key == "max_calls":
            value.update(minimum=0, maximum=100, default=0)
        elif key == "use_ai":
            value.update(
                default=False,
                description="Explicitly opt in; requires an authorized background connection and call budget.",
            )
        elif key == "idempotency_key":
            value.update(minLength=8, maxLength=128, pattern=r"^[A-Za-z0-9_.:-]+$")
        elif key == "summary":
            value.update(
                default=True,
                description="默认 true，仅返回草案状态、计数摘要与 preview_digest（省略 payload/before/evidence）；传 false 返回完整草案。",
            )
        elif key == "rules":
            from wildstring.library.inspection import RULES

            value.update(maxItems=30, items={"type": "string", "enum": list(RULES)})
        elif key == "track_ids":
            value.update(maxItems=100 if name == "request_metadata_refresh" else 5000)
            value["items"].update(minLength=1, maxLength=128)
    if name == "search_tracks":
        for key, length in TRACK_FILTER_LENGTHS.items():
            properties[key].update(maxLength=length, description="规范化后精确匹配，空白不筛选。")
        properties["role"].update(
            enum=list(TRACK_SEARCH_ROLES), description="贡献角色；指定 artist_id 时限定该贡献者。"
        )
    elif name == "get_personal_library":
        properties["kind"]["enum"] = ["playlists", "favorites", "history"]
    elif name == "submit_inspection" and "scope" in properties:
        properties["scope"].update(enum=["recent", "library"], default="recent")
    if name == "create_draft":
        definitions = {}

        def model_schema(model):
            value = compact_schema(model)
            definitions.update(value.pop("$defs", {}))
            return value

        playlist = model_schema(PlaylistPayload)
        metadata = model_schema(MetadataPayload)
        cover_schema = model_schema(CoverProposal)
        cover_schema["oneOf"] = [
            {"required": ["suggestion_id", "metadata_version"]},
            {"required": ["source_track_id", "source_metadata_version", "targets"]},
        ]
        metadata_batch = model_schema(MetadataBatch)
        metadata_batch.get("properties", {}).pop("cover_snapshot", None)
        evidence = model_schema(Evidence)
        properties["kind"]["enum"] = [
            "playlist",
            "metadata",
            "intake",
            "lyrics",
            "lyrics_batch",
            "lyrics_revision",
            "cover",
            "metadata_batch",
            "album_metadata",
            "book_curation",
            "book_curation_batch",
            "book_transcript_review",
            "book_rule",
            TRANSCRIPT_REVIEW,
        ]
        properties["title"].update(minLength=1, maxLength=200)
        properties["evidence"] = {"type": "array", "maxItems": 20, "items": evidence}
        one_of_schemas = [
            {
                "properties": {"kind": {"const": kind}, "payload": payload},
                "required": ["kind", "payload"],
            }
            for kind, payload in (
                ("playlist", playlist),
                ("metadata", metadata),
                ("metadata_batch", metadata_batch),
                ("album_metadata", model_schema(AlbumMetadataPayload)),
                ("cover", cover_schema),
                ("intake", model_schema(IntakePayload)),
                ("lyrics", model_schema(LyricsPayload)),
                ("lyrics_batch", model_schema(LyricsBatchPayload)),
                ("book_curation", model_schema(BookCurationPayload)),
                ("book_rule", model_schema(BookRuleProposal)),
                ("book_curation_batch", model_schema(BookCurationBatchPayload)),
            )
        ]
        for kind, model in (
            (TRANSCRIPT_REVIEW, TranscriptReview),
            ("book_transcript_review", BookTranscriptReview),
            ("lyrics_revision", LyricsRevision),
        ):
            one_of_schemas.append(
                {
                    "properties": {
                        "kind": {"const": kind},
                        "payload": model_schema(model),
                        "evidence": {"minItems": 1},
                    },
                    "required": ["kind", "payload", "evidence"],
                }
            )
        if '"#/$defs/CoverSelection"' not in json.dumps(one_of_schemas):
            definitions.pop("CoverSelection", None)
        schema["oneOf"] = one_of_schemas
        if definitions:
            schema["$defs"] = definitions
    return schema
