//! Update check against the public releases on GitHub. Nothing here runs by itself: the web app asks for a
//! check, and only a click on Download fetches the new exe, verifies it against `SHA256SUMS.txt` and saves it
//! to the Downloads folder. The running exe is never replaced.

use std::cmp::Ordering;
use std::collections::HashMap;
use std::io::Read;
use std::path::PathBuf;
use std::sync::atomic::{AtomicU64, Ordering as AO};
use std::sync::{Arc, Mutex, OnceLock};
use std::time::{Duration, Instant};

use serde_json::{json, Value as J};
use sha2::{Digest, Sha256};

pub const LATEST_URL: &str = "https://api.github.com/repos/aadhi220/obd-listener-releases/releases/latest";
pub const RELEASES_PAGE: &str = "https://github.com/aadhi220/obd-listener-releases/releases";
const SUMS: &str = "SHA256SUMS.txt";
const MAX_JSON: u64 = 2 * 1024 * 1024;
const MAX_FILE: u64 = 200 * 1024 * 1024;
/// GitHub allows 60 unauthenticated API calls an hour per address; repeated clicks reuse a recent answer.
const CACHE_FOR: Duration = Duration::from_secs(120);

pub const CURRENT: &str = env!("CARGO_PKG_VERSION");

/// This exe's version. A debug build takes `OBDL_UPDATE_AS` instead, to try the update flow against a real release.
pub fn current() -> String {
    if cfg!(debug_assertions) {
        if let Some(v) = std::env::var("OBDL_UPDATE_AS").ok().filter(|v| parse_version(v).is_some()) {
            return v;
        }
    }
    CURRENT.to_string()
}

/// `v0.5.1`, `0.5.1` or `0.5` as numbers; anything after a `-` or `+` (a pre-release tag) is ignored.
pub fn parse_version(s: &str) -> Option<Vec<u64>> {
    let s = s.trim();
    let s = s.strip_prefix(['v', 'V']).unwrap_or(s);
    let core = s.split(['-', '+']).next()?;
    if core.is_empty() {
        return None;
    }
    let parts: Option<Vec<u64>> = core.split('.').map(|p| p.parse::<u64>().ok()).collect();
    parts.filter(|p| !p.is_empty() && p.len() <= 4)
}

/// Compare two versions with missing parts as zero (`0.6` == `0.6.0`). None when either doesn't parse.
pub fn compare(a: &str, b: &str) -> Option<Ordering> {
    let (mut a, mut b) = (parse_version(a)?, parse_version(b)?);
    let n = a.len().max(b.len());
    a.resize(n, 0);
    b.resize(n, 0);
    Some(a.cmp(&b))
}

/// True only when `latest` parses and is strictly newer than `current`.
pub fn is_newer(latest: &str, current: &str) -> bool {
    compare(latest, current) == Some(Ordering::Greater)
}

/// `sha256sum` output: `<64 hex>  <name>` per line (a `*` before the name marks binary mode).
pub fn parse_sums(text: &str) -> HashMap<String, String> {
    let mut out = HashMap::new();
    for line in text.lines() {
        let line = line.trim();
        let Some((hash, name)) = line.split_once(char::is_whitespace) else { continue };
        let name = name.trim().trim_start_matches('*');
        if hash.len() == 64 && hash.chars().all(|c| c.is_ascii_hexdigit()) && !name.is_empty() {
            out.insert(name.to_string(), hash.to_ascii_lowercase());
        }
    }
    out
}

pub fn sha256_hex(data: &[u8]) -> String {
    Sha256::digest(data).iter().map(|b| format!("{:02x}", b)).collect()
}

/// Ok when `data` matches the checksum listed for `name`.
pub fn verify(data: &[u8], name: &str, sums: &HashMap<String, String>) -> Result<(), String> {
    let Some(want) = sums.get(name) else { return Err(format!("{} is not listed in {}", name, SUMS)) };
    let got = sha256_hex(data);
    if &got == want {
        Ok(())
    } else {
        Err(format!("checksum mismatch for {}: expected {}, got {}", name, want, got))
    }
}

#[derive(Clone, Debug)]
pub struct Asset {
    pub name: String,
    pub url: String,
    pub size: u64,
}

#[derive(Clone, Debug)]
pub struct Release {
    pub version: String,
    pub tag: String,
    pub name: String,
    pub notes: String,
    pub page: String,
    pub published: String,
    pub assets: Vec<Asset>,
}

