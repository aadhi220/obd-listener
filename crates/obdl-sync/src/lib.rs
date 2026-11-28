//! Laptop sync listener (docs/SYNC_DESIGN.md, milestone 6).
//!
//! A paired phone uploads the drives it collected from the head unit. Same signed protocol as the head unit:
//! `GET /sync/v1/hello`, `GET /sync/v1/manifest`, `GET /sync/v1/drives/<name>` (Range), and here also
//! `PUT /sync/v1/drives/<name>?source=<head unit id>` with `X-Content-SHA256`.
//!
//! - Runs only while the app runs, and only once a phone is paired or "Pair a phone" is opened, so nobody who
//!   doesn't use sync gets a Windows firewall prompt.
//! - Binds the sync port on all interfaces; the dashboard itself stays on 127.0.0.1.
//! - Port 8790 if free. Windows (Hyper-V/WSL) can reserve ranges covering it, so it falls back to a free port and
//!   remembers it; the port goes into the pairing QR and the mDNS record.
//! - Keys and counters live in `<data>/sync/state.json`; received drives go to the drives folder given to
//!   [`SyncListener::new`], with `<data>/sync/received.json` recording where each came from.

use std::collections::HashMap;
use std::fs::{self, File};
use std::io::{self, Read, Write};
use std::net::{IpAddr, TcpListener, TcpStream};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex, MutexGuard};
use std::thread::{self, JoinHandle};
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use serde_json::{json, Map, Value};
use sha2::{Digest, Sha256};

mod http;
mod mdns;
mod net;
pub mod proto;
pub mod qr;

pub use net::addresses;
use proto::ReplayWindow;

/// Sync protocol version (pairing links, hello, mDNS TXT `v`).
pub const PROTOCOL: u32 = 1;
/// Preferred sync port.
pub const PORT: u16 = 8790;
/// How long a pairing QR (and its pending key) stays valid.
pub const PAIR_SECONDS: u64 = 120;
/// Largest accepted upload.
pub const MAX_UPLOAD: usize = 64 * 1024 * 1024;
/// Connections handled at once; more are closed straight away.
const MAX_CONNECTIONS: usize = 64;
const DRIVES_PREFIX: &str = "/sync/v1/drives/";

fn fallback_ports() -> impl Iterator<Item = u16> {
    (8791..8800).chain(18790..18800)
}

fn now() -> f64 {
    SystemTime::now().duration_since(UNIX_EPOCH).map(|d| d.as_secs_f64()).unwrap_or(0.0)
}

/// Locks a mutex even if a thread panicked while holding it (the data is still consistent enough to serve).
fn lock<T>(m: &Mutex<T>) -> MutexGuard<'_, T> {
    m.lock().unwrap_or_else(|e| e.into_inner())
}

/// `[A-Za-z0-9_.-]{1,80}\.csv`
fn valid_name(name: &str) -> bool {
    let Some(stem) = name.strip_suffix(".csv") else { return false };
    (1..=80).contains(&stem.len())
        && stem.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'_' || b == b'.' || b == b'-')
}

fn is_lower_hex(s: &str, min: usize, max: usize) -> bool {
    (min..=max).contains(&s.len()) && s.bytes().all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
}

/// A device id: 32 lowercase hex digits.
fn is_id(s: &str) -> bool {
    is_lower_hex(s, 32, 32)
}

/// Roughly Python's `str.isprintable()`: no control, format, separator (other than space), private-use or
/// noncharacter code points.
fn printable(c: char) -> bool {
    if c == ' ' {
        return true;
    }
    if c.is_control() || c.is_whitespace() {
        return false;
    }
    let u = c as u32;
    !matches!(u,
        0xAD | 0x600..=0x605 | 0x61C | 0x6DD | 0x70F | 0x890..=0x891 | 0x8E2 | 0x180E | 0x200B..=0x200F
        | 0x202A..=0x202E | 0x2060..=0x206F | 0xFEFF | 0xFFF9..=0xFFFB | 0x110BD | 0x110CD | 0x13430..=0x1343F
        | 0x1BCA0..=0x1BCA3 | 0x1D173..=0x1D17A | 0xE0001 | 0xE0020..=0xE007F | 0xE000..=0xF8FF
        | 0xF0000..=0x10FFFF | 0xFDD0..=0xFDEF)
        && (u & 0xFFFE) != 0xFFFE
}

/// Writes JSON durably: temp file, fsync, rename over the old file (counters must survive a crash).
fn save_json(path: &Path, v: &Value) -> io::Result<()> {
    let tmp = path.with_extension("tmp");
    let data = serde_json::to_vec_pretty(v).map_err(io::Error::other)?;
    let r = (|| {
        let mut f = File::create(&tmp)?;
        f.write_all(&data)?;
        f.sync_all()?;
        drop(f);
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            let _ = fs::set_permissions(&tmp, fs::Permissions::from_mode(0o600));
        }
        fs::rename(&tmp, path)
    })();
    if r.is_err() {
        let _ = fs::remove_file(&tmp);
    }
    r
}

