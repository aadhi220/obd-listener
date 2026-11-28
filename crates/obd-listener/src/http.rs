//! HTTP server for the dashboard: the web app, the live stream (SSE), layouts, DTCs, recording, source
//! switching, drives, health and the phone-sync settings.

use std::convert::Infallible;
use std::net::SocketAddr;
use std::path::{Path, PathBuf};
use std::sync::{Arc, OnceLock};
use std::time::Duration;

use axum::body::{Body, Bytes};
use axum::extract::{ConnectInfo, Request, State};
use axum::http::{header, HeaderValue, Method, StatusCode};
use axum::response::Response;
use axum::Router;
use obdl_core::{channels, py};
use regex_lite::Regex;
use serde_json::{json, Map, Value as J};

use crate::app::{upload_dir, App, Source};
use crate::paths::{self, data_root, layouts_dir, resolve};

const MAX_UPLOAD: usize = 50 * 1024 * 1024;

fn name_re() -> &'static Regex {
    static R: OnceLock<Regex> = OnceLock::new();
    R.get_or_init(|| Regex::new(r"^[A-Za-z0-9_-]{1,60}$").unwrap())
}

fn upload_re() -> &'static Regex {
    static R: OnceLock<Regex> = OnceLock::new();
    R.get_or_init(|| Regex::new(r"^[A-Za-z0-9_.-]{1,80}\.csv$").unwrap())
}

pub fn router(app: Arc<App>) -> Router {
    Router::new().fallback(handle).with_state(app)
}

fn json_resp(code: u16, obj: &J) -> Response {
    let body = serde_json::to_vec(obj).unwrap_or_default();
    Response::builder()
        .status(code)
        .header(header::CONTENT_TYPE, "application/json")
        .header(header::CACHE_CONTROL, "no-store")
        .body(Body::from(body))
        .unwrap()
}

fn ok(obj: J) -> Response {
    json_resp(200, &obj)
}

fn err(code: u16, msg: &str) -> Response {
    json_resp(code, &json!({"error": msg}))
}

fn mime(name: &str) -> &'static str {
    let ext = name.rsplit('.').next().unwrap_or("").to_ascii_lowercase();
    match ext.as_str() {
        "html" | "htm" => "text/html",
        "js" | "mjs" => "text/javascript",
        "css" => "text/css",
        "json" => "application/json",
        "svg" => "image/svg+xml",
        "png" => "image/png",
        "jpg" | "jpeg" => "image/jpeg",
        "gif" => "image/gif",
        "ico" => "image/x-icon",
        "webp" => "image/webp",
        "woff" => "font/woff",
        "woff2" => "font/woff2",
        "csv" => "text/csv",
        "txt" | "md" | "log" => "text/plain",
        "wasm" => "application/wasm",
        _ => "application/octet-stream",
    }
}

fn file_resp(body: Vec<u8>, name: &str, download: Option<&str>) -> Response {
    let ctype = mime(name);
    let ctype = if ctype.starts_with("text") { format!("{}; charset=utf-8", ctype) } else { ctype.to_string() };
    let mut b = Response::builder()
        .status(200)
        .header(header::CONTENT_TYPE, ctype)
        .header("X-Content-Type-Options", "nosniff")
        .header(header::CACHE_CONTROL, "no-cache");
    if let Some(d) = download {
        let d = d.replace('"', "");
        if let Ok(v) = HeaderValue::from_str(&format!("attachment; filename=\"{}\"", d)) {
            b = b.header(header::CONTENT_DISPOSITION, v);
        }
    }
    b.body(Body::from(body)).unwrap()
}

/// `urllib.parse.parse_qs`: first value per key, blank values dropped, `+` as space.
fn query(q: Option<&str>) -> Map<String, J> {
    let mut out = Map::new();
    for part in q.unwrap_or("").split('&') {
        if part.is_empty() {
            continue;
        }
        let (k, v) = part.split_once('=').unwrap_or((part, ""));
        if v.is_empty() {
            continue;
        }
        let (k, v) = (unquote_plus(k), unquote_plus(v));
        if !out.contains_key(&k) {
            out.insert(k, J::String(v));
        }
    }
    out
}

