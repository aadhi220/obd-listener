//! Sync protocol primitives shared by the listener and its tests (docs/SYNC_DESIGN.md).
//!
//! Signature: `hex(HMAC-SHA256(key, "OBDSYNC1\n" + METHOD + "\n" + target + "\n" + counter + "\n" + nonce + "\n"
//! + hex(sha256(body))))`, where `target` is the request path with its query exactly as sent.

use base64::alphabet;
use base64::engine::general_purpose::{GeneralPurpose, GeneralPurposeConfig, URL_SAFE_NO_PAD};
use base64::engine::DecodePaddingMode;
use base64::Engine;
use hmac::{Hmac, Mac};
use sha2::{Digest, Sha256};

use crate::PROTOCOL;

/// Lenient URL-safe base64: no padding needed, trailing bits ignored.
const LENIENT: GeneralPurpose = GeneralPurpose::new(
    &alphabet::URL_SAFE,
    GeneralPurposeConfig::new()
        .with_decode_allow_trailing_bits(true)
        .with_decode_padding_mode(DecodePaddingMode::Indifferent),
);

/// Decodes URL-safe base64 with or without `=` padding. Characters outside the base64 alphabets are skipped and
/// `+` / `/` are accepted as well, the way a non-strict decoder does. `None` for an impossible length.
pub fn b64url_decode(s: &str) -> Option<Vec<u8>> {
    let clean: String = s
        .chars()
        .filter_map(|c| match c {
            '+' => Some('-'),
            '/' => Some('_'),
            'A'..='Z' | 'a'..='z' | '0'..='9' | '-' | '_' => Some(c),
            _ => None,
        })
        .collect();
    LENIENT.decode(clean).ok()
}

/// Fills `buf` from the OS random source.
pub(crate) fn random_bytes(buf: &mut [u8]) {
    // The OS generator only fails on broken platforms; a zeroed key would be guessable, so stop instead.
    getrandom::getrandom(buf).expect("OS random number generator unavailable");
}

/// Lowercase hex of `bytes`.
pub fn hex(bytes: &[u8]) -> String {
    const DIGITS: &[u8; 16] = b"0123456789abcdef";
    let mut s = String::with_capacity(bytes.len() * 2);
    for &b in bytes {
        s.push(DIGITS[(b >> 4) as usize] as char);
        s.push(DIGITS[(b & 15) as usize] as char);
    }
    s
}

/// `n` random bytes as lowercase hex (device ids, nonces).
pub fn random_hex(n: usize) -> String {
    let mut b = vec![0u8; n];
    random_bytes(&mut b);
    hex(&b)
}

/// Lowercase hex sha256 of `data`.
pub fn sha256_hex(data: &[u8]) -> String {
    hex(&Sha256::digest(data))
}

/// A new pairing key: 32 random bytes, URL-safe base64 without padding.
pub fn new_key() -> String {
    let mut k = [0u8; 32];
    random_bytes(&mut k);
    URL_SAFE_NO_PAD.encode(k)
}

/// The request signature, lowercase hex.
pub fn sign(key: &[u8], method: &str, target: &str, counter: u64, nonce: &str, body: &[u8]) -> String {
    let msg = format!("OBDSYNC1\n{method}\n{target}\n{counter}\n{nonce}\n{}", sha256_hex(body));
    let mut mac = <Hmac<Sha256> as Mac>::new_from_slice(key).expect("HMAC accepts any key length");
    mac.update(msg.as_bytes());
    hex(&mac.finalize().into_bytes())
}

/// Constant-time equality of two byte strings (the length is not secret).
pub fn ct_eq(a: &[u8], b: &[u8]) -> bool {
    if a.len() != b.len() {
        return false;
    }
    a.iter().zip(b).fold(0u8, |acc, (x, y)| acc | (x ^ y)) == 0
}

/// Percent-encodes everything except `A-Z a-z 0-9 _ . - ~ /` (UTF-8 bytes, uppercase hex), like a URL path quote.
pub fn quote(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    for &b in s.as_bytes() {
        match b {
            b'A'..=b'Z' | b'a'..=b'z' | b'0'..=b'9' | b'_' | b'.' | b'-' | b'~' | b'/' => out.push(b as char),
            _ => out.push_str(&format!("%{b:02X}")),
        }
    }
    out
}

/// Decodes `%XX` escapes (invalid ones are kept as they are); the bytes are read as UTF-8 with U+FFFD for
/// anything malformed.
pub fn unquote(s: &str) -> String {
    if !s.contains('%') {
        return s.to_string();
    }
    let b = s.as_bytes();
    let mut out = Vec::with_capacity(b.len());
    let mut i = 0;
    while i < b.len() {
        if b[i] == b'%' && i + 2 < b.len() {
            if let (Some(h), Some(l)) = (hexval(b[i + 1]), hexval(b[i + 2])) {
                out.push(h << 4 | l);
                i += 3;
                continue;
            }
        }
        out.push(b[i]);
        i += 1;
    }
    String::from_utf8_lossy(&out).into_owned()
}

fn hexval(c: u8) -> Option<u8> {
    match c {
        b'0'..=b'9' => Some(c - b'0'),
        b'a'..=b'f' => Some(c - b'a' + 10),
        b'A'..=b'F' => Some(c - b'A' + 10),
        _ => None,
    }
}

