"""Check tracked and new files, including before the first project commit."""

import argparse
import subprocess
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--since-main", action="store_true")
    args = parser.parse_args()

    def git(*options: str) -> list[str]:
        result = subprocess.run(["git", *options], cwd=ROOT, check=True, capture_output=True)
        return result.stdout.decode().rstrip("\0").split("\0")

    if args.since_main:
        base = "main" if git("branch", "--list", "main")[0] else "origin/main"
        names = git("diff", "--merge-base", "--name-only", "-z", base)
        names += git("ls-files", "-z", "--others", "--exclude-standard")
    else:
        names = git("ls-files", "-z", "--cached", "--others", "--exclude-standard")
    files = sorted({name for name in names if name and (ROOT / name).is_file()})
    if not files:
        print("No project files to check")
        return 0
    return subprocess.run(
        ["pre-commit", "run", "--show-diff-on-failure", "--files", *files],
        cwd=ROOT,
        check=False,
    ).returncode


if __name__ == "__main__":
    raise SystemExit(main())
