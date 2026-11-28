//! End-to-end tests: a listener on a temp data folder, driven over real sockets by a minimal phone client.

use std::io::{Read, Write};
use std::net::TcpStream;
use std::sync::Arc;
use std::time::Duration;

use obdl_sync::proto::{b64url_decode, random_hex, sha256_hex, sign};
use obdl_sync::SyncListener;
use serde_json::{json, Value};

struct Resp {
    status: u16,
    headers: Vec<(String, String)>,
    body: Vec<u8>,
}

impl Resp {
    fn header(&self, name: &str) -> Option<&str> {
        self.headers.iter().find(|(k, _)| k.eq_ignore_ascii_case(name)).map(|(_, v)| v.as_str())
    }

    fn json(&self) -> Value {
        serde_json::from_slice(&self.body).unwrap_or(Value::Null)
    }
}

/// Sends raw bytes and reads the response until the server closes.
fn raw(port: u16, req: &[u8]) -> Resp {
    let mut s = TcpStream::connect(("127.0.0.1", port)).unwrap();
    s.set_read_timeout(Some(Duration::from_secs(10))).unwrap();
    s.write_all(req).unwrap();
    let mut buf = Vec::new();
    let _ = s.read_to_end(&mut buf);
    parse(&buf)
}

fn parse(buf: &[u8]) -> Resp {
    let end = buf.windows(4).position(|w| w == b"\r\n\r\n").expect("response head");
    let head = String::from_utf8_lossy(&buf[..end]).to_string();
    let mut lines = head.split("\r\n");
    let status = lines.next().unwrap().split(' ').nth(1).unwrap().parse().unwrap();
    let headers: Vec<(String, String)> = lines
        .filter_map(|l| l.split_once(':'))
        .map(|(k, v)| (k.trim().to_string(), v.trim().to_string()))
        .collect();
    let body = buf[end + 4..].to_vec();
    let r = Resp { status, headers, body };
    // every response closes the connection, can't be cached, and has an exact length
    assert_eq!(r.header("Connection"), Some("close"));
    assert_eq!(r.header("Cache-Control"), Some("no-store"));
    assert_eq!(r.header("Content-Length").unwrap().parse::<usize>().unwrap(), r.body.len());
    r
}

#[derive(Clone)]
struct Phone {
    port: u16,
    id: String,
    key: Vec<u8>,
    counter: u64,
    name: String,
}

struct Signed {
    bytes: Vec<u8>,
}

impl Phone {
    fn from_link(link: &str) -> Phone {
        let q = link.split_once('?').unwrap().1;
        let get = |k: &str| q.split('&').find_map(|p| p.strip_prefix(&format!("{k}="))).unwrap().to_string();
        Phone {
            port: get("port").parse().unwrap(),
            id: random_hex(16),
            key: b64url_decode(&get("key")).unwrap(),
            counter: 0,
            name: "Test%20Phone".into(),
        }
    }

    fn build(&self, method: &str, target: &str, body: &[u8], counter: u64, key: &[u8], extra: &[(&str, &str)]) -> Signed {
        let nonce = random_hex(16);
        let sig = sign(key, method, target, counter, &nonce, body);
        let mut h = format!(
            "{method} {target} HTTP/1.1\r\nHost: 127.0.0.1\r\nX-Sync-Device: {}\r\nX-Sync-Counter: {counter}\r\n\
             X-Sync-Nonce: {nonce}\r\nX-Sync-Sig: {sig}\r\nX-Sync-Name: {}\r\nContent-Length: {}\r\n",
            self.id,
            self.name,
            body.len()
        );
        for (k, v) in extra {
            h.push_str(&format!("{k}: {v}\r\n"));
        }
        h.push_str("\r\n");
        let mut bytes = h.into_bytes();
        bytes.extend_from_slice(body);
        Signed { bytes }
    }

    fn next(&mut self) -> u64 {
        self.counter += 1;
        self.counter
    }

    fn send(&mut self, method: &str, target: &str, body: &[u8], extra: &[(&str, &str)]) -> Resp {
        let c = self.next();
        let s = self.build(method, target, body, c, &self.key.clone(), extra);
        raw(self.port, &s.bytes)
    }

