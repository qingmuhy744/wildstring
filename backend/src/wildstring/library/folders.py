"""Owner-only directory selection and explicit empty-folder creation."""

import os
from contextlib import ExitStack
from pathlib import Path
from typing import Literal

from fastapi import HTTPException
from pydantic import BaseModel, ConfigDict, Field

from wildstring.library.scanner import open_directory

FolderPurpose = Literal["music_source", "music_managed", "book_source", "book_managed"]


class FolderCreate(BaseModel):
    model_config = ConfigDict(extra="forbid", str_strip_whitespace=True)
    parent_path: str = Field(min_length=1, max_length=4096, strict=True)
    name: str = Field(min_length=1, max_length=255, strict=True)


def source_roots(settings, db):
    return [settings.music_dir.resolve()] + [
        Path(row[0]).resolve()
        for row in db.execute(
            "SELECT root FROM library_sources UNION SELECT root FROM book_library_sources"
        )
    ]


def creation_policy(directory, roots):
    if any(directory.is_relative_to(root) for root in roots):
        return False, "read_only_source"
    if not os.access(directory, os.W_OK | os.X_OK):
        return False, "not_writable"
    return True, None


def directory_path(value):
    selected = Path(value)
    if (
        not selected.is_absolute()
        or ".." in selected.parts
        or any(path.is_symlink() for path in (selected, *selected.parents))
    ):
        raise HTTPException(422, "folder_path_invalid")
    directory = selected.resolve(strict=True)
    if not directory.is_dir():
        raise HTTPException(404, "folder_not_found")
    return directory


def is_browsable(path: Path) -> bool:
    return (
        path.is_dir()
        and not any(part.is_symlink() for part in (path, *path.parents))
        and os.access(path, os.R_OK | os.X_OK)
    )


def common_locations(settings, purpose: FolderPurpose | None):
    data_dir = settings.data_dir.resolve()
    music_dir = settings.music_dir.resolve()
    candidates = []
    if purpose in (None, "music_source"):
        candidates.append(("music_source", "默认音乐来源（只读）", music_dir))
    if purpose in (None, "music_managed"):
        music_managed = data_dir / "libraries"
        if is_browsable(music_managed):
            candidates.append(("music_managed_root", "音乐库托管目录", music_managed))
        else:
            storage = settings.library_dir.resolve().parent
            if purpose is None or not storage.is_relative_to(data_dir):
                candidates.append(("managed_storage", "托管存储位置", storage))
    if purpose in (None, "book_managed"):
        candidates.append(("book_managed_root", "书库托管目录", data_dir / "books"))
    if purpose is not None:
        try:
            home = Path.home().resolve()
        except (OSError, RuntimeError):
            home = None
        if home is not None and home != Path("/") and not home.is_relative_to(data_dir):
            candidates.append(("home", "用户主目录", home))
    candidates.append(("server_root", "服务器根目录", Path("/")))

    items = {}
    for kind, name, path in candidates:
        if (
            kind != "server_root"
            and purpose not in (None, "music_source")
            and path.is_relative_to(music_dir)
        ):
            continue
        if path not in items and is_browsable(path):
            items[path] = {"kind": kind, "name": name, "path": str(path)}
    return list(items.values())


def browse_folders(
    settings, database, value: str | None = None, *, purpose: FolderPurpose | None = None
):
    if value is None:
        return {
            "path": None,
            "parent": None,
            "items": common_locations(settings, purpose),
            "truncated": False,
            "can_create": False,
            "creation_blocked_reason": None,
        }
    try:
        directory = directory_path(value)
        with database.connect() as db:
            can_create, blocked_reason = creation_policy(directory, source_roots(settings, db))
        items = []
        truncated = False
        with os.scandir(directory) as entries:
            for entry in entries:
                if entry.name.startswith(".") or entry.is_symlink() or not entry.is_dir():
                    continue
                if len(items) == 500:
                    truncated = True
                    break
                items.append({"name": entry.name, "path": str(directory / entry.name)})
        return {
            "path": str(directory),
            "parent": str(directory.parent) if directory.parent != directory else None,
            "items": sorted(items, key=lambda item: item["name"].casefold()),
            "truncated": truncated,
            "can_create": can_create,
            "creation_blocked_reason": blocked_reason,
        }
    except PermissionError:
        raise HTTPException(403, "folder_not_readable") from None
    except (FileNotFoundError, NotADirectoryError):
        raise HTTPException(404, "folder_not_found") from None
    except (OSError, ValueError, RuntimeError):
        raise HTTPException(422, "folder_path_invalid") from None


def create_folder(settings, database, body: FolderCreate):
    name = body.name
    try:
        size = len(name.encode("utf-8"))
    except UnicodeError:
        raise HTTPException(422, "folder_name_invalid") from None
    if (
        name.startswith(".")
        or any(char in "/\\" or ord(char) < 32 or ord(char) == 127 for char in name)
        or size > 255
    ):
        raise HTTPException(422, "folder_name_invalid")
    try:
        directory = directory_path(body.parent_path)
        with database.connect(write=True) as db:
            # A source cannot be registered between the read-only check and mkdir.
            db.execute("BEGIN IMMEDIATE")
            can_create, reason = creation_policy(directory, source_roots(settings, db))
            if not can_create:
                detail = (
                    "folder_source_read_only"
                    if reason == "read_only_source"
                    else "folder_not_writable"
                )
                raise HTTPException(403, detail)
            with ExitStack() as stack:
                descriptor = stack.enter_context(open_directory(directory.anchor))
                for part in directory.parts[1:]:
                    descriptor = stack.enter_context(open_directory(part, dir_fd=descriptor))
                os.mkdir(name, mode=0o755, dir_fd=descriptor)
        return browse_folders(settings, database, str(directory / name))
    except FileExistsError:
        raise HTTPException(409, "folder_already_exists") from None
    except PermissionError:
        raise HTTPException(403, "folder_not_writable") from None
    except (FileNotFoundError, NotADirectoryError):
        raise HTTPException(404, "folder_not_found") from None
    except (ValueError, RuntimeError):
        raise HTTPException(422, "folder_path_invalid") from None
    except OSError:
        raise HTTPException(503, "folder_create_failed") from None