impl Release {
    pub fn from_json(d: &J) -> Result<Release, String> {
        let tag = d.get("tag_name").and_then(J::as_str).ok_or("the release has no tag")?.to_string();
        if parse_version(&tag).is_none() {
            return Err(format!("unexpected release tag {:?}", tag));
        }
        let s = |k: &str| d.get(k).and_then(J::as_str).unwrap_or("").to_string();
        let assets = d
            .get("assets")
            .and_then(J::as_array)
            .map(|a| {
                a.iter()
                    .filter_map(|x| {
                        Some(Asset {
                            name: x.get("name")?.as_str()?.to_string(),
                            url: x.get("browser_download_url")?.as_str()?.to_string(),
                            size: x.get("size").and_then(J::as_u64).unwrap_or(0),
                        })
                    })
                    .collect()
            })
            .unwrap_or_default();
        Ok(Release {
            version: tag.trim_start_matches(['v', 'V']).to_string(),
            tag,
            name: s("name"),
            notes: s("body"),
            page: Some(s("html_url")).filter(|u| !u.is_empty()).unwrap_or_else(|| RELEASES_PAGE.into()),
            published: s("published_at"),
            assets,
        })
    }

    /// The Windows exe of this release: `obd-listener-<version>-windows-x64.exe`.
    pub fn exe(&self) -> Option<&Asset> {
        let want = format!("obd-listener-{}-windows-x64.exe", self.version);
        self.assets.iter().find(|a| a.name == want)
    }

    pub fn sums(&self) -> Option<&Asset> {
        self.assets.iter().find(|a| a.name == SUMS)
    }

    pub fn public(&self) -> J {
        let exe = self.exe();
        json!({"version": self.version, "tag": self.tag, "name": self.name, "notes": self.notes, "page": self.page,
               "published": self.published, "file": exe.map(|a| a.name.clone()), "size": exe.map(|a| a.size),
               "url": exe.map(|a| a.url.clone())})
    }
}

fn agent() -> Result<ureq::Agent, String> {
    let tls = native_tls::TlsConnector::new().map_err(|e| format!("TLS unavailable: {}", e))?;
    Ok(ureq::AgentBuilder::new()
        .tls_connector(Arc::new(tls))
        .timeout_connect(Duration::from_secs(10))
        .timeout_read(Duration::from_secs(30))
        .user_agent(&format!("obd-listener/{}", CURRENT))
        .https_only(true)
        .build())
}

/// Bytes received and expected for the exe download in progress, for `/api/update/progress`.
static DONE: AtomicU64 = AtomicU64::new(0);
static TOTAL: AtomicU64 = AtomicU64::new(0);

pub fn progress() -> J {
    json!({"bytes": DONE.load(AO::Relaxed), "total": TOTAL.load(AO::Relaxed)})
}

fn get(url: &str, accept: &str, limit: u64) -> Result<Vec<u8>, String> {
    get_counted(url, accept, limit, false)
}

fn get_counted(url: &str, accept: &str, limit: u64, count: bool) -> Result<Vec<u8>, String> {
    let resp = agent()?.get(url).set("Accept", accept).call().map_err(|e| match e {
        ureq::Error::Status(403, _) | ureq::Error::Status(429, _) => "GitHub is rate limiting update checks; try again in an hour".into(),
        ureq::Error::Status(404, _) => "no published release found".into(),
        ureq::Error::Status(c, _) => format!("GitHub answered {}", c),
        ureq::Error::Transport(t) => format!("couldn't reach GitHub ({})", t.kind()),
    })?;
    let mut buf = Vec::new();
    let mut rd = resp.into_reader().take(limit + 1);
    let mut chunk = vec![0u8; 64 * 1024];
    loop {
        let n = rd.read(&mut chunk).map_err(|e| format!("download failed: {}", e))?;
        if n == 0 {
            break;
        }
        buf.extend_from_slice(&chunk[..n]);
        if count {
            DONE.store(buf.len() as u64, AO::Relaxed);
        }
    }
    if buf.len() as u64 > limit {
        return Err("the download is larger than expected".into());
    }
    Ok(buf)
}

fn fetch_latest() -> Result<Release, String> {
    let body = get(LATEST_URL, "application/vnd.github+json", MAX_JSON)?;
    let d: J = serde_json::from_slice(&body).map_err(|_| "GitHub sent an unreadable answer".to_string())?;
    Release::from_json(&d)
}

fn cache() -> &'static Mutex<Option<(Instant, Release)>> {
    static C: OnceLock<Mutex<Option<(Instant, Release)>>> = OnceLock::new();
    C.get_or_init(|| Mutex::new(None))
}

/// The latest release, reusing one fetched in the last two minutes.
pub fn latest() -> Result<Release, String> {
    if let Some((t, r)) = cache().lock().unwrap().as_ref() {
        if t.elapsed() < CACHE_FOR {
            return Ok(r.clone());
        }
    }
    let r = fetch_latest()?;
    *cache().lock().unwrap() = Some((Instant::now(), r.clone()));
    Ok(r)
}

/// What `/api/update` answers: this version, the latest release and whether it is newer.
pub fn check() -> J {
    match latest() {
        Ok(r) => json!({"current": current(), "latest": r.version, "newer": is_newer(&r.version, &current()),
                        "release": r.public(), "page": r.page}),
        Err(e) => json!({"current": current(), "error": e, "page": RELEASES_PAGE}),
    }
}

