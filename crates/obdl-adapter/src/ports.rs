//! Serial (COM) port listing and the names of paired Bluetooth Classic devices.

#[cfg(not(windows))]
use std::collections::HashMap;

use serde_json::{json, Value as Json};

/// One serial port: its device name ("COM5"), a human description and the hardware id (on Windows the device
/// instance id, which holds the Bluetooth MAC for SPP ports).
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct PortInfo {
    pub device: String,
    pub description: String,
    pub hwid: String,
}

/// `{"ports": [{"device", "description"}]}`, or `{"ports": [], "error": "..."}`.
pub fn list_ports() -> Json {
    match comports() {
        Ok(ports) => json!({
            "ports": ports.iter().map(|p| json!({"device": p.device, "description": p.description})).collect::<Vec<_>>()
        }),
        Err(e) => json!({"ports": [], "error": crate::pyfmt::head(&e, 160)}),
    }
}

#[cfg(not(windows))]
pub fn comports() -> Result<Vec<PortInfo>, String> {
    let ports = serialport::available_ports().map_err(|e| e.to_string())?;
    Ok(ports
        .into_iter()
        .map(|p| {
            let description = match &p.port_type {
                serialport::SerialPortType::UsbPort(u) => u.product.clone().unwrap_or_else(|| "n/a".into()),
                _ => "n/a".into(),
            };
            PortInfo { device: p.port_name, description, hwid: "n/a".into() }
        })
        .collect())
}

/// MAC (12 uppercase hex digits) -> name of paired Bluetooth devices.
#[cfg(not(windows))]
pub fn bt_classic_names() -> HashMap<String, String> {
    HashMap::new()
}

#[cfg(windows)]
pub use win::{bt_classic_names, comports};

#[cfg(windows)]
mod win {
    use super::PortInfo;
    use std::collections::HashMap;
    use std::ptr::{null, null_mut};

    use windows_sys::core::GUID;
    use windows_sys::Win32::Devices::DeviceAndDriverInstallation::{
        SetupDiDestroyDeviceInfoList, SetupDiEnumDeviceInfo, SetupDiGetClassDevsW, SetupDiGetDeviceInstanceIdW,
        SetupDiGetDeviceRegistryPropertyW, SetupDiOpenDevRegKey, DICS_FLAG_GLOBAL, DIGCF_PRESENT, DIREG_DEV,
        GUID_DEVCLASS_MODEM, GUID_DEVCLASS_PORTS, SPDRP_FRIENDLYNAME, SP_DEVINFO_DATA,
    };
    use windows_sys::Win32::Foundation::{ERROR_SUCCESS, INVALID_HANDLE_VALUE};
    use windows_sys::Win32::System::Registry::{
        RegCloseKey, RegEnumKeyExW, RegOpenKeyExW, RegQueryValueExW, HKEY, HKEY_LOCAL_MACHINE, KEY_READ,
    };

    fn wide(s: &str) -> Vec<u16> {
        s.encode_utf16().chain(std::iter::once(0)).collect()
    }

    fn from_wide(b: &[u16]) -> String {
        let end = b.iter().position(|c| *c == 0).unwrap_or(b.len());
        String::from_utf16_lossy(&b[..end])
    }

    /// A registry value's raw bytes.
    unsafe fn reg_value(key: HKEY, name: &str) -> Option<Vec<u8>> {
        let n = wide(name);
        let mut size = 0u32;
        if RegQueryValueExW(key, n.as_ptr(), null(), null_mut(), null_mut(), &mut size) != ERROR_SUCCESS {
            return None;
        }
        let mut buf = vec![0u8; size as usize + 2];
        let mut size2 = buf.len() as u32;
        if RegQueryValueExW(key, n.as_ptr(), null(), null_mut(), buf.as_mut_ptr(), &mut size2) != ERROR_SUCCESS {
            return None;
        }
        buf.truncate(size2 as usize);
        Some(buf)
    }

    fn utf16_bytes(b: &[u8]) -> String {
        let w: Vec<u16> = b.chunks_exact(2).map(|c| u16::from_le_bytes([c[0], c[1]])).collect();
        from_wide(&w)
    }

