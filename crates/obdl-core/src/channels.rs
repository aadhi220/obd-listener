//! Channel registry: what the dashboard can show, where each value comes from, and derived values.
//!
//! A channel is the unit widgets bind to. Raw channels map to one Service 01 PID; derived channels are computed
//! from other channels whenever their inputs update.

use std::collections::{HashMap, HashSet, VecDeque};
use std::sync::OnceLock;

use serde_json::json;

use crate::decoders::{self, hex_lower};
use crate::py;
use crate::value::Value;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Kind {
    Number,
    Text,
    Bool,
}

impl Kind {
    fn as_str(self) -> &'static str {
        match self {
            Kind::Number => "number",
            Kind::Text => "text",
            Kind::Bool => "bool",
        }
    }
}

#[derive(Debug, Clone)]
pub struct Channel {
    pub id: &'static str,
    pub name: &'static str,
    pub unit: &'static str,
    pub min: i64,
    pub max: i64,
    pub decimals: i64,
    pub pid: Option<u8>,
    pub inputs: &'static [&'static str],
    pub kind: Kind,
    pub note: &'static str,
}

impl Channel {
    /// What `/api/channels` lists.
    pub fn public(&self) -> serde_json::Value {
        json!({
            "id": self.id, "name": self.name, "unit": self.unit, "min": self.min, "max": self.max,
            "decimals": self.decimals, "pid": self.pid.map(|p| format!("{:02X}", p)), "inputs": self.inputs,
            "kind": self.kind.as_str(), "note": self.note,
        })
    }
}

const fn raw(id: &'static str, name: &'static str, unit: &'static str, min: i64, max: i64, decimals: i64, pid: u8) -> Channel {
    Channel { id, name, unit, min, max, decimals, pid: Some(pid), inputs: &[], kind: Kind::Number, note: "" }
}

const fn derived(
    id: &'static str,
    name: &'static str,
    unit: &'static str,
    min: i64,
    max: i64,
    decimals: i64,
    inputs: &'static [&'static str],
    kind: Kind,
    note: &'static str,
) -> Channel {
    Channel { id, name, unit, min, max, decimals, pid: None, inputs, kind, note }
}

