"""Print the release build identity, or emit outputs for a GitHub Actions step."""

import argparse
import json
import os
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "backend/src"))
from wildstring.build_info import resolve_build  # noqa: E402


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--strict", action="store_true")
    output = parser.add_mutually_exclusive_group()
    output.add_argument("--github-output", action="store_true")
    output.add_argument(
        "--apple-command",
        nargs=argparse.REMAINDER,
        metavar="COMMAND",
        help="Run an Apple build tool with the resolved XcodeGen settings",
    )
    parser.add_argument("--info-file", type=Path, default=ROOT / "build-info.json")
    args = parser.parse_args()
    try:
        build = resolve_build(ROOT, args.info_file, strict=args.strict)
    except ValueError as error:
        parser.error(str(error))
        return
    version = json.loads((ROOT / "frontend/web/package.json").read_text())["version"]
    identity = {"version": version, **build}
    if args.apple_command is not None:
        if not args.apple_command:
            parser.error("--apple-command requires a command")
            return
        env = os.environ | {
            "WILDSTRING_RELEASE_VERSION": os.environ.get("WILDSTRING_RELEASE_VERSION") or version,
            "WILDSTRING_BUILD_NUMBER": str(build["build_number"] or 69),
            "WILDSTRING_GIT_SHA": build["commit_sha"] or "",
            "WILDSTRING_COMMIT_TIME": build["commit_time"] or "",
            "WILDSTRING_DIRTY": str(build["dirty"]).lower(),
        }
        os.execvpe(args.apple_command[0], args.apple_command, env)
    if args.github_output:
        for field, value in identity.items():
            print(f"{field}={str(value).lower() if isinstance(value, bool) else value}")
    else:
        print(json.dumps(identity))


if __name__ == "__main__":
    main()