// ---------------------------------------------------------------------------------------------- state

#[derive(Clone, Debug)]
struct Phone {
    key: String,
    name: String,
    counter: u64,
    paired_at: f64,
    received: u64,
    last_seen: Option<f64>,
    last_ip: Option<String>,
    extra: Map<String, Value>,
}

fn as_u64(v: Option<&Value>) -> u64 {
    match v {
        Some(Value::Number(n)) => n.as_u64().or_else(|| n.as_f64().filter(|f| *f >= 0.0).map(|f| f as u64)).unwrap_or(0),
        _ => 0,
    }
}

impl Phone {
    fn from_value(v: &Value) -> Phone {
        let o = v.as_object().cloned().unwrap_or_default();
        let s = |k: &str| o.get(k).and_then(Value::as_str).map(str::to_string);
        let f = |k: &str| o.get(k).and_then(Value::as_f64);
        let known = ["key", "name", "counter", "paired_at", "received", "last_seen", "last_ip"];
        Phone {
            key: s("key").unwrap_or_default(),
            name: s("name").unwrap_or_default(),
            counter: as_u64(o.get("counter")),
            paired_at: f("paired_at").unwrap_or(0.0),
            received: as_u64(o.get("received")),
            last_seen: f("last_seen"),
            last_ip: s("last_ip"),
            extra: o.into_iter().filter(|(k, _)| !known.contains(&k.as_str())).collect(),
        }
    }

    fn to_value(&self) -> Value {
        let mut o = Map::new();
        o.insert("key".into(), json!(self.key));
        o.insert("name".into(), json!(self.name));
        o.insert("counter".into(), json!(self.counter));
        o.insert("paired_at".into(), json!(self.paired_at));
        o.insert("received".into(), json!(self.received));
        if let Some(t) = self.last_seen {
            o.insert("last_seen".into(), json!(t));
        }
        if let Some(ip) = &self.last_ip {
            o.insert("last_ip".into(), json!(ip));
        }
        o.extend(self.extra.clone());
        Value::Object(o)
    }
}

#[derive(Clone, Debug)]
struct Pending {
    key: String,
    expires: f64,
}

#[derive(Debug)]
struct State {
    id: String,
    name: String,
    port: u16,
    phones: Vec<(String, Phone)>,
    pending: Option<Pending>,
    extra: Map<String, Value>,
}

impl State {
    /// Reads the saved state, filling in defaults for anything missing (a new device id when there is none).
    fn from_value(v: Value) -> State {
        let mut o = match v {
            Value::Object(o) => o,
            _ => Map::new(),
        };
        let id = match o.remove("id") {
            Some(Value::String(s)) => s,
            _ => proto::random_hex(16),
        };
        let name = match o.remove("name") {
            Some(Value::String(s)) => s,
            _ => format!("Laptop ({})", net::hostname().chars().take(24).collect::<String>()),
        };
        let port = match o.remove("port") {
            Some(Value::Number(n)) => n.as_u64().and_then(|p| u16::try_from(p).ok()).unwrap_or(PORT),
            _ => PORT,
        };
        let phones = match o.remove("phones") {
            Some(Value::Object(m)) => m.iter().map(|(k, v)| (k.clone(), Phone::from_value(v))).collect(),
            _ => Vec::new(),
        };
        let pending = match o.remove("pending") {
            Some(Value::Object(p)) => match (p.get("key").and_then(Value::as_str), p.get("expires").and_then(Value::as_f64)) {
                (Some(k), Some(e)) => Some(Pending { key: k.to_string(), expires: e }),
                _ => None,
            },
            _ => None,
        };
        State { id, name, port, phones, pending, extra: o }
    }

    fn to_value(&self) -> Value {
        let mut o = Map::new();
        o.insert("id".into(), json!(self.id));
        o.insert("name".into(), json!(self.name));
        o.insert("port".into(), json!(self.port));
        let phones: Map<String, Value> = self.phones.iter().map(|(k, p)| (k.clone(), p.to_value())).collect();
        o.insert("phones".into(), Value::Object(phones));
        o.insert(
            "pending".into(),
            self.pending.as_ref().map_or(Value::Null, |p| json!({"key": p.key, "expires": p.expires})),
        );
        o.extend(self.extra.clone());
        Value::Object(o)
    }

    fn phone(&self, id: &str) -> Option<&Phone> {
        self.phones.iter().find(|(k, _)| k == id).map(|(_, p)| p)
    }

