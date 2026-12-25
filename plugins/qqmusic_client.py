"""Self-contained pure-Python client for the QQ Music source plugin (stdlib only).

SPDX-License-Identifier: GPL-3.0-only

Protocol, device fingerprint, and QIMEI conventions are informed by QQMusicApi
(https://github.com/L-1124/QQMusicApi, GPL-3.0-or-later). The custom QRC
Triple-DES variant matches LDDC (https://github.com/chenmozhijin/LDDC,
GPL-3.0-only, Copyright 2024 沉默の金) and QQMusicDecoder.
"""

import base64
import hashlib
import json
import secrets
import time
import zlib
from contextlib import suppress
from dataclasses import dataclass, field, fields, replace
from datetime import UTC, datetime, timedelta
from pathlib import Path
from typing import Any
from urllib.parse import urlsplit
from uuid import UUID
from xml.sax.saxutils import escape

from wildstring.plugin_api import PluginError

ALLOWED_HOSTS = frozenset(
    {
        "u.y.qq.com",
        "c.y.qq.com",
        "c6.y.qq.com",
        "api.tencentmusic.com",
    }
)

MUSICU_URL = "https://u.y.qq.com/cgi-bin/musicu.fcg"
QIMEI_URL = "https://api.tencentmusic.com/tme/trpc/proxy"

_BATCH_SIZE = 20
_QIMEI_TTL_SECONDS = 86400

_ANDROID_CT = 11
_ANDROID_CV = 20_090_008
_ANDROID_APP_VERSION = "20.9.0.8"
_ANDROID_SDK_VERSION = "1.2.13.6"
_ANDROID_CHANNEL_ID = "10003505"
_ANDROID_PACKAGE_ID = "com.tencent.qqmusic"

_WEB_CT = 24
_WEB_CV = 4747474
_WEB_PLATFORM = "yqq.json"
_WEB_USER_AGENT = (
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
    "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
)

_QIMEI_APP_ID = "0AND0HD6FE4HY80F"
_QIMEI_EXTRA = f'{{"appKey":"{_QIMEI_APP_ID}"}}'
_QIMEI_APP_SALT = "ZdJqM15EeO2zWc08"
_QIMEI_HEADER_TAG = "qimei_qq_androidpzAuCmaFAaFaHrdakPjLIEqKrGnSOOvH"
_DEVICE_FIELD_PARAM = b"lvcwmSYVr2Axv1gn"
_DEVICE_FIELD_IV = b"Zs0ntDqG2jyhKN0c"
_HEX_CHARS = "0123456789abcdef"

_QIMEI_RSA_E = 65537
_QIMEI_RSA_N = (
    0xC4231830A2EB5FC2827170641E79D80FEC51BDA9A22E4B4AB37D1F205A4AE44D << 768
    | 0x928CDA25879F66A3429051663312A127FAF8A246BDAAF63918417E90D7C95B59 << 512
    | 0x08AA6A2D0F852E4A6770294A548AC1C2FE8F1F252FB826F4AC86AB9A00E7CE47 << 256
    | 0xD002A56E7C4B51EB889ACC60CA6ADBC9F72E81F4D31B1DD7464805264530AB1D
)

# ---------------------------------------------------------------------------
# Pure-Python FIPS-197 AES-128-CBC with PKCS#7 padding
# ---------------------------------------------------------------------------

_AES_SBOX = (
    0x63,
    0x7C,
    0x77,
    0x7B,
    0xF2,
    0x6B,
    0x6F,
    0xC5,
    0x30,
    0x01,
    0x67,
    0x2B,
    0xFE,
    0xD7,
    0xAB,
    0x76,
    0xCA,
    0x82,
    0xC9,
    0x7D,
    0xFA,
    0x59,
    0x47,
    0xF0,
    0xAD,
    0xD4,
    0xA2,
    0xAF,
    0x9C,
    0xA4,
    0x72,
    0xC0,
    0xB7,
    0xFD,
    0x93,
    0x26,
    0x36,
    0x3F,
    0xF7,
    0xCC,
    0x34,
    0xA5,
    0xE5,
    0xF1,
    0x71,
    0xD8,
    0x31,
    0x15,
    0x04,
    0xC7,
    0x23,
    0xC3,
    0x18,
    0x96,
    0x05,
    0x9A,
    0x07,
    0x12,
    0x80,
    0xE2,
    0xEB,
    0x27,
    0xB2,
    0x75,
    0x09,
    0x83,
    0x2C,
    0x1A,
    0x1B,
    0x6E,
    0x5A,
    0xA0,
    0x52,
    0x3B,
    0xD6,
    0xB3,
    0x29,
    0xE3,
    0x2F,
    0x84,
    0x53,
    0xD1,
    0x00,
    0xED,
    0x20,
    0xFC,
    0xB1,
    0x5B,
    0x6A,
    0xCB,
    0xBE,
    0x39,
    0x4A,
    0x4C,
    0x58,
    0xCF,
    0xD0,
    0xEF,
    0xAA,
    0xFB,
    0x43,
    0x4D,
    0x33,
    0x85,
    0x45,
    0xF9,
    0x02,
    0x7F,
    0x50,
    0x3C,
    0x9F,
    0xA8,
    0x51,
    0xA3,
    0x40,
    0x8F,
    0x92,
    0x9D,
    0x38,
    0xF5,
    0xBC,
    0xB6,
    0xDA,
    0x21,
    0x10,
    0xFF,
    0xF3,
    0xD2,
    0xCD,
    0x0C,
    0x13,
    0xEC,
    0x5F,
    0x97,
    0x44,
    0x17,
    0xC4,
    0xA7,
    0x7E,
    0x3D,
    0x64,
    0x5D,
    0x19,
    0x73,
    0x60,
    0x81,
    0x4F,
    0xDC,
    0x22,
    0x2A,
    0x90,
    0x88,
    0x46,
    0xEE,
    0xB8,
    0x14,
    0xDE,
    0x5E,
    0x0B,
    0xDB,
    0xE0,
    0x32,
    0x3A,
    0x0A,
    0x49,
    0x06,
    0x24,
    0x5C,
    0xC2,
    0xD3,
    0xAC,
    0x62,
    0x91,
    0x95,
    0xE4,
    0x79,
    0xE7,
    0xC8,
    0x37,
    0x6D,
    0x8D,
    0xD5,
    0x4E,
    0xA9,
    0x6C,
    0x56,
    0xF4,
    0xEA,
    0x65,
    0x7A,
    0xAE,
    0x08,
    0xBA,
    0x78,
    0x25,
    0x2E,
    0x1C,
    0xA6,
    0xB4,
    0xC6,
    0xE8,
    0xDD,
    0x74,
    0x1F,
    0x4B,
    0xBD,
    0x8B,
    0x8A,
    0x70,
    0x3E,
    0xB5,
    0x66,
    0x48,
    0x03,
    0xF6,
    0x0E,
    0x61,
    0x35,
    0x57,
    0xB9,
    0x86,
    0xC1,
    0x1D,
    0x9E,
    0xE1,
    0xF8,
    0x98,
    0x11,
    0x69,
    0xD9,
    0x8E,
    0x94,
    0x9B,
    0x1E,
    0x87,
    0xE9,
    0xCE,
    0x55,
    0x28,
    0xDF,
    0x8C,
    0xA1,
    0x89,
    0x0D,
    0xBF,
    0xE6,
    0x42,
    0x68,
    0x41,
    0x99,
    0x2D,
    0x0F,
    0xB0,
    0x54,
    0xBB,
    0x16,
)
_AES_RCON = (0x01, 0x02, 0x04, 0x08, 0x10, 0x20, 0x40, 0x80, 0x1B, 0x36)


