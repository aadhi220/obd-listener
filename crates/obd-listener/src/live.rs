//! An adapter over BLE, serial or Wi-Fi (TCP).
//!
//! A priority scheduler polls each PID at the highest rate any open widget asked for, packing up to six PIDs into
//! one request on CAN, so the ~6.5 requests/s a cheap BLE clone manages become ~30-40 values/s.

use std::collections::{HashMap, HashSet, VecDeque};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::mpsc::{self, Receiver, Sender};
use std::sync::{Arc, Mutex};
use std::time::Duration;

use obdl_adapter::{diag, open, Elm327};
use obdl_core::{channels, decoders};
use serde_json::{json, Value as J};

use crate::hub::{now, Hub};

const IDLE_KEEPALIVE: &[(u8, f64)] = &[(0x0C, 1.0), (0x05, 0.2), (0x03, 0.5), (0x01, 0.1)];

type Cmd = (String, Sender<J>);

pub struct Live {
    pub kind: String,
    pub target: String,
    hub: Arc<Hub>,
    stop: AtomicBool,
    tx: Mutex<Sender<Cmd>>,
    rx: Mutex<Option<Receiver<Cmd>>>,
}

fn short(s: String, n: usize) -> String {
    s.chars().take(n).collect()
}

impl Live {
    pub fn new(hub: Arc<Hub>, kind: &str, target: &str) -> Arc<Live> {
        let (tx, rx) = mpsc::channel();
        Arc::new(Live {
            kind: kind.into(),
            target: target.into(),
            hub,
            stop: AtomicBool::new(false),
            tx: Mutex::new(tx),
            rx: Mutex::new(Some(rx)),
        })
    }

    fn stopped(&self) -> bool {
        self.stop.load(Ordering::Relaxed)
    }

    /// A stopped source must not overwrite its successor's status.
    fn status(&self, kw: J) {
        if !self.stopped() {
            self.hub.set_status(kw);
        }
    }

    fn label(&self) -> String {
        if self.target.is_empty() { self.kind.clone() } else { format!("{}:{}", self.kind, self.target) }
    }

    pub fn start(self: &Arc<Self>) {
        let me = self.clone();
        let rx = self.rx.lock().unwrap().take();
        if let Some(rx) = rx {
            std::thread::Builder::new().name("live".into()).spawn(move || me.run(rx)).ok();
        }
    }

    fn run(&self, rx: Receiver<Cmd>) {
        while !self.stopped() {
            self.status(json!({"state": "connecting", "source": self.label(), "detail": ""}));
            if let Err(e) = self.session(&rx) {
                self.status(json!({"state": "error", "detail": short(e, 200)}));
                self.service(&rx, None);
                std::thread::sleep(Duration::from_secs(3));
            }
        }
    }

    fn session(&self, rx: &Receiver<Cmd>) -> Result<(), String> {
        let t = open(&self.kind, &self.target).map_err(|e| e.to_string())?;
        let mut elm = Elm327::new(t);
        let res = self.drive(&mut elm, rx);
        elm.transport().close();
        res
    }

    fn drive(&self, elm: &mut Elm327, rx: &Receiver<Cmd>) -> Result<(), String> {
        let version = elm.init().map_err(|e| e.to_string())?;
        self.status(json!({"state": "waiting for ignition", "detail": version}));
        while !self.stopped() {
            let (ok, lines) = elm.connect_vehicle(10.0).map_err(|e| e.to_string())?;
            if ok {
                break;
            }
            self.status(json!({"detail": short(lines.join(" | "), 120)}));
            self.service(rx, None);
            std::thread::sleep(Duration::from_secs(2));
        }
        if self.stopped() {
            return Ok(());
        }
        let mut sup: HashSet<u8> = HashSet::new();
        for (_, pids) in elm.supported(0x01, &[]).map_err(|e| e.to_string())? {
            sup.extend(pids);
        }
        let supported: Vec<&str> = channels::ALL
            .iter()
            .filter(|c| c.pid.is_some_and(|p| sup.contains(&p)))
            .map(|c| c.id)
            .collect();
        let mut supported = supported;
        supported.sort();
        self.status(json!({"state": "live", "protocol": elm.protocol_name.clone(), "supported": supported, "detail": version}));
        self.poll(elm, &sup, rx)
    }

