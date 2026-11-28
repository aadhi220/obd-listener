//! Recorded drives in the four formats the dashboard replays:
//!
//! - head-unit and dashboard recordings: `time,channel,value` (long format, ISO local times)
//! - adapter-tool logs: `time,ecu,pid,name,value,unit,raw` (decoded again from the raw bytes)
//! - `stream --csv` logs: a wide table, one `ECU:PID name (unit)` column per PID
//! - Car Scanner exports: `"SECONDS";"PID";"VALUE";"UNITS"...`, seconds since local midnight of the date in the
//!   file name

use std::fs;
use std::path::Path;

use chrono::{NaiveDate, NaiveDateTime};

use crate::channels::{self, from_hex, Kind};
use crate::py;
use crate::value::Value;

#[derive(Debug, Clone, PartialEq)]
pub struct Event {
    /// Seconds from the start of the recording.
    pub t: f64,
    pub ch: String,
    pub v: Value,
}

#[derive(Debug)]
pub struct LoadError(pub String);

impl std::fmt::Display for LoadError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str(&self.0)
    }
}

impl std::error::Error for LoadError {}

fn err(s: impl Into<String>) -> LoadError {
    LoadError(s.into())
}

const CARSCANNER: &[(&str, &str)] = &[
    ("Engine RPM", "rpm"), ("Vehicle speed", "speed"), ("Engine coolant temperature", "coolant"),
    ("Intake air temperature", "iat"), ("Intake manifold absolute pressure", "map"),
    ("Calculated engine load value", "load"), ("Throttle position", "throttle"),
    ("Relative throttle position", "throttle_rel"), ("Absolute throttle position B", "throttle_b"),
    ("Commanded throttle actuator", "throttle_cmd"), ("Absolute pedal position D", "pedal_d"),
    ("Absolute pedal position E", "pedal_e"), ("Timing advance", "timing"),
    ("Short term fuel % trim - Bank 1", "stft"), ("Long term fuel % trim - Bank 1", "ltft"),
    ("Oxygen sensor 1 Bank 1 Voltage", "o2_b1s1"), ("Oxygen sensor 2 Bank 1 Voltage", "o2_b1s2"),
    ("Control module voltage", "voltage"), ("Barometric pressure", "baro"),
    ("Commanded evaporative purge", "purge"), ("Distance traveled with MIL on", "dist_mil"),
];

fn cs_fuel(v: &Value) -> &'static str {
    match v {
        Value::Float(f) if *f == 1.0 => "closed loop",
        Value::Float(f) if *f == 0.0 || *f == 2.0 => "open loop (load/decel)",
        _ => "open loop",
    }
}

fn file_name(path: &Path) -> String {
    path.file_name().map(|s| s.to_string_lossy().into_owned()).unwrap_or_default()
}

fn stem(path: &Path) -> String {
    path.file_stem().map(|s| s.to_string_lossy().into_owned()).unwrap_or_default()
}

