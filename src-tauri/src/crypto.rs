//! End-to-end crypto, byte-compatible with the existing apps
//! (`mydesk-rebuild/crypto.js`, which the Android/Windows apps speak):
//!
//! - internal connection token -> PBKDF2-HMAC-SHA256, 100k rounds,
//!   salt `twindesk-e2e-v1` -> 256-bit key -> AES-256-GCM
//! - object token: `base64(12-byte nonce || ciphertext || 16-byte tag)`
//! - auth header value: hex HMAC-SHA256(key, `twindesk-auth-v1`)
//! - file blob: 12-byte base nonce, then frames of
//!   `u32be(len) || ciphertext || tag`, each frame at most 256 KiB of
//!   plaintext, frame nonce = base nonce XOR frame index (u32be in the
//!   last 4 bytes).
//!
//! The token is internal only: it is exchanged after Connect + Allow
//! and is never shown or typed (no pairing code anywhere).

use aes_gcm::aead::{Aead, KeyInit};
use aes_gcm::{Aes256Gcm, Nonce};
use base64::{engine::general_purpose::STANDARD as B64, Engine};
use hmac::{Hmac, Mac};
use rand::RngCore;
use serde_json::Value;
use sha2::Sha256;

type HmacSha256 = Hmac<Sha256>;

pub const FILE_CHUNK: usize = 256 * 1024;
const PBKDF2_ROUNDS: u32 = 100_000;
const SALT: &[u8] = b"twindesk-e2e-v1";

pub fn normalize_code(code: &str) -> String {
    code.chars()
        .filter(|c| c.is_ascii_alphanumeric())
        .collect::<String>()
        .to_ascii_uppercase()
}

pub fn random_bytes(n: usize) -> Vec<u8> {
    let mut buf = vec![0u8; n];
    rand::thread_rng().fill_bytes(&mut buf);
    buf
}

pub fn random_hex(n_bytes: usize) -> String {
    random_bytes(n_bytes)
        .iter()
        .map(|b| format!("{b:02x}"))
        .collect()
}

/// A fresh internal 6-digit token in the legacy `123-456` shape, so
/// existing phone/PC builds accept it after Allow.
pub fn new_token() -> String {
    let mut rng = rand::thread_rng();
    let digits: String = (0..6)
        .map(|_| char::from_digit(rng.next_u32() % 10, 10).unwrap())
        .collect();
    format!("{}-{}", &digits[..3], &digits[3..])
}

#[derive(Clone)]
pub struct CryptoBox {
    key: [u8; 32],
    pub auth_token: String,
}

impl CryptoBox {
    pub fn new(code: &str) -> Self {
        let mut key = [0u8; 32];
        pbkdf2::pbkdf2::<HmacSha256>(
            normalize_code(code).as_bytes(),
            SALT,
            PBKDF2_ROUNDS,
            &mut key,
        )
        .expect("pbkdf2 output length is fixed");
        let auth_token = hmac_hex(&key, b"twindesk-auth-v1");
        Self { key, auth_token }
    }

    fn cipher(&self) -> Aes256Gcm {
        Aes256Gcm::new_from_slice(&self.key).expect("32-byte key")
    }

    pub fn check_auth(&self, token: Option<&str>) -> bool {
        let Some(token) = token else { return false };
        if token.len() != self.auth_token.len() {
            return false;
        }
        // Constant-time compare.
        let mut diff = 0u8;
        for (a, b) in token.bytes().zip(self.auth_token.bytes()) {
            diff |= a ^ b;
        }
        diff == 0
    }

    pub fn enc_bytes(&self, data: &[u8]) -> String {
        let nonce = random_bytes(12);
        let ct = self
            .cipher()
            .encrypt(Nonce::from_slice(&nonce), data)
            .expect("aes-gcm encrypt");
        let mut raw = nonce;
        raw.extend_from_slice(&ct);
        B64.encode(raw)
    }

    pub fn dec_bytes(&self, token: &str) -> Option<Vec<u8>> {
        let raw = B64.decode(token.trim()).ok()?;
        if raw.len() < 12 + 16 {
            return None;
        }
        self.cipher()
            .decrypt(Nonce::from_slice(&raw[..12]), &raw[12..])
            .ok()
    }

    pub fn enc_obj(&self, obj: &Value) -> String {
        self.enc_bytes(obj.to_string().as_bytes())
    }

    pub fn dec_obj(&self, token: &str) -> Option<Value> {
        let plain = self.dec_bytes(token)?;
        serde_json::from_slice(&plain).ok()
    }

    pub fn file_id(&self, name: &str) -> String {
        hmac_hex(&self.key, format!("file:{name}").as_bytes())[..32].to_string()
    }