/// The pairing deep link shown as a QR code.
pub fn pair_link(device_id: &str, name: &str, key: &str, port: u16) -> String {
    format!("obdsync://pair?v={PROTOCOL}&id={device_id}&name={}&key={key}&port={port}", quote(name))
}

/// Replay protection without a clock: the highest counter seen plus a bitmap of the 64 below it (as in IPsec).
/// A window restored from a saved counter treats every counter up to it as used, so a captured request can't be
/// replayed after a restart.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct ReplayWindow {
    highest: u64,
    bits: u64,
}

impl ReplayWindow {
    pub fn new(highest: u64) -> Self {
        ReplayWindow { highest, bits: if highest > 0 { u64::MAX } else { 0 } }
    }

    /// Highest counter accepted so far (what gets saved).
    pub fn highest(&self) -> u64 {
        self.highest
    }

    /// True when `c` has not been used and is not older than the window.
    pub fn fresh(&self, c: u64) -> bool {
        if c == 0 {
            return false;
        }
        if c > self.highest {
            return true;
        }
        let d = self.highest - c;
        d < 64 && (self.bits >> d) & 1 == 0
    }

    /// Marks `c` as used. Call only after [`fresh`](Self::fresh) said yes.
    pub fn accept(&mut self, c: u64) {
        if c > self.highest {
            let s = c - self.highest;
            self.bits = if s < 64 { (self.bits << s) | 1 } else { 1 };
            self.highest = c;
        } else {
            let d = self.highest - c;
            if d < 64 {
                self.bits |= 1 << d;
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const KEY_B64: &str = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8";

    fn key() -> Vec<u8> {
        (0u8..32).collect()
    }

    #[test]
    fn sign_matches_reference_vectors() {
        assert_eq!(
            sign(&key(), "GET", "/sync/v1/hello", 1, "00112233445566778899aabbccddeeff", b""),
            "f899b68898bad4b43a3e811076ec46ec5a2f08579de7a8cc8c610b17e0c53ff0"
        );
        assert_eq!(
            sign(
                &key(),
                "PUT",
                "/sync/v1/drives/drive-20261124-020946.csv?source=0123456789abcdef0123456789abcdef",
                42,
                "ffeeddccbbaa99887766554433221100",
                b"time,channel,value\n0.0,rpm,800\n"
            ),
            "1076d9325d13074548bc91ebb9f55f756b0e5d8191edbbf20bff4060b2115072"
        );
    }

    #[test]
    fn base64_decoding() {
        assert_eq!(b64url_decode(KEY_B64).unwrap(), key());
        assert_eq!(b64url_decode(&format!("{KEY_B64}=")).unwrap(), key());
        assert_eq!(b64url_decode("-_8").unwrap(), vec![0xfb, 0xff]);
        assert_eq!(b64url_decode("+/8").unwrap(), vec![0xfb, 0xff]);
        assert!(b64url_decode("abcde").is_none());
        assert_eq!(b64url_decode("").unwrap(), Vec::<u8>::new());
    }

    #[test]
    fn new_keys_are_32_bytes() {
        let k = new_key();
        assert_eq!(k.len(), 43);
        assert_eq!(b64url_decode(&k).unwrap().len(), 32);
        assert_ne!(k, new_key());
    }

    #[test]
    fn pair_link_quotes_the_name() {
        assert_eq!(
            pair_link("0123456789abcdef0123456789abcdef", "Laptop (DESKTOP-\u{c4}B C/x)", KEY_B64, 8790),
            "obdsync://pair?v=1&id=0123456789abcdef0123456789abcdef&name=Laptop%20%28DESKTOP-%C3%84B%20C/x%29\
             &key=AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8&port=8790"
        );
    }

    #[test]
    fn unquote_handles_bad_escapes() {
        assert_eq!(unquote("PC%20test%20phone"), "PC test phone");
        assert_eq!(unquote("%C3%84x"), "\u{c4}x");
        assert_eq!(unquote("100%"), "100%");
        assert_eq!(unquote("%zz%4"), "%zz%4");
        assert_eq!(unquote("%FF"), "\u{fffd}");
    }

    #[test]
    fn replay_window() {
        let mut w = ReplayWindow::new(0);
        assert!(!w.fresh(0));
        assert!(w.fresh(1));
        w.accept(1);
        assert!(!w.fresh(1));
        w.accept(4);
        assert!(w.fresh(2) && w.fresh(3));
        w.accept(3);
        assert!(!w.fresh(3) && w.fresh(2));
        w.accept(2);
        assert!(!w.fresh(2));
        assert_eq!(w.highest(), 4);
        // a jump of more than the window forgets everything below
        w.accept(200);
        assert!(!w.fresh(200 - 64) && w.fresh(200 - 63) && w.fresh(199));
        assert!(!w.fresh(4));
        // jump of exactly 64
        w.accept(264);
        assert!(!w.fresh(200) && w.fresh(201));
    }

    #[test]
    fn restored_window_treats_old_counters_as_used() {
        let w = ReplayWindow::new(10);
        assert!((1..=10).all(|c| !w.fresh(c)));
        assert!(w.fresh(11));
    }

    #[test]
    fn constant_time_compare() {
        assert!(ct_eq(b"abc", b"abc"));
        assert!(!ct_eq(b"abc", b"abd"));
        assert!(!ct_eq(b"abc", b"ab"));
    }
}
