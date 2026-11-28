//! The running dashboard: the current data source, recordings on disk, drive summaries and the sync listener.

use std::fs;
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex};
use std::time::Duration;

use obdl_core::analysis::{self, DriveIndex};
use obdl_sync::SyncListener;
use serde_json::{json, Value as J};

use crate::hub::Hub;
use crate::live::Live;
use crate::paths::{data_root, resolve};
use crate::replay::Replay;
use crate::settings;

pub enum Source {
    /// No adapter chosen yet: the dashboard waits for one to be picked on the Connection page.
    Idle,
    Live(Arc<Live>),
    Replay(Arc<Replay>),
}

impl Source {
    pub fn command(&self, cmd: &str, timeout: Duration) -> J {
        match self {
            Source::Idle => json!({"error": "No adapter is connected. Choose one on the Connection page."}),
            Source::Replay(_) => json!({"error": "A recording is playing. Connect to the car to read its codes."}),
            Source::Live(l) => l.command(cmd, timeout),
        }
    }

    fn stop(&self) {
        match self {
            Source::Idle => {}
            Source::Live(l) => l.stop(),
            Source::Replay(r) => r.stop(),
        }
    }
}

pub struct Current {
    pub source: Arc<Source>,
    pub kind: String,
    pub target: Option<String>,
}

pub struct App {
    pub hub: Arc<Hub>,
    pub cur: Mutex<Current>,
    pub index: DriveIndex,
    health_cache: Mutex<Option<(Vec<(String, f64)>, J)>>,
    pub sync: Option<Arc<SyncListener>>,
}

pub fn record_dir() -> PathBuf {
    data_root().join("reports").join("dash")
}

pub fn upload_dir() -> PathBuf {
    data_root().join("reports").join("headunit")
}

fn clear_log() -> PathBuf {
    data_root().join("reports").join("code-clears.jsonl")
}

/// Remember a clear made from this PC (one JSON line per clear), so it is listed even when nothing was recorded.
pub fn log_clear(codes: &str, pending: &str, by: &str) {
    use std::io::Write;
    let split = |s: &str| s.split_whitespace().map(str::to_string).collect::<Vec<_>>();
    let line = json!({"at": crate::hub::now(), "codes": split(codes), "pending": split(pending), "count_before": null, "by": by});
    let path = clear_log();
    if let Some(dir) = path.parent() {
        let _ = fs::create_dir_all(dir);
    }
    if let Ok(mut f) = fs::OpenOptions::new().create(true).append(true).open(&path) {
        let _ = writeln!(f, "{line}");
    }
}

impl App {
    pub fn new(kind: &str, target: Option<String>, speed: f64, sync: bool) -> Arc<App> {
        obdl_core::vehicle::set(settings::vehicle()); // the car's gear ratios and engine data, from Settings
        let hub = Arc::new(Hub::new());
        let app = Arc::new(App {
            hub,
            cur: Mutex::new(Current { source: Arc::new(Source::Idle), kind: "none".into(), target: None }),
            index: DriveIndex::new(data_root().join("cache").join("drives.json")),
            health_cache: Mutex::new(None),
            sync: if sync { Some(SyncListener::new(data_root(), &upload_dir())) } else { None },
        });
        app.switch(kind, target, speed);
        if let Some(s) = &app.sync {
            s.start_if_paired(); // otherwise it starts when "Pair a phone" is opened
        }
        app
    }

    pub fn source(&self) -> Arc<Source> {
        self.cur.lock().unwrap().source.clone()
    }

    pub fn switch(&self, kind: &str, target: Option<String>, speed: f64) {
        let mut cur = self.cur.lock().unwrap();
        cur.source.stop();
        self.hub.reset();
        self.hub.pop_status("replay");
        self.hub.set_status(json!({"state": "starting", "supported": [], "protocol": "", "detail": ""}));
        let src = match kind {
            "replay" => {
                let r = Replay::new(self.hub.clone(), PathBuf::from(target.clone().unwrap_or_default()), speed);
                r.start();
                Source::Replay(r)
            }
            "none" => {
                self.hub.set_status(json!({"state": "no adapter", "source": "",
                                           "detail": "Choose your OBD adapter on the Connection page"}));
                Source::Idle
            }
            _ => {
                let t = target.clone().unwrap_or_default();
                let l = Live::new(self.hub.clone(), kind, &t);
                l.start();
                settings::save_adapter(kind, target.as_deref()); // the next start connects to it again
                Source::Live(l)
            }
        };
        cur.source = Arc::new(src);
        cur.kind = kind.to_string();
        cur.target = target;
    }

    /// (name relative to the data folder, path) of every recording, newest first.
    pub fn recording_files(&self) -> Vec<(String, PathBuf)> {
        let root = data_root();
        let mut found: Vec<(f64, String, PathBuf)> = Vec::new();
        let folders = [root.join("reports"), record_dir(), upload_dir(), root.join("carscanner-export")];
        for folder in folders {
            let Ok(rd) = fs::read_dir(&folder) else { continue };
            for e in rd.flatten() {
                let p = e.path();
                if !p.extension().is_some_and(|x| x.eq_ignore_ascii_case("csv")) || !p.is_file() {
                    continue;
                }
                let Ok((size, mtime)) = analysis::stat(&p) else { continue };
                if size > 2000 {
                    let rel = p.strip_prefix(root).unwrap_or(&p).to_string_lossy().replace('\\', "/");
                    found.push((mtime, rel, p));
                }
            }
        }
        found.sort_by(|a, b| {
            b.0.partial_cmp(&a.0)
                .unwrap_or(std::cmp::Ordering::Equal)
                .then_with(|| b.1.cmp(&a.1))
                .then_with(|| path_key(&b.2).cmp(&path_key(&a.2)))
        });
        found.into_iter().map(|(_, n, p)| (n, p)).collect()
    }

