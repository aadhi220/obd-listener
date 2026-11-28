//! Drive summaries and the car-health report, computed from recordings.
//!
//! Used by the dashboard's Drives and Health pages. Summaries are cached per file (keyed on size and modification
//! time) in `<data>/cache/drives.json`, so the Drives page stays quick.

use std::collections::{BTreeMap, HashMap};
use std::fs;
use std::path::{Path, PathBuf};
use std::sync::Mutex;

use serde_json::{json, Map, Value as J};

use crate::py;
use crate::recording::{load_abs, LoadError};
use crate::value::Value;

/// Values outside these ranges are transmission glitches in older recordings.
const PLAUS: &[(&str, f64, f64)] = &[
    ("stft", -40.0, 40.0), ("ltft", -40.0, 40.0), ("voltage", 8.0, 16.0), ("speed", 0.0, 160.0),
    ("rpm", 0.0, 7000.0), ("map", 10.0, 105.0), ("coolant", -20.0, 120.0), ("o2_b1s1", 0.0, 1.3),
    ("timing", -30.0, 60.0), ("throttle", 0.0, 100.0),
];
/// An upstream O2 sensor that moves less than this in 10 s is not switching.
pub const DEAD_SWING: f64 = 0.08;
pub const CACHE_VERSION: i64 = 5;

pub type Samples = Vec<(f64, Value)>;

/// Samples per channel, channels in first-seen order.
#[derive(Default, Debug)]
pub struct Series {
    map: HashMap<String, Samples>,
    order: Vec<String>,
}

impl Series {
    pub fn get(&self, c: &str) -> &[(f64, Value)] {
        self.map.get(c).map(Vec::as_slice).unwrap_or(&[])
    }

    fn push(&mut self, c: &str, t: f64, v: Value) {
        match self.map.get_mut(c) {
            Some(s) => s.push((t, v)),
            None => {
                self.order.push(c.to_string());
                self.map.insert(c.to_string(), vec![(t, v)]);
            }
        }
    }

    pub fn channels(&self) -> impl Iterator<Item = &str> {
        self.order.iter().map(String::as_str)
    }

    /// Last value of channel c at or before t.
    pub fn at(&self, c: &str, t: f64) -> Option<&Value> {
        let arr = self.get(c);
        let i = arr.partition_point(|(x, _)| *x <= t);
        if i > 0 {
            Some(&arr[i - 1].1)
        } else {
            None
        }
    }
}

pub struct Loaded {
    pub t0: f64,
    pub dur: f64,
    pub s: Series,
}

/// `(start, duration, samples)` with implausible samples dropped.
pub fn load(path: &Path) -> Result<Loaded, LoadError> {
    let (t0, ev) = load_abs(path)?;
    let dur = ev.last().map(|e| e.t).unwrap_or(0.0);
    let mut s = Series::default();
    for e in ev {
        if let Value::Float(f) = e.v {
            if let Some((_, lo, hi)) = PLAUS.iter().find(|(c, _, _)| *c == e.ch) {
                if !(*lo <= f && f <= *hi) {
                    continue;
                }
            }
        }
        s.push(&e.ch, e.t, e.v);
    }
    Ok(Loaded { t0, dur, s })
}

/// The fuel-system state class of a fuel_status value.
pub fn fuel_key(v: Option<&Value>) -> &'static str {
    let s = match v {
        Some(v) if v.truthy() => v.py_str(),
        _ => String::new(),
    };
    if s.contains("fault") {
        "fault"
    } else if s.starts_with("closed") {
        "closed"
    } else if s.contains("load") || s.contains("decel") {
        "loaddecel"
    } else if s.contains("cold") {
        "cold"
    } else {
        "other"
    }
}

fn jv(v: &Value) -> J {
    v.to_json()
}

fn jf(x: f64) -> J {
    serde_json::Number::from_f64(x).map(J::Number).unwrap_or(J::Null)
}

fn jopt(x: Option<&Value>) -> J {
    x.map(jv).unwrap_or(J::Null)
}

/// Samples of each channel in [a, b] seconds, times relative to a.
pub fn window(s: &Series, a: f64, b: f64, chans: &[&str]) -> J {
    let mut out = Map::new();
    for c in chans {
        let rows: Vec<J> = s
            .get(c)
            .iter()
            .filter(|(t, _)| a <= *t && *t <= b)
            .map(|(t, v)| json!([jf(py::round(t - a, 2)), jv(&v.round(3))]))
            .collect();
        out.insert(c.to_string(), J::Array(rows));
    }
    J::Object(out)
}