fn unquote_plus(s: &str) -> String {
    let s = s.replace('+', " ");
    let b = s.as_bytes();
    let mut out = Vec::with_capacity(b.len());
    let mut i = 0;
    while i < b.len() {
        if b[i] == b'%' && i + 2 < b.len() {
            let hex = |c: u8| (c as char).to_digit(16);
            if let (Some(h), Some(l)) = (hex(b[i + 1]), hex(b[i + 2])) {
                out.push((h * 16 + l) as u8);
                i += 3;
                continue;
            }
        }
        out.push(b[i]);
        i += 1;
    }
    String::from_utf8_lossy(&out).into_owned()
}

fn q_str(q: &Map<String, J>, k: &str) -> Option<String> {
    q.get(k).and_then(J::as_str).map(str::to_string)
}

fn is_local(addr: &SocketAddr) -> bool {
    match addr.ip() {
        std::net::IpAddr::V4(v) => v.octets() == [127, 0, 0, 1],
        std::net::IpAddr::V6(v) => v.is_loopback() || v.to_ipv4_mapped().is_some_and(|x| x.octets() == [127, 0, 0, 1]),
    }
}

/// What the layout picker shows: display name, purpose, PC or head unit, built-in or the user's own.
pub fn layout_info(f: &Path) -> J {
    let Some(d) = std::fs::read_to_string(f).ok().and_then(|t| serde_json::from_str::<J>(&t).ok()) else {
        return json!({});
    };
    let Some(d) = d.as_object() else { return json!({}) };
    let cv = d.get("canvas").filter(|c| py_truthy(c)).cloned().unwrap_or(json!({}));
    let num = |k: &str, dflt: f64| cv.get(k).and_then(J::as_f64).unwrap_or(dflt);
    let target = match d.get("target") {
        Some(t) if py_truthy(t) => t.clone(),
        _ => J::String(if num("h", 720.0) <= 600.0 && num("w", 1280.0) <= 1024.0 { "headunit" } else { "pc" }.into()),
    };
    let stem = f.file_stem().map(|s| s.to_string_lossy().into_owned()).unwrap_or_default();
    let name = match d.get("name") {
        Some(n) if py_truthy(n) => n.clone(),
        _ => J::String(stem),
    };
    json!({"name": name, "purpose": d.get("purpose").cloned().unwrap_or(J::String(String::new())), "target": target,
           "builtin": d.get("builtin") == Some(&J::Bool(true))})
}

fn py_truthy(v: &J) -> bool {
    match v {
        J::Null => false,
        J::Bool(b) => *b,
        J::Number(n) => n.as_f64() != Some(0.0),
        J::String(s) => !s.is_empty(),
        J::Array(a) => !a.is_empty(),
        J::Object(o) => !o.is_empty(),
    }
}

fn layout_files() -> Vec<PathBuf> {
    let mut v: Vec<PathBuf> = std::fs::read_dir(layouts_dir())
        .map(|rd| {
            rd.flatten()
                .map(|e| e.path())
                .filter(|p| p.is_file() && p.extension().is_some_and(|x| x.eq_ignore_ascii_case("json")))
                .collect()
        })
        .unwrap_or_default();
    v.sort_by_key(|p| p.to_string_lossy().to_lowercase());
    v
}

fn stem(p: &Path) -> String {
    p.file_stem().map(|s| s.to_string_lossy().into_owned()).unwrap_or_default()
}

fn path_str(p: &Path) -> String {
    p.to_string_lossy().into_owned()
}

async fn blocking<T: Send + 'static>(f: impl FnOnce() -> T + Send + 'static) -> T {
    tokio::task::spawn_blocking(f).await.expect("worker thread")
}

async fn handle(State(app): State<Arc<App>>, ConnectInfo(addr): ConnectInfo<SocketAddr>, req: Request) -> Response {
    let local = is_local(&addr);
    let method = req.method().clone();
    let path = req.uri().path().to_string();
    let q = query(req.uri().query());
    match method {
        Method::GET | Method::HEAD => get(app, local, &path, q).await,
        Method::POST => post(app, local, &path, q, req).await,
        Method::PUT => put(&path, req).await,
        Method::DELETE => delete(&path),
        _ => Response::builder().status(StatusCode::NOT_IMPLEMENTED).body(Body::empty()).unwrap(),
    }
}

