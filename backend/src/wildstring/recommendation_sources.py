"""Bounded public recommendation sources; public metadata, never download resources."""

import hashlib
import json
import time
from itertools import zip_longest
from urllib.parse import parse_qs, urlsplit, urlunsplit
from uuid import UUID

from fastapi import HTTPException
from filelock import FileLock, Timeout

from wildstring.library.metadata import normalize
from wildstring.providers import APPLE_MUSIC, FM, LB_SIMILAR, MB, ProviderError

LOCAL_SOURCES = ("personal", "community", "discovery", "revisit")
APPLE_CHARTS = {
    "cn": "Apple Music 中国大陆榜",
    "hk": "Apple Music 香港榜",
    "tw": "Apple Music 台湾榜",
}
LB_ALGORITHM = "session_based_days_9000_session_300_contribution_5_threshold_15_limit_50_skip_30"
SOURCE_LABELS = {
    "lastfm_similar": "Last.fm 歌曲相似关系",
    "lastfm_charts": "Last.fm 公共热门榜",
    "lastfm_tags": "Last.fm 标签热门歌曲",
    "lastfm_artists": "Last.fm 艺人关联与热门歌曲",
}


class SourceUnavailable(Exception):
    def __init__(self, code):
        self.code = code
        super().__init__(code)


def source_url(value, region=None):
    if not isinstance(value, str) or len(value) > 2048:
        return None
    try:
        parts = urlsplit(value)
        if (
            parts.scheme not in {"https", "http"}
            or parts.port not in {None, 80, 443}
            or parts.username
            or parts.password
            or any(ord(c) < 32 for c in value)
        ):
            return None
        if region:
            if (
                parts.scheme != "https"
                or parts.hostname != "music.apple.com"
                or not parts.path.startswith((f"/{region}/album/", f"/{region}/song/"))
            ):
                return None
            song = parse_qs(parts.query).get("i", [""])[0]
            return urlunsplit(
                (
                    "https",
                    "music.apple.com",
                    parts.path,
                    f"i={song}" if song.isdecimal() else "",
                    "",
                )
            )
        if parts.hostname in {"www.last.fm", "last.fm"}:
            return urlunsplit(("https", "www.last.fm", parts.path, "", ""))
        return None
    except ValueError:
        return None


def track_item(item, source, region=None):
    if not isinstance(item, dict):
        return None
    name = item.get("name")
    artist = item.get("artistName" if region else "artist")
    artist = artist.get("name") if isinstance(artist, dict) else artist
    if (
        not isinstance(name, str)
        or not name.strip()
        or not isinstance(artist, str)
        or not artist.strip()
    ):
        return None
    name, artist = name.strip()[:300], artist.strip()[:200]
    identity = hashlib.sha256((normalize(artist) + "\n" + normalize(name)).encode()).hexdigest()
    album = item.get("album")
    if isinstance(album, dict):
        album = album.get("title") or album.get("name")
    album = album[:300] if isinstance(album, str) and album.strip() else None
    url = source_url(item.get("url"), region)
    summary = APPLE_CHARTS[region] if region else SOURCE_LABELS[source]
    return {
        "external_id": ("apple_music:" if region else "lastfm:") + identity,
        "name": name,
        "artists": [artist],
        "album": album,
        "source_url": url,
        "source": source,
        "evidence": [{"source": source, "summary": summary, "url": url}],
    }


def artist_id(value):
    if isinstance(value, str):
        try:
            return str(UUID(value))
        except ValueError:
            return None
    return None