/// `[[start, end, kind]]` of the fuel-system state between a and b, times relative to a.
pub fn fuel_spans(s: &Series, a: f64, b: f64) -> J {
    let mut out = Vec::new();
    let mut cur: Option<&str> = None;
    let mut start = a;
    for (t, v) in s.get("fuel_status") {
        if *t < a {
            cur = Some(fuel_key(Some(v)));
            continue;
        }
        if *t > b {
            break;
        }
        let k = fuel_key(Some(v));
        if Some(k) != cur {
            if let Some(c) = cur {
                out.push(json!([jf(py::round(start - a, 1)), jf(py::round(t - a, 1)), c]));
            }
            cur = Some(k);
            start = *t;
        }
    }
    if let Some(c) = cur {
        out.push(json!([jf(py::round(start - a, 1)), jf(py::round(b - a, 1)), c]));
    }
    J::Array(out)
}

/// One warm, running 10 s window: (start, O2 swing, speed).
#[derive(Clone, Copy, Debug)]
pub struct O2Window {
    pub start: f64,
    pub swing: f64,
    pub speed: f64,
}

fn truthy_num(v: Option<&Value>) -> Option<f64> {
    v.filter(|v| v.truthy()).and_then(Value::num)
}

pub fn o2_windows(s: &Series, dur: f64) -> Vec<O2Window> {
    let o2 = s.get("o2_b1s1");
    let mut out = Vec::new();
    let mut w = 0.0;
    let mut i = 0;
    while w + 10.0 <= dur && !o2.is_empty() {
        while i < o2.len() && o2[i].0 < w {
            i += 1;
        }
        let mut j = i;
        let mut vals: Vec<f64> = Vec::new();
        while j < o2.len() && o2[j].0 < w + 10.0 {
            if let Some(x) = o2[j].1.num() {
                vals.push(x);
            }
            j += 1;
        }
        let rpm = truthy_num(s.at("rpm", w + 5.0));
        let cool = truthy_num(s.at("coolant", w + 5.0));
        if vals.len() >= 3 && rpm.is_some_and(|r| r > 450.0) && cool.is_some_and(|c| c >= 75.0) {
            let mx = vals.iter().copied().fold(f64::NEG_INFINITY, max_first);
            let mn = vals.iter().copied().fold(f64::INFINITY, min_first);
            let speed = truthy_num(s.at("speed", w + 5.0)).unwrap_or(0.0);
            out.push(O2Window { start: w, swing: mx - mn, speed });
        }
        w += 10.0;
    }
    out
}

fn max_first(a: f64, b: f64) -> f64 {
    if b > a {
        b
    } else {
        a
    }
}

fn min_first(a: f64, b: f64) -> f64 {
    if b < a {
        b
    } else {
        a
    }
}

/// Times where the engine went from running to 0 rpm while the recording carried on (ignition still on).
/// An engine switched off to clear trouble codes looks the same, so a stop followed by a code clear within
/// two minutes is not counted.
pub fn stalls(s: &Series, dur: f64) -> Vec<f64> {
    let clears: Vec<f64> = code_clears(s).iter().map(|c| c.t).collect();
    let rpm = s.get("rpm");
    rpm.windows(2)
        .filter_map(|w| {
            let (x, y) = (&w[0], &w[1]);
            let (xv, yv) = (x.1.num()?, y.1.num()?);
            (xv > 350.0 && yv < 50.0 && dur - y.0 > 4.0 && y.0 - x.0 < 5.0).then_some(y.0)
        })
        .filter(|t| !clears.iter().any(|c| *c >= *t && *c - *t <= CLEAR_AFTER_STOP))
        .collect()
}

/// A stop this long before a code clear is the engine being switched off to clear the codes.
const CLEAR_AFTER_STOP: f64 = 120.0;

/// Check-engine light and stored-code count from a monitor status reading (PID 01, hex text).
fn monitor_state(v: &Value) -> Option<(bool, u8)> {
    let Value::Text(t) = v else { return None };
    if t.len() < 8 || !t.chars().take(8).all(|c| c.is_ascii_hexdigit()) {
        return None;
    }
    let a = u8::from_str_radix(&t[..2], 16).ok()?;
    Some((a & 0x80 != 0, a & 0x7F))
}

/// One clearing of the trouble codes found in a recording.
#[derive(Debug, Clone, PartialEq)]
pub struct Clear {
    /// seconds from the start of the recording
    pub t: f64,
    /// stored and pending codes that were cleared (known when an app cleared them and logged it)
    pub codes: Vec<String>,
    pub pending: Vec<String>,
    /// codes reported just before (from the monitor status), when the clear was recognised from it
    pub count_before: Option<u8>,
    /// "head unit", "phone", "PC" for clears made from this app; None when recognised from the car's status
    pub by: Option<String>,
}

fn split_codes(s: &str) -> Vec<String> {
    s.split_whitespace().map(str::to_string).collect()
}