pub const ALL: &[Channel] = &[
    raw("rpm", "Engine RPM", "rpm", 0, 7000, 0, 0x0C),
    raw("speed", "Vehicle speed", "km/h", 0, 200, 0, 0x0D),
    raw("coolant", "Coolant temperature", "°C", 40, 120, 0, 0x05),
    raw("iat", "Intake air temperature", "°C", 0, 90, 0, 0x0F),
    raw("map", "Manifold pressure", "kPa", 0, 110, 0, 0x0B),
    raw("load", "Engine load", "%", 0, 100, 0, 0x04),
    raw("abs_load", "Absolute load", "%", 0, 120, 0, 0x43),
    raw("throttle", "Throttle position (A)", "%", 0, 100, 1, 0x11),
    raw("throttle_rel", "Relative throttle", "%", 0, 100, 1, 0x45),
    raw("throttle_b", "Throttle position (B)", "%", 0, 100, 1, 0x47),
    raw("throttle_cmd", "Commanded throttle", "%", 0, 100, 1, 0x4C),
    raw("pedal_d", "Accelerator pedal D", "%", 0, 100, 1, 0x49),
    raw("pedal_e", "Accelerator pedal E", "%", 0, 100, 1, 0x4A),
    raw("timing", "Ignition timing", "°", -20, 50, 1, 0x0E),
    raw("stft", "Short-term fuel trim", "%", -25, 25, 1, 0x06),
    raw("ltft", "Long-term fuel trim", "%", -25, 25, 1, 0x07),
    raw("o2_b1s1", "O2 sensor 1 (upstream)", "V", 0, 1, 3, 0x14),
    raw("o2_b1s2", "O2 sensor 2 (downstream)", "V", 0, 1, 3, 0x15),
    raw("voltage", "Control module voltage", "V", 10, 16, 2, 0x42),
    raw("baro", "Barometric pressure", "kPa", 70, 110, 0, 0x33),
    raw("purge", "EVAP purge", "%", 0, 100, 0, 0x2E),
    raw("runtime", "Run time", "s", 0, 7200, 0, 0x1F),
    raw("dist_mil", "Distance with MIL on", "km", 0, 1000, 0, 0x21),
    raw("dist_clear", "Distance since codes cleared", "km", 0, 10000, 0, 0x31),
    Channel { kind: Kind::Text, ..raw("fuel_status", "Fuel system status", "", 0, 0, 0, 0x03) },
    Channel { kind: Kind::Text, ..raw("monitor", "Monitor status", "", 0, 0, 0, 0x01) },
    derived("mil", "Check-engine light", "", 0, 1, 0, &["monitor"], Kind::Bool, ""),
    derived("dtc_count", "Stored DTC count", "", 0, 10, 0, &["monitor"], Kind::Number, ""),
    derived("closed_loop", "Closed loop", "", 0, 1, 0, &["fuel_status"], Kind::Bool, ""),
    derived("fault_mode", "Fuel open loop (fault)", "", 0, 1, 0, &["fuel_status"], Kind::Bool, ""),
    derived("gear", "Gear (estimated)", "", 0, 5, 0, &["speed", "rpm"], Kind::Text,
        "speed/rpm ratio matched to your car's gear ratios (Settings, or measured from your drives)"),
    derived("boost", "Vacuum / boost", "kPa", -100, 10, 0, &["map", "baro"], Kind::Number, ""),
    derived("trim_total", "Total fuel trim", "%", -50, 50, 1, &["stft", "ltft"], Kind::Number, ""),
    derived("fuel_lph", "Fuel rate (estimated)", "L/h", 0, 30, 1, &["map", "rpm", "iat", "stft", "ltft"], Kind::Number,
        "speed-density estimate from your car's engine size and fuel (Settings)"),
    derived("kmpl", "Economy (estimated)", "km/L", 0, 40, 1, &["fuel_lph", "speed"], Kind::Number, ""),
    derived("o2_activity", "O2 switching", "per 10 s", 0, 30, 0, &["o2_b1s1"], Kind::Number,
        "0.45 V crossings in the last 10 s"),
    derived("mark", "Event mark", "", 0, 0, 0, &[], Kind::Text, "set when MARK is pressed on the head unit; replays show it"),
    derived("dtc_clear", "Codes cleared", "", 0, 0, 0, &[], Kind::Text,
            "set when this app clears the trouble codes: the codes and the device; replays show it"),
    derived("o2_dead", "O2 signal dead", "", 0, 1, 0, &["o2_b1s1", "rpm", "coolant"], Kind::Bool,
        "upstream O2 inside 0.39-0.49 V for 5 s with the engine running and warm (a cold sensor normally sits near 0.45 V until it lights off)"),
];



fn index() -> &'static HashMap<&'static str, &'static Channel> {
    static I: OnceLock<HashMap<&'static str, &'static Channel>> = OnceLock::new();
    I.get_or_init(|| ALL.iter().map(|c| (c.id, c)).collect())
}

pub fn get(id: &str) -> Option<&'static Channel> {
    index().get(id).copied()
}

/// The raw channel fed by a PID.
pub fn by_pid(pid: u8) -> Option<&'static Channel> {
    ALL.iter().find(|c| c.pid == Some(pid))
}

fn fuel_status_text(x: u8) -> String {
    match x {
        1 => "open loop (cold)".into(),
        2 => "closed loop".into(),
        4 => "open loop (load/decel)".into(),
        8 => "open loop (fault)".into(),
        16 => "closed loop (fault)".into(),
        _ => format!("0x{:02X}", x),
    }
}