def parse_source(payload, source, root, url):
    if url.startswith(APPLE_MUSIC):
        rows = payload.get("feed", {}).get("results")
        if not isinstance(rows, list):
            raise SourceUnavailable("apple_music_invalid_response")
        items = []
        for row in rows[:100]:
            if entry := track_item(row, source, root):
                song_id = row.get("id")
                if isinstance(song_id, str) and song_id.isdecimal():
                    entry["apple_id"] = song_id
                items.append(entry)
        return items
    if url == MB + "artist":
        rows = payload.get("artists")
        if not isinstance(rows, list):
            raise SourceUnavailable("musicbrainz_invalid_response")
        matches = set()
        for row in rows[:5]:
            if not isinstance(row, dict) or not (mbid := artist_id(row.get("id"))):
                continue
            names = [
                row.get("name"),
                *(alias.get("name") for alias in row.get("aliases", []) if isinstance(alias, dict)),
            ]
            if any(isinstance(name, str) and normalize(name) == normalize(root) for name in names):
                matches.add(mbid)
        if len(matches) != 1:
            raise SourceUnavailable("musicbrainz_no_match")
        return list(matches)
    if url == LB_SIMILAR:
        return [
            {"id": mbid, "name": normalize(row["name"][:200])}
            for row in payload[:100]
            if isinstance(row, dict)
            and row.get("reference_mbid") == root
            and (mbid := artist_id(row.get("artist_mbid")))
            and mbid != root
            and isinstance(row.get("name"), str)
            and row["name"].strip()
        ]
    section = payload.get(root)
    if root == "tracks" and section is None:
        section = payload.get("toptracks")
    kind = "artist" if root == "similarartists" else "track"
    rows = section.get(kind) if isinstance(section, dict) else None
    if isinstance(rows, dict):
        rows = [rows]
    if not isinstance(rows, list):
        raise SourceUnavailable("lastfm_invalid_response")
    return (
        [
            value["name"][:200]
            for value in rows[:5]
            if isinstance(value, dict)
            and isinstance(value.get("name"), str)
            and value["name"].strip()
        ]
        if kind == "artist"
        else [entry for value in rows[:50] if (entry := track_item(value, source)) is not None]
    )