    fn phone_mut(&mut self, id: &str) -> Option<&mut Phone> {
        self.phones.iter_mut().find(|(k, _)| k == id).map(|(_, p)| p)
    }

    fn pending_active(&self) -> bool {
        self.pending.as_ref().is_some_and(|p| now() < p.expires)
    }
}

struct Inner {
    state: State,
    windows: HashMap<String, ReplayWindow>,
}

/// A drive file in the drives folder.
struct Drive {
    name: String,
    path: PathBuf,
    len: u64,
    mtime_ns: u128,
}

/// Who a request came from, once it is authenticated.
struct Caller {
    id: String,
    name: String,
}

enum Auth {
    Ok(Caller),
    Denied,
    /// The request was valid but the new counter couldn't be stored, so it must not be answered as a success.
    SaveFailed(String),
}

/// Shared by the listener and its connection threads.
struct Core {
    dir: PathBuf,
    state_path: PathBuf,
    drives: PathBuf,
    inner: Mutex<Inner>,
    sha_cache: Mutex<HashMap<String, String>>,
    connections: AtomicUsize,
}

impl Core {
    fn save(&self, st: &State) -> io::Result<()> {
        save_json(&self.state_path, &st.to_value())
    }

    // ------------------------------------------------------------------ auth
    /// Header checks that need no body: well-formed sync headers from a paired phone, or while a pairing QR is
    /// up. Lets an upload from anyone else be refused before its body is read.
    fn may_authenticate(&self, req: &http::Request) -> bool {
        let Some((dev, ..)) = parse_auth_headers(req) else { return false };
        let g = lock(&self.inner);
        g.state.phone(&dev).is_some() || g.state.pending_active()
    }

    fn authenticate(&self, req: &http::Request, body: &[u8], ip: IpAddr) -> Auth {
        let Some((dev, counter, nonce, sig)) = parse_auth_headers(req) else { return Auth::Denied };
        let ok = |key: &str| match proto::b64url_decode(key) {
            Some(k) => {
                proto::ct_eq(proto::sign(&k, &req.method, &req.target, counter, &nonce, body).as_bytes(), sig.as_bytes())
            }
            None => false,
        };
        let mut g = lock(&self.inner);
        let Inner { state, windows } = &mut *g;
        let known = state.phone(&dev).map(|p| ok(&p.key)).unwrap_or(false);
        if !known {
            // trust on first use: the pending key from the pairing QR (also re-binds a phone that scanned a new
            // code). A pending key is only usable while the QR is up.
            let Some(pend) = state.pending.clone() else { return Auth::Denied };
            if now() > pend.expires || !ok(&pend.key) {
                return Auth::Denied;
            }
            let raw = proto::unquote(req.h("X-Sync-Name"));
            let cleaned: String = raw.chars().filter(|&c| printable(c)).collect();
            let mut name: String = cleaned.trim().chars().take(40).collect();
            if name.is_empty() {
                name = state
                    .phone(&dev)
                    .map(|p| p.name.clone())
                    .filter(|n| !n.is_empty())
                    .unwrap_or_else(|| format!("Phone {}", &dev[..6]));
            }
            let ph = Phone {
                key: pend.key,
                name,
                counter: 0,
                paired_at: now(),
                received: 0,
                last_seen: None,
                last_ip: None,
                extra: Map::new(),
            };
            match state.phone_mut(&dev) {
                Some(p) => *p = ph,
                None => state.phones.push((dev.clone(), ph)),
            }
            state.pending = None;
            windows.insert(dev.clone(), ReplayWindow::new(0));
        }
        let ph = state.phone_mut(&dev).expect("phone present after binding");
        let w = windows.entry(dev.clone()).or_insert_with(|| ReplayWindow::new(ph.counter));
        if !w.fresh(counter) {
            return Auth::Denied;
        }
        w.accept(counter);
        ph.counter = w.highest();
        ph.last_seen = Some(now());
        ph.last_ip = Some(ip.to_string());
        let caller = Caller { id: dev, name: ph.name.clone() };
        // before answering: an answered request can never be replayed
        match self.save(state) {
            Ok(()) => Auth::Ok(caller),
            Err(e) => Auth::SaveFailed(e.to_string()),
        }
    }

