//! Full capability probe: what the adapter supports and what the car exposes through it.
//!
//! Every command sent here is read-only or a volatile setting that ATD/ATZ undoes. Nothing writes EEPROM (no
//! ATPP..ON, ATSD), changes baud (ATBRD), sleeps the adapter (ATLP) or clears codes (service 04).

use std::time::Instant;

use obdl_core::decoders::{decode_pid, hex_spaced, is_support_pid, pid_name, printable};
use obdl_core::py;
use serde_json::{json, Map, Value as Json};

use crate::elm::{protocol_label, Elm327};
use crate::error::AdapterError;
use crate::pyfmt::{head, repr};

/// (command, roughly the ELM327 firmware version that introduced it, what it tells you)
pub const AT_TESTS: &[(&str, &str, &str)] = &[
    ("ATI", "1.0", "version string"),
    ("AT@1", "1.0", "device description"),
    ("ATRV", "1.0", "battery voltage at OBD pin 16"),
    ("ATDP", "1.0", "describe protocol"),
    ("ATDPN", "1.0", "protocol number"),
    ("ATCS", "1.0", "CAN tx/rx error counters"),
    ("ATBD", "1.0", "buffer dump"),
    ("ATPPS", "1.1", "programmable parameter summary (read only)"),
    ("ATAT2", "1.2", "aggressive adaptive timing"),
    ("ATKW", "1.3", "ISO keywords (non-CAN)"),
    ("ATD1", "1.3", "show CAN DLC"),
    ("ATD0", "1.3", "hide CAN DLC"),
    ("ATCRA7E8", "1.3", "CAN receive address filter"),
    ("ATAR", "1.3", "automatic receive"),
    ("ATFE", "1.3", "forget events"),
    ("AT@2", "1.4", "device identifier"),
    ("ATIGN", "1.4", "ignition input level"),
    ("ATRD", "1.4", "read stored data byte"),
    ("ATCSM1", "1.4", "CAN silent monitoring"),
    ("ATCEA", "1.4", "CAN extended addressing off"),
    ("ATAMC", "2.0", "activity monitor count"),
    ("ATCTM1", "2.1", "CAN timer multiplier"),
    // Non-ELM chips answer these; a plain clone should say '?'.
    ("STI", "STN", "OBDLink/STN chip id"),
    ("STDI", "STN", "STN device id"),
];
const GENUINE_VERSIONS: &[&str] = &["1.0", "1.0a", "1.1", "1.2", "1.2a", "1.3", "1.3a", "1.4", "1.4b", "2.0", "2.1", "2.2", "2.3"];

pub const UDS_DIDS: &[(u16, &str)] = &[
    (0xF186, "Active diagnostic session"),
    (0xF187, "Spare part number"),
    (0xF188, "ECU software number"),
    (0xF189, "ECU software version"),
    (0xF18A, "System supplier id"),
    (0xF18B, "ECU manufacturing date"),
    (0xF18C, "ECU serial number"),
    (0xF190, "VIN"),
    (0xF191, "ECU hardware number"),
    (0xF192, "Supplier HW number"),
    (0xF193, "Supplier HW version"),
    (0xF194, "Supplier SW number"),
    (0xF195, "Supplier SW version"),
    (0xF197, "System name / engine type"),
    (0xF19E, "ODX file id"),
];

fn mode09_name(p: u8) -> String {
    match p {
        0x02 => "VIN".into(),
        0x04 => "Calibration ID".into(),
        0x06 => "Calibration verification number".into(),
        0x08 => "In-use performance tracking".into(),
        0x0A => "ECU name".into(),
        0x0B => "In-use perf tracking (CI)".into(),
        0x0D => "ESN".into(),
        0x0F => "Exhaust regulation / type approval".into(),
        _ => format!("09{:02X}", p),
    }
}

