use super::*;
use std::collections::HashMap;
use std::time::Duration;

/// Answers each command from a table; unknown OBD requests get NO DATA, unknown AT commands "?".
struct Script {
    replies: HashMap<String, String>,
    pending: Option<String>,
}

impl Transport for Script {
    fn write(&mut self, data: &[u8]) -> Result<(), AdapterError> {
        let c = String::from_utf8_lossy(data).trim_end_matches('\r').to_string();
        let r = match self.replies.get(&c) {
            Some(r) => r.clone(),
            None if c.starts_with("AT") => "?".into(),
            None => "NO DATA".into(),
        };
        self.pending = Some(format!("{}\r\r>", r.replace('\n', "\r")));
        Ok(())
    }
    fn read_until_prompt(&mut self, _t: Duration) -> Result<(String, bool), AdapterError> {
        Ok(match self.pending.take() {
            Some(s) => (s, true),
            None => (String::new(), false),
        })
    }
    fn reset_input(&mut self) {}
    fn close(&mut self) {}
    fn name(&self) -> String {
        "script".into()
    }
}

fn elm(protocol: Option<u8>, replies: &[(&str, &str)]) -> Elm327 {
    let t = Script { replies: replies.iter().map(|(k, v)| (k.to_string(), v.to_string())).collect(), pending: None };
    let mut e = Elm327::new(Box::new(t));
    e.protocol = protocol;
    e
}

fn lines(v: &[&str]) -> Vec<String> {
    v.iter().map(|s| s.to_string()).collect()
}

fn h(s: &str) -> Vec<u8> {
    unhex(&s.replace(' ', ""))
}

#[test]
fn can_single_frames_keep_ecu_order() {
    let e = elm(Some(6), &[]);
    let p = e.parse(&lines(&["SEARCHING...", "7E9 06 41 00 98 18 00 01", "7E8 06 41 00 BE 3F A8 13", "NO DATA"]));
    assert_eq!(p.keys().collect::<Vec<_>>(), ["7E9", "7E8"]);
    assert_eq!(p["7E8"], vec![h("41 00 BE 3F A8 13")]);
}

#[test]
fn odd_hex_digits_spoil_the_ecu() {
    let e = elm(Some(6), &[]);
    // a lost character: this ECU's reply would otherwise decode with every value shifted
    let p = e.parse(&lines(&["7E8 04 41 0C 1A F", "7E8 03 41 0D 32", "7E9 03 41 0D 33"]));
    assert!(!p.contains_key("7E8"));
    assert_eq!(p["7E9"], vec![h("41 0D 33")]);
    // more than 8 data bytes cannot be one CAN frame
    let p = e.parse(&lines(&["7E8 03 41 0D 32 00 00 00 00 00 00"]));
    assert!(p.is_empty());
}

#[test]
fn short_single_frame_is_dropped() {
    let e = elm(Some(6), &[]);
    let p = e.parse(&lines(&["7E8 06 41 0C 1A", "7E8 00 41", "7E8 08 41 0C 1A F8 00 00 00", "7E8 03 41 0D 32"]));
    assert_eq!(p["7E8"], vec![h("41 0D 32")]);
    // too short for header + PCI: ignored, not spoiling
    let p = e.parse(&lines(&["7E8", "7E80"]));
    assert!(p.is_empty());
}

#[test]
fn isotp_multi_frame_reassembly() {
    let e = elm(Some(6), &[]);
    let p = e.parse(&lines(&[
        "7E8 10 14 49 02 01 31 47 31",
        "7E8 21 4A 43 35 34 34 34 52",
        "7E8 22 37 32 35 32 33 36 37",
    ]));
    let m = &p["7E8"][0];
    assert_eq!(m.len(), 0x14);
    assert_eq!(&m[..3], &[0x49, 0x02, 0x01]);
    assert_eq!(String::from_utf8_lossy(&m[3..]), "1G1JC5444R7252367");
}

#[test]
fn out_of_sequence_and_unfinished_messages_are_dropped() {
    let e = elm(Some(6), &[]);
    // CF 2 arrives without CF 1
    let p = e.parse(&lines(&["7E8 10 0E 41 0C 1A F8 0D 32", "7E8 22 05 7B 04 40 11 2A", "7E8 03 41 0D 33"]));
    assert_eq!(p["7E8"], vec![h("41 0D 33")]);
    // first frame with too few consecutive frames
    let p = e.parse(&lines(&["7E8 10 14 49 02 01 31 47 31", "7E8 21 4A 43 35 34 34 34 52"]));
    assert_eq!(p["7E8"], Vec::<Vec<u8>>::new());
    // a first frame must be a full 8 bytes
    let p = e.parse(&lines(&["7E8 10 08 41 0C 1A F8", "7E8 21 05 7B"]));
    assert_eq!(p["7E8"], Vec::<Vec<u8>>::new());
    // a single frame in the middle aborts the multi-frame message
    let p = e.parse(&lines(&["7E8 10 08 41 0C 1A F8 0D 32", "7E8 03 41 0D 33", "7E8 21 05 7B 00 00 00 00 00"]));
    assert_eq!(p["7E8"], vec![h("41 0D 33")]);
}

