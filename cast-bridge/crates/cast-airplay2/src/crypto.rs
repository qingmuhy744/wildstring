use chacha20poly1305::{
    aead::{Aead, KeyInit, Payload},
    ChaCha20Poly1305, Nonce,
};
use hkdf::Hkdf;
use num_bigint::{BigUint, RandBigInt};
use sha2::{Digest, Sha512};
use subtle::ConstantTimeEq;
use zeroize::ZeroizeOnDrop;

use crate::AirPlayError;

const N_BYTES: usize = 384;

const RFC5054_N_3072: &str = concat!(
    "FFFFFFFFFFFFFFFFC90FDAA22168C234C4C6628B80DC1CD129024E08",
    "8A67CC74020BBEA63B139B22514A08798E3404DDEF9519B3CD3A431B",
    "302B0A6DF25F14374FE1356D6D51C245E485B576625E7EC6F44C42E9",
    "A637ED6B0BFF5CB6F406B7EDEE386BFB5A899FA5AE9F24117C4B1FE6",
    "49286651ECE45B3DC2007CB8A163BF0598DA48361C55D39A69163FA8",
    "FD24CF5F83655D23DCA3AD961C62F356208552BB9ED529077096966D",
    "670C354E4ABC9804F1746C08CA18217C32905E462E36CE3BE39E772C",
    "180E86039B2783A2EC07A28FB5C55DF06F4C52C9DE2BCBF695581718",
    "3995497CEA956AE515D2261898FA051015728E5A8AAAC42DAD33170D",
    "04507A33A85521ABDF1CBA64ECFB850458DBEF0A8AEA71575D060C7D",
    "B3970F85A6E1E4C7ABF5AE8CDB0933D71E8C94E04A25619DCEE3D226",
    "1AD2EE6BF12FFA06D98A0864D87602733EC86A64521F2B18177B200C",
    "BBE117577A615D6C770988C0BAD946E208E24FA074E5AB3143DB5BFC",
    "E0FD108E4B82D120A93AD2CAFFFFFFFFFFFFFFFF"
);

pub const CONTROL_SALT: &[u8] = b"Control-Salt";
pub const CONTROL_WRITE_KEY_INFO: &[u8] = b"Control-Write-Encryption-Key";
pub const CONTROL_READ_KEY_INFO: &[u8] = b"Control-Read-Encryption-Key";

pub struct SrpParams {
    pub n: BigUint,
    pub g: BigUint,
}

impl Default for SrpParams {
    fn default() -> Self {
        let n = BigUint::parse_bytes(RFC5054_N_3072.as_bytes(), 16)
            .expect("valid RFC 5054 3072-bit prime");
        Self {
            n,
            g: BigUint::from(5u32),
        }
    }
}

pub struct SrpProof {
    pub client_proof: Vec<u8>,
    pub shared_secret: Vec<u8>,
    pub expected_server_proof: Vec<u8>,
}

pub struct SrpClient {
    params: SrpParams,
    identity: Vec<u8>,
    password: Vec<u8>,
    private_key: BigUint,
    public_key: BigUint,
}

impl SrpClient {
    pub fn new(identity: &[u8], password: &[u8]) -> Self {
        let params = SrpParams::default();
        let mut rng = rand::thread_rng();
        let private_key = rng.gen_biguint(256);
        let public_key = params.g.modpow(&private_key, &params.n);
        Self {
            params,
            identity: identity.to_vec(),
            password: password.to_vec(),
            private_key,
            public_key,
        }
    }

    pub fn with_private_key(identity: &[u8], password: &[u8], private_key_be: &[u8]) -> Self {
        let params = SrpParams::default();
        let private_key = BigUint::from_bytes_be(private_key_be);
        let public_key = params.g.modpow(&private_key, &params.n);
        Self {
            params,
            identity: identity.to_vec(),
            password: password.to_vec(),
            private_key,
            public_key,
        }
    }

    pub fn public_key(&self) -> Vec<u8> {
        pad_to_n(&self.public_key)
    }

