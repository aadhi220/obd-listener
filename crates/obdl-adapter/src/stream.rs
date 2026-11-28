//! Live stream: poll supported Service 01 PIDs as fast as the adapter allows.

use std::collections::BTreeMap;
use std::io::Write;
use std::time::Instant;

use obdl_core::decoders::{decode_pid, is_support_pid, nbytes, pid, pid_name};
use obdl_core::{py, Value};

use crate::console;
use crate::elm::Elm327;
use crate::error::AdapterError;

/// CAN allows up to 6 PIDs per request; only batch PIDs whose reply length we know.
pub fn plan_batches(elm: &mut Elm327, pids: &[u8]) -> Result<Vec<Vec<u8>>, AdapterError> {
    if !elm.is_can() {
        return Ok(pids.iter().map(|p| vec![*p]).collect());
    }
    let test = if pids.contains(&0x0C) && pids.contains(&0x0D) {
        elm.read_pids(&[0x0C, 0x0D], 2.0, None)?
    } else {
        Default::default()
    };
    if !test.is_empty() && test.len() < 2 {
        return Ok(pids.iter().map(|p| vec![*p]).collect()); // adapter/ECU can't do multi-PID
    }
    let fixed: Vec<u8> = pids.iter().copied().filter(|p| nbytes(*p).is_some_and(|n| n > 0)).collect();
    let loose = pids.iter().copied().filter(|p| !fixed.contains(p));
    Ok(fixed.chunks(6).map(<[u8]>::to_vec).chain(loose.map(|p| vec![p])).collect())
}

fn val_str(v: &Option<Value>) -> String {
    v.as_ref().map(Value::py_str).unwrap_or_else(|| "None".into())
}

/// One CSV field as Python's csv writer would quote it.
fn csv_field(s: &str) -> String {
    if s.contains([',', '"', '\r', '\n']) {
        format!("\"{}\"", s.replace('"', "\"\""))
    } else {
        s.to_string()
    }
}

fn csv_row(fields: &[String]) -> String {
    if fields.len() == 1 && fields[0].is_empty() {
        return "\"\"\r\n".into();
    }
    let mut s = fields.iter().map(|f| csv_field(f)).collect::<Vec<_>>().join(",");
    s.push_str("\r\n");
    s
}

type Key = (String, u8);