#[test]
fn twenty_nine_bit_headers() {
    let e = elm(Some(7), &[]);
    assert!(e.is_can() && e.is_29bit());
    let p = e.parse(&lines(&["18 DA F1 10 06 41 00 BE 3F A8 13", "18DAF11A03410D32"]));
    assert_eq!(p.keys().collect::<Vec<_>>(), ["10", "1A"]);
    assert_eq!(p["1A"], vec![h("41 0D 32")]);
}

#[test]
fn non_can_strips_header_and_checksum() {
    let e = elm(Some(3), &[]);
    assert!(!e.is_can());
    let p = e.parse(&lines(&["48 6B 10 41 0C 1A F8 AA", "486B1041", "48 6B 1 41 0C", "48 6B 11 41 0D 32 BB"]));
    assert_eq!(p["10"], vec![h("41 0C 1A F8")]);
    assert_eq!(p["11"], vec![h("41 0D 32")]);
    assert_eq!(p.len(), 2);
}

#[test]
fn read_pids_batched_and_all_or_nothing() {
    let mut e = elm(
        Some(6),
        &[
            ("010C0D", "7E8 06 41 0C 1A F8 0D 32\n7E9 07 41 0C 1A F8 0D 32 99\n7EA 05 41 0C 1A F8 0D"),
            ("010C0D05", "7E8 10 08 41 0C 1A F8 0D 32\n7E8 21 05 7B 00 00 00 00 00"),
            ("0167", "7E8 05 41 67 01 5A 00"),
            ("010C67", "7E8 07 41 0C 1A F8 67 01 5A"),
            ("010D", "7E8 05 41 0D 32 0C 1A"),
        ],
    );
    let v = e.read_pids(&[0x0C, 0x0D], 2.0, None).unwrap();
    assert_eq!(v.keys().collect::<Vec<_>>(), [&0x0C, &0x0D]);
    // 7E9 has an extra byte and 7EA is a byte short: both contribute nothing
    assert_eq!(v[&0x0C].keys().collect::<Vec<_>>(), ["7E8"]);
    assert_eq!(v[&0x0C]["7E8"], vec![0x1A, 0xF8]);
    assert_eq!(v[&0x0D]["7E8"], vec![0x32]);
    let v = e.read_pids(&[0x0C, 0x0D, 0x05], 2.0, None).unwrap();
    assert_eq!(v[&0x05]["7E8"], vec![0x7B]);
    // a PID of unknown length takes the rest when asked alone, and stops a batch
    let v = e.read_pids(&[0x67], 2.0, None).unwrap();
    assert_eq!(v[&0x67]["7E8"], vec![0x01, 0x5A, 0x00]);
    assert!(e.read_pids(&[0x0C, 0x67], 2.0, None).unwrap().is_empty());
    // an unrequested PID in the reply spoils the message
    assert!(e.read_pids(&[0x0D], 2.0, None).unwrap().is_empty());
}

#[test]
fn count_hint_is_appended() {
    let mut e = elm(Some(6), &[("010C1", "7E8 04 41 0C 1A F8")]);
    let v = e.read_pids(&[0x0C], 2.0, Some(1)).unwrap();
    assert_eq!(v[&0x0C]["7E8"], vec![0x1A, 0xF8]);
}

#[test]
fn supported_walks_the_bitmasks() {
    let mut e = elm(
        Some(6),
        &[
            ("0100", "7E9 06 41 00 80 00 00 00\n7E8 06 41 00 BE 3F A8 13"),
            ("0120", "7E8 06 41 20 80 01 00 00"),
            ("0900", "7E8 06 49 00 54 40 00 00"),
        ],
    );
    let s = e.supported(0x01, &[]).unwrap();
    assert_eq!(s.keys().collect::<Vec<_>>(), ["7E9", "7E8"]);
    assert_eq!(s["7E9"], vec![0x01]);
    assert_eq!(
        s["7E8"],
        vec![0x01, 0x03, 0x04, 0x05, 0x06, 0x07, 0x0B, 0x0C, 0x0D, 0x0E, 0x0F, 0x10, 0x11, 0x13, 0x15, 0x1C, 0x1F, 0x21, 0x30]
    );
    assert_eq!(e.supported(0x09, &[]).unwrap()["7E8"], vec![0x02, 0x04, 0x06, 0x0A]);
    assert!(e.supported(0x06, &[]).unwrap().is_empty());
}

