//! Byte transports for ELM327-style adapters.
//!
//! The ELM327 ends every reply with a '>' prompt, so reading "until prompt" is the whole protocol framing.

use std::io::{ErrorKind, Read, Write};
use std::net::{TcpStream, ToSocketAddrs};
use std::time::{Duration, Instant};

use crate::error::AdapterError;
use crate::pyfmt::ascii_lossy;

pub use crate::ble::BleTransport;

pub trait Transport: Send {
    fn write(&mut self, data: &[u8]) -> Result<(), AdapterError>;
    /// Read until the ELM '>' prompt: (text decoded as ASCII with replacement, got_prompt).
    fn read_until_prompt(&mut self, timeout: Duration) -> Result<(String, bool), AdapterError>;
    fn reset_input(&mut self);
    fn close(&mut self);
    fn name(&self) -> String;
}

/// Open a transport: `kind` is "tcp" (HOST:PORT), "ble" (MAC or name) or "serial" (COM port).
pub fn open(kind: &str, target: &str) -> Result<Box<dyn Transport>, AdapterError> {
    match kind {
        "tcp" => Ok(Box::new(TcpTransport::new(target)?)),
        "ble" => Ok(Box::new(BleTransport::new(target)?)),
        "serial" => Ok(Box::new(SerialTransport::new(target, 38400)?)),
        other => Err(AdapterError::new(format!("unknown source kind {}", other))),
    }
}

/// Seconds as a Duration, clamping negatives and NaN to zero.
pub(crate) fn secs(s: f64) -> Duration {
    Duration::try_from_secs_f64(s.max(0.0)).unwrap_or(Duration::ZERO)
}

fn is_timeout(e: &std::io::Error) -> bool {
    matches!(e.kind(), ErrorKind::TimedOut | ErrorKind::WouldBlock)
}

// ------------------------------------------------------------------------------------------------ serial

/// Bluetooth Classic (SPP) adapters show up on Windows as a COM port.
pub struct SerialTransport {
    port: Option<Box<dyn serialport::SerialPort>>,
    name: String,
}

const SERIAL_READ_TIMEOUT: Duration = Duration::from_millis(50);
const SERIAL_WRITE_TIMEOUT: Duration = Duration::from_secs(5);

impl SerialTransport {
    /// Opening a Bluetooth COM port makes Windows connect to the device, which can take several seconds
    /// (or fail if the adapter is unpowered).
    pub fn new(port: &str, baud: u32) -> Result<Self, AdapterError> {
        let p = serialport::new(port, baud).timeout(SERIAL_READ_TIMEOUT).open()?;
        Ok(SerialTransport { port: Some(p), name: format!("serial:{}", port) })
    }

    fn port(&mut self) -> Result<&mut Box<dyn serialport::SerialPort>, AdapterError> {
        self.port.as_mut().ok_or_else(|| AdapterError::new("SerialException: port is closed"))
    }
}

impl Transport for SerialTransport {
    fn write(&mut self, data: &[u8]) -> Result<(), AdapterError> {
        let p = self.port()?;
        // a slow Bluetooth link may take a while to accept a write; reads stay short so polling is responsive
        p.set_timeout(SERIAL_WRITE_TIMEOUT)?;
        let r = p.write_all(data).and_then(|_| p.flush());
        p.set_timeout(SERIAL_READ_TIMEOUT)?;
        r.map_err(|e| {
            if is_timeout(&e) {
                AdapterError::new("SerialTimeoutException: Write timeout")
            } else {
                e.into()
            }
        })
    }

    fn read_until_prompt(&mut self, timeout: Duration) -> Result<(String, bool), AdapterError> {
        let p = self.port()?;
        let mut buf = Vec::new();
        let mut chunk = [0u8; 4096];
        let end = Instant::now() + timeout;
        while Instant::now() < end {
            match p.read(&mut chunk) {
                Ok(0) => {}
                Ok(n) => {
                    buf.extend_from_slice(&chunk[..n]);
                    if buf.contains(&b'>') {
                        return Ok((ascii_lossy(&buf), true));
                    }
                }
                Err(e) if is_timeout(&e) => {}
                Err(e) => return Err(e.into()),
            }
        }
        Ok((ascii_lossy(&buf), false))
    }