    // ------------------------------------------------------------------ drives
    fn files(&self) -> Vec<Drive> {
        let mut out = Vec::new();
        let Ok(rd) = fs::read_dir(&self.drives) else { return out };
        for e in rd.flatten() {
            let Ok(name) = e.file_name().into_string() else { continue };
            if !valid_name(&name) {
                continue;
            }
            let path = e.path();
            let Ok(md) = fs::metadata(&path) else { continue };
            if !md.is_file() {
                continue;
            }
            let mtime_ns = md
                .modified()
                .ok()
                .and_then(|t| t.duration_since(UNIX_EPOCH).ok())
                .map(|d| d.as_nanos())
                .unwrap_or(0);
            out.push(Drive { name, path, len: md.len(), mtime_ns });
        }
        // the same order as a path sort on this OS (case-insensitive on Windows)
        if cfg!(windows) {
            out.sort_by(|a, b| a.name.to_lowercase().cmp(&b.name.to_lowercase()).then(a.name.cmp(&b.name)));
        } else {
            out.sort_by(|a, b| a.name.cmp(&b.name));
        }
        out
    }

    fn sha(&self, d: &Drive) -> Option<String> {
        let key = format!("{}|{}|{}", d.name, d.len, d.mtime_ns);
        if let Some(h) = lock(&self.sha_cache).get(&key) {
            return Some(h.clone());
        }
        let mut f = File::open(&d.path).ok()?;
        let mut h = Sha256::new();
        let mut buf = vec![0u8; 64 * 1024];
        loop {
            match f.read(&mut buf) {
                Ok(0) => break,
                Ok(n) => h.update(&buf[..n]),
                Err(e) if e.kind() == io::ErrorKind::Interrupted => {}
                Err(_) => return None,
            }
        }
        let hex = proto::hex(&h.finalize());
        lock(&self.sha_cache).insert(key, hex.clone());
        Some(hex)
    }

    fn manifest(&self) -> Value {
        let id = lock(&self.inner).state.id.clone();
        let drives: Vec<Value> = self
            .files()
            .iter()
            .filter_map(|d| {
                let sha = self.sha(d)?;
                Some(json!({"id": format!("{id}/{}", d.name), "name": d.name, "size": d.len, "sha256": sha}))
            })
            .collect();
        json!({"device": id, "drives": drives, "layouts": [], "tombstones": []})
    }

    fn receive(&self, name: &str, body: &[u8], claimed_sha: &str, phone: &Caller, source: &str) -> (u16, Value) {
        if !valid_name(name) {
            return (400, json!({"error": "bad drive name"}));
        }
        let sha = proto::sha256_hex(body);
        if claimed_sha.to_lowercase() != sha {
            return (400, json!({"error": "X-Content-SHA256 doesn't match the body"}));
        }
        if !body.starts_with(b"time,channel,value") {
            return (400, json!({"error": "not a drive recording"}));
        }
        if let Err(e) = fs::create_dir_all(&self.drives) {
            return (500, json!({"error": format!("can't create the drives folder: {e}")}));
        }
        let mut g = lock(&self.inner);
        for d in self.files() {
            if d.len == body.len() as u64 && self.sha(&d).as_deref() == Some(sha.as_str()) {
                return (200, json!({"saved": d.name, "sha256": sha, "already": true}));
            }
        }
        let stem = &name[..name.len() - 4];
        let mut dest_name = name.to_string();
        if self.drives.join(&dest_name).exists() {
            // same name, different content (another head unit): keep both
            dest_name = format!("{stem}-{}.csv", &sha[..8]);
        }
        let dest = self.drives.join(&dest_name);
        let tmp = self.drives.join(format!("{}.part", &dest_name[..dest_name.len() - 4]));
        let written = (|| {
            let mut f = File::create(&tmp)?;
            f.write_all(body)?;
            f.sync_all()?;
            drop(f);
            fs::rename(&tmp, &dest)
        })();
        if let Err(e) = written {
            let _ = fs::remove_file(&tmp);
            return (500, json!({"error": format!("can't save the drive: {e}")}));
        }
        if let Some(p) = g.state.phone_mut(&phone.id) {
            p.received += 1;
        }
        let index_path = self.dir.join("received.json");
        let mut index = fs::read(&index_path)
            .ok()
            .and_then(|b| serde_json::from_slice::<Value>(&b).ok())
            .and_then(|v| match v {
                Value::Object(m) => Some(m),
                _ => None,
            })
            .unwrap_or_default();
        index.insert(
            sha.clone(),
            json!({"name": dest_name, "source": if is_id(source) { source } else { "" }, "phone": phone.id, "at": now()}),
        );
        if let Err(e) = save_json(&index_path, &Value::Object(index)) {
            eprintln!("Sync listener: can't save {}: {e}", index_path.display());
        }
        if let Err(e) = self.save(&g.state) {
            eprintln!("Sync listener: can't save {}: {e}", self.state_path.display());
        }
        (200, json!({"saved": dest_name, "sha256": sha, "already": false}))
    }
}