def _xtime(value: int) -> int:
    return ((value << 1) ^ 0x1B) & 0xFF if value & 0x80 else (value << 1) & 0xFF


def _aes_128_expand_key(cipher_param: bytes) -> list[list[int]]:
    if len(cipher_param) != 16:
        raise ValueError("AES-128 requires a 16-byte key")
    words = [list(cipher_param[idx : idx + 4]) for idx in range(0, 16, 4)]
    for idx in range(4, 44):
        temp = words[idx - 1][:]
        if idx % 4 == 0:
            temp = [_AES_SBOX[temp[(pos + 1) % 4]] for pos in range(4)]
            temp[0] ^= _AES_RCON[(idx // 4) - 1]
        prev = words[idx - 4]
        words.append([prev[pos] ^ temp[pos] for pos in range(4)])
    return [
        [byte for word in words[round_idx * 4 : (round_idx + 1) * 4] for byte in word]
        for round_idx in range(11)
    ]


def _aes_128_encrypt_block(block: bytes, round_keys: list[list[int]]) -> bytes:
    state = [block[idx] ^ round_keys[0][idx] for idx in range(16)]
    for round_idx in range(1, 10):
        state = [_AES_SBOX[byte] for byte in state]
        state = [
            state[0],
            state[5],
            state[10],
            state[15],
            state[4],
            state[9],
            state[14],
            state[3],
            state[8],
            state[13],
            state[2],
            state[7],
            state[12],
            state[1],
            state[6],
            state[11],
        ]
        mixed = [0] * 16
        for col in range(0, 16, 4):
            a0, a1, a2, a3 = state[col], state[col + 1], state[col + 2], state[col + 3]
            xor_all = a0 ^ a1 ^ a2 ^ a3
            mixed[col] = a0 ^ xor_all ^ _xtime(a0 ^ a1)
            mixed[col + 1] = a1 ^ xor_all ^ _xtime(a1 ^ a2)
            mixed[col + 2] = a2 ^ xor_all ^ _xtime(a2 ^ a3)
            mixed[col + 3] = a3 ^ xor_all ^ _xtime(a3 ^ a0)
        rk = round_keys[round_idx]
        state = [mixed[idx] ^ rk[idx] for idx in range(16)]
    state = [_AES_SBOX[byte] for byte in state]
    state = [
        state[0],
        state[5],
        state[10],
        state[15],
        state[4],
        state[9],
        state[14],
        state[3],
        state[8],
        state[13],
        state[2],
        state[7],
        state[12],
        state[1],
        state[6],
        state[11],
    ]
    rk = round_keys[10]
    return bytes(state[idx] ^ rk[idx] for idx in range(16))


def aes_128_cbc_encrypt(cipher_param: bytes, plaintext: bytes, iv: bytes | None = None) -> bytes:
    """Encrypt plaintext using FIPS-197 AES-128-CBC with PKCS#7 padding."""
    iv_bytes = cipher_param if iv is None else iv
    if len(iv_bytes) != 16:
        raise ValueError("AES-128-CBC requires a 16-byte IV")
    round_keys = _aes_128_expand_key(cipher_param)
    pad_len = 16 - (len(plaintext) % 16)
    padded = plaintext + bytes([pad_len]) * pad_len
    prev = iv_bytes
    chunks: list[bytes] = []
    for offset in range(0, len(padded), 16):
        xored = bytes(padded[offset + pos] ^ prev[pos] for pos in range(16))
        prev = _aes_128_encrypt_block(xored, round_keys)
        chunks.append(prev)
    return b"".join(chunks)


def rsa_pkcs1v15_encrypt(plaintext: bytes) -> bytes:
    """Encrypt a short payload with the QIMEI RSA-1024 public key (PKCS#1 v1.5)."""
    block_size = (_QIMEI_RSA_N.bit_length() + 7) // 8
    if len(plaintext) > block_size - 11:
        raise ValueError("Plaintext too long for RSA-1024 PKCS#1 v1.5 block")
    padding_len = block_size - len(plaintext) - 3
    padding_bytes = bytes(secrets.randbelow(255) + 1 for _ in range(padding_len))
    encoded_block = b"\x00\x02" + padding_bytes + b"\x00" + plaintext
    cipher_int = pow(int.from_bytes(encoded_block, "big"), _QIMEI_RSA_E, _QIMEI_RSA_N)
    return cipher_int.to_bytes(block_size, "big")


def calc_device_oz(android_id: str) -> str:
    """Compute QIMEI reserved device field oz from Android ID."""
    return base64.b64encode(
        aes_128_cbc_encrypt(_DEVICE_FIELD_PARAM, android_id.encode("utf-8"), _DEVICE_FIELD_IV)
    ).decode("ascii")


def calc_device_oo(model: str) -> str:
    """Compute QIMEI reserved device field oo from device model."""
    return base64.b64encode(
        aes_128_cbc_encrypt(_DEVICE_FIELD_PARAM, model.encode("utf-8"), _DEVICE_FIELD_IV)
    ).decode("ascii")


def _md5_hex(*parts: str | bytes) -> str:
    digest = hashlib.md5(usedforsecurity=False)
    for item in parts:
        if isinstance(item, bytes):
            digest.update(item)
        else:
            digest.update(item.encode("utf-8"))
    return digest.hexdigest()


# ---------------------------------------------------------------------------
# Custom QQ Music QRC Triple-DES variant (intentional S-box / PC-2 quirks)
# ---------------------------------------------------------------------------

_QRC_ENCRYPT = 1
_QRC_DECRYPT = 0
_QRC_3DES_PARAM = b"!@#)(*$%123ZXC!@!@#)(NHL"

_QRC_SBOX = (
    # sbox1
    (
        14,
        4,
        13,
        1,
        2,
        15,
        11,
        8,
        3,
        10,
        6,
        12,
        5,
        9,
        0,
        7,
        0,
        15,
        7,
        4,
        14,
        2,
        13,
        1,
        10,
        6,
        12,
        11,
        9,
        5,
        3,
        8,
        4,
        1,
        14,
        8,
        13,
        6,
        2,
        11,
        15,
        12,
        9,
        7,
        3,
        10,
        5,
        0,
        15,
        12,
        8,
        2,
        4,
        9,
        1,
        7,
        5,
        11,
        3,
        14,
        10,
        0,
        6,
        13,
    ),
    # sbox2 (intentional quirk: 15 at index 23)
    (
        15,
        1,
        8,
        14,
        6,
        11,
        3,
        4,
        9,
        7,
        2,
        13,
        12,
        0,
        5,
        10,
        3,
        13,
        4,
        7,
        15,
        2,
        8,
        15,
        12,
        0,
        1,
        10,
        6,
        9,
        11,
        5,
        0,
        14,
        7,
        11,
        10,
        4,
        13,
        1,
        5,
        8,
        12,
        6,
        9,
        3,
        2,
        15,
        13,
        8,
        10,
        1,
        3,
        15,
        4,
        2,
        11,
        6,
        7,
        12,
        0,
        5,
        14,
        9,
    ),
    # sbox3
    (
        10,
        0,
        9,
        14,
        6,
        3,
        15,
        5,
        1,
        13,
        12,
        7,
        11,
        4,
        2,
        8,
        13,
        7,
        0,
        9,
        3,
        4,
        6,
        10,
        2,
        8,
        5,
        14,
        12,
        11,
        15,
        1,
        13,
        6,
        4,
        9,
        8,
        15,
        3,
        0,
        11,
        1,
        2,
        12,
        5,
        10,
        14,
        7,
        1,
        10,
        13,
        0,
        6,
        9,
        8,
        7,
        4,
        15,
        14,
        3,
        11,
        5,
        2,
        12,
    ),
    # sbox4 (intentional quirk: 10, 10 at indices 52, 53)
    (
        7,
        13,
        14,
        3,
        0,
        6,
        9,
        10,
        1,
        2,
        8,
        5,
        11,
        12,
        4,
        15,
        13,
        8,
        11,
        5,
        6,
        15,
        0,
        3,
        4,
        7,
        2,
        12,
        1,
        10,
        14,
        9,
        10,
        6,
        9,
        0,
        12,
        11,
        7,
        13,
        15,
        1,
        3,
        14,
        5,
        2,
        8,
        4,
        3,
        15,
        0,
        6,
        10,
        10,
        13,
        8,
        9,
        4,
        5,
        11,
        12,
        7,
        2,
        14,
    ),
    # sbox5
    (
        2,
        12,
        4,
        1,
        7,
        10,
        11,
        6,
        8,
        5,
        3,
        15,
        13,
        0,
        14,
        9,
        14,
        11,
        2,
        12,
        4,
        7,
        13,
        1,
        5,
        0,
        15,
        10,
        3,
        9,
        8,
        6,
        4,
        2,
        1,
        11,
        10,
        13,
        7,
        8,
        15,
        9,
        12,
        5,
        6,
        3,
        0,
        14,
        11,
        8,
        12,
        7,
        1,
        14,
        2,
        13,
        6,
        15,
        0,
        9,
        10,
        4,
        5,
        3,
    ),
    # sbox6
    (
        12,
        1,
        10,
        15,
        9,
        2,
        6,
        8,
        0,
        13,
        3,
        4,
        14,
        7,
        5,
        11,
        10,
        15,
        4,
        2,
        7,
        12,
        9,
        5,
        6,
        1,
        13,
        14,
        0,
        11,
        3,
        8,
        9,
        14,
        15,
        5,
        2,
        8,
        12,
        3,
        7,
        0,
        4,
        10,
        1,
        13,
        11,
        6,
        4,
        3,
        2,
        12,
        9,
        5,
        15,
        10,
        11,
        14,
        1,
        7,
        6,
        0,
        8,
        13,
    ),
    # sbox7
    (
        4,
        11,
        2,
        14,
        15,
        0,
        8,
        13,
        3,
        12,
        9,
        7,
        5,
        10,
        6,
        1,
        13,
        0,
        11,
        7,
        4,
        9,
        1,
        10,
        14,
        3,
        5,
        12,
        2,
        15,
        8,
        6,
        1,
        4,
        11,
        13,
        12,
        3,
        7,
        14,
        10,
        15,
        6,
        8,
        0,
        5,
        9,
        2,
        6,
        11,
        13,
        8,
        1,
        4,
        10,
        7,
        9,
        5,
        0,
        15,
        14,
        2,
        3,
        12,
    ),
    # sbox8
    (
        13,
        2,
        8,
        4,
        6,
        15,
        11,
        1,
        10,
        9,
        3,
        14,
        5,
        0,
        12,
        7,
        1,
        15,
        13,
        8,
        10,
        3,
        7,
        4,
        12,
        5,
        6,
        11,
        0,
        14,
        9,
        2,
        7,
        11,
        4,
        1,
        9,
        12,
        14,
        2,
        0,
        6,
        10,
        13,
        15,
        3,
        5,
        8,
        2,
        1,
        14,
        7,
        4,
        10,
        8,
        13,
        15,
        12,
        9,
        0,
        3,
        5,
        6,
        11,
    ),
)

_DES_P_SHIFTS = (
    16,
    25,
    12,
    11,
    3,
    20,
    4,
    15,
    31,
    17,
    9,
    6,
    27,
    14,
    1,
    22,
    30,
    24,
    8,
    18,
    0,
    5,
    29,
    23,
    13,
    19,
    2,
    26,
    10,
    21,
    28,
    7,
)
_DES_RND_SHIFT = (1, 1, 2, 2, 2, 2, 2, 2, 1, 2, 2, 2, 2, 2, 2, 1)
_DES_PC1_C = (
    56,
    48,
    40,
    32,
    24,
    16,
    8,
    0,
    57,
    49,
    41,
    33,
    25,
    17,
    9,
    1,
    58,
    50,
    42,
    34,
    26,
    18,
    10,
    2,
    59,
    51,
    43,
    35,
)
_DES_PC1_D = (
    62,
    54,
    46,
    38,
    30,
    22,
    14,
    6,
    61,
    53,
    45,
    37,
    29,
    21,
    13,
    5,
    60,
    52,
    44,
    36,
    28,
    20,
    12,
    4,
    27,
    19,
    11,
    3,
)
_DES_PC2 = (
    13,
    16,
    10,
    23,
    0,
    4,
    2,
    27,
    14,
    5,
    20,
    9,
    22,
    18,
    11,
    3,
    25,
    7,
    15,
    6,
    26,
    19,
    12,
    1,
    40,
    51,
    30,
    36,
    46,
    54,
    29,
    39,
    50,
    44,
    32,
    47,
    43,
    48,
    38,
    55,
    33,
    52,
    45,
    41,
    49,
    35,
    28,
    31,
)


def _des_sbox_bit(value: int) -> int:
    return (value & 32) | ((value & 31) >> 1) | ((value & 1) << 4)


def _des_ip(block: bytes | bytearray) -> tuple[int, int]:
    v0 = block[0] | (block[1] << 8) | (block[2] << 16) | (block[3] << 24)
    v1 = block[4] | (block[5] << 8) | (block[6] << 16) | (block[7] << 24)
    s0 = 0
    s1 = 0
    pos = 31
    for shift in (6, 4, 2, 0):
        for word, offset in (
            (v1, shift),
            (v1, shift + 8),
            (v1, shift + 16),
            (v1, shift + 24),
            (v0, shift),
            (v0, shift + 8),
            (v0, shift + 16),
            (v0, shift + 24),
        ):
            s0 |= ((word >> offset) & 1) << pos
            s1 |= ((word >> (offset + 1)) & 1) << pos
            pos -= 1
    return s0, s1


def _des_fp(s0: int, s1: int) -> bytearray:
    data = bytearray(8)
    order = (3, 2, 1, 0, 7, 6, 5, 4)
    for row, dst in enumerate(order):
        shift_base = 24 + row
        value = 0
        out_bit = 7
        for step in (24, 16, 8, 0):
            s_shift = (shift_base - 24) + step
            value |= ((s1 >> s_shift) & 1) << out_bit
            value |= ((s0 >> s_shift) & 1) << (out_bit - 1)
            out_bit -= 2
        data[dst] = value
    return data


def _des_f(state: int, subkey: list[int]) -> int:
    t1 = (
        ((state & 1) << 31)
        | ((state & 0xF8000000) >> 1)
        | ((state & 0x1F800000) >> 3)
        | ((state & 0x01F80000) >> 5)
        | ((state & 0x001F8000) >> 7)
    )
    t2 = (
        ((state & 0x0001F800) << 15)
        | ((state & 0x00001F80) << 13)
        | ((state & 0x000001F8) << 11)
        | ((state & 0x0000001F) << 9)
        | ((state & 0x80000000) >> 23)
    )
    k0 = ((t1 >> 24) & 0xFF) ^ subkey[0]
    k1 = ((t1 >> 16) & 0xFF) ^ subkey[1]
    k2 = ((t1 >> 8) & 0xFF) ^ subkey[2]
    k3 = ((t2 >> 24) & 0xFF) ^ subkey[3]
    k4 = ((t2 >> 16) & 0xFF) ^ subkey[4]
    k5 = ((t2 >> 8) & 0xFF) ^ subkey[5]

    substituted = (
        (_QRC_SBOX[0][_des_sbox_bit(k0 >> 2)] << 28)
        | (_QRC_SBOX[1][_des_sbox_bit(((k0 & 0x03) << 4) | (k1 >> 4))] << 24)
        | (_QRC_SBOX[2][_des_sbox_bit(((k1 & 0x0F) << 2) | (k2 >> 6))] << 20)
        | (_QRC_SBOX[3][_des_sbox_bit(k2 & 0x3F)] << 16)
        | (_QRC_SBOX[4][_des_sbox_bit(k3 >> 2)] << 12)
        | (_QRC_SBOX[5][_des_sbox_bit(((k3 & 0x03) << 4) | (k4 >> 4))] << 8)
        | (_QRC_SBOX[6][_des_sbox_bit(((k4 & 0x0F) << 2) | (k5 >> 6))] << 4)
        | _QRC_SBOX[7][_des_sbox_bit(k5 & 0x3F)]
    )
    result = 0
    for idx, shift in enumerate(_DES_P_SHIFTS):
        result |= ((substituted >> shift) & 1) << (31 - idx)
    return result


def _des_key_schedule(block: bytes, mode: int) -> list[list[int]]:
    schedule = [[0] * 6 for _ in range(16)]
    v0 = block[0] | (block[1] << 8) | (block[2] << 16) | (block[3] << 24)
    v1 = block[4] | (block[5] << 8) | (block[6] << 16) | (block[7] << 24)

    reg_c = 0
    for idx, bit_idx in enumerate(_DES_PC1_C):
        bit = ((v0 >> (31 - bit_idx)) & 1) if bit_idx < 32 else ((v1 >> (63 - bit_idx)) & 1)
        reg_c |= bit << (31 - idx)

    reg_d = 0
    for idx, bit_idx in enumerate(_DES_PC1_D):
        bit = ((v0 >> (31 - bit_idx)) & 1) if bit_idx < 32 else ((v1 >> (63 - bit_idx)) & 1)
        reg_d |= bit << (31 - idx)

    for round_idx in range(16):
        shift = _DES_RND_SHIFT[round_idx]
        reg_c = ((reg_c << shift) | (reg_c >> (28 - shift))) & 0xFFFFFFF0
        reg_d = ((reg_d << shift) | (reg_d >> (28 - shift))) & 0xFFFFFFF0
        target = 15 - round_idx if mode == _QRC_DECRYPT else round_idx
        row = schedule[target]
        for idx in range(24):
            bit = (reg_c >> (31 - _DES_PC2[idx])) & 1
            row[idx // 8] |= bit << (7 - (idx % 8))
        for idx in range(24, 48):
            # Intentional QQ Music PC-2 offset quirk (-27 instead of -28).
            bit = (reg_d >> (31 - (_DES_PC2[idx] - 27))) & 1
            row[idx // 8] |= bit << (7 - (idx % 8))
    return schedule


def _des_crypt(block: bytes | bytearray, subkeys: list[list[int]]) -> bytearray:
    s0, s1 = _des_ip(block)
    for round_idx in range(15):
        prev_s1 = s1
        s1 = _des_f(s1, subkeys[round_idx]) ^ s0
        s0 = prev_s1
    s0 = _des_f(s1, subkeys[15]) ^ s0
    return _des_fp(s0, s1)


def _tripledes_setup(triple_param: bytes, mode: int) -> list[list[list[int]]]:
    if mode == _QRC_ENCRYPT:
        return [
            _des_key_schedule(triple_param[0:8], _QRC_ENCRYPT),
            _des_key_schedule(triple_param[8:16], _QRC_DECRYPT),
            _des_key_schedule(triple_param[16:24], _QRC_ENCRYPT),
        ]
    return [
        _des_key_schedule(triple_param[16:24], _QRC_DECRYPT),
        _des_key_schedule(triple_param[8:16], _QRC_ENCRYPT),
        _des_key_schedule(triple_param[0:8], _QRC_DECRYPT),
    ]


_QRC_DECRYPT_SCHEDULE = _tripledes_setup(_QRC_3DES_PARAM, _QRC_DECRYPT)


def qrc_decrypt(encrypted_qrc: str | bytearray | bytes) -> str:
    """Decrypt hex or raw QQ Music QRC ciphertext and decompress UTF-8 lyrics."""
    if not encrypted_qrc:
        return ""
    if isinstance(encrypted_qrc, str):
        encrypted_bytes = bytes.fromhex(encrypted_qrc)
    elif isinstance(encrypted_qrc, bytes | bytearray):
        encrypted_bytes = bytes(encrypted_qrc)
    else:
        raise TypeError("Unsupported encrypted QRC type")
    if len(encrypted_bytes) % 8 != 0:
        raise ValueError("Encrypted QRC length must be a multiple of 8 bytes")
    decrypted_chunks: list[bytes] = []
    for offset in range(0, len(encrypted_bytes), 8):
        block = bytearray(encrypted_bytes[offset : offset + 8])
        for subkeys in _QRC_DECRYPT_SCHEDULE:
            block = _des_crypt(block, subkeys)
        decrypted_chunks.append(bytes(block))
    return zlib.decompress(b"".join(decrypted_chunks)).decode("utf-8")


# ---------------------------------------------------------------------------
# Virtual Android device profiles, QIMEI, and session cache persistence
# ---------------------------------------------------------------------------


@dataclass
class _OSVersion:
    incremental: str
    release: str
    codename: str
    sdk: int


@dataclass
class _DeviceProfile:
    display: str
    product: str
    device: str
    board: str
    model: str
    fingerprint: str
    proc_version: str
    brand: str
    manufacturer: str
    host: str
    first_api_level: int
    version: _OSVersion
    vendor_name: str
    vendor_os_name: str


@dataclass
class _Device(_DeviceProfile):
    boot_id: str
    imei: str
    bootloader: str
    base_band: str
    sim_info: str
    os_type: str
    mac_address: str
    wifi_bssid: str
    wifi_ssid: str
    imsi_md5: list[int]
    android_id: str
    apn: str
    open_udid: str
    open_udid2: str
    version: _OSVersion = field(repr=False)


_DEVICE_PROFILES = (
    _DeviceProfile(
        display="PD2408D_A_16.1.18.2.W10",
        product="PD2408",
        device="PD2408",
        board="sun",
        model="V2408A",
        fingerprint="vivo/PD2408/PD2408:15/AP3A.240905.015.A2/compiler250423182036:user/release-keys",
        proc_version=(
            "Linux localhost 6.6.89-android15-8-g1f71897ac249-abogki467805059-4k "
            "#1 SMP PREEMPT Thu Dec 11 01:56:00 UTC 2025 aarch64"
        ),
        brand="vivo",
        manufacturer="vivo",
        host="comdg01150014",
        first_api_level=35,
        version=_OSVersion(
            incremental="compiler250423182036", release="15", codename="REL", sdk=35
        ),
        vendor_name="OriginOS",
        vendor_os_name="OriginOS 5.0",
    ),
    _DeviceProfile(
        display="OS3.0.260511.1.WOCCNXM.STABLE-OS31",
        product="dada",
        device="dada",
        board="sun",
        model="24129PN74C",
        fingerprint=(
            "Xiaomi/dada/dada:16/BP2A.250605.031.A3/OS3.0.260511.1.WOCCNXM.STABLE-OS31:user/release-keys"
        ),
        proc_version="",
        brand="Xiaomi",
        manufacturer="Xiaomi",
        host="",
        first_api_level=35,
        version=_OSVersion(
            incremental="OS3.0.260511.1.WOCCNXM.STABLE-OS31", release="16", codename="REL", sdk=36
        ),
        vendor_name="Xiaomi",
        vendor_os_name="HyperOS 3.0",
    ),
    _DeviceProfile(
        display="V.1ab312a_1-2a261",
        product="PKB110",
        device="OP5A3DL1",
        board="mt6991",
        model="PKB110",
        fingerprint="OPPO/PKB110/OP5A3DL1:15/AP3A.240617.008/V.1ab312a_1-2a261:user/release-keys",
        proc_version="",
        brand="OPPO",
        manufacturer="OPPO",
        host="",
        first_api_level=35,
        version=_OSVersion(incremental="V.1ab312a_1-2a261", release="15", codename="REL", sdk=35),
        vendor_name="ColorOS",
        vendor_os_name="ColorOS 15",
    ),
)

_STATIC_DEVICE_FIELDS = frozenset(item.name for item in fields(_Device))


def _random_imei() -> str:
    digits = [secrets.randbelow(10) for _ in range(14)]
    total = 0
    for idx, digit in enumerate(digits):
        val = digit
        if idx % 2 == 1:
            val *= 2
            if val > 9:
                val -= 9
        total += val
    digits.append((10 - (total % 10)) % 10)
    return "".join(str(digit) for digit in digits)


def _random_mac() -> str:
    octets = [0x02, *(secrets.randbelow(256) for _ in range(5))]
    return ":".join(f"{octet:02X}" for octet in octets)


def _generate_device() -> _Device:
    profile = secrets.choice(_DEVICE_PROFILES)
    return _Device(
        display=profile.display,
        product=profile.product,
        device=profile.device,
        board=profile.board,
        model=profile.model,
        fingerprint=profile.fingerprint,
        proc_version=profile.proc_version,
        brand=profile.brand,
        manufacturer=profile.manufacturer,
        host=profile.host,
        first_api_level=profile.first_api_level,
        version=replace(profile.version),
        vendor_name=profile.vendor_name,
        vendor_os_name=profile.vendor_os_name,
        boot_id=str(UUID(int=secrets.randbits(128), version=4)),
        imei=_random_imei(),
        bootloader="U-boot",
        base_band="",
        sim_info="T-Mobile",
        os_type="android",
        mac_address=_random_mac(),
        wifi_bssid=_random_mac(),
        wifi_ssid="<unknown ssid>",
        imsi_md5=list(secrets.token_bytes(16)),
        android_id=f"{secrets.randbits(64):016x}",
        apn="wifi",
        open_udid=UUID(int=secrets.randbits(128), version=4).hex,
        open_udid2=UUID(int=secrets.randbits(128), version=4).hex,
    )


def _save_json(path: Path, data: dict[str, Any]) -> None:
    with suppress(OSError):
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(json.dumps(data, ensure_ascii=False), encoding="utf-8")


def _load_json_dict(path: Path) -> dict[str, Any]:
    if not path.exists():
        return {}
    try:
        loaded = json.loads(path.read_text(encoding="utf-8"))
        return loaded if isinstance(loaded, dict) else {}
    except (OSError, ValueError, TypeError):
        return {}


def _save_device(path: Path, device: _Device) -> None:
    payload = {name: getattr(device, name) for name in _STATIC_DEVICE_FIELDS}
    payload["version"] = dict(device.version.__dict__)
    _save_json(path, payload)


def _load_device_and_cache(directory: Path) -> tuple[_Device, dict[str, Any], Path]:
    directory.mkdir(parents=True, exist_ok=True)
    device_path = directory / "qqmusic-device.json"
    cache_path = directory / "qqmusic-device.cache.json"
    cache = _load_json_dict(cache_path)

    if not device_path.exists():
        device = _generate_device()
        _save_device(device_path, device)
        return device, cache, cache_path

    raw_data = _load_json_dict(device_path)
    cache_dirty = False
    if raw_data.get("qimei") and raw_data.get("qimei36") and not cache.get("qimei"):
        cache["qimei"] = {
            "q16": str(raw_data["qimei"]),
            "q36": str(raw_data["qimei36"]),
            "saved_at": int(raw_data.get("qimei_save_time") or time.time()),
        }
        cache_dirty = True
    if raw_data.get("session_uid") and raw_data.get("session_sid") and not cache.get("session"):
        cache["session"] = {
            "uid": str(raw_data["session_uid"]),
            "sid": str(raw_data["session_sid"]),
            "saved_at": int(raw_data.get("session_save_time") or time.time()),
        }
        cache_dirty = True
    if cache_dirty:
        _save_json(cache_path, cache)

    device_data = {name: raw_data[name] for name in _STATIC_DEVICE_FIELDS if name in raw_data}
    if set(device_data) != _STATIC_DEVICE_FIELDS:
        generated = _generate_device()
        merged = {name: getattr(generated, name) for name in _STATIC_DEVICE_FIELDS}
        merged.update(device_data)
        device_data = merged
    if isinstance(device_data.get("version"), dict):
        try:
            device_data["version"] = _OSVersion(**device_data["version"])
        except TypeError:
            device_data["version"] = _generate_device().version
    device = _Device(**device_data)
    if set(raw_data) != _STATIC_DEVICE_FIELDS:
        _save_device(device_path, device)
    return device, cache, cache_path


def _post_json(
    context: Any,
    url: str,
    payload: dict[str, Any],
    headers: dict[str, str],
) -> dict[str, Any]:
    if urlsplit(url).hostname not in ALLOWED_HOSTS:
        raise PluginError("source_plugin_endpoint_rejected")
    result = context.http(url, payload=payload, headers=headers, rate_codes=(429, 2001))
    if not isinstance(result, dict):
        raise PluginError("source_plugin_invalid_response")
    return result


def _check_cgi_envelope(result: dict[str, Any]) -> None:
    if any(
        isinstance(item, dict) and item.get("code") in (429, 2001)
        for key, item in result.items()
        if key.startswith("req_")
    ):
        raise PluginError("source_plugin_rate_limited", upstream_429=True, retry_after=900)
    code = result.get("code", 0)
    if type(code) is not int:
        raise PluginError("source_plugin_invalid_response")
    if code != 0:
        raise PluginError("source_plugin_auth_or_rejected")


def _compact_json(data: dict[str, Any]) -> str:
    return json.dumps(data, separators=(",", ":"), ensure_ascii=False)


def _random_beacon_id() -> str:
    month_prefix = datetime.now(UTC).strftime("%Y-%m-") + "01"
    rand1 = secrets.randbelow(900000) + 100000
    rand2 = secrets.randbelow(900000000) + 100000000
    stamped = {1, 2, 13, 14, 17, 18, 21, 22, 25, 26, 29, 30, 33, 34, 37, 38}
    parts: list[str] = []
    for idx in range(1, 41):
        if idx in stamped:
            parts.append(f"k{idx}:{month_prefix}{rand1}.{rand2}")
        elif idx == 3:
            parts.append("k3:0000000000000000")
        elif idx == 4:
            nonce_hex = "".join(secrets.choice(_HEX_CHARS[1:]) for _ in range(16))
            parts.append(f"k4:{nonce_hex}")
        else:
            parts.append(f"k{idx}:{secrets.randbelow(10000)}")
    return ";".join(parts) + ";"


def _private_ip_for_device(android_id: str) -> str:
    digest = bytes.fromhex(_md5_hex(android_id))
    return f"192.168.{digest[0]}.{digest[1] % 253 + 2}"


def _build_qimei_request(device: _Device) -> tuple[dict[str, str], dict[str, Any]]:
    offset_seconds = secrets.randbelow(14401)
    reserved = {
        "harmony": "1" if device.vendor_os_name.lower().startswith("harmonyos") else "0",
        "clone": "0",
        "containe": "",
        "oz": calc_device_oz(device.android_id),
        "oo": calc_device_oo(device.model),
        "kelong": "0",
        "ip": _private_ip_for_device(device.android_id),
        "uptimes": (datetime.now(UTC) - timedelta(seconds=offset_seconds)).strftime(
            "%Y-%m-%d %H:%M:%S"
        ),
        "multiUser": "0",
        "bod": device.board,
        "brd": device.brand,
        "dv": device.device,
        "firstLevel": str(device.first_api_level),
        "manufact": device.manufacturer or device.brand,
        "name": device.product,
        "host": device.host,
        "kernel": device.proc_version,
        "pre": "0",
        "av": _ANDROID_APP_VERSION,
        "ch": "",
    }
    raw_body = {
        "androidId": device.android_id,
        "platformId": 1,
        "appKey": _QIMEI_APP_ID,
        "appVersion": _ANDROID_APP_VERSION,
        "beaconIdSrc": _random_beacon_id(),
        "brand": device.brand,
        "channelId": _ANDROID_CHANNEL_ID,
        "cid": "",
        "imei": device.imei,
        "imsi": "",
        "mac": "",
        "model": device.model,
        "networkType": "wifi",
        "oaid": "",
        "osVersion": f"Android {device.version.release},level {device.version.sdk}",
        "qimei": "",
        "qimei36": "",
        "sdkVersion": _ANDROID_SDK_VERSION,
        "targetSdkVersion": "30",
        "audit": "",
        "userId": "{}",
        "packageId": _ANDROID_PACKAGE_ID,
        "deviceType": "Phone",
        "sdkName": "",
        "reserved": _compact_json(reserved),
    }
    aes_param = "".join(secrets.choice(_HEX_CHARS) for _ in range(16))
    nonce = "".join(secrets.choice(_HEX_CHARS) for _ in range(16))
    ts = int(time.time())
    encoded_cipher_blob = base64.b64encode(rsa_pkcs1v15_encrypt(aes_param.encode("ascii"))).decode(
        "ascii"
    )
    encoded_payload = base64.b64encode(
        aes_128_cbc_encrypt(aes_param.encode("ascii"), _compact_json(raw_body).encode("utf-8"))
    ).decode("ascii")
    request_digest = _md5_hex(
        encoded_cipher_blob, encoded_payload, str(ts * 1000), nonce, _QIMEI_APP_SALT, _QIMEI_EXTRA
    )
    headers = {
        "Host": "api.tencentmusic.com",
        "method": "GetQimei",
        "service": "trpc.tme_datasvr.qimeiproxy.QimeiProxy",
        "appid": "qimei_qq_android",
        "sign": _md5_hex(_QIMEI_HEADER_TAG, str(ts)),
        "user-agent": "QQMusic",
        "timestamp": str(ts),
    }
    body = {
        "app": 0,
        "os": 1,
        "qimeiParams": {
            "key": encoded_cipher_blob,
            "params": encoded_payload,
            "time": str(ts),
            "nonce": nonce,
            "sign": request_digest,
            "extra": _QIMEI_EXTRA,
        },
    }
    return headers, body


def _ensure_qimei(
    context: Any, device: _Device, cache: dict[str, Any], cache_path: Path
) -> dict[str, str]:
    now_ts = int(time.time())
    cached = cache.get("qimei")
    if (
        isinstance(cached, dict)
        and isinstance(cached.get("saved_at"), int | float)
        and (now_ts - int(cached["saved_at"])) < _QIMEI_TTL_SECONDS
        and cached.get("q16")
        and cached.get("q36")
    ):
        return {"q16": str(cached["q16"]), "q36": str(cached["q36"])}

    headers, body = _build_qimei_request(device)
    result = _post_json(context, QIMEI_URL, body, headers)
    outer_data = result.get("data", "{}")
    try:
        parsed_outer = json.loads(outer_data) if isinstance(outer_data, str) else outer_data
    except (ValueError, TypeError):
        raise PluginError("source_plugin_invalid_response") from None
    inner_data = parsed_outer.get("data") if isinstance(parsed_outer, dict) else None
    if not isinstance(inner_data, dict) or not inner_data.get("q16") or not inner_data.get("q36"):
        raise PluginError("source_plugin_invalid_response")
    qimei = {"q16": str(inner_data["q16"]), "q36": str(inner_data["q36"])}
    cache["qimei"] = {**qimei, "saved_at": now_ts}
    _save_json(cache_path, cache)
    return qimei


def _saved_today(saved_at: int) -> bool:
    now = datetime.now().astimezone()
    return datetime.fromtimestamp(saved_at, tz=now.tzinfo).date() == now.date()


def _build_comm(
    platform: str,
    device: _Device,
    qimei: dict[str, str] | None,
    session: dict[str, str] | None,
) -> dict[str, str]:
    if platform == "web":
        return {
            "ct": str(_WEB_CT),
            "cv": str(_WEB_CV),
            "platform": _WEB_PLATFORM,
            "chid": "0",
            "uin": "0",
            "g_tk": "5381",
            "g_tk_new_20200303": "5381",
            "format": "json",
            "inCharset": "utf-8",
            "outCharset": "utf-8",
            "notice": "0",
            "need_new_code": "1",
        }
    comm = {
        "ct": str(_ANDROID_CT),
        "cv": str(_ANDROID_CV),
        "v": str(_ANDROID_CV),
        "chid": _ANDROID_CHANNEL_ID,
        "tmeAppID": "qqmusic",
        "traceid": f"10002_{device.open_udid}_{int(time.time())}",
        "QIMEI36": qimei["q36"] if qimei else "",
        "OpenUDID": device.open_udid,
        "udid": device.open_udid,
        "OpenUDID2": device.open_udid2,
        "aid": device.android_id,
        "os_ver": device.version.release,
        "phonetype": escape(device.model, {'"': "&quot;"}),
    }
    if session:
        comm["uid"] = session["uid"]
        comm["sid"] = session["sid"]
    return comm


def _user_agent(platform: str, device: _Device) -> str:
    if platform == "android":
        return f"QQMusic {_ANDROID_CV}(android {device.version.release})"
    return _WEB_USER_AGENT


def _ensure_session(
    context: Any,
    device: _Device,
    qimei: dict[str, str],
    cache: dict[str, Any],
    cache_path: Path,
) -> dict[str, str]:
    cached = cache.get("session")
    stale_uid = ""
    if (
        isinstance(cached, dict)
        and cached.get("uid")
        and cached.get("sid")
        and isinstance(cached.get("saved_at"), int | float)
    ):
        if _saved_today(int(cached["saved_at"])):
            return {"uid": str(cached["uid"]), "sid": str(cached["sid"])}
        stale_uid = str(cached["uid"])

    caller = 1 if stale_uid else 2
    payload = {
        "comm": _build_comm("android", device, qimei, None),
        "req_0": {
            "module": "music.getSession.session",
            "method": "GetSession",
            "param": {"uid": stale_uid, "vkey": 0, "caller": caller},
        },
    }
    result = _post_json(
        context, MUSICU_URL, payload, {"User-Agent": _user_agent("android", device)}
    )
    _check_cgi_envelope(result)
    item = result.get("req_0")
    if not isinstance(item, dict) or item.get("code", 0) != 0:
        raise PluginError("source_plugin_invalid_response")
    data = item.get("data")
    session_data = data.get("session") if isinstance(data, dict) else None
    if not isinstance(session_data, dict):
        raise PluginError("source_plugin_invalid_response")
    uid = session_data.get("uid")
    sid = session_data.get("sid")
    if isinstance(uid, int) and not isinstance(uid, bool):
        uid = str(uid)
    if not isinstance(uid, str) or not uid or not isinstance(sid, str) or not sid:
        raise PluginError("source_plugin_invalid_response")
    session = {"uid": uid, "sid": sid}
    cache["session"] = {**session, "saved_at": int(time.time())}
    _save_json(cache_path, cache)
    return session


# ---------------------------------------------------------------------------
# CGI request helpers & field normalization
# ---------------------------------------------------------------------------


def _get_search_id() -> str:
    e = secrets.randbelow(20) + 1
    t = e * 18014398509481984
    n = secrets.randbelow(4194305) * 4294967296
    r = round(time.time() * 1000) % 86400000
    return str(t + n + r)


def _first_present(mapping: dict[str, Any], *keys: str) -> Any:
    for key in keys:
        value = mapping.get(key)
        if value not in (None, ""):
            return value
    return ""


def _normalize_singer(raw: dict[str, Any]) -> dict[str, Any]:
    return {
        **raw,
        "id": _first_present(raw, "id", "singerID", "singerId", "SingerID", "singer_id") or 0,
        "mid": _first_present(raw, "mid", "singerMid", "singerMID", "SingerMid", "singer_mid"),
        "name": _first_present(raw, "name", "singerName", "singer_name"),
    }


def _normalize_album(raw: dict[str, Any]) -> dict[str, Any]:
    return {
        **raw,
        "id": _first_present(raw, "id", "albumID") or 0,
        "mid": _first_present(raw, "mid", "albumMid", "albumMID", "albummid"),
        "name": _first_present(raw, "name", "albumName"),
        "time_public": _first_present(raw, "time_public", "publishDate", "publish_date"),
    }


def _normalize_song(raw: dict[str, Any]) -> dict[str, Any]:
    singers = raw.get("singer")
    album = raw.get("album")
    return {
        **raw,
        "singer": [_normalize_singer(item) for item in singers if isinstance(item, dict)]
        if isinstance(singers, list)
        else [],
        "album": _normalize_album(album) if isinstance(album, dict) else {},
    }


def _id_or_mid_param(value: int | str, id_key: str, mid_key: str) -> dict[str, Any]:
    if isinstance(value, int) and not isinstance(value, bool):
        return {id_key: value}
    if isinstance(value, str) and value.isdecimal():
        return {id_key: int(value)}
    return {mid_key: value}


def _send_cgi_batch(
    context: Any,
    platform: str,
    requests: list[tuple[str, str, dict[str, Any]]],
    device: _Device,
    qimei: dict[str, str] | None,
    session: dict[str, str] | None,
) -> list[dict[str, Any] | None]:
    payload: dict[str, Any] = {"comm": _build_comm(platform, device, qimei, session)}
    for idx, (module, method, param) in enumerate(requests):
        payload[f"req_{idx}"] = {"module": module, "method": method, "param": param}
    result = _post_json(context, MUSICU_URL, payload, {"User-Agent": _user_agent(platform, device)})
    _check_cgi_envelope(result)
    items: list[dict[str, Any] | None] = []
    for idx in range(len(requests)):
        item = result.get(f"req_{idx}")
        items.append(item if isinstance(item, dict) else None)
    return items


def _ensure_android_context(
    context: Any, device: _Device, cache: dict[str, Any], cache_path: Path
) -> tuple[dict[str, str], dict[str, str]]:
    qimei = _ensure_qimei(context, device, cache, cache_path)
    session = _ensure_session(context, device, qimei, cache, cache_path)
    return qimei, session


def _decrypt_lyric_field(value: Any) -> str:
    if not value or not isinstance(value, str):
        return ""
    with suppress(ValueError, TypeError, zlib.error):
        return qrc_decrypt(value)
    return value


def call(context: Any, operation: str, value: Any) -> Any:
    """Execute one QQ Music operation via WildString's context.http transport."""
    directory = Path(context.directory)
    if operation == "song":
        if not value:
            return []
        device, _, _ = _load_device_and_cache(directory)
        output: list[dict[str, Any] | None] = []
        for start in range(0, len(value), _BATCH_SIZE):
            chunk = value[start : start + _BATCH_SIZE]
            reqs = [
                (
                    "music.pf_song_detail_svr",
                    "get_song_detail_yqq",
                    _id_or_mid_param(item, "song_id", "song_mid"),
                )
                for item in chunk
            ]
            items = _send_cgi_batch(context, "web", reqs, device, None, None)
            for item in items:
                data = item.get("data") if item and item.get("code", 0) == 0 else None
                track = data.get("track_info") if isinstance(data, dict) else None
                output.append(
                    {"track": _normalize_song(track)} if isinstance(track, dict) else None
                )
        if output and all(entry is None for entry in output):
            raise PluginError("source_plugin_invalid_response")
        return output

    if operation == "search":
        device, cache, cache_path = _load_device_and_cache(directory)
        qimei, session = _ensure_android_context(context, device, cache, cache_path)
        reqs = [
            (
                "music.search.SearchCgiService",
                "DoSearchForQQMusicMobile",
                {
                    "searchid": _get_search_id(),
                    "query": value,
                    "search_type": 0,
                    "num_per_page": 3,
                    "page_num": 1,
                    "highlight": 0,
                    "grp": 1,
                    "selectors": {},
                    "vec_selectors": [],
                },
            )
        ]
        [item] = _send_cgi_batch(context, "android", reqs, device, qimei, session)
        if not item or item.get("code", 0) != 0:
            raise PluginError("source_plugin_invalid_response")
        data = item.get("data")
        body = data.get("body") if isinstance(data, dict) else None
        raw_songs = body.get("item_song") if isinstance(body, dict) else None
        songs = raw_songs if isinstance(raw_songs, list) else []
        return {"song": [_normalize_song(song) for song in songs if isinstance(song, dict)]}

    if operation == "album":
        if not value:
            return []
        device, cache, cache_path = _load_device_and_cache(directory)
        qimei, session = _ensure_android_context(context, device, cache, cache_path)
        output = []
        for start in range(0, len(value), _BATCH_SIZE):
            chunk = value[start : start + _BATCH_SIZE]
            reqs = [
                (
                    "music.musichallAlbum.AlbumInfoServer",
                    "GetAlbumDetail",
                    _id_or_mid_param(item, "albumId", "albumMId"),
                )
                for item in chunk
            ]
            items = _send_cgi_batch(context, "android", reqs, device, qimei, session)
            for item in items:
                data = item.get("data") if item and item.get("code", 0) == 0 else None
                basic_info = data.get("basicInfo") if isinstance(data, dict) else None
                if isinstance(basic_info, dict):
                    singer_info = data.get("singer")
                    singers = (
                        singer_info.get("singerList") if isinstance(singer_info, dict) else None
                    )
                    output.append(
                        {
                            "album": _normalize_album(basic_info),
                            "company": data.get("company"),
                            "singers": singers if isinstance(singers, list) else [],
                        }
                    )
                else:
                    output.append(None)
        if output and all(entry is None for entry in output):
            raise PluginError("source_plugin_invalid_response")
        return output

    if operation == "lyrics":
        device, cache, cache_path = _load_device_and_cache(directory)
        qimei, session = _ensure_android_context(context, device, cache, cache_path)
        param = {
            "crypt": 1,
            "lrc_t": 0,
            "qrc": 1,
            "qrc_t": 0,
            "roma": 1,
            "roma_t": 0,
            "trans": 1,
            "trans_t": 0,
            "needSingingAnnotations": False,
            "type": 1,
            **_id_or_mid_param(value, "songId", "songMid"),
        }
        reqs = [("music.musichallSong.PlayLyricInfo", "GetPlayLyricInfo", param)]
        [item] = _send_cgi_batch(context, "android", reqs, device, qimei, session)
        if not item or item.get("code", 0) != 0:
            raise PluginError("source_plugin_invalid_response")
        data = item.get("data")
        if not isinstance(data, dict):
            raise PluginError("source_plugin_invalid_response")
        return {
            "lyric": _decrypt_lyric_field(data.get("lyric")),
            "trans": _decrypt_lyric_field(data.get("trans")),
            "roma": _decrypt_lyric_field(data.get("roma")),
        }

    raise ValueError(f"unsupported_qqmusic_operation: {operation}")