class RecommendationSources:
    def __init__(self, providers):
        self.providers = providers
        self.database = providers.database
        self.calls = 0
        self.max_calls = 6
        self.warnings = []
        self.deadline = time.monotonic() + 25

    def request(self, source, parameters, root, url=FM):
        config = self.providers.settings()
        if not config["enabled"]:
            raise SourceUnavailable("provider_disabled")
        if url == FM and not (config["lastfm"] and config["lastfm_configured"]):
            raise SourceUnavailable("lastfm_not_configured")
        if url.startswith(MB) and not config["musicbrainz"]:
            raise SourceUnavailable("musicbrainz_disabled")
        key = hashlib.sha256(
            json.dumps(
                {
                    "url": url,
                    "parameters": parameters,
                    "configuration_version": config.get("version", 0),
                },
                sort_keys=True,
                ensure_ascii=False,
            ).encode()
        ).hexdigest()
        directory = self.database.path.parent / "recommendations"
        directory.mkdir(mode=0o700, parents=True, exist_ok=True)
        try:
            with FileLock(str(directory / ("source-" + key + ".lock")), timeout=1):
                with self.database.connect() as connection:
                    row = connection.execute(
                        "SELECT payload FROM recommendation_source_cache WHERE source=? AND cache_key=? AND expires_at>?",
                        (source, key, time.time()),
                    ).fetchone()
                if row:
                    result = json.loads(row["payload"])
                    if "error_code" in result:
                        raise SourceUnavailable(result["error_code"])
                    return result["items"], True
                if self.calls >= self.max_calls or time.monotonic() >= self.deadline:
                    raise SourceUnavailable("source_call_budget_exhausted")
                self.calls += 1
                try:
                    payload = self.providers.request(
                        url, parameters, timeout_limit=min(5, self.deadline - time.monotonic())
                    )
                    items = parse_source(payload, source, root, url)
                    result = {"items": items}
                    ttl = 21600 if source in {"lastfm_charts", "apple_music_charts"} else 86400
                except (
                    SourceUnavailable,
                    ProviderError,
                    HTTPException,
                    OSError,
                    ValueError,
                    TypeError,
                    AttributeError,
                ) as failure:
                    code = getattr(failure, "code", "source_unavailable")
                    if isinstance(failure, ProviderError) and (
                        failure.http_status == 429
                        or (url.startswith(MB) and failure.http_status == 503)
                    ):
                        code = "source_rate_limited"
                    result = {"error_code": code}
                    ttl = 300
                with self.database.connect(write=True) as connection:
                    connection.execute(
                        "DELETE FROM recommendation_source_cache WHERE expires_at<?", (time.time(),)
                    )
                    if (
                        connection.execute(
                            "SELECT count(*) FROM recommendation_source_cache"
                        ).fetchone()[0]
                        >= 300
                    ):
                        connection.execute(
                            "DELETE FROM recommendation_source_cache WHERE rowid IN (SELECT rowid FROM recommendation_source_cache ORDER BY created_at LIMIT 100)"
                        )
                    connection.execute(
                        "INSERT OR REPLACE INTO recommendation_source_cache VALUES (?,?,?,?,?)",
                        (
                            source,
                            key,
                            json.dumps(result, ensure_ascii=False),
                            time.time(),
                            time.time() + ttl,
                        ),
                    )
                if "error_code" in result:
                    raise SourceUnavailable(result["error_code"])
                return result["items"], False
        except Timeout:
            raise SourceUnavailable("source_refresh_in_progress") from None

    def similar_artists(self, seeds):
        source = "listenbrainz_artists"
        if not seeds:
            raise SourceUnavailable("listenbrainz_empty_seed")
        seed = seeds[0]
        mbids = seed["external_ids"].get("artists", [])
        mbid = mbids[0].lower() if mbids else None
        cached = True
        if not mbid:
            name = seed["artists"][0][:200]
            escaped = name.replace("\\", "\\\\").replace('"', '\\"')
            ids, cached = self.request(
                source,
                {"query": f'artist:"{escaped}"', "fmt": "json", "limit": 5},
                name,
                MB + "artist",
            )
            mbid = ids[0]
        rows, hit = self.request(
            source, {"artist_mbids": mbid, "algorithm": LB_ALGORITHM}, mbid, LB_SIMILAR
        )
        return rows, cached and hit

    def collect(self, source, *, seeds=(), tags=()):
        results, failures = [], []
        cached = True

        def gather(parameters, root, url=FM):
            nonlocal cached
            try:
                rows, hit = self.request(source, parameters, root, url)
                cached = cached and hit
                return rows
            except SourceUnavailable as failure:
                failures.append(failure)
                cached = False
                return []

        if source == "lastfm_charts":
            return self.request(source, {"method": "chart.getTopTracks", "limit": 50}, "tracks")
        if source == "apple_music_charts":
            charts = [
                gather({}, region, f"{APPLE_MUSIC}{region}/music/most-played/100/songs.json")
                for region in APPLE_CHARTS
            ]
            # Keep the first storefront's spelling stable even when chart ranks change.
            song_ids = {}
            for chart in charts:
                for item in chart:
                    if song_id := item.get("apple_id"):
                        song_ids.setdefault(song_id, item["external_id"])
            merged = {}
            for rank in zip_longest(*charts):
                for item in rank:
                    if item is None:
                        continue
                    identity = song_ids.get(item.pop("apple_id", None), item["external_id"])
                    if identity not in merged:
                        merged[identity] = item | {"external_id": identity}
                        continue
                    existing = merged[identity]
                    existing["evidence"].extend(item["evidence"])
                    alias = {"name": item["name"], "artists": item["artists"]}
                    if (item["name"], item["artists"]) != (
                        existing["name"],
                        existing["artists"],
                    ) and alias not in existing.get("aliases", []):
                        existing.setdefault("aliases", []).append(alias)
            results = list(merged.values())
        elif source == "lastfm_tags":
            if not tags:
                raise SourceUnavailable("lastfm_tags_not_selected")
            for tag in list(dict.fromkeys(tags))[:3]:
                results.extend(
                    gather({"method": "tag.getTopTracks", "tag": tag[:50], "limit": 50}, "tracks")
                )
        elif source == "lastfm_similar":
            for track in [track for track in seeds if track.get("artists")][:2]:
                results.extend(
                    gather(
                        {
                            "method": "track.getSimilar",
                            "artist": track["artists"][0][:200],
                            "track": track["title"][:200],
                            "limit": 30,
                            "autocorrect": 0,
                        },
                        "similartracks",
                    )
                )
        elif source == "lastfm_artists":
            artists = list(
                dict.fromkeys(artist for track in seeds for artist in track.get("artists", []))
            )[:2]
            if artists:
                related = gather(
                    {
                        "method": "artist.getSimilar",
                        "artist": artists[0][:200],
                        "limit": 1,
                        "autocorrect": 0,
                    },
                    "similarartists",
                )
                for artist in list(dict.fromkeys([artists[0], *related[:1]])):
                    results.extend(
                        gather(
                            {
                                "method": "artist.getTopTracks",
                                "artist": artist[:200],
                                "limit": 30,
                                "autocorrect": 0,
                            },
                            "toptracks",
                        )
                    )
        else:
            raise SourceUnavailable("unknown_recommendation_source")
        if failures and not results:
            raise failures[0]
        self.warnings.extend(
            {"source": source, "code": code}
            for code in dict.fromkeys(error.code for error in failures)
        )
        if source == "apple_music_charts":
            return results, cached
        return list({item["external_id"]: item for item in results}.values())[:100], cached


