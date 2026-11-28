//! SAE J1979 / ISO 15031-5 decoders for Service 01 PIDs and DTCs.

use std::sync::OnceLock;

use crate::py;
use crate::value::Value;

pub type DecodeFn = fn(&[u8]) -> Option<Value>;

pub struct Pid {
    pub code: u8,
    pub name: String,
    pub unit: &'static str,
    /// None: length not certain; never batched in multi-PID requests.
    pub nbytes: Option<usize>,
    pub decode: DecodeFn,
}

fn b(d: &[u8], i: usize) -> Option<f64> {
    d.get(i).map(|x| *x as f64)
}

fn u16v(d: &[u8], i: usize) -> Option<i64> {
    Some(*d.get(i)? as i64 * 256 + *d.get(i + 1)? as i64)
}

fn pct(d: &[u8]) -> Option<Value> {
    Some(Value::Float(py::round(b(d, 0)? * 100.0 / 255.0, 1)))
}

fn temp(d: &[u8]) -> Option<Value> {
    Some(Value::Int(*d.first()? as i64 - 40))
}

fn trim_f(x: u8) -> f64 {
    py::round((x as f64 - 128.0) * 100.0 / 128.0, 1)
}

fn trim(d: &[u8]) -> Option<Value> {
    Some(Value::Float(trim_f(*d.first()?)))
}

fn int0(d: &[u8]) -> Option<Value> {
    Some(Value::Int(*d.first()? as i64))
}

fn u16_int(d: &[u8]) -> Option<Value> {
    Some(Value::Int(u16v(d, 0)?))
}

fn bitmask4(d: &[u8]) -> Option<Value> {
    if d.is_empty() {
        return None;
    }
    Some(Value::Text(hex_upper(&d[..d.len().min(4)])))
}

pub fn hex_upper(d: &[u8]) -> String {
    d.iter().map(|x| format!("{:02X}", x)).collect()
}

pub fn hex_lower(d: &[u8]) -> String {
    d.iter().map(|x| format!("{:02x}", x)).collect()
}

/// `bytes.hex(" ").upper()`
pub fn hex_spaced(d: &[u8]) -> String {
    d.iter().map(|x| format!("{:02X}", x)).collect::<Vec<_>>().join(" ")
}

pub const FUEL_SYSTEM: &[(u8, &str)] = &[
    (0, "off"),
    (1, "open loop (cold)"),
    (2, "closed loop"),
    (4, "open loop (load/decel)"),
    (8, "open loop (fault)"),
    (16, "closed loop (fault)"),
];

const OBD_STANDARD: &[(u8, &str)] = &[
    (1, "OBD-II (CARB)"), (2, "OBD (EPA)"), (3, "OBD + OBD-II"), (4, "OBD-I"), (5, "not OBD compliant"),
    (6, "EOBD (Europe)"), (7, "EOBD + OBD-II"), (8, "EOBD + OBD"), (9, "EOBD + OBD + OBD-II"), (10, "JOBD (Japan)"),
    (11, "JOBD + OBD-II"), (12, "JOBD + EOBD"), (13, "JOBD + EOBD + OBD-II"), (17, "EMD"), (18, "EMD+"),
    (19, "HD OBD-C"), (20, "HD OBD"), (21, "WWH OBD"), (23, "HD EOBD-I"), (24, "HD EOBD-I N"), (25, "HD EOBD-II"),
    (26, "HD EOBD-II N"), (28, "OBDBr-1"), (29, "OBDBr-2"), (30, "KOBD (Korea)"), (31, "IOBD I (India)"),
    (32, "IOBD II (India)"), (33, "HD EOBD-VI"),
];

const FUEL_TYPE: &[(u8, &str)] = &[
    (0, "n/a"), (1, "Gasoline"), (2, "Methanol"), (3, "Ethanol"), (4, "Diesel"), (5, "LPG"), (6, "CNG"),
    (7, "Propane"), (8, "Electric"), (9, "Bifuel gasoline"), (10, "Bifuel methanol"), (11, "Bifuel ethanol"),
    (12, "Bifuel LPG"), (13, "Bifuel CNG"), (14, "Bifuel propane"), (15, "Bifuel electric"),
    (16, "Bifuel gas/electric"), (17, "Hybrid gasoline"), (18, "Hybrid ethanol"), (19, "Hybrid diesel"),
    (20, "Hybrid electric"), (21, "Hybrid mixed"), (22, "Hybrid regenerative"), (23, "Bifuel diesel"),
];