/// `(start, events)`: the start is a Unix time; events are sorted by time and carry seconds from the start.
pub fn load_abs(path: &Path) -> Result<(f64, Vec<Event>), LoadError> {
    let bytes = fs::read(path).map_err(|e| err(e.to_string()))?;
    let first_line_end = bytes.iter().position(|c| *c == b'\n' || *c == b'\r').unwrap_or(bytes.len());
    let head = String::from_utf8_lossy(&bytes[..first_line_end]).into_owned();
    // (absolute time, channel, value)
    let mut ev: Vec<(f64, String, Value)> = Vec::new();
    if head.starts_with("\"SECONDS\";\"PID\"") {
        for (name, pts) in carscanner(path, &bytes)? {
            if let Some((_, cid)) = CARSCANNER.iter().find(|(n, _)| *n == name) {
                for (t, v) in pts {
                    if let Value::Float(f) = v {
                        let f = if *cid == "map" || *cid == "baro" { py::round(f * 6.89476, 1) } else { f };
                        ev.push((t, cid.to_string(), Value::Float(f)));
                    }
                }
            } else if name.starts_with("Fuel economizer") {
                for (t, v) in pts {
                    ev.push((t, "fuel_status".into(), Value::text(cs_fuel(&v))));
                }
            }
        }
    } else {
        let text = std::str::from_utf8(&bytes).map_err(|e| {
            err(format!("'utf-8' codec can't decode byte at position {}: invalid utf-8", e.valid_up_to()))
        })?;
        let rows = csv_rows(text, b',')?;
        if head.starts_with("time,ecu,pid") {
            for r in dict_rows(&rows) {
                let pid_s = r.get("pid").ok_or_else(|| err("KeyError: 'pid'"))?;
                let pid = i64::from_str_radix(pid_s.trim(), 16)
                    .map_err(|_| err(format!("invalid literal for int() with base 16: '{}'", pid_s)))?;
                let raw = r.get("raw").filter(|s| !s.is_empty());
                let Some(ch) = u8::try_from(pid).ok().and_then(channels::by_pid) else { continue };
                let Some(raw) = raw else { continue };
                let data = from_hex(raw).ok_or_else(|| err("non-hexadecimal number found in fromhex() arg"))?;
                let t = iso(r.get("time"))?;
                let v = channels::decode(ch.pid.unwrap(), &data);
                if let Some(v) = v {
                    ev.push((t, ch.id.to_string(), v));
                }
            }
        } else if head.starts_with("time,channel,value") {
            for r in dict_rows(&rows) {
                let chn = r.get("channel").ok_or_else(|| err("KeyError: 'channel'"))?;
                let known = channels::get(chn);
                if !(chn == "mark" || chn == "dtc_clear" || known.is_some_and(|c| c.pid.is_some())) {
                    continue;
                }
                let raw = r.get("value").ok_or_else(|| err("KeyError: 'value'"))?;
                let v = if known.is_none_or(|c| c.kind != Kind::Text) {
                    py::float(raw).map(Value::Float).unwrap_or_else(|| Value::text(raw))
                } else {
                    Value::text(raw)
                };
                ev.push((iso(r.get("time"))?, chn.to_string(), v));
            }
        } else {
            let Some(header) = rows.first() else { return Err(err(format!("no usable data in {}", file_name(path)))) };
            let mut cols: Vec<(usize, &'static channels::Channel)> = Vec::new();
            for (i, h) in header.iter().enumerate().skip(1) {
                let first = h.split(' ').next().unwrap_or("");
                let Some(pid_s) = first.split(':').nth(1) else { continue };
                let Some(pid) = py_int16(pid_s) else { continue };
                if let Some(c) = u8::try_from(pid).ok().and_then(channels::by_pid) {
                    cols.push((i, c));
                }
            }
            for r in &rows[1..] {
                let t = iso(r.first().map(String::as_str))?;
                for (i, c) in &cols {
                    let Some(cell) = r.get(*i).filter(|s| !s.is_empty()) else { continue };
                    let v = match py::float(cell.split(' ').next().unwrap_or("")) {
                        Some(f) => Some(Value::Float(f)),
                        None if c.kind == Kind::Text => Some(Value::text(cell.as_str())),
                        None => None,
                    };
                    if let Some(v) = v {
                        ev.push((t, c.id.to_string(), v));
                    }
                }
            }
        }
    }
    if ev.is_empty() {
        return Err(err(format!("no usable data in {}", file_name(path))));
    }
    ev.sort_by(|a, b| a.0.partial_cmp(&b.0).unwrap_or(std::cmp::Ordering::Equal));
    let glitches = speed_glitches(&ev);
    let ev: Vec<_> = ev.into_iter().enumerate().filter(|(i, _)| !glitches.contains(i)).map(|(_, e)| e).collect();
    let t0 = ev[0].0;
    Ok((t0, ev.into_iter().map(|(t, ch, v)| Event { t: t - t0, ch, v }).collect()))
}

/// A speed reading this far from both neighbours, on the same side of both, is a transmission glitch.
pub const SPEED_SPIKE_KMH: f64 = 15.0;
/// ...when the neighbours are this close in time (a real change of 15 km/h takes longer).
pub const SPEED_SPIKE_SECONDS: f64 = 3.0;

/// Indexes (into `ev`) of single speed readings that jump away and straight back, such as 57 → 118 → 52 km/h
/// within a second. The car can't do that, but a corrupted reply can, and one would show as the drive's top speed
/// or a hard acceleration.
fn speed_glitches(ev: &[(f64, String, Value)]) -> std::collections::HashSet<usize> {
    let speed: Vec<(usize, f64, f64)> = ev
        .iter()
        .enumerate()
        .filter(|(_, e)| e.1 == "speed")
        .filter_map(|(i, e)| Some((i, e.0, e.2.num()?)))
        .collect();
    speed
        .windows(3)
        .filter(|w| {
            let (a, b, c) = (w[0], w[1], w[2]);
            let (da, dc) = (b.2 - a.2, b.2 - c.2);
            c.1 - a.1 < SPEED_SPIKE_SECONDS && da.abs() > SPEED_SPIKE_KMH && dc.abs() > SPEED_SPIKE_KMH && da.signum() == dc.signum()
        })
        .map(|w| w[1].0)
        .collect()
}

#[cfg(test)]
mod speed_tests {
    use super::*;

    fn sp(t: f64, v: f64) -> (f64, String, Value) {
        (t, "speed".into(), Value::Float(v))
    }

    #[test]
    fn single_spikes_up_and_down_are_dropped() {
        let ev = vec![sp(0.0, 57.0), sp(0.6, 118.0), sp(1.3, 52.0), sp(2.0, 49.0), sp(2.5, 19.0), sp(3.0, 53.0)];
        let g = speed_glitches(&ev);
        assert!(g.contains(&1) && g.contains(&4) && g.len() == 2);
    }

    #[test]
    fn real_changes_are_kept() {
        // braking hard: each step is large but the speed doesn't come back
        let ev = vec![sp(0.0, 60.0), sp(0.5, 40.0), sp(1.0, 20.0), sp(1.5, 5.0)];
        assert!(speed_glitches(&ev).is_empty());
        // a jump and back, but over a long gap (adapter lost for a while): not judged
        let ev = vec![sp(0.0, 20.0), sp(5.0, 60.0), sp(10.0, 20.0)];
        assert!(speed_glitches(&ev).is_empty());
    }
}

/// Python `int(s, 16)` (surrounding whitespace, optional sign, `0x` prefix, underscores between digits).
fn py_int16(s: &str) -> Option<i64> {
    let t = s.trim();
    let (neg, t) = match t.strip_prefix('-') {
        Some(r) => (true, r),
        None => (false, t.strip_prefix('+').unwrap_or(t)),
    };
    let t = t.strip_prefix("0x").or_else(|| t.strip_prefix("0X")).unwrap_or(t);
    if t.is_empty() || t.starts_with('_') || t.ends_with('_') || t.contains("__") {
        return None;
    }
    let v = i64::from_str_radix(&t.replace('_', ""), 16).ok()?;
    Some(if neg { -v } else { v })
}

fn iso(s: Option<&str>) -> Result<f64, LoadError> {
    let s = s.ok_or_else(|| err("KeyError: 'time'"))?;
    py::iso_timestamp(s).ok_or_else(|| err(format!("Invalid isoformat string: '{}'", s)))
}

/// `csv.reader` rows. Blank lines give empty rows, which the callers treat as Python would.
fn csv_rows(text: &str, delim: u8) -> Result<Vec<Vec<String>>, LoadError> {
    let mut rdr = csv::ReaderBuilder::new()
        .has_headers(false)
        .flexible(true)
        .delimiter(delim)
        .from_reader(text.as_bytes());
    let mut out = Vec::new();
    for rec in rdr.records() {
        let rec = rec.map_err(|e| err(e.to_string()))?;
        out.push(rec.iter().map(str::to_string).collect());
    }
    Ok(out)
}

/// `csv.DictReader` over rows: keys from the first row, missing cells absent, empty rows skipped.
struct Row<'a>(std::collections::HashMap<&'a str, &'a str>);

impl<'a> Row<'a> {
    fn get(&self, k: &str) -> Option<&'a str> {
        self.0.get(k).copied()
    }
}

