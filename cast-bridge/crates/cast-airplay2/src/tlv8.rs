use std::collections::BTreeMap;

use crate::AirPlayError;

pub const TAG_METHOD: u8 = 0x00;
pub const TAG_IDENTIFIER: u8 = 0x01;
pub const TAG_SALT: u8 = 0x02;
pub const TAG_PUBLIC_KEY: u8 = 0x03;
pub const TAG_PROOF: u8 = 0x04;
pub const TAG_ENCRYPTED_DATA: u8 = 0x05;
pub const TAG_STATE: u8 = 0x06;
pub const TAG_ERROR: u8 = 0x07;
pub const TAG_RETRY_DELAY: u8 = 0x08;
pub const TAG_FLAGS: u8 = 0x13;
pub const TAG_SEPARATOR: u8 = 0xFF;

/// Transient pairing flag (kPairingFlag_Transient) sent as 4-byte LE in M1.
pub const PAIRING_FLAG_TRANSIENT: u32 = 0x0000_0010;

pub fn encode_tlv8(items: &[(u8, &[u8])]) -> Vec<u8> {
    let mut out = Vec::new();
    for &(tag, value) in items {
        if value.is_empty() {
            out.push(tag);
            out.push(0);
            continue;
        }
        for chunk in value.chunks(255) {
            out.push(tag);
            out.push(chunk.len() as u8);
            out.extend_from_slice(chunk);
        }
    }
    out
}

pub fn decode_tlv8(data: &[u8]) -> Result<BTreeMap<u8, Vec<u8>>, AirPlayError> {
    let mut map: BTreeMap<u8, Vec<u8>> = BTreeMap::new();
    let mut idx = 0;
    while idx < data.len() {
        if idx + 1 >= data.len() {
            return Err(AirPlayError::Pairing("truncated TLV8 header".into()));
        }
        let tag = data[idx];
        let len = data[idx + 1] as usize;
        idx += 2;
        if idx + len > data.len() {
            return Err(AirPlayError::Pairing("truncated TLV8 value".into()));
        }
        if tag != TAG_SEPARATOR {
            map.entry(tag)
                .or_default()
                .extend_from_slice(&data[idx..idx + len]);
        }
        idx += len;
    }
    Ok(map)
}

pub fn pair_setup_m1_transient() -> Vec<u8> {
    encode_tlv8(&[
        (TAG_METHOD, &[0x00]),
        (TAG_STATE, &[0x01]),
        (TAG_FLAGS, &PAIRING_FLAG_TRANSIENT.to_le_bytes()),
    ])
}

pub fn pair_setup_m3(public_key_a: &[u8], proof_m1: &[u8]) -> Vec<u8> {
    encode_tlv8(&[
        (TAG_STATE, &[0x03]),
        (TAG_PUBLIC_KEY, public_key_a),
        (TAG_PROOF, proof_m1),
    ])
}
