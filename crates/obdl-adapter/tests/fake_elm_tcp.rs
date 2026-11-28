//! A fake Wi-Fi ELM327 on 127.0.0.1 (synthetic replies) driving the adapter end to end over TCP.

use std::collections::HashMap;
use std::io::{Read, Write};
use std::net::{TcpListener, TcpStream};
use std::thread;
use std::time::Duration;

use obdl_adapter::{diag, open, Elm327};

fn replies() -> HashMap<&'static str, &'static str> {
    HashMap::from([
        ("ATDPN", "A6"),
        ("ATDP", "AUTO, ISO 15765-4 (CAN 11/500)"),
        ("ATI", "ELM327 v1.5"),
        ("ATRV", "12.4V"),
        ("0100", "SEARCHING...\r7E8064100983B8011\r7E906410080000000"),
        ("0120", "7E8064120800000 00"),
        ("0101", "7E80641018107650 4"),
        // six PIDs in one request: a three-frame ISO-TP reply
        ("010C0D0504110F", "7E8100E410C1AF80D32\r7E821057B04401 12A0F\r7E82246000000000000"),
        ("010C0D", "7E806410C1AF80D32"),
        ("010C", "7E804410C1AF8"),
        ("010C1", "7E804410C1AF8"),
        ("010D", "7E803410D32"),
        ("03", "7E80643020133042 0\r7E9024300"),
        ("07", "NO DATA"),
    ])
}

/// Serve one client like an ELM327: echo until ATE0, '\r' line ends, '>' prompt, replies split in two writes.
fn serve(mut s: TcpStream) {
    let table = replies();
    let mut echo = true;
    let mut line = Vec::new();
    let mut b = [0u8; 256];
    loop {
        let n = match s.read(&mut b) {
            Ok(0) | Err(_) => return,
            Ok(n) => n,
        };
        for &c in &b[..n] {
            if c != b'\r' {
                line.push(c);
                continue;
            }
            let cmd = String::from_utf8_lossy(&line).trim().to_uppercase();
            line.clear();
            let body: String = if cmd.is_empty() {
                String::new()
            } else if cmd == "ATZ" {
                echo = true;
                "\r\rELM327 v1.5".into()
            } else if let Some(r) = table.get(cmd.as_str()) {
                r.to_string()
            } else if cmd == "ATE0" {
                echo = false;
                "OK".into()
            } else if cmd.starts_with("AT") {
                "OK".into()
            } else if cmd.starts_with("ST") {
                "?".into()
            } else {
                "NO DATA".into()
            };
            let mut out = String::new();
            if echo && !cmd.is_empty() {
                out.push_str(&cmd);
                out.push('\r');
            }
            if !body.is_empty() {
                out.push_str(&body);
                out.push_str("\r\r");
            }
            out.push('>');
            let (a, z) = out.as_bytes().split_at(out.len() / 2);
            if s.write_all(a).is_err() {
                return;
            }
            thread::sleep(Duration::from_millis(2));
            if s.write_all(z).is_err() {
                return;
            }
        }
    }
}

fn fake_elm() -> String {
    let l = TcpListener::bind("127.0.0.1:0").unwrap();
    let addr = l.local_addr().unwrap();
    thread::spawn(move || {
        for s in l.incoming().flatten() {
            thread::spawn(move || serve(s));
        }
    });
    format!("127.0.0.1:{}", addr.port())
}