fn downloads_dir() -> PathBuf {
    let home = std::env::var_os("USERPROFILE").or_else(|| std::env::var_os("HOME")).map(PathBuf::from);
    match home {
        Some(h) if h.join("Downloads").is_dir() => h.join("Downloads"),
        Some(h) => h,
        None => std::env::temp_dir(),
    }
}

/// Download the latest exe, check it against the release's `SHA256SUMS.txt` and save it to Downloads.
pub fn download() -> Result<J, String> {
    let r = latest()?;
    if !is_newer(&r.version, &current()) {
        return Err(format!("{} is already the latest version", current()));
    }
    let exe = r.exe().ok_or("this release has no Windows exe")?.clone();
    let sums = r.sums().ok_or("this release has no checksum file")?.clone();
    let sums = parse_sums(&String::from_utf8_lossy(&get(&sums.url, "application/octet-stream", MAX_JSON)?));
    DONE.store(0, AO::Relaxed);
    TOTAL.store(exe.size, AO::Relaxed);
    let data = get_counted(&exe.url, "application/octet-stream", MAX_FILE, true);
    TOTAL.store(0, AO::Relaxed);
    let data = data?;
    verify(&data, &exe.name, &sums)?;
    let dir = downloads_dir();
    let dest = dir.join(&exe.name);
    let part = dir.join(format!("{}.part", exe.name));
    std::fs::write(&part, &data).map_err(|e| format!("couldn't save to {}: {}", dir.display(), e))?;
    std::fs::rename(&part, &dest).map_err(|e| {
        let _ = std::fs::remove_file(&part);
        format!("couldn't save {}: {}", dest.display(), e)
    })?;
    Ok(json!({"saved": dest.to_string_lossy(), "version": r.version, "sha256": sha256_hex(&data), "bytes": data.len()}))
}

/// Open Explorer with the downloaded exe selected.
pub fn reveal(path: &str) -> Result<(), String> {
    let p = PathBuf::from(path);
    let ok_name = p.file_name().and_then(|n| n.to_str()).is_some_and(|n| n.starts_with("obd-listener-") && n.ends_with(".exe"));
    if !ok_name || p.parent() != Some(downloads_dir().as_path()) || !p.is_file() {
        return Err("not a downloaded update".into());
    }
    if cfg!(windows) {
        std::process::Command::new("explorer").arg(format!("/select,{}", p.display())).spawn().map_err(|e| e.to_string())?;
        Ok(())
    } else {
        Err("only available on Windows".into())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn versions_compare_numerically() {
        assert!(is_newer("v0.10.0", "0.9.9"));
        assert!(is_newer("v0.6.1", "0.6.0"));
        assert!(is_newer("1.0", "0.6.0"));
        assert!(!is_newer("v0.5.1", "0.6.0"));
        assert!(!is_newer("v0.6.0", "0.6.0"));
        assert!(!is_newer("0.6", "0.6.0"));
        assert_eq!(compare("V1.2.3-beta", "1.2.3"), Some(Ordering::Equal));
    }

    #[test]
    fn bad_versions_never_count_as_newer() {
        for bad in ["", "v", "latest", "1..2", "1.x", "1.2.3.4.5", "-1"] {
            assert_eq!(parse_version(bad), None, "{:?}", bad);
            assert!(!is_newer(bad, "0.0.1"));
        }
    }

    #[test]
    fn sums_parse_and_verify() {
        let data = b"hello";
        let h = sha256_hex(data);
        assert_eq!(h, "2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824");
        let text = format!("{}  obd-listener-0.6.1-windows-x64.exe\r\n{} *obd-dash-0.6.1.apk\nnot a line\n", h.to_uppercase(), "0".repeat(64));
        let sums = parse_sums(&text);
        assert_eq!(sums.len(), 2);
        assert!(verify(data, "obd-listener-0.6.1-windows-x64.exe", &sums).is_ok());
        assert!(verify(b"hellO", "obd-listener-0.6.1-windows-x64.exe", &sums).unwrap_err().contains("mismatch"));
        assert!(verify(data, "obd-dash-0.6.1.apk", &sums).is_err());
        assert!(verify(data, "other.exe", &sums).unwrap_err().contains("not listed"));
    }

    #[test]
    fn release_json_finds_the_exe() {
        let d = json!({"tag_name": "v0.6.1", "name": "OBD Listener 0.6.1", "body": "notes", "html_url": "https://x/r",
            "assets": [{"name": "obd-dash-0.6.1.apk", "browser_download_url": "https://x/a", "size": 1},
                       {"name": "obd-listener-0.6.1-windows-x64.exe", "browser_download_url": "https://x/e", "size": 2},
                       {"name": "SHA256SUMS.txt", "browser_download_url": "https://x/s", "size": 3}]});
        let r = Release::from_json(&d).unwrap();
        assert_eq!(r.version, "0.6.1");
        assert_eq!(r.exe().unwrap().url, "https://x/e");
        assert_eq!(r.sums().unwrap().url, "https://x/s");
        assert!(Release::from_json(&json!({"tag_name": "nightly"})).is_err());
    }
}
