//! Host helpers: LAN addresses, an exclusive listening socket, free disk space, the host name.

use std::collections::BTreeSet;
use std::io;
use std::net::{Ipv4Addr, SocketAddr, SocketAddrV4, TcpListener, ToSocketAddrs, UdpSocket};
use std::path::Path;

use socket2::{Domain, Protocol, Socket, Type};

/// This PC's host name ("" when it can't be read).
pub fn hostname() -> String {
    gethostname::gethostname().to_string_lossy().into_owned()
}

/// This PC's IPv4 LAN addresses (best effort), sorted as text, without loopback and link-local ones.
pub fn addresses() -> Vec<String> {
    let mut out = BTreeSet::new();
    let host = hostname();
    if !host.is_empty() {
        if let Ok(it) = (host.as_str(), 0u16).to_socket_addrs() {
            for a in it {
                if let SocketAddr::V4(v4) = a {
                    out.insert(v4.ip().to_string());
                }
            }
        }
    }
    // the address used for outgoing traffic (connecting a UDP socket sends no packet)
    if let Ok(s) = UdpSocket::bind((Ipv4Addr::UNSPECIFIED, 0)) {
        if s.connect(("192.0.2.1", 9)).is_ok() {
            if let Ok(SocketAddr::V4(a)) = s.local_addr() {
                out.insert(a.ip().to_string());
            }
        }
    }
    out.into_iter().filter(|a| !a.starts_with("127.") && !a.starts_with("169.254.") && a != "0.0.0.0").collect()
}

/// A TCP listener on 0.0.0.0:`port` that fails when another program already holds the port. On Windows that
/// needs `SO_EXCLUSIVEADDRUSE`: without it a second server can bind a port someone else is listening on and
/// then never get any traffic.
pub fn bind_exclusive(port: u16) -> io::Result<TcpListener> {
    let s = Socket::new(Domain::IPV4, Type::STREAM, Some(Protocol::TCP))?;
    #[cfg(windows)]
    set_exclusive(&s)?;
    #[cfg(not(windows))]
    s.set_reuse_address(true)?;
    s.bind(&SocketAddr::V4(SocketAddrV4::new(Ipv4Addr::UNSPECIFIED, port)).into())?;
    s.listen(128)?;
    Ok(s.into())
}

#[cfg(windows)]
fn set_exclusive(s: &Socket) -> io::Result<()> {
    use std::os::windows::io::AsRawSocket;
    use windows_sys::Win32::Networking::WinSock::{setsockopt, WSAGetLastError, SOL_SOCKET, SO_EXCLUSIVEADDRUSE};
    let one: i32 = 1;
    // SAFETY: a valid socket handle and a pointer to a 4-byte option value that outlives the call.
    let r = unsafe {
        setsockopt(
            s.as_raw_socket() as usize,
            SOL_SOCKET,
            SO_EXCLUSIVEADDRUSE,
            &one as *const i32 as *const u8,
            std::mem::size_of::<i32>() as i32,
        )
    };
    if r != 0 {
        // SAFETY: no arguments; reads this thread's last socket error.
        return Err(io::Error::from_raw_os_error(unsafe { WSAGetLastError() }));
    }
    Ok(())
}

/// Free bytes on the disk holding `path` (0 when unknown).
pub fn free_bytes(path: &Path) -> u64 {
    imp_free(path).unwrap_or(0)
}

#[cfg(windows)]
fn imp_free(path: &Path) -> Option<u64> {
    use std::os::windows::ffi::OsStrExt;
    use windows_sys::Win32::Storage::FileSystem::GetDiskFreeSpaceExW;
    let wide: Vec<u16> = path.as_os_str().encode_wide().chain(Some(0)).collect();
    let (mut avail, mut total, mut free) = (0u64, 0u64, 0u64);
    // SAFETY: a NUL-terminated wide path and three valid out pointers.
    let ok = unsafe { GetDiskFreeSpaceExW(wide.as_ptr(), &mut avail, &mut total, &mut free) };
    (ok != 0).then_some(free)
}

#[cfg(unix)]
fn imp_free(path: &Path) -> Option<u64> {
    use std::ffi::CString;
    use std::os::unix::ffi::OsStrExt;
    let c = CString::new(path.as_os_str().as_bytes()).ok()?;
    // SAFETY: statvfs fills the zeroed struct; c is NUL-terminated.
    unsafe {
        let mut st: libc::statvfs = std::mem::zeroed();
        if libc::statvfs(c.as_ptr(), &mut st) != 0 {
            return None;
        }
        #[allow(clippy::unnecessary_cast)]
        Some(st.f_bavail as u64 * st.f_frsize as u64)
    }
}

#[cfg(not(any(windows, unix)))]
fn imp_free(_: &Path) -> Option<u64> {
    None
}

/// The text of an OS error without Rust's " (os error N)" suffix, e.g. for "port 8790: <reason>".
pub fn reason(e: &io::Error) -> String {
    let s = e.to_string();
    match s.rfind(" (os error ") {
        Some(i) if s.ends_with(')') => s[..i].to_string(),
        _ => s,
    }
}
