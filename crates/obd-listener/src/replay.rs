//! Plays a recording with pause, speed and seek.
//!
//! Values carry the recording's own timestamps, so charts show the recorded time window at any replay speed.
//! A seek clears the dashboard and replays the PREROLL seconds before the target instantly. That restores every
//! gauge and the derived channels (O2 activity, fuel rate...) as they were at that moment. Browsers fetch the
//! chart history with `history()`.

use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex, OnceLock};
use std::time::Duration;

use obdl_core::recording::{load_abs, Event};
use obdl_core::{py, Value};
use serde_json::{json, Map, Value as J};

use crate::hub::{now, Hub};

const PREROLL: f64 = 90.0;
const OVERVIEW_BUCKETS: usize = 600;

struct Ctl {
    speed: f64,
    paused: bool,
    ended: bool,
    seek_to: Option<f64>,
    anchor_pos: f64,
    anchor_wall: f64,
    epoch: u64,
}

impl Ctl {
    fn now_pos(&self) -> f64 {
        if self.paused || self.ended {
            self.anchor_pos
        } else {
            self.anchor_pos + (now() - self.anchor_wall) * self.speed
        }
    }
}

pub struct Loaded {
    pub t0: f64,
    pub ev: Vec<Event>,
    pub times: Vec<f64>,
    pub dur: f64,
    pub overview: J,
}

pub struct Replay {
    pub path: PathBuf,
    hub: Arc<Hub>,
    ctl: Mutex<Ctl>,
    stop: AtomicBool,
    pub data: OnceLock<Loaded>,
    looping: bool,
}

fn clamp_speed(s: f64) -> f64 {
    if s.is_nan() {
        return 0.1;
    }
    s.clamp(0.1, 20.0)
}

impl Replay {
    pub fn new(hub: Arc<Hub>, path: PathBuf, speed: f64) -> Arc<Replay> {
        Arc::new(Replay {
            path,
            hub,
            ctl: Mutex::new(Ctl {
                speed: clamp_speed(speed),
                paused: false,
                ended: false,
                seek_to: Some(0.0),
                anchor_pos: 0.0,
                anchor_wall: now(),
                epoch: 0,
            }),
            stop: AtomicBool::new(false),
            data: OnceLock::new(),
            looping: false,
        })
    }

    fn name(&self) -> String {
        self.path.file_name().map(|s| s.to_string_lossy().into_owned()).unwrap_or_default()
    }

    pub fn label(&self) -> String {
        format!("replay:{}", self.name())
    }

