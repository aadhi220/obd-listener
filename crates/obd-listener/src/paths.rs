//! Where the app reads and writes user data (recordings, reports, edited layouts) and where its web files are.
//!
//! Run from a source checkout (the exe sits under `<repo>/target/`), the data folder is the repository and the
//! web files are served from `obddash/static/` on disk, so frontend edits show without a rebuild. A copied exe
//! uses `Documents\OBD Listener` and the web files and layouts built into it. `OBDL_HOME` overrides the data
//! folder in both cases.

use std::fs;
use std::path::{Path, PathBuf};
use std::sync::OnceLock;

use include_dir::{include_dir, Dir};
use sha2::{Digest, Sha256};

pub static STATIC: Dir<'_> = include_dir!("$CARGO_MANIFEST_DIR/../../obddash/static");
pub static LAYOUTS: Dir<'_> = include_dir!("$CARGO_MANIFEST_DIR/../../obddash/layouts");
const RETIRED: &str = include_str!("../../../obddash/retired_layouts.json");

/// The repository this exe was built in, when it runs from that checkout's `target` folder.
pub fn checkout() -> Option<&'static Path> {
    static C: OnceLock<Option<PathBuf>> = OnceLock::new();
    C.get_or_init(|| {
        let exe = std::env::current_exe().ok()?;
        let exe = fs::canonicalize(exe).ok().map(|p| strip_verbatim(&p))?;
        let mut dir = exe.parent();
        let mut in_target = false;
        while let Some(d) = dir {
            if d.file_name().is_some_and(|n| n == "target") {
                in_target = true;
            } else if in_target && d.join("Cargo.toml").is_file() && d.join("obddash").join("static").join("index.html").is_file() {
                return Some(d.to_path_buf());
            }
            dir = d.parent();
        }
        None
    })
    .as_deref()
}

/// True for the packaged exe (not run from a checkout).
pub fn frozen() -> bool {
    checkout().is_none()
}

/// Drop the `\\?\` prefix `canonicalize` adds on Windows, so paths print as Python prints them.
pub fn strip_verbatim(p: &Path) -> PathBuf {
    let s = p.to_string_lossy();
    if let Some(rest) = s.strip_prefix(r"\\?\UNC\") {
        PathBuf::from(format!(r"\\{}", rest))
    } else if let Some(rest) = s.strip_prefix(r"\\?\") {
        PathBuf::from(rest)
    } else {
        p.to_path_buf()
    }
}

/// `Path.resolve()`: absolute, symlinks resolved; a missing path is made absolute as given.
pub fn resolve(p: &Path) -> PathBuf {
    match fs::canonicalize(p) {
        Ok(c) => strip_verbatim(&c),
        Err(_) => std::path::absolute(p).unwrap_or_else(|_| p.to_path_buf()),
    }
}

fn documents() -> PathBuf {
    if let Ok(home) = std::env::var("USERPROFILE").or_else(|_| std::env::var("HOME")) {
        PathBuf::from(home).join("Documents")
    } else {
        PathBuf::from(".")
    }
}

pub fn data_root() -> &'static Path {
    static R: OnceLock<PathBuf> = OnceLock::new();
    R.get_or_init(|| {
        let root = match std::env::var_os("OBDL_HOME").filter(|s| !s.is_empty()) {
            Some(h) => {
                let p = PathBuf::from(h);
                if cfg!(windows) { PathBuf::from(p.to_string_lossy().replace('/', "\\")) } else { p }
            }
            None => match checkout() {
                Some(c) => return c.to_path_buf(),
                None => documents().join("OBD Listener"),
            },
        };
        let _ = fs::create_dir_all(&root);
        root
    })
}

pub fn reports_dir() -> PathBuf {
    data_root().join("reports")
}

/// Bundled layouts: (file name, bytes).
pub fn bundled() -> Vec<(String, Vec<u8>)> {
    if let Some(c) = checkout() {
        let dir = c.join("obddash").join("layouts");
        let mut out = Vec::new();
        if let Ok(rd) = fs::read_dir(&dir) {
            for e in rd.flatten() {
                let p = e.path();
                if p.extension().is_some_and(|x| x.eq_ignore_ascii_case("json")) {
                    if let Ok(b) = fs::read(&p) {
                        out.push((e.file_name().to_string_lossy().into_owned(), b));
                    }
                }
            }
        }
        return out;
    }
    LAYOUTS
        .files()
        .filter(|f| f.path().extension().is_some_and(|x| x == "json"))
        .map(|f| (f.path().file_name().unwrap().to_string_lossy().into_owned(), f.contents().to_vec()))
        .collect()
}

fn is_builtin(raw: &[u8]) -> bool {
    serde_json::from_slice::<serde_json::Value>(raw).ok().and_then(|d| d.get("builtin").cloned()) == Some(serde_json::Value::Bool(true))
}

/// Dashboard layouts.
///
/// From a checkout (without `OBDL_HOME`) this is `obddash/layouts`. Otherwise the user's folder holds the bundled
/// layouts plus their own. On every start:
/// - bundled layouts (marked "builtin") are refreshed from this version, and removed when no longer bundled;
/// - copies of older bundled layouts that the user never edited (known by their hash) are removed;
/// - anything the user saved from the editor has no "builtin" mark and is never touched.
pub fn layouts_dir() -> &'static Path {
    static L: OnceLock<PathBuf> = OnceLock::new();
    L.get_or_init(|| {
        if let Some(c) = checkout() {
            if data_root() == c {
                return c.join("obddash").join("layouts");
            }
        }
        let d = data_root().join("layouts");
        let _ = fs::create_dir_all(&d);
        let retired: serde_json::Value = serde_json::from_str(RETIRED).unwrap_or(serde_json::Value::Null);
        let bundle = bundled();
        if let Ok(rd) = fs::read_dir(&d) {
            for e in rd.flatten() {
                let p = e.path();
                if !p.extension().is_some_and(|x| x.eq_ignore_ascii_case("json")) {
                    continue;
                }
                let name = e.file_name().to_string_lossy().into_owned();
                if bundle.iter().any(|(n, _)| *n == name) {
                    continue;
                }
                let Ok(raw) = fs::read(&p) else { continue };
                let stem = p.file_stem().unwrap_or_default().to_string_lossy().into_owned();
                let hash = sha256_hex(&raw);
                let old = retired
                    .get(&stem)
                    .and_then(|v| v.as_array())
                    .is_some_and(|a| a.iter().any(|h| h.as_str() == Some(hash.as_str())));
                if is_builtin(&raw) || old {
                    let _ = fs::remove_file(&p);
                }
            }
        }
        for (name, raw) in &bundle {
            let dst = d.join(name);
            if dst.exists() {
                match fs::read(&dst) {
                    Ok(cur) if is_builtin(&cur) => {}
                    _ => continue, // the user saved their own version under this name
                }
            }
            let _ = fs::write(&dst, raw);
        }
        d
    })
}

/// A web file by its path under `static/`.
pub fn static_file(rel: &str) -> Option<Vec<u8>> {
    if rel.split(['/', '\\']).any(|p| p == ".." || p.contains(':')) {
        return None;
    }
    if let Some(c) = checkout() {
        let root = resolve(&c.join("obddash").join("static"));
        let f = resolve(&root.join(rel));
        if f.starts_with(&root) && f != root && f.is_file() {
            return fs::read(f).ok();
        }
        return None;
    }
    STATIC.get_file(rel.trim_start_matches('/')).map(|f| f.contents().to_vec())
}

fn sha256_hex(b: &[u8]) -> String {
    Sha256::digest(b).iter().map(|x| format!("{:02x}", x)).collect()
}
