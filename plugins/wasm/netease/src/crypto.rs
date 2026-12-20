use aes::cipher::{generic_array::GenericArray, BlockEncrypt, KeyInit};
use aes::Aes128;
use base64::engine::general_purpose::STANDARD as BASE64;
use base64::Engine;
use md5::{Digest, Md5};
use num_bigint::BigUint;

pub const WEAPI_IV: &[u8; 16] = b"0102030405060708";
pub const WEAPI_PRESET_KEY: &[u8; 16] = b"0CoJUm6Qyw8W8jud";
pub const EAPI_KEY: &[u8; 16] = b"e82ckenh8dichen8";
const BASE62: &[u8; 62] = b"abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789";

// Netease public RSA-1024 modulus from NeteaseCloudMusicApiEnhanced util/crypto.js.
const RSA_MODULUS_HEX: &str = "\
e0b509f6259df8642dbc35662901477df22677ec152b5ff68ace615bb7b72515\
2b3ab17a876aea8a5aa76d2e417629ec4ee341f56135fccf695280104e0312ec\
bda92557c93870114af6c9d05c4f7f0c3685b7a46bee255932575cce10b424d8\
13cfe4875d3e82047b97ddef52741d546b8e289dc6935b3ece0462db0a22b8e7";
const RSA_EXPONENT: u32 = 0x10001;

fn pkcs7_pad(data: &[u8]) -> Vec<u8> {
    let pad = 16 - (data.len() % 16);
    let mut out = Vec::with_capacity(data.len() + pad);
    out.extend_from_slice(data);
    out.resize(data.len() + pad, pad as u8);
    out
}

pub fn aes_128_ecb_encrypt(data: &[u8], key: &[u8; 16]) -> Vec<u8> {
    let cipher = Aes128::new(GenericArray::from_slice(key));
    let mut out = pkcs7_pad(data);
    for chunk in out.chunks_exact_mut(16) {
        cipher.encrypt_block(GenericArray::from_mut_slice(chunk));
    }
    out
}

pub fn aes_128_cbc_encrypt(data: &[u8], key: &[u8; 16], iv: &[u8; 16]) -> Vec<u8> {
    let cipher = Aes128::new(GenericArray::from_slice(key));
    let mut out = pkcs7_pad(data);
    let mut prev = *iv;
    for chunk in out.chunks_exact_mut(16) {
        for i in 0..16 {
            chunk[i] ^= prev[i];
        }
        cipher.encrypt_block(GenericArray::from_mut_slice(chunk));
        prev.copy_from_slice(chunk);
    }
    out
}

/// Derives a deterministic 16-byte base62 key without requiring WASI random_get.
pub fn derive_secret_key(seed: &str) -> [u8; 16] {
    let mut hasher = Md5::new();
    hasher.update(b"wildstring-netease-weapi:");
    hasher.update(seed.as_bytes());
    let digest = hasher.finalize();
    let mut key = [0u8; 16];
    for i in 0..16 {
        key[i] = BASE62[(digest[i] as usize) % BASE62.len()];
    }
    key
}

pub fn rsa_encrypt_raw(secret_key_reversed: &[u8]) -> String {
    let modulus_bytes = hex::decode(RSA_MODULUS_HEX).expect("valid RSA modulus hex");
    let n = BigUint::from_bytes_be(&modulus_bytes);
    let e = BigUint::from(RSA_EXPONENT);
    let m = BigUint::from_bytes_be(secret_key_reversed);
    let c = m.modpow(&e, &n);
    let mut out = c.to_bytes_be();
    if out.len() < 128 {
        let mut padded = vec![0u8; 128 - out.len()];
        padded.extend_from_slice(&out);
        out = padded;
    }
    hex::encode(out)
}

pub fn form_urlencode(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    for b in s.bytes() {
        match b {
            b'A'..=b'Z' | b'a'..=b'z' | b'0'..=b'9' | b'-' | b'_' | b'.' | b'~' => {
                out.push(b as char);
            }
            _ => {
                const HEX: &[u8; 16] = b"0123456789ABCDEF";
                out.push('%');
                out.push(HEX[(b >> 4) as usize] as char);
                out.push(HEX[(b & 0x0f) as usize] as char);
            }
        }
    }
    out
}

/// Encrypts a JSON body using Netease weapi (double AES-128-CBC + RSA-1024).
/// Returns form-urlencoded `params=...&encSecKey=...`.
pub fn weapi_encode(json_body: &str, seed: &str) -> String {
    let secret = derive_secret_key(seed);
    let first = BASE64.encode(aes_128_cbc_encrypt(
        json_body.as_bytes(),
        WEAPI_PRESET_KEY,
        WEAPI_IV,
    ));
    let params = BASE64.encode(aes_128_cbc_encrypt(first.as_bytes(), &secret, WEAPI_IV));
    let mut rev = secret;
    rev.reverse();
    let enc_sec_key = rsa_encrypt_raw(&rev);
    format!(
        "params={}&encSecKey={}",
        form_urlencode(&params),
        form_urlencode(&enc_sec_key)
    )
}

/// Encrypts an API path + JSON body using Netease eapi (MD5 + AES-128-ECB).
/// Returns form-urlencoded `params=...`.
pub fn eapi_encode(api_path: &str, json_body: &str) -> String {
    let message = format!("nobody{api_path}use{json_body}md5forencrypt");
    let mut hasher = Md5::new();
    hasher.update(message.as_bytes());
    let digest = hex::encode(hasher.finalize());
    let payload = format!("{api_path}-36cd479b6b5-{json_body}-36cd479b6b5-{digest}");
    let params = hex::encode_upper(aes_128_ecb_encrypt(payload.as_bytes(), EAPI_KEY));
    format!("params={}", form_urlencode(&params))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn eapi_round_shape() {
        let encoded = eapi_encode("/api/cloudsearch/pc", r#"{"s":"test","type":1}"#);
        assert!(encoded.starts_with("params="));
        let hex_str = &encoded["params=".len()..];
        assert!(hex_str.len() % 32 == 0);
        assert!(hex_str.bytes().all(|b| b.is_ascii_hexdigit() && !b.is_ascii_lowercase()));
    }

    #[test]
    fn weapi_round_shape() {
        let encoded = weapi_encode(r#"{"c":"[{\"id\":1}]"}"#, "seed-1");
        assert!(encoded.starts_with("params="));
        let idx = encoded.find("&encSecKey=").expect("encSecKey");
        assert_eq!(encoded[idx + "&encSecKey=".len()..].len(), 256);
    }

    #[test]
    fn form_urlencode_base64() {
        assert_eq!(form_urlencode("a+b/c=d"), "a%2Bb%2Fc%3Dd");
    }
}