    fn get(&mut self, target: &str) -> Resp {
        self.send("GET", target, b"", &[])
    }

    fn at(&self, counter: u64) -> Resp {
        raw(self.port, &self.build("GET", "/sync/v1/hello", b"", counter, &self.key, &[]).bytes)
    }

    fn upload(&mut self, name: &str, body: &[u8], source: &str) -> Resp {
        let sha = sha256_hex(body);
        self.send("PUT", &format!("/sync/v1/drives/{name}?source={source}"), body, &[("X-Content-SHA256", &sha)])
    }
}

fn setup() -> (tempfile::TempDir, Arc<SyncListener>, Phone) {
    let tmp = tempfile::tempdir().unwrap();
    let l = SyncListener::new(tmp.path(), &tmp.path().join("drives"));
    let p = l.new_pairing();
    assert!(p.get("error").is_none(), "{p}");
    assert_eq!(p["seconds"], json!(120));
    assert!(p["svg"].as_str().unwrap().starts_with("<svg"));
    let phone = Phone::from_link(p["link"].as_str().unwrap());
    assert_eq!(p["port"], json!(phone.port));
    (tmp, l, phone)
}

fn drive(rows: usize, seed: u32) -> Vec<u8> {
    let mut s = String::from("time,channel,value\n");
    for i in 0..rows {
        s.push_str(&format!("2026-11-24T02:09:{:02}.{:03},rpm,{}\n", i % 60, i % 1000, 800 + (i as u32 * 7 + seed) % 3000));
    }
    s.into_bytes()
}

#[test]
fn pairing_binds_the_first_phone_only() {
    let (tmp, l, mut phone) = setup();
    assert_eq!(l.status()["pending"], json!(true));
    assert_eq!(l.status()["running"], json!(true));

    // a stranger with its own key can't claim the code
    let mut stranger = phone.clone();
    stranger.id = random_hex(16);
    stranger.key = vec![7; 32];
    assert_eq!(stranger.get("/sync/v1/hello").status, 401);
    assert_eq!(l.status()["pending"], json!(true));

    let r = phone.get("/sync/v1/hello");
    assert_eq!(r.status, 200);
    let h = r.json();
    assert_eq!(h["role"], json!("laptop"));
    assert_eq!(h["protocol"], json!(1));
    assert_eq!(h["you"], json!({"id": phone.id, "name": "Test Phone"}));
    assert!(h["free"].as_u64().unwrap() > 0);
    let st = l.status();
    assert_eq!(st["pending"], json!(false));
    assert_eq!(st["phones"][0]["id"], json!(phone.id));
    assert_eq!(st["phones"][0]["name"], json!("Test Phone"));
    assert_eq!(st["phones"][0]["last_ip"], json!("127.0.0.1"));
    assert_eq!(h["id"], st["id"]);

    // the pending key is gone: a second phone with the same code is refused
    let mut second = phone.clone();
    second.id = random_hex(16);
    assert_eq!(second.get("/sync/v1/hello").status, 401);

    // state on disk: key, counter
    let saved: Value = serde_json::from_slice(&std::fs::read(tmp.path().join("sync/state.json")).unwrap()).unwrap();
    assert_eq!(saved["phones"][&phone.id]["counter"], json!(1));
    assert_eq!(saved["pending"], Value::Null);

    // unpair forgets the key
    assert!(l.unpair(&phone.id));
    assert!(!l.unpair(&phone.id));
    assert_eq!(phone.get("/sync/v1/hello").status, 401);
}

#[test]
fn an_expired_code_is_refused() {
    let (tmp, l, mut phone) = setup();
    l.stop();
    drop(l);
    let path = tmp.path().join("sync/state.json");
    let mut st: Value = serde_json::from_slice(&std::fs::read(&path).unwrap()).unwrap();
    st["pending"]["expires"] = json!(1000.0);
    std::fs::write(&path, serde_json::to_vec(&st).unwrap()).unwrap();
    let l = SyncListener::new(tmp.path(), &tmp.path().join("drives"));
    assert!(l.start());
    phone.port = l.status()["port"].as_u64().unwrap() as u16;
    assert_eq!(l.status()["pending"], json!(false));
    assert_eq!(phone.get("/sync/v1/hello").status, 401);
    assert!(l.status()["phones"].as_array().unwrap().is_empty());
}