def local_track_ids(repository, items, *, use_browsing_scope=False):
    """Find available recordings by exact title and credited artist in one catalog query."""
    by_title = {}
    for item in items:
        for variant in [item, *item.get("aliases", [])]:
            by_title.setdefault(normalize(variant["name"]), []).append(
                (
                    item["external_id"],
                    {normalize(name) for name in variant["artists"]},
                    normalize(item.get("album") or "") if use_browsing_scope else "",
                )
            )
    if not by_title:
        return {}
    candidates = {}
    library_id = repository.library_id()
    with repository.database.connect() as connection:
        connection.create_function("recommend_normalized", 1, normalize)
        rows = connection.execute(
            """SELECT id,title,artists,album FROM tracks
               WHERE (? OR library_id=?) AND library_selected(library_id,?)
                 AND status='available'
                 AND recommend_normalized(title) IN (SELECT value FROM json_each(?))
               ORDER BY album_sort,id""",
            (use_browsing_scope, library_id, library_id, json.dumps(list(by_title))),
        )
        for row in rows:
            credited = {normalize(name) for name in json.loads(row["artists"])}
            for identity, artists, album in by_title[normalize(row["title"])]:
                if credited.intersection(artists) and (
                    not album or album == normalize(row["album"] or "")
                ):
                    matches = candidates.setdefault(identity, [])
                    if row["id"] not in matches:
                        matches.append(row["id"])
    return candidates


def local_matches(repository, items):
    """Daily recommendations attach a source to an unambiguous recording."""
    unique = {
        choices[0]: identity
        for identity, choices in local_track_ids(repository, items).items()
        if len(choices) == 1
    }
    if not unique:
        return {}
    with repository.database.connect() as connection:
        rows = connection.execute(
            "SELECT * FROM personal_tracks WHERE library_id=? AND status='available' AND id IN (SELECT value FROM json_each(?))",
            (repository.library_id(), json.dumps(list(unique))),
        )
        return {unique[row["id"]]: repository.public_track(dict(row)) for row in rows}


def artist_matches(repository, artists):
    """Prefer artist MBIDs and only use credited names for untagged recordings."""
    if not artists:
        return []
    with repository.database.connect() as connection:
        connection.create_function("recommend_normalized", 1, normalize)
        rows = connection.execute(
            """SELECT * FROM personal_tracks WHERE library_id=? AND status='available'
               AND CASE WHEN json_array_length(extra, '$.external_ids.artists') > 0 THEN
                   EXISTS (SELECT 1 FROM json_each(extra, '$.external_ids.artists')
                           WHERE lower(value) IN (SELECT value FROM json_each(?)))
               ELSE EXISTS (SELECT 1 FROM json_each(artists)
                            WHERE recommend_normalized(value) IN (SELECT value FROM json_each(?)))
               END
               ORDER BY loved DESC, play_count DESC, id LIMIT 400""",
            (
                repository.library_id(),
                json.dumps([artist["id"] for artist in artists]),
                json.dumps([artist["name"] for artist in artists]),
            ),
        )
        return [repository.public_track(dict(row)) for row in rows]