    fn poll(&self, elm: &mut Elm327, sup: &HashSet<u8>, rx: &Receiver<Cmd>) -> Result<(), String> {
        let mut last: HashMap<u8, f64> = HashMap::new();
        let mut misses = 0;
        let mut reqs: VecDeque<(f64, usize)> = VecDeque::new();
        while !self.stopped() {
            self.service(rx, Some(elm));
            let mut want: Vec<(u8, f64)> = self.hub.wanted_pids().into_iter().filter(|(p, _)| sup.contains(p)).collect();
            if want.is_empty() {
                want = IDLE_KEEPALIVE.iter().copied().filter(|(p, _)| sup.contains(p)).collect();
            }
            let t_now = now();
            // most overdue first; ties: higher PID first (the order a reversed sort of (lag, pid) gives)
            let mut due: Vec<(f64, u8)> = want.iter().map(|(p, hz)| ((t_now - last.get(p).copied().unwrap_or(0.0)) * hz, *p)).collect();
            due.sort_by(|a, b| a.partial_cmp(b).unwrap_or(std::cmp::Ordering::Equal));
            let due: Vec<u8> = due.into_iter().rev().filter(|(lag, _)| *lag >= 1.0).map(|(_, p)| p).collect();
            if due.is_empty() {
                std::thread::sleep(Duration::from_millis(5));
                continue;
            }
            let batchable = |p: u8| decoders::nbytes(p).is_some();
            let batch: Vec<u8> = if elm.is_can() && batchable(due[0]) {
                std::iter::once(due[0]).chain(due[1..].iter().copied().filter(|p| batchable(*p)).take(5)).collect()
            } else {
                vec![due[0]]
            };
            let vals = elm.read_pids(&batch, 1.5, None).map_err(|e| e.to_string())?;
            let t = now();
            for p in &batch {
                last.insert(*p, t);
            }
            let mut out = Vec::new();
            for (pid, per_ecu) in vals.iter() {
                let raw = per_ecu.get("7E8").or_else(|| per_ecu.first().map(|(_, r)| r));
                if let (Some(c), Some(raw)) = (channels::by_pid(*pid), raw) {
                    if let Some(v) = channels::decode(*pid, raw) {
                        out.push((c.id.to_string(), v));
                    }
                }
            }
            misses = if out.is_empty() { misses + 1 } else { 0 };
            if misses >= 8 {
                return Err("RuntimeError('car stopped answering (ignition off?)')".into());
            }
            let n = out.len();
            self.hub.publish(out, Some(t), None);
            reqs.push_back((t, n));
            while reqs.front().is_some_and(|(x, _)| *x < t - 5.0) {
                reqs.pop_front();
            }
            let rps = py_round1(reqs.len() as f64 / 5.0);
            let vps = py_round1(reqs.iter().map(|(_, n)| *n).sum::<usize>() as f64 / 5.0);
            self.status(json!({"requests_per_s": rps, "values_per_s": vps}));
        }
        Ok(())
    }

    fn service(&self, rx: &Receiver<Cmd>, elm: Option<&mut Elm327>) {
        let mut elm = elm;
        while let Ok((cmd, reply)) = rx.try_recv() {
            let out = match elm.as_deref_mut() {
                None => json!({"error": "car not connected"}),
                Some(e) => run_cmd(e, &cmd),
            };
            let _ = reply.send(out);
        }
    }

    pub fn command(&self, cmd: &str, timeout: Duration) -> J {
        let (tx, rx) = mpsc::channel();
        let _ = self.tx.lock().unwrap().send((cmd.to_string(), tx));
        rx.recv_timeout(timeout).unwrap_or_else(|_| json!({"error": "adapter busy / timeout"}))
    }

    pub fn stop(&self) {
        self.stop.store(true, Ordering::Relaxed);
    }
}

fn py_round1(x: f64) -> f64 {
    obdl_core::py::round(x, 1)
}

fn codes(m: &obdl_adapter::IndexMap<String, Vec<String>>) -> Vec<String> {
    let mut all: Vec<String> = m.iter().flat_map(|(_, v)| v.iter().cloned()).collect();
    all.sort();
    all.dedup();
    all
}

fn run_cmd(elm: &mut Elm327, cmd: &str) -> J {
    let r: Result<J, String> = (|| match cmd {
        "dtc" => {
            let (stored, _) = elm.dtcs(0x03).map_err(|e| e.to_string())?;
            let (pending, _) = elm.dtcs(0x07).map_err(|e| e.to_string())?;
            Ok(json!({"stored": codes(&stored), "pending": codes(&pending)}))
        }
        "diag" => {
            let (stored, _) = elm.dtcs(0x03).map_err(|e| e.to_string())?;
            let (pending, _) = elm.dtcs(0x07).map_err(|e| e.to_string())?;
            let mut out = json!({"stored": codes(&stored), "pending": codes(&pending), "protocol": elm.protocol_name.clone()});
            // one unsupported service must not hide the others
            let parts: [(&str, fn(&mut Elm327) -> Result<J, obdl_adapter::AdapterError>); 3] =
                [("readiness", diag::readiness), ("freeze_frame", diag::freeze_frame), ("monitor_tests", diag::monitor_tests)];
            for (key, f) in parts {
                out[key] = f(elm).unwrap_or_else(|e| json!({"error": short(e.to_string(), 160)}));
            }
            Ok(out)
        }
        "clear" => {
            let r = elm.query(0x04, &[], 5.0, None).map_err(|e| e.to_string())?;
            Ok(json!({"cleared": r.ok(), "reply": r.lines}))
        }
        _ => Ok(J::Null),
    })();
    r.unwrap_or_else(|e| json!({"error": e}))
}
