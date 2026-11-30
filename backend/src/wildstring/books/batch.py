"""Request validation and per-item outcomes for bookshelf batches."""

import logging
import re
from typing import Annotated, Literal

from fastapi import HTTPException
from pydantic import AfterValidator, BaseModel, ConfigDict, Field, model_validator

from wildstring.books.metadata import Text

BatchIds = Annotated[
    list[Annotated[str, Field(min_length=1, max_length=100)]],
    Field(min_length=1, max_length=100),
    AfterValidator(lambda ids: list(dict.fromkeys(ids))),
]
Carrier = Literal["ebook", "audiobook"]
IntakeAction = Literal["ignore", "absorb_description", "import_ebook"]
BookAction = Literal[
    "metadata", "rescan", "remove_carrier", "delete", "mark_complete", "clear_progress"
]

BOOK_ACTION_SCOPES = {
    "metadata": "books:write",
    "rescan": "books:manage_libraries",
    "remove_carrier": "books:manage_libraries",
    "delete": "books:manage_libraries",
    "mark_complete": "personal:write",
    "clear_progress": "personal:write",
}


class BatchMetadata(BaseModel):
    model_config = ConfigDict(extra="forbid", str_strip_whitespace=True)
    authors: list[Text] | None = Field(default=None, max_length=64)
    narrators: list[Text] | None = Field(default=None, max_length=64)
    series_name: Text | None = None
    publisher: Text | None = None
    language: Text | None = None
    tags: list[Text] | None = Field(default=None, max_length=64)
    tags_mode: Literal["replace", "add", "remove"] = "replace"

    @model_validator(mode="after")
    def validate_fields(self):
        fields = self.model_fields_set
        if not fields - {"tags_mode"} or (self.tags_mode != "replace" and "tags" not in fields):
            raise ValueError("Provide at least one metadata field and tags when adding or removing")
        return self


class BookBatch(BaseModel):
    model_config = ConfigDict(extra="forbid")
    book_ids: BatchIds
    action: BookAction
    metadata: BatchMetadata | None = None
    carrier: Carrier | None = None

    @model_validator(mode="after")
    def validate_action(self):
        if (self.action == "metadata") != (self.metadata is not None):
            raise ValueError("metadata is required for the metadata action only")
        if (self.action == "remove_carrier") != (self.carrier is not None):
            raise ValueError("carrier is required for the remove_carrier action only")
        return self


class IntakeBatch(BaseModel):
    model_config = ConfigDict(extra="forbid")
    item_ids: BatchIds
    action: IntakeAction


def failure_reason(error: Exception) -> str:
    if isinstance(error, HTTPException) and isinstance(error.detail, str):
        if re.fullmatch(r"[a-z][a-z0-9]*(?:_[a-z0-9]+)+", error.detail):
            return error.detail
    logging.getLogger(__name__).exception("Bookshelf batch item failed")
    return "batch_item_failed"
