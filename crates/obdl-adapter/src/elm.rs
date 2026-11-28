//! ELM327 command layer: AT commands, OBD requests, response parsing.

use std::time::Instant;

use indexmap::{IndexMap, IndexSet};
use obdl_core::decoders::{decode_dtc, mask_to_ids, nbytes};

use crate::error::AdapterError;
use crate::transport::{secs, Transport};

pub const PROTOCOLS: &[(u8, &str)] = &[
    (1, "SAE J1850 PWM (41.6 kbaud)"),
    (2, "SAE J1850 VPW (10.4 kbaud)"),
    (3, "ISO 9141-2 (5 baud init)"),
    (4, "ISO 14230-4 KWP (5 baud init)"),
    (5, "ISO 14230-4 KWP (fast init)"),
    (6, "ISO 15765-4 CAN (11 bit, 500 kbaud)"),
    (7, "ISO 15765-4 CAN (29 bit, 500 kbaud)"),
    (8, "ISO 15765-4 CAN (11 bit, 250 kbaud)"),
    (9, "ISO 15765-4 CAN (29 bit, 250 kbaud)"),
    (10, "SAE J1939 CAN (29 bit, 250 kbaud)"),
    (11, "User1 CAN (11 bit, 125 kbaud)"),
    (12, "User2 CAN (11 bit, 50 kbaud)"),
];

pub fn protocol_label(n: u8) -> Option<&'static str> {
    PROTOCOLS.iter().find(|(k, _)| *k == n).map(|(_, v)| *v)
}

pub const ERROR_WORDS: &[&str] = &[
    "NO DATA", "UNABLE TO CONNECT", "CAN ERROR", "BUS ERROR", "BUS INIT", "STOPPED", "BUFFER FULL", "DATA ERROR",
    "FB ERROR", "LV RESET", "ACT ALERT", "<TIMEOUT>", "?",
];

/// Called with (">>", command) and ("<<", raw reply) for every exchange.
pub type Logger = Box<dyn FnMut(&str, &str) + Send>;

/// The reply to one OBD request.
#[derive(Clone, Debug, Default, PartialEq)]
pub struct Response {
    /// ecu -> messages starting with SID+0x40, in arrival order.
    pub data: IndexMap<String, Vec<Vec<u8>>>,
    /// ecu -> negative response code.
    pub negative: IndexMap<String, u8>,
    pub lines: Vec<String>,
    pub elapsed: f64,
}

impl Response {
    pub fn ok(&self) -> bool {
        !self.data.is_empty()
    }

    pub fn errors(&self) -> Vec<String> {
        self.lines
            .iter()
            .filter(|l| {
                let u = l.to_uppercase();
                ERROR_WORDS.iter().any(|w| u.starts_with(w))
            })
            .cloned()
            .collect()
    }
}

/// `^[0-9A-Fa-f]+$`
pub fn is_hex(s: &str) -> bool {
    !s.is_empty() && s.bytes().all(|c| c.is_ascii_hexdigit())
}

fn unhex(s: &str) -> Vec<u8> {
    (0..s.len() / 2).map(|i| u8::from_str_radix(&s[2 * i..2 * i + 2], 16).unwrap_or(0)).collect()
}

/// Split a raw reply into trimmed, non-empty lines (the prompt removed).
fn split_lines(raw: &str) -> impl Iterator<Item = &str> {
    raw.split(['\r', '\n']).map(str::trim).filter(|l| !l.is_empty())
}

pub struct Elm327 {
    t: Box<dyn Transport>,
    log: Option<Logger>,
    pub protocol: Option<u8>,
    pub protocol_name: String,
    pub version: String,
}

impl Elm327 {
    pub fn new(t: Box<dyn Transport>) -> Self {
        Elm327 { t, log: None, protocol: None, protocol_name: String::new(), version: String::new() }
    }

