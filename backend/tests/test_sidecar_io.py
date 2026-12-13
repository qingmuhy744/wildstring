from wildstring.library.sidecar_io import find_track_entry


def test_track_lookup_skips_malformed_entries_and_returns_first_matching_hash():
    first = {"sha256": "a" * 64, "title": "first"}
    tracks = [None, {}, {"sha256": "b" * 64}, first, {**first, "title": "second"}]
    assert find_track_entry(tracks, "a" * 64) == first
    assert find_track_entry(tracks, "c" * 64) is None
