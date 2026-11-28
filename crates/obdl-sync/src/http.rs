//! A deliberately small blocking HTTP/1.1 server side: one request per connection, Content-Length bodies only,
//! strict size limits and timeouts so garbage or stalled clients can't hold a thread forever.
//!
//! Every response says `Connection: close` and `Cache-Control: no-store`, and the connection is closed
//! gracefully (shut down writing, then drain what the client still sends for up to 3 s) so the phone always
//! reads the whole response before the socket goes away.

use std::fs::File;
use std::io::{self, Read, Seek, SeekFrom, Write};
use std::net::{Shutdown, TcpStream};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

/// Request line plus headers.
pub const MAX_HEAD: usize = 16 * 1024;
const MAX_HEADERS: usize = 100;
/// Whole request head must arrive within this time.
const HEAD_DEADLINE: Duration = Duration::from_secs(20);
/// Longest wait for any single read or write once the head is in.
pub const IO_TIMEOUT: Duration = Duration::from_secs(30);
const DRAIN: Duration = Duration::from_secs(3);

pub struct Request {
    pub method: String,
    /// The request-target exactly as sent (bytes read as Latin-1), after collapsing a leading `//` to `/`.
    pub target: String,
    pub minor: u8,
    headers: Vec<(String, String)>,
    /// Body bytes that arrived together with the head.
    pub leftover: Vec<u8>,
}

impl Request {
    /// First header with this name (case-insensitive), trimmed.
    pub fn header(&self, name: &str) -> Option<&str> {
        self.headers.iter().find(|(k, _)| k.eq_ignore_ascii_case(name)).map(|(_, v)| v.as_str())
    }

    /// First header with this name, "" when missing.
    pub fn h(&self, name: &str) -> &str {
        self.header(name).unwrap_or("")
    }
}

