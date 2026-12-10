"""Print the release build identity, or emit outputs for a GitHub Actions step."""

import argparse
import json
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "backend/src"))
from wildstring.build_info import resolve_build  # noqa: E402


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--strict", action="store_true")
    parser.add_argument("--github-output", action="store_true")
    parser.add_argument("--info-file", type=Path, default=ROOT / "build-info.json")
    args = parser.parse_args()
    try:
        build = resolve_build(ROOT, args.info_file, strict=args.strict)
    except ValueError as error:
        parser.error(str(error))
        return
    version = json.loads((ROOT / "frontend/web/package.json").read_text())["version"]
    identity = {"version": version, **build}
    if args.github_output:
        for field, value in identity.items():
            print(f"{field}={str(value).lower() if isinstance(value, bool) else value}")
    else:
        print(json.dumps(identity))


if __name__ == "__main__":
    main()
