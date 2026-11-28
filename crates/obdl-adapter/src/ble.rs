//! Bluetooth LE adapters (often sold as "iOS compatible") and the BLE scan.
//!
//! btleplug is async; each transport owns a small private tokio runtime and the blocking API hands work to it
//! through channels. Nothing here blocks on a runtime from the caller's thread, so it is safe to use from inside
//! another runtime's worker too.

use std::future::Future;
use std::sync::{mpsc, Arc, Condvar, Mutex};
use std::time::{Duration, Instant};

use btleplug::api::{BDAddr, Central, CharPropFlags, Characteristic, Manager as _, Peripheral as _, ScanFilter, WriteType};
use btleplug::platform::{Adapter, Manager, Peripheral};
use futures::StreamExt;
use serde_json::{json, Value as Json};
use tokio::runtime::Runtime;
use uuid::Uuid;

use crate::error::AdapterError;
use crate::pyfmt::{ascii_lossy, head};
use crate::transport::Transport;

/// Write/notify characteristic pairs used by common BLE OBD clones: (service, notify, write) UUID prefixes.
pub const KNOWN_BLE_PAIRS: &[(&str, &str, &str)] = &[
    ("0000fff0", "0000fff1", "0000fff2"),
    ("0000ffe0", "0000ffe1", "0000ffe1"),
    ("000018f0", "00002af0", "00002af1"),
    ("e7810a71", "bef8d6c9", "bef8d6c9"), // Vgate iCar Pro BLE
];
pub const STANDARD_SERVICES: &[&str] = &["00001800", "00001801", "0000180a", "0000180f"];

/// Names that mark a device as an OBD adapter in the dashboard's BLE scan.
pub const OBD_NAME_KEYS: &[&str] = &["OBD", "ELM", "VLINK", "V-LINK", "IOS-VLINK", "KONNWEI", "VEEPEAK", "CARISTA"];

fn runtime() -> Result<Runtime, AdapterError> {
    tokio::runtime::Builder::new_multi_thread()
        .worker_threads(1)
        .thread_name("obdl-ble")
        .enable_all()
        .build()
        .map_err(|e| AdapterError::new(format!("could not start the BLE worker: {}", e)))
}

/// Run `fut` on `rt` and wait for it from this (non-async) thread, giving up after `timeout`.
fn run_on<T, F>(rt: &Runtime, fut: F, timeout: Duration) -> Result<T, AdapterError>
where
    T: Send + 'static,
    F: Future<Output = Result<T, AdapterError>> + Send + 'static,
{
    let (tx, rx) = mpsc::channel();
    rt.spawn(async move {
        let _ = tx.send(tokio::time::timeout(timeout, fut).await);
    });
    match rx.recv_timeout(timeout + Duration::from_secs(1)) {
        Ok(Ok(r)) => r,
        Ok(Err(_)) | Err(mpsc::RecvTimeoutError::Timeout) => Err(AdapterError::new("TimeoutError: BLE operation timed out")),
        Err(mpsc::RecvTimeoutError::Disconnected) => Err(AdapterError::new("BLE worker stopped")),
    }
}

async fn first_adapter() -> Result<Adapter, AdapterError> {
    let manager = Manager::new().await?;
    manager
        .adapters()
        .await?
        .into_iter()
        .next()
        .ok_or_else(|| AdapterError::new("No Bluetooth adapters found."))
}

/// What a scan saw of one device.
#[derive(Clone, Debug)]
pub struct BleSeen {
    pub address: String,
    pub name: String,
    pub rssi: Option<i16>,
    /// Advertised service UUIDs, lowercase.
    pub services: Vec<String>,
}

async fn seen(p: &Peripheral) -> Option<BleSeen> {
    let props = p.properties().await.ok()??;
    Some(BleSeen {
        address: props.address.to_string(),
        name: props.local_name.or(props.advertisement_name).unwrap_or_default(),
        rssi: props.rssi,
        services: props.services.iter().map(|u| u.to_string().to_lowercase()).collect(),
    })
}