/// Why no request could be read.
pub enum HeadError {
    /// Nothing usable arrived (closed, timed out, empty request line): just close.
    Close,
    /// Malformed: answer with this status and message, then close.
    Bad(u16, &'static str),
}

fn latin1(b: &[u8]) -> String {
    b.iter().map(|&c| c as char).collect()
}

fn find_head_end(buf: &[u8]) -> Option<(usize, usize)> {
    // returns (end of head, start of body); bare LF line endings are accepted too
    let mut i = 0;
    while i < buf.len() {
        if buf[i] == b'\n' {
            if buf.get(i + 1) == Some(&b'\n') {
                return Some((i, i + 2));
            }
            if buf.get(i + 1) == Some(&b'\r') && buf.get(i + 2) == Some(&b'\n') {
                return Some((i, i + 3));
            }
        }
        i += 1;
    }
    None
}

/// Reads and parses the request head.
pub fn read_head(s: &mut TcpStream) -> Result<Request, HeadError> {
    let start = Instant::now();
    let mut buf: Vec<u8> = Vec::with_capacity(2048);
    let mut chunk = [0u8; 4096];
    let (end, body) = loop {
        if let Some(e) = find_head_end(&buf) {
            break e;
        }
        if buf.len() >= MAX_HEAD {
            return Err(HeadError::Bad(431, "request header too large"));
        }
        let left = HEAD_DEADLINE.saturating_sub(start.elapsed());
        if left.is_zero() {
            return Err(HeadError::Close);
        }
        let _ = s.set_read_timeout(Some(left.min(Duration::from_secs(10))));
        match s.read(&mut chunk) {
            Ok(0) => return Err(HeadError::Close),
            Ok(n) => buf.extend_from_slice(&chunk[..n]),
            Err(e) if e.kind() == io::ErrorKind::Interrupted => continue,
            Err(_) => return Err(HeadError::Close),
        }
    };
    if end > MAX_HEAD {
        return Err(HeadError::Bad(431, "request header too large"));
    }
    let leftover = buf[body..].to_vec();
    let head = latin1(&buf[..end]);
    let mut lines = head.split('\n').map(|l| l.strip_suffix('\r').unwrap_or(l));
    let line = lines.next().unwrap_or("");
    let words: Vec<&str> = line.split_whitespace().collect();
    if words.is_empty() {
        return Err(HeadError::Close);
    }
    if words.len() != 3 {
        return Err(HeadError::Bad(400, "bad request line"));
    }
    let minor = match words[2] {
        "HTTP/1.1" => 1,
        "HTTP/1.0" => 0,
        v if v.starts_with("HTTP/") => return Err(HeadError::Bad(505, "HTTP version not supported")),
        _ => return Err(HeadError::Bad(400, "bad request version")),
    };
    let mut target = words[1].to_string();
    if target.starts_with("//") {
        target = format!("/{}", target.trim_start_matches('/'));
    }
    let mut headers = Vec::new();
    for l in lines {
        if l.is_empty() {
            continue;
        }
        if l.starts_with([' ', '\t']) {
            return Err(HeadError::Bad(400, "folded headers are not supported"));
        }
        let Some((k, v)) = l.split_once(':') else {
            return Err(HeadError::Bad(400, "bad header line"));
        };
        if headers.len() >= MAX_HEADERS {
            return Err(HeadError::Bad(431, "too many headers"));
        }
        headers.push((k.to_string(), v.trim().to_string()));
    }
    Ok(Request { method: words[0].to_string(), target, minor, headers, leftover })
}

/// Reads up to `n` body bytes (fewer if the client closes early, like a plain `read(n)`).
pub fn read_body(s: &mut TcpStream, req: &mut Request, n: usize) -> Vec<u8> {
    let mut body = std::mem::take(&mut req.leftover);
    body.truncate(n);
    body.reserve_exact(n - body.len());
    let _ = s.set_read_timeout(Some(IO_TIMEOUT));
    let mut chunk = vec![0u8; 64 * 1024];
    while body.len() < n {
        let want = (n - body.len()).min(chunk.len());
        match s.read(&mut chunk[..want]) {
            Ok(0) => break,
            Ok(k) => body.extend_from_slice(&chunk[..k]),
            Err(e) if e.kind() == io::ErrorKind::Interrupted => continue,
            Err(_) => break,
        }
    }
    body
}

/// `100 Continue` for clients that wait for it before sending a body.
pub fn send_continue(s: &mut TcpStream) {
    let _ = s.set_write_timeout(Some(IO_TIMEOUT));
    let _ = s.write_all(b"HTTP/1.1 100 Continue\r\n\r\n");
}

pub fn reason(code: u16) -> &'static str {
    match code {
        200 => "OK",
        206 => "Partial Content",
        400 => "Bad Request",
        401 => "Unauthorized",
        403 => "Forbidden",
        404 => "Not Found",
        405 => "Method Not Allowed",
        413 => "Request Entity Too Large",
        416 => "Requested Range Not Satisfiable",
        431 => "Request Header Fields Too Large",
        500 => "Internal Server Error",
        501 => "Not Implemented",
        503 => "Service Unavailable",
        505 => "HTTP Version Not Supported",
        _ => "Unknown",
    }
}

/// A response body: bytes in memory, or `len` bytes of a file from `offset`.
pub enum Body {
    Bytes(Vec<u8>),
    File { file: File, offset: u64, len: u64 },
}

impl Body {
    fn len(&self) -> u64 {
        match self {
            Body::Bytes(b) => b.len() as u64,
            Body::File { len, .. } => *len,
        }
    }
}