/// Stream the given PIDs (default: all supported) until `duration` seconds pass or Ctrl+C.
pub fn run(
    elm: &mut Elm327,
    pids: Option<&[u8]>,
    csv_path: Option<&str>,
    duration: Option<f64>,
    quiet: bool,
) -> Result<(), AdapterError> {
    console::enable_ansi();
    println!("Connecting to the car...");
    let (ok, lines) = elm.connect_vehicle(20.0)?;
    if !ok {
        println!("No reply from the car: {}", lines.join(" | "));
        return Ok(());
    }
    let sup = elm.supported(0x01, &[])?;
    let mut all: Vec<u8> = sup.values().flatten().copied().filter(|p| !is_support_pid(*p)).collect();
    all.sort_unstable();
    all.dedup();
    let wanted: Vec<u8> = pids.unwrap_or(&[]).iter().copied().filter(|p| all.contains(p)).collect();
    let pids = if pids.is_none_or(|p| p.is_empty()) || wanted.is_empty() { all.clone() } else { wanted };
    let batches = plan_batches(elm, &pids)?;
    println!(
        "Protocol {}; streaming {} PIDs in {} requests per cycle",
        elm.protocol_name,
        pids.len(),
        batches.len()
    );

    let mut latest: BTreeMap<Key, (Option<Value>, &'static str)> = BTreeMap::new();
    let mut counts: BTreeMap<Key, u64> = BTreeMap::new();
    let mut fh = match csv_path {
        Some(p) => Some(std::io::BufWriter::new(std::fs::File::create(p)?)),
        None => None,
    };
    let mut cols: Vec<Key> = Vec::new();
    let start = Instant::now();
    let mut cycles: u64 = 0;
    let mut last_draw: Option<Instant> = None;
    console::catch_ctrl_c();
    let result = (|| -> Result<(), AdapterError> {
        while duration.is_none_or(|d| start.elapsed().as_secs_f64() < d) {
            for b in &batches {
                if console::interrupted() {
                    return Ok(());
                }
                let vals = elm.read_pids(b, 1.5, None)?;
                for (pid, per_ecu) in vals {
                    for (ecu, raw) in per_ecu {
                        let (v, unit) = decode_pid(pid, &raw);
                        latest.insert((ecu.clone(), pid), (v, unit));
                        *counts.entry((ecu, pid)).or_insert(0) += 1;
                    }
                }
            }
            if console::interrupted() {
                return Ok(());
            }
            cycles += 1;
            if let Some(f) = fh.as_mut() {
                if cols.is_empty() && !latest.is_empty() {
                    cols = latest.keys().cloned().collect();
                    let mut head = vec!["time".to_string()];
                    head.extend(cols.iter().map(|(e, p)| {
                        format!("{}:{:02X} {} ({})", e, p, pid_name(*p), pid(*p).map(|x| x.unit).unwrap_or(""))
                    }));
                    f.write_all(csv_row(&head).as_bytes())?;
                }
                let now = py::iso_millis(&chrono::Local::now().naive_local());
                let mut row = vec![now];
                row.extend(cols.iter().map(|k| match latest.get(k) {
                    Some((Some(v), _)) => v.py_str(),
                    _ => String::new(),
                }));
                f.write_all(csv_row(&row).as_bytes())?;
            }
            if !quiet && last_draw.is_none_or(|t| t.elapsed().as_secs_f64() > 0.25) {
                last_draw = Some(Instant::now());
                draw(&latest, &counts, cycles, start.elapsed().as_secs_f64(), elm);
            }
        }
        Ok(())
    })();
    if let Some(mut f) = fh.take() {
        let _ = f.flush();
    }
    result?;
    let el = start.elapsed().as_secs_f64();
    println!(
        "\nStopped after {} cycles in {} s ({} full cycles/s).{}",
        cycles,
        py::fixed(el, 1),
        py::fixed(cycles as f64 / el, 2),
        csv_path.map(|p| format!(" CSV saved to {}", p)).unwrap_or_default()
    );
    Ok(())
}

fn draw(
    latest: &BTreeMap<Key, (Option<Value>, &'static str)>,
    counts: &BTreeMap<Key, u64>,
    cycles: u64,
    elapsed: f64,
    elm: &Elm327,
) {
    let e = elapsed.max(1e-6);
    let mut out = vec![
        "\x1b[H\x1b[J".to_string(),
        format!(
            "OBD live  |  {}  |  {:>6} s  |  {} cycles/s  |  Ctrl+C to stop",
            elm.protocol_name,
            py::fixed(elapsed, 1),
            py::fixed(cycles as f64 / e, 2)
        ),
        String::new(),
    ];
    out.push(format!("{:<4} {:<4} {:<40} {:>24} {:<8} {:>5}", "ECU", "PID", "Name", "Value", "Unit", "Hz"));
    for ((ecu, p), (v, unit)) in latest {
        let hz = counts.get(&(ecu.clone(), *p)).copied().unwrap_or(0) as f64 / e;
        let name: String = pid_name(*p).chars().take(40).collect();
        let val: String = val_str(v).chars().take(24).collect();
        let unit: String = unit.chars().take(8).collect();
        out.push(format!("{:<4} {:02X}   {:<40} {:>24} {:<8} {:>5}", ecu, p, name, val, unit, py::fixed(hz, 1)));
    }
    let mut so = std::io::stdout().lock();
    let _ = writeln!(so, "{}", out.join("\n"));
    let _ = so.flush();
}