pub fn ecu_name(ecu: &str) -> &'static str {
    match ecu {
        "7E8" => "Engine (ECM)",
        "7E9" => "Transmission (TCM)",
        "7EA" => "ECU #3 (often hybrid/ABS)",
        "7EB" => "ECU #4",
        "7EC" => "ECU #5",
        "7ED" => "ECU #6",
        "7EE" => "ECU #7",
        "7EF" => "ECU #8",
        _ => "ECU",
    }
}

/// Commands that must return data. A bare "OK" means a clone is pretending to support them.
const DATA_CMDS: &[&str] = &["ATI", "AT@1", "ATRV", "ATDP", "ATDPN", "ATCS", "ATBD", "ATPPS", "ATKW", "AT@2", "ATIGN", "ATRD", "ATAMC", "STI", "STDI"];

fn reply_ok(resp: &str) -> bool {
    let r = resp.to_uppercase();
    !r.is_empty() && !r.contains('?') && !r.contains("<TIMEOUT>")
}

fn faked(cmd: &str, resp: &str) -> bool {
    DATA_CMDS.contains(&cmd) && resp.trim().to_uppercase() == "OK"
}

fn pyfloat(s: &str) -> Option<f64> {
    py::float(s)
}

pub fn probe_adapter(elm: &mut Elm327, say: &mut dyn FnMut(&str)) -> Result<Json, AdapterError> {
    let mut rep = Map::new();
    rep.insert("version_reported".into(), json!(elm.version));
    say(&format!("Adapter reports: {}", elm.version));
    let mut matrix = Vec::new();
    // (since, supported, faked, cmd) for the analysis below
    let mut rows: Vec<(&str, bool, bool, &str)> = Vec::new();
    for (c, ver, what) in AT_TESTS {
        let r = elm.at(c, 2.0)?;
        let fake = faked(c, &r);
        let sup = reply_ok(&r) && !fake;
        say(&format!("  {:<10} {} {}", c, if sup { "OK  " } else if fake { "FAKE" } else { "--  " }, head(&r, 60)));
        matrix.push(json!({"cmd": c, "since": ver, "purpose": what, "reply": r, "supported": sup, "faked": fake}));
        rows.push((ver, sup, fake, c));
    }
    elm.cmd("ATAR", 2.0)?;
    elm.cmd("ATD0", 2.0)?;
    elm.cmd("ATAT1", 2.0)?;
    rep.insert("at_matrix".into(), Json::Array(matrix));

    let up = elm.version.to_uppercase();
    let ver = if up.contains('V') { up.rsplit('V').next().unwrap_or("").trim().to_string() } else { String::new() };
    let passed: Vec<&str> = rows.iter().filter(|r| r.1).map(|r| r.0).collect();
    // Highest version for which most of its commands work (clones often skip a few).
    let mut behaves = "below 1.0";
    for v in ["1.0", "1.1", "1.2", "1.3", "1.4", "2.0", "2.1"] {
        let tests: Vec<_> = rows.iter().filter(|r| r.0 == v).collect();
        if !tests.is_empty() && tests.iter().filter(|r| r.1).count() * 2 >= tests.len() {
            behaves = v;
        } else if !tests.is_empty() {
            break;
        }
    }
    let mut notes: Vec<String> = Vec::new();
    let stripped = ver.trim_end_matches(['a', 'b']);
    let claimed = if ver.is_empty() { None } else { pyfloat(stripped) }.filter(|c| *c != 0.0);
    let mut missing: Vec<String> = Vec::new();
    if let Some(claimed) = claimed {
        missing = rows
            .iter()
            .filter(|r| !r.1 && r.0 != "STN" && pyfloat(r.0).is_some_and(|s| s <= claimed))
            .map(|r| format!("{} (v{})", r.3, r.0))
            .collect();
        if !missing.is_empty() {
            notes.push(format!("Missing commands that a real v{} has: {}", ver, missing.join(", ")));
        }
    }
    rep.insert("missing_for_claimed_version".into(), json!(missing));
    let fakes: Vec<&str> = rows.iter().filter(|r| r.2).map(|r| r.3).collect();
    if !fakes.is_empty() {
        notes.push(format!(
            "Answers a bare 'OK' to commands that should return data ({}): it acknowledges them without implementing them.",
            fakes.join(", ")
        ));
    }
    if !ver.is_empty() && !GENUINE_VERSIONS.contains(&ver.to_lowercase().as_str()) {
        notes.push(format!("Version '{}' was never released by Elm Electronics, so this is a clone chip.", ver));
    }
    if passed.contains(&"STN") {
        notes.push("Responds to ST commands, so it uses an STN chip (OBDLink-class), not a basic clone.".into());
    }
    if !ver.is_empty() {
        if let (Some(v), Some(b)) = (pyfloat(stripped), pyfloat(behaves)) {
            if v > b + 0.05 {
                notes.push(format!(
                    "Claims v{} but only behaves like v{}: some commands it advertises are missing.",
                    ver, behaves
                ));
            }
        }
    }
    rep.insert("behaves_like".into(), json!(behaves));
    rep.insert("notes".into(), json!(notes));
    let voltage = elm.at("ATRV", 2.0)?;
    rep.insert("voltage".into(), json!(voltage));
    Ok(Json::Object(rep))
}