    pub fn with_logger(t: Box<dyn Transport>, log: Logger) -> Self {
        let mut e = Self::new(t);
        e.log = Some(log);
        e
    }

    pub fn set_logger(&mut self, log: Option<Logger>) {
        self.log = log;
    }

    pub fn transport(&mut self) -> &mut dyn Transport {
        &mut *self.t
    }

    pub fn into_transport(self) -> Box<dyn Transport> {
        self.t
    }

    fn logged(&mut self, dir: &str, text: &str) {
        if let Some(l) = self.log.as_mut() {
            l(dir, text);
        }
    }

    // ---- low level ----------------------------------------------------------------------------------------

    /// Send one command and return the reply lines without echo and blanks; "<TIMEOUT>" is appended when the
    /// prompt never came.
    pub fn cmd(&mut self, c: &str, timeout: f64) -> Result<Vec<String>, AdapterError> {
        if !c.is_ascii() {
            return Err(AdapterError::new(format!("UnicodeEncodeError: command {:?} is not ASCII", c)));
        }
        self.t.reset_input();
        self.t.write(format!("{}\r", c).as_bytes())?;
        let (raw, complete) = self.t.read_until_prompt(secs(timeout))?;
        self.logged(">>", c);
        self.logged("<<", &raw);
        let echo = c.replace(' ', "").to_uppercase();
        let stripped = raw.replace('>', "");
        let mut lines: Vec<String> = split_lines(&stripped)
            .filter(|l| l.replace(' ', "").to_uppercase() != echo)
            .map(str::to_string)
            .collect();
        if !complete {
            lines.push("<TIMEOUT>".into());
        }
        Ok(lines)
    }

    pub fn at(&mut self, c: &str, timeout: f64) -> Result<String, AdapterError> {
        Ok(self.cmd(c, timeout)?.join(" | "))
    }

    // ---- setup --------------------------------------------------------------------------------------------

    /// Reset the adapter and set it up for parsing (no echo, no spaces, headers on); returns the version line.
    pub fn init(&mut self) -> Result<String, AdapterError> {
        self.t.write(b"\r")?;
        self.t.read_until_prompt(secs(1.0))?;
        let lines = self.cmd("ATZ", 5.0)?;
        self.version = lines
            .iter()
            .find(|l| {
                let u = l.to_uppercase();
                u.contains("ELM") || u.contains("STN")
            })
            .cloned()
            .unwrap_or_else(|| lines.join(" "));
        for c in ["ATE0", "ATL0", "ATS0", "ATH1", "ATAT1", "ATSP0"] {
            self.cmd(c, 2.0)?;
        }
        Ok(self.version.clone())
    }

    /// Ask the car for PIDs 00-20 (this runs the protocol search); on a reply, learn the protocol.
    pub fn connect_vehicle(&mut self, timeout: f64) -> Result<(bool, Vec<String>), AdapterError> {
        let lines = self.cmd("0100", timeout)?;
        let ok = lines.iter().any(|l| is_hex(&l.replace(' ', "")));
        self.protocol = None;
        if ok {
            let dpn = self.cmd("ATDPN", 2.0)?;
            let mut n = dpn.first().map(|s| s.to_uppercase()).unwrap_or_default();
            if n.chars().count() == 2 && n.starts_with('A') {
                n = n[1..].to_string();
            }
            if n.len() == 1 && "123456789ABC".contains(n.as_str()) {
                self.protocol = u8::from_str_radix(&n, 16).ok();
            }
            self.protocol_name = self.at("ATDP", 2.0)?;
        }
        Ok((ok, lines))
    }

    pub fn is_can(&self) -> bool {
        matches!(self.protocol, Some(6..=12))
    }

    pub fn is_29bit(&self) -> bool {
        matches!(self.protocol, Some(7 | 9 | 10))
    }

    // ---- parsing ------------------------------------------------------------------------------------------