/// Trouble-code clears in a recording, from any tool:
/// - rows this app writes when it clears codes (`dtc_clear`, with the codes and the device);
/// - otherwise, the car's own monitor status: the stored-code count drops from at least one to zero with the
///   check-engine light off, and the next reading agrees (a single corrupted reading is not a clear).
///
/// The same clear seen both ways is reported once, with the app's details.
pub fn code_clears(s: &Series) -> Vec<Clear> {
    let mut out: Vec<Clear> = Vec::new();
    for (t, v) in s.get("dtc_clear") {
        let text = v.py_str();
        let field = |k: &str| {
            text.split(';').find_map(|p| p.strip_prefix(&format!("{k}="))).unwrap_or("").trim().to_string()
        };
        let by = field("by");
        out.push(Clear { t: *t, codes: split_codes(&field("codes")), pending: split_codes(&field("pending")),
                         count_before: None, by: Some(if by.is_empty() { "this app".into() } else { by }) });
    }
    let states: Vec<(f64, (bool, u8))> = s.get("monitor").iter().filter_map(|(t, v)| Some((*t, monitor_state(v)?))).collect();
    let mut last: Option<(bool, u8)> = None;
    for (i, (t, st)) in states.iter().enumerate() {
        let confirmed = states.get(i + 1).is_some_and(|(_, n)| n == st);
        if let Some((_, count)) = last {
            if count > 0 && st.1 == 0 && !st.0 && confirmed && !out.iter().any(|c| (c.t - t).abs() <= CLEAR_AFTER_STOP) {
                out.push(Clear { t: *t, codes: vec![], pending: vec![], count_before: Some(count), by: None });
            }
        }
        if confirmed || last.is_none() {
            last = Some(*st);
        }
    }
    out.sort_by(|a, b| a.t.total_cmp(&b.t));
    out
}

/// The monitor state a recording starts and ends with (for clears made between two recordings).
fn first_last_state(s: &Series) -> (Option<(bool, u8)>, Option<(bool, u8)>) {
    let mut it = s.get("monitor").iter().filter_map(|(_, v)| monitor_state(v));
    let first = it.next();
    let last = it.last().or(first);
    (first, last)
}

/// JSON for one clear; `when` uses the wall clock when the recording has one.
pub fn clear_json(c: &Clear, t0: f64) -> J {
    json!({
        "t": jf(py::round(c.t, 1)),
        "when": if has_wall_clock(t0) { J::String(fmt_local(t0 + c.t, "%d %b %Y %H:%M:%S")) } else { J::Null },
        "at": if has_wall_clock(t0) { jf(t0 + c.t) } else { J::Null },
        "codes": c.codes, "pending": c.pending,
        "count_before": c.count_before.map(J::from).unwrap_or(J::Null),
        "by": c.by.clone().map(J::String).unwrap_or(J::Null),
    })
}

pub fn has_wall_clock(t0: f64) -> bool {
    t0 > 1e9
}

/// Seconds spent in each fuel state, states in first-seen order.
fn fuel_share(s: &Series) -> Vec<(&'static str, f64)> {
    let fs = s.get("fuel_status");
    let mut share: Vec<(&'static str, f64)> = Vec::new();
    for w in fs.windows(2) {
        let k = fuel_key(Some(&w[0].1));
        let d = w[1].0 - w[0].0;
        match share.iter_mut().find(|(n, _)| *n == k) {
            Some((_, x)) => *x += d,
            None => share.push((k, 0.0 + d)),
        }
    }
    share
}

fn share_of(share: &[(&str, f64)], k: &str) -> f64 {
    share.iter().find(|(n, _)| *n == k).map(|(_, x)| *x).unwrap_or(0.0)
}

fn km(s: &Series) -> f64 {
    let spd = s.get("speed");
    py::sum(spd.windows(2).filter(|w| w[1].0 - w[0].0 < 10.0).map(|w| (w[1].0 - w[0].0) * w[0].1.num().unwrap_or(0.0) / 3600.0))
}

fn mil_on(s: &Series) -> bool {
    s.get("monitor").iter().any(|(_, v)| match v {
        Value::Text(t) if t.chars().count() >= 2 => {
            let two: String = t.chars().take(2).collect();
            two.chars().all(|c| c.is_ascii_hexdigit()) && u8::from_str_radix(&two, 16).is_ok_and(|b| b & 0x80 != 0)
        }
        _ => false,
    })
}

/// `max()` of values (the first maximal one), `default` when empty.
fn max_value<'a>(it: impl Iterator<Item = &'a Value>) -> Option<&'a Value> {
    let mut best: Option<&Value> = None;
    for v in it {
        match best {
            None => best = Some(v),
            Some(b) if v.cmp_num(b) == Some(std::cmp::Ordering::Greater) => best = Some(v),
            _ => {}
        }
    }
    best
}

fn min_value<'a>(it: impl Iterator<Item = &'a Value>) -> Option<&'a Value> {
    let mut best: Option<&Value> = None;
    for v in it {
        match best {
            None => best = Some(v),
            Some(b) if v.cmp_num(b) == Some(std::cmp::Ordering::Less) => best = Some(v),
            _ => {}
        }
    }
    best
}

fn pct_dead(ws: &[O2Window]) -> J {
    if ws.is_empty() {
        J::Null
    } else {
        J::from(py::round0(100.0 * ws.iter().filter(|w| w.swing < DEAD_SWING).count() as f64 / ws.len() as f64))
    }
}

