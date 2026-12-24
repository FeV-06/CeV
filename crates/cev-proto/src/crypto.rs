use core::sync::atomic::{AtomicU64, Ordering};

use chacha20poly1305::{
    ChaCha20Poly1305, Key, Nonce, Tag,
    aead::{AeadInOut, KeyInit, inout::InOutBuf},
};
use hkdf::Hkdf;
use sha2::{Digest, Sha256};

/// Domain-separated identity for a unique, high-entropy device credential.
/// This is not suitable for deriving identities from the legacy shared key.
pub fn device_key_id(key: &[u8; 32]) -> [u8; 32] {
    let mut h = Sha256::new();
    h.update(b"cev-device-identity-v1\0");
    h.update(key);
    h.finalize().into()
}
pub use x25519_dalek::PublicKey as X25519PublicKey;
use x25519_dalek::{EphemeralSecret, PublicKey};

pub const KEY_LEN: usize = 32;
pub const TAG_LEN: usize = 16;
pub const HEADER_LEN: usize = 14;
pub const MAGIC_VER: u8 = 0xC2;

pub const FLAG_DATA: u8 = 0x00;

#[inline]
pub const fn normalize_session_id(raw: u32) -> u32 {
    (raw & !1) | 2
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(u8)]
pub enum Direction {
    ClientToServer = 1,
    ServerToClient = 2,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum CryptoError {
    BufferTooSmall,
    InvalidHeader,
    ReplayOrStale,
    AuthFailed,
    RngFailed,
}

#[derive(Debug, Clone)]
pub struct ReplayWindow {
    max_seq: u64,
    bitmap: u64,
}

impl Default for ReplayWindow {
    fn default() -> Self {
        Self::new()
    }
}

impl ReplayWindow {
    pub const fn new() -> Self {
        Self {
            max_seq: 0,
            bitmap: 0,
        }
    }

    pub fn check(&self, seq: u64, strict_order: bool) -> bool {
        if seq == 0 {
            return false;
        }
        if strict_order {
            return seq > self.max_seq;
        }
        if seq > self.max_seq {
            return true;
        }
        let diff = self.max_seq - seq;
        if diff >= 64 {
            return false;
        }
        (self.bitmap & (1u64 << diff)) == 0
    }

    pub fn accept(&mut self, seq: u64) {
        if seq > self.max_seq {
            let shift = seq - self.max_seq;
            if shift >= 64 {
                self.bitmap = 1;
            } else {
                self.bitmap = (self.bitmap << shift) | 1;
            }
            self.max_seq = seq;
        } else {
            let diff = self.max_seq - seq;
            if diff < 64 {
                self.bitmap |= 1u64 << diff;
            }
        }
    }
}

pub struct SessionCipher {
    cipher: ChaCha20Poly1305,
    session_id: u32,
    tx_seq: AtomicU64,
}

impl SessionCipher {
    pub fn new(key_bytes: &[u8; KEY_LEN], session_id: u32) -> Self {
        let key = Key::from(*key_bytes);
        Self {
            cipher: ChaCha20Poly1305::new(&key),
            session_id: normalize_session_id(session_id),
            tx_seq: AtomicU64::new(1),
        }
    }

    #[inline]
    pub fn session_id(&self) -> u32 {
        self.session_id
    }

    #[inline]
    fn make_nonce(dir: Direction, session_id: u32, seq: u64) -> Nonce {
        let sid_dir = match dir {
            Direction::ClientToServer => session_id & !1,
            Direction::ServerToClient => session_id | 1,
        };
        let mut n = [0u8; 12];
        n[0..4].copy_from_slice(&sid_dir.to_le_bytes());
        n[4..12].copy_from_slice(&seq.to_le_bytes());
        Nonce::from(n)
    }

    #[inline]
    pub fn peek_header(packet: &[u8]) -> Result<(u8, u32, u64), CryptoError> {
        if packet.len() < HEADER_LEN + TAG_LEN || packet[0] != MAGIC_VER {
            return Err(CryptoError::InvalidHeader);
        }
        let flags = packet[1];
        let sid = u32::from_le_bytes([packet[2], packet[3], packet[4], packet[5]]);
        let mut seq_bytes = [0u8; 8];
        seq_bytes.copy_from_slice(&packet[6..14]);
        let seq = u64::from_le_bytes(seq_bytes);
        Ok((flags, sid, seq))
    }

    pub fn seal_into(
        &self,
        dir: Direction,
        flags: u8,
        plaintext: &[u8],
        out: &mut [u8],
    ) -> Result<usize, CryptoError> {
        self.seal_into_session(dir, self.session_id, flags, plaintext, out)
    }