    pub fn process_challenge(
        &self,
        salt: &[u8],
        server_public_key: &[u8],
    ) -> Result<SrpProof, AirPlayError> {
        let b = BigUint::from_bytes_be(server_public_key);
        if &b % &self.params.n == BigUint::ZERO {
            return Err(AirPlayError::Crypto(
                "invalid SRP server public key: B mod N == 0".into(),
            ));
        }

        let u = compute_u(&self.public_key, &b);
        if u == BigUint::ZERO {
            return Err(AirPlayError::Crypto(
                "invalid SRP scrambling parameter u == 0".into(),
            ));
        }

        let x = compute_x(salt, &self.identity, &self.password);
        let k = compute_k(&self.params);

        let g_x = self.params.g.modpow(&x, &self.params.n);
        let k_gx = (&k * &g_x) % &self.params.n;
        let base = if b >= k_gx {
            (&b - &k_gx) % &self.params.n
        } else {
            (&b + &self.params.n - &k_gx) % &self.params.n
        };

        let exponent = (&self.private_key + &u * &x) % (&self.params.n - BigUint::from(1u32));
        let s = base.modpow(&exponent, &self.params.n);

        let shared_secret = Sha512::digest(pad_to_n(&s)).to_vec();
        let client_proof = compute_m1(
            &self.params,
            &self.identity,
            salt,
            &self.public_key,
            &b,
            &shared_secret,
        );

        let mut h = Sha512::new();
        h.update(pad_to_n(&self.public_key));
        h.update(&client_proof);
        h.update(&shared_secret);
        let expected_server_proof = h.finalize().to_vec();

        Ok(SrpProof {
            client_proof,
            shared_secret,
            expected_server_proof,
        })
    }

    pub fn verify_server_proof(&self, proof: &[u8], expected: &[u8]) -> bool {
        proof.len() == expected.len() && bool::from(proof.ct_eq(expected))
    }
}

pub fn pad_to_n(value: &BigUint) -> Vec<u8> {
    let bytes = value.to_bytes_be();
    if bytes.len() >= N_BYTES {
        bytes[bytes.len() - N_BYTES..].to_vec()
    } else {
        let mut padded = vec![0u8; N_BYTES - bytes.len()];
        padded.extend_from_slice(&bytes);
        padded
    }
}

fn compute_k(params: &SrpParams) -> BigUint {
    let mut hasher = Sha512::new();
    hasher.update(pad_to_n(&params.n));
    hasher.update(pad_to_n(&params.g));
    BigUint::from_bytes_be(&hasher.finalize())
}

fn compute_u(a: &BigUint, b: &BigUint) -> BigUint {
    let mut hasher = Sha512::new();
    hasher.update(pad_to_n(a));
    hasher.update(pad_to_n(b));
    BigUint::from_bytes_be(&hasher.finalize())
}

fn compute_x(salt: &[u8], identity: &[u8], password: &[u8]) -> BigUint {
    let mut inner = Sha512::new();
    inner.update(identity);
    inner.update(b":");
    inner.update(password);
    let inner_hash = inner.finalize();

    let mut outer = Sha512::new();
    outer.update(salt);
    outer.update(inner_hash);
    BigUint::from_bytes_be(&outer.finalize())
}

fn compute_m1(
    params: &SrpParams,
    identity: &[u8],
    salt: &[u8],
    a: &BigUint,
    b: &BigUint,
    k: &[u8],
) -> Vec<u8> {
    let h_n = Sha512::digest(pad_to_n(&params.n));
    // HomeKit expects unpadded generator bytes (0x05) inside H(N) XOR H(g).
    let h_g = Sha512::digest(params.g.to_bytes_be());
    let mut xor_ng = [0u8; 64];
    for (idx, dst) in xor_ng.iter_mut().enumerate() {
        *dst = h_n[idx] ^ h_g[idx];
    }

    let h_i = Sha512::digest(identity);
    let mut h = Sha512::new();
    h.update(xor_ng);
    h.update(h_i);
    h.update(salt);
    h.update(pad_to_n(a));
    h.update(pad_to_n(b));
    h.update(k);
    h.finalize().to_vec()
}