    fn reset_input(&mut self) {
        if let Some(p) = self.port.as_mut() {
            let _ = p.clear(serialport::ClearBuffer::Input);
        }
    }

    fn close(&mut self) {
        self.port = None;
    }

    fn name(&self) -> String {
        self.name.clone()
    }
}

// --------------------------------------------------------------------------------------------------- tcp

/// Wi-Fi ELM327 adapters (usually 192.168.0.10:35000).
pub struct TcpTransport {
    sock: Option<TcpStream>,
    buf: Vec<u8>,
    name: String,
}

impl TcpTransport {
    /// `target` is HOST:PORT; the host defaults to 127.0.0.1 and the port to 35000.
    pub fn new(target: &str) -> Result<Self, AdapterError> {
        let (host, port) = match target.rfind(':') {
            Some(i) => (&target[..i], &target[i + 1..]),
            None => ("", target),
        };
        let port_n: u16 = if port.is_empty() {
            35000
        } else {
            port.trim()
                .parse()
                .map_err(|_| AdapterError::new(format!("ValueError: invalid port {:?}", port)))?
        };
        let host_c = if host.is_empty() { "127.0.0.1" } else { host };
        let addrs: Vec<_> = (host_c.trim_start_matches('[').trim_end_matches(']'), port_n)
            .to_socket_addrs()
            .map_err(|e| AdapterError::new(format!("gaierror: {}", e)))?
            .collect();
        let mut last: Option<std::io::Error> = None;
        let mut sock = None;
        for a in &addrs {
            match TcpStream::connect_timeout(a, Duration::from_secs(10)) {
                Ok(s) => {
                    sock = Some(s);
                    break;
                }
                Err(e) => last = Some(e),
            }
        }
        let sock = match sock {
            Some(s) => s,
            None => {
                return Err(last
                    .map(AdapterError::from)
                    .unwrap_or_else(|| AdapterError::new(format!("no address for {}", host_c))))
            }
        };
        sock.set_read_timeout(Some(Duration::from_millis(10)))?;
        let _ = sock.set_nodelay(true);
        Ok(TcpTransport { sock: Some(sock), buf: Vec::new(), name: format!("tcp:{}:{}", host, port) })
    }

    fn sock(&mut self) -> Result<&mut TcpStream, AdapterError> {
        self.sock.as_mut().ok_or_else(|| AdapterError::new("OSError: socket is closed"))
    }
}

impl Transport for TcpTransport {
    fn write(&mut self, data: &[u8]) -> Result<(), AdapterError> {
        self.sock()?.write_all(data)?;
        Ok(())
    }

    fn read_until_prompt(&mut self, timeout: Duration) -> Result<(String, bool), AdapterError> {
        let end = Instant::now() + timeout;
        let mut chunk = [0u8; 4096];
        while !self.buf.contains(&b'>') && Instant::now() < end {
            let r = self.sock()?.read(&mut chunk);
            match r {
                Ok(0) => break,
                Ok(n) => self.buf.extend_from_slice(&chunk[..n]),
                Err(e) if is_timeout(&e) => {}
                Err(e) if e.kind() == ErrorKind::Interrupted => {}
                Err(e) => return Err(e.into()),
            }
        }
        match self.buf.iter().position(|&c| c == b'>') {
            None => {
                let data = std::mem::take(&mut self.buf);
                Ok((ascii_lossy(&data), false))
            }
            Some(i) => {
                let rest = self.buf.split_off(i + 1);
                let data = std::mem::replace(&mut self.buf, rest);
                Ok((ascii_lossy(&data), true))
            }
        }
    }

    fn reset_input(&mut self) {
        self.buf.clear();
        if let Some(s) = self.sock.as_mut() {
            let mut chunk = [0u8; 4096];
            while let Ok(n) = s.read(&mut chunk) {
                if n == 0 {
                    break;
                }
            }
        }
    }

    fn close(&mut self) {
        if let Some(s) = self.sock.take() {
            let _ = s.shutdown(std::net::Shutdown::Both);
        }
    }

    fn name(&self) -> String {
        self.name.clone()
    }
}
