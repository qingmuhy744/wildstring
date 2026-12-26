"""Generate the portable music fixture and its API expectations."""

import argparse
import hashlib
import json
import random
import shutil
import subprocess
from pathlib import Path
from tempfile import TemporaryDirectory

FORMATS = {
    "mp3": ["-c:a", "libmp3lame", "-b:a", "320k"],
    "flac": ["-c:a", "flac"],
    "m4a": ["-c:a", "aac", "-b:a", "256k"],
}
SIZES = {"small": 600, "large": 5000}
SEED = 7042
VERSION = 3


def layout(tracks):
    albums = [f"{'北京' if n == 0 else 'Album'} {n:02d}" for n in range(min(tracks, 30))]
    artists = [f"{'乐人' if n % 2 == 0 else 'Artist'} {n:02d}" for n in range(min(tracks, 20))]
    rng = random.Random(SEED)
    for n in range(tracks):
        album = n % len(albums)
        chinese = n % 2 == 0
        title = f"{'北京' if chinese else 'Amber'} {n:06d} {rng.randrange(1_000_000):06d}"
        if n == 0:
            title += " 林声"
        yield {
            "album": albums[album],
            "artist": artists[album % len(artists)],
            "title": title,
            "number": n // len(albums) + 1,
            "format": tuple(FORMATS)[n % len(FORMATS)],
            "bucket": "B" if chinese else "A",
        }


def expectations(tracks):
    rows = list(layout(tracks))
    return {
        "version": VERSION,
        "seed": SEED,
        "tracks": tracks,
        "albums": len({row["album"] for row in rows}),
        "artists": len({row["artist"] for row in rows}),
        "search": "林声",
        "search_tracks": sum(row["album"] == rows[0]["album"] for row in rows),
        "buckets": {bucket: sum(row["bucket"] == bucket for row in rows) for bucket in ("A", "B")},
    }


def track_path(row):
    return Path(row["album"]) / f"{row['title']}.{row['format']}"


def generate(root, tracks):
    from mutagen import File
    from mutagen.flac import Picture
    from mutagen.id3 import APIC
    from mutagen.mp4 import MP4Cover

    ffmpeg = shutil.which("ffmpeg")
    if ffmpeg is None:
        raise RuntimeError("ffmpeg is required to generate a music fixture")
    root.mkdir()
    with TemporaryDirectory(dir=root.parent) as temporary:
        scratch = Path(temporary)
        for suffix, codec in FORMATS.items():
            subprocess.run(  # nosec B603: fixed ffmpeg arguments and synthetic paths
                [
                    ffmpeg,
                    "-nostdin",
                    "-v",
                    "error",
                    "-f",
                    "lavfi",
                    "-i",
                    f"anoisesrc=duration=5:sample_rate=44100:seed={SEED}",
                    "-ac",
                    "2",
                    *codec,
                    str(scratch / f"sample.{suffix}"),
                ],
                check=True,
            )
        # Frame n encodes the track index so the cover cache sees distinct images.
        filters = ["color=c=0x723527:s=480x480"]
        for bit in range(32):
            x, y = 40 + (bit % 8) * 50, 80 + (bit // 8) * 65
            box = f"drawbox=x={x}:y={y}:w=37:h=37:t=fill"
            filters.extend([f"{box}:c=black", f"{box}:c=white:enable='bitand(n,{1 << bit})'"])
        subprocess.run(  # nosec B603: fixed ffmpeg arguments and synthetic paths
            [
                ffmpeg,
                "-nostdin",
                "-v",
                "error",
                "-f",
                "lavfi",
                "-i",
                ",".join(filters),
                "-frames:v",
                str(tracks),
                "-start_number",
                "0",
                str(scratch / "%d.jpg"),
            ],
            check=True,
        )
        for index, row in enumerate(layout(tracks)):
            image = (scratch / f"{index}.jpg").read_bytes()
            suffix = row["format"]
            target = root / track_path(row)
            target.parent.mkdir(exist_ok=True)
            shutil.copyfile(scratch / f"sample.{suffix}", target)
            audio = File(target, easy=True)
            if audio.tags is None:
                audio.add_tags()
            for key in ("album", "artist", "title"):
                audio[key] = [row[key]]
            audio["albumartist"] = [row["artist"]]
            audio["tracknumber"] = [str(row["number"])]
            audio.save()
            audio = File(target)
            if suffix == "mp3":
                audio.tags.add(APIC(mime="image/jpeg", type=3, desc="Front", data=image))
            elif suffix == "flac":
                picture = Picture()
                picture.type, picture.mime, picture.data = 3, "image/jpeg", image
                audio.add_picture(picture)
            else:
                audio.tags["covr"] = [MP4Cover(image, imageformat=MP4Cover.FORMAT_JPEG)]
            audio.save()
            if target.stat().st_size < 65_536:
                raise RuntimeError(
                    f"Synthetic track is too short for a 64 KiB range: {target.name}"
                )


def snapshot(destination, tracks, cache=None):
    """Copy only expected, verified synthetic files into the directory mounted by Docker."""
    expected = expectations(tracks)
    paths = [track_path(row) for row in layout(tracks)]
    if cache is None:
        generate(destination, tracks)
        return expected
    cache.mkdir(parents=True, exist_ok=True)
    entry = cache / f"music-v{VERSION}-{tracks}"
    if not entry.exists():
        with TemporaryDirectory(dir=cache) as temporary:
            stage = Path(temporary) / "fixture"
            stage.mkdir()
            generate(stage / "music", tracks)
            hashes = {}
            for path in paths:
                with (stage / "music" / path).open("rb") as stream:
                    hashes[path.as_posix()] = hashlib.file_digest(stream, "sha256").hexdigest()
            (stage / "manifest.json").write_text(
                json.dumps({"expected": expected, "hashes": hashes})
            )
            try:
                stage.rename(entry)
            except OSError:
                if not entry.is_dir():
                    raise
    metadata = entry / "manifest.json"
    if metadata.resolve() != metadata:
        raise ValueError(f"Invalid synthetic dataset cache: {entry}")
    manifest = json.loads(metadata.read_text())
    if manifest["expected"] != expected:
        raise ValueError(f"Incompatible synthetic dataset cache: {entry}")
    destination.mkdir()
    for path in paths:
        source = entry / "music" / path
        if not source.is_file() or source.resolve() != source:
            raise ValueError(f"Invalid synthetic cache file: {path}")
        target = destination / path
        target.parent.mkdir(exist_ok=True)
        shutil.copyfile(source, target)
        with target.open("rb") as stream:
            if (
                hashlib.file_digest(stream, "sha256").hexdigest()
                != manifest["hashes"][path.as_posix()]
            ):
                raise ValueError(f"Changed synthetic cache file: {path}")
    return expected


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("output", type=Path)
    parser.add_argument("--size", choices=SIZES, default="small")
    parser.add_argument("--tracks", type=int)
    parser.add_argument("--cache", type=Path)
    args = parser.parse_args()
    tracks = args.tracks if args.tracks is not None else SIZES[args.size]
    if tracks < 1:
        parser.error("--tracks must be positive")
    print(json.dumps(snapshot(args.output, tracks, args.cache.resolve() if args.cache else None)))


if __name__ == "__main__":
    main()