pub fn derive_key_32(ikm: &[u8], salt: &[u8], info: &[u8]) -> Result<[u8; 32], AirPlayError> {
    let hk = Hkdf::<Sha512>::new(Some(salt), ikm);
    let mut okm = [0u8; 32];
    hk.expand(info, &mut okm)
        .map_err(|_| AirPlayError::Crypto("HKDF-SHA512 expand failed".into()))?;
    Ok(okm)
}

pub fn derive_control_keys(shared_secret: &[u8]) -> Result<([u8; 32], [u8; 32]), AirPlayError> {
    let write_key = derive_key_32(shared_secret, CONTROL_SALT, CONTROL_WRITE_KEY_INFO)?;
    let read_key = derive_key_32(shared_secret, CONTROL_SALT, CONTROL_READ_KEY_INFO)?;
    Ok((write_key, read_key))
}

#[derive(ZeroizeOnDrop)]
pub struct ControlCipher {
    write_key: [u8; 32],
    read_key: [u8; 32],
    #[zeroize(skip)]
    write_cipher: ChaCha20Poly1305,
    #[zeroize(skip)]
    read_cipher: ChaCha20Poly1305,
    #[zeroize(skip)]
    encrypt_counter: u64,
    #[zeroize(skip)]
    decrypt_counter: u64,
}

impl ControlCipher {
    pub fn new(write_key: [u8; 32], read_key: [u8; 32]) -> Self {
        let write_cipher = ChaCha20Poly1305::new(&write_key.into());
        let read_cipher = ChaCha20Poly1305::new(&read_key.into());
        Self {
            write_key,
            read_key,
            write_cipher,
            read_cipher,
            encrypt_counter: 0,
            decrypt_counter: 0,
        }
    }

    pub fn encrypt(&mut self, plaintext: &[u8]) -> Result<Vec<u8>, AirPlayError> {
        const MAX_BLOCK: usize = 0x0400;
        if plaintext.is_empty() {
            return Err(AirPlayError::Crypto("empty control plaintext".into()));
        }

        let mut out = Vec::with_capacity(plaintext.len() + (plaintext.len() / MAX_BLOCK + 1) * 18);
        let mut offset = 0;
        while offset < plaintext.len() {
            let block_len = (plaintext.len() - offset).min(MAX_BLOCK) as u16;
            let aad = block_len.to_le_bytes();
            let nonce_bytes = counter_nonce(self.encrypt_counter);
            let nonce = Nonce::from_slice(&nonce_bytes);
            let ciphertext = self
                .write_cipher
                .encrypt(
                    nonce,
                    Payload {
                        msg: &plaintext[offset..offset + block_len as usize],
                        aad: &aad,
                    },
                )
                .map_err(|err| AirPlayError::Crypto(format!("control encrypt failed: {err}")))?;
            out.extend_from_slice(&aad);
            out.extend_from_slice(&ciphertext);
            self.encrypt_counter = self.encrypt_counter.wrapping_add(1);
            offset += block_len as usize;
        }
        Ok(out)
    }

    pub fn decrypt_block(
        &mut self,
        ciphertext_with_tag: &[u8],
        block_len: u16,
    ) -> Result<Vec<u8>, AirPlayError> {
        if ciphertext_with_tag.len() != block_len as usize + 16 {
            return Err(AirPlayError::Crypto("invalid control block length".into()));
        }
        let aad = block_len.to_le_bytes();
        let nonce_bytes = counter_nonce(self.decrypt_counter);
        let nonce = Nonce::from_slice(&nonce_bytes);
        let plaintext = self
            .read_cipher
            .decrypt(
                nonce,
                Payload {
                    msg: ciphertext_with_tag,
                    aad: &aad,
                },
            )
            .map_err(|_| AirPlayError::Crypto("control decryption/auth failed".into()))?;
        self.decrypt_counter = self.decrypt_counter.wrapping_add(1);
        Ok(plaintext)
    }

