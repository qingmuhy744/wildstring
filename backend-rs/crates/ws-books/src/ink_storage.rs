//! Decode and validate Google Ink `CodedStrokeInputBatch` binary payloads.
//! Matches Python `wildstring/books/ink_storage.py`.

use std::io::{Read, Write};

use base64::{engine::general_purpose::STANDARD as BASE64, Engine as _};
use flate2::{read::GzDecoder, write::GzEncoder, Compression};

pub const MAX_COMPRESSED_BYTES: usize = 64 * 1024;
pub const MAX_DECOMPRESSED_BYTES: usize = 256 * 1024;
pub const MAX_POINTS_PER_STROKE: usize = 4096;
pub const MIN_X: f64 = -80.0;
pub const MAX_X: f64 = 880.0;
pub const MIN_Y: f64 = -80.0;
pub const MAX_Y: f64 = 8800.0;

fn read_varint(data: &[u8], pos: &mut usize) -> Result<u64, String> {
    let mut result: u64 = 0;
    let mut shift: u32 = 0;
    loop {
        if *pos >= data.len() || shift >= 70 {
            return Err("Truncated or overflowed protobuf varint".to_string());
        }
        let byte = data[*pos];
        *pos += 1;
        if shift < 64 {
            result |= ((byte & 0x7f) as u64) << shift;
        }
        if (byte & 0x80) == 0 {
            return Ok(result);
        }
        shift += 7;
    }
}

fn zigzag_decode(value: u64) -> i64 {
    ((value >> 1) as i64) ^ -((value & 1) as i64)
}

fn zigzag_encode(value: i64) -> u64 {
    ((value << 1) ^ (value >> 63)) as u64
}

fn encode_varint(mut value: u64, out: &mut Vec<u8>) {
    while value > 0x7f {
        out.push(((value & 0x7f) as u8) | 0x80);
        value >>= 7;
    }
    out.push(value as u8);
}

fn skip_field(data: &[u8], pos: &mut usize, wire_type: u64) -> Result<(), String> {
    match wire_type {
        0 => {
            let _ = read_varint(data, pos)?;
            return Ok(());
        }
        1 => *pos = pos.checked_add(8).ok_or("Truncated protobuf field")?,
        2 => {
            let len = read_varint(data, pos)? as usize;
            *pos = pos.checked_add(len).ok_or("Truncated protobuf field")?;
        }
        5 => *pos = pos.checked_add(4).ok_or("Truncated protobuf field")?,
        _ => return Err(format!("Unsupported protobuf wire type: {wire_type}")),
    }
    if *pos > data.len() {
        return Err("Truncated protobuf field".to_string());
    }
    Ok(())
}

fn decode_numeric_run(data: &[u8]) -> Result<Vec<f64>, String> {
    let mut pos = 0usize;
    let end = data.len();
    let mut deltas: Vec<i64> = Vec::new();
    let mut scale: f32 = 1.0;
    let mut offset: f32 = 0.0;

    while pos < end {
        let tag = read_varint(data, &mut pos)?;
        let field_num = tag >> 3;
        let wire_type = tag & 0x07;
        match (field_num, wire_type) {
            (1, 2) => {
                let len = read_varint(data, &mut pos)? as usize;
                let sub_end = pos.checked_add(len).ok_or("Truncated packed deltas")?;
                if sub_end > end {
                    return Err("Truncated packed deltas".to_string());
                }
                while pos < sub_end {
                    let raw = read_varint(data, &mut pos)?;
                    deltas.push(zigzag_decode(raw));
                    if deltas.len() > MAX_POINTS_PER_STROKE {
                        return Err("Too many points in stroke".to_string());
                    }
                }
            }
            (1, 0) => {
                let raw = read_varint(data, &mut pos)?;
                deltas.push(zigzag_decode(raw));
                if deltas.len() > MAX_POINTS_PER_STROKE {
                    return Err("Too many points in stroke".to_string());
                }
            }
            (2, 5) => {
                if pos + 4 > end {
                    return Err("Truncated float scale".to_string());
                }
                scale =
                    f32::from_le_bytes([data[pos], data[pos + 1], data[pos + 2], data[pos + 3]]);
                pos += 4;
            }
            (3, 5) => {
                if pos + 4 > end {
                    return Err("Truncated float offset".to_string());
                }
                offset =
                    f32::from_le_bytes([data[pos], data[pos + 1], data[pos + 2], data[pos + 3]]);
                pos += 4;
            }
            _ => skip_field(data, &mut pos, wire_type)?,
        }
    }

    let scale_f64 = scale as f64;
    let offset_f64 = offset as f64;
    if !scale_f64.is_finite() || !offset_f64.is_finite() {
        return Err("Non-finite numeric run parameters".to_string());
    }

    let mut values = Vec::with_capacity(deltas.len());
    let mut acc: i128 = 0;
    for d in deltas {
        acc += d as i128;
        let value = offset_f64 + scale_f64 * (acc as f64);
        if !value.is_finite() {
            return Err("Non-finite decoded coordinate".to_string());
        }
        values.push(value);
    }
    Ok(values)
}