#[test]
fn replays_and_the_window() {
    let (_tmp, _l, mut phone) = setup();
    assert_eq!(phone.get("/sync/v1/hello").status, 200);
    // the exact same bytes again
    let c = phone.next();
    let req = phone.build("GET", "/sync/v1/hello", b"", c, &phone.key, &[]);
    assert_eq!(raw(phone.port, &req.bytes).status, 200);
    let again = raw(phone.port, &req.bytes);
    assert_eq!(again.status, 401);
    assert_eq!(again.json(), json!({"error": "unauthorized"}));
    // out of order inside the window, once each
    let base = phone.counter;
    assert_eq!(phone.at(base + 3).status, 200);
    assert_eq!(phone.at(base + 1).status, 200);
    assert_eq!(phone.at(base + 2).status, 200);
    assert_eq!(phone.at(base + 1).status, 401);
    // jump ahead; a never-used counter that fell out of the window is refused
    let hi = base + 103;
    assert_eq!(phone.at(hi).status, 200);
    assert_eq!(phone.at(hi - 70).status, 401);
    assert_eq!(phone.at(hi - 63).status, 200);
    phone.counter = hi;
    // tampering: signature for another target
    let c = phone.next();
    let mut req = phone.build("GET", "/sync/v1/hello", b"", c, &phone.key, &[]);
    let text = String::from_utf8(req.bytes.clone()).unwrap().replacen("/sync/v1/hello", "/sync/v1/manifest", 1);
    req.bytes = text.into_bytes();
    assert_eq!(raw(phone.port, &req.bytes).status, 401);
    // forged signature, counter 0, malformed headers
    let c = phone.next();
    let req = phone.build("GET", "/sync/v1/hello", b"", c, &phone.key, &[]);
    let text = String::from_utf8(req.bytes).unwrap();
    let sig_at = text.find("X-Sync-Sig: ").unwrap() + 12;
    let forged = format!("{}{}{}", &text[..sig_at], "0".repeat(64), &text[sig_at + 64..]);
    assert_eq!(raw(phone.port, forged.as_bytes()).status, 401);
    assert_eq!(phone.at(0).status, 401);
    let mut bad = phone.clone();
    bad.id = "nothex".into();
    assert_eq!(bad.get("/sync/v1/hello").json(), json!({"error": "unauthorized"}));
    // a signature with upper-case hex is accepted, as the header is case-insensitive hex
    let c = phone.next();
    let req = phone.build("GET", "/sync/v1/hello", b"", c, &phone.key, &[]);
    let text = String::from_utf8(req.bytes).unwrap();
    let sig_at = text.find("X-Sync-Sig: ").unwrap() + 12;
    let upper = format!("{}{}{}", &text[..sig_at], text[sig_at..sig_at + 64].to_uppercase(), &text[sig_at + 64..]);
    assert_eq!(raw(phone.port, upper.as_bytes()).status, 200);
}

#[test]
fn a_captured_request_is_refused_after_a_restart() {
    let (tmp, l, mut phone) = setup();
    for _ in 0..5 {
        assert_eq!(phone.get("/sync/v1/hello").status, 200);
    }
    // captured but never delivered before the restart: counters at or below the saved one count as used
    let captured = phone.build("GET", "/sync/v1/hello", b"", 3, &phone.key, &[]);
    l.stop();
    drop(l);
    let l = SyncListener::new(tmp.path(), &tmp.path().join("drives"));
    l.start_if_paired();
    assert_eq!(l.status()["running"], json!(true));
    let port = l.status()["port"].as_u64().unwrap() as u16;
    assert_eq!(port, phone.port, "the port that worked is reused");
    assert_eq!(raw(port, &captured.bytes).status, 401);
    assert_eq!(phone.at(5).status, 401);
    assert_eq!(phone.get("/sync/v1/hello").status, 200);
}