/// `(device, counter, nonce, sig)` when the sync headers are well formed.
fn parse_auth_headers(req: &http::Request) -> Option<(String, u64, String, String)> {
    let dev = req.h("X-Sync-Device").to_lowercase();
    let c = req.h("X-Sync-Counter");
    let counter: u64 = c.strip_prefix('+').unwrap_or(c).parse().ok()?;
    let nonce = req.h("X-Sync-Nonce");
    let sig = req.h("X-Sync-Sig").to_lowercase();
    if counter == 0 || !is_id(&dev) || !is_lower_hex(nonce, 16, 64) || !is_lower_hex(&sig, 64, 64) {
        return None;
    }
    Some((dev, counter, nonce.to_string(), sig))
}

// ---------------------------------------------------------------------------------------------- HTTP

fn send_json(s: &mut TcpStream, code: u16, v: &Value) {
    let body = serde_json::to_vec(v).unwrap_or_default();
    http::respond(s, code, "application/json", http::Body::Bytes(body), &[]);
}

fn unauthorized(s: &mut TcpStream, auth: Auth) -> Option<Caller> {
    match auth {
        Auth::Ok(c) => Some(c),
        Auth::Denied => {
            send_json(s, 401, &json!({"error": "unauthorized"}));
            None
        }
        Auth::SaveFailed(e) => {
            eprintln!("Sync listener: can't save the sync state: {e}");
            send_json(s, 500, &json!({"error": "can't save the sync state"}));
            None
        }
    }
}

/// Splits a request-target like a URL parser: fragment dropped, query split off, `;params` cut from the last
/// path segment.
fn split_target(target: &str) -> (&str, &str) {
    let t = target.split('#').next().unwrap_or("");
    let (path, query) = t.split_once('?').unwrap_or((t, ""));
    let last = path.rfind('/').map_or(0, |i| i + 1);
    let path = match path[last..].find(';') {
        Some(i) => &path[..last + i],
        None => path,
    };
    (path, query)
}

/// First non-empty value of `key` in a query string (`+` as space, percent-decoded).
fn query_param(query: &str, key: &str) -> String {
    for part in query.split('&') {
        let Some((k, v)) = part.split_once('=') else { continue };
        if v.is_empty() {
            continue;
        }
        if proto::unquote(&k.replace('+', " ")) == key {
            return proto::unquote(&v.replace('+', " "));
        }
    }
    String::new()
}

fn handle(core: &Core, mut s: TcpStream, ip: IpAddr) {
    let _ = s.set_nodelay(true);
    let mut req = match http::read_head(&mut s) {
        Ok(r) => r,
        Err(http::HeadError::Close) => return,
        Err(http::HeadError::Bad(code, msg)) => return send_json(&mut s, code, &json!({"error": msg})),
    };
    match req.method.as_str() {
        "GET" => do_get(core, &mut s, &req, ip),
        "PUT" => do_put(core, &mut s, &mut req, ip),
        "POST" | "DELETE" => send_json(&mut s, 405, &json!({"error": "method not allowed"})),
        _ => send_json(&mut s, 501, &json!({"error": "unsupported method"})),
    }
}

fn do_get(core: &Core, s: &mut TcpStream, req: &http::Request, ip: IpAddr) {
    let Some(ph) = unauthorized(s, core.authenticate(req, b"", ip)) else { return };
    let path = req.target.split('?').next().unwrap_or("");
    if path == "/sync/v1/hello" {
        let (id, name) = {
            let g = lock(&core.inner);
            (g.state.id.clone(), g.state.name.clone())
        };
        let free = net::free_bytes(&core.dir);
        return send_json(
            s,
            200,
            &json!({"id": id, "name": name, "role": "laptop", "protocol": PROTOCOL, "free": free,
                    "you": {"id": ph.id, "name": ph.name}}),
        );
    }
    if path == "/sync/v1/manifest" {
        return send_json(s, 200, &core.manifest());
    }
    if let Some(rest) = path.strip_prefix(DRIVES_PREFIX) {
        let name = proto::unquote(rest);
        let found = if valid_name(&name) { core.files().into_iter().find(|d| d.name == name) } else { None };
        let opened = found.and_then(|d| {
            let f = File::open(&d.path).ok()?;
            let len = f.metadata().ok()?.len();
            let sha = core.sha(&d)?;
            Some((f, len, sha))
        });
        let Some((file, len, sha)) = opened else {
            return send_json(s, 404, &json!({"error": "no such drive"}));
        };
        let start: u64 = match req.h("Range").strip_prefix("bytes=").and_then(|r| r.strip_suffix('-')) {
            Some(n) if !n.is_empty() && n.bytes().all(|b| b.is_ascii_digit()) => n.parse().unwrap_or(u64::MAX),
            _ => 0,
        };
        if start > len {
            return send_json(s, 416, &json!({"error": "range past end"}));
        }
        let mut extra = vec![("X-Content-SHA256", sha), ("Accept-Ranges", "bytes".to_string())];
        if start > 0 {
            // a start equal to the length gives an empty 206, as before
            extra.push(("Content-Range", format!("bytes {start}-{}/{len}", len as i128 - 1)));
        }
        let body = http::Body::File { file, offset: start, len: len - start };
        return http::respond(s, if start > 0 { 206 } else { 200 }, "text/csv", body, &extra);
    }
    send_json(s, 404, &json!({"error": "not found"}))
}