fn decompress(raw: &[u8]) -> Result<Vec<u8>, String> {
    if raw.len() >= 2 && raw[0] == 0x1f && raw[1] == 0x8b {
        let decoder = GzDecoder::new(raw);
        let mut out = Vec::new();
        decoder
            .take((MAX_DECOMPRESSED_BYTES + 1) as u64)
            .read_to_end(&mut out)
            .map_err(|_| "Invalid gzip stroke payload".to_string())?;
        if out.len() > MAX_DECOMPRESSED_BYTES {
            return Err("Decompressed stroke payload exceeds limit".to_string());
        }
        return Ok(out);
    }
    if raw.len() > MAX_DECOMPRESSED_BYTES {
        return Err("Stroke payload exceeds limit".to_string());
    }
    Ok(raw.to_vec())
}

fn round_decimals(v: f64, places: i32) -> f64 {
    let f = 10f64.powi(places);
    (v * f).round() / f
}

/// Decode a base64 Google Ink `CodedStrokeInputBatch` into `(x, y, pressure)` tuples.
pub fn decode_input_batch(inputs_b64: &str) -> Result<Vec<(f64, f64, f64)>, String> {
    if inputs_b64.is_empty() || inputs_b64.len() > (MAX_COMPRESSED_BYTES * 4) / 3 + 16 {
        return Err("Invalid encoded stroke size".to_string());
    }
    // Reject ASCII whitespace inside strict base64 validation like Python validate=True.
    if inputs_b64.bytes().any(|b| b.is_ascii_whitespace()) {
        return Err("Invalid base64 stroke payload".to_string());
    }
    let raw = BASE64
        .decode(inputs_b64.as_bytes())
        .map_err(|_| "Invalid base64 stroke payload".to_string())?;
    if raw.is_empty() || raw.len() > MAX_COMPRESSED_BYTES {
        return Err("Compressed stroke payload exceeds limit".to_string());
    }

    let data = decompress(&raw)?;
    let mut pos = 0usize;
    let end = data.len();
    let mut xs: Option<Vec<f64>> = None;
    let mut ys: Option<Vec<f64>> = None;
    let mut elapsed: Option<Vec<f64>> = None;
    let mut pressures: Option<Vec<f64>> = None;

    while pos < end {
        let tag = read_varint(&data, &mut pos)?;
        let field_num = tag >> 3;
        let wire_type = tag & 0x07;
        if matches!(field_num, 1 | 2 | 3 | 4 | 5 | 6 | 11) && wire_type == 2 {
            let len = read_varint(&data, &mut pos)? as usize;
            let sub_end = pos.checked_add(len).ok_or("Truncated nested numeric run")?;
            if sub_end > end {
                return Err("Truncated nested numeric run".to_string());
            }
            let chunk = &data[pos..sub_end];
            pos = sub_end;
            match field_num {
                1 => xs = Some(decode_numeric_run(chunk)?),
                2 => ys = Some(decode_numeric_run(chunk)?),
                3 => elapsed = Some(decode_numeric_run(chunk)?),
                4 => pressures = Some(decode_numeric_run(chunk)?),
                _ => {}
            }
        } else {
            skip_field(&data, &mut pos, wire_type)?;
        }
    }

    let xs = xs.ok_or("Stroke is missing x/y coordinates")?;
    let ys = ys.ok_or("Stroke is missing x/y coordinates")?;
    if xs.is_empty() || ys.is_empty() {
        return Err("Stroke is missing x/y coordinates".to_string());
    }
    let count = xs.len();
    if count != ys.len() || count > MAX_POINTS_PER_STROKE {
        return Err("Mismatched or excessive stroke point count".to_string());
    }
    if let Some(ref e) = elapsed {
        if e.len() != count {
            return Err("Mismatched elapsed time count".to_string());
        }
    }
    if let Some(ref p) = pressures {
        if p.len() != count {
            return Err("Mismatched pressure count".to_string());
        }
    }

    let mut points = Vec::with_capacity(count);
    for i in 0..count {
        let x = xs[i];
        let y = ys[i];
        if !(MIN_X..=MAX_X).contains(&x) || !(MIN_Y..=MAX_Y).contains(&y) {
            return Err(format!("Stroke coordinate out of page bounds: ({x}, {y})"));
        }
        let pressure = match &pressures {
            None => 0.5,
            Some(p) if (p[i] + 1.0).abs() <= 0.01 => 0.5,
            Some(p) if (0.0..=1.0).contains(&p[i]) => p[i],
            Some(p) if (-0.005..=1.005).contains(&p[i]) => p[i].clamp(0.0, 1.0),
            Some(p) => return Err(format!("Stroke pressure out of bounds: {}", p[i])),
        };
        points.push((
            round_decimals(x, 3),
            round_decimals(y, 3),
            round_decimals(pressure, 4),
        ));
    }
    Ok(points)
}