fn lookup(table: &[(u8, &'static str)], k: u8) -> Option<&'static str> {
    table.iter().find(|(c, _)| *c == k).map(|(_, s)| *s)
}

fn or_hex(table: &[(u8, &'static str)], k: u8) -> String {
    lookup(table, k).map(str::to_string).unwrap_or_else(|| format!("0x{:02X}", k))
}

fn monitor_status(d: &[u8]) -> Option<Value> {
    let (a, bb) = (*d.first()?, *d.get(1)?);
    let mil = if a & 0x80 != 0 { "ON" } else { "off" };
    let ign = if bb & 0x08 != 0 { "compression" } else { "spark" };
    Some(Value::Text(format!("MIL {}, {} DTC(s), {} ignition", mil, a & 0x7F, ign)))
}

fn fuel_system(d: &[u8]) -> Option<Value> {
    let s: Vec<String> = d.iter().take(2).filter(|x| **x != 0).map(|x| or_hex(FUEL_SYSTEM, *x)).collect();
    Some(Value::Text(s.join(" / ")))
}

fn secondary_air(d: &[u8]) -> Option<Value> {
    let x = *d.first()?;
    Some(Value::Text(match x {
        1 => "upstream".into(),
        2 => "downstream".into(),
        4 => "outside/off".into(),
        8 => "pump on (diag)".into(),
        _ => format!("0x{:x}", x),
    }))
}

fn o2_voltage(d: &[u8]) -> Option<Value> {
    let v = py::fixed(b(d, 0)? / 200.0, 3);
    let st = *d.get(1)?;
    let trim = if st == 0xFF { "n/a".to_string() } else { py::repr(trim_f(st)) };
    Some(Value::Text(format!("{} V, STFT {}%", v, trim)))
}

fn o2_lambda_v(d: &[u8]) -> Option<Value> {
    let l = u16v(d, 0)? as f64 * 2.0 / 65536.0;
    let v = u16v(d, 2)? as f64 * 8.0 / 65536.0;
    Some(Value::Text(format!("λ {}, {} V", py::fixed(l, 3), py::fixed(v, 3))))
}

fn o2_lambda_ma(d: &[u8]) -> Option<Value> {
    let l = u16v(d, 0)? as f64 * 2.0 / 65536.0;
    let ma = u16v(d, 2)? as f64 / 256.0 - 128.0;
    Some(Value::Text(format!("λ {}, {} mA", py::fixed(l, 3), py::fixed(ma, 2))))
}

fn bits8(d: &[u8]) -> Option<Value> {
    Some(Value::Text(format!("{:08b}", d.first()?)))
}

fn cat_temp(d: &[u8]) -> Option<Value> {
    Some(Value::Float(u16v(d, 0)? as f64 / 10.0 - 40.0))
}

fn torque(d: &[u8]) -> Option<Value> {
    Some(Value::Int(*d.first()? as i64 - 125))
}

/// Short replies give no value (see `decode_pid`), not an error.
fn sensors_temp(d: &[u8]) -> Option<Value> {
    Some(Value::Int(*d.get(1)? as i64 - 40))
}

fn table() -> Vec<Option<Pid>> {
    let mut t: Vec<Option<Pid>> = (0..256).map(|_| None).collect();
    let mut p = |code: u8, name: String, unit: &'static str, n: Option<usize>, f: DecodeFn| {
        t[code as usize] = Some(Pid { code, name, unit, nbytes: n, decode: f });
    };
    for base in (0u16..0x100).step_by(0x20) {
        p(base as u8, format!("PIDs supported [{:02X}-{:02X}]", base + 1, base + 0x20), "bitmask", Some(4), bitmask4);
    }
    p(0x01, "Monitor status since DTCs cleared".into(), "", Some(4), monitor_status);
    p(0x02, "DTC that caused freeze frame".into(), "", Some(2), |d| Some(Value::Text(decode_dtc(*d.first()?, *d.get(1)?))));
    p(0x03, "Fuel system status".into(), "", Some(2), fuel_system);
    p(0x04, "Calculated engine load".into(), "%", Some(1), pct);
    p(0x05, "Engine coolant temperature".into(), "°C", Some(1), temp);
    p(0x06, "Short term fuel trim bank 1".into(), "%", Some(1), trim);
    p(0x07, "Long term fuel trim bank 1".into(), "%", Some(1), trim);
    p(0x08, "Short term fuel trim bank 2".into(), "%", Some(1), trim);
    p(0x09, "Long term fuel trim bank 2".into(), "%", Some(1), trim);
    p(0x0A, "Fuel pressure (gauge)".into(), "kPa", Some(1), |d| Some(Value::Int(*d.first()? as i64 * 3)));
    p(0x0B, "Intake manifold absolute pressure".into(), "kPa", Some(1), int0);
    p(0x0C, "Engine RPM".into(), "rpm", Some(2), |d| Some(Value::Float(py::round(u16v(d, 0)? as f64 / 4.0, 1))));
    p(0x0D, "Vehicle speed".into(), "km/h", Some(1), int0);
    p(0x0E, "Timing advance".into(), "° BTDC", Some(1), |d| Some(Value::Float(b(d, 0)? / 2.0 - 64.0)));
    p(0x0F, "Intake air temperature".into(), "°C", Some(1), temp);
    p(0x10, "MAF air flow rate".into(), "g/s", Some(2), |d| Some(Value::Float(u16v(d, 0)? as f64 / 100.0)));
    p(0x11, "Throttle position".into(), "%", Some(1), pct);
    p(0x12, "Commanded secondary air status".into(), "", Some(1), secondary_air);
    p(0x13, "O2 sensors present (2 banks)".into(), "bitmask", Some(1), bits8);
    for i in 0..8u8 {
        p(0x14 + i, format!("O2 sensor {} voltage / STFT", i + 1), "V", Some(2), o2_voltage);
    }
    p(0x1C, "OBD standard".into(), "", Some(1), |d| Some(Value::Text(or_hex(OBD_STANDARD, *d.first()?))));
    p(0x1D, "O2 sensors present (4 banks)".into(), "bitmask", Some(1), bits8);
    p(0x1E, "Auxiliary input status (PTO)".into(), "", Some(1), |d| {
        Some(Value::text(if d.first()? & 1 != 0 { "active" } else { "inactive" }))
    });
    p(0x1F, "Run time since engine start".into(), "s", Some(2), u16_int);
    p(0x21, "Distance traveled with MIL on".into(), "km", Some(2), u16_int);
    p(0x22, "Fuel rail pressure (rel. vacuum)".into(), "kPa", Some(2), |d| Some(Value::Float(py::round(u16v(d, 0)? as f64 * 0.079, 1))));
    p(0x23, "Fuel rail gauge pressure".into(), "kPa", Some(2), |d| Some(Value::Int(u16v(d, 0)? * 10)));
    for i in 0..8u8 {
        p(0x24 + i, format!("O2 sensor {} lambda / voltage", i + 1), "λ", Some(4), o2_lambda_v);
    }
    p(0x2C, "Commanded EGR".into(), "%", Some(1), pct);
    p(0x2D, "EGR error".into(), "%", Some(1), trim);
    p(0x2E, "Commanded evaporative purge".into(), "%", Some(1), pct);
    p(0x2F, "Fuel tank level".into(), "%", Some(1), pct);
    p(0x30, "Warm-ups since codes cleared".into(), "", Some(1), int0);
    p(0x31, "Distance since codes cleared".into(), "km", Some(2), u16_int);
    p(0x32, "Evap system vapor pressure".into(), "Pa", Some(2), |d| {
        Some(Value::Float(i16::from_be_bytes([*d.first()?, *d.get(1)?]) as f64 / 4.0))
    });
    p(0x33, "Barometric pressure".into(), "kPa", Some(1), int0);
    for i in 0..8u8 {
        p(0x34 + i, format!("O2 sensor {} lambda / current", i + 1), "λ", Some(4), o2_lambda_ma);
    }
    p(0x3C, "Catalyst temp bank 1 sensor 1".into(), "°C", Some(2), cat_temp);
    p(0x3D, "Catalyst temp bank 2 sensor 1".into(), "°C", Some(2), cat_temp);
    p(0x3E, "Catalyst temp bank 1 sensor 2".into(), "°C", Some(2), cat_temp);
    p(0x3F, "Catalyst temp bank 2 sensor 2".into(), "°C", Some(2), cat_temp);
    p(0x41, "Monitor status this drive cycle".into(), "", Some(4), bitmask4);
    p(0x42, "Control module voltage".into(), "V", Some(2), |d| Some(Value::Float(u16v(d, 0)? as f64 / 1000.0)));
    p(0x43, "Absolute load value".into(), "%", Some(2), |d| Some(Value::Float(py::round(u16v(d, 0)? as f64 * 100.0 / 255.0, 1))));
    p(0x44, "Commanded air-fuel equivalence ratio".into(), "λ", Some(2), |d| {
        Some(Value::Float(py::round(u16v(d, 0)? as f64 * 2.0 / 65536.0, 3)))
    });
    p(0x45, "Relative throttle position".into(), "%", Some(1), pct);
    p(0x46, "Ambient air temperature".into(), "°C", Some(1), temp);
    p(0x47, "Absolute throttle position B".into(), "%", Some(1), pct);
    p(0x48, "Absolute throttle position C".into(), "%", Some(1), pct);
    p(0x49, "Accelerator pedal position D".into(), "%", Some(1), pct);
    p(0x4A, "Accelerator pedal position E".into(), "%", Some(1), pct);
    p(0x4B, "Accelerator pedal position F".into(), "%", Some(1), pct);
    p(0x4C, "Commanded throttle actuator".into(), "%", Some(1), pct);
    p(0x4D, "Time run with MIL on".into(), "min", Some(2), u16_int);
    p(0x4E, "Time since trouble codes cleared".into(), "min", Some(2), u16_int);
    p(0x4F, "Max values (λ, O2 V, O2 mA, MAP)".into(), "", Some(4), |d| {
        Some(Value::Text(format!("{}, {} V, {} mA, {} kPa", d.first()?, d.get(1)?, d.get(2)?, *d.get(3)? as u32 * 10)))
    });
    p(0x50, "Max MAF air flow rate".into(), "g/s", Some(4), |d| Some(Value::Int(*d.first()? as i64 * 10)));
    p(0x51, "Fuel type".into(), "", Some(1), |d| Some(Value::Text(or_hex(FUEL_TYPE, *d.first()?))));
    p(0x52, "Ethanol fuel %".into(), "%", Some(1), pct);
    p(0x53, "Absolute evap system vapor pressure".into(), "kPa", Some(2), |d| Some(Value::Float(u16v(d, 0)? as f64 / 200.0)));
    p(0x54, "Evap system vapor pressure".into(), "Pa", Some(2), |d| Some(Value::Int(u16v(d, 0)? - 32767)));
    p(0x55, "Short term secondary O2 trim bank 1/3".into(), "%", Some(2), trim);
    p(0x56, "Long term secondary O2 trim bank 1/3".into(), "%", Some(2), trim);
    p(0x57, "Short term secondary O2 trim bank 2/4".into(), "%", Some(2), trim);
    p(0x58, "Long term secondary O2 trim bank 2/4".into(), "%", Some(2), trim);
    p(0x59, "Fuel rail absolute pressure".into(), "kPa", Some(2), |d| Some(Value::Int(u16v(d, 0)? * 10)));
    p(0x5A, "Relative accelerator pedal position".into(), "%", Some(1), pct);
    p(0x5B, "Hybrid battery pack remaining life".into(), "%", Some(1), pct);
    p(0x5C, "Engine oil temperature".into(), "°C", Some(1), temp);
    p(0x5D, "Fuel injection timing".into(), "°", Some(2), |d| Some(Value::Float(py::round(u16v(d, 0)? as f64 / 128.0 - 210.0, 2))));
    p(0x5E, "Engine fuel rate".into(), "L/h", Some(2), |d| Some(Value::Float(u16v(d, 0)? as f64 / 20.0)));
    p(0x5F, "Emission requirements".into(), "", Some(1), |d| Some(Value::Text(format!("0x{:02X}", d.first()?))));
    p(0x61, "Driver's demand engine torque".into(), "%", Some(1), torque);
    p(0x62, "Actual engine torque".into(), "%", Some(1), torque);
    p(0x63, "Engine reference torque".into(), "Nm", Some(2), u16_int);
    // Longer / multi-sensor PIDs: length not batched, decoded from a single request.
    p(0x67, "Engine coolant temperature (sensors)".into(), "°C", None, sensors_temp);
    p(0x68, "Intake air temperature (sensors)".into(), "°C", None, sensors_temp);
    p(0x8E, "Engine friction percent torque".into(), "%", Some(1), torque);
    p(0xA4, "Transmission actual gear".into(), "", None, |d| {
        if d.len() >= 4 && d[0] & 2 != 0 {
            Some(Value::Float(u16v(d, 2)? as f64 / 1000.0))
        } else {
            Some(Value::Text(hex_upper(d)))
        }
    });
    p(0xA6, "Odometer".into(), "km", Some(4), |d| {
        if d.is_empty() {
            return None;
        }
        let n = d[..d.len().min(4)].iter().fold(0u64, |a, x| a * 256 + *x as u64);
        Some(Value::Float(n as f64 / 10.0))
    });
    t
}

fn pids() -> &'static Vec<Option<Pid>> {
    static T: OnceLock<Vec<Option<Pid>>> = OnceLock::new();
    T.get_or_init(table)
}

pub fn pid(code: u8) -> Option<&'static Pid> {
    pids()[code as usize].as_ref()
}

/// Every known PID, in code order.
pub fn all_pids() -> impl Iterator<Item = &'static Pid> {
    pids().iter().flatten()
}

pub fn nbytes(code: u8) -> Option<usize> {
    pid(code).and_then(|p| p.nbytes)
}

pub fn is_support_pid(code: u8) -> bool {
    code % 0x20 == 0
}

/// The decoded value and its unit. `None` as the value stands for a decoder that legitimately returned nothing;
/// an unknown PID or a reply too short to decode comes back as spaced hex with unit "raw".
pub fn decode_pid(code: u8, data: &[u8]) -> (Option<Value>, &'static str) {
    match pid(code) {
        None => (Some(Value::Text(hex_spaced(data))), "raw"),
        Some(p) if (code == 0x67 || code == 0x68) && data.len() <= 1 => (None, p.unit),
        Some(p) => match (p.decode)(data) {
            Some(v) => (Some(v), p.unit),
            None => (Some(Value::Text(hex_spaced(data))), "raw"),
        },
    }
}

pub fn pid_name(code: u8) -> String {
    pid(code).map(|p| p.name.clone()).unwrap_or_else(|| format!("Unknown PID 0x{:02X}", code))
}

pub fn decode_dtc(b1: u8, b2: u8) -> String {
    let c = ['P', 'C', 'B', 'U'][(b1 >> 6) as usize];
    format!("{}{}{:X}{:02X}", c, (b1 >> 4) & 3, b1 & 0xF, b2)
}

pub fn mask_to_ids(base: u8, mask: &[u8]) -> Vec<u8> {
    let m = mask.iter().take(4).fold(0u32, |a, x| (a << 8) | *x as u32);
    // int.from_bytes of fewer than 4 bytes is a smaller number; bits count from the top of 32 regardless
    (0..32u32).filter(|i| m & (1 << (31 - i)) != 0).map(|i| base.wrapping_add(i as u8 + 1)).collect()
}

pub fn printable(data: &[u8]) -> String {
    let start = data.iter().position(|c| *c != 0 && *c != b' ').unwrap_or(data.len());
    let end = data.iter().rposition(|c| *c != 0 && *c != b' ').map(|i| i + 1).unwrap_or(start);
    let s = &data[start..end.max(start)];
    if !s.is_empty() && s.iter().all(|c| (32..127).contains(c)) {
        return String::from_utf8_lossy(s).into_owned();
    }
    hex_spaced(data)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn decodes() {
        assert_eq!(decode_pid(0x0C, &[0x1A, 0xF8]).0, Some(Value::Float(1726.0)));
        assert_eq!(decode_pid(0x05, &[0x7B]).0, Some(Value::Int(83)));
        assert_eq!(decode_pid(0x06, &[0x80]).0, Some(Value::Float(0.0)));
        assert_eq!(decode_pid(0x11, &[0xFF]).0, Some(Value::Float(100.0)));
        assert_eq!(decode_pid(0x0C, &[0x1A]), (Some(Value::text("1A")), "raw"));
        assert_eq!(decode_pid(0x14, &[0x5A, 0xFF]).0, Some(Value::text("0.450 V, STFT n/a%")));
        assert_eq!(decode_pid(0x14, &[0x5A, 0x80]).0, Some(Value::text("0.450 V, STFT 0.0%")));
        assert_eq!(decode_pid(0x67, &[0x01]).0, None);
        assert_eq!(decode_pid(0x67, &[0x01, 0x80]).0, Some(Value::Int(88)));
        assert_eq!(decode_pid(0xF0, &[1, 2]), (Some(Value::text("01 02")), "raw"));
        assert_eq!(decode_dtc(0x01, 0x71), "P0171");
        assert_eq!(decode_dtc(0xC1, 0x00), "U0100");
        assert_eq!(mask_to_ids(0, &[0xBE, 0x1F, 0xA8, 0x13]).len(), 17);
        assert_eq!(pid_name(0x0D), "Vehicle speed");
    }
}
