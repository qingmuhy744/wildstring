"""Decode and validate Google Ink CodedStrokeInputBatch binary payloads."""

import base64
import gzip
import math
import struct
import zlib

MAX_COMPRESSED_BYTES = 64 * 1024
MAX_DECOMPRESSED_BYTES = 256 * 1024
MAX_POINTS_PER_STROKE = 4096
MIN_X, MAX_X = -80.0, 880.0
MIN_Y, MAX_Y = -80.0, 8800.0


def _read_varint(data: bytes, pos: int) -> tuple[int, int]:
    result = 0
    shift = 0
    while True:
        if pos >= len(data) or shift >= 70:
            raise ValueError("Truncated or overflowed protobuf varint")
        byte = data[pos]
        pos += 1
        result |= (byte & 0x7F) << shift
        if not (byte & 0x80):
            return result, pos
        shift += 7


def _zigzag_decode(value: int) -> int:
    return (value >> 1) ^ -(value & 1)


def _zigzag_encode(value: int) -> int:
    return (value << 1) ^ (value >> 63) if value < 0 else (value << 1)


def _encode_varint(value: int) -> bytes:
    if value < 0:
        value &= (1 << 64) - 1
    out = bytearray()
    while value > 0x7F:
        out.append((value & 0x7F) | 0x80)
        value >>= 7
    out.append(value)
    return bytes(out)


def _skip_field(data: bytes, pos: int, wire_type: int) -> int:
    if wire_type == 0:
        _, pos = _read_varint(data, pos)
        return pos
    if wire_type == 1:
        pos += 8
    elif wire_type == 2:
        length, pos = _read_varint(data, pos)
        pos += length
    elif wire_type == 5:
        pos += 4
    else:
        raise ValueError(f"Unsupported protobuf wire type: {wire_type}")
    if pos > len(data):
        raise ValueError("Truncated protobuf field")
    return pos


def _decode_numeric_run(data: bytes) -> list[float]:
    pos = 0
    end = len(data)
    deltas: list[int] = []
    scale = 1.0
    offset = 0.0
    while pos < end:
        tag, pos = _read_varint(data, pos)
        field_num = tag >> 3
        wire_type = tag & 0x07
        if field_num == 1 and wire_type == 2:
            length, pos = _read_varint(data, pos)
            sub_end = pos + length
            if sub_end > end:
                raise ValueError("Truncated packed deltas")
            while pos < sub_end:
                raw, pos = _read_varint(data, pos)
                deltas.append(_zigzag_decode(raw))
                if len(deltas) > MAX_POINTS_PER_STROKE:
                    raise ValueError("Too many points in stroke")
        elif field_num == 1 and wire_type == 0:
            raw, pos = _read_varint(data, pos)
            deltas.append(_zigzag_decode(raw))
            if len(deltas) > MAX_POINTS_PER_STROKE:
                raise ValueError("Too many points in stroke")
        elif field_num == 2 and wire_type == 5:
            if pos + 4 > end:
                raise ValueError("Truncated float scale")
            (scale,) = struct.unpack_from("<f", data, pos)
            pos += 4
        elif field_num == 3 and wire_type == 5:
            if pos + 4 > end:
                raise ValueError("Truncated float offset")
            (offset,) = struct.unpack_from("<f", data, pos)
            pos += 4
        else:
            pos = _skip_field(data, pos, wire_type)
    if not math.isfinite(scale) or not math.isfinite(offset):
        raise ValueError("Non-finite numeric run parameters")
    values: list[float] = []
    acc = 0
    for delta in deltas:
        acc += delta
        value = offset + scale * acc
        if not math.isfinite(value):
            raise ValueError("Non-finite decoded coordinate")
        values.append(value)
    return values


def _decompress(raw: bytes) -> bytes:
    if raw[:2] == b"\x1f\x8b":
        decompressor = zlib.decompressobj(16 + zlib.MAX_WBITS)
        try:
            data = decompressor.decompress(raw, MAX_DECOMPRESSED_BYTES + 1)
            data += decompressor.flush(MAX_DECOMPRESSED_BYTES + 1 - len(data))
        except zlib.error as error:
            raise ValueError("Invalid gzip stroke payload") from error
        if len(data) > MAX_DECOMPRESSED_BYTES or not decompressor.eof:
            raise ValueError("Decompressed stroke payload exceeds limit")
        return data
    if len(raw) > MAX_DECOMPRESSED_BYTES:
        raise ValueError("Stroke payload exceeds limit")
    return raw


