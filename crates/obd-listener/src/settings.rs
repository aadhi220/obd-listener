//! `<data>/settings.json`: the adapter used last and the dashboard port that worked.

use std::fs;
use std::path::PathBuf;

use serde_json::{json, Map, Value as J};

use crate::paths::data_root;

fn file() -> PathBuf {
    data_root().join("settings.json")
}

fn read() -> Option<Map<String, J>> {
    let t = fs::read_to_string(file()).ok()?;
    serde_json::from_str::<J>(&t).ok()?.as_object().cloned()
}

fn update(key: &str, value: J) {
    let path = file();
    let mut d = if path.exists() {
        match read() {
            Some(d) => d,
            None => return, // unreadable: leave the user's file alone
        }
    } else {
        Map::new()
    };
    d.insert(key.into(), value);
    if let Ok(s) = serde_json::to_string_pretty(&J::Object(d)) {
        let _ = fs::write(path, s);
    }
}

/// The adapter used last `(kind, target)`, or `("none", None)` on a fresh install.
pub fn saved_adapter() -> (String, Option<String>) {
    let a = read().and_then(|d| d.get("adapter").cloned());
    if let Some(a) = a {
        let kind = a.get("kind").and_then(J::as_str).unwrap_or("");
        let target = a.get("target").and_then(J::as_str).filter(|t| !t.is_empty());
        if matches!(kind, "tcp" | "ble" | "serial") {
            if let Some(t) = target {
                return (kind.into(), Some(t.into()));
            }
        }
    }
    ("none".into(), None)
}

pub fn save_adapter(kind: &str, target: Option<&str>) {
    update("adapter", json!({"kind": kind, "target": target}));
}

/// The car's profile ("vehicle"): gear ratios and engine data. Default (nothing set) on a fresh install.
pub fn vehicle() -> obdl_core::vehicle::Vehicle {
    read()
        .and_then(|d| d.get("vehicle").cloned())
        .map(|v| obdl_core::vehicle::Vehicle::from_json(&v))
        .unwrap_or_default()
}

pub fn save_vehicle(v: &obdl_core::vehicle::Vehicle) {
    update("vehicle", v.to_json());
}

/// The dashboard port remembered after a fallback.
pub fn http_port() -> Option<u16> {
    read()?.get("http_port")?.as_u64().and_then(|p| u16::try_from(p).ok()).filter(|p| *p != 0)
}

pub fn save_http_port(port: u16) {
    if http_port() != Some(port) {
        update("http_port", json!(port));
    }
}
