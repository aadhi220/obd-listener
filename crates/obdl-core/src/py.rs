//! Number, time and text rules that the dashboard's JSON depends on.
//!
//! Recordings and the analysis output were defined by a Python implementation, and recordings written by it are
//! still read here, so these helpers follow Python's rules exactly: `round()` is round-half-even on the binary
//! value, float `sum()` is Neumaier-compensated, `float()` accepts surrounding whitespace, naive timestamps are
//! local time, and `fromtimestamp` rounds to the microsecond half-even.

use chrono::{DateTime, Local, NaiveDate, NaiveDateTime, NaiveTime, TimeZone, Timelike};

/// Python `repr(float)`.
pub fn repr(x: f64) -> String {
    if x.is_nan() {
        return "nan".into();
    }
    if x.is_infinite() {
        return if x > 0.0 { "inf".into() } else { "-inf".into() };
    }
    if x == 0.0 {
        return if x.is_sign_negative() { "-0.0".into() } else { "0.0".into() };
    }
    // shortest round-trip digits and the decimal exponent
    let e = format!("{:e}", x);
    let (mant, exp) = e.split_once('e').unwrap();
    let exp: i32 = exp.parse().unwrap();
    let neg = mant.starts_with('-');
    let digits: String = mant.chars().filter(|c| c.is_ascii_digit()).collect();
    let decpt = exp + 1;
    let mut out = String::new();
    if neg {
        out.push('-');
    }
    if decpt <= -4 || decpt > 16 {
        out.push_str(&digits[..1]);
        if digits.len() > 1 {
            out.push('.');
            out.push_str(&digits[1..]);
        }
        out.push('e');
        out.push(if exp < 0 { '-' } else { '+' });
        out.push_str(&format!("{:02}", exp.abs()));
    } else if decpt <= 0 {
        out.push_str("0.");
        for _ in 0..(-decpt) {
            out.push('0');
        }
        out.push_str(&digits);
    } else {
        let d = decpt as usize;
        if digits.len() <= d {
            out.push_str(&digits);
            for _ in digits.len()..d {
                out.push('0');
            }
            out.push_str(".0");
        } else {
            out.push_str(&digits[..d]);
            out.push('.');
            out.push_str(&digits[d..]);
        }
    }
    out
}

/// Python `round(x, n)` for a float.
pub fn round(x: f64, n: i32) -> f64 {
    if !x.is_finite() {
        return x;
    }
    if n <= 0 {
        let p = 10f64.powi(-n);
        return (x / p).round_ties_even() * p;
    }
    let s = format!("{:.*}", n as usize, x);
    s.parse().unwrap_or(x)
}

/// Python `round(x)`: an int, ties to even.
pub fn round0(x: f64) -> i64 {
    x.round_ties_even() as i64
}

/// Python `format(x, ".Nf")`.
pub fn fixed(x: f64, n: usize) -> String {
    format!("{:.*}", n, x)
}

/// Python `sum()` over floats (3.12+: Neumaier compensated summation).
pub fn sum<I: IntoIterator<Item = f64>>(it: I) -> f64 {
    let mut f = 0.0f64;
    let mut c = 0.0f64;
    for x in it {
        let t = f + x;
        if f.abs() >= x.abs() {
            c += (f - t) + x;
        } else {
            c += (x - t) + f;
        }
        f = t;
    }
    if c != 0.0 && c.is_finite() {
        f += c;
    }
    f
}

/// Exactly rounded sum (Shewchuk / `math.fsum`).
pub fn fsum<I: IntoIterator<Item = f64>>(it: I) -> f64 {
    let mut partials: Vec<f64> = Vec::new();
    for mut x in it {
        let mut i = 0;
        for j in 0..partials.len() {
            let mut y = partials[j];
            if x.abs() < y.abs() {
                std::mem::swap(&mut x, &mut y);
            }
            let hi = x + y;
            let lo = y - (hi - x);
            if lo != 0.0 {
                partials[i] = lo;
                i += 1;
            }
            x = hi;
        }
        partials.truncate(i);
        partials.push(x);
    }
    // sum the partials from the top with correct rounding of halfway cases
    let mut n = partials.len();
    if n == 0 {
        return 0.0;
    }
    n -= 1;
    let mut hi = partials[n];
    let mut lo = 0.0;
    while n > 0 {
        let x = hi;
        n -= 1;
        let y = partials[n];
        hi = x + y;
        let yr = hi - x;
        lo = y - yr;
        if lo != 0.0 {
            break;
        }
    }
    if n > 0 && ((lo < 0.0 && partials[n - 1] < 0.0) || (lo > 0.0 && partials[n - 1] > 0.0)) {
        let y = lo * 2.0;
        let x = hi + y;
        let yr = x - hi;
        if y == yr {
            hi = x;
        }
    }
    hi
}

/// `statistics.mean` (exact sum, one rounding of the quotient is close enough here).
pub fn mean(xs: &[f64]) -> f64 {
    fsum(xs.iter().copied()) / xs.len() as f64
}