#[test]
fn uploads_duplicates_and_downloads() {
    let (tmp, l, mut phone) = setup();
    let drives = tmp.path().join("drives");
    let src = random_hex(16);
    let a = drive(500, 1);
    let r = phone.upload("drive-20261124-020946.csv", &a, &src);
    assert_eq!(r.status, 200, "{:?}", r.json());
    assert_eq!(r.json(), json!({"saved": "drive-20261124-020946.csv", "sha256": sha256_hex(&a), "already": false}));
    assert_eq!(std::fs::read(drives.join("drive-20261124-020946.csv")).unwrap(), a);

    // the same content under another name is recognised
    let r = phone.upload("other.csv", &a, &src);
    assert_eq!(r.json()["already"], json!(true));
    assert_eq!(r.json()["saved"], json!("drive-20261124-020946.csv"));

    // same name, different content: kept separately
    let b = drive(300, 2);
    let r = phone.upload("drive-20261124-020946.csv", &b, &src);
    let sha_b = sha256_hex(&b);
    assert_eq!(r.json()["saved"], json!(format!("drive-20261124-020946-{}.csv", &sha_b[..8])));

    // refusals
    let r = phone.send("PUT", "/sync/v1/drives/x.csv", &a, &[("X-Content-SHA256", &"0".repeat(64))]);
    assert_eq!((r.status, r.json()["error"].clone()), (400, json!("X-Content-SHA256 doesn't match the body")));
    let r = phone.upload("x.csv", b"hello,world\n1,2\n", &src);
    assert_eq!((r.status, r.json()["error"].clone()), (400, json!("not a drive recording")));
    let r = phone.upload("..%2Fescape.csv", &a, &src);
    assert_eq!(r.status, 400);
    let r = phone.upload("sub/escape.csv", &a, &src);
    assert_eq!(r.status, 400);
    let r = phone.send("PUT", "/sync/v1/layouts/x.json", b"{}", &[]);
    assert_eq!(r.status, 404);
    let mut wrong = phone.clone();
    wrong.key = vec![1; 32];
    assert_eq!(wrong.upload("y.csv", &a, &src).status, 401);
    phone.counter = wrong.counter;

    // received.json and the phone's count
    let index: Value = serde_json::from_slice(&std::fs::read(tmp.path().join("sync/received.json")).unwrap()).unwrap();
    assert_eq!(index[sha256_hex(&a)]["source"], json!(src));
    assert_eq!(index[sha256_hex(&a)]["phone"], json!(phone.id));
    assert_eq!(index[&sha_b]["name"], json!(format!("drive-20261124-020946-{}.csv", &sha_b[..8])));
    assert_eq!(l.status()["phones"][0]["received"], json!(2));
    // no temp files left behind
    assert!(std::fs::read_dir(&drives).unwrap().all(|e| e.unwrap().file_name().to_string_lossy().ends_with(".csv")));

    // manifest
    let m = phone.get("/sync/v1/manifest").json();
    let id = l.status()["id"].as_str().unwrap().to_string();
    assert_eq!(m["device"], json!(id));
    assert_eq!(m["layouts"], json!([]));
    assert_eq!(m["drives"][0]["id"], json!(format!("{id}/drive-20261124-020946-{}.csv", &sha_b[..8])));
    let shas: Vec<&str> = m["drives"].as_array().unwrap().iter().map(|d| d["sha256"].as_str().unwrap()).collect();
    assert!(shas.contains(&sha256_hex(&a).as_str()) && shas.contains(&sha_b.as_str()));

    // download, full and resumed
    let r = phone.get("/sync/v1/drives/drive-20261124-020946.csv");
    assert_eq!(r.status, 200);
    assert_eq!(r.body, a);
    assert_eq!(r.header("X-Content-SHA256"), Some(sha256_hex(&a).as_str()));
    assert_eq!(r.header("Accept-Ranges"), Some("bytes"));
    assert_eq!(r.header("Content-Type"), Some("text/csv"));
    assert!(r.header("Content-Range").is_none());
    let half = a.len() / 2;
    let range = format!("bytes={half}-");
    let r = phone.send("GET", "/sync/v1/drives/drive-20261124-020946.csv", b"", &[("Range", &range)]);
    assert_eq!(r.status, 206);
    assert_eq!(r.body, &a[half..]);
    assert_eq!(r.header("Content-Range"), Some(format!("bytes {half}-{}/{}", a.len() - 1, a.len()).as_str()));
    let range = format!("bytes={}-", a.len());
    let r = phone.send("GET", "/sync/v1/drives/drive-20261124-020946.csv", b"", &[("Range", &range)]);
    assert_eq!((r.status, r.body.len()), (206, 0));
    let range = format!("bytes={}-", a.len() + 1);
    let r = phone.send("GET", "/sync/v1/drives/drive-20261124-020946.csv", b"", &[("Range", &range)]);
    assert_eq!(r.status, 416);
    // percent-encoded names, traversal, unknown paths
    assert_eq!(phone.get("/sync/v1/drives/drive%2D20261124%2D020946.csv").body, a);
    assert_eq!(phone.get("/sync/v1/drives/..%2Fstate.json").status, 404);
    assert_eq!(phone.get("/sync/v1/drives/nope.csv").json(), json!({"error": "no such drive"}));
    assert_eq!(phone.get("/sync/v1/other").json(), json!({"error": "not found"}));
}

