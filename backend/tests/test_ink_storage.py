"""Tests for Google Ink CodedStrokeInputBatch validation and decoding."""

import base64
import gzip
import struct

import pytest

from wildstring.books.ink_storage import (
    MAX_DECOMPRESSED_BYTES,
    MAX_POINTS_PER_STROKE,
    decode_input_batch,
    encode_input_batch,
)


def test_roundtrip_gzipped_batch_preserves_coordinates_and_pressure():
    pts = [(200.5, 600.25), (250.75, 610.0), (800.0, 1200.5)]
    pressures = [0.2, 0.8, 0.5]
    encoded = encode_input_batch(pts, pressures=pressures)
    decoded = decode_input_batch(encoded)
    assert len(decoded) == 3
    for (ex, ey), ep, (dx, dy, dp) in zip(pts, pressures, decoded, strict=True):
        assert dx == pytest.approx(ex, abs=0.02)
        assert dy == pytest.approx(ey, abs=0.02)
        assert dp == pytest.approx(ep, abs=0.005)


def test_accepts_uncompressed_proto_and_defaults_pressure():
    pts = [(10.0, 20.0), (30.0, 40.0)]
    raw_gzip = base64.b64decode(encode_input_batch(pts))
    raw_proto = gzip.decompress(raw_gzip)
    decoded = decode_input_batch(base64.b64encode(raw_proto).decode("ascii"))
    assert decoded == [(10.0, 20.0, 0.5), (30.0, 40.0, 0.5)]


def test_no_pressure_sentinel_maps_to_default():
    encoded = encode_input_batch([(100.0, 100.0)], pressures=[-1.0])
    assert decode_input_batch(encoded) == [(100.0, 100.0, 0.5)]


def test_rejects_invalid_base64_and_corrupt_gzip():
    with pytest.raises(ValueError):
        decode_input_batch("not!valid!base64")
    with pytest.raises(ValueError):
        decode_input_batch(base64.b64encode(b"\x1f\x8b\x08\x00broken").decode("ascii"))


def test_rejects_out_of_bounds_and_too_many_points():
    with pytest.raises(ValueError):
        decode_input_batch(encode_input_batch([(-500.0, 10.0)]))
    with pytest.raises(ValueError):
        decode_input_batch(encode_input_batch([(10.0, 10.0)], pressures=[2.5]))
    too_many = [(float(i % 800), float(i)) for i in range(MAX_POINTS_PER_STROKE + 1)]
    with pytest.raises(ValueError):
        decode_input_batch(encode_input_batch(too_many))


def test_rejects_zip_bomb_payload():
    bomb = gzip.compress(b"\x00" * (MAX_DECOMPRESSED_BYTES + 1024), mtime=0)
    with pytest.raises(ValueError):
        decode_input_batch(base64.b64encode(bomb).decode("ascii"))


def test_skips_unknown_fields_and_rejects_non_finite_scale():
    # field 2 (scale) = NaN inside field 1 (x_stroke_space)
    bad_run = bytes([(2 << 3) | 5]) + struct.pack("<f", float("nan"))
    bad_msg = bytes([(1 << 3) | 2, len(bad_run)]) + bad_run
    with pytest.raises(ValueError):
        decode_input_batch(base64.b64encode(bad_msg).decode("ascii"))
