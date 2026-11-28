//! The car's own numbers: gear ratios (for the estimated gear) and the engine data the fuel estimate needs.
//!
//! Nothing car-specific is built in: each user sets these in Settings (or has the gear ratios measured from their
//! drives), and they live in `<data>/settings.json`. Until they're set, the gear and fuel-estimate channels stay
//! empty.

use std::sync::{Arc, OnceLock, RwLock};

use serde_json::{json, Value as J};

/// Fuel types the estimate understands: (id, label, stoichiometric air/fuel ratio, density in g/L).
pub const FUELS: &[(&str, &str, f64, f64)] = &[
    ("petrol", "Petrol (E0)", 14.7, 745.0),
    ("e10", "Petrol with 10 % ethanol (E10)", 14.1, 750.0),
    ("e20", "Petrol with 20 % ethanol (E20)", 13.8, 755.0),
];

#[derive(Debug, Clone, PartialEq)]
pub struct Vehicle {
    /// Shown in reports, e.g. "1.2 petrol hatchback". Empty when not set.
    pub name: String,
    /// Road speed per 1000 rpm in each gear (km/h), first gear first. Empty: no gear estimate.
    pub gears: Vec<f64>,
    /// Engine size in litres. None: no fuel estimate.
    pub displacement_l: Option<f64>,
    /// Volumetric efficiency used by the speed-density estimate (0.85 suits most small petrol engines).
    pub ve: f64,
    /// One of FUELS' ids.
    pub fuel: String,
}

impl Default for Vehicle {
    fn default() -> Self {
        Vehicle { name: String::new(), gears: Vec::new(), displacement_l: None, ve: 0.85, fuel: "petrol".into() }
    }
}

impl Vehicle {
    pub fn afr(&self) -> f64 {
        FUELS.iter().find(|f| f.0 == self.fuel).map(|f| f.2).unwrap_or(14.7)
    }

    pub fn fuel_density(&self) -> f64 {
        FUELS.iter().find(|f| f.0 == self.fuel).map(|f| f.3).unwrap_or(745.0)
    }

    /// From the settings file's "vehicle" object; anything missing or out of range falls back to the default.
    pub fn from_json(j: &J) -> Vehicle {
        let d = Vehicle::default();
        let gears: Vec<f64> = j
            .get("gears")
            .and_then(J::as_array)
            .map(|a| a.iter().filter_map(J::as_f64).filter(|g| *g > 0.5 && *g < 100.0).collect())
            .unwrap_or_default();
        let mut gears = gears;
        gears.sort_by(|a, b| a.total_cmp(b));
        Vehicle {
            name: j.get("name").and_then(J::as_str).unwrap_or("").trim().chars().take(80).collect(),
            gears: gears.into_iter().take(8).collect(),
            displacement_l: j.get("displacement_l").and_then(J::as_f64).filter(|x| (0.3..=8.0).contains(x)),
            ve: j.get("ve").and_then(J::as_f64).filter(|x| (0.5..=1.1).contains(x)).unwrap_or(d.ve),
            fuel: j
                .get("fuel")
                .and_then(J::as_str)
                .filter(|f| FUELS.iter().any(|x| x.0 == *f))
                .unwrap_or(&d.fuel)
                .to_string(),
        }
    }

    pub fn to_json(&self) -> J {
        json!({"name": self.name, "gears": self.gears, "displacement_l": self.displacement_l, "ve": self.ve, "fuel": self.fuel})
    }
}

fn slot() -> &'static RwLock<Arc<Vehicle>> {
    static V: OnceLock<RwLock<Arc<Vehicle>>> = OnceLock::new();
    V.get_or_init(|| RwLock::new(Arc::new(Vehicle::default())))
}

/// The vehicle the derived channels use now.
pub fn current() -> Arc<Vehicle> {
    slot().read().unwrap().clone()
}

/// Replace it (at start from settings, and when the user saves Settings).
pub fn set(v: Vehicle) {
    *slot().write().unwrap() = Arc::new(v);
}

/// Gear ratios measured from samples of (speed km/h, rpm) taken while cruising: the peaks of the speed-per-1000-rpm
/// histogram. Returns them first gear first; empty when there isn't enough steady driving to tell.
pub fn measure_gears(samples: &[(f64, f64)]) -> Vec<f64> {
    const BIN: f64 = 0.25;
    let ratios: Vec<f64> = samples
        .iter()
        .filter(|(sp, rpm)| *sp >= 8.0 && *rpm >= 1000.0)
        .map(|(sp, rpm)| sp / rpm * 1000.0)
        .filter(|r| *r > 2.0 && *r < 60.0)
        .collect();
    if ratios.len() < 200 {
        return Vec::new();
    }
    let n = (60.0 / BIN) as usize + 1;
    let mut h = vec![0usize; n];
    for r in &ratios {
        h[(r / BIN) as usize] += 1;
    }
    // smooth over neighbouring bins, then keep local maxima that hold at least 0.5 % of the samples (top gear is
    // often little used in town)
    let sm: Vec<usize> = (0..n).map(|i| h[i.saturating_sub(1)..(i + 2).min(n)].iter().sum()).collect();
    let min = ((ratios.len() as f64 * 0.005) as usize).max(30);
    let mut peaks: Vec<f64> = Vec::new();
    for i in 1..n - 1 {
        if sm[i] >= min && sm[i] >= sm[i - 1] && sm[i] > sm[i + 1] {
            // weighted centre of the samples within 6 % of this bin
            let c = i as f64 * BIN + BIN / 2.0;
            let near: Vec<f64> = ratios.iter().copied().filter(|r| (r - c).abs() <= c * 0.06).collect();
            let mean = near.iter().sum::<f64>() / near.len() as f64;
            // two peaks closer than 15 % are the same gear
            if peaks.last().is_none_or(|p| (mean - p) / p > 0.15) {
                peaks.push((mean * 100.0).round() / 100.0);
            }
        }
    }
    peaks.into_iter().take(8).collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn settings_round_trip_and_bad_values() {
        let v = Vehicle::from_json(&json!({"name": "Test", "gears": [20.0, 7.2, "x", 200.0], "displacement_l": 1.2, "fuel": "e20"}));
        assert_eq!(v.gears, vec![7.2, 20.0]);
        assert_eq!((v.displacement_l, v.afr()), (Some(1.2), 13.8));
        assert_eq!(Vehicle::from_json(&v.to_json()), v);
        let d = Vehicle::from_json(&json!({"displacement_l": 50.0, "fuel": "rocket"}));
        assert_eq!((d.displacement_l, d.fuel.as_str()), (None, "petrol"));
    }

    #[test]
    fn gears_measured_from_cruising() {
        let truth = [7.2, 13.6, 20.2, 28.3, 34.0];
        let mut s = Vec::new();
        for (k, g) in truth.iter().enumerate() {
            for i in 0..300 {
                let rpm = 1200.0 + (i % 40) as f64 * 50.0;
                let wobble = 1.0 + ((i * 7 + k) % 9) as f64 / 400.0 - 0.01;
                s.push((g * rpm / 1000.0 * wobble, rpm));
            }
        }
        let m = measure_gears(&s);
        assert_eq!(m.len(), 5, "{m:?}");
        for (a, b) in m.iter().zip(truth) {
            assert!((a - b).abs() < 0.3, "{m:?}");
        }
    }
}
