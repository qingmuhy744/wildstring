"""WildString music backend."""

import tomllib
from functools import cache
from importlib.metadata import PackageNotFoundError, version
from pathlib import Path

from .build_info import resolve_build

PACKAGE = Path(__file__).resolve().parent
FALLBACK_VERSION = "0.0.0.dev0"


def get_app_version() -> str:
    try:
        return version("wildstring-backend")
    except PackageNotFoundError:
        project = PACKAGE.parent.parent / "pyproject.toml"
        if project.is_file():
            data = tomllib.loads(project.read_text()).get("project", {})
            if data.get("name") == "wildstring-backend":
                return data["version"]
        return FALLBACK_VERSION


@cache
def get_build_info() -> dict:
    root = (
        PACKAGE.parents[2]
        if PACKAGE.parent.name == "src" and PACKAGE.parents[1].name == "backend"
        else None
    )
    return resolve_build(root, PACKAGE / "_build_info.json", packaged_first=True)


__version__ = get_app_version()