fn layout_name(path: &str) -> Option<&str> {
    let rest = path.strip_prefix("/api/layouts/")?;
    (!rest.is_empty() && !rest.contains('/')).then_some(rest)
}

async fn get(app: Arc<App>, local: bool, p: &str, q: Map<String, J>) -> Response {
    if p == "/" {
        return match paths::static_file("index.html") {
            Some(b) => file_resp(b, "index.html", None),
            None => err(404, "not found"),
        };
    }
    if let Some(rel) = p.strip_prefix("/static/") {
        return match paths::static_file(rel) {
            Some(b) => file_resp(b, rel, None),
            None => err(404, "not found"),
        };
    }
    match p {
        "/api/channels" => {
            return ok(json!({"channels": channels::ALL.iter().map(|c| c.public()).collect::<Vec<_>>()}));
        }
        "/api/stream" => return stream(app),
        "/api/layouts" => {
            let files = layout_files();
            let mut info = Map::new();
            for f in &files {
                info.insert(stem(f), layout_info(f));
            }
            return ok(json!({"layouts": files.iter().map(|f| stem(f)).collect::<Vec<_>>(), "info": info, "default": "drive"}));
        }
        "/api/dtc" => {
            let src = app.source();
            return ok(blocking(move || src.command("dtc", Duration::from_secs(15))).await);
        }
        "/api/diag" => {
            let src = app.source();
            return ok(blocking(move || src.command("diag", Duration::from_secs(40))).await);
        }
        "/api/info" => {
            return ok(json!({"version": env!("CARGO_PKG_VERSION"), "data": path_str(data_root()),
                             "layouts": path_str(layouts_dir()), "python": null, "runtime": runtime(),
                             "os": os_name(), "frozen": paths::frozen(), "sync": app.sync.is_some(), "local": local}));
        }
        "/api/update" => return ok(blocking(crate::update::check).await),
        "/api/update/progress" => return ok(crate::update::progress()),
        "/api/drives" => {
            let a = app.clone();
            return ok(blocking(move || json!({"drives": a.drives(), "playing": a.playing()})).await);
        }
        "/api/drives/overview" | "/api/drives/file" => {
            let name = q_str(&q, "name").unwrap_or_default();
            let a = app.clone();
            let Some(f) = blocking(move || a.recording(&name)).await else { return err(404, "recording not found") };
            if p.ends_with("/file") {
                let n = f.file_name().map(|s| s.to_string_lossy().into_owned()).unwrap_or_default();
                return match std::fs::read(&f) {
                    Ok(b) => file_resp(b, &n, Some(&n)),
                    Err(_) => err(404, "recording not found"),
                };
            }
            return match blocking(move || obdl_core::analysis::overview(&f, 400)).await {
                Ok(o) => ok(o),
                Err(e) => err(422, &e.0.chars().take(200).collect::<String>()),
            };
        }
        "/api/health" => {
            let a = app.clone();
            return ok(blocking(move || a.health()).await);
        }
        "/api/vehicle" => {
            let fuels: Vec<J> = obdl_core::vehicle::FUELS.iter().map(|(id, label, _, _)| json!({"id": id, "label": label})).collect();
            return ok(json!({"vehicle": obdl_core::vehicle::current().to_json(), "fuels": fuels}));
        }
        "/api/clears" => {
            let a = app.clone();
            return ok(blocking(move || json!({"clears": a.clears()})).await);
        }
        "/api/ports" => return ok(blocking(obdl_adapter::list_ports).await),
        "/api/scan/ble" => return ok(blocking(|| obdl_adapter::scan_ble(5.0)).await),
        "/api/sync" => {
            if !local {
                return err(403, "sync settings are only available on this PC");
            }
            return match &app.sync {
                None => ok(json!({"enabled": false})),
                Some(s) => {
                    let s = s.clone();
                    let st = blocking(move || s.status()).await;
                    let mut m = Map::new();
                    m.insert("enabled".into(), J::Bool(true));
                    if let J::Object(o) = st {
                        m.extend(o);
                    }
                    ok(J::Object(m))
                }
            };
        }
        "/api/source" => {
            let a = app.clone();
            return ok(blocking(move || {
                let (kind, target) = {
                    let c = a.cur.lock().unwrap();
                    (c.kind.clone(), c.target.clone())
                };
                json!({"kind": kind, "target": target, "recordings": a.recordings(),
                       "recording": a.hub.rec_path().map(|p| path_str(&p))})
            })
            .await);
        }
        _ => {}
    }
    if let Some(name) = layout_name(p) {
        let f = layouts_dir().join(format!("{}.json", name));
        if name_re().is_match(name) && f.exists() {
            if let Some(d) = std::fs::read_to_string(&f).ok().and_then(|t| serde_json::from_str::<J>(&t).ok()) {
                return ok(d);
            }
            return err(500, "unreadable layout");
        }
        return err(404, "no such layout");
    }
    if p.starts_with("/api/replay/") {
        let src = app.source();
        let Source::Replay(r) = &*src else { return err(409, "no recording is playing") };
        let Some(d) = r.data.get() else { return err(409, "no recording is playing") };
        if p == "/api/replay/overview" {
            return ok(d.overview.clone());
        }
        if p == "/api/replay/history" {
            let to = match q_str(&q, "to") {
                Some(s) => py::float(&s),
                None => Some(r.position()),
            };
            let span = py::float(&q_str(&q, "span").unwrap_or_else(|| "600".into()));
            let (Some(to), Some(span)) = (to, span) else { return err(400, "to and span are seconds") };
            let span = if span.is_nan() { span } else { span.min(3600.0) };
            let chans: Option<Vec<String>> = q_str(&q, "ch").map(|c| c.split(',').filter(|s| !s.is_empty()).map(str::to_string).collect());
            let chans = chans.filter(|c| !c.is_empty());
            let r2 = r.clone();
            let values = blocking(move || r2.history(to, span, chans.as_deref())).await;
            return ok(json!({"epoch": r.epoch(), "values": values}));
        }
    }
    err(404, "not found")
}