fn dict_rows(rows: &[Vec<String>]) -> impl Iterator<Item = Row<'_>> {
    let header: Vec<&str> = rows.first().map(|h| h.iter().map(String::as_str).collect()).unwrap_or_default();
    rows.iter().skip(1).filter(|r| !(r.is_empty() || r.len() == 1 && r[0].is_empty())).map(move |r| {
        let mut m = std::collections::HashMap::new();
        for (i, k) in header.iter().enumerate() {
            if let Some(v) = r.get(i) {
                m.insert(*k, v.as_str());
            }
        }
        Row(m)
    })
}

/// `{pid name: [(unix time, value)]}` from a Car Scanner export, names in first-seen order.
/// Numeric values are floats, others text.
fn carscanner(path: &Path, bytes: &[u8]) -> Result<Vec<(String, Vec<(f64, Value)>)>, LoadError> {
    let st = stem(path);
    let day = st
        .get(..10)
        .and_then(|d| NaiveDate::parse_from_str(d, "%Y-%m-%d").ok())
        .ok_or_else(|| err(format!("time data '{}' does not match format '%Y-%m-%d'", st.chars().take(10).collect::<String>())))?;
    let midnight: NaiveDateTime = day.and_hms_opt(0, 0, 0).unwrap();
    let text = String::from_utf8_lossy(bytes);
    let rows = csv_rows(&text, b';')?;
    let mut out: Vec<(String, Vec<(f64, Value)>)> = Vec::new();
    let mut last: Option<f64> = None;
    let mut offset = 0.0;
    for r in rows {
        if r.len() < 3 || r[0] == "SECONDS" {
            continue;
        }
        let Some(sec) = py::float(&r[0]) else { continue };
        if let Some(l) = last {
            if sec + offset < l - 3600.0 {
                offset += 86400.0; // crossed midnight
            }
        }
        last = Some(sec + offset);
        let dt = midnight + chrono::Duration::microseconds(timedelta_us(sec + offset));
        let t = py::local_timestamp(&dt);
        let v = py::float(&r[2]).map(Value::Float).unwrap_or_else(|| Value::text(r[2].as_str()));
        match out.iter_mut().find(|(n, _)| *n == r[1]) {
            Some((_, pts)) => pts.push((t, v)),
            None => out.push((r[1].clone(), vec![(t, v)])),
        }
    }
    Ok(out)
}