/// Writes the response and closes the connection gracefully.
pub fn respond(s: &mut TcpStream, code: u16, ctype: &str, body: Body, extra: &[(&str, String)]) {
    let _ = s.set_write_timeout(Some(IO_TIMEOUT));
    let mut head = format!(
        "HTTP/1.1 {code} {}\r\nServer: obdsync\r\nDate: {}\r\nContent-Type: {ctype}\r\nContent-Length: {}\r\n",
        reason(code),
        http_date(SystemTime::now()),
        body.len()
    );
    for (k, v) in extra {
        head.push_str(&format!("{k}: {v}\r\n"));
    }
    head.push_str("Connection: close\r\nCache-Control: no-store\r\n\r\n");
    let r = (|| -> io::Result<()> {
        match body {
            Body::Bytes(b) => {
                let mut all = head.into_bytes();
                all.extend_from_slice(&b);
                s.write_all(&all)?;
            }
            Body::File { mut file, offset, len } => {
                s.write_all(head.as_bytes())?;
                file.seek(SeekFrom::Start(offset))?;
                let sent = io::copy(&mut (&mut file).take(len), s)?;
                if sent != len {
                    return Err(io::Error::new(io::ErrorKind::UnexpectedEof, "file shrank while sending"));
                }
            }
        }
        s.flush()
    })();
    if r.is_err() {
        // the client went away or the file changed: a short response is detected by the phone's sha256 check
        let _ = s.shutdown(Shutdown::Both);
        return;
    }
    graceful_close(s);
}

/// Shut down writing, then read and discard until the client closes (at most 3 s in total), so the client sees
/// the end of the response instead of a reset.
pub fn graceful_close(s: &mut TcpStream) {
    let _ = s.shutdown(Shutdown::Write);
    let end = Instant::now() + DRAIN;
    let mut sink = [0u8; 4096];
    loop {
        let left = end.saturating_duration_since(Instant::now());
        if left.is_zero() || s.set_read_timeout(Some(left)).is_err() {
            break;
        }
        match s.read(&mut sink) {
            Ok(0) => break,
            Ok(_) => {}
            Err(e) if e.kind() == io::ErrorKind::Interrupted => {}
            Err(_) => break,
        }
    }
}

/// IMF-fixdate, e.g. `Thu, 26 Nov 2026 12:00:00 GMT`.
pub fn http_date(t: SystemTime) -> String {
    let secs = t.duration_since(UNIX_EPOCH).map(|d| d.as_secs()).unwrap_or(0) as i64;
    let days = secs.div_euclid(86400);
    let rem = secs.rem_euclid(86400);
    // civil-from-days (Howard Hinnant)
    let z = days + 719_468;
    let era = z.div_euclid(146_097);
    let doe = z - era * 146_097;
    let yoe = (doe - doe / 1460 + doe / 36524 - doe / 146_096) / 365;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let d = doy - (153 * mp + 2) / 5 + 1;
    let m = if mp < 10 { mp + 3 } else { mp - 9 };
    let y = yoe + era * 400 + i64::from(m <= 2);
    const WD: [&str; 7] = ["Thu", "Fri", "Sat", "Sun", "Mon", "Tue", "Wed"];
    const MON: [&str; 12] = ["Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec"];
    format!(
        "{}, {:02} {} {} {:02}:{:02}:{:02} GMT",
        WD[days.rem_euclid(7) as usize],
        d,
        MON[(m - 1) as usize],
        y,
        rem / 3600,
        rem % 3600 / 60,
        rem % 60
    )
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn dates() {
        assert_eq!(http_date(UNIX_EPOCH), "Thu, 01 Jan 1970 00:00:00 GMT");
        assert_eq!(http_date(UNIX_EPOCH + Duration::from_secs(1_795_694_400)), "Thu, 26 Nov 2026 12:00:00 GMT");
        assert_eq!(http_date(UNIX_EPOCH + Duration::from_secs(951_782_400)), "Tue, 29 Feb 2000 00:00:00 GMT");
    }

    #[test]
    fn head_end() {
        assert_eq!(find_head_end(b"GET / HTTP/1.1\r\nA: b\r\n\r\nxyz"), Some((21, 24)));
        assert_eq!(find_head_end(b"GET / HTTP/1.1\nA: b\n\nxyz"), Some((19, 21)));
        assert_eq!(find_head_end(b"GET / HTTP/1.1\r\nA: b\r\n"), None);
    }
}