fn do_put(core: &Core, s: &mut TcpStream, req: &mut http::Request, ip: IpAddr) {
    let bad = |s: &mut TcpStream| send_json(s, 400, &json!({"error": "bad or too large body"}));
    let n: usize = match req.header("Content-Length") {
        None | Some("") => 0,
        Some(v) => match v.strip_prefix('+').unwrap_or(v).parse::<u64>() {
            Ok(n) if n <= MAX_UPLOAD as u64 => n as usize,
            _ => return bad(s),
        },
    };
    if n > 0 && ["X-Sync-Device", "X-Sync-Counter", "X-Sync-Sig"].iter().any(|h| req.h(h).is_empty()) {
        // don't read big bodies from requests that can't be valid
        return bad(s);
    }
    if n > 0 && !core.may_authenticate(req) {
        return send_json(s, 401, &json!({"error": "unauthorized"}));
    }
    if n > 0 && req.minor >= 1 && req.h("Expect").eq_ignore_ascii_case("100-continue") {
        http::send_continue(s);
    }
    let body = if n > 0 { http::read_body(s, req, n) } else { Vec::new() };
    let Some(ph) = unauthorized(s, core.authenticate(req, &body, ip)) else { return };
    let (path, query) = split_target(&req.target);
    let Some(rest) = path.strip_prefix(DRIVES_PREFIX) else {
        return send_json(s, 404, &json!({"error": "not found"}));
    };
    let name = proto::unquote(rest);
    let source = query_param(query, "source");
    let (code, obj) = core.receive(&name, &body, req.h("X-Content-SHA256"), &ph, &source);
    send_json(s, code, &obj)
}

/// Decrements the connection count when a connection thread ends (or never starts).
struct ConnSlot(Arc<Core>);

impl Drop for ConnSlot {
    fn drop(&mut self) {
        self.0.connections.fetch_sub(1, Ordering::SeqCst);
    }
}

fn serve(core: Arc<Core>, listener: TcpListener, stop: Arc<AtomicBool>) {
    if let Err(e) = listener.set_nonblocking(true) {
        eprintln!("Sync listener: {e}");
    }
    while !stop.load(Ordering::SeqCst) {
        match listener.accept() {
            Ok((stream, addr)) => {
                if core.connections.fetch_add(1, Ordering::SeqCst) >= MAX_CONNECTIONS {
                    core.connections.fetch_sub(1, Ordering::SeqCst);
                    continue; // dropping the stream closes it
                }
                let slot = ConnSlot(core.clone());
                let _ = stream.set_nonblocking(false);
                let _ = thread::Builder::new().name("sync-conn".into()).spawn(move || {
                    let slot = slot;
                    handle(&slot.0, stream, addr.ip());
                });
            }
            Err(e) if e.kind() == io::ErrorKind::Interrupted => {}
            Err(_) => thread::sleep(Duration::from_millis(25)),
        }
    }
}

// ---------------------------------------------------------------------------------------------- listener

struct Server {
    stop: Arc<AtomicBool>,
    thread: JoinHandle<()>,
}

#[derive(Default)]
struct Runtime {
    server: Option<Server>,
    port: u16,
    error: String,
    mdns: Option<mdns::Advert>,
    mdns_error: String,
}

/// The laptop's phone-sync listener. Create it with [`SyncListener::new`] and share the `Arc`.
pub struct SyncListener {
    core: Arc<Core>,
    rt: Mutex<Runtime>,
}

impl SyncListener {
    /// Loads (or creates) `<data_root>/sync/state.json`. Received drives go to `drives_dir`.
    pub fn new(data_root: &Path, drives_dir: &Path) -> Arc<Self> {
        let dir = data_root.join("sync");
        if let Err(e) = fs::create_dir_all(&dir) {
            eprintln!("Sync listener: can't create {}: {e}", dir.display());
        }
        let state_path = dir.join("state.json");
        let saved = fs::read(&state_path).ok().and_then(|b| serde_json::from_slice::<Value>(&b).ok());
        let state = State::from_value(saved.unwrap_or(Value::Null));
        let core = Core {
            dir,
            state_path,
            drives: drives_dir.to_path_buf(),
            inner: Mutex::new(Inner { state, windows: HashMap::new() }),
            sha_cache: Mutex::new(HashMap::new()),
            connections: AtomicUsize::new(0),
        };
        if let Err(e) = core.save(&lock(&core.inner).state) {
            eprintln!("Sync listener: can't save {}: {e}", core.state_path.display());
        }
        Arc::new(SyncListener { core: Arc::new(core), rt: Mutex::new(Runtime::default()) })
    }