fn ids_json(m: &indexmap::IndexMap<String, Vec<u8>>) -> Json {
    Json::Object(
        m.iter().map(|(e, v)| (e.clone(), json!(v.iter().map(|p| format!("{:02X}", p)).collect::<Vec<_>>()))).collect(),
    )
}

pub fn probe_vehicle(elm: &mut Elm327, say: &mut dyn FnMut(&str), sniff_seconds: f64) -> Result<Json, AdapterError> {
    let mut rep = Map::new();
    say("Connecting to the car (protocol auto-search, can take ~10 s)...");
    let (ok, lines) = elm.connect_vehicle(20.0)?;
    rep.insert("connected".into(), json!(ok));
    rep.insert("first_reply".into(), json!(lines));
    if !ok {
        say(&format!("  No reply from the car: {}", lines.join(" | ")));
        say("  Ignition must be ON (engine running or position II) and the adapter fully seated.");
        return Ok(Json::Object(rep));
    }
    let name = elm.protocol.and_then(protocol_label).map(str::to_string).unwrap_or_else(|| elm.protocol_name.clone());
    say(&format!("  Protocol: {}", name));
    rep.insert("protocol".into(), json!({"number": elm.protocol, "name": name, "adapter_says": elm.protocol_name}));

    // --- Service 01: live data ---
    let sup = elm.supported(0x01, &[])?;
    let ecus: Map<String, Json> = sup.keys().map(|e| (e.clone(), json!(ecu_name(e)))).collect();
    say(&format!(
        "  ECUs answering OBD: {}",
        ecus.iter().map(|(e, n)| format!("{} ({})", e, n.as_str().unwrap_or(""))).collect::<Vec<_>>().join(", ")
    ));
    rep.insert("ecus".into(), Json::Object(ecus));
    let mut live = Map::new();
    for (ecu, pids) in &sup {
        let data_pids: Vec<u8> = pids.iter().copied().filter(|p| !is_support_pid(*p)).collect();
        say(&format!("  {}: {} live-data PIDs", ecu, data_pids.len()));
        let mut rows = Vec::new();
        for p in data_pids {
            let mut v = elm.read_pids(&[p], 2.0, None)?;
            let raw = v.shift_remove(&p).and_then(|mut e| e.shift_remove(ecu));
            let (val, unit) = match &raw {
                Some(d) => {
                    let (v, u) = decode_pid(p, d);
                    (v.map(|v| v.to_json()).unwrap_or(Json::Null), u)
                }
                None => (json!("(no reply)"), ""),
            };
            let rawj = match &raw {
                Some(d) if !d.is_empty() => json!(hex_spaced(d)),
                _ => Json::Null,
            };
            rows.push(json!({"pid": format!("{:02X}", p), "name": pid_name(p), "value": val, "unit": unit, "raw": rawj}));
        }
        live.insert(ecu.clone(), Json::Array(rows));
    }
    rep.insert("service01".into(), Json::Object(live));

    // --- Service 09: vehicle info ---
    let mut info = Map::new();
    for (ecu, pids) in elm.supported(0x09, &[])? {
        let mut d = Map::new();
        d.insert("supported".into(), json!(pids.iter().map(|p| format!("{:02X}", p)).collect::<Vec<_>>()));
        for p in pids {
            if [0x02, 0x04, 0x06, 0x0A, 0x0D, 0x0F, 0x08, 0x0B].contains(&p) {
                let v = elm.vehicle_info(p)?.shift_remove(&ecu).unwrap_or_default();
                let txt = if [0x06, 0x08, 0x0B].contains(&p) { hex_spaced(&v) } else { printable(&v) };
                d.insert(mode09_name(p), json!(txt));
            }
        }
        info.insert(ecu, Json::Object(d));
    }
    for (ecu, d) in &info {
        if let Some(vin) = d.get("VIN") {
            say(&format!("  VIN ({}): {}", ecu, vin.as_str().unwrap_or("")));
        }
    }
    rep.insert("service09".into(), Json::Object(info));

    // --- DTCs ---
    for (svc, label) in [(0x03, "stored"), (0x07, "pending"), (0x0A, "permanent")] {
        let (codes, r) = elm.dtcs(svc)?;
        let codes = serde_json::to_value(&codes).unwrap_or_default();
        let shown = if r.ok() { repr(&codes) } else { "not supported / no reply".into() };
        let val = if r.ok() {
            codes
        } else {
            let errs = r.errors();
            json!({"error": if errs.is_empty() { r.lines.clone() } else { errs }})
        };
        rep.insert(format!("dtc_{}", label), val);
        say(&format!("  DTCs {}: {}", label, shown));
    }

    // --- Service 02 freeze frame / Service 06 on-board monitors ---
    let ff = elm.supported(0x02, &[0x00])?;
    rep.insert("service02_freeze_frame_pids".into(), ids_json(&ff));
    let mids = if elm.is_can() { elm.supported(0x06, &[])? } else { Default::default() };
    rep.insert("service06_monitor_ids".into(), ids_json(&mids));
    say(&format!(
        "  Freeze-frame PIDs: {}, on-board monitor tests (06): {}",
        ff.values().map(Vec::len).sum::<usize>(),
        mids.values().map(Vec::len).sum::<usize>()
    ));

    // --- Throughput ---
    let tp = throughput(elm, say, 15)?;
    rep.insert("throughput".into(), tp);

    // --- UDS (manufacturer/ECU identification, read only) ---
    if elm.is_can() && !elm.is_29bit() {
        let mut uds = Map::new();
        for ecu in sup.keys() {
            let req = match u32::from_str_radix(ecu, 16) {
                Ok(n) => format!("{:03X}", n as i64 - 8),
                Err(_) => continue,
            };
            let mut found = Map::new();
            for (did, name) in UDS_DIDS {
                let (v, _nrc) = elm.uds_read(&req, *did)?;
                if let Some(v) = v {
                    found.insert(format!("{:04X} {}", did, name), json!(printable(&v)));
                }
            }
            say(&format!("  UDS 0x22 on {}: {} identification DIDs readable", ecu, found.len()));
            uds.insert(ecu.clone(), Json::Object(found));
        }
        elm.reset_header()?;
        rep.insert("uds_identification".into(), Json::Object(uds));
    }

    if sniff_seconds != 0.0 && elm.is_can() {
        let b = sniff(elm, sniff_seconds, say)?;
        rep.insert("bus_monitor".into(), b);
    }
    Ok(Json::Object(rep))
}