async fn discover(seconds: f64) -> Result<Vec<BleSeen>, AdapterError> {
    let adapter = first_adapter().await?;
    adapter.start_scan(ScanFilter::default()).await?;
    tokio::time::sleep(crate::transport::secs(seconds)).await;
    let peripherals = adapter.peripherals().await;
    let _ = adapter.stop_scan().await;
    let mut out = Vec::new();
    for p in peripherals? {
        if let Some(s) = seen(&p).await {
            out.push(s);
        }
    }
    Ok(out)
}

/// Scan for `seconds` and list every device seen (in discovery order as btleplug reports it).
pub fn discover_blocking(seconds: f64) -> Result<Vec<BleSeen>, AdapterError> {
    let rt = runtime()?;
    let r = run_on(&rt, discover(seconds), crate::transport::secs(seconds) + Duration::from_secs(20));
    rt.shutdown_background();
    r
}

/// Nearby Bluetooth LE devices, likely OBD adapters first:
/// `{"devices": [{"address", "name", "rssi", "obd"}, ...]}`, or `{"devices": [], "error": "..."}` when there is no
/// usable Bluetooth radio.
pub fn scan_ble(seconds: f64) -> Json {
    let found = match discover_blocking(seconds) {
        Ok(f) => f,
        Err(e) => {
            let msg = head(&e.message, 200);
            return json!({"devices": [], "error": if msg.is_empty() { "Error".to_string() } else { msg }});
        }
    };
    let mut rows: Vec<(bool, BleSeen)> = found
        .into_iter()
        .map(|d| {
            let up = d.name.to_uppercase();
            (OBD_NAME_KEYS.iter().any(|k| up.contains(k)), d)
        })
        .collect();
    // obd first, then named, then strongest signal (a missing or zero RSSI counts as -999)
    rows.sort_by_key(|(obd, d)| {
        let rssi = match d.rssi {
            Some(r) if r != 0 => r as i32,
            _ => -999,
        };
        (!*obd, d.name.is_empty(), -rssi)
    });
    let devices: Vec<Json> = rows
        .into_iter()
        .map(|(obd, d)| json!({"address": d.address, "name": d.name, "rssi": d.rssi, "obd": obd}))
        .collect();
    json!({ "devices": devices })
}

// --------------------------------------------------------------------------------------------- transport

type Shared = Arc<(Mutex<Vec<u8>>, Condvar)>;

pub struct BleTransport {
    rt: Option<Runtime>,
    _adapter: Adapter,
    peripheral: Peripheral,
    write_char: Characteristic,
    write_type: WriteType,
    shared: Shared,
    name: String,
}

fn parse_mac(target: &str) -> Option<BDAddr> {
    let parts: Vec<&str> = target.split(':').collect();
    if parts.len() != 6 || !parts.iter().all(|p| p.len() == 2 && p.bytes().all(|c| c.is_ascii_hexdigit())) {
        return None;
    }
    BDAddr::from_str_delim(target).ok()
}

async fn find_peripheral<F>(adapter: &Adapter, timeout: Duration, mut want: F) -> Result<Option<Peripheral>, AdapterError>
where
    F: FnMut(&BleSeen) -> bool,
{
    adapter.start_scan(ScanFilter::default()).await?;
    let end = Instant::now() + timeout;
    let mut found = None;
    'scan: loop {
        for p in adapter.peripherals().await? {
            if let Some(s) = seen(&p).await {
                if want(&s) {
                    found = Some(p);
                    break 'scan;
                }
            }
        }
        if Instant::now() >= end {
            break;
        }
        tokio::time::sleep(Duration::from_millis(250)).await;
    }
    let _ = adapter.stop_scan().await;
    Ok(found)
}

fn prefix(u: &Uuid) -> String {
    u.to_string().to_lowercase().chars().take(8).collect()
}

