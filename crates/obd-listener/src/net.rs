//! Server sockets that fail loudly when their port is taken.
//!
//! On Windows another program can bind a port this one listens on when it sets SO_REUSEADDR, and then traffic
//! goes to whichever socket Windows picks. SO_EXCLUSIVEADDRUSE makes such a bind fail instead, so a second copy
//! of the app gets a clear error (and the dashboard can fall back to another port).

use std::io;
use std::net::{SocketAddr, TcpListener, ToSocketAddrs};

use socket2::{Domain, Protocol, Socket, Type};

#[cfg(windows)]
fn exclusive(s: &Socket) {
    use std::os::windows::io::AsRawSocket;
    use windows_sys::Win32::Networking::WinSock::{setsockopt, SOL_SOCKET, SO_EXCLUSIVEADDRUSE};
    let one: i32 = 1;
    unsafe {
        setsockopt(s.as_raw_socket() as usize, SOL_SOCKET, SO_EXCLUSIVEADDRUSE, &one as *const i32 as *const u8, 4);
    }
}

#[cfg(not(windows))]
fn exclusive(s: &Socket) {
    let _ = s.set_reuse_address(true);
}

pub fn bind(host: &str, port: u16) -> io::Result<TcpListener> {
    let addr: SocketAddr = (host, port)
        .to_socket_addrs()?
        .next()
        .ok_or_else(|| io::Error::new(io::ErrorKind::InvalidInput, "no address"))?;
    let s = Socket::new(Domain::for_address(addr), Type::STREAM, Some(Protocol::TCP))?;
    exclusive(&s);
    s.bind(&addr.into())?;
    s.listen(128)?;
    s.set_nonblocking(true)?;
    Ok(s.into())
}

/// Why a bind failed: the port is reserved/forbidden (Windows reserves ranges for Hyper-V and WSL), or another
/// program listens on it.
#[derive(Debug, PartialEq, Eq)]
pub enum BindFail {
    InUse,
    Reserved,
    Other,
}

pub fn classify(e: &io::Error) -> BindFail {
    match e.raw_os_error() {
        Some(10048) | Some(98) | Some(48) => BindFail::InUse,
        Some(10013) | Some(13) => BindFail::Reserved,
        _ if e.kind() == io::ErrorKind::AddrInUse => BindFail::InUse,
        _ if e.kind() == io::ErrorKind::PermissionDenied => BindFail::Reserved,
        _ => BindFail::Other,
    }
}

/// Whether an OBD Listener answers on this port (a minimal HTTP request to `/api/info`).
pub fn is_obd_listener(port: u16) -> bool {
    use std::io::{Read, Write};
    use std::time::Duration;
    let Ok(mut s) = std::net::TcpStream::connect_timeout(&SocketAddr::from(([127, 0, 0, 1], port)), Duration::from_secs(2)) else {
        return false;
    };
    let _ = s.set_read_timeout(Some(Duration::from_secs(3)));
    let req = format!("GET /api/info HTTP/1.1\r\nHost: 127.0.0.1:{port}\r\nConnection: close\r\n\r\n");
    if s.write_all(req.as_bytes()).is_err() {
        return false;
    }
    let mut buf = Vec::new();
    let _ = s.take(64 * 1024).read_to_end(&mut buf);
    let text = String::from_utf8_lossy(&buf);
    text.starts_with("HTTP/1.") && text.contains("\"version\"") && text.contains("\"layouts\"")
}

/// Ports to try in order, without repeats, ending with 0 (any free port).
pub fn candidates(requested: u16, remembered: Option<u16>, default: u16, fallback: std::ops::RangeInclusive<u16>) -> Vec<u16> {
    let mut out: Vec<u16> = Vec::new();
    let all = std::iter::once(requested).chain(remembered).chain(std::iter::once(default)).chain(fallback).chain(std::iter::once(0));
    for p in all {
        if !out.contains(&p) {
            out.push(p);
        }
    }
    out
}

#[derive(Debug, PartialEq, Eq)]
pub enum NoPort {
    /// Another OBD Listener answers on this port.
    Running(u16),
    None,
}

/// The OS's text for an error, without Rust's " (os error N)" suffix.
fn reason(e: &io::Error) -> String {
    let s = e.to_string();
    match s.rfind(" (os error ") {
        Some(i) => s[..i].trim_end_matches('.').to_string(),
        None => s,
    }
}

/// Bind the first port of `ports` that works: (listener, the port tried). Each refusal is reported through `say`.
pub fn bind_first(host: &str, ports: &[u16], mut say: impl FnMut(String)) -> Result<(TcpListener, u16), NoPort> {
    for &p in ports {
        match bind(host, p) {
            Ok(l) => return Ok((l, p)),
            Err(e) => {
                if p != 0 && classify(&e) == BindFail::InUse && is_obd_listener(p) {
                    return Err(NoPort::Running(p));
                }
                say(format!("Port {p} is not available ({}); trying another.", reason(&e)));
            }
        }
    }
    Err(NoPort::None)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn order() {
        assert_eq!(candidates(8780, None, 8780, 18780..=18781), vec![8780, 18780, 18781, 0]);
        assert_eq!(candidates(9000, Some(18781), 8780, 18780..=18781), vec![9000, 18781, 8780, 18780, 0]);
    }

    /// The default port held by another program (as when Windows has reserved it): the next one is used, the
    /// refusal is reported, and with every listed port taken the system picks a free one.
    #[test]
    fn falls_back_when_the_default_is_blocked() {
        let blocker = bind("127.0.0.1", 0).unwrap();
        let blocked = blocker.local_addr().unwrap().port();
        let spare = {
            let l = bind("127.0.0.1", 0).unwrap();
            l.local_addr().unwrap().port()
        };
        let mut said = Vec::new();
        let (l, tried) = bind_first("127.0.0.1", &[blocked, spare, 0], |m| said.push(m)).unwrap();
        assert_eq!(tried, spare);
        assert_eq!(l.local_addr().unwrap().port(), spare);
        assert_eq!(said.len(), 1);
        assert!(said[0].starts_with(&format!("Port {blocked} is not available (")), "{}", said[0]);
        assert!(said[0].ends_with("; trying another."));
        drop(l);

        let (l, tried) = bind_first("127.0.0.1", &[blocked, 0], |_| {}).unwrap();
        assert_eq!(tried, 0);
        assert_ne!(l.local_addr().unwrap().port(), blocked);
        drop(blocker);
    }

    /// A port held by a running OBD Listener stops the search, so the caller opens that one.
    #[test]
    fn finds_a_running_copy() {
        let srv = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        let port = srv.local_addr().unwrap().port();
        std::thread::spawn(move || {
            use std::io::{Read, Write};
            if let Ok((mut c, _)) = srv.accept() {
                let mut buf = [0u8; 1024];
                let _ = c.read(&mut buf);
                let body = r#"{"version":"0.6.0","layouts":"x"}"#;
                let _ = write!(c, "HTTP/1.1 200 OK\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{}", body.len(), body);
            }
        });
        // a plain bind on the same port fails as "in use" while the listener above holds it
        let res = bind_first("127.0.0.1", &[port, 0], |_| {});
        assert_eq!(res.err(), Some(NoPort::Running(port)));
    }
}