/// Python `statistics.median`.
fn median(xs: &[f64]) -> f64 {
    let mut v = xs.to_vec();
    v.sort_by(|a, b| a.partial_cmp(b).unwrap_or(std::cmp::Ordering::Equal));
    let n = v.len();
    if n % 2 == 1 {
        v[n / 2]
    } else {
        (v[n / 2 - 1] + v[n / 2]) / 2.0
    }
}

pub fn throughput(elm: &mut Elm327, say: &mut dyn FnMut(&str), n: usize) -> Result<Json, AdapterError> {
    let mut out = Map::new();
    let timed = |elm: &mut Elm327, hint: Option<u32>| -> Result<Vec<f64>, AdapterError> {
        let mut ts = Vec::new();
        for _ in 0..n {
            let t0 = Instant::now();
            let v = elm.read_pids(&[0x0C], 2.0, hint)?;
            if v.contains_key(&0x0C) {
                ts.push(t0.elapsed().as_secs_f64());
            }
        }
        Ok(ts)
    };
    let plain = timed(elm, None)?;
    let hinted = timed(elm, Some(1))?;
    if !plain.is_empty() {
        let m = median(&plain);
        out.insert("single_pid_ms".into(), json!(py::round(m * 1000.0, 1)));
        out.insert("single_pid_hz".into(), json!(py::round(1.0 / m, 1)));
    }
    if !hinted.is_empty() {
        out.insert("single_pid_with_count_hint_ms".into(), json!(py::round(median(&hinted) * 1000.0, 1)));
    }
    if elm.is_can() {
        let v = elm.read_pids(&[0x0C, 0x0D, 0x05, 0x04, 0x11, 0x0F], 2.0, None)?;
        out.insert("multi_pid_request".into(), json!(v.len() > 1));
        out.insert("multi_pid_returned".into(), json!(v.keys().map(|p| format!("{:02X}", p)).collect::<Vec<_>>()));
    }
    let out = Json::Object(out);
    say(&format!("  Throughput: {}", repr(&out)));
    Ok(out)
}