/// `statistics.pstdev`.
pub fn pstdev(xs: &[f64]) -> f64 {
    let m = mean(xs);
    let ss = fsum(xs.iter().map(|x| (x - m) * (x - m)));
    // the exact-mean correction Python applies: subtract (sum of deviations)^2 / n
    let dev = fsum(xs.iter().map(|x| x - m));
    let ss = ss - dev * dev / xs.len() as f64;
    (ss / xs.len() as f64).max(0.0).sqrt()
}

/// Python `float(s)`: None where Python raises ValueError.
pub fn float(s: &str) -> Option<f64> {
    let t = s.trim();
    if t.is_empty() {
        return None;
    }
    let cleaned;
    let t = if t.contains('_') {
        // underscores are allowed only between digits
        let b = t.as_bytes();
        for (i, &c) in b.iter().enumerate() {
            if c == b'_' && !(i > 0 && i + 1 < b.len() && b[i - 1].is_ascii_digit() && b[i + 1].is_ascii_digit()) {
                return None;
            }
        }
        cleaned = t.replace('_', "");
        cleaned.as_str()
    } else {
        t
    };
    let lower = t.to_ascii_lowercase();
    let body = lower.trim_start_matches(['+', '-']);
    if matches!(body, "inf" | "infinity" | "nan") {
        if lower.len() - body.len() > 1 {
            return None;
        }
        let neg = lower.starts_with('-');
        return Some(match body {
            "nan" => f64::NAN,
            _ if neg => f64::NEG_INFINITY,
            _ => f64::INFINITY,
        });
    }
    // Rust accepts a few spellings Python doesn't ("infinity" handled above); digits must be present
    if !t.bytes().any(|c| c.is_ascii_digit()) {
        return None;
    }
    t.parse::<f64>().ok()
}

/// Seconds since the epoch for a naive local time, as Python's `datetime.timestamp()` computes it:
/// whole seconds from the local calendar, plus microseconds / 1e6.
pub fn local_timestamp(dt: &NaiveDateTime) -> f64 {
    let us = dt.and_utc().timestamp_subsec_micros();
    let whole = dt.with_nanosecond(0).unwrap();
    let secs = match Local.from_local_datetime(&whole) {
        chrono::LocalResult::Single(t) => t.timestamp(),
        chrono::LocalResult::Ambiguous(a, _) => a.timestamp(),
        chrono::LocalResult::None => {
            // a time skipped by a DST change: Python shifts it forward by the gap
            let later = whole + chrono::Duration::hours(1);
            Local.from_local_datetime(&later).earliest().map(|t| t.timestamp() - 3600).unwrap_or(0)
        }
    };
    secs as f64 + us as f64 / 1e6
}

/// Python `datetime.fromisoformat(s).timestamp()`: naive times are local.
pub fn iso_timestamp(s: &str) -> Option<f64> {
    let s = s.trim_end();
    let b = s.as_bytes();
    if b.len() < 10 || b[4] != b'-' || b[7] != b'-' {
        return None;
    }
    let date = NaiveDate::from_ymd_opt(num(&s[0..4])? as i32, num(&s[5..7])?, num(&s[8..10])?)?;
    let mut rest = &s[10..];
    let mut time = NaiveTime::MIN;
    let mut offset: Option<i32> = None;
    if !rest.is_empty() {
        // any one character separates date and time
        let sep_len = rest.chars().next()?.len_utf8();
        rest = &rest[sep_len..];
        // split off a UTC offset
        let tz_at = rest.find(['+', '-', 'Z', 'z']);
        let (tpart, tz) = match tz_at {
            Some(i) => (&rest[..i], Some(&rest[i..])),
            None => (rest, None),
        };
        time = parse_time(tpart)?;
        if let Some(tz) = tz {
            offset = Some(parse_offset(tz)?);
        }
    }
    let dt = NaiveDateTime::new(date, time);
    match offset {
        None => Some(local_timestamp(&dt)),
        Some(off) => {
            let utc = dt - chrono::Duration::seconds(off as i64);
            let us = utc.and_utc().timestamp_micros();
            Some(us as f64 / 1e6)
        }
    }
}

fn num(s: &str) -> Option<u32> {
    if s.is_empty() || !s.bytes().all(|c| c.is_ascii_digit()) {
        return None;
    }
    s.parse().ok()
}

fn parse_time(t: &str) -> Option<NaiveTime> {
    let (hms, frac) = match t.find(['.', ',']) {
        Some(i) => (&t[..i], Some(&t[i + 1..])),
        None => (t, None),
    };
    let parts: Vec<&str> = if hms.contains(':') {
        hms.split(':').collect()
    } else {
        // basic format: HH, HHMM, HHMMSS
        (0..hms.len()).step_by(2).map(|i| &hms[i..(i + 2).min(hms.len())]).collect()
    };
    if parts.is_empty() || parts.len() > 3 || parts.iter().any(|p| p.len() != 2) {
        return None;
    }
    let h = num(parts[0])?;
    let m = if parts.len() > 1 { num(parts[1])? } else { 0 };
    let sec = if parts.len() > 2 { num(parts[2])? } else { 0 };
    let mut us = 0u32;
    if let Some(f) = frac {
        if f.is_empty() || !f.bytes().all(|c| c.is_ascii_digit()) || parts.len() < 3 {
            return None;
        }
        let f6: String = f.chars().chain(std::iter::repeat('0')).take(6).collect();
        us = f6.parse().ok()?;
    }
    NaiveTime::from_hms_micro_opt(h, m, sec, us)
}