    /// Group reply lines per ECU and reassemble ISO-TP multi-frame messages.
    ///
    /// Strict on CAN: cheap adapters sometimes lose a character or a frame, and a reply short by one byte can
    /// still look like valid PIDs with every value after the gap shifted. A line with an odd number of hex digits
    /// spoils that ECU's reply; short single frames, out-of-sequence and unfinished multi-frame messages are
    /// dropped rather than guessed. Off CAN, the header (3 bytes) and checksum (1 byte) are stripped.
    pub fn parse(&self, lines: &[String]) -> IndexMap<String, Vec<Vec<u8>>> {
        let can = self.is_can();
        let b29 = self.is_29bit();
        let mut frames: IndexMap<String, Vec<Vec<u8>>> = IndexMap::new();
        let mut spoiled: IndexSet<String> = IndexSet::new();
        for l in lines {
            let h = l.replace(' ', "");
            if !is_hex(&h) {
                continue;
            }
            if can {
                let hl = if b29 { 8 } else { 3 };
                if h.len() < hl + 2 {
                    continue;
                }
                let hdr = h[..hl].to_uppercase();
                let body = &h[hl..];
                let ecu = if b29 { hdr[hl - 2..].to_string() } else { hdr };
                if body.len() % 2 == 1 || body.len() > 16 {
                    spoiled.insert(ecu);
                    continue;
                }
                frames.entry(ecu).or_default().push(unhex(body));
            } else {
                if h.len() % 2 == 1 {
                    continue;
                }
                let b = unhex(&h);
                if b.len() < 5 {
                    continue;
                }
                frames.entry(format!("{:02X}", b[2])).or_default().push(b[3..b.len() - 1].to_vec());
            }
        }
        if !can {
            return frames;
        }
        let mut out = IndexMap::new();
        for (ecu, fl) in frames {
            if spoiled.contains(&ecu) {
                continue;
            }
            let mut msgs = Vec::new();
            let mut cur: Option<Vec<u8>> = None;
            let mut need = 0usize;
            let mut seq = 0u8;
            for f in &fl {
                if f.is_empty() {
                    continue;
                }
                match f[0] >> 4 {
                    0 => {
                        // single frame: the declared length must fit
                        let n = (f[0] & 0xF) as usize;
                        if (1..=7).contains(&n) && f.len() > n {
                            msgs.push(f[1..1 + n].to_vec());
                        }
                        cur = None;
                    }
                    1 => {
                        // first frame of a multi-frame message
                        cur = None;
                        if f.len() == 8 {
                            need = (((f[0] & 0xF) as usize) << 8) | f[1] as usize;
                            cur = Some(f[2..].to_vec());
                            seq = 1;
                        }
                    }
                    2 => {
                        // consecutive frame: must be the next sequence number
                        match cur.as_mut() {
                            Some(c) if (f[0] & 0xF) == seq && f.len() >= 2 => {
                                c.extend_from_slice(&f[1..]);
                                seq = (seq + 1) & 0xF;
                                if c.len() >= need {
                                    msgs.push(c[..need].to_vec());
                                    cur = None;
                                }
                            }
                            _ => cur = None,
                        }
                    }
                    _ => {}
                }
            }
            // an unfinished multi-frame message lost frames: dropped
            out.insert(ecu, msgs);
        }
        out
    }

    // ---- OBD services -------------------------------------------------------------------------------------

    /// One request; `count_hint` appends the expected number of replies (lets the adapter return early).
    pub fn query(&mut self, service: u8, data: &[u8], timeout: f64, count_hint: Option<u32>) -> Result<Response, AdapterError> {
        let mut c = format!("{:02X}{}", service, obdl_core::decoders::hex_upper(data));
        if let Some(n) = count_hint.filter(|n| *n != 0) {
            c.push_str(&format!("{:X}", n));
        }
        let t0 = Instant::now();
        let lines = self.cmd(&c, timeout)?;
        let mut resp = Response { lines, elapsed: t0.elapsed().as_secs_f64(), ..Default::default() };
        let parsed = self.parse(&resp.lines);
        for (ecu, msgs) in parsed {
            for m in msgs {
                if m.is_empty() {
                    continue;
                }
                if m[0] as u16 == service as u16 + 0x40 {
                    resp.data.entry(ecu.clone()).or_default().push(m);
                } else if m[0] == 0x7F && m.len() >= 3 && m[1] == service {
                    resp.negative.insert(ecu.clone(), m[2]);
                }
            }
        }
        Ok(resp)
    }

