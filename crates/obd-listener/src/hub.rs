//! Latest value per channel with change sequence numbers: sources publish, browsers read.

use std::collections::{HashMap, HashSet};
use std::fs::File;
use std::io::BufWriter;
use std::path::{Path, PathBuf};
use std::sync::{Condvar, Mutex, MutexGuard};
use std::time::{Duration, Instant};

use indexmap::IndexMap;
use obdl_core::channels::{self, Derived, Latest};
use obdl_core::{py, Value};
use serde_json::{json, Map, Value as J};

pub const MAX_HZ: f64 = 20.0;

pub fn now() -> f64 {
    py::mtime(std::time::SystemTime::now())
}

struct Entry {
    v: Value,
    t: f64,
    seq: u64,
}

struct Values<'a>(&'a IndexMap<String, Entry>);

impl Latest for Values<'_> {
    fn latest(&self, id: &str) -> Option<&Value> {
        self.0.get(id).map(|e| &e.v)
    }
}

pub struct State {
    values: IndexMap<String, Entry>,
    pub seq: u64,
    derived: Derived,
    pub status: Map<String, J>,
    subs: HashMap<String, (HashMap<String, f64>, f64)>,
    recorder: Option<csv::Writer<BufWriter<File>>>,
    pub rec_path: Option<PathBuf>,
    last_flush: Instant,
}

pub struct Hub {
    st: Mutex<State>,
    cond: Condvar,
}

impl Default for Hub {
    fn default() -> Self {
        Self::new()
    }
}

impl Hub {
    pub fn new() -> Hub {
        let status = json!({"state": "starting", "source": "", "detail": "", "protocol": "", "supported": [],
                            "requests_per_s": 0.0, "values_per_s": 0.0});
        Hub {
            st: Mutex::new(State {
                values: IndexMap::new(),
                seq: 0,
                derived: Derived::new(),
                status: status.as_object().unwrap().clone(),
                subs: HashMap::new(),
                recorder: None,
                rec_path: None,
                last_flush: Instant::now(),
            }),
            cond: Condvar::new(),
        }
    }

    pub fn lock(&self) -> MutexGuard<'_, State> {
        self.st.lock().unwrap_or_else(|e| e.into_inner())
    }

    /// Publish raw values. `t` stamps them (wall clock, or the recording's own time in a replay); `data_t` is the
    /// clock derived channels use (replays run faster than real time).
    pub fn publish(&self, raw: Vec<(String, Value)>, t: Option<f64>, data_t: Option<f64>) {
        let t = t.filter(|x| *x != 0.0).unwrap_or_else(now);
        let mut st = self.lock();
        let mut changed: HashSet<String> = HashSet::new();
        let mut order: Vec<String> = Vec::new();
        for (cid, v) in raw {
            st.seq += 1;
            let seq = st.seq;
            st.values.insert(cid.clone(), Entry { v, t, seq });
            if changed.insert(cid.clone()) {
                order.push(cid);
            }
        }
        let st = &mut *st;
        let out = st.derived.compute(&Values(&st.values), &changed, data_t.unwrap_or(t));
        for (cid, v) in out {
            st.seq += 1;
            st.values.insert(cid.to_string(), Entry { v, t, seq: st.seq });
        }
        if let Some(rec) = st.recorder.as_mut() {
            let stamp = py::iso_millis(&py::from_timestamp(t));
            for cid in &order {
                let v = st.values[cid].v.py_str();
                let _ = rec.write_record([stamp.as_str(), cid.as_str(), v.as_str()]);
            }
            if st.last_flush.elapsed() > Duration::from_secs(2) {
                let _ = rec.flush();
                st.last_flush = Instant::now();
            }
        }
        self.cond.notify_all();
    }

    /// Forget all values and derived-channel state (replay seek, source switch).
    pub fn reset(&self) {
        let mut st = self.lock();
        st.values.clear();
        st.derived = Derived::new();
        st.seq += 1;
        self.cond.notify_all();
    }

    pub fn set_status(&self, kw: J) {
        let mut st = self.lock();
        if let J::Object(m) = kw {
            for (k, v) in m {
                st.status.insert(k, v);
            }
        }
        st.seq += 1;
        self.cond.notify_all();
    }

    pub fn pop_status(&self, key: &str) {
        self.lock().status.shift_remove(key);
    }

    /// Wait up to `timeout` for anything newer than `seq`: (seq, changed values, status).
    pub fn changes_since(&self, seq: u64, timeout: Duration) -> (u64, J, J) {
        let mut st = self.lock();
        if st.seq <= seq {
            st = self.cond.wait_timeout(st, timeout).unwrap_or_else(|e| e.into_inner()).0;
        }
        let mut ch = Map::new();
        for (k, e) in &st.values {
            if e.seq > seq {
                ch.insert(k.clone(), json!([e.v.to_json(), py::round(e.t, 3)]));
            }
        }
        (st.seq, J::Object(ch), J::Object(st.status.clone()))
    }

    /// Each client says which channels it shows and how often.
    pub fn subscribe(&self, client: &str, rates: &Map<String, J>) {
        let mut r = HashMap::new();
        for (k, v) in rates {
            let hz = match v {
                J::Number(n) => n.as_f64(),
                J::String(s) => py::float(s),
                J::Bool(b) => Some(*b as i32 as f64),
                _ => None,
            };
            if let Some(hz) = hz {
                if channels::get(k).is_some() && hz > 0.0 {
                    r.insert(k.clone(), hz.min(MAX_HZ));
                }
            }
        }
        self.lock().subs.insert(client.to_string(), (r, now() + 15.0));
    }

    /// The rate each PID is wanted at, over every live subscription.
    pub fn wanted_pids(&self) -> HashMap<u8, f64> {
        let t = now();
        let mut want: HashMap<u8, f64> = HashMap::new();
        let mut st = self.lock();
        st.subs.retain(|_, (_, exp)| *exp > t);
        for (rates, _) in st.subs.values() {
            for (cid, hz) in rates {
                for pid in channels::raw_inputs([cid.as_str()]) {
                    let w = want.entry(pid).or_insert(0.0);
                    if *hz > *w {
                        *w = *hz;
                    }
                }
            }
        }
        want
    }

    pub fn start_recording(&self, folder: &Path) -> std::io::Result<PathBuf> {
        std::fs::create_dir_all(folder)?;
        let mut st = self.lock();
        if let Some(mut r) = st.recorder.take() {
            let _ = r.flush();
        }
        let path = folder.join(format!("dash-{}.csv", chrono::Local::now().format("%Y%m%d-%H%M%S")));
        let f = File::create(&path)?;
        let mut w = csv::WriterBuilder::new().terminator(csv::Terminator::CRLF).from_writer(BufWriter::new(f));
        w.write_record(["time", "channel", "value"])?;
        st.recorder = Some(w);
        st.rec_path = Some(path.clone());
        st.last_flush = Instant::now();
        Ok(path)
    }

    pub fn stop_recording(&self) -> Option<PathBuf> {
        let mut st = self.lock();
        if let Some(mut r) = st.recorder.take() {
            let _ = r.flush();
        }
        st.rec_path.take()
    }

    pub fn rec_path(&self) -> Option<PathBuf> {
        self.lock().rec_path.clone()
    }
}