    /// Starts the listener when at least one phone is paired.
    pub fn start_if_paired(&self) {
        let paired = !lock(&self.core.inner).state.phones.is_empty();
        if paired {
            self.start();
        }
    }

    /// Starts listening (if not already); false when no port could be opened (see `error` in [`status`]).
    ///
    /// [`status`]: SyncListener::status
    pub fn start(&self) -> bool {
        self.start_port().is_some()
    }

    fn start_port(&self) -> Option<u16> {
        let mut rt = lock(&self.rt);
        if rt.server.is_some() {
            return Some(rt.port);
        }
        let saved = lock(&self.core.inner).state.port;
        let mut tried: Vec<u16> = Vec::new();
        let order = [if saved == 0 { PORT } else { saved }, PORT].into_iter().chain(fallback_ports()).chain([0]);
        for p in order {
            if tried.contains(&p) {
                continue;
            }
            tried.push(p);
            let listener = match net::bind_exclusive(p) {
                Ok(l) => l,
                Err(e) => {
                    rt.error = format!("port {p}: {}", net::reason(&e));
                    continue;
                }
            };
            let port = match listener.local_addr() {
                Ok(a) => a.port(),
                Err(e) => {
                    rt.error = format!("port {p}: {}", net::reason(&e));
                    continue;
                }
            };
            let stop = Arc::new(AtomicBool::new(false));
            let (core, flag) = (self.core.clone(), stop.clone());
            let thread = match thread::Builder::new().name("sync-listener".into()).spawn(move || serve(core, listener, flag)) {
                Ok(t) => t,
                Err(e) => {
                    rt.error = format!("port {p}: {e}");
                    return None;
                }
            };
            rt.server = Some(Server { stop, thread });
            rt.port = port;
            rt.error.clear();
            let (id, name) = {
                let mut g = lock(&self.core.inner);
                if g.state.port != port {
                    g.state.port = port;
                    if let Err(e) = self.core.save(&g.state) {
                        eprintln!("Sync listener: can't save {}: {e}", self.core.state_path.display());
                    }
                }
                (g.state.id.clone(), g.state.name.clone())
            };
            let addrs = addresses();
            println!("Sync listener: port {port} on {}", if addrs.is_empty() { "this PC".to_string() } else { addrs.join(", ") });
            Self::advertise(&mut rt, &name, &id, port);
            return Some(port);
        }
        None
    }

    /// (Re)starts the mDNS record; failures are logged and shown in status, never fatal.
    fn advertise(rt: &mut Runtime, name: &str, id: &str, port: u16) {
        if let Some(a) = rt.mdns.take() {
            a.stop();
        }
        match mdns::advertise(name, id, port) {
            Ok(a) => {
                rt.mdns = Some(a);
                rt.mdns_error.clear();
            }
            Err(e) => {
                eprintln!("Sync listener: mDNS advertising failed: {e}");
                rt.mdns_error = e;
            }
        }
    }

    /// Stops listening and withdraws the mDNS record. Requests already being answered finish on their own.
    pub fn stop(&self) {
        let mut rt = lock(&self.rt);
        if let Some(a) = rt.mdns.take() {
            a.stop();
        }
        if let Some(srv) = rt.server.take() {
            srv.stop.store(true, Ordering::SeqCst);
            let _ = srv.thread.join();
        }
    }

    /// Listener state for the dashboard.
    pub fn status(&self) -> Value {
        let rt = lock(&self.rt);
        let g = lock(&self.core.inner);
        let st = &g.state;
        let phones: Vec<Value> = st
            .phones
            .iter()
            .map(|(k, p)| {
                json!({"id": k, "name": p.name, "last_seen": p.last_seen.map_or(json!(0), |t| json!(t)),
                       "last_ip": p.last_ip.clone().unwrap_or_default(), "received": p.received})
            })
            .collect();
        json!({
            "running": rt.server.is_some(),
            "port": if rt.port != 0 { rt.port } else { st.port },
            "error": rt.error,
            "addresses": addresses(),
            "id": st.id,
            "name": st.name,
            "pending": st.pending_active(),
            "phones": phones,
            "mdns": {"advertising": rt.mdns.is_some(), "error": rt.mdns_error},
        })
    }