fn runtime() -> String {
    match option_env!("OBDL_RUSTC") {
        Some(v) if !v.is_empty() => format!("Rust {}, native", v),
        _ => "Rust, native".into(),
    }
}

fn os_name() -> String {
    static OS: OnceLock<String> = OnceLock::new();
    OS.get_or_init(|| {
        if cfg!(windows) {
            let out = std::process::Command::new("cmd").args(["/c", "ver"]).output().ok();
            let ver = out.map(|o| String::from_utf8_lossy(&o.stdout).into_owned()).unwrap_or_default();
            let build = ver
                .split(|c: char| !c.is_ascii_digit() && c != '.')
                .find(|s| s.matches('.').count() >= 2)
                .and_then(|s| s.split('.').nth(2))
                .and_then(|b| b.parse::<u32>().ok())
                .unwrap_or(0);
            if build >= 22000 { "Windows-11".into() } else if build > 0 { "Windows-10".into() } else { "Windows".into() }
        } else {
            std::env::consts::OS.to_string()
        }
    })
    .clone()
}

fn stream(app: Arc<App>) -> Response {
    let (tx, rx) = tokio::sync::mpsc::channel::<Result<Bytes, Infallible>>(4);
    std::thread::Builder::new()
        .name("sse".into())
        .spawn(move || {
            let mut seq = 0;
            loop {
                let (s, ch, status) = app.hub.changes_since(seq, Duration::from_secs(1));
                seq = s;
                let msg = json!({"seq": seq, "values": ch, "status": status});
                let line = format!("data: {}\n\n", serde_json::to_string(&msg).unwrap_or_default());
                if tx.blocking_send(Ok(Bytes::from(line))).is_err() {
                    return;
                }
                std::thread::sleep(Duration::from_millis(50)); // cap at ~20 updates/s per client
            }
        })
        .ok();
    let body = Body::from_stream(tokio_stream(rx));
    Response::builder()
        .status(200)
        .header(header::CONTENT_TYPE, "text/event-stream")
        .header(header::CACHE_CONTROL, "no-store")
        .body(body)
        .unwrap()
}

