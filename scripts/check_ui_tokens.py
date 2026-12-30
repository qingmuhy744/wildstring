#!/usr/bin/env python3
"""Reject new UI literals and native controls. The checked-in allowance can only shrink."""

import argparse
import json
import re
import subprocess  # nosec B404
import sys
from collections import Counter, defaultdict
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
BASELINE = ROOT / "scripts/ui_tokens_baseline.json"
WEB = Path("frontend/web/src")
ANDROID = Path("frontend/android/app/src/main")

# Each definition site owns exactly one token family.
DESIGN = "java/com/wildstring/app/ui/designsystem"
MOTION = f"{DESIGN}/WildStringMotion.kt"
DEFINITIONS = {
    f"{DESIGN}/WildStringColors.kt": {"Color"},
    f"{DESIGN}/WildStringShapes.kt": {"RoundedCornerShape"},
    MOTION: {"tween", "spring"},
}

# Mask Kotlin strings, character literals and comments, preserving diagnostic line numbers.
NON_CODE = re.compile(r'''""".*?"""|"(?:\\.|[^"\\])*"|'(?:\\.|[^'\\])*'|//[^\n]*|/\*.*?\*/''', re.S)
CALLS = "RoundedCornerShape|Color|tween|spring|height|requiredHeight"


def kotlin_findings(file: str, text: str):
    text = NON_CODE.sub(lambda m: " " + "\n" * m[0].count("\n"), text)
    # This is a property, not a call. Match imports too, including aliases.
    if file != MOTION:
        for match in re.finditer(r"\bKeepUntilTransitionsFinished\b", text):
            yield file, text.count("\n", 0, match.start()) + 1, match[0]
    aliases = {
        alias: name
        for name, alias in re.findall(rf"\bimport\s+[\w.]+\.({CALLS})\s+as\s+(\w+)", text)
    }
    calls = "|".join([CALLS, *aliases])
    # Bind debt to top-level declarations. Nested helpers shouldn't rename the rest of a screen.
    pattern = (
        r"^(?:[\w@]+[ \t]+)*?(?:fun|val|var|class|object)\s+(?:<[^>]+>\s*)?(?:\w+\.)?(\w+)"
        rf"|\b({calls})\s*(?:<[\w.,\s?]+>\s*)?\("
    )
    scope = ""
    for match in re.finditer(pattern, text, re.M):
        if match[1]:
            scope = match[1]
            continue
        name = aliases.get(match[2], match[2])
        if name in DEFINITIONS.get(file, ()):
            continue
        # Balance nested expressions such as tween(if (open) 240 else 200).
        depth = 1
        end = match.end()
        while end < len(text) and depth:
            depth += (text[end] == "(") - (text[end] == ")")
            end += 1
        args = re.sub(r"\s+", " ", text[match.end() : end - 1]).strip()
        args = re.sub(r"\s*([=.,(+*/-])\s*|\s+(?=\))", r"\1", args).rstrip(",")
        if name in {"height", "requiredHeight"} and not re.fullmatch(
            r"(?:height=)?[\d._]+[fF]?\.dp", args
        ):
            continue
        if name == "Color":
            if not re.match(r"(?:\w+=)?0[xX]", args):
                continue
        rule = f"{name}({args})"
        yield file, text.count("\n", 0, match.start()) + 1, f"{rule} @ {scope}" if scope else rule


def web_findings(source: Path) -> list[tuple[str, int, str]]:
    output = subprocess.run(  # nosec B603 B607
        ["node", str(ROOT / "scripts/web_ui_tokens.cjs"), str(source)],
        check=True,
        text=True,
        stdout=subprocess.PIPE,
    )
    return json.loads(output.stdout)


def artwork_findings(root: Path):
    # Owned labels and artwork use vectors. User-supplied titles are never rewritten.
    for directory, suffixes in (
        (WEB, {".tsx", ".ts", ".css", ".json"}),
        (ANDROID, {".kt", ".xml"}),
    ):
        for file in sorted((root / directory).rglob("*")):
            if file.suffix not in suffixes or file.name.endswith((".spec.ts", ".test.ts")):
                continue
            for line, value in enumerate(file.read_text(encoding="utf-8").splitlines(), 1):
                if re.search(r"[♥❤]|\\u(?:2665|2764)", value):
                    yield file.relative_to(root).as_posix(), line, "Use vector heart artwork"


def scan(root: Path):
    yield from artwork_findings(root)
    for name, line, rule in web_findings(root / WEB):
        yield (WEB / name).as_posix(), line, rule
    source = root / ANDROID
    for path in sorted(source.rglob("*.kt")):
        for name, line, rule in kotlin_findings(
            path.relative_to(source).as_posix(), path.read_text(encoding="utf-8")
        ):
            yield (ANDROID / name).as_posix(), line, rule


def check(findings: list[tuple[str, int, str]], baseline: Path, *, tighten: bool = False) -> int:
    previous = json.loads(baseline.read_text(encoding="utf-8"))
    current = defaultdict(Counter)
    failed = False
    for file, line, rule in findings:
        current[file][rule] += 1
        if current[file][rule] > previous.get(file, {}).get(rule, 0):
            print(f"{file}:{line}: {rule}", file=sys.stderr)
            failed = True
    if failed:
        print(
            "Use shared UI components and design tokens. No baseline changes made.", file=sys.stderr
        )
        return 1
    if current != previous:
        if not tighten:
            print(
                "Fewer violations. Run uv run --frozen --project scripts python scripts/check_ui_tokens.py --tighten.",
                file=sys.stderr,
            )
            return 1
        baseline.write_text(json.dumps(current, indent=2, sort_keys=True) + "\n", encoding="utf-8")
    print(f"UI check passed ({len(findings)} remaining).")
    return 0


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--tighten", action="store_true", help="Drop resolved entries")
    args = parser.parse_args()
    sys.exit(check(list(scan(ROOT)), BASELINE, tighten=args.tighten))