    /// Opens a pairing code for [`PAIR_SECONDS`]: `{"link", "svg", "seconds", "port", "addresses"}`, or
    /// `{"error"}` when no port could be opened.
    pub fn new_pairing(&self) -> Value {
        let Some(port) = self.start_port() else {
            let e = lock(&self.rt).error.clone();
            return json!({"error": format!("can't open a sync port ({e})")});
        };
        let mut g = lock(&self.core.inner);
        let key = proto::new_key();
        let link = proto::pair_link(&g.state.id, &g.state.name, &key, port);
        let Some(svg) = qr::try_svg(&link) else {
            return json!({"error": "the pairing link is too long for a QR code; choose a shorter laptop name"});
        };
        g.state.pending = Some(Pending { key, expires: now() + PAIR_SECONDS as f64 });
        if let Err(e) = self.core.save(&g.state) {
            return json!({"error": format!("can't save the sync state: {e}")});
        }
        json!({"link": link, "svg": svg, "seconds": PAIR_SECONDS, "port": port, "addresses": addresses()})
    }

    /// Withdraws the pairing code.
    pub fn cancel_pairing(&self) {
        let mut g = lock(&self.core.inner);
        g.state.pending = None;
        if let Err(e) = self.core.save(&g.state) {
            eprintln!("Sync listener: can't save {}: {e}", self.core.state_path.display());
        }
    }

    /// Forgets a phone and its key; true when it was paired.
    pub fn unpair(&self, id: &str) -> bool {
        let mut g = lock(&self.core.inner);
        let before = g.state.phones.len();
        g.state.phones.retain(|(k, _)| k != id);
        let gone = g.state.phones.len() != before;
        g.windows.remove(id);
        if let Err(e) = self.core.save(&g.state) {
            eprintln!("Sync listener: can't save {}: {e}", self.core.state_path.display());
        }
        gone
    }

    /// Renames this laptop (trimmed, at most 40 characters; blank keeps the old name).
    pub fn rename(&self, name: &str) {
        let (id, new_name) = {
            let mut g = lock(&self.core.inner);
            let n: String = name.trim().chars().take(40).collect();
            if !n.is_empty() {
                g.state.name = n;
            }
            if let Err(e) = self.core.save(&g.state) {
                eprintln!("Sync listener: can't save {}: {e}", self.core.state_path.display());
            }
            (g.state.id.clone(), g.state.name.clone())
        };
        let mut rt = lock(&self.rt);
        if rt.server.is_some() {
            let port = rt.port;
            Self::advertise(&mut rt, &new_name, &id, port);
        }
    }
}

impl Drop for SyncListener {
    fn drop(&mut self) {
        self.stop();
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn drive_names() {
        assert!(valid_name("drive-20261124-020946.csv"));
        assert!(valid_name("a.b_c-d.csv"));
        assert!(valid_name(&format!("{}.csv", "x".repeat(80))));
        assert!(!valid_name(&format!("{}.csv", "x".repeat(81))));
        assert!(!valid_name(".csv"));
        assert!(!valid_name("../escape.csv"));
        assert!(!valid_name("a.CSV"));
        assert!(!valid_name("a b.csv"));
        assert!(!valid_name("a.csv\n"));
    }

    #[test]
    fn targets_and_queries() {
        assert_eq!(split_target("/sync/v1/drives/a.csv?source=ab#x"), ("/sync/v1/drives/a.csv", "source=ab"));
        assert_eq!(split_target("/sync/v1/drives/a.csv;p?q"), ("/sync/v1/drives/a.csv", "q"));
        assert_eq!(query_param("x=1&source=&source=abc", "source"), "abc");
        assert_eq!(query_param("source=a+b%21", "source"), "a b!");
        assert_eq!(query_param("source", "source"), "");
    }

    #[test]
    fn printable_names() {
        let s: String = "Pixel\u{200b} 8\t\u{7}\u{e9}".chars().filter(|&c| printable(c)).collect();
        assert_eq!(s, "Pixel 8\u{e9}");
    }

    #[test]
    fn state_round_trips_unknown_fields() {
        let v = json!({"id": "ab", "name": "L", "port": 9000, "phones": {"p1": {"key": "k", "name": "n",
            "counter": 5, "paired_at": 1.5, "received": 2, "last_seen": 3.0, "last_ip": "1.2.3.4", "x": 1}},
            "pending": null, "future": [1]});
        let st = State::from_value(v);
        assert_eq!(st.port, 9000);
        assert_eq!(st.phone("p1").unwrap().counter, 5);
        let back = st.to_value();
        assert_eq!(back["future"], json!([1]));
        assert_eq!(back["phones"]["p1"]["x"], json!(1));
        assert_eq!(back["pending"], Value::Null);
    }

    #[test]
    fn default_state() {
        let st = State::from_value(Value::Null);
        assert!(is_id(&st.id));
        assert!(st.name.starts_with("Laptop ("));
        assert_eq!(st.port, PORT);
        assert!(st.phones.is_empty() && st.pending.is_none());
    }
}