fn tokio_stream(mut rx: tokio::sync::mpsc::Receiver<Result<Bytes, Infallible>>) -> impl futures_util::Stream<Item = Result<Bytes, Infallible>> {
    futures_util::stream::poll_fn(move |cx| rx.poll_recv(cx))
}

async fn read_body(req: Request, limit: usize) -> Option<Bytes> {
    axum::body::to_bytes(req.into_body(), limit).await.ok()
}

/// The request's JSON object (`{}` without a body); None for bad JSON.
async fn json_body(req: Request) -> Option<Map<String, J>> {
    let b = read_body(req, 16 * 1024 * 1024).await?;
    if b.is_empty() {
        return Some(Map::new());
    }
    match serde_json::from_slice::<J>(&b).ok()? {
        J::Object(m) => Some(m),
        _ => None,
    }
}

fn content_length(req: &Request) -> usize {
    req.headers()
        .get(header::CONTENT_LENGTH)
        .and_then(|v| v.to_str().ok())
        .and_then(|v| v.trim().parse().ok())
        .unwrap_or(0)
}

fn body_num(v: Option<&J>) -> Option<f64> {
    match v? {
        J::Number(n) => n.as_f64(),
        J::String(s) => py::float(s),
        J::Bool(b) => Some(*b as i32 as f64),
        _ => None,
    }
}