    /// Walk the 00/20/40... "supported IDs" bitmasks for services 01, 02, 06, 09.
    pub fn supported(&mut self, service: u8, extra: &[u8]) -> Result<IndexMap<String, Vec<u8>>, AdapterError> {
        let mut result: IndexMap<String, IndexSet<u16>> = IndexMap::new();
        let off = 2 + extra.len();
        for base in (0u16..0x100).step_by(0x20) {
            let mut req = vec![base as u8];
            req.extend_from_slice(extra);
            let r = self.query(service, &req, 3.0, None)?;
            let mut got = false;
            for (ecu, msgs) in &r.data {
                for m in msgs {
                    if m.len() >= off + 4 && m[1] as u16 == base {
                        let ids = mask_to_ids(base as u8, &m[off..off + 4]);
                        // ids past 0xFF wrap in u8; recover them from their bit position
                        let set = result.entry(ecu.clone()).or_default();
                        for id in ids {
                            let v = if (id as u16) <= base { id as u16 + 0x100 } else { id as u16 };
                            set.insert(v);
                        }
                        got = true;
                    }
                }
            }
            if !got || !result.values().any(|s| s.contains(&(base + 0x20))) {
                break;
            }
        }
        // Drop the 20/40/60... entries: they only mean "next bitmask exists".
        Ok(result
            .into_iter()
            .map(|(ecu, s)| {
                let mut v: Vec<u8> = s.into_iter().filter(|p| p % 0x20 != 0).map(|p| p as u8).collect();
                v.sort_unstable();
                (ecu, v)
            })
            .collect())
    }

    /// Service 01 read; several PIDs per request on CAN. Returns {pid: {ecu: bytes}}. A message whose bytes don't
    /// add up exactly is a transmission error and contributes nothing.
    pub fn read_pids(
        &mut self,
        pids: &[u8],
        timeout: f64,
        count_hint: Option<u32>,
    ) -> Result<IndexMap<u8, IndexMap<String, Vec<u8>>>, AdapterError> {
        let r = self.query(0x01, pids, timeout, count_hint)?;
        Ok(split_pids(&r, pids))
    }

    pub fn vehicle_info(&mut self, pid: u8) -> Result<IndexMap<String, Vec<u8>>, AdapterError> {
        let r = self.query(0x09, &[pid], 5.0, None)?;
        let can = self.is_can();
        let mut out = IndexMap::new();
        for (ecu, msgs) in r.data {
            let v = if can {
                let m = &msgs[0];
                if m.len() > 3 { m[3..].to_vec() } else { Vec::new() } // 49 pid count data...
            } else {
                // 49 pid seq data
                msgs.iter().filter(|m| m.len() >= 3 && m[1] == pid).flat_map(|m| m[3..].iter().copied()).collect()
            };
            out.insert(ecu, v);
        }
        Ok(out)
    }

    /// Trouble codes of service 03 (stored), 07 (pending) or 0A (permanent).
    pub fn dtcs(&mut self, service: u8) -> Result<(IndexMap<String, Vec<String>>, Response), AdapterError> {
        let r = self.query(service, &[], 5.0, None)?;
        let skip = if self.is_can() { 2 } else { 1 };
        let mut out = IndexMap::new();
        for (ecu, msgs) in &r.data {
            let raw: Vec<u8> = msgs.iter().flat_map(|m| m.iter().skip(skip).copied()).collect();
            let codes = raw
                .chunks_exact(2)
                .filter(|p| p[0] != 0 || p[1] != 0)
                .map(|p| decode_dtc(p[0], p[1]))
                .collect();
            out.insert(ecu.clone(), codes);
        }
        Ok((out, r))
    }