#[test]
fn hostile_and_odd_requests() {
    let (_tmp, _l, mut phone) = setup();
    let port = phone.port;
    assert_eq!(phone.get("/sync/v1/hello").status, 200);
    assert_eq!(phone.send("POST", "/sync/v1/hello", b"{}", &[]).status, 405);
    assert_eq!(phone.send("DELETE", "/sync/v1/hello", b"", &[]).status, 405);
    assert_eq!(raw(port, b"BREW /pot HTTP/1.1\r\n\r\n").status, 501);
    assert_eq!(raw(port, b"GET /sync/v1/hello HTTP/1.1\r\n\r\n").status, 401);
    assert_eq!(raw(port, b"nonsense\r\n\r\n").status, 400);
    assert_eq!(raw(port, b"GET / HTTP/9.9\r\n\r\n").status, 505);
    assert_eq!(raw(port, b"GET / HTTP/1.1\r\nno colon here\r\n\r\n").status, 400);
    let mut huge = b"GET / HTTP/1.1\r\n".to_vec();
    huge.extend(std::iter::repeat_n(b'a', 20_000));
    assert_eq!(raw(port, &huge).status, 431);
    // binary garbage: closed or refused, never a hang
    let r = {
        let mut s = TcpStream::connect(("127.0.0.1", port)).unwrap();
        s.set_read_timeout(Some(Duration::from_secs(10))).unwrap();
        s.write_all(&[0u8, 255, 13, 10, 13, 10]).unwrap();
        let mut buf = Vec::new();
        let _ = s.read_to_end(&mut buf);
        buf
    };
    assert!(r.is_empty() || r.starts_with(b"HTTP/1.1 400"));
    // body limits: missing sync headers, too large, bad length
    let r = raw(port, b"PUT /sync/v1/drives/a.csv HTTP/1.1\r\nContent-Length: 10\r\n\r\n0123456789");
    assert_eq!((r.status, r.json()), (400, json!({"error": "bad or too large body"})));
    let big = format!("PUT /sync/v1/drives/a.csv HTTP/1.1\r\nContent-Length: {}\r\n\r\n", 64 * 1024 * 1024 + 1);
    assert_eq!(raw(port, big.as_bytes()).status, 400);
    assert_eq!(raw(port, b"PUT /sync/v1/drives/a.csv HTTP/1.1\r\nContent-Length: ten\r\n\r\n").status, 400);
    // an unknown device announcing a big body is refused without the body being read
    let mut stranger = phone.clone();
    stranger.id = random_hex(16);
    let mut req = stranger.build("PUT", "/sync/v1/drives/a.csv", b"", 1, &[3; 32], &[]).bytes;
    let text = String::from_utf8(req.clone()).unwrap().replace("Content-Length: 0", "Content-Length: 50000000");
    req = text.into_bytes();
    assert_eq!(raw(port, &req).status, 401);
    // a client that connects and says nothing doesn't block others
    let _idle = TcpStream::connect(("127.0.0.1", port)).unwrap();
    assert_eq!(phone.get("/sync/v1/hello").status, 200);
    // Expect: 100-continue gets the interim response before the final one
    let body = drive(10, 3);
    let c = phone.next();
    let sha = sha256_hex(&body);
    let req = phone.build("PUT", "/sync/v1/drives/cont.csv", &body, c, &phone.key, &[("X-Content-SHA256", &sha), ("Expect", "100-continue")]);
    let split = req.bytes.len() - body.len();
    let mut s = TcpStream::connect(("127.0.0.1", port)).unwrap();
    s.set_read_timeout(Some(Duration::from_secs(10))).unwrap();
    s.write_all(&req.bytes[..split]).unwrap();
    let mut interim = [0u8; 25];
    s.read_exact(&mut interim).unwrap();
    assert_eq!(&interim, b"HTTP/1.1 100 Continue\r\n\r\n");
    s.write_all(&body).unwrap();
    let mut rest = Vec::new();
    let _ = s.read_to_end(&mut rest);
    assert_eq!(parse(&rest).status, 200);
}