async fn post(app: Arc<App>, local: bool, p: &str, q: Map<String, J>, req: Request) -> Response {
    if p == "/api/upload" {
        // head-unit drive logs: raw CSV body, ?name=drive-YYYYMMDD-HHMMSS.csv
        let name = q_str(&q, "name").unwrap_or_default();
        let n = content_length(&req);
        if !upload_re().is_match(&name) {
            return err(400, "name must look like drive-20261124-101500.csv");
        }
        if n == 0 || n > MAX_UPLOAD {
            return err(400, &format!("size must be 1 byte to {} MB", MAX_UPLOAD / 1048576));
        }
        let Some(body) = read_body(req, MAX_UPLOAD).await else { return err(400, "bad body") };
        if !body.starts_with(b"time,channel,value") {
            return err(400, "not a head-unit recording");
        }
        let dir = upload_dir();
        let _ = std::fs::create_dir_all(&dir);
        if let Err(e) = std::fs::write(dir.join(&name), &body) {
            return err(500, &e.to_string());
        }
        return ok(json!({"saved": format!("reports/headunit/{}", name), "bytes": body.len()}));
    }
    let Some(body) = json_body(req).await else { return err(400, "bad json") };
    match p {
        "/api/vehicle" | "/api/vehicle/measure" if !local => {
            return err(403, "the car's settings can only be changed on this PC");
        }
        "/api/vehicle" => {
            let v = obdl_core::vehicle::Vehicle::from_json(&J::Object(body.clone()));
            crate::settings::save_vehicle(&v);
            obdl_core::vehicle::set(v.clone());
            app.hub.reset(); // derived channels restart with the new numbers
            return ok(json!({"saved": v.to_json()}));
        }
        "/api/vehicle/measure" => {
            let a = app.clone();
            return ok(blocking(move || a.measure_gears()).await);
        }
        "/api/update/download" | "/api/update/reveal" if !local => {
            return err(403, "updates can only be downloaded on this PC");
        }
        "/api/update/download" => {
            return match blocking(crate::update::download).await {
                Ok(v) => ok(v),
                Err(e) => err(502, &e),
            };
        }
        "/api/update/reveal" => {
            let path = body.get("path").and_then(J::as_str).unwrap_or("").to_string();
            return match crate::update::reveal(&path) {
                Ok(()) => ok(json!({"ok": true})),
                Err(e) => err(400, &e),
            };
        }
        "/api/subscribe" => {
            let client: String = body.get("client").map(json_str).unwrap_or_else(|| "anon".into()).chars().take(40).collect();
            let rates = body.get("rates").and_then(J::as_object).cloned().unwrap_or_default();
            app.hub.subscribe(&client, &rates);
            return ok(json!({"ok": true}));
        }
        "/api/drives/delete" => {
            // moves the file to reports/.trash (recoverable), never deletes it
            if !local {
                return err(403, "recordings can only be removed on this PC");
            }
            let name = body.get("name").map(json_str).unwrap_or_default();
            let a = app.clone();
            return blocking(move || {
                let Some(f) = a.recording(&name) else { return err(404, "recording not found") };
                if let Source::Replay(r) = &*a.source() {
                    if resolve(&r.path) == resolve(&f) {
                        return err(409, "this recording is playing; stop the replay first");
                    }
                }
                let trash = data_root().join("reports").join(".trash");
                let _ = std::fs::create_dir_all(&trash);
                let fname = f.file_name().map(|s| s.to_string_lossy().into_owned()).unwrap_or_default();
                let mut dest = trash.join(&fname);
                let mut n = 1;
                while dest.exists() {
                    let ext = f.extension().map(|e| format!(".{}", e.to_string_lossy())).unwrap_or_default();
                    dest = trash.join(format!("{}-{}{}", stem(&f), n, ext));
                    n += 1;
                }
                if let Err(e) = std::fs::rename(&f, &dest) {
                    return err(500, &e.to_string());
                }
                let rel = dest.strip_prefix(data_root()).unwrap_or(&dest).to_string_lossy().replace('\\', "/");
                ok(json!({"moved": rel}))
            })
            .await;
        }
        "/api/dtc/clear" => {
            if body.get("confirm") != Some(&J::Bool(true)) {
                return err(400, "send {\"confirm\": true} to clear codes");
            }
            let src = app.source();
            let a = app.clone();
            return ok(blocking(move || {
                // read what is about to be cleared, so the clear history keeps the codes
                let before = src.command("dtc", Duration::from_secs(15));
                let r = src.command("clear", Duration::from_secs(15));
                if r.get("cleared") == Some(&J::Bool(true)) {
                    let list = |k: &str| {
                        before.get(k).and_then(J::as_array).map(|v| v.iter().filter_map(J::as_str).collect::<Vec<_>>().join(" "))
                            .unwrap_or_default()
                    };
                    let (codes, pending) = (list("stored"), list("pending"));
                    // into the running recording (if any), so the drive shows when the codes were cleared
                    a.hub.publish(vec![("dtc_clear".into(), obdl_core::Value::text(&format!("codes={codes};pending={pending};by=PC")))], None, None);
                    crate::app::log_clear(&codes, &pending, "PC");
                }
                r
            })
            .await);
        }
        "/api/record" => {
            if body.get("on").is_some_and(py_truthy) {
                return match app.hub.start_recording(&crate::app::record_dir()) {
                    Ok(path) => ok(json!({"recording": path_str(&path)})),
                    Err(e) => err(500, &e.to_string()),
                };
            }
            let path = app.hub.stop_recording();
            return ok(json!({"stopped": path.map(|p| path_str(&p))}));
        }
        "/api/source" => {
            let kind = body.get("kind").and_then(J::as_str).unwrap_or("").to_string();
            if !matches!(kind.as_str(), "tcp" | "ble" | "serial" | "replay") {
                return err(400, "kind must be tcp|ble|serial|replay");
            }
            let mut target = body.get("target").map(json_str);
            if kind == "replay" {
                let root = resolve(data_root());
                let f = resolve(&data_root().join(target.clone().unwrap_or_else(|| "None".into())));
                if !f.starts_with(&root) || f == root || !f.is_file() {
                    return err(400, "recording not found");
                }
                target = Some(path_str(&f));
            }
            if kind != "replay" && target.as_deref().unwrap_or("").trim().is_empty() {
                return err(400, "enter the adapter address");
            }
            let speed = if body.contains_key("speed") { body_num(body.get("speed")) } else { Some(1.0) };
            let Some(speed) = speed else { return err(400, "speed is a number") };
            let a = app.clone();
            blocking(move || a.switch(&kind, target, speed)).await;
            return ok(json!({"ok": true}));
        }
        "/api/replay" => {
            let src = app.source();
            let Source::Replay(r) = &*src else { return err(409, "no recording is playing") };
            let bad = || err(400, "speed, seek and step are numbers");
            if body.contains_key("speed") {
                let Some(s) = body_num(body.get("speed")) else { return bad() };
                r.set_speed(s);
            }
            if let Some(v) = body.get("paused") {
                r.set_paused(py_truthy(v));
            }
            if body.contains_key("seek") {
                let Some(s) = body_num(body.get("seek")) else { return bad() };
                r.seek(s);
            }
            if body.contains_key("step") {
                // relative seek, seconds (negative = back)
                let Some(s) = body_num(body.get("step")) else { return bad() };
                r.seek(r.position() + s);
            }
            return ok(json!({"ok": true}));
        }
        _ => {}
    }
    if let Some(action) = p.strip_prefix("/api/sync/") {
        // pairing hands out keys: never to other machines, even with --host 0.0.0.0
        if !local {
            return err(403, "sync settings are only available on this PC");
        }
        let Some(s) = app.sync.clone() else { return err(409, "sync is turned off (--no-sync)") };
        return match action {
            "pair" => ok(blocking(move || s.new_pairing()).await),
            "cancel" => {
                blocking(move || s.cancel_pairing()).await;
                ok(json!({"ok": true}))
            }
            "unpair" => {
                let id = body.get("id").map(json_str).unwrap_or_default();
                ok(json!({"ok": blocking(move || s.unpair(&id)).await}))
            }
            "name" => {
                let name = body.get("name").map(json_str).unwrap_or_default();
                blocking(move || s.rename(&name)).await;
                ok(json!({"ok": true}))
            }
            _ => err(404, "not found"),
        };
    }
    err(404, "not found")
}