fn parse_offset(tz: &str) -> Option<i32> {
    if tz == "Z" || tz == "z" {
        return Some(0);
    }
    let sign = if tz.starts_with('-') { -1 } else { 1 };
    let body = &tz[1..];
    let digits: String = body.chars().filter(|c| *c != ':').collect();
    if digits.len() < 2 || !digits.bytes().all(|c| c.is_ascii_digit()) {
        return None;
    }
    let h: i32 = digits[0..2].parse().ok()?;
    let m: i32 = if digits.len() >= 4 { digits[2..4].parse().ok()? } else { 0 };
    let s: i32 = if digits.len() >= 6 { digits[4..6].parse().ok()? } else { 0 };
    Some(sign * (h * 3600 + m * 60 + s))
}

/// Python `datetime.fromtimestamp(t)`: local time, rounded half-even to the microsecond.
pub fn from_timestamp(t: f64) -> NaiveDateTime {
    let mut int = t.trunc();
    let mut frac = (t - int) * 1e6;
    frac = frac.round_ties_even();
    if frac >= 1e6 {
        frac -= 1e6;
        int += 1.0;
    } else if frac < 0.0 {
        frac += 1e6;
        int -= 1.0;
    }
    let utc = DateTime::from_timestamp(int as i64, (frac as u32) * 1000).unwrap_or_default();
    utc.with_timezone(&Local).naive_local()
}

/// `datetime.isoformat(timespec="milliseconds")`.
pub fn iso_millis(dt: &NaiveDateTime) -> String {
    dt.format("%Y-%m-%dT%H:%M:%S%.3f").to_string()
}

/// `os.stat().st_mtime` from a modification time: whole seconds plus nanoseconds * 1e-9.
pub fn mtime(m: std::time::SystemTime) -> f64 {
    match m.duration_since(std::time::UNIX_EPOCH) {
        Ok(d) => d.as_secs() as f64 + d.subsec_nanos() as f64 * 1e-9,
        Err(e) => {
            let d = e.duration();
            let (s, n) = if d.subsec_nanos() > 0 {
                (-(d.as_secs() as i64) - 1, 1_000_000_000 - d.subsec_nanos())
            } else {
                (-(d.as_secs() as i64), 0)
            };
            s as f64 + n as f64 * 1e-9
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn reprs() {
        assert_eq!(repr(1.0), "1.0");
        assert_eq!(repr(0.1), "0.1");
        assert_eq!(repr(-3.125), "-3.125");
        assert_eq!(repr(1e-5), "1e-05");
        assert_eq!(repr(0.0001), "0.0001");
        assert_eq!(repr(1e16), "1e+16");
        assert_eq!(repr(1234567890123456.0), "1234567890123456.0");
        assert_eq!(repr(1.5e300), "1.5e+300");
        assert_eq!(repr(800.0), "800.0");
    }

    #[test]
    fn rounding() {
        assert_eq!(round(2.675, 2), 2.67); // binary value is below the tie
        assert_eq!(round(0.125, 2), 0.12); // exact tie: to even
        assert_eq!(round(0.375, 2), 0.38);
        assert_eq!(round0(2.5), 2);
        assert_eq!(round0(3.5), 4);
        assert_eq!(round0(-0.5), 0);
        assert_eq!(fixed(0.0625, 3), "0.062");
    }

    #[test]
    fn sums() {
        assert_eq!(sum([0.1; 10]), 1.0);
        assert_eq!(fsum([1e100, 1.0, -1e100, 1e-100]), 1.0);
    }

    #[test]
    fn floats() {
        assert_eq!(float(" 12.5 "), Some(12.5));
        assert_eq!(float("1_000"), Some(1000.0));
        assert_eq!(float("abc"), None);
        assert_eq!(float(""), None);
        assert!(float("nan").unwrap().is_nan());
        assert_eq!(float("-Infinity"), Some(f64::NEG_INFINITY));
        assert_eq!(float("1."), Some(1.0));
        assert_eq!(float("."), None);
    }

    #[test]
    fn iso() {
        assert_eq!(iso_timestamp("2026-11-24T10:15:00+00:00"), Some(1795515300.0));
        assert_eq!(iso_timestamp("2026-11-24T10:15:00.5Z"), Some(1795515300.5));
        assert!(iso_timestamp("2026-11-24T10:15:00.123").is_some());
        assert!(iso_timestamp("2026-11-24 10:15").is_some());
        assert!(iso_timestamp("garbage").is_none());
    }
}