pub fn sniff(elm: &mut Elm327, seconds: f64, say: &mut dyn FnMut(&str)) -> Result<Json, AdapterError> {
    say(&format!("  Listening to the raw CAN bus for {} s (ATMA, silent)...", py::fixed(seconds, 0)));
    let lines = elm.monitor(seconds)?;
    if !lines.is_empty() && lines.iter().all(|l| l.trim() == "?") {
        say("  Adapter rejected ATMA ('?'): this adapter cannot monitor the raw bus.");
        return Ok(json!({"supported": false, "frames": 0, "frames_per_s": 0, "unique_ids": 0, "ids": {},
                         "other_lines": lines, "buffer_full": false}));
    }
    let hl = if elm.is_29bit() { 8 } else { 3 };
    let mut ids: indexmap::IndexMap<String, u64> = indexmap::IndexMap::new();
    let mut errors: Vec<String> = Vec::new();
    for l in &lines {
        let h = l.replace(' ', "");
        if h.len() > hl && h.bytes().all(|c| c.is_ascii_hexdigit()) {
            *ids.entry(h[..hl].to_uppercase()).or_insert(0) += 1;
        } else {
            errors.push(l.clone());
        }
    }
    let total: u64 = ids.values().sum();
    let mut sorted: Vec<(String, u64)> = ids.into_iter().collect();
    sorted.sort_by_key(|kv| std::cmp::Reverse(kv.1)); // stable: ties keep first-seen order
    let buffer_full = errors.iter().any(|e| e.to_uppercase().contains("BUFFER FULL"));
    let fps = py::round(total as f64 / seconds, 1);
    let unique = sorted.len();
    let res = json!({
        "supported": true, "frames": total, "frames_per_s": fps, "unique_ids": unique,
        "ids": Json::Object(sorted.into_iter().map(|(k, n)| (k, json!(n))).collect()),
        "other_lines": errors.iter().take(20).cloned().collect::<Vec<_>>(),
        "buffer_full": buffer_full,
    });
    say(&format!(
        "  Bus: {} frames, {} unique IDs, {} frames/s{}",
        total,
        unique,
        py::repr(fps),
        if buffer_full { " (adapter BUFFER FULL: it can't keep up with the whole bus)" } else { "" }
    ));
    Ok(res)
}