    fn chunk_nonce(base: &[u8; 12], index: u32) -> [u8; 12] {
        let mut nonce = *base;
        let ib = index.to_be_bytes();
        for i in 0..4 {
            nonce[8 + i] ^= ib[i];
        }
        nonce
    }

    /// Encrypt one file frame: `u32be(ct_len) || ct || tag`.
    pub fn encrypt_frame(&self, base: &[u8; 12], index: u32, plain: &[u8]) -> Vec<u8> {
        let nonce = Self::chunk_nonce(base, index);
        let ct = self
            .cipher()
            .encrypt(Nonce::from_slice(&nonce), plain)
            .expect("aes-gcm encrypt frame");
        let mut out = (ct.len() as u32).to_be_bytes().to_vec();
        out.extend_from_slice(&ct);
        out
    }

    pub fn decrypt_frame(
        &self,
        base: &[u8; 12],
        index: u32,
        frame: &[u8],
    ) -> Option<Vec<u8>> {
        let nonce = Self::chunk_nonce(base, index);
        self.cipher()
            .decrypt(Nonce::from_slice(&nonce), frame)
            .ok()
    }

    /// Whole in-memory file blob (small files / tools). Large files use
    /// the streaming helpers in server.rs with the same frame format.
    pub fn enc_file(&self, data: &[u8]) -> Vec<u8> {
        let base_vec = random_bytes(12);
        let mut base = [0u8; 12];
        base.copy_from_slice(&base_vec);
        let mut out = base_vec;
        let chunks = if data.is_empty() {
            vec![&[][..]]
        } else {
            data.chunks(FILE_CHUNK).collect::<Vec<_>>()
        };
        for (i, chunk) in chunks.iter().enumerate() {
            out.extend_from_slice(&self.encrypt_frame(&base, i as u32, chunk));
        }
        out
    }

    pub fn dec_file(&self, blob: &[u8]) -> Option<Vec<u8>> {
        if blob.len() < 12 {
            return None;
        }
        let mut base = [0u8; 12];
        base.copy_from_slice(&blob[..12]);
        let mut out = Vec::new();
        let mut pos = 12usize;
        let mut index = 0u32;
        while pos < blob.len() {
            if pos + 4 > blob.len() {
                return None;
            }
            let n = u32::from_be_bytes(blob[pos..pos + 4].try_into().ok()?) as usize;
            pos += 4;
            if n < 16 || n > FILE_CHUNK + 16 || pos + n > blob.len() {
                return None;
            }
            out.extend_from_slice(&self.decrypt_frame(&base, index, &blob[pos..pos + n])?);
            pos += n;
            index += 1;
        }
        Some(out)
    }
}

fn hmac_hex(key: &[u8], msg: &[u8]) -> String {
    let mut mac = <HmacSha256 as Mac>::new_from_slice(key).expect("hmac key");
    mac.update(msg);
    mac.finalize()
        .into_bytes()
        .iter()
        .map(|b| format!("{b:02x}"))
        .collect()
}

/// Inspect a partial encrypted blob on disk (resume support, same
/// contract as crypto.js `inspectPartialBlob`).
pub struct PartialInfo {
    pub valid_bytes: u64,
    pub plain_bytes: u64,
    pub frames: u64,
    pub base: Option<[u8; 12]>,
}

pub fn inspect_partial_blob(path: &std::path::Path) -> PartialInfo {
    use std::io::{Read, Seek, SeekFrom};
    let empty = PartialInfo {
        valid_bytes: 0,
        plain_bytes: 0,
        frames: 0,
        base: None,
    };
    let Ok(mut f) = std::fs::File::open(path) else {
        return empty;
    };
    let Ok(meta) = f.metadata() else { return empty };
    let size = meta.len();
    if size < 12 {
        return empty;
    }
    let mut base = [0u8; 12];
    if f.read_exact(&mut base).is_err() {
        return empty;
    }
    let mut pos = 12u64;
    let mut frames = 0u64;
    let mut plain = 0u64;
    loop {
        if pos + 4 > size {
            break;
        }
        let mut len_buf = [0u8; 4];
        if f.seek(SeekFrom::Start(pos)).is_err() || f.read_exact(&mut len_buf).is_err() {
            break;
        }
        let n = u32::from_be_bytes(len_buf) as u64;
        if n < 16 || n > (FILE_CHUNK + 16) as u64 || pos + 4 + n > size {
            break;
        }
        pos += 4 + n;
        frames += 1;
        plain += n - 16;
    }
    if frames == 0 {
        return empty;
    }
    PartialInfo {
        valid_bytes: pos,
        plain_bytes: plain,
        frames,
        base: Some(base),
    }
}