    pub fn seal_into_session(
        &self,
        dir: Direction,
        session_id: u32,
        flags: u8,
        plaintext: &[u8],
        out: &mut [u8],
    ) -> Result<usize, CryptoError> {
        let sid = normalize_session_id(session_id);
        let total = HEADER_LEN + plaintext.len() + TAG_LEN;
        if out.len() < total {
            return Err(CryptoError::BufferTooSmall);
        }
        let seq = self.tx_seq.fetch_add(1, Ordering::Relaxed);
        out[0] = MAGIC_VER;
        out[1] = flags;
        out[2..6].copy_from_slice(&sid.to_le_bytes());
        out[6..14].copy_from_slice(&seq.to_le_bytes());
        out[HEADER_LEN..HEADER_LEN + plaintext.len()].copy_from_slice(plaintext);

        let nonce = Self::make_nonce(dir, sid, seq);
        let (aad, rest) = out.split_at_mut(HEADER_LEN);
        let (ct_slice, tag_slice) = rest.split_at_mut(plaintext.len());
        let tag = self
            .cipher
            .encrypt_inout_detached(&nonce, aad, InOutBuf::from(ct_slice))
            .map_err(|_| CryptoError::AuthFailed)?;
        tag_slice[..TAG_LEN].copy_from_slice(tag.as_slice());
        Ok(total)
    }

    pub fn open_in_place<'a>(
        &self,
        expected_dir: Direction,
        packet: &'a mut [u8],
        replay: &mut ReplayWindow,
        strict_order: bool,
    ) -> Result<(u8, &'a [u8]), CryptoError> {
        let (flags, sid, pt) =
            self.open_in_place_any_session(expected_dir, packet, replay, strict_order)?;
        if sid != self.session_id {
            return Err(CryptoError::InvalidHeader);
        }
        Ok((flags, pt))
    }

    pub fn open_in_place_any_session<'a>(
        &self,
        expected_dir: Direction,
        packet: &'a mut [u8],
        replay: &mut ReplayWindow,
        strict_order: bool,
    ) -> Result<(u8, u32, &'a [u8]), CryptoError> {
        let (flags, sid, seq) = Self::peek_header(packet)?;
        if !replay.check(seq, strict_order) {
            return Err(CryptoError::ReplayOrStale);
        }

        let ct_len = packet.len() - HEADER_LEN - TAG_LEN;
        let nonce = Self::make_nonce(expected_dir, sid, seq);
        let (aad, rest) = packet.split_at_mut(HEADER_LEN);
        let (ct_slice, tag_slice) = rest.split_at_mut(ct_len);
        let mut tag_arr = [0u8; TAG_LEN];
        tag_arr.copy_from_slice(&tag_slice[..TAG_LEN]);
        let tag = Tag::from(tag_arr);

        self.cipher
            .decrypt_inout_detached(&nonce, aad, InOutBuf::from(ct_slice), &tag)
            .map_err(|_| CryptoError::AuthFailed)?;

        replay.accept(seq);
        Ok((flags, sid, &packet[HEADER_LEN..HEADER_LEN + ct_len]))
    }
}

pub fn random_bytes<const N: usize>() -> Result<[u8; N], CryptoError> {
    let mut buf = [0u8; N];
    getrandom::fill(&mut buf).map_err(|_| CryptoError::RngFailed)?;
    Ok(buf)
}

pub fn derive_pairing_key(
    shared_secret: &[u8; 32],
    cli_nonce: &[u8; 16],
    srv_nonce: &[u8; 16],
    pin: &str,
) -> [u8; 32] {
    let mut salt = [0u8; 32];
    salt[..16].copy_from_slice(cli_nonce);
    salt[16..32].copy_from_slice(srv_nonce);

    let mut ikm = Vec::with_capacity(32 + pin.len());
    ikm.extend_from_slice(shared_secret);
    ikm.extend_from_slice(pin.as_bytes());

    let hk = Hkdf::<Sha256>::new(Some(&salt), &ikm);
    let mut okm = [0u8; 32];
    hk.expand(b"cev-pair-v1", &mut okm)
        .expect("32-byte HKDF expand never fails");
    okm
}

pub fn pairing_mac(
    auth_key: &[u8; 32],
    label: &[u8],
    cli_pk: &[u8; 32],
    srv_pk: &[u8; 32],
) -> [u8; 32] {
    let mut hasher = Sha256::new();
    hasher.update(auth_key);
    hasher.update(label);
    hasher.update(cli_pk);
    hasher.update(srv_pk);
    let digest = hasher.finalize();
    let mut out = [0u8; 32];
    out.copy_from_slice(&digest);
    out
}

pub fn ct_eq(a: &[u8], b: &[u8]) -> bool {
    if a.len() != b.len() {
        return false;
    }
    let mut diff = 0u8;
    for (x, y) in a.iter().zip(b.iter()) {
        diff |= x ^ y;
    }
    diff == 0
}