    pub fn recordings(&self) -> Vec<String> {
        self.recording_files().into_iter().map(|(n, _)| n).collect()
    }

    /// A recording by its listed name (never a path outside the data folder).
    pub fn recording(&self, name: &str) -> Option<PathBuf> {
        self.recording_files().into_iter().find(|(n, _)| n == name).map(|(_, p)| p)
    }

    /// The listed name of the recording that's playing.
    pub fn playing(&self) -> Option<String> {
        let Source::Replay(r) = &*self.source() else { return None };
        let here = resolve(&r.path);
        self.recording_files().into_iter().find(|(_, f)| resolve(f) == here).map(|(n, _)| n)
    }

    pub fn drives(&self) -> Vec<J> {
        self.index.summaries(&self.recording_files())
    }

    pub fn health(&self) -> J {
        let files = self.recording_files();
        let key: Vec<(String, f64)> =
            files.iter().map(|(n, p)| (n.clone(), analysis::stat(p).map(|(_, m)| m).unwrap_or(0.0))).collect();
        if let Some((k, rep)) = &*self.health_cache.lock().unwrap() {
            if *k == key {
                return rep.clone();
            }
        }
        let dated: Vec<PathBuf> = files.iter().filter(|(n, _)| !n.starts_with("carscanner-export/")).map(|(_, p)| p.clone()).collect();
        let history: Vec<PathBuf> = files.iter().filter(|(n, _)| n.starts_with("carscanner-export/")).map(|(_, p)| p.clone()).collect();
        let rep = analysis::health(&dated, &history);
        *self.health_cache.lock().unwrap() = Some((key, rep.clone()));
        rep
    }

    /// Every trouble-code clear we know of, newest first: those found in recordings (made from this app, or
    /// recognised from the car's status, also between two recordings) and those logged by this PC when nothing
    /// was being recorded.
    pub fn clears(&self) -> Vec<J> {
        let mut out: Vec<J> = self.health().get("clears").and_then(J::as_array).cloned().unwrap_or_default();
        let at = |c: &J| c.get("at").and_then(J::as_f64);
        if let Ok(text) = fs::read_to_string(clear_log()) {
            for line in text.lines() {
                let Ok(mut c) = serde_json::from_str::<J>(line) else { continue };
                let Some(t) = at(&c) else { continue };
                if out.iter().any(|o| at(o).is_some_and(|x| (x - t).abs() <= 120.0)) {
                    continue; // the same clear is in a recording
                }
                c["when"] = J::String(obdl_core::py::from_timestamp(t).format("%d %b %Y %H:%M:%S").to_string());
                c["name"] = J::Null;
                c["between"] = J::Bool(false);
                out.push(c);
            }
        }
        // the listed recording name (folder included), so the page can link to the drive
        let files = self.recording_files();
        for c in out.iter_mut() {
            let file = c.get("name").and_then(J::as_str).map(str::to_string);
            c["drive"] = file
                .and_then(|f| files.iter().find(|(_, p)| p.file_name().is_some_and(|n| n.to_string_lossy() == f)))
                .map(|(n, _)| J::String(n.clone()))
                .unwrap_or(J::Null);
        }
        out.sort_by(|a, b| at(b).unwrap_or(0.0).total_cmp(&at(a).unwrap_or(0.0)));
        out
    }

    /// Gear ratios measured from every recording: speed and rpm samples while the clutch is out and the car moves.
    pub fn measure_gears(&self) -> J {
        let mut samples: Vec<(f64, f64)> = Vec::new();
        let mut drives = 0;
        for (_, p) in self.recording_files() {
            let Ok(l) = analysis::load(&p) else { continue };
            let before = samples.len();
            // only moments where the speed-to-rpm ratio holds steady between two readings: clutch fully out
            // (a slipping clutch when pulling away or a gear change would smear the peaks)
            let mut prev: Option<(f64, f64)> = None; // (time, ratio)
            for (t, r) in l.s.get("rpm") {
                let (Some(rpm), Some(sp)) = (r.num(), l.s.at("speed", *t).and_then(|v| v.num())) else { continue };
                if rpm < 1000.0 || sp < 8.0 {
                    prev = None;
                    continue;
                }
                let ratio = sp / rpm;
                if let Some((pt, pr)) = prev {
                    if t - pt < 1.5 && ((ratio - pr) / pr).abs() < 0.03 {
                        samples.push((sp, rpm));
                    }
                }
                prev = Some((*t, ratio));
            }
            if samples.len() > before {
                drives += 1;
            }
        }
        let gears = obdl_core::vehicle::measure_gears(&samples);
        json!({"gears": gears, "drives": drives, "samples": samples.len()})
    }

    pub fn shutdown(&self) {
        self.cur.lock().unwrap().source.stop();
        self.hub.stop_recording();
        if let Some(s) = &self.sync {
            s.stop();
        }
    }
}

/// Windows compares paths case-insensitively.
fn path_key(p: &Path) -> String {
    let s = p.to_string_lossy().into_owned();
    if cfg!(windows) { s.to_lowercase() } else { s }
}