/// Python `str(v)` of a JSON value.
fn json_str(v: &J) -> String {
    match v {
        J::String(s) => s.clone(),
        J::Null => "None".into(),
        J::Bool(b) => (if *b { "True" } else { "False" }).into(),
        J::Number(n) => match (n.as_i64(), n.as_f64()) {
            (Some(i), _) => i.to_string(),
            (_, Some(f)) => py::repr(f),
            _ => n.to_string(),
        },
        other => other.to_string(),
    }
}

async fn put(p: &str, req: Request) -> Response {
    let Some(name) = layout_name(p).filter(|n| name_re().is_match(n)).map(str::to_string) else {
        return err(400, "layout names: letters, digits, - and _");
    };
    let Some(mut body) = json_body(req).await else { return err(400, "bad json") };
    if !body.get("pages").is_some_and(J::is_array) {
        return err(400, "layout needs a pages list");
    }
    let f = layouts_dir().join(format!("{}.json", name));
    if layout_info(&f).get("builtin") == Some(&J::Bool(true)) {
        return err(409, "built-in layouts can't be overwritten: use Save as with a new name");
    }
    body.shift_remove("builtin"); // anything saved from the editor is the user's own
    let text = to_json_indent2_ascii(&J::Object(body));
    if let Err(e) = std::fs::write(&f, text) {
        return err(500, &e.to_string());
    }
    ok(json!({"saved": name}))
}

fn delete(p: &str) -> Response {
    let f = layout_name(p).filter(|n| name_re().is_match(n)).map(|n| (n.to_string(), layouts_dir().join(format!("{}.json", n))));
    if let Some((_, f)) = &f {
        if layout_info(f).get("builtin") == Some(&J::Bool(true)) {
            return err(409, "built-in layouts can't be deleted");
        }
    }
    if let Some((n, f)) = f {
        if f.exists() && std::fs::remove_file(&f).is_ok() {
            return ok(json!({"deleted": n}));
        }
    }
    err(404, "no such layout")
}

/// `json.dumps(obj, indent=2)`: two-space indent, non-ASCII escaped.
fn to_json_indent2_ascii(v: &J) -> String {
    let s = serde_json::to_string_pretty(v).unwrap_or_default();
    let mut out = String::with_capacity(s.len());
    for c in s.chars() {
        if c.is_ascii() {
            out.push(c);
        } else {
            let mut buf = [0u16; 2];
            for u in c.encode_utf16(&mut buf) {
                out.push_str(&format!("\\u{:04x}", u));
            }
        }
    }
    out
}
