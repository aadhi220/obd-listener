//! O2 sensor diagnosis from the ECU's own records (read only).
//!
//! - Freeze frame (service 02, frame 0): conditions when the stored DTC was set.
//! - Readiness (service 01 PID 01): whether the O2 sensor / heater monitors have completed.
//! - On-board monitor test results (service 06): the ECU's O2 sensor tests with min/max limits.

use obdl_core::decoders::{decode_dtc, decode_pid, pid_name};
use obdl_core::py;
use serde_json::{json, Map, Value as Json};

use crate::elm::Elm327;
use crate::error::AdapterError;
use crate::pyfmt::{repr, str_of};

/// Service 06 Unit-and-Scaling IDs (SAE J1979 appendix E), the common subset: (id, scale, unit).
/// A scale of `Int` keeps the value an integer.
#[derive(Clone, Copy)]
enum Scale {
    Int(i64),
    Float(f64),
}

const UAS: &[(u8, Scale, &str)] = &[
    (0x01, Scale::Int(1), ""),
    (0x07, Scale::Float(0.25), "rpm"),
    (0x0A, Scale::Float(0.000122), "V"),
    (0x0B, Scale::Float(0.001), "V"),
    (0x0C, Scale::Float(0.01), "V"),
    (0x0D, Scale::Float(0.00390625), "mA"),
    (0x0E, Scale::Float(0.001), "A"),
    (0x10, Scale::Int(1), "ms"),
    (0x11, Scale::Int(100), "ms"),
    (0x12, Scale::Int(1), "s"),
    (0x13, Scale::Int(1), "mOhm"),
    (0x14, Scale::Int(1), "Ohm"),
    (0x15, Scale::Int(1), "kOhm"),
    (0x16, Scale::Float(0.1), "\u{b0}C"),
    (0x24, Scale::Int(1), "counts"),
    (0x2F, Scale::Float(0.01), "%"),
    (0x30, Scale::Float(0.001526), "%"),
];

fn o2_tid(tid: u8) -> Option<&'static str> {
    Some(match tid {
        0x01 => "Rich-to-lean threshold voltage",
        0x02 => "Lean-to-rich threshold voltage",
        0x03 => "Low voltage for switch-time calc",
        0x04 => "High voltage for switch-time calc",
        0x05 => "Rich-to-lean switch time",
        0x06 => "Lean-to-rich switch time",
        0x07 => "Minimum sensor voltage",
        0x08 => "Maximum sensor voltage",
        0x09 => "Time between transitions",
        0x0A => "Sensor period",
        _ => return None,
    })
}

fn mid_name(mid: u8) -> Option<&'static str> {
    Some(match mid {
        0x01 => "O2 sensor monitor bank 1 sensor 1",
        0x02 => "O2 sensor monitor bank 1 sensor 2",
        0x21 => "Catalyst monitor bank 1",
        0x41 => "O2 heater monitor bank 1 sensor 1",
        0x42 => "O2 heater monitor bank 1 sensor 2",
        _ => return None,
    })
}

pub const SPARK_MONITORS: [&str; 8] = [
    "Catalyst", "Heated catalyst", "Evap system", "Secondary air", "A/C refrigerant", "O2 sensor",
    "O2 sensor heater", "EGR/VVT",
];

fn opt_json(v: Option<obdl_core::Value>) -> Json {
    v.map(|v| v.to_json()).unwrap_or(Json::Null)
}

/// `{ecu: {"mil", "dtc_count", "monitors": {name: "complete"|"INCOMPLETE"}}}` for the monitors the car has.
pub fn readiness(elm: &mut Elm327) -> Result<Json, AdapterError> {
    let mut v = elm.read_pids(&[0x01], 2.0, None)?;
    let per_ecu = v.shift_remove(&0x01).unwrap_or_default();
    let mut out = Map::new();
    for (ecu, d) in per_ecu {
        if d.len() < 4 {
            continue;
        }
        let mut mons = Map::new();
        for (i, name) in SPARK_MONITORS.iter().enumerate() {
            if d[2] & (1 << i) != 0 {
                let s = if d[3] & (1 << i) != 0 { "INCOMPLETE" } else { "complete" };
                mons.insert(name.to_string(), json!(s));
            }
        }
        out.insert(ecu, json!({"mil": d[0] & 0x80 != 0, "dtc_count": d[0] & 0x7F, "monitors": mons}));
    }
    Ok(Json::Object(out))
}

/// `{ecu: [{"pid", "name", "value", "unit"}]}` from freeze frame 0.
pub fn freeze_frame(elm: &mut Elm327) -> Result<Json, AdapterError> {
    let sup = elm.supported(0x02, &[0x00])?;
    let mut out = Map::new();
    for (ecu, pids) in sup {
        let mut rows = Vec::new();
        for p in pids {
            let r = elm.query(0x02, &[p, 0x00], 3.0, None)?;
            for m in r.data.get(&ecu).map(Vec::as_slice).unwrap_or(&[]) {
                if m.len() >= 3 && m[1] == p {
                    let data = &m[3..];
                    let (val, unit) = if p == 0x02 && data.len() >= 2 {
                        (json!(decode_dtc(data[0], data[1])), "")
                    } else {
                        let (v, u) = decode_pid(p, data);
                        (opt_json(v), u)
                    };
                    rows.push(json!({"pid": format!("{:02X}", p), "name": pid_name(p), "value": val, "unit": unit}));
                }
            }
        }
        out.insert(ecu, Json::Array(rows));
    }
    Ok(Json::Object(out))
}