/// Microseconds in `timedelta(seconds=x)`: the whole seconds exactly, the fraction scaled by 1e6 in float
/// arithmetic and rounded half-even (on the total).
fn timedelta_us(x: f64) -> i64 {
    let whole = x.trunc();
    let us = (x - whole) * 1e6;
    let us_whole = us.trunc();
    let left = us - us_whole;
    let mut total = whole as i64 * 1_000_000 + us_whole as i64;
    let r = left.round();
    if (r - left).abs() == 0.5 {
        // exactly halfway: keep the total even
        if total % 2 != 0 {
            total += r as i64;
        } else {
            total += 0;
        }
    } else {
        total += r as i64;
    }
    total
}

#[cfg(test)]
mod tests {
    use super::*;

    fn write(name: &str, body: &str) -> std::path::PathBuf {
        let dir = std::env::temp_dir().join(format!("obdl-rec-{}", std::process::id()));
        fs::create_dir_all(&dir).unwrap();
        let p = dir.join(name);
        fs::write(&p, body).unwrap();
        p
    }

    #[test]
    fn long_format() {
        let p = write(
            "drive-1.csv",
            "time,channel,value\n2026-11-24T10:15:01.000,rpm,800.5\n2026-11-24T10:15:00.000,fuel_status,closed loop\n\
             2026-11-24T10:15:02.000,mark,brake\n2026-11-24T10:15:02.500,gear,3\n2026-11-24T10:15:03.000,monitor,00076100\n",
        );
        let (_, ev) = load_abs(&p).unwrap();
        assert_eq!(ev.len(), 4); // derived "gear" is skipped
        assert_eq!(ev[0].ch, "fuel_status");
        assert_eq!(ev[1].v, Value::Float(800.5));
        assert_eq!(ev[1].t, 1.0);
        assert_eq!(ev[2].v, Value::text("brake"));
        assert_eq!(ev[3].v, Value::text("00076100"));
    }

    #[test]
    fn ecu_format() {
        let p = write(
            "ecu.csv",
            "time,ecu,pid,name,value,unit,raw\n2026-11-24T10:15:00,7E8,0D,Vehicle speed,40,km/h,28\n\
             2026-11-24T10:15:00.5,7E8,0C,Engine RPM,800,rpm,0C80\n",
        );
        let (_, ev) = load_abs(&p).unwrap();
        assert_eq!(ev[0].v, Value::Int(40));
        assert_eq!(ev[1].v, Value::Float(800.0));
    }

    #[test]
    fn wide_and_carscanner() {
        let p = write(
            "wide.csv",
            "time,7E8:0C Engine RPM (rpm),7E8:03 Fuel system status ()\n2026-11-24T10:15:00,812.25 rpm,closed loop\n",
        );
        let (_, ev) = load_abs(&p).unwrap();
        assert_eq!(ev.len(), 2);
        let p = write(
            "2026-09-01 19-04-55.csv",
            "\"SECONDS\";\"PID\";\"VALUE\";\"UNITS\";\n\"68695.1\";\"Engine RPM\";\"812\";\"rpm\";\n\
             \"68695.2\";\"Intake manifold absolute pressure\";\"4.5\";\"psi\";\n\"68695.3\";\"Fuel economizer (based on fuel system status)\";\"1\";\"\";\n",
        );
        let (t0, ev) = load_abs(&p).unwrap();
        assert!(t0 > 1e9);
        assert_eq!(ev[1].v, Value::Float(31.0));
        assert_eq!(ev[2].v, Value::text("closed loop"));
    }

    #[test]
    fn empty_is_error() {
        let p = write("empty.csv", "time,channel,value\n");
        assert!(load_abs(&p).unwrap_err().0.contains("no usable data"));
    }
}
