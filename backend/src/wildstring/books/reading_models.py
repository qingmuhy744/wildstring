"""Edition-bound reader input and Unicode offsets shared with the assistant API."""

from typing import Annotated, Literal

from pydantic import BaseModel, ConfigDict, Field

Index = Annotated[int, Field(strict=True, ge=0)]


class Position(BaseModel):
    model_config = ConfigDict(extra="forbid")
    spine_index: Index
    block_index: Index
    char_offset: Index

    def key(self):
        return self.spine_index, self.block_index, self.char_offset


class Reading(BaseModel):
    model_config = ConfigDict(extra="forbid")
    book_id: str = Field(min_length=1, max_length=128)
    sha256: str = Field(min_length=1, max_length=128)
    revision: str = Field(max_length=128)
    mode: Literal["safe", "source", "full"]
    end: Position
    start: Position | None = None
    card: bool = Field(default=False, strict=True)
    subject: str = Field(default="", max_length=64)

    def edition(self):
        return self.book_id, self.sha256, self.revision, self.mode