/// The notify and write characteristics: a known clone pair first, else the first non-standard service that has
/// both a notify and a write characteristic. Returns (notify, write, write_with_response).
fn pick_characteristics(p: &Peripheral) -> Result<(Characteristic, Characteristic, bool), AdapterError> {
    let services = p.services();
    let mut chars: std::collections::HashMap<String, Characteristic> = Default::default();
    for svc in &services {
        for ch in &svc.characteristics {
            chars.insert(prefix(&ch.uuid), ch.clone());
        }
    }
    for (_svc, n, w) in KNOWN_BLE_PAIRS {
        if let (Some(nc), Some(wc)) = (chars.get(*n), chars.get(*w)) {
            let resp = !wc.properties.contains(CharPropFlags::WRITE_WITHOUT_RESPONSE);
            return Ok((nc.clone(), wc.clone(), resp));
        }
    }
    for svc in &services {
        if STANDARD_SERVICES.contains(&prefix(&svc.uuid).as_str()) {
            continue;
        }
        let notif = svc.characteristics.iter().find(|c| c.properties.intersects(CharPropFlags::NOTIFY | CharPropFlags::INDICATE));
        let wr = svc
            .characteristics
            .iter()
            .find(|c| c.properties.intersects(CharPropFlags::WRITE | CharPropFlags::WRITE_WITHOUT_RESPONSE));
        if let (Some(nc), Some(wc)) = (notif, wr) {
            let resp = !wc.properties.contains(CharPropFlags::WRITE_WITHOUT_RESPONSE);
            return Ok((nc.clone(), wc.clone(), resp));
        }
    }
    Err(AdapterError::new("RuntimeError: Could not find a serial-like notify/write characteristic pair"))
}

struct Connected {
    adapter: Adapter,
    peripheral: Peripheral,
    address: String,
    notify: Characteristic,
    write: Characteristic,
    write_response: bool,
}

async fn connect(target: String, uuids: Option<(Uuid, Uuid)>, shared: Shared) -> Result<Connected, AdapterError> {
    let adapter = first_adapter().await?;
    let address = match parse_mac(&target) {
        Some(a) => a,
        None => {
            let low = target.to_lowercase();
            let dev = find_peripheral(&adapter, Duration::from_secs(10), |s| s.name.to_lowercase() == low).await?;
            match dev {
                Some(p) => p.address(),
                None => return Err(AdapterError::new(format!("RuntimeError: No BLE device named {} found", crate::pyfmt::repr_str(&target)))),
            }
        }
    };
    let addr_s = address.to_string();
    // After a disconnect the adapter can take several seconds to advertise again.
    let mut last = String::new();
    let mut peripheral = None;
    for _attempt in 0..5 {
        let r: Result<Peripheral, AdapterError> = async {
            let p = match find_peripheral(&adapter, Duration::from_secs(10), |s| s.address == addr_s).await? {
                Some(p) => p,
                None => by_address(&adapter, address).await?,
            };
            match tokio::time::timeout(Duration::from_secs(20), p.connect()).await {
                Ok(r) => r?,
                Err(_) => return Err(AdapterError::new("TimeoutError: connect timed out")),
            }
            Ok(p)
        }
        .await;
        match r {
            Ok(p) => {
                peripheral = Some(p);
                break;
            }
            Err(e) => {
                last = e.message;
                tokio::time::sleep(Duration::from_secs(3)).await;
            }
        }
    }
    let peripheral = peripheral.ok_or_else(|| {
        AdapterError::new(format!("RuntimeError: Could not connect to {} after 5 attempts: {}", addr_s, last))
    })?;
    let setup = async {
        peripheral.discover_services().await?;
        let (notify, write, write_response) = match uuids {
            Some((n, w)) => {
                let all = peripheral.characteristics();
                let find = |u: Uuid| {
                    all.iter()
                        .find(|c| c.uuid == u)
                        .cloned()
                        .ok_or_else(|| AdapterError::new(format!("characteristic {} not found", u)))
                };
                (find(n)?, find(w)?, false)
            }
            None => pick_characteristics(&peripheral)?,
        };
        let mut stream = peripheral.notifications().await?;
        peripheral.subscribe(&notify).await?;
        let nu = notify.uuid;
        tokio::spawn(async move {
            while let Some(n) = stream.next().await {
                if n.uuid != nu {
                    continue;
                }
                let (lock, cond) = &*shared;
                if let Ok(mut b) = lock.lock() {
                    b.extend_from_slice(&n.value);
                    cond.notify_all();
                }
            }
        });
        Ok::<_, AdapterError>((notify, write, write_response))
    }
    .await;
    match setup {
        Ok((notify, write, write_response)) => Ok(Connected { adapter, peripheral, address: addr_s, notify, write, write_response }),
        Err(e) => {
            let _ = peripheral.disconnect().await;
            Err(e)
        }
    }
}

