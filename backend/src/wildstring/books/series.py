"""Library-scoped series defaults and optimistic review snapshots."""

import json
import re
import unicodedata
from typing import Annotated

from fastapi import HTTPException
from pydantic import BaseModel, ConfigDict, Field, model_validator

from wildstring.library.metadata import normalize

NAME = Annotated[str, Field(min_length=1, max_length=200)]
WORD = Annotated[str, Field(min_length=1, max_length=60)]
PAIR = {"series_name", "series_index"}


class BookRules(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)
    series_aliases: dict[NAME, NAME] = Field(default_factory=dict, max_length=256)
    noise_words: list[WORD] = Field(default_factory=list, max_length=64)

    @model_validator(mode="after")
    def canonicalize(self):
        aliases = {}
        for key, value in self.series_aliases.items():
            key = normalize(key)
            value = " ".join(unicodedata.normalize("NFKC", value).split())
            if not key or not value or key in aliases:
                raise HTTPException(422, "book_rule_alias_invalid")
            aliases[key] = value
        for key in aliases:
            seen = {key}
            value = aliases[key]
            while (target := normalize(value)) in aliases:
                if target in seen:
                    raise HTTPException(422, "book_rule_alias_cycle")
                seen.add(target)
                value = aliases[target]
            aliases[key] = value
        self.series_aliases = aliases
        self.noise_words = sorted({normalize(word) for word in self.noise_words})
        if "" in self.noise_words:
            raise HTTPException(422, "book_rule_noise_word_invalid")
        return self


class RulePreview(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)
    rules: BookRules
    apply_to_existing: bool = False


class RuleSave(RulePreview):
    version: int = Field(ge=1)
    preview_digest: str | None = None


def stored_rules(raw):
    try:
        rules = json.loads(raw)
    except (ValueError, TypeError):
        return {}
    return rules if isinstance(rules, dict) else {}


def clean_series_title(title):
    title = unicodedata.normalize("NFKC", title).strip()
    title = re.sub(r"作者\s*:.*$", "", title)
    title = re.sub(r"\[[^\]]*\]|\([^)]*\)|【[^】]*】", "", title)
    return re.sub(
        r"(?i)(?:\d+\s*CD|FLAC|MP3|320K|分轨|(?<!\d)(?:19|20)\d{2}(?!\d))",
        "",
        title,
    ).strip(" 《》-·：:_.")


def resolve_series(name, rules):
    if not name or not (rules.get("noise_words") or rules.get("series_aliases")):
        return name
    candidate = unicodedata.normalize("NFKC", name).strip()
    patterns = []
    for word in sorted(rules.get("noise_words", []), key=lambda item: (-len(item), item)):
        token = re.escape(word)
        if word.isascii():
            patterns.append(rf"(?<![A-Za-z0-9])(?ai:{token})(?![A-Za-z0-9])")
        else:
            patterns.append(rf"(?i:(?<![^\W_]){token}(?![^\W_]))")
    if patterns:
        stripped = re.sub("|".join(patterns), " ", candidate)
        if stripped != candidate:
            stripped = re.sub(r"\[\s*\]|\(\s*\)|【\s*】", "", stripped)
            candidate = " ".join(stripped.split()).strip(" 《》-·：:_.") or name
    aliases = rules.get("series_aliases", {})
    if aliases:
        return aliases.get(normalize(candidate)) or aliases.get(
            normalize(clean_series_title(candidate)), candidate
        )
    return candidate


def series_fields(name, index, rules):
    resolved = resolve_series(name, rules)
    return {
        "series_name": resolved,
        "series_index": index,
        "series_origin": "rule" if resolved != name else "scan",
    }
