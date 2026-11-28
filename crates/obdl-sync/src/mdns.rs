//! DNS-SD advertising of the listener as `_obdsync._tcp` (TXT `id`, `v`), so the phone can find the laptop
//! without scanning the network. Best effort: any failure is reported to the caller and the listener carries on.

use std::time::Duration;

use mdns_sd::{IfKind, ServiceDaemon, ServiceInfo};

use crate::PROTOCOL;

pub const SERVICE_TYPE: &str = "_obdsync._tcp.local.";

pub struct Advert {
    daemon: ServiceDaemon,
    fullname: String,
}

/// DNS labels are at most 63 bytes; cut at a character boundary.
fn label(s: &str, fallback: &str) -> String {
    let s = s.trim();
    let s = if s.is_empty() { fallback } else { s };
    let mut end = s.len().min(63);
    while !s.is_char_boundary(end) {
        end -= 1;
    }
    s[..end].to_string()
}

/// `<host>.local.` with only letters, digits and dashes.
fn host_label(host: &str) -> String {
    let h: String = host
        .chars()
        .map(|c| if c.is_ascii_alphanumeric() || c == '-' { c } else { '-' })
        .collect();
    let h = h.trim_matches('-');
    format!("{}.local.", label(h, "obd-listener"))
}

/// Starts advertising `name` on `port` (IPv4 interfaces only: the phone builds plain `http://host:port` URLs).
pub fn advertise(name: &str, device_id: &str, port: u16) -> Result<Advert, String> {
    let daemon = ServiceDaemon::new().map_err(|e| e.to_string())?;
    let result = (|| {
        daemon.disable_interface(IfKind::IPv6).map_err(|e| e.to_string())?;
        let v = PROTOCOL.to_string();
        let props = [("id", device_id), ("v", v.as_str())];
        let info = ServiceInfo::new(
            SERVICE_TYPE,
            &label(name, "Laptop"),
            &host_label(&crate::net::hostname()),
            "",
            port,
            &props[..],
        )
        .map_err(|e| e.to_string())?
        .enable_addr_auto();
        let fullname = info.get_fullname().to_string();
        daemon.register(info).map_err(|e| e.to_string())?;
        Ok(fullname)
    })();
    match result {
        Ok(fullname) => Ok(Advert { daemon, fullname }),
        Err(e) => {
            let _ = daemon.shutdown();
            Err(e)
        }
    }
}

impl Advert {
    /// Withdraws the record (sends goodbye packets) and stops the daemon.
    pub fn stop(self) {
        if let Ok(rx) = self.daemon.unregister(&self.fullname) {
            let _ = rx.recv_timeout(Duration::from_secs(1));
        }
        if let Ok(rx) = self.daemon.shutdown() {
            let _ = rx.recv_timeout(Duration::from_secs(1));
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn labels() {
        assert_eq!(host_label("DESKTOP-AB12"), "DESKTOP-AB12.local.");
        assert_eq!(host_label("my_pc.lan"), "my-pc-lan.local.");
        assert_eq!(host_label(""), "obd-listener.local.");
        let long = "\u{e9}".repeat(40);
        assert_eq!(label(&long, "x").len(), 62);
    }
}