    pub fn decrypt_framed(&mut self, framed: &[u8]) -> Result<Vec<u8>, AirPlayError> {
        let mut out = Vec::new();
        let mut idx = 0;
        while idx < framed.len() {
            if idx + 2 > framed.len() {
                return Err(AirPlayError::Crypto(
                    "truncated framed control block".into(),
                ));
            }
            let block_len = u16::from_le_bytes([framed[idx], framed[idx + 1]]);
            idx += 2;
            let total = block_len as usize + 16;
            if idx + total > framed.len() {
                return Err(AirPlayError::Crypto(
                    "incomplete framed control block".into(),
                ));
            }
            let plain = self.decrypt_block(&framed[idx..idx + total], block_len)?;
            out.extend_from_slice(&plain);
            idx += total;
        }
        Ok(out)
    }
}

pub type EncryptedAudioPacket = (Vec<u8>, [u8; 8], [u8; 16]);

#[derive(ZeroizeOnDrop)]
pub struct AudioCipher {
    key: [u8; 32],
    #[zeroize(skip)]
    cipher: ChaCha20Poly1305,
    packet_counter: u64,
}

impl AudioCipher {
    pub fn new(key: [u8; 32]) -> Self {
        let cipher = ChaCha20Poly1305::new(&key.into());
        Self {
            key,
            cipher,
            packet_counter: 0,
        }
    }

    pub fn encrypt_packet(
        &mut self,
        audio_data: &[u8],
        rtp_timestamp: u32,
        ssrc: u32,
    ) -> Result<EncryptedAudioPacket, AirPlayError> {
        let counter = self.packet_counter;
        self.packet_counter = counter
            .checked_add(1)
            .ok_or_else(|| AirPlayError::Crypto("audio packet nonce exhausted".into()))?;
        let nonce_12 = counter_nonce(counter);
        let nonce = Nonce::from_slice(&nonce_12);
        let aad = build_audio_aad(rtp_timestamp, ssrc);

        let mut ciphertext = self
            .cipher
            .encrypt(
                nonce,
                Payload {
                    msg: audio_data,
                    aad: &aad,
                },
            )
            .map_err(|err| AirPlayError::Crypto(format!("audio encrypt failed: {err}")))?;
        let tag_start = ciphertext.len().saturating_sub(16);
        let tag_tail = ciphertext.split_off(tag_start);
        let mut tag = [0u8; 16];
        tag.copy_from_slice(&tag_tail);

        Ok((ciphertext, counter.to_le_bytes(), tag))
    }

    pub fn decrypt_with_trailer(
        &self,
        ciphertext: &[u8],
        rtp_timestamp: u32,
        ssrc: u32,
        nonce_8: &[u8; 8],
        tag_16: &[u8; 16],
    ) -> Result<Vec<u8>, AirPlayError> {
        let mut nonce_12 = [0u8; 12];
        nonce_12[4..12].copy_from_slice(nonce_8);
        let nonce = Nonce::from_slice(&nonce_12);
        let aad = build_audio_aad(rtp_timestamp, ssrc);

        let mut combined = Vec::with_capacity(ciphertext.len() + 16);
        combined.extend_from_slice(ciphertext);
        combined.extend_from_slice(tag_16);
        self.cipher
            .decrypt(
                nonce,
                Payload {
                    msg: &combined,
                    aad: &aad,
                },
            )
            .map_err(|_| AirPlayError::Crypto("audio decrypt failed".into()))
    }
}

fn counter_nonce(counter: u64) -> [u8; 12] {
    let mut nonce = [0u8; 12];
    nonce[4..12].copy_from_slice(&counter.to_le_bytes());
    nonce
}

fn build_audio_aad(rtp_timestamp: u32, ssrc: u32) -> [u8; 8] {
    let mut aad = [0u8; 8];
    aad[0..4].copy_from_slice(&rtp_timestamp.to_be_bytes());
    aad[4..8].copy_from_slice(&ssrc.to_be_bytes());
    aad
}