    /// ReadDataByIdentifier (0x22) to one physical ECU on 11-bit CAN. Read-only.
    /// Returns (data, None) on success or (None, negative response code if any).
    pub fn uds_read(&mut self, request_id: &str, did: u16) -> Result<(Option<Vec<u8>>, Option<u8>), AdapterError> {
        let rid = u32::from_str_radix(request_id.trim(), 16)
            .map_err(|_| AdapterError::new(format!("ValueError: bad request id {:?}", request_id)))?;
        self.cmd(&format!("ATSH{}", request_id), 2.0)?;
        let r = self.query(0x22, &did.to_be_bytes(), 2.0, None)?;
        let resp_id = format!("{:03X}", rid + 8);
        if let Some(msgs) = r.data.get(&resp_id) {
            for m in msgs {
                if m.len() >= 3 && u16::from_be_bytes([m[1], m[2]]) == did {
                    return Ok((Some(m[3..].to_vec()), None));
                }
            }
        }
        Ok((None, r.negative.get(&resp_id).copied()))
    }

    pub fn reset_header(&mut self) -> Result<(), AdapterError> {
        self.cmd(if self.is_29bit() { "ATSH18DB33F1" } else { "ATSH7DF" }, 2.0)?;
        Ok(())
    }

    // ---- raw bus monitor ----------------------------------------------------------------------------------

    /// ATMA: dump every frame on the bus (silent monitoring) for `seconds`.
    pub fn monitor(&mut self, seconds: f64) -> Result<Vec<String>, AdapterError> {
        self.t.reset_input();
        self.t.write(b"ATMA\r")?;
        let (mut raw, ended) = self.t.read_until_prompt(secs(seconds))?;
        if !ended {
            self.t.write(b"\r")?; // any character stops monitoring
            let (more, _) = self.t.read_until_prompt(secs(3.0))?;
            raw.push_str(&more);
        }
        if self.log.is_some() {
            let n = raw.chars().count();
            let mut shown: String = raw.chars().take(4000).collect();
            if n > 4000 {
                shown.push_str("...(truncated in log)");
            }
            self.logged(">>", "ATMA");
            self.logged("<<", &shown);
        }
        let stripped = raw.replace('>', "");
        Ok(split_lines(&stripped).filter(|l| *l != "ATMA").map(str::to_string).collect())
    }
}

/// Split Service 01 reply messages into per-PID data, all or nothing per message.
pub fn split_pids(r: &Response, pids: &[u8]) -> IndexMap<u8, IndexMap<String, Vec<u8>>> {
    let mut values: IndexMap<u8, IndexMap<String, Vec<u8>>> = IndexMap::new();
    for (ecu, msgs) in &r.data {
        for m in msgs {
            let mut got: IndexMap<u8, Vec<u8>> = IndexMap::new();
            let mut i = 1;
            while i < m.len() {
                let pid = m[i];
                if !pids.contains(&pid) || got.contains_key(&pid) {
                    break;
                }
                let n = match nbytes(pid) {
                    Some(n) if n > 0 => Some(n),
                    _ if pids.len() == 1 => Some(m.len() - i - 1),
                    _ => None,
                };
                let n = match n {
                    Some(n) if n > 0 && i + 1 + n <= m.len() => n,
                    _ => break,
                };
                got.insert(pid, m[i + 1..i + 1 + n].to_vec());
                i += 1 + n;
            }
            if i == m.len() && !got.is_empty() {
                for (pid, v) in got {
                    values.entry(pid).or_default().insert(ecu.clone(), v);
                }
            }
        }
    }
    values
}

#[cfg(test)]
#[path = "elm_tests.rs"]
mod tests;
