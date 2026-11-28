//! Small command-line tools: MARK presses in recordings, a layout sanity check, and the derived-channel trace the
//! parity harness compares.

use std::collections::{HashMap, HashSet};
use std::path::{Path, PathBuf};

use obdl_core::channels::{self, Derived};
use obdl_core::recording::load_abs;
use obdl_core::{py, Value};
use serde_json::{json, Value as J};

const SHOW: &[&str] = &["rpm", "speed", "pedal_d", "throttle_cmd", "throttle", "map", "stft", "ltft", "o2_b1s1", "fuel_status", "coolant"];

fn csv_files(p: &Path) -> Vec<PathBuf> {
    if p.is_dir() {
        let mut v: Vec<PathBuf> = std::fs::read_dir(p)
            .map(|rd| rd.flatten().map(|e| e.path()).filter(|f| f.extension().is_some_and(|x| x.eq_ignore_ascii_case("csv"))).collect())
            .unwrap_or_default();
        v.sort();
        v
    } else {
        vec![p.to_path_buf()]
    }
}

/// `obd-listener marks <file|folder> [--window S]`: what the car was doing around each MARK press.
pub fn marks(args: &[String]) -> i32 {
    let mut window = 10.0;
    let mut path = None;
    let mut it = args.iter();
    while let Some(a) = it.next() {
        match a.as_str() {
            "--window" => window = it.next().and_then(|s| py::float(s)).unwrap_or(10.0),
            "-h" | "--help" => {
                println!("usage: obd-listener marks PATH [--window SECONDS]\n\nList MARK presses in head-unit recordings with what the car was doing around each one.");
                return 0;
            }
            _ => path = Some(PathBuf::from(a)),
        }
    }
    let Some(path) = path else {
        eprintln!("usage: obd-listener marks PATH [--window SECONDS]");
        return 2;
    };
    for f in csv_files(&path) {
        if let Err(e) = mark_report(&f, window) {
            eprintln!("{}: {}", f.display(), e);
            return 1;
        }
    }
    0
}

fn mark_report(path: &Path, window: f64) -> Result<(), String> {
    let mut rdr = csv::ReaderBuilder::new().flexible(true).from_path(path).map_err(|e| e.to_string())?;
    let headers = rdr.headers().map_err(|e| e.to_string())?.clone();
    let col = |n: &str| headers.iter().position(|h| h == n);
    let (ti, ci, vi) = (col("time").ok_or("no time column")?, col("channel").ok_or("no channel column")?, col("value").ok_or("no value column")?);
    let mut rows: Vec<(f64, String, Value)> = Vec::new();
    for rec in rdr.records() {
        let rec = rec.map_err(|e| e.to_string())?;
        let raw = rec.get(vi).unwrap_or("");
        let v = py::float(raw).map(Value::Float).unwrap_or_else(|| Value::text(raw));
        let t = py::iso_timestamp(rec.get(ti).unwrap_or("")).ok_or("bad time")?;
        rows.push((t, rec.get(ci).unwrap_or("").to_string(), v));
    }
    let marks: Vec<(f64, &Value)> = rows.iter().filter(|(_, c, _)| c == "mark").map(|(t, _, v)| (*t, v)).collect();
    let name = path.file_name().map(|s| s.to_string_lossy().into_owned()).unwrap_or_default();
    println!("\n### {}: {} readings, {} mark(s)", name, rows.len(), marks.len());
    for (t0, label) in marks {
        println!("\n  MARK '{}' at {}", label.py_str(), py::from_timestamp(t0).format("%H:%M:%S"));
        let head: Vec<String> = std::iter::once("t").chain(SHOW.iter().copied()).map(|c| format!("{:>12}", c)).collect();
        println!("    {}", head.join("  "));
        let w = window as i64;
        let mut dt = -w;
        while dt <= w {
            let t = t0 + dt as f64;
            let mut cells = Vec::new();
            for c in SHOW {
                let mut best: Option<(f64, &Value)> = None;
                for (tt, cc, v) in &rows {
                    if cc == c && (tt - t).abs() <= 1.0 {
                        let d = (tt - t).abs();
                        if best.is_none_or(|(bd, bv)| d < bd || (d == bd && v.cmp_num(bv) == Some(std::cmp::Ordering::Less))) {
                            best = Some((d, v));
                        }
                    }
                }
                cells.push(match best.map(|(_, v)| v) {
                    Some(Value::Float(f)) => format!("{:>12.2}", f),
                    Some(v) => format!("{:>12}", v.py_str().chars().take(12).collect::<String>()),
                    None => format!("{:>12}", ""),
                });
            }
            let sign = if dt >= 0 { format!("+{}", dt) } else { dt.to_string() };
            println!("    {:>12}{}", sign, cells.iter().map(|x| format!("  {}", x)).collect::<String>());
            dt += 2;
        }
    }
    Ok(())
}

const TYPES: &[&str] = &["dial", "bar", "number", "chart", "lamp", "text", "dtc"];