    fn ctl(&self) -> std::sync::MutexGuard<'_, Ctl> {
        self.ctl.lock().unwrap_or_else(|e| e.into_inner())
    }

    pub fn position(&self) -> f64 {
        self.ctl().now_pos()
    }

    pub fn epoch(&self) -> u64 {
        self.ctl().epoch
    }

    fn dur(&self) -> f64 {
        self.data.get().map(|d| d.dur).unwrap_or(0.0)
    }

    pub fn set_speed(&self, speed: f64) {
        {
            let mut c = self.ctl();
            c.anchor_pos = c.now_pos();
            c.anchor_wall = now();
            c.speed = clamp_speed(speed);
        }
        self.status(None);
    }

    pub fn set_paused(&self, paused: bool) {
        {
            let mut c = self.ctl();
            if !paused && c.ended {
                c.seek_to = Some(0.0); // play after the end starts over
            }
            c.anchor_pos = c.now_pos();
            c.anchor_wall = now();
            c.paused = paused;
        }
        self.status(None);
    }

    pub fn seek(&self, pos: f64) {
        let dur = self.dur();
        let hi = if dur != 0.0 { dur } else { pos };
        self.ctl().seek_to = Some(0f64.max(pos.min(hi)));
    }

    /// `{channel: [[unix time, value], ...]}` for recording seconds (to - span, to].
    pub fn history(&self, to: f64, span: f64, chans: Option<&[String]>) -> J {
        let mut out = Map::new();
        let Some(d) = self.data.get() else { return J::Object(out) };
        let a = d.times.partition_point(|t| *t <= to - span);
        let b = d.times.partition_point(|t| *t <= to);
        for e in &d.ev[a..b.max(a)] {
            if chans.is_none_or(|c| c.iter().any(|x| *x == e.ch)) {
                let row = json!([py::round(d.t0 + e.t, 3), e.v.to_json()]);
                match out.get_mut(&e.ch) {
                    Some(J::Array(v)) => v.push(row),
                    _ => {
                        out.insert(e.ch.clone(), J::Array(vec![row]));
                    }
                }
            }
        }
        J::Object(out)
    }

    fn status(&self, detail: Option<String>) {
        let (t0, dur) = self.data.get().map(|d| (d.t0, d.dur)).unwrap_or((0.0, 0.0));
        let (pos, speed, paused, ended, epoch) = {
            let c = self.ctl();
            (py::round(c.now_pos(), 2), c.speed, c.paused, c.ended, c.epoch)
        };
        let st = json!({"name": self.name(), "dur": py::round(dur, 2), "pos": pos, "speed": speed, "paused": paused,
                        "ended": ended, "epoch": epoch, "t0": t0, "wall": t0 > 1e9});
        let detail = detail.unwrap_or_else(|| {
            format!(
                "{}:{:02} / {}:{:02} · {}x{}{}",
                (pos / 60.0).floor() as i64,
                (pos % 60.0) as i64,
                (dur / 60.0).floor() as i64,
                (dur % 60.0) as i64,
                fmt_g(speed),
                if paused { " · paused" } else { "" },
                if ended { " · end" } else { "" }
            )
        });
        self.hub.set_status(json!({"state": "replay", "source": self.label(), "replay": st, "detail": detail}));
    }

    fn build_overview(t0: f64, dur: f64, ev: &[Event], name: &str) -> J {
        let n = OVERVIEW_BUCKETS;
        let span = dur.max(1e-6);
        let names = ["speed", "rpm"];
        let mut series: Vec<Vec<Option<Value>>> = vec![vec![None; n]; 2];
        let mut marks = Vec::new();
        for e in ev {
            if e.ch == "mark" {
                marks.push(py::round(e.t, 2));
            } else if let Some(ci) = names.iter().position(|c| *c == e.ch) {
                if e.v.is_number() {
                    let k = ((e.t / span * n as f64) as i64).clamp(0, n as i64 - 1) as usize;
                    let cur = &mut series[ci][k];
                    if cur.as_ref().is_none_or(|x| e.v.cmp_num(x) == Some(std::cmp::Ordering::Greater)) {
                        *cur = Some(e.v.clone());
                    }
                }
            }
        }
        let fill = 1.max((15.0 / span * n as f64) as i64) as usize;
        for vals in series.iter_mut() {
            let mut last: Option<Value> = None;
            let mut gap = 0;
            for v in vals.iter_mut() {
                match v {
                    None => {
                        gap += 1;
                        if last.is_some() && gap <= fill {
                            *v = last.clone();
                        }
                    }
                    Some(x) => {
                        last = Some(x.clone());
                        gap = 0;
                    }
                }
            }
        }
        let mut chans: Vec<&str> = ev.iter().map(|e| e.ch.as_str()).collect();
        chans.sort();
        chans.dedup();
        let mut ser = Map::new();
        for (ci, c) in names.iter().enumerate() {
            ser.insert(c.to_string(), J::Array(series[ci].iter().map(|v| v.as_ref().map(Value::to_json).unwrap_or(J::Null)).collect()));
        }
        json!({"name": name, "dur": py::round(dur, 2), "t0": t0, "wall": t0 > 1e9, "buckets": n, "marks": marks,
               "series": ser, "channels": chans})
    }

    /// Reset the dashboard to the state at pos; returns the index of the next event to play.
    fn jump(&self, d: &Loaded, pos: f64) -> usize {
        self.hub.reset();
        {
            let mut c = self.ctl();
            c.epoch += 1;
            c.ended = false;
            c.anchor_pos = pos;
            c.anchor_wall = now();
        }
        // the new epoch goes out before the pre-roll values, so clients clear first and keep what follows
        self.status(None);
        let a = d.times.partition_point(|t| *t < pos - PREROLL);
        let b = d.times.partition_point(|t| *t <= pos);
        for e in &d.ev[a..b.max(a)] {
            self.hub.publish(vec![(e.ch.clone(), e.v.clone())], Some(d.t0 + e.t), Some(e.t));
        }
        self.ctl().anchor_wall = now(); // don't count the pre-roll time as playback
        b
    }

    pub fn start(self: &Arc<Self>) {
        let me = self.clone();
        std::thread::Builder::new().name("replay".into()).spawn(move || me.run()).ok();
    }

    fn run(&self) {
        let (t0, ev) = match load_abs(&self.path) {
            Ok(x) => x,
            Err(e) => {
                self.hub.set_status(json!({"state": "error", "source": self.label(),
                                           "detail": format!("ValueError({:?})", e.0).chars().take(200).collect::<String>()}));
                return;
            }
        };
        let times: Vec<f64> = ev.iter().map(|e| e.t).collect();
        let dur = ev.last().map(|e| e.t).unwrap_or(0.0);
        let overview = Self::build_overview(t0, dur, &ev, &self.name());
        let mut chans: Vec<&str> = ev.iter().map(|e| e.ch.as_str()).collect();
        chans.sort();
        chans.dedup();
        let supported = json!(chans);
        let _ = self.data.set(Loaded { t0, ev, times, dur, overview });
        let d = self.data.get().unwrap();
        self.hub.set_status(json!({"state": "replay", "source": self.label(), "protocol": "recording", "supported": supported}));
        let mut i = 0usize;
        let mut last_status = 0.0;
        while !self.stop.load(Ordering::Relaxed) {
            let target = self.ctl().seek_to.take();
            if let Some(t) = target {
                i = self.jump(d, t);
            }
            let (paused, ended) = {
                let c = self.ctl();
                (c.paused, c.ended)
            };
            if paused || ended {
                std::thread::sleep(Duration::from_millis(50));
                continue;
            }
            let pos = self.position();
            // publish event by event so derived channels see each sample at its recorded time
            while i < d.ev.len() && d.ev[i].t <= pos {
                let e = &d.ev[i];
                self.hub.publish(vec![(e.ch.clone(), e.v.clone())], Some(d.t0 + e.t), Some(e.t));
                i += 1;
            }
            if i >= d.ev.len() {
                if self.looping {
                    self.seek(0.0);
                } else {
                    {
                        let mut c = self.ctl();
                        c.anchor_pos = d.dur;
                        c.ended = true;
                    }
                    self.status(None);
                }
                continue;
            }
            if now() - last_status > 0.25 {
                last_status = now();
                self.status(None);
            }
            std::thread::sleep(Duration::from_millis(20));
        }
    }

    pub fn stop(&self) {
        self.stop.store(true, Ordering::Relaxed);
    }
}

/// Python `format(x, "g")` for the replay speed.
fn fmt_g(x: f64) -> String {
    let s = format!("{:.6}", x);
    let s = s.trim_end_matches('0').trim_end_matches('.');
    // 6 significant digits, as "g" does for values in the replay's 0.1..20 range
    let digits = s.chars().filter(|c| c.is_ascii_digit()).count();
    if digits > 6 {
        let lead = s.split('.').next().map(|i| i.trim_start_matches('-').len()).unwrap_or(1);
        let dec = 6usize.saturating_sub(lead);
        let r = format!("{:.*}", dec, x);
        return r.trim_end_matches('0').trim_end_matches('.').to_string();
    }
    s.to_string()
}