/// Value of a raw channel from its PID's reply bytes (text for the status PIDs). None: nothing usable.
pub fn decode(pid: u8, raw: &[u8]) -> Option<Value> {
    match pid {
        0x14 | 0x15 => raw.first().map(|b| Value::Float(py::round(*b as f64 / 200.0, 3))),
        0x03 => raw.first().map(|b| Value::Text(fuel_status_text(*b))),
        0x01 => (raw.len() >= 4).then(|| Value::Text(hex_lower(raw))),
        _ => match decoders::decode_pid(pid, raw).0 {
            Some(v @ (Value::Int(_) | Value::Float(_))) => Some(v),
            _ => None,
        },
    }
}

/// All PIDs needed (recursively) to produce the given channels.
pub fn raw_inputs<'a>(ids: impl IntoIterator<Item = &'a str>) -> HashSet<u8> {
    let mut pids = HashSet::new();
    let mut todo: Vec<&str> = ids.into_iter().collect();
    let mut seen = HashSet::new();
    while let Some(cid) = todo.pop() {
        let Some(c) = get(cid) else { continue };
        if !seen.insert(c.id) {
            continue;
        }
        if let Some(p) = c.pid {
            pids.insert(p);
        }
        todo.extend(c.inputs.iter().copied());
    }
    pids
}

/// Latest value of each channel, as derived channels read them.
pub trait Latest {
    fn latest(&self, id: &str) -> Option<&Value>;
}

impl Latest for HashMap<String, Value> {
    fn latest(&self, id: &str) -> Option<&Value> {
        self.get(id)
    }
}

/// Keeps the little bit of history derived channels need.
#[derive(Default, Debug, Clone)]
pub struct Derived {
    o2_hist: VecDeque<(f64, f64)>,
    /// When the upstream O2 entered the dead band (0.0 counts as unset, as it is falsy).
    o2_window_since: f64,
}

impl Derived {
    pub fn new() -> Derived {
        Derived::default()
    }

