"""Create local configuration without overwriting user settings."""

import secrets
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]


def main() -> None:
    target = ROOT / ".env"
    if not target.exists():
        template = (ROOT / ".env.example").read_text()
        target.touch(mode=0o600, exist_ok=False)
        target.write_text(
            template.replace(
                "WILDSTRING_GO_PG_PASSWORD=\n",
                f"WILDSTRING_GO_PG_PASSWORD={secrets.token_hex(32)}\n",
            )
        )
        print("Created .env from .env.example")
    for name in ("music", "runtime"):
        (ROOT / name).mkdir(exist_ok=True)


if __name__ == "__main__":
    main()