#[test]
fn supported_last_bitmask_does_not_wrap() {
    let mut replies = vec![];
    let keys: Vec<String> = (0..8).map(|i| format!("01{:02X}", i * 0x20)).collect();
    let vals: Vec<String> = (0..8).map(|i| format!("7E8 06 41 {:02X} 00 00 00 01", i * 0x20)).collect();
    for i in 0..8 {
        replies.push((keys[i].as_str(), vals[i].as_str()));
    }
    let mut e = elm(Some(6), &replies);
    // only the "next bitmask" bits are set: nothing left after dropping them
    assert_eq!(e.supported(0x01, &[]).unwrap()["7E8"], Vec::<u8>::new());
}

#[test]
fn supported_freeze_frame_offset() {
    let mut e = elm(Some(6), &[("020000", "7E8 07 42 00 00 40 00 00 00")]);
    assert_eq!(e.supported(0x02, &[0x00]).unwrap()["7E8"], vec![0x02]);
}

#[test]
fn dtcs_can_and_non_can() {
    let mut e = elm(
        Some(6),
        &[
            ("03", "7E8 06 43 02 01 33 04 20\n7E9 02 43 00"),
            ("07", "7E8 10 0A 47 04 01 33 04 20\n7E8 21 C1 23 00 00 00 00 00"),
        ],
    );
    let (codes, r) = e.dtcs(0x03).unwrap();
    assert!(r.ok());
    assert_eq!(codes["7E8"], vec!["P0133", "P0420"]);
    assert_eq!(codes["7E9"], Vec::<String>::new());
    let (codes, _) = e.dtcs(0x07).unwrap();
    assert_eq!(codes["7E8"], vec!["P0133", "P0420", "U0123"]);
    let (codes, r) = e.dtcs(0x0A).unwrap();
    assert!(codes.is_empty() && !r.ok());
    assert_eq!(r.errors(), vec!["NO DATA"]);

    let mut e = elm(Some(3), &[("03", "48 6B 10 43 01 33 00 00 00 00 CC")]);
    assert_eq!(e.dtcs(0x03).unwrap().0["10"], vec!["P0133"]);
}

#[test]
fn negative_responses_and_uds() {
    let mut e = elm(
        Some(6),
        &[("ATSH7E0", "OK"), ("22F190", "7E8 03 7F 22 31"), ("22F187", "7E8 07 62 F1 87 41 42 43 44")],
    );
    assert_eq!(e.uds_read("7E0", 0xF190).unwrap(), (None, Some(0x31)));
    assert_eq!(e.uds_read("7E0", 0xF187).unwrap(), (Some(b"ABCD".to_vec()), None));
    assert_eq!(e.uds_read("7E0", 0xF18C).unwrap(), (None, None));
}

#[test]
fn vehicle_info_can() {
    let mut e = elm(
        Some(6),
        &[("0902", "7E8 10 14 49 02 01 31 47 31\n7E8 21 4A 43 35 34 34 34 52\n7E8 22 37 32 35 32 33 36 37")],
    );
    assert_eq!(e.vehicle_info(0x02).unwrap()["7E8"], b"1G1JC5444R7252367".to_vec());
}

#[test]
fn cmd_drops_echo_and_marks_timeouts() {
    let mut e = elm(None, &[("ATZ", "ATZ\n\nELM327 v1.5")]);
    assert_eq!(e.cmd("ATZ", 5.0).unwrap(), vec!["ELM327 v1.5"]);
    assert_eq!(e.init().unwrap(), "ELM327 v1.5");
    let mut e = elm(
        None,
        &[("0100", "SEARCHING...\n7E8 06 41 00 BE 3F A8 13"), ("ATDPN", "A6"), ("ATDP", "AUTO, ISO 15765-4 (CAN 11/500)")],
    );
    let (ok, l) = e.connect_vehicle(20.0).unwrap();
    assert!(ok);
    assert_eq!(l, vec!["SEARCHING...", "7E8 06 41 00 BE 3F A8 13"]);
    assert_eq!(e.protocol, Some(6));
    assert_eq!(e.protocol_name, "AUTO, ISO 15765-4 (CAN 11/500)");
    let mut e = elm(None, &[("0100", "SEARCHING...\nUNABLE TO CONNECT")]);
    assert!(!e.connect_vehicle(20.0).unwrap().0);
    assert_eq!(e.protocol, None);
    // the prompt never came: whatever arrived, then the marker
    let mut silent = Elm327::new(Box::new(Silent));
    assert_eq!(silent.cmd("ATRV", 0.0).unwrap(), vec!["12.", "<TIMEOUT>"]);
}

struct Silent;

impl Transport for Silent {
    fn write(&mut self, _d: &[u8]) -> Result<(), AdapterError> {
        Ok(())
    }
    fn read_until_prompt(&mut self, _t: Duration) -> Result<(String, bool), AdapterError> {
        Ok(("12.".into(), false))
    }
    fn reset_input(&mut self) {}
    fn close(&mut self) {}
    fn name(&self) -> String {
        "silent".into()
    }
}