/// Problems in one layout: widgets outside the canvas, overlaps, unknown widget types or channels.
pub fn layout_problems(l: &J) -> Result<(String, Vec<String>), String> {
    let cv = l.get("canvas").ok_or("no canvas")?;
    let (w_, h_) = (cv.get("w").and_then(J::as_f64).ok_or("no canvas.w")?, cv.get("h").and_then(J::as_f64).ok_or("no canvas.h")?);
    let pages = l.get("pages").and_then(J::as_array).ok_or("no pages")?;
    let mut problems = Vec::new();
    let mut n = 0;
    for p in pages {
        let pname = p.get("name").map(|v| v.as_str().map(str::to_string).unwrap_or_else(|| v.to_string())).unwrap_or_default();
        let ws = p.get("widgets").and_then(J::as_array).ok_or("no widgets")?;
        n += ws.len();
        let f = |w: &J, k: &str| w.get(k).and_then(J::as_f64).unwrap_or(0.0);
        let id = |w: &J| w.get("id").map(|v| v.as_str().map(str::to_string).unwrap_or_else(|| v.to_string())).unwrap_or_default();
        for w in ws {
            if f(w, "x") < 0.0 || f(w, "y") < 0.0 || f(w, "x") + f(w, "w") > w_ || f(w, "y") + f(w, "h") > h_ {
                problems.push(format!("{}/{} outside canvas", pname, id(w)));
            }
            let ty = w.get("type").and_then(J::as_str).unwrap_or("");
            if !TYPES.contains(&ty) {
                problems.push(format!("{}/{} unknown type {}", pname, id(w), ty));
            }
            let chans: Vec<String> = if ty == "chart" {
                let s = match w.get("channels") {
                    Some(J::String(s)) => s.clone(),
                    Some(J::Null) | None => String::new(),
                    Some(v) => v.to_string(),
                };
                s.split(',').map(|c| c.trim().to_string()).filter(|c| !c.is_empty()).collect()
            } else {
                w.get("channel").and_then(J::as_str).filter(|c| !c.is_empty()).map(|c| vec![c.to_string()]).unwrap_or_default()
            };
            for c in chans {
                if channels::get(&c).is_none() {
                    problems.push(format!("{}/{} unknown channel {}", pname, id(w), c));
                }
            }
        }
        for (i, a) in ws.iter().enumerate() {
            for b in &ws[i + 1..] {
                if f(a, "x") < f(b, "x") + f(b, "w") && f(b, "x") < f(a, "x") + f(a, "w") && f(a, "y") < f(b, "y") + f(b, "h") && f(b, "y") < f(a, "y") + f(a, "h") {
                    problems.push(format!("{}: {} overlaps {}", pname, id(a), id(b)));
                }
            }
        }
    }
    let num = |x: f64| if x.fract() == 0.0 { format!("{}", x as i64) } else { py::repr(x) };
    Ok((format!("{}x{}  {} page(s), {} widgets", num(w_), num(h_), pages.len(), n), problems))
}

/// `obd-listener check-layouts`: sanity-check the bundled layouts.
pub fn check_layouts() -> i32 {
    let mut ok = true;
    let mut files = crate::paths::bundled();
    files.sort_by(|a, b| a.0.cmp(&b.0));
    for (name, raw) in files {
        let stem = name.trim_end_matches(".json");
        let res = serde_json::from_slice::<J>(&raw).map_err(|e| e.to_string()).and_then(|l| layout_problems(&l));
        match res {
            Ok((desc, problems)) => {
                println!("{:22} {}  {}", stem, desc, if problems.is_empty() { "OK".into() } else { problems.join("; ") });
                ok &= problems.is_empty();
            }
            Err(e) => {
                println!("{:22} {}", stem, e);
                ok = false;
            }
        }
    }
    if ok { 0 } else { 1 }
}

/// `obd-listener dev derive <file>`: every derived value each event of a recording produces, one JSON line per
/// event that produced any (the parity harness diffs this).
pub fn derive_trace(args: &[String]) -> i32 {
    let Some(path) = args.first() else {
        eprintln!("usage: obd-listener dev derive FILE");
        return 2;
    };
    let (_, ev) = match load_abs(Path::new(path)) {
        Ok(x) => x,
        Err(e) => {
            println!("{}", json!({"error": e.0}));
            return 1;
        }
    };
    let mut vals: HashMap<String, Value> = HashMap::new();
    let mut d = Derived::new();
    let mut out = std::io::BufWriter::new(std::io::stdout().lock());
    for (i, e) in ev.iter().enumerate() {
        vals.insert(e.ch.clone(), e.v.clone());
        let changed: HashSet<String> = std::iter::once(e.ch.clone()).collect();
        let res = d.compute(&vals, &changed, e.t);
        if res.is_empty() {
            continue;
        }
        let mut m = serde_json::Map::new();
        for (k, v) in &res {
            m.insert(k.to_string(), v.to_json());
            vals.insert(k.to_string(), v.clone());
        }
        use std::io::Write;
        let _ = writeln!(out, "{}", json!({"i": i, "t": e.t, "out": m}));
    }
    0
}

#[cfg(test)]
mod tests {
    #[test]
    fn bundled_layouts_are_sound() {
        for (name, raw) in crate::paths::bundled() {
            let l: serde_json::Value = serde_json::from_slice(&raw).unwrap();
            let (_, problems) = super::layout_problems(&l).unwrap();
            assert!(problems.is_empty(), "{}: {:?}", name, problems);
            assert_eq!(l.get("builtin"), Some(&serde_json::Value::Bool(true)), "{} is not marked built-in", name);
        }
    }
}