    /// Derived values to publish after `changed` channels updated, in publishing order. `now` is the data's own
    /// clock (a replay's recording seconds).
    pub fn compute(&mut self, vals: &dyn Latest, changed: &HashSet<String>, now: f64) -> Vec<(&'static str, Value)> {
        let mut out: Vec<(&'static str, Value)> = Vec::new();
        let g = |k: &str| vals.latest(k);
        let gn = |k: &str| g(k).and_then(Value::num);
        let has = |k: &str| changed.contains(k);

        if has("monitor") && g("monitor").is_some_and(Value::truthy) {
            if let Some(b) = g("monitor").and_then(Value::as_text).and_then(from_hex) {
                if let Some(&b0) = b.first() {
                    out.push(("mil", Value::Bool(b0 & 0x80 != 0)));
                    out.push(("dtc_count", Value::Int((b0 & 0x7F) as i64)));
                }
            }
        }
        if has("fuel_status") && g("fuel_status").is_some_and(Value::truthy) {
            if let Some(fs) = g("fuel_status").and_then(Value::as_text) {
                out.push(("closed_loop", Value::Bool(fs.starts_with("closed"))));
                out.push(("fault_mode", Value::Bool(fs.contains("fault"))));
            }
        }
        let car = crate::vehicle::current();
        // the gear needs the car's gear ratios (Settings); without them the channel stays empty
        if (has("speed") || has("rpm")) && g("rpm").is_some() && g("speed").is_some() && !car.gears.is_empty() {
            if let (Some(rpm), Some(spd)) = (gn("rpm"), gn("speed")) {
                let gears = &car.gears;
                let gear = if rpm < 400.0 {
                    "-".to_string()
                } else if spd < 3.0 {
                    "N".to_string()
                } else {
                    let r = spd / rpm * 1000.0;
                    let mut best = 0;
                    for i in 1..gears.len() {
                        if (gears[i] - r).abs() < (gears[best] - r).abs() {
                            best = i;
                        }
                    }
                    if (gears[best] - r).abs() < gears[best] * 0.12 { (best + 1).to_string() } else { "N".to_string() }
                };
                out.push(("gear", Value::Text(gear)));
            }
        }
        if (has("map") || has("baro")) && g("map").is_some() {
            if let Some(map) = g("map") {
                let baro = g("baro").filter(|v| v.truthy()).cloned().unwrap_or(Value::Int(99));
                if let Some(v) = sub(map, &baro) {
                    out.push(("boost", v.round(1)));
                }
            }
        }
        if (has("stft") || has("ltft")) && g("stft").is_some() && g("ltft").is_some() {
            if let Some(v) = add(g("stft").unwrap(), g("ltft").unwrap()) {
                out.push(("trim_total", v.round(1)));
            }
        }
        // the fuel estimate needs the engine size (Settings)
        if (has("map") || has("rpm")) && g("map").is_some() && g("rpm").is_some() && car.displacement_l.is_some() {
            if let (Some(map), Some(rpm), Some(litres)) = (gn("map"), gn("rpm"), car.displacement_l) {
                let t_k = gn("iat").unwrap_or(40.0) + 273.15;
                let air_gs = map * 1000.0 * litres * 1e-3 * car.ve * (rpm / 120.0) / (287.0 * t_k) * 1000.0;
                let or0 = |k: &str| g(k).filter(|v| v.truthy()).and_then(Value::num).unwrap_or(0.0);
                let trim = 1.0 + (or0("stft") + or0("ltft")) / 100.0;
                let fuel_gs = if rpm > 300.0 { air_gs / car.afr() * trim } else { 0.0 };
                out.push(("fuel_lph", Value::Float(py::round(fuel_gs * 3600.0 / car.fuel_density(), 2))));
            }
        }
        let new_lph = out.iter().find(|(k, _)| *k == "fuel_lph").map(|(_, v)| v.clone());
        let lph = new_lph.clone().or_else(|| g("fuel_lph").cloned());
        if (has("speed") || new_lph.is_some()) && lph.is_some() && g("speed").is_some() {
            if let (Some(lph), Some(speed)) = (lph.and_then(|v| v.num()), gn("speed")) {
                let v = if lph > 0.2 && speed > 3.0 { py::round((speed / lph).min(40.0), 1) } else { 0.0 };
                out.push(("kmpl", Value::Float(v)));
            }
        }
        if has("o2_b1s1") && g("o2_b1s1").is_some() {
            if let Some(v) = gn("o2_b1s1") {
                self.o2_hist.push_back((now, v));
                while self.o2_hist.front().is_some_and(|(t, _)| *t < now - 10.0) {
                    self.o2_hist.pop_front();
                }
                let xs: Vec<f64> = self.o2_hist.iter().map(|(_, x)| *x).collect();
                let crossings = xs.windows(2).filter(|w| (w[0] - 0.45) * (w[1] - 0.45) < 0.0).count();
                out.push(("o2_activity", Value::Int(crossings as i64)));
                let or0 = |k: &str| g(k).filter(|v| v.truthy()).and_then(Value::num).unwrap_or(0.0);
                let running = or0("rpm") > 400.0;
                let warm = or0("coolant") >= 70.0;
                if (0.39..=0.49).contains(&v) && running && warm {
                    if self.o2_window_since == 0.0 {
                        self.o2_window_since = now;
                    }
                } else {
                    self.o2_window_since = 0.0;
                }
                let dead = self.o2_window_since != 0.0 && now - self.o2_window_since >= 5.0;
                out.push(("o2_dead", Value::Bool(dead)));
            }
        }
        out
    }
}

/// Python `a - b` for numbers: int - int stays int.
fn sub(a: &Value, b: &Value) -> Option<Value> {
    match (a, b) {
        (Value::Int(x), Value::Int(y)) => Some(Value::Int(x - y)),
        _ => Some(Value::Float(a.num()? - b.num()?)),
    }
}

fn add(a: &Value, b: &Value) -> Option<Value> {
    match (a, b) {
        (Value::Int(x), Value::Int(y)) => Some(Value::Int(x + y)),
        _ => Some(Value::Float(a.num()? + b.num()?)),
    }
}

/// `bytes.fromhex` (spaces allowed between bytes).
pub fn from_hex(s: &str) -> Option<Vec<u8>> {
    let h: Vec<u8> = s.bytes().filter(|c| !c.is_ascii_whitespace()).collect();
    if h.len() % 2 != 0 {
        return None;
    }
    h.chunks(2)
        .map(|p| u8::from_str_radix(std::str::from_utf8(p).ok()?, 16).ok())
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    fn run(d: &mut Derived, vals: &mut HashMap<String, Value>, set: &[(&str, Value)], t: f64) -> HashMap<&'static str, Value> {
        let mut changed = HashSet::new();
        for (k, v) in set {
            vals.insert(k.to_string(), v.clone());
            changed.insert(k.to_string());
        }
        let out = d.compute(vals, &changed, t);
        for (k, v) in &out {
            vals.insert(k.to_string(), v.clone());
        }
        out.into_iter().collect()
    }