def decode_input_batch(inputs_b64: str) -> list[tuple[float, float, float]]:
    """Decode a base64 Google Ink CodedStrokeInputBatch into (x, y, pressure) tuples."""
    if not inputs_b64 or len(inputs_b64) > (MAX_COMPRESSED_BYTES * 4) // 3 + 16:
        raise ValueError("Invalid encoded stroke size")
    try:
        raw = base64.b64decode(inputs_b64, validate=True)
    except ValueError as error:
        raise ValueError("Invalid base64 stroke payload") from error
    if not raw or len(raw) > MAX_COMPRESSED_BYTES:
        raise ValueError("Compressed stroke payload exceeds limit")

    data = _decompress(raw)
    pos = 0
    end = len(data)
    xs: list[float] | None = None
    ys: list[float] | None = None
    elapsed: list[float] | None = None
    pressures: list[float] | None = None

    while pos < end:
        tag, pos = _read_varint(data, pos)
        field_num = tag >> 3
        wire_type = tag & 0x07
        if field_num in (1, 2, 3, 4, 5, 6, 11) and wire_type == 2:
            length, pos = _read_varint(data, pos)
            sub_end = pos + length
            if sub_end > end:
                raise ValueError("Truncated nested numeric run")
            chunk = data[pos:sub_end]
            pos = sub_end
            if field_num == 1:
                xs = _decode_numeric_run(chunk)
            elif field_num == 2:
                ys = _decode_numeric_run(chunk)
            elif field_num == 3:
                elapsed = _decode_numeric_run(chunk)
            elif field_num == 4:
                pressures = _decode_numeric_run(chunk)
        else:
            pos = _skip_field(data, pos, wire_type)

    if not xs or not ys:
        raise ValueError("Stroke is missing x/y coordinates")
    count = len(xs)
    if count != len(ys) or count > MAX_POINTS_PER_STROKE:
        raise ValueError("Mismatched or excessive stroke point count")
    if elapsed is not None and len(elapsed) != count:
        raise ValueError("Mismatched elapsed time count")
    if pressures is not None and len(pressures) != count:
        raise ValueError("Mismatched pressure count")

    points: list[tuple[float, float, float]] = []
    for i in range(count):
        x = xs[i]
        y = ys[i]
        if not (MIN_X <= x <= MAX_X and MIN_Y <= y <= MAX_Y):
            raise ValueError(f"Stroke coordinate out of page bounds: ({x}, {y})")
        if pressures is None or abs(pressures[i] + 1.0) <= 0.01:
            pressure = 0.5
        elif 0.0 <= pressures[i] <= 1.0:
            pressure = pressures[i]
        elif -0.005 <= pressures[i] <= 1.005:
            pressure = max(0.0, min(1.0, pressures[i]))
        else:
            raise ValueError(f"Stroke pressure out of bounds: {pressures[i]}")
        points.append((round(x, 3), round(y, 3), round(pressure, 4)))
    return points


def _encode_numeric_run(values: list[float], scale: float = 0.01) -> bytes:
    if not values:
        return b""
    offset = values[0]
    packed = bytearray()
    prev = 0
    for val in values:
        quantized = round((val - offset) / scale)
        packed.extend(_encode_varint(_zigzag_encode(quantized - prev)))
        prev = quantized
    out = bytearray()
    out.append((1 << 3) | 2)
    out.extend(_encode_varint(len(packed)))
    out.extend(packed)
    out.append((2 << 3) | 5)
    out.extend(struct.pack("<f", scale))
    out.append((3 << 3) | 5)
    out.extend(struct.pack("<f", offset))
    return bytes(out)


def encode_input_batch(
    points: list[tuple[float, float]],
    pressures: list[float] | None = None,
    elapsed_seconds: list[float] | None = None,
    tool_type: int = 3,
) -> str:
    """Encode points into a base64 gzipped CodedStrokeInputBatch (primarily for tests)."""
    if not points:
        raise ValueError("Cannot encode empty stroke")
    xs = [p[0] for p in points]
    ys = [p[1] for p in points]
    times = (
        elapsed_seconds if elapsed_seconds is not None else [i * 0.008 for i in range(len(points))]
    )
    msg = bytearray()
    for field_num, payload in (
        (1, _encode_numeric_run(xs, 0.01)),
        (2, _encode_numeric_run(ys, 0.01)),
        (3, _encode_numeric_run(times, 0.001)),
    ):
        msg.append((field_num << 3) | 2)
        msg.extend(_encode_varint(len(payload)))
        msg.extend(payload)
    if pressures is not None:
        payload = _encode_numeric_run(pressures, 0.001)
        msg.append((4 << 3) | 2)
        msg.extend(_encode_varint(len(payload)))
        msg.extend(payload)
    msg.append((7 << 3) | 0)
    msg.extend(_encode_varint(tool_type))
    compressed = gzip.compress(bytes(msg), mtime=0)
    return base64.b64encode(compressed).decode("ascii")