pub fn seal_psk_grant(auth_key: &[u8; 32], psk: &[u8; 32]) -> Result<[u8; 48], CryptoError> {
    let cipher = ChaCha20Poly1305::new(&Key::from(*auth_key));
    let nonce = Nonce::from([0xA5u8; 12]);
    let mut out = [0u8; 48];
    out[..32].copy_from_slice(psk);
    let (ct, tag_slot) = out.split_at_mut(32);
    let tag = cipher
        .encrypt_inout_detached(&nonce, b"cev-psk-grant", InOutBuf::from(ct))
        .map_err(|_| CryptoError::AuthFailed)?;
    tag_slot.copy_from_slice(tag.as_slice());
    Ok(out)
}

pub fn open_psk_grant(auth_key: &[u8; 32], grant: &[u8; 48]) -> Result<[u8; 32], CryptoError> {
    let cipher = ChaCha20Poly1305::new(&Key::from(*auth_key));
    let nonce = Nonce::from([0xA5u8; 12]);
    let mut buf = [0u8; 32];
    buf.copy_from_slice(&grant[..32]);
    let mut tag_arr = [0u8; 16];
    tag_arr.copy_from_slice(&grant[32..48]);
    cipher
        .decrypt_inout_detached(
            &nonce,
            b"cev-psk-grant",
            InOutBuf::from(&mut buf[..]),
            &Tag::from(tag_arr),
        )
        .map_err(|_| CryptoError::AuthFailed)?;
    Ok(buf)
}

pub fn new_ephemeral_keypair() -> (EphemeralSecret, PublicKey) {
    let sk = EphemeralSecret::random();
    let pk = PublicKey::from(&sk);
    (sk, pk)
}

pub fn encode_hex(bytes: &[u8]) -> String {
    const HEX: &[u8; 16] = b"0123456789abcdef";
    let mut s = String::with_capacity(bytes.len() * 2);
    for &b in bytes {
        s.push(HEX[(b >> 4) as usize] as char);
        s.push(HEX[(b & 0x0f) as usize] as char);
    }
    s
}

pub fn decode_hex_32(s: &str) -> Option<[u8; 32]> {
    let s = s.trim();
    if s.len() != 64 {
        return None;
    }
    let mut out = [0u8; 32];
    let bytes = s.as_bytes();
    for i in 0..32 {
        let hi = hex_val(bytes[i * 2])?;
        let lo = hex_val(bytes[i * 2 + 1])?;
        out[i] = (hi << 4) | lo;
    }
    Some(out)
}

#[inline]
fn hex_val(b: u8) -> Option<u8> {
    match b {
        b'0'..=b'9' => Some(b - b'0'),
        b'a'..=b'f' => Some(b - b'a' + 10),
        b'A'..=b'F' => Some(b - b'A' + 10),
        _ => None,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn roundtrip_aead_and_replay() {
        let key = [7u8; 32];
        let tx = SessionCipher::new(&key, 0x1234_5678);
        let rx = SessionCipher::new(&key, 0x1234_5678);
        let mut replay = ReplayWindow::new();

        let mut pkt = [0u8; 128];
        let n = tx
            .seal_into(Direction::ClientToServer, FLAG_DATA, b"hello cev", &mut pkt)
            .unwrap();
        let mut copy = pkt[..n].to_vec();
        let (flags, pt) = rx
            .open_in_place(Direction::ClientToServer, &mut copy, &mut replay, false)
            .unwrap();
        assert_eq!(flags, FLAG_DATA);
        assert_eq!(pt, b"hello cev");

        // Replay must fail
        let mut copy2 = pkt[..n].to_vec();
        assert_eq!(
            rx.open_in_place(Direction::ClientToServer, &mut copy2, &mut replay, false),
            Err(CryptoError::ReplayOrStale)
        );
    }

    #[test]
    fn pairing_x25519_pin_roundtrip() {
        let (cli_sk, cli_pk) = new_ephemeral_keypair();
        let (srv_sk, srv_pk) = new_ephemeral_keypair();
        let cli_nonce = [1u8; 16];
        let srv_nonce = [2u8; 16];
        let pin = "482910";

        let srv_shared = srv_sk.diffie_hellman(&cli_pk);
        let cli_shared = cli_sk.diffie_hellman(&srv_pk);
        assert_eq!(srv_shared.as_bytes(), cli_shared.as_bytes());

        let srv_auth = derive_pairing_key(srv_shared.as_bytes(), &cli_nonce, &srv_nonce, pin);
        let cli_auth = derive_pairing_key(cli_shared.as_bytes(), &cli_nonce, &srv_nonce, pin);
        assert_eq!(srv_auth, cli_auth);

        let psk = [42u8; 32];
        let grant = seal_psk_grant(&srv_auth, &psk).unwrap();
        let recovered = open_psk_grant(&cli_auth, &grant).unwrap();
        assert_eq!(recovered, psk);

        let wrong_auth =
            derive_pairing_key(cli_shared.as_bytes(), &cli_nonce, &srv_nonce, "000000");
        assert_eq!(
            open_psk_grant(&wrong_auth, &grant),
            Err(CryptoError::AuthFailed)
        );
    }
}