    #[test]
    fn gear_and_fuel() {
        // nothing car-specific set: no gear and no fuel estimate
        crate::vehicle::set(crate::vehicle::Vehicle::default());
        let mut d = Derived::new();
        let mut v = HashMap::new();
        let o = run(&mut d, &mut v, &[("rpm", Value::Float(2000.0)), ("speed", Value::Int(40)), ("map", Value::Int(50))], 0.5);
        assert!(!o.contains_key("gear") && !o.contains_key("fuel_lph"));
        // with the car's profile both appear
        crate::vehicle::set(crate::vehicle::Vehicle::from_json(&serde_json::json!(
            {"gears": [7.2, 13.6, 20.2, 28.3, 34.0], "displacement_l": 1.2})));
        let mut d = Derived::new();
        let mut v = HashMap::new();
        let o = run(&mut d, &mut v, &[("rpm", Value::Float(2000.0)), ("speed", Value::Int(40))], 1.0);
        assert_eq!(o["gear"], Value::text("3"));
        let o = run(&mut d, &mut v, &[("map", Value::Int(50))], 2.0);
        assert_eq!(o["boost"], Value::Int(-49));
        assert!(o.contains_key("fuel_lph"));
        assert!(o.contains_key("kmpl"));
        let o = run(&mut d, &mut v, &[("monitor", Value::text("00076100"))], 3.0);
        assert_eq!(o["mil"], Value::Bool(false));
        assert_eq!(o["dtc_count"], Value::Int(0));
        crate::vehicle::set(crate::vehicle::Vehicle::default());
    }

    #[test]
    fn o2_dead_after_five_seconds() {
        let mut d = Derived::new();
        let mut v = HashMap::new();
        run(&mut d, &mut v, &[("rpm", Value::Float(800.0)), ("coolant", Value::Int(85))], 0.0);
        let mut last = HashMap::new();
        for i in 0..12 {
            last = run(&mut d, &mut v, &[("o2_b1s1", Value::Float(0.44))], 1.0 + i as f64 * 0.5);
        }
        assert_eq!(last["o2_dead"], Value::Bool(true));
        assert_eq!(last["o2_activity"], Value::Int(0));
    }

    #[test]
    fn inputs() {
        let p = raw_inputs(["kmpl"]);
        assert!(p.contains(&0x0D) && p.contains(&0x0B) && p.contains(&0x0C) && p.contains(&0x0F));
        assert_eq!(decode(0x01, &[0, 7, 0x61, 0]), Some(Value::text("00076100")));
        assert_eq!(decode(0x03, &[2, 0]), Some(Value::text("closed loop")));
        assert_eq!(decode(0x14, &[90, 255]), Some(Value::Float(0.45)));
        assert_eq!(decode(0x0D, &[]), None);
    }
}
