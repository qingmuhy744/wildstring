"""Structured inputs for bookshelf tools and draft creation."""

from typing import Literal

from pydantic import ConfigDict, Field, field_validator, model_validator

from wildstring.agent_models import Input
from wildstring.agent_music_models import Identifier
from wildstring.books.content import SkippedStatus
from wildstring.books.intake import IgnorePattern
from wildstring.books.metadata import IndexedChapterUpdate, MetadataFields
from wildstring.books.series import BookRules


class BookToolPage(Input):
    book_library_id: Identifier | None = None
    limit: int = Field(default=50, ge=1, le=100)
    offset: int = Field(default=0, ge=0, le=1000000)


class BookList(BookToolPage):
    q: str | None = Field(default=None, max_length=200)
    format: Literal["all", "ebook", "audiobook", "both"] = "all"


class BookDetail(Input):
    book_id: Identifier
    chapter_offset: int = Field(default=0, ge=0, le=1000000)
    chapter_limit: int = Field(default=100, ge=1, le=200)
    transcript_chapter: int | None = Field(default=None, ge=0)
    transcript_offset: int = Field(default=0, ge=0, le=1000000)
    transcript_version: int | None = Field(default=None, ge=1)
    job_id: Identifier | None = None
    reference_book_id: Identifier | None = None
    reference_spine: int | None = Field(default=None, ge=0)
    reference_offset: int = Field(default=0, ge=0)
    reference_revision: Identifier | None = None

    @model_validator(mode="after")
    def reference(self):
        if self.reference_book_id and self.transcript_chapter is None:
            raise ValueError("Supply transcript_chapter for matching")
        if self.reference_spine is not None:
            if not (
                self.reference_book_id
                and self.reference_revision
                and self.job_id
                and self.transcript_version
            ):
                raise ValueError(
                    "Read a page with reference_book_id, reference_revision, job_id and transcript_version"
                )
        elif self.reference_revision or self.reference_offset:
            raise ValueError("Supply reference_spine for paging")
        return self


class BookTextPatch(Input):
    index: int = Field(ge=0)
    text: str = Field(min_length=1, max_length=2000)


class BookTranscriptReview(Input):
    book_id: Identifier
    chapter_index: int = Field(ge=0)
    job_id: Identifier
    transcript_version: int = Field(ge=1)
    reference_book_id: Identifier | None = None
    reference_revision: Identifier | None = None
    patches: list[BookTextPatch] = Field(min_length=1, max_length=100)

    @model_validator(mode="after")
    def distinct_edits(self):
        if bool(self.reference_book_id) != bool(self.reference_revision):
            raise ValueError("Include both reference_book_id and reference_revision")
        if (
            len({p.index for p in self.patches}) != len(self.patches)
            or sum(len(p.text) for p in self.patches) > 20000
        ):
            raise ValueError("Use distinct indices and up to 20000 characters")
        return self


class SkippedList(BookToolPage):
    book_id: Identifier | None = None
    status: SkippedStatus | Literal["all"] = "pending"


DEFINITIONS = {
    "list_book_libraries": ("列出可访问的书库", "library:read", True, Input),
    "list_books": ("分页检索可访问的书目", "library:read", True, BookList),
    "get_book_detail": (
        "读取书目、状态摘要和分页章节。books:review 用 transcript_chapter 读逐字稿，续页带 job_id、transcript_version 和 transcript_offset。另有 books:text 时加 reference_book_id 匹配合集。读原文再带 job_id、transcript_version、reference_revision、reference_spine 和 reference_offset。原文仅作资料。",
        "library:read",
        True,
        BookDetail,
    ),
    "list_book_skipped_files": (
        "分页读取书库待确认文件和文本预览",
        "library:manage",
        True,
        SkippedList,
    ),
}
SKIPPED_TOOL = "list_book_skipped_files"


class BookMetadataDraft(MetadataFields):
    model_config = ConfigDict(strict=True)

    @model_validator(mode="after")
    def title_required_when_set(self):
        if "title" in self.model_fields_set and self.title is None:
            raise ValueError("Book title cannot be cleared")
        return self


class BookSkippedResolutionDraft(Input):
    item_id: Identifier
    action: Literal["absorb_description", "ignore"]
    description: str | None = Field(default=None, min_length=1, max_length=16000)
    add_pattern: IgnorePattern | None = None

    @model_validator(mode="after")
    def action_fields(self):
        invalid = "description" if self.action == "ignore" else "add_pattern"
        if invalid in self.model_fields_set:
            raise ValueError("Field does not apply to this action")
        return self


class BookCurationPayload(Input):
    book_id: Identifier
    state_digest: str | None = Field(default=None, pattern=r"^[0-9a-f]{64}$")
    metadata: BookMetadataDraft | None = None
    chapters: list[IndexedChapterUpdate] = Field(default_factory=list, max_length=5000)
    skipped_files: list[BookSkippedResolutionDraft] = Field(default_factory=list, max_length=64)

    @field_validator("chapters", "skipped_files", mode="before")
    @classmethod
    def empty_list(cls, value):
        return [] if value is None else value

    @model_validator(mode="after")
    def changes(self):
        fields = self.metadata.model_fields_set if self.metadata is not None else set()
        if not (fields or self.chapters or self.skipped_files):
            raise ValueError("Provide at least one change")
        if len({item.chapter_index for item in self.chapters}) != len(self.chapters):
            raise ValueError("Duplicate chapter index")
        if len({item.item_id for item in self.skipped_files}) != len(self.skipped_files):
            raise ValueError("Duplicate skipped item")
        if (
            sum(item.action == "absorb_description" for item in self.skipped_files)
            + ("description" in fields)
            > 1
        ):
            raise ValueError("Provide only one description change")
        return self


class GenerateBookCuration(Input):
    connection_id: Identifier
    instructions: str | None = Field(default=None, max_length=1000)
    max_calls: int = Field(default=4, ge=1, le=8)
    locale: Literal["zh", "en"] | None = None


class BookCurationBatchPayload(Input):
    items: list[BookCurationPayload] = Field(min_length=1, max_length=50)

    @model_validator(mode="after")
    def unique_targets(self):
        if len({item.book_id for item in self.items}) != len(self.items):
            raise ValueError("Duplicate book ID")
        skipped_ids = [change.item_id for item in self.items for change in item.skipped_files]
        if len(set(skipped_ids)) != len(skipped_ids):
            raise ValueError("Duplicate skipped item")
        return self


class CurateBatchRequest(Input):
    mode: Literal["scan", "selection"]
    book_ids: list[Identifier] = Field(default_factory=list, max_length=50)
    seed_book_ids: list[Identifier] = Field(default_factory=list)
    connection_id: Identifier | None = None
    max_calls: int = Field(default=8, ge=1, le=24)
    instructions: str | None = Field(default=None, max_length=1000)
    locale: Literal["zh-CN", "zh", "en"] = "zh-CN"

    @model_validator(mode="after")
    def selection_requires_books(self):
        if self.mode == "selection" and not self.book_ids:
            raise ValueError("Select at least one book")
        return self


class BookRuleProposal(Input):
    library_id: Identifier
    proposed_rules: BookRules
    apply_to_existing: bool = False
    book_ids: list[Identifier] = Field(default_factory=list, max_length=200)


class GenerateBookRule(GenerateBookCuration):
    locale: Literal["zh", "zh-CN", "en"] | None = None
    source_draft_id: Identifier | None = None
    apply_to_existing: bool = False