#[test]
fn a_taken_port_falls_back_and_is_remembered() {
    let tmp = tempfile::tempdir().unwrap();
    // something else holds the saved port
    let squatter = std::net::TcpListener::bind("0.0.0.0:0").unwrap();
    let taken = squatter.local_addr().unwrap().port();
    std::fs::create_dir_all(tmp.path().join("sync")).unwrap();
    std::fs::write(tmp.path().join("sync/state.json"), json!({"port": taken}).to_string()).unwrap();
    let l = SyncListener::new(tmp.path(), &tmp.path().join("drives"));
    assert!(l.start());
    let st = l.status();
    let port = st["port"].as_u64().unwrap() as u16;
    assert_ne!(port, taken);
    assert_eq!(st["error"], json!(""));
    let saved: Value = serde_json::from_slice(&std::fs::read(tmp.path().join("sync/state.json")).unwrap()).unwrap();
    assert_eq!(saved["port"], json!(port));
    assert!(saved["id"].as_str().unwrap().len() == 32);
    // start again is a no-op; stop frees the port
    assert!(l.start());
    l.stop();
    assert_eq!(l.status()["running"], json!(false));
    assert!(TcpStream::connect_timeout(&([127, 0, 0, 1], port).into(), Duration::from_millis(500)).is_err());
    drop(squatter);
}

#[test]
fn rename_and_cancel() {
    let (tmp, l, mut phone) = setup();
    l.cancel_pairing();
    assert_eq!(l.status()["pending"], json!(false));
    assert_eq!(phone.get("/sync/v1/hello").status, 401);
    l.rename("   ");
    assert!(l.status()["name"].as_str().unwrap().starts_with("Laptop ("));
    l.rename(&format!("  {}  ", "N".repeat(50)));
    assert_eq!(l.status()["name"], json!("N".repeat(40)));
    let p = l.new_pairing();
    assert!(p["link"].as_str().unwrap().contains(&format!("&name={}&", "N".repeat(40))));
    let mut phone = Phone::from_link(p["link"].as_str().unwrap());
    phone.name = String::new();
    assert_eq!(phone.get("/sync/v1/hello").json()["you"]["name"], json!(format!("Phone {}", &phone.id[..6])));
    let _ = tmp;
}

#[test]
fn listener_is_send_and_sync() {
    fn is<T: Send + Sync>() {}
    is::<SyncListener>();
    is::<Arc<SyncListener>>();
}

#[test]
fn advertises_over_mdns() {
    let (_tmp, l, phone) = setup();
    let st = l.status();
    if st["mdns"]["advertising"] != json!(true) {
        eprintln!("mDNS unavailable here: {}", st["mdns"]["error"]);
        return;
    }
    let id = st["id"].as_str().unwrap().to_string();
    let browser = mdns_sd::ServiceDaemon::new().unwrap();
    let rx = browser.browse("_obdsync._tcp.local.").unwrap();
    let deadline = std::time::Instant::now() + Duration::from_secs(8);
    let mut found = None;
    while std::time::Instant::now() < deadline && found.is_none() {
        if let Ok(mdns_sd::ServiceEvent::ServiceResolved(info)) = rx.recv_timeout(Duration::from_millis(500)) {
            if info.get_property_val_str("id") == Some(id.as_str()) {
                found = Some((info.get_port(), info.get_property_val_str("v").map(str::to_string)));
            }
        }
    }
    let _ = browser.shutdown();
    assert_eq!(found, Some((phone.port, Some("1".to_string()))));
}