#[cfg(windows)]
async fn by_address(adapter: &Adapter, address: BDAddr) -> Result<Peripheral, AdapterError> {
    // a device Windows already knows can be reached from its address without a fresh advertisement
    Ok(adapter.add_peripheral(&address.into()).await?)
}

#[cfg(not(windows))]
async fn by_address(_adapter: &Adapter, address: BDAddr) -> Result<Peripheral, AdapterError> {
    Err(AdapterError::new(format!("BLE device {} not found", address)))
}

impl BleTransport {
    /// `target` is a MAC (`AA:BB:CC:DD:EE:FF`) or a device name (scanned for up to 10 s).
    pub fn new(target: &str) -> Result<Self, AdapterError> {
        Self::with_uuids(target, None)
    }

    /// Like `new`, with an explicit (notify, write) characteristic pair instead of the automatic pick.
    pub fn with_uuids(target: &str, uuids: Option<(Uuid, Uuid)>) -> Result<Self, AdapterError> {
        let rt = runtime()?;
        let shared: Shared = Arc::new((Mutex::new(Vec::new()), Condvar::new()));
        let c = match run_on(&rt, connect(target.to_string(), uuids, shared.clone()), Duration::from_secs(180)) {
            Ok(c) => c,
            Err(e) => {
                rt.shutdown_background();
                return Err(e);
            }
        };
        let name = format!("ble:{} notify={} write={}", c.address, c.notify.uuid, c.write.uuid);
        Ok(BleTransport {
            rt: Some(rt),
            _adapter: c.adapter,
            peripheral: c.peripheral,
            write_char: c.write,
            write_type: if c.write_response { WriteType::WithResponse } else { WriteType::WithoutResponse },
            shared,
            name,
        })
    }

    fn rt(&self) -> Result<&Runtime, AdapterError> {
        self.rt.as_ref().ok_or_else(|| AdapterError::new("BLE transport is closed"))
    }
}

impl Transport for BleTransport {
    fn write(&mut self, data: &[u8]) -> Result<(), AdapterError> {
        for chunk in data.chunks(20) {
            let p = self.peripheral.clone();
            let ch = self.write_char.clone();
            let wt = self.write_type;
            let chunk = chunk.to_vec();
            run_on(self.rt()?, async move { Ok(p.write(&ch, &chunk, wt).await?) }, Duration::from_secs(30))?;
        }
        Ok(())
    }

    fn read_until_prompt(&mut self, timeout: Duration) -> Result<(String, bool), AdapterError> {
        let end = Instant::now() + timeout;
        let (lock, cond) = &*self.shared;
        let mut buf = lock.lock().map_err(|_| AdapterError::new("BLE buffer poisoned"))?;
        while !buf.contains(&b'>') {
            let now = Instant::now();
            if now >= end {
                break;
            }
            buf = cond.wait_timeout(buf, end - now).map_err(|_| AdapterError::new("BLE buffer poisoned"))?.0;
        }
        let data = std::mem::take(&mut *buf);
        Ok((ascii_lossy(&data), data.contains(&b'>')))
    }

    fn reset_input(&mut self) {
        if let Ok(mut b) = self.shared.0.lock() {
            b.clear();
        }
    }

    fn close(&mut self) {
        if let Some(rt) = self.rt.take() {
            let p = self.peripheral.clone();
            let _ = run_on(&rt, async move { Ok(p.disconnect().await?) }, Duration::from_secs(10));
            rt.shutdown_background();
        }
    }

    fn name(&self) -> String {
        self.name.clone()
    }
}

impl Drop for BleTransport {
    fn drop(&mut self) {
        self.close();
    }
}
