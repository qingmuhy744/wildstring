"""Playwright fixture environments and spec lists keyed by Make target."""

import os
import sys

SUITES: dict[str, tuple[dict[str, str], list[str]]] = {
    "test-publisher-web": (
        {"WILDSTRING_TEST_PODCAST": "1", "WILDSTRING_TEST_PUBLISHERS": "1"},
        ["podcast-publishers.spec.ts"],
    ),
    "test-libraries-web": (
        {"WILDSTRING_TEST_LIBRARIES": "1", "WILDSTRING_TEST_PODCAST": "1"},
        ["music-libraries.spec.ts"],
    ),
    "test-podcast-web": (
        {"WILDSTRING_TEST_PODCAST": "1"},
        [
            "home-recommendations.spec.ts",
            "organize-inbox-and-web-fixes.spec.ts",
            "podcast-player.spec.ts",
            "podcast-presentation.spec.ts",
            "ui-design-standards.spec.ts",
            "podcast-episode.spec.ts",
            "podcast-people.spec.ts",
            "podcast-compute.spec.ts",
            "podcast-favorite-challenge.spec.ts",
            "podcast-progress.spec.ts",
            "personal-settings.spec.ts",
            "podcast-search.spec.ts",
            "podcast-search-settings.spec.ts",
            "podcast-opml.spec.ts",
            "podcast-identity-admin.spec.ts",
            "cast-output.spec.ts",
        ],
    ),
    "test-large-web": (
        {"WILDSTRING_TEST_LARGE_LIBRARY": "1"},
        ["multipage-real.spec.ts"],
    ),
    "test-browse-web": (
        {"WILDSTRING_TEST_BROWSE_LIBRARY": "1"},
        ["browse-real.spec.ts"],
    ),
    "test-catalog-web": (
        {"WILDSTRING_TEST_DISC_LIBRARY": "1"},
        ["catalog-sort-real.spec.ts"],
    ),
    "test-transcoding-web": (
        {"WILDSTRING_TEST_TRANSCODING": "1"},
        ["transcoding.spec.ts"],
    ),
    "test-gdrive-web": ({"WILDSTRING_TEST_GDRIVE": "1"}, ["gdrive-storage.spec.ts"]),
}

if __name__ == "__main__":
    if sys.argv[1] == "test-web":
        # Mixed files run in their assigned fixture, including their general cases.
        os.environ["WILDSTRING_WEB_EXCLUDE_SPECS"] = ",".join(
            spec for _, files in SUITES.values() for spec in files
        )
        specs = []
    else:
        env, specs = SUITES[sys.argv[1]]
        os.environ.update(env)
    os.execvp(
        "npm",
        ["npm", "--prefix", "frontend/web", "run", "test", "--", *specs, *sys.argv[2:]],
    )  # nosec B607