#[test]
fn drives_a_fake_adapter_over_tcp() {
    let target = fake_elm();
    let t = open("tcp", &target).unwrap();
    assert_eq!(t.name(), format!("tcp:{}", target));
    let log = std::sync::Arc::new(std::sync::Mutex::new(Vec::<(String, String)>::new()));
    let l2 = log.clone();
    let mut elm = Elm327::with_logger(t, Box::new(move |d, s| l2.lock().unwrap().push((d.into(), s.into()))));

    assert_eq!(elm.init().unwrap(), "ELM327 v1.5");
    // ATZ is echoed (the reply was raw), the logger saw it
    assert!(log.lock().unwrap().iter().any(|(d, s)| d == "<<" && s.starts_with("ATZ\r")));

    let (ok, lines) = elm.connect_vehicle(10.0).unwrap();
    assert!(ok);
    assert_eq!(lines[0], "SEARCHING...");
    assert_eq!(elm.protocol, Some(6));
    assert!(elm.is_can() && !elm.is_29bit());
    assert_eq!(elm.protocol_name, "AUTO, ISO 15765-4 (CAN 11/500)");

    let sup = elm.supported(0x01, &[]).unwrap();
    assert_eq!(sup.keys().collect::<Vec<_>>(), ["7E8", "7E9"]);
    assert_eq!(sup["7E8"], vec![0x01, 0x04, 0x05, 0x0B, 0x0C, 0x0D, 0x0F, 0x10, 0x11, 0x1C, 0x21]);
    assert_eq!(sup["7E9"], vec![0x01]);

    let v = elm.read_pids(&[0x0C, 0x0D, 0x05, 0x04, 0x11, 0x0F], 1.5, None).unwrap();
    assert_eq!(v.keys().copied().collect::<Vec<_>>(), [0x0C, 0x0D, 0x05, 0x04, 0x11, 0x0F]);
    assert_eq!(v[&0x0C]["7E8"], vec![0x1A, 0xF8]);
    assert_eq!(v[&0x0F]["7E8"], vec![0x46]);
    let raw = v[&0x0C].get("7E8").or_else(|| v[&0x0C].values().next()).unwrap();
    assert_eq!(obdl_core::decoders::decode_pid(0x0C, raw).0, Some(obdl_core::Value::Float(1726.0)));
    assert_eq!(elm.read_pids(&[0x0C], 2.0, Some(1)).unwrap()[&0x0C]["7E8"], vec![0x1A, 0xF8]);

    let (codes, r) = elm.dtcs(0x03).unwrap();
    assert!(r.ok());
    assert_eq!(codes["7E8"], vec!["P0133", "P0420"]);
    assert!(codes["7E9"].is_empty());
    let (codes, r) = elm.dtcs(0x07).unwrap();
    assert!(codes.is_empty() && !r.ok());
    assert_eq!(r.errors(), vec!["NO DATA"]);

    let rd = diag::readiness(&mut elm).unwrap();
    assert_eq!(
        rd,
        serde_json::json!({"7E8": {"mil": true, "dtc_count": 1, "monitors": {
            "Catalyst": "complete", "Evap system": "INCOMPLETE", "O2 sensor": "complete", "O2 sensor heater": "complete"}}})
    );
    elm.transport().close();
}

#[test]
fn cli_probe_and_o2diag_write_reports() {
    let target = fake_elm();
    let dir = std::env::temp_dir().join(format!("obdl-adapter-test-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&dir);
    let args = |v: &[&str]| v.iter().map(|s| s.to_string()).collect::<Vec<_>>();

    assert_eq!(obdl_adapter::cli::run(&args(&["o2diag", "--tcp", &target]), &dir), 0);
    assert_eq!(obdl_adapter::cli::run(&args(&["probe", "--tcp", &target]), &dir), 0);
    assert_eq!(obdl_adapter::cli::run(&args(&["probe"]), &dir), 1);

    let files: Vec<String> =
        std::fs::read_dir(&dir).unwrap().map(|e| e.unwrap().file_name().to_string_lossy().into_owned()).collect();
    let find = |pre: &str, ext: &str| {
        let f = files.iter().find(|f| f.starts_with(pre) && f.ends_with(ext)).unwrap_or_else(|| panic!("{pre}*{ext}"));
        std::fs::read_to_string(dir.join(f)).unwrap()
    };
    let o2: serde_json::Value = serde_json::from_str(&find("o2diag-", ".json")).unwrap();
    assert_eq!(o2["dtc_stored"]["7E8"], serde_json::json!(["P0133", "P0420"]));
    assert_eq!(o2["freeze_frame"], serde_json::json!({}));
    assert_eq!(
        o2.as_object().unwrap().keys().collect::<Vec<_>>(),
        ["readiness", "dtc_stored", "dtc_pending", "freeze_frame", "monitor_tests"]
    );
    let log = find("o2diag-", ".log");
    assert!(log.lines().next().unwrap().ends_with(" >> 'ATZ'"), "{log}");

    let probe: serde_json::Value = serde_json::from_str(&find("probe-", ".json")).unwrap();
    // the fake answers a bare OK to commands that must return data (ATPPS of 1.1 among them)
    assert_eq!(probe["adapter"]["behaves_like"], "1.0");
    let notes = probe["adapter"]["notes"].as_array().unwrap();
    assert!(notes.iter().any(|n| n.as_str().unwrap().starts_with("Answers a bare 'OK' to commands")), "{notes:?}");
    assert!(notes.iter().any(|n| n.as_str().unwrap().starts_with("Version '1.5' was never released")), "{notes:?}");
    assert_eq!(probe["vehicle"]["protocol"]["name"], "ISO 15765-4 CAN (11 bit, 500 kbaud)");
    assert_eq!(probe["vehicle"]["ecus"], serde_json::json!({"7E8": "Engine (ECM)", "7E9": "Transmission (TCM)"}));
    assert_eq!(probe["vehicle"]["throughput"]["multi_pid_request"], true);
    assert_eq!(probe["vehicle"]["dtc_pending"], serde_json::json!({"error": ["NO DATA"]}));
    let md = find("probe-", ".md");
    assert!(md.contains("- DTCs stored: {'7E8': ['P0133', 'P0420'], '7E9': []}, pending: {'error': ['NO DATA']}"), "{md}");
    assert!(md.contains("| 0C | Engine RPM | 1726.0 | rpm | `1A F8` |"), "{md}");
    let _ = std::fs::remove_dir_all(&dir);
}