// ------------------------------------------------------------------------------------------- per drive
pub fn summarize(path: &Path) -> Result<Map<String, J>, LoadError> {
    let Loaded { t0, dur, s } = load(path)?;
    let share = fuel_share(&s);
    let tot = py::sum(share.iter().map(|(_, x)| *x));
    let spd = s.get("speed");
    let ws = o2_windows(&s, dur);
    let cool: Vec<&Value> = s.get("coolant").iter().map(|(_, v)| v).filter(|v| v.is_number()).collect();
    let rpm: Vec<&Value> = s.get("rpm").iter().map(|(_, v)| v).filter(|v| v.is_number()).collect();
    let mut channels: Vec<&str> = s.channels().filter(|c| *c != "mark" && *c != "dtc_clear").collect();
    channels.sort();
    let mut m = Map::new();
    m.insert("start".into(), if has_wall_clock(t0) { jf(t0) } else { J::Null });
    m.insert("dur".into(), jf(py::round(dur, 1)));
    m.insert("km".into(), jf(py::round(km(&s), 2)));
    m.insert("max_speed".into(), jv(&max_value(spd.iter().map(|(_, v)| v)).cloned().unwrap_or(Value::Int(0)).round0()));
    m.insert("max_rpm".into(), jv(&max_value(rpm.iter().copied()).cloned().unwrap_or(Value::Int(0)).round0()));
    m.insert("coolant_max".into(), max_value(cool.iter().copied()).map(|v| jv(&v.round0())).unwrap_or(J::Null));
    let pct = |k: &str| if tot != 0.0 { J::from(py::round0(100.0 * share_of(&share, k) / tot)) } else { J::Null };
    m.insert("fault".into(), pct("fault"));
    m.insert("closed".into(), pct("closed"));
    m.insert("o2_dead".into(), pct_dead(&ws));
    m.insert("warm_min".into(), jf(py::round(ws.len() as f64 * 10.0 / 60.0, 1)));
    m.insert("mil".into(), J::Bool(mil_on(&s)));
    m.insert("marks".into(), J::from(s.get("mark").len()));
    m.insert("stalls".into(), J::from(stalls(&s, dur).len()));
    m.insert("clears".into(), J::Array(code_clears(&s).iter().map(|c| clear_json(c, t0)).collect()));
    m.insert("channels".into(), json!(channels));
    Ok(m)
}