    /// Ports and modems present, like pyserial's `comports()` (LPT ports skipped).
    pub fn comports() -> Result<Vec<PortInfo>, String> {
        let mut out = Vec::new();
        for guid in [GUID_DEVCLASS_PORTS, GUID_DEVCLASS_MODEM] {
            unsafe { class_ports(&guid, &mut out)? };
        }
        Ok(out)
    }

    unsafe fn class_ports(guid: &GUID, out: &mut Vec<PortInfo>) -> Result<(), String> {
        let set = SetupDiGetClassDevsW(guid, null(), null_mut(), DIGCF_PRESENT);
        if set == INVALID_HANDLE_VALUE as isize {
            return Err(format!("SetupDiGetClassDevs failed: {}", std::io::Error::last_os_error()));
        }
        let mut i = 0;
        loop {
            let mut info: SP_DEVINFO_DATA = std::mem::zeroed();
            info.cbSize = std::mem::size_of::<SP_DEVINFO_DATA>() as u32;
            if SetupDiEnumDeviceInfo(set, i, &mut info) == 0 {
                break;
            }
            i += 1;
            let key = SetupDiOpenDevRegKey(set, &info, DICS_FLAG_GLOBAL, 0, DIREG_DEV, KEY_READ);
            if key as isize == INVALID_HANDLE_VALUE as isize || key.is_null() {
                continue;
            }
            let port = reg_value(key, "PortName").map(|b| utf16_bytes(&b));
            RegCloseKey(key);
            let port = match port {
                Some(p) if !p.starts_with("LPT") => p,
                _ => continue,
            };
            let mut idbuf = [0u16; 512];
            let hwid = if SetupDiGetDeviceInstanceIdW(set, &info, idbuf.as_mut_ptr(), idbuf.len() as u32, null_mut()) != 0 {
                from_wide(&idbuf)
            } else {
                "n/a".into()
            };
            let mut namebuf = [0u16; 512];
            let ok = SetupDiGetDeviceRegistryPropertyW(
                set,
                &info,
                SPDRP_FRIENDLYNAME,
                null_mut(),
                namebuf.as_mut_ptr() as *mut u8,
                (namebuf.len() * 2) as u32,
                null_mut(),
            );
            let description = if ok != 0 { from_wide(&namebuf) } else { "n/a".into() };
            out.push(PortInfo { device: port, description, hwid });
        }
        SetupDiDestroyDeviceInfoList(set);
        Ok(())
    }

    /// MAC (12 uppercase hex digits) -> name of paired Bluetooth devices, from the registry.
    pub fn bt_classic_names() -> HashMap<String, String> {
        let mut names = HashMap::new();
        unsafe {
            let path = wide(r"SYSTEM\CurrentControlSet\Services\BTHPORT\Parameters\Devices");
            let mut root: HKEY = null_mut();
            if RegOpenKeyExW(HKEY_LOCAL_MACHINE, path.as_ptr(), 0, KEY_READ, &mut root) != ERROR_SUCCESS {
                return names;
            }
            let mut i = 0;
            loop {
                let mut buf = [0u16; 256];
                let mut len = buf.len() as u32;
                let r = RegEnumKeyExW(root, i, buf.as_mut_ptr(), &mut len, null(), null_mut(), null_mut(), null_mut());
                if r != ERROR_SUCCESS {
                    break;
                }
                i += 1;
                let mac = from_wide(&buf[..len as usize]);
                let sub = wide(&mac);
                let mut k: HKEY = null_mut();
                if RegOpenKeyExW(root, sub.as_ptr(), 0, KEY_READ, &mut k) != ERROR_SUCCESS {
                    continue;
                }
                if let Some(raw) = reg_value(k, "Name") {
                    let end = raw.iter().rposition(|c| *c != 0).map(|p| p + 1).unwrap_or(0);
                    names.insert(mac.to_uppercase(), String::from_utf8_lossy(&raw[..end]).into_owned());
                }
                RegCloseKey(k);
            }
            RegCloseKey(root);
        }
        names
    }
}