fn encode_numeric_run(values: &[f64], scale: f32) -> Vec<u8> {
    if values.is_empty() {
        return Vec::new();
    }
    let offset = values[0] as f32;
    let mut packed = Vec::new();
    let mut prev: i64 = 0;
    for &val in values {
        let quantized = ((val - offset as f64) / scale as f64).round() as i64;
        encode_varint(zigzag_encode(quantized - prev), &mut packed);
        prev = quantized;
    }
    let mut out = Vec::new();
    out.push((1 << 3) | 2);
    encode_varint(packed.len() as u64, &mut out);
    out.extend_from_slice(&packed);
    out.push((2 << 3) | 5);
    out.extend_from_slice(&scale.to_le_bytes());
    out.push((3 << 3) | 5);
    out.extend_from_slice(&offset.to_le_bytes());
    out
}

/// Encode points into a base64 gzipped `CodedStrokeInputBatch` (primarily for tests).
pub fn encode_input_batch(
    points: &[(f64, f64)],
    pressures: Option<&[f64]>,
    elapsed_seconds: Option<&[f64]>,
) -> Result<String, String> {
    if points.is_empty() {
        return Err("Cannot encode empty stroke".to_string());
    }
    let xs: Vec<f64> = points.iter().map(|p| p.0).collect();
    let ys: Vec<f64> = points.iter().map(|p| p.1).collect();
    let owned_times: Vec<f64>;
    let times: &[f64] = match elapsed_seconds {
        Some(t) => t,
        None => {
            owned_times = (0..points.len()).map(|i| i as f64 * 0.008).collect();
            &owned_times
        }
    };
    let mut msg = Vec::new();
    for (field_num, payload) in [
        (1u8, encode_numeric_run(&xs, 0.01)),
        (2u8, encode_numeric_run(&ys, 0.01)),
        (3u8, encode_numeric_run(times, 0.001)),
    ] {
        msg.push((field_num << 3) | 2);
        encode_varint(payload.len() as u64, &mut msg);
        msg.extend_from_slice(&payload);
    }
    if let Some(p) = pressures {
        let payload = encode_numeric_run(p, 0.001);
        msg.push((4u8 << 3) | 2);
        encode_varint(payload.len() as u64, &mut msg);
        msg.extend_from_slice(&payload);
    }
    let mut encoder = GzEncoder::new(Vec::new(), Compression::default());
    encoder
        .write_all(&msg)
        .map_err(|e| format!("gzip encode error: {e}"))?;
    let gz = encoder
        .finish()
        .map_err(|e| format!("gzip finish error: {e}"))?;
    Ok(BASE64.encode(gz))
}