/// `{ecu: [{"mid", "monitor", "tid", "test", "value", "min", "max", "unit", "pass"}]}` from service 06.
pub fn monitor_tests(elm: &mut Elm327) -> Result<Json, AdapterError> {
    let sup = elm.supported(0x06, &[])?;
    let mut out = Map::new();
    for (ecu, mids) in sup {
        let mut tests = Vec::new();
        for mid in mids {
            let r = elm.query(0x06, &[mid], 3.0, None)?;
            for m in r.data.get(&ecu).map(Vec::as_slice).unwrap_or(&[]) {
                let body = &m[1..];
                let mut i = 0;
                while i + 8 < body.len() {
                    let rec = &body[i..i + 9];
                    i += 9;
                    if rec[0] != mid {
                        continue;
                    }
                    let (tid, uas) = (rec[1], rec[2]);
                    let signed = uas >= 0x80;
                    let val_at = |j: usize| {
                        let u = u16::from_be_bytes([rec[j], rec[j + 1]]);
                        if signed { u as i16 as i64 } else { u as i64 }
                    };
                    let (val, lo, hi) = (val_at(3), val_at(5), val_at(7));
                    let found = UAS.iter().find(|(id, _, _)| *id == uas & 0x7F);
                    let unit = match found {
                        Some((_, _, u)) => u.to_string(),
                        None => format!("UAS 0x{:02X}", uas),
                    };
                    let fmt = |x: i64| -> Json {
                        match found.map(|f| f.1) {
                            Some(Scale::Int(s)) => json!(x * s),
                            Some(Scale::Float(s)) => json!(py::round(x as f64 * s, 4)),
                            None => json!(x),
                        }
                    };
                    let tname = if mid < 0x20 || (0x40 < mid && mid < 0x60) {
                        o2_tid(tid).map(str::to_string).unwrap_or_else(|| format!("Manufacturer test 0x{:02X}", tid))
                    } else {
                        format!("Test 0x{:02X}", tid)
                    };
                    tests.push(json!({
                        "mid": format!("{:02X}", mid),
                        "monitor": mid_name(mid).map(str::to_string).unwrap_or_else(|| format!("Monitor 0x{:02X}", mid)),
                        "tid": format!("{:02X}", tid), "test": tname, "value": fmt(val), "min": fmt(lo),
                        "max": fmt(hi), "unit": unit, "pass": lo <= val && val <= hi,
                    }));
                }
            }
        }
        out.insert(ecu, Json::Array(tests));
    }
    Ok(Json::Object(out))
}

fn pad(s: &str, w: usize) -> String {
    format!("{:<w$}", s, w = w)
}

fn s(v: &Json, k: &str) -> String {
    str_of(&v[k])
}

/// The full O2 diagnosis, printed through `say` as it goes. Returns `{}` when the car does not answer.
pub fn run(elm: &mut Elm327, say: &mut dyn FnMut(&str)) -> Result<Json, AdapterError> {
    let (ok, lines) = elm.connect_vehicle(20.0)?;
    if !ok {
        say(&format!("No reply from the car: {}", lines.join(" | ")));
        return Ok(json!({}));
    }
    let mut rep = Map::new();
    let rd = readiness(elm)?;
    for (ecu, r) in rd.as_object().into_iter().flatten() {
        say(&format!(
            "\n== Readiness ({}) == MIL {}, {} stored DTC(s)",
            ecu,
            if r["mil"].as_bool() == Some(true) { "ON" } else { "off" },
            r["dtc_count"]
        ));
        for (k, v) in r["monitors"].as_object().into_iter().flatten() {
            say(&format!("  {} {}", pad(k, 18), str_of(v)));
        }
    }
    rep.insert("readiness".into(), rd);
    let (codes, _) = elm.dtcs(0x03)?;
    let (pend, _) = elm.dtcs(0x07)?;
    let codes = serde_json::to_value(&codes).unwrap_or_default();
    let pend = serde_json::to_value(&pend).unwrap_or_default();
    say(&format!("\nStored DTCs: {}   Pending: {}", repr(&codes), repr(&pend)));
    rep.insert("dtc_stored".into(), codes);
    rep.insert("dtc_pending".into(), pend);
    let ff = freeze_frame(elm)?;
    for (ecu, rows) in ff.as_object().into_iter().flatten() {
        say(&format!("\n== Freeze frame ({}): conditions when the code was set ==", ecu));
        for x in rows.as_array().into_iter().flatten() {
            say(&format!("  {}  {} {} {}", s(x, "pid"), pad(&s(x, "name"), 38), s(x, "value"), s(x, "unit")));
        }
    }
    rep.insert("freeze_frame".into(), ff);
    let mt = monitor_tests(elm)?;
    for (ecu, tests) in mt.as_object().into_iter().flatten() {
        say(&format!("\n== On-board monitor tests ({}) ==", ecu));
        for t in tests.as_array().into_iter().flatten() {
            say(&format!(
                "  {}/{} {} {} {} {} [{} .. {}] {}",
                s(t, "mid"),
                s(t, "tid"),
                pad(&s(t, "monitor"), 34),
                pad(&s(t, "test"), 34),
                s(t, "value"),
                s(t, "unit"),
                s(t, "min"),
                s(t, "max"),
                if t["pass"].as_bool() == Some(true) { "PASS" } else { "FAIL" }
            ));
        }
    }
    rep.insert("monitor_tests".into(), mt);
    Ok(Json::Object(rep))
}