/// Fill gaps under `fill` buckets with the last value, so slowly sampled channels draw as lines.
fn carry(vals: &mut [Option<Value>], fill: usize) {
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

fn opt_list(vals: &[Option<Value>]) -> J {
    J::Array(vals.iter().map(|v| jopt(v.as_ref())).collect())
}

/// Bucket index of time t.
fn bucket(t: f64, span: f64, n: usize) -> usize {
    ((t / span * n as f64) as i64).clamp(0, n as i64 - 1) as usize
}

/// Detail for one drive: bucketed speed, rpm and O2, the fuel-state strip, marks and stalls.
pub fn overview(path: &Path, buckets: usize) -> Result<J, LoadError> {
    let Loaded { t0, dur, s } = load(path)?;
    let span = dur.max(1e-6);
    let names = ["speed", "rpm", "o2_b1s1", "coolant", "stft"];
    let mut series: Vec<Vec<Option<Value>>> = vec![vec![None; buckets]; names.len()];
    let mut lo: Vec<Option<Value>> = vec![None; buckets];
    for (ci, c) in names.iter().enumerate() {
        for (t, v) in s.get(c) {
            if !v.is_number() {
                continue;
            }
            let k = bucket(*t, span, buckets);
            let cur = &mut series[ci][k];
            if cur.as_ref().is_none_or(|x| v.cmp_num(x) == Some(std::cmp::Ordering::Greater)) {
                *cur = Some(v.clone());
            }
            if *c == "o2_b1s1" {
                let cur = &mut lo[k];
                if cur.as_ref().is_none_or(|x| v.cmp_num(x) == Some(std::cmp::Ordering::Less)) {
                    *cur = Some(v.clone());
                }
            }
        }
    }
    let fill = 1.max((15.0 / span * buckets as f64) as i64) as usize;
    for vals in series.iter_mut() {
        carry(vals, fill);
    }
    carry(&mut lo, fill);
    let mut ser = Map::new();
    for (ci, c) in names.iter().enumerate() {
        ser.insert(c.to_string(), opt_list(&series[ci]));
    }
    Ok(json!({
        "t0": jf(t0), "wall": has_wall_clock(t0), "dur": jf(py::round(dur, 1)), "buckets": buckets, "series": ser,
        "o2_low": opt_list(&lo), "fuel": fuel_spans(&s, 0.0, dur),
        "marks": s.get("mark").iter().map(|(t, _)| jf(py::round(*t, 1))).collect::<Vec<_>>(),
        "stalls": stalls(&s, dur).iter().map(|t| jf(py::round(*t, 1))).collect::<Vec<_>>(),
        "clears": code_clears(&s).iter().map(|c| clear_json(c, t0)).collect::<Vec<_>>(),
    }))
}

/// File size and `st_mtime`, as the drive list shows them.
pub fn stat(p: &Path) -> std::io::Result<(u64, f64)> {
    let m = fs::metadata(p)?;
    Ok((m.len(), py::mtime(m.modified()?)))
}

/// Summaries of every recording, cached on disk and refreshed when a file changes.
pub struct DriveIndex {
    file: PathBuf,
    cache: Mutex<Map<String, J>>,
}

impl DriveIndex {
    pub fn new(cache_file: PathBuf) -> DriveIndex {
        let cache = fs::read_to_string(&cache_file)
            .ok()
            .and_then(|t| serde_json::from_str::<J>(&t).ok())
            .and_then(|d| {
                if d.get("version") == Some(&J::from(CACHE_VERSION)) {
                    d.get("drives").and_then(J::as_object).cloned()
                } else {
                    None
                }
            })
            .unwrap_or_default();
        DriveIndex { file: cache_file, cache: Mutex::new(cache) }
    }

    /// `files`: (listed name, path), newest first.
    pub fn summaries(&self, files: &[(String, PathBuf)]) -> Vec<J> {
        let mut out = Vec::new();
        let mut changed = false;
        let mut cache = self.cache.lock().unwrap();
        for (name, p) in files {
            let Ok((size, mtime)) = stat(p) else { continue };
            let key = format!("{}:{}", size, mtime.trunc() as i64);
            let fresh = cache.get(name).filter(|h| h.get("key").and_then(J::as_str) == Some(key.as_str())).cloned();
            let hit = match fresh {
                Some(h) => h,
                None => {
                    let mut h = Map::new();
                    h.insert("key".into(), J::String(key));
                    match summarize(p) {
                        Ok(m) => h.extend(m),
                        Err(e) => {
                            h.insert("error".into(), J::String(e.0.chars().take(120).collect()));
                        }
                    }
                    let h = J::Object(h);
                    cache.insert(name.clone(), h.clone());
                    changed = true;
                    h
                }
            };
            let mut row = Map::new();
            row.insert("name".into(), J::String(name.clone()));
            row.insert("size".into(), J::from(size));
            row.insert("mtime".into(), jf(mtime));
            if let Some(h) = hit.as_object() {
                for (k, v) in h {
                    if k != "key" {
                        row.insert(k.clone(), v.clone());
                    }
                }
            }
            out.push(J::Object(row));
        }
        let gone: Vec<String> = cache.keys().filter(|k| !files.iter().any(|(n, _)| n == *k)).cloned().collect();
        for n in &gone {
            cache.shift_remove(n);
        }
        if changed || !gone.is_empty() {
            if let Some(dir) = self.file.parent() {
                let _ = fs::create_dir_all(dir);
            }
            let body = json!({"version": CACHE_VERSION, "drives": J::Object(cache.clone())});
            let _ = fs::write(&self.file, serde_json::to_string(&body).unwrap_or_default());
        }
        out
    }
}

// ------------------------------------------------------------------------------------------- health report
fn fmt_local(t: f64, f: &str) -> String {
    py::from_timestamp(t).format(f).to_string()
}

fn file_stem(p: &Path) -> String {
    p.file_stem().map(|s| s.to_string_lossy().into_owned()).unwrap_or_default()
}

fn file_name(p: &Path) -> String {
    p.file_name().map(|s| s.to_string_lossy().into_owned()).unwrap_or_default()
}

struct Idle {
    rpm: Value,
    map: Option<Value>,
    timing: Option<Value>,
}

/// Everything the Health page and the mechanic report show.
///
/// `files`: drives with real timestamps (head-unit, dashboard recordings). `history`: extra logs (Car Scanner
/// exports) that only count towards the O2-health-by-day trend.
pub fn health(files: &[PathBuf], history: &[PathBuf]) -> J {
    let mut files: Vec<PathBuf> = files.to_vec();
    files.sort_by_key(|p| file_name(p));
    let mut by_day: BTreeMap<String, (usize, usize)> = BTreeMap::new();
    let mut loaded: Vec<(PathBuf, Loaded)> = Vec::new();
    for p in history.iter().chain(files.iter()) {
        let Ok(l) = load(p) else { continue };
        let ws = o2_windows(&l.s, l.dur);
        if !ws.is_empty() {
            let day = if has_wall_clock(l.t0) {
                fmt_local(l.t0, "%Y-%m-%d")
            } else {
                let mt = stat(p).map(|(_, m)| m).unwrap_or(0.0);
                fmt_local(mt, "%Y-%m-%d")
            };
            let e = by_day.entry(day).or_default();
            e.0 += ws.iter().filter(|w| w.swing < DEAD_SWING).count();
            e.1 += ws.len();
        }
        if files.contains(p) {
            loaded.push((p.clone(), l));
        }
    }
    let trend: Vec<J> = by_day
        .iter()
        .filter(|(_, (_, n))| *n >= 12)
        .map(|(d, (x, n))| {
            json!({"day": d, "dead": jf(py::round(100.0 * *x as f64 / *n as f64, 1)),
                   "minutes": jf(py::round(*n as f64 * 10.0 / 60.0, 1))})
        })
        .collect();

    let mut drives = Vec::new();
    let mut idle: HashMap<&str, Vec<Idle>> = HashMap::new();
    let mut dips = Vec::new();
    let mut stall_list = Vec::new();
    let mut mil = false;
    let mut o2_all: Vec<O2Window> = Vec::new();
    let mut closed_stft: Vec<Value> = Vec::new();
    let mut ltft: Vec<Value> = Vec::new();
    // (score, index into loaded)
    let mut best_o2: Option<(f64, usize)> = None;
    // (index, t, coolant at t)
    let mut first_stall: Option<(usize, f64, Option<Value>)> = None;
    let mut clears_all: Vec<J> = Vec::new();
    // the monitor state the previous recording ended with, to spot codes cleared between two recordings
    let mut prev_state: Option<(bool, u8)> = None;

    for (idx, (p, l)) in loaded.iter().enumerate() {
        let (t0, dur, s) = (l.t0, l.dur, &l.s);
        let wall = has_wall_clock(t0);
        if wall {
            let (first_st, last_st) = first_last_state(s);
            if let (Some((_, before)), Some((mil, now))) = (prev_state, first_st) {
                if before > 0 && now == 0 && !mil {
                    let c = Clear { t: 0.0, codes: vec![], pending: vec![], count_before: Some(before), by: None };
                    let mut j = clear_json(&c, t0);
                    j["name"] = J::String(file_name(p));
                    j["between"] = J::Bool(true);
                    clears_all.push(j);
                }
            }
            for c in code_clears(s) {
                let mut j = clear_json(&c, t0);
                j["name"] = J::String(file_name(p));
                j["between"] = J::Bool(false);
                clears_all.push(j);
            }
            prev_state = last_st.or(prev_state);
        }
        let share = fuel_share(s);
        let mut tot = py::sum(share.iter().map(|(_, x)| *x));
        if tot == 0.0 {
            tot = 1.0;
        }
        let ws = o2_windows(s, dur);
        o2_all.extend(ws.iter().copied());
        let kmv = km(s);
        let mil_here = mil_on(s);
        mil = mil || mil_here;
        let fault = share_of(&share, "fault");
        let closed = share_of(&share, "closed");
        if dur >= 120.0 {
            let mut d = Map::new();
            d.insert("name".into(), J::String(file_name(p)));
            d.insert("start".into(), J::String(if wall { fmt_local(t0, "%d %b %H:%M") } else { file_stem(p) }));
            d.insert("min".into(), jf(py::round(dur / 60.0, 1)));
            d.insert("km".into(), jf(py::round(kmv, 1)));
            d.insert("fault".into(), J::from(py::round0(100.0 * fault / tot)));
            d.insert("closed".into(), J::from(py::round0(100.0 * closed / tot)));
            d.insert("dead".into(), pct_dead(&ws));
            d.insert("mil".into(), J::Bool(mil_here));
            drives.push(J::Object(d));
            // feature the drive that shows the problem best: both working and fault stretches, then most fault
            let score = fault / tot + if fault > 30.0 && closed > 30.0 { 2.0 } else { 0.0 };
            if !ws.is_empty() && dur >= 300.0 && best_o2.is_none_or(|(b, _)| score > b) {
                best_o2 = Some((score, idx));
            }
        }
        for (t, r) in s.get("rpm") {
            let sp = s.at("speed", *t);
            let ped = s.at("pedal_d", *t);
            let cool = s.at("coolant", *t);
            let rn = r.num().unwrap_or(0.0);
            let skip = sp.is_none()
                || sp.and_then(Value::num).is_some_and(|x| x > 0.0)
                || ped.and_then(Value::num).is_some_and(|x| x > 16.0)
                || rn < 300.0
                || !cool.is_some_and(Value::truthy)
                || cool.and_then(Value::num).is_some_and(|c| c < 75.0);
            if skip {
                continue;
            }
            let k = fuel_key(s.at("fuel_status", *t));
            if k == "fault" || k == "closed" {
                idle.entry(k).or_default().push(Idle {
                    rpm: r.clone(),
                    map: s.at("map", *t).cloned(),
                    timing: s.at("timing", *t).cloned(),
                });
            }
            if rn < 560.0 && wall {
                dips.push(json!({"when": fmt_local(t0 + t, "%d %b %H:%M:%S"), "rpm": jv(&r.round0()), "fuel": k,
                                 "coolant": jopt(cool)}));
            }
        }
        for t in stalls(s, dur) {
            let rpm = s.get("rpm");
            let mut prev: (f64, Option<&Value>) = (t, None);
            let mut found = false;
            for x in rpm.iter().filter(|x| x.0 < t) {
                if !found || x.0 > prev.0 {
                    prev = (x.0, Some(&x.1));
                    found = true;
                }
            }
            let cool = s.at("coolant", t).cloned();
            let when = if wall { fmt_local(t0 + t, "%d %b %H:%M:%S") } else { format!("{} +{}s", file_stem(p), py::fixed(t, 0)) };
            stall_list.push(json!({"name": file_name(p), "at": jf(py::round(t, 1)), "when": when,
                                   "coolant": jopt(cool.as_ref()), "speed": jopt(s.at("speed", t)),
                                   "fuel": fuel_key(s.at("fuel_status", prev.0))}));
            let cool_n = truthy_num(cool.as_ref()).unwrap_or(0.0);
            let take = match &first_stall {
                None => true,
                Some((_, _, fc)) => cool_n >= 75.0 && 75.0 > truthy_num(fc.as_ref()).unwrap_or(0.0),
            };
            if wall && take {
                first_stall = Some((idx, t, cool));
            }
        }
        for (t, v) in s.get("stft") {
            if fuel_key(s.at("fuel_status", *t)) == "closed" {
                closed_stft.push(v.clone());
            }
        }
        ltft.extend(s.get("ltft").iter().map(|(_, v)| v.clone()).filter(Value::is_number));
    }

    let idle_stats = |k: &str| -> J {
        let Some(rows) = idle.get(k).filter(|r| !r.is_empty()) else { return J::Null };
        let r: Vec<f64> = rows.iter().filter_map(|x| x.rpm.num()).collect();
        let maps: Vec<f64> = rows.iter().filter_map(|x| x.map.as_ref().and_then(Value::num)).collect();
        let tim: Vec<f64> = rows.iter().filter_map(|x| x.timing.as_ref().and_then(Value::num)).collect();
        let min_r = min_value(rows.iter().map(|x| &x.rpm)).cloned().unwrap_or(Value::Int(0));
        json!({"n": rows.len(), "rpm": py::round0(py::mean(&r)), "sd": py::round0(py::pstdev(&r)),
               "min": jv(&min_r.round0()),
               "map": if maps.is_empty() { J::Null } else { jf(py::round(py::mean(&maps), 1)) },
               "timing": if tim.is_empty() { J::Null } else { jf(py::round(py::mean(&tim), 1)) }})
    };
    let share_by = |sel: &dyn Fn(f64) -> bool| -> J {
        let xs: Vec<&O2Window> = o2_all.iter().filter(|w| sel(w.speed)).collect();
        if xs.is_empty() {
            J::Null
        } else {
            J::from(py::round0(100.0 * xs.iter().filter(|w| w.swing < DEAD_SWING).count() as f64 / xs.len() as f64))
        }
    };

    let mut o2drive = J::Null;
    let mut dip = J::Null;
    let mut stall = J::Null;
    if let Some((_, i)) = best_o2 {
        let (p, l) = &loaded[i];
        o2drive = json!({"name": file_name(p),
            "start": if has_wall_clock(l.t0) { fmt_local(l.t0, "%d %b %Y %H:%M:%S") } else { file_stem(p) },
            "dur": py::round0(l.dur), "series": window(&l.s, 0.0, l.dur, &["o2_b1s1", "speed"]),
            "fuel": fuel_spans(&l.s, 0.0, l.dur)});
    }
    // the latest moment the sensor dropped out: a switching 10 s window followed by a flat one
    let order: Vec<usize> = best_o2.map(|(_, i)| i).into_iter().chain((0..loaded.len()).rev()).collect();
    for i in order {
        let (p, l) = &loaded[i];
        let ws = o2_windows(&l.s, l.dur);
        let drop = ws.windows(2).find(|w| w[1].start - w[0].start <= 10.0 && w[0].swing >= 0.2 && w[1].swing < DEAD_SWING);
        if let Some(w) = drop {
            let a = if 0.0 >= w[1].start - 30.0 { 0.0 } else { w[1].start - 30.0 };
            let start = if has_wall_clock(l.t0) {
                fmt_local(l.t0 + a, "%d %b %H:%M:%S")
            } else {
                format!("{} +{}s", file_stem(p), py::fixed(a, 0))
            };
            dip = json!({"name": file_name(p), "start": start,
                         "series": window(&l.s, a, a + 60.0, &["o2_b1s1", "stft"]), "fuel": fuel_spans(&l.s, a, a + 60.0)});
            break;
        }
    }
    if let Some((i, t, _)) = &first_stall {
        let (p, l) = &loaded[*i];
        stall = json!({"name": file_name(p), "at": fmt_local(l.t0 + t, "%d %b %Y %H:%M:%S"), "pre": 60,
                       "series": window(&l.s, t - 60.0, t + 8.0, &["rpm", "map", "timing", "speed", "o2_b1s1"]),
                       "fuel": fuel_spans(&l.s, t - 60.0, t + 8.0)});
    }

    let mut srt = closed_stft;
    srt.sort_by(|a, b| a.cmp_num(b).unwrap_or(std::cmp::Ordering::Equal));
    let stft = if srt.is_empty() {
        J::Null
    } else {
        let nums: Vec<f64> = srt.iter().filter_map(Value::num).collect();
        let n = srt.len();
        json!({"mean": jf(py::round(py::mean(&nums), 1)), "p5": jv(&srt[n / 20].round(1)),
               "p95": jv(&srt[n - 1.max(n / 20)].round(1)), "n": n})
    };
    let ltft_j = if ltft.is_empty() {
        J::Null
    } else {
        let mx = max_value(ltft.iter().filter(|v| v.num().is_some_and(|x| x < 20.0))).or_else(|| max_value(ltft.iter()));
        json!({"min": jopt(min_value(ltft.iter())), "max": jopt(mx)})
    };
    let period_name = |p: Option<&PathBuf>| -> J {
        p.map(|p| {
            let s = file_stem(p);
            J::String(s.strip_prefix("drive-").map(str::to_string).unwrap_or(s))
        })
        .unwrap_or(J::Null)
    };
    let mut idle_j = Map::new();
    idle_j.insert("fault".into(), idle_stats("fault"));
    idle_j.insert("closed".into(), idle_stats("closed"));
    json!({
        "generated": chrono::Local::now().format("%d %b %Y %H:%M").to_string(),
        "period": {"first": period_name(files.first()), "last": period_name(files.last())},
        "health": trend, "drives": drives, "mil": mil,
        "idle": idle_j, "dips": dips, "stalls": stall_list, "clears": clears_all,
        "by": {"idle": share_by(&|s| s < 2.0), "slow": share_by(&|s| (2.0..30.0).contains(&s)),
               "mid": share_by(&|s| (30.0..60.0).contains(&s)), "fast": share_by(&|s| s >= 60.0)},
        "stft": stft, "ltft": ltft_j,
        "o2drive": o2drive, "dip": dip, "stall": stall,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    fn series(rows: &[(f64, &str, Value)]) -> Series {
        let mut s = Series::default();
        for (t, c, v) in rows {
            s.push(c, *t, v.clone());
        }
        s
    }
    fn mon(t: f64, hex: &str) -> (f64, &'static str, Value) {
        (t, "monitor", Value::text(hex))
    }
    fn rpm(t: f64, r: f64) -> (f64, &'static str, Value) {
        (t, "rpm", Value::Float(r))
    }

    #[test]
    fn clear_recognised_from_the_monitor_status() {
        let s = series(&[mon(0.0, "81076121"), mon(10.0, "81076121"), mon(20.0, "00076121"), mon(30.0, "00076121")]);
        let c = code_clears(&s);
        assert_eq!(c.len(), 1);
        assert_eq!((c[0].t, c[0].count_before, c[0].by.clone()), (20.0, Some(1), None));
    }

    #[test]
    fn single_corrupted_reading_is_not_a_clear() {
        let s = series(&[mon(0.0, "81076121"), mon(10.0, "00076121"), mon(20.0, "81076121"), mon(30.0, "81076121")]);
        assert!(code_clears(&s).is_empty());
    }

    #[test]
    fn self_tests_resetting_alone_is_not_a_clear() {
        // the heater monitor flipping back to incomplete with no codes stored happens without any clear
        let s = series(&[mon(0.0, "00076121"), mon(10.0, "00076161"), mon(20.0, "00076161")]);
        assert!(code_clears(&s).is_empty());
    }

    #[test]
    fn app_row_wins_over_the_status_change() {
        let s = series(&[
            mon(0.0, "81076121"), mon(10.0, "81076121"),
            (12.0, "dtc_clear", Value::text("codes=P0134;pending=;by=head unit")),
            mon(14.0, "00076121"), mon(20.0, "00076121"),
        ]);
        let c = code_clears(&s);
        assert_eq!(c.len(), 1);
        assert_eq!((c[0].codes.clone(), c[0].by.clone()), (vec!["P0134".to_string()], Some("head unit".to_string())));
    }

    #[test]
    fn engine_switched_off_to_clear_is_not_a_stall() {
        let s = series(&[
            rpm(0.0, 650.0), rpm(1.0, 650.0), rpm(2.0, 0.0), rpm(30.0, 0.0), rpm(60.0, 700.0), rpm(99.0, 700.0), rpm(100.0, 0.0), rpm(200.0, 0.0),
            mon(0.0, "81076121"), mon(19.0, "00076121"), mon(25.0, "00076121"),
        ]);
        // the stop at 2 s is followed by the clear at 19 s; the stop at 100 s is a real stall
        assert_eq!(stalls(&s, 200.0), vec![100.0]);
    }
}
