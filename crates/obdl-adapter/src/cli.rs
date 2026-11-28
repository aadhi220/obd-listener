//! The `obdlisten` command line.
//!
//! ```text
//! obdlisten scan
//! obdlisten probe  (--port COM5 | --ble NAME_OR_MAC | --tcp HOST:PORT) [--sniff 5]
//! obdlisten stream (--port ... ) [--pids 0C,0D,05] [--csv log.csv] [--duration S] [--log] [--quiet]
//! obdlisten sniff  (--port ... ) [--seconds 10]
//! obdlisten o2diag (--port ... )
//! obdlisten term   (--port ... )
//! ```

use std::fs;
use std::io::{BufRead, Write};
use std::path::{Path, PathBuf};

use chrono::{Local, Timelike};
use serde_json::{json, Map, Value as Json};

use crate::ble::{discover_blocking, BleTransport};
use crate::console;
use crate::diag;
use crate::elm::Elm327;
use crate::error::AdapterError;
use crate::ports::{bt_classic_names, comports};
use crate::probe;
use crate::pyfmt::{dumps, head, repr, repr_str, str_of};
use crate::stream;
use crate::transport::{SerialTransport, TcpTransport, Transport};

const PROG: &str = "obdlisten";
const SUBCOMMANDS: &[(&str, &str)] = &[
    ("scan", "find the adapter (COM ports + BLE)"),
    ("probe", "full capability report (adapter + car)"),
    ("stream", "live dashboard of supported PIDs"),
    ("sniff", "raw CAN bus monitor (ATMA)"),
    ("o2diag", "freeze frame, readiness and O2 self-test results"),
    ("term", "type raw commands"),
];
const OBD_NAME_HINTS: &[&str] = &["OBD", "ELM", "V-LINK", "VLINK", "VGATE", "ICAR", "KONNWEI", "VIECAR", "CAR", "SCAN", "BT"];
const OBD_BLE_SERVICES: &[&str] = &["0000fff0", "0000ffe0", "000018f0", "e7810a71"];

// ------------------------------------------------------------------------------------------------ options

#[derive(Clone, Copy, PartialEq)]
enum Kind {
    Str,
    Int,
    Float,
    Flag,
}

struct OptSpec {
    name: &'static str,
    kind: Kind,
    help: &'static str,
}

const CONN: &[OptSpec] = &[
    OptSpec { name: "--port", kind: Kind::Str, help: "COM port of a Bluetooth Classic adapter, e.g. COM5" },
    OptSpec { name: "--ble", kind: Kind::Str, help: "BLE adapter name or MAC" },
    OptSpec { name: "--tcp", kind: Kind::Str, help: "Wi-Fi adapter, HOST:PORT (usually 192.168.0.10:35000)" },
    OptSpec { name: "--baud", kind: Kind::Int, help: "serial baud rate (default 38400)" },
];

fn sub_opts(sub: &str) -> Vec<&'static OptSpec> {
    const PROBE: &[OptSpec] = &[OptSpec { name: "--sniff", kind: Kind::Float, help: "also listen to the raw CAN bus for N seconds" }];
    const STREAM: &[OptSpec] = &[
        OptSpec { name: "--pids", kind: Kind::Str, help: "comma-separated hex PIDs, default all supported" },
        OptSpec { name: "--csv", kind: Kind::Str, help: "write every cycle to this CSV file" },
        OptSpec { name: "--duration", kind: Kind::Float, help: "stop after N seconds" },
        OptSpec { name: "--log", kind: Kind::Flag, help: "save raw adapter traffic to reports/" },
        OptSpec { name: "--quiet", kind: Kind::Flag, help: "no live dashboard (for background logging)" },
    ];
    const SNIFF: &[OptSpec] = &[OptSpec { name: "--seconds", kind: Kind::Float, help: "seconds to listen (default 10)" }];
    let extra: &[OptSpec] = match sub {
        "probe" => PROBE,
        "stream" => STREAM,
        "sniff" => SNIFF,
        _ => &[],
    };
    if sub == "scan" {
        return Vec::new();
    }
    CONN.iter().chain(extra.iter()).collect()
}

#[derive(Default)]
struct Args {
    port: Option<String>,
    ble: Option<String>,
    tcp: Option<String>,
    baud: Option<i64>,
    sniff: Option<f64>,
    pids: Option<String>,
    csv: Option<String>,
    duration: Option<f64>,
    log: bool,
    quiet: bool,
    seconds: Option<f64>,
}

enum Parsed {
    Run(String, Args),
    Help(String),
    Error(String),
}

fn usage_main() -> String {
    format!(
        "usage: {} [-h] {{{}}} ...",
        PROG,
        SUBCOMMANDS.iter().map(|s| s.0).collect::<Vec<_>>().join(",")
    )
}

fn help_main() -> String {
    let mut s = format!("{}\n\nELM327 Bluetooth OBD-II listener\n\npositional arguments:\n", usage_main());
    for (n, h) in SUBCOMMANDS {
        s.push_str(&format!("    {:<10} {}\n", n, h));
    }
    s.push_str("\noptions:\n  -h, --help  show this help message and exit\n");
    s
}

fn usage_sub(sub: &str) -> String {
    let opts = sub_opts(sub);
    let mut s = format!("usage: {} {} [-h]", PROG, sub);
    for o in opts {
        let meta = o.name.trim_start_matches('-').to_uppercase();
        if o.kind == Kind::Flag {
            s.push_str(&format!(" [{}]", o.name));
        } else {
            s.push_str(&format!(" [{} {}]", o.name, meta));
        }
    }
    s
}

fn help_sub(sub: &str) -> String {
    let mut s = format!("{}\n\noptions:\n  -h, --help            show this help message and exit\n", usage_sub(sub));
    for o in sub_opts(sub) {
        let left = if o.kind == Kind::Flag {
            o.name.to_string()
        } else {
            format!("{} {}", o.name, o.name.trim_start_matches('-').to_uppercase())
        };
        s.push_str(&format!("  {:<21} {}\n", left, o.help));
    }
    s
}

fn looks_negative_number(s: &str) -> bool {
    s.starts_with('-') && s[1..].parse::<f64>().is_ok()
}

fn parse_args(argv: &[String]) -> Parsed {
    let Some(sub) = argv.first() else {
        return Parsed::Error(format!("{}\n{}: error: the following arguments are required: cmd", usage_main(), PROG));
    };
    if sub == "-h" || sub == "--help" {
        return Parsed::Help(help_main());
    }
    if !SUBCOMMANDS.iter().any(|s| s.0 == sub) {
        let choices = SUBCOMMANDS.iter().map(|s| format!("'{}'", s.0)).collect::<Vec<_>>().join(", ");
        return Parsed::Error(format!(
            "{}\n{}: error: argument cmd: invalid choice: {} (choose from {})",
            usage_main(),
            PROG,
            repr_str(sub),
            choices
        ));
    }
    let specs = sub_opts(sub);
    let err = |m: String| Parsed::Error(format!("{}\n{} {}: error: {}", usage_sub(sub), PROG, sub, m));
    let mut a = Args::default();
    let mut conn_seen: Option<&str> = None;
    let mut i = 1;
    while i < argv.len() {
        let arg = &argv[i];
        i += 1;
        if arg == "-h" || arg == "--help" {
            return Parsed::Help(help_sub(sub));
        }
        if !arg.starts_with("--") {
            return err(format!("unrecognized arguments: {}", arg));
        }
        let (key, inline) = match arg.split_once('=') {
            Some((k, v)) => (k, Some(v.to_string())),
            None => (arg.as_str(), None),
        };
        let spec = match specs.iter().find(|s| s.name == key) {
            Some(s) => *s,
            None => {
                let m: Vec<_> = specs.iter().filter(|s| s.name.starts_with(key)).collect();
                match m.len() {
                    1 => *m[0],
                    0 => return err(format!("unrecognized arguments: {}", arg)),
                    _ => {
                        let names = m.iter().map(|s| s.name).collect::<Vec<_>>().join(", ");
                        return err(format!("ambiguous option: {} could match {}", key, names));
                    }
                }
            }
        };
        let value = if spec.kind == Kind::Flag {
            if inline.is_some() {
                return err(format!("argument {}: ignored explicit argument {}", spec.name, repr_str(inline.as_deref().unwrap_or(""))));
            }
            String::new()
        } else if let Some(v) = inline {
            v
        } else if i < argv.len() && (!argv[i].starts_with('-') || looks_negative_number(&argv[i])) {
            i += 1;
            argv[i - 1].clone()
        } else {
            return err(format!("argument {}: expected one argument", spec.name));
        };
        if matches!(spec.name, "--port" | "--ble" | "--tcp") {
            if let Some(prev) = conn_seen {
                if prev != spec.name {
                    return err(format!("argument {}: not allowed with argument {}", spec.name, prev));
                }
            }
            conn_seen = Some(spec.name);
        }
        let as_f = |v: &str| obdl_core::py::float(v);
        match spec.name {
            "--port" => a.port = Some(value),
            "--ble" => a.ble = Some(value),
            "--tcp" => a.tcp = Some(value),
            "--pids" => a.pids = Some(value),
            "--csv" => a.csv = Some(value),
            "--log" => a.log = true,
            "--quiet" => a.quiet = true,
            "--baud" => match value.trim().replace('_', "").parse::<i64>() {
                Ok(n) => a.baud = Some(n),
                Err(_) => return err(format!("argument --baud: invalid int value: {}", repr_str(&value))),
            },
            name => match as_f(&value) {
                Some(f) => match name {
                    "--sniff" => a.sniff = Some(f),
                    "--duration" => a.duration = Some(f),
                    _ => a.seconds = Some(f),
                },
                None => return err(format!("argument {}: invalid float value: {}", name, repr_str(&value))),
            },
        }
    }
    Parsed::Run(sub.clone(), a)
}

// ------------------------------------------------------------------------------------------------ helpers

fn stamp() -> String {
    Local::now().format("%Y%m%d-%H%M%S").to_string()
}

/// `datetime.now().isoformat()`: microseconds, left out when zero.
fn iso_now() -> String {
    let now = Local::now().naive_local();
    if now.nanosecond() / 1000 == 0 {
        now.format("%Y-%m-%dT%H:%M:%S").to_string()
    } else {
        format!("{}.{:06}", now.format("%Y-%m-%dT%H:%M:%S"), (now.nanosecond() / 1000) % 1_000_000)
    }
}

fn say(s: &str) {
    println!("{}", s);
}

/// The adapter log writer: one line per exchange, `HH:MM:SS.mmm >> 'command'`.
fn file_logger(path: &Path) -> Result<crate::elm::Logger, AdapterError> {
    let mut f = fs::File::create(path)?;
    Ok(Box::new(move |dir: &str, text: &str| {
        let line = format!("{} {} {}\n", Local::now().format("%H:%M:%S%.3f"), dir, repr_str(text));
        let _ = f.write_all(line.as_bytes());
    }))
}

struct Conn {
    elm: Elm327,
    name: String,
}

impl Conn {
    fn close(mut self) {
        self.elm.transport().close();
    }
}

fn open_elm(a: &Args, log_path: Option<&Path>) -> Result<Conn, CliError> {
    let t: Box<dyn Transport> = if let Some(p) = &a.port {
        let baud = u32::try_from(a.baud.unwrap_or(38400)).map_err(|_| CliError::Adapter(AdapterError::new("ValueError: bad baud rate")))?;
        Box::new(SerialTransport::new(p, baud)?)
    } else if let Some(b) = &a.ble {
        Box::new(BleTransport::new(b)?)
    } else if let Some(t) = &a.tcp {
        Box::new(TcpTransport::new(t)?)
    } else {
        return Err(CliError::Exit("Pick a connection: --port COMx, --ble NAME_OR_MAC or --tcp HOST:PORT".into()));
    };
    let name = t.name();
    let mut elm = Elm327::new(t);
    if let Some(p) = log_path {
        elm.set_logger(Some(file_logger(p)?));
    }
    println!("Connected via {}", name);
    if let Err(e) = elm.init() {
        elm.transport().close();
        return Err(e.into());
    }
    Ok(Conn { elm, name })
}

enum CliError {
    /// Message for stderr, exit status 1 (like `sys.exit("...")`).
    Exit(String),
    Adapter(AdapterError),
}

impl From<AdapterError> for CliError {
    fn from(e: AdapterError) -> Self {
        CliError::Adapter(e)
    }
}

impl From<std::io::Error> for CliError {
    fn from(e: std::io::Error) -> Self {
        CliError::Adapter(e.into())
    }
}

/// Run `body` on an open connection and close the transport afterwards, whatever happened.
fn with_conn<T>(mut c: Conn, body: impl FnOnce(&mut Elm327, &str) -> Result<T, CliError>) -> Result<T, CliError> {
    let name = c.name.clone();
    let r = body(&mut c.elm, &name);
    c.close();
    r
}

// ----------------------------------------------------------------------------------------------- commands

fn mac_in_hwid(hwid: &str) -> String {
    let h = hwid.to_uppercase();
    let b = h.as_bytes();
    for i in 0..b.len() {
        if b[i] == b'&' && i + 14 <= b.len() {
            let mac = &b[i + 1..i + 13];
            if mac.iter().all(|c| c.is_ascii_digit() || (b'A'..=b'F').contains(c)) && b[i + 13] == b'_' {
                return String::from_utf8_lossy(mac).into_owned();
            }
        }
    }
    String::new()
}

fn cmd_scan() -> Result<(), CliError> {
    let names = bt_classic_names();
    println!("Serial / Bluetooth Classic ports:");
    match comports() {
        Ok(ports) => {
            for p in ports {
                let mac = mac_in_hwid(&p.hwid);
                let mut who = names.get(&mac).cloned().unwrap_or_default();
                if mac == "000000000000" {
                    who = "(incoming port, not a device)".into();
                }
                let up = who.to_uppercase();
                let flag = if OBD_NAME_HINTS.iter().any(|h| up.contains(h)) { "  <-- looks like OBD" } else { "" };
                println!("  {:<6} {:<45} {}{}", p.device, p.description, who, flag);
            }
        }
        Err(e) => return Err(CliError::Adapter(AdapterError::new(e))),
    }
    println!("\nBLE devices nearby (8 s scan):");
    match discover_blocking(8.0) {
        Ok(found) => {
            let mut rows: Vec<(bool, i32, String, String, Option<i16>, bool)> = found
                .into_iter()
                .map(|d| {
                    let up = d.name.to_uppercase();
                    let likely = OBD_NAME_HINTS.iter().any(|h| up.contains(h))
                        || d.services.iter().any(|s| OBD_BLE_SERVICES.contains(&head(s, 8).as_str()));
                    let r = match d.rssi {
                        Some(r) if r != 0 => r as i32,
                        _ => -999,
                    };
                    (!likely, -r, d.address, d.name, d.rssi, likely)
                })
                .collect();
            rows.sort();
            for (_, _, addr, nm, rssi, likely) in rows {
                let rs = rssi.map(|r| r.to_string()).unwrap_or_else(|| "None".into());
                let nm = if nm.is_empty() { "(no name)".to_string() } else { nm };
                println!("  {}  {:>4} dBm  {}{}", addr, rs, nm, if likely { "  <-- looks like OBD" } else { "" });
            }
        }
        Err(e) => println!("  BLE scan failed: {}", e),
    }
    println!(
        "\nClassic adapter not listed? Pair it first: Windows Settings > Bluetooth & devices > Add device \
         (PIN is usually 1234 or 0000). Windows then creates an outgoing COM port for it."
    );
    Ok(())
}

fn get<'a>(m: &'a Json, k: &str) -> &'a Json {
    m.get(k).unwrap_or(&Json::Null)
}

/// The probe report as Markdown.
pub fn to_markdown(r: &Json) -> String {
    let a = get(r, "adapter");
    let empty = json!({});
    let v = r.get("vehicle").unwrap_or(&empty);
    let time = head(get(r, "time").as_str().unwrap_or(""), 19);
    let mut out: Vec<String> = vec![
        format!("# OBD adapter probe ({})", time),
        String::new(),
        format!("Transport: `{}`", str_of(get(r, "transport"))),
        String::new(),
        "## Adapter".into(),
        String::new(),
        format!("- Reports: **{}**", str_of(get(a, "version_reported"))),
        format!("- Behaves like: ELM327 v{}", str_of(get(a, "behaves_like"))),
        format!("- Voltage: {}", str_of(get(a, "voltage"))),
    ];
    for n in get(a, "notes").as_array().into_iter().flatten() {
        out.push(format!("- {}", str_of(n)));
    }
    out.push(String::new());
    out.push("| Command | Since | Purpose | Supported | Reply |".into());
    out.push("|---|---|---|---|---|".into());
    for m in get(a, "at_matrix").as_array().into_iter().flatten() {
        out.push(format!(
            "| `{}` | {} | {} | {} | `{}` |",
            str_of(get(m, "cmd")),
            str_of(get(m, "since")),
            str_of(get(m, "purpose")),
            if get(m, "supported").as_bool() == Some(true) { "yes" } else { "no" },
            head(&str_of(get(m, "reply")), 50)
        ));
    }
    out.extend(["".into(), "## Vehicle".into(), "".into()]);
    if !v.get("connected").is_some_and(|c| c.as_bool() == Some(true)) {
        let fr: Vec<String> = v.get("first_reply").and_then(Json::as_array).into_iter().flatten().map(str_of).collect();
        out.push(format!("No reply from the car: `{}`", fr.join(" | ")));
        return out.join("\n") + "\n";
    }
    let ecus: Vec<String> = get(v, "ecus")
        .as_object()
        .into_iter()
        .flatten()
        .map(|(k, n)| format!("{} ({})", k, str_of(n)))
        .collect();
    out.extend([
        format!("- Protocol: {}", str_of(get(get(v, "protocol"), "name"))),
        format!("- ECUs: {}", ecus.join(", ")),
        format!("- Throughput: `{}`", repr(get(v, "throughput"))),
        format!(
            "- DTCs stored: {}, pending: {}, permanent: {}",
            repr(get(v, "dtc_stored")),
            repr(get(v, "dtc_pending")),
            repr(get(v, "dtc_permanent"))
        ),
        format!("- Freeze-frame PIDs: {}", repr(get(v, "service02_freeze_frame_pids"))),
        format!("- On-board monitor IDs (service 06): {}", repr(get(v, "service06_monitor_ids"))),
        String::new(),
    ]);
    for (ecu, info) in get(v, "service09").as_object().into_iter().flatten() {
        out.push(format!("### Vehicle info from {}", ecu));
        for (k, val) in info.as_object().into_iter().flatten() {
            out.push(format!("- {}: `{}`", k, str_of(val)));
        }
        out.push(String::new());
    }
    for (ecu, ids) in get(v, "uds_identification").as_object().into_iter().flatten() {
        let Some(ids) = ids.as_object().filter(|m| !m.is_empty()) else { continue };
        out.push(format!("### UDS identification from {}", ecu));
        for (k, val) in ids {
            out.push(format!("- {}: `{}`", k, str_of(val)));
        }
        out.push(String::new());
    }
    for (ecu, rows) in get(v, "service01").as_object().into_iter().flatten() {
        let rows = rows.as_array().map(Vec::as_slice).unwrap_or(&[]);
        out.extend([
            format!("### Live data from {} ({} PIDs)", ecu, rows.len()),
            String::new(),
            "| PID | Name | Value | Unit | Raw |".into(),
            "|---|---|---|---|---|".into(),
        ]);
        for x in rows {
            out.push(format!(
                "| {} | {} | {} | {} | `{}` |",
                str_of(get(x, "pid")),
                str_of(get(x, "name")),
                str_of(get(x, "value")),
                str_of(get(x, "unit")),
                str_of(get(x, "raw"))
            ));
        }
        out.push(String::new());
    }
    if let Some(b) = v.get("bus_monitor") {
        let ids: Vec<String> = get(b, "ids")
            .as_object()
            .into_iter()
            .flatten()
            .take(40)
            .map(|(k, n)| format!("`{}`\u{d7}{}", k, str_of(n)))
            .collect();
        out.extend([
            "### Raw CAN bus (ATMA)".into(),
            String::new(),
            format!(
                "{} frames, {} IDs, {} frames/s, buffer full: {}",
                str_of(get(b, "frames")),
                str_of(get(b, "unique_ids")),
                str_of(get(b, "frames_per_s")),
                str_of(get(b, "buffer_full"))
            ),
            String::new(),
            ids.join(", "),
        ]);
    }
    out.join("\n") + "\n"
}

fn cmd_probe(a: &Args, reports: &Path) -> Result<(), CliError> {
    fs::create_dir_all(reports)?;
    let s = stamp();
    let log = reports.join(format!("probe-{}.log", s));
    let conn = open_elm(a, Some(&log))?;
    let sniff = a.sniff.unwrap_or(0.0);
    let report = with_conn(conn, |elm, tname| {
        println!("\n== Adapter ==");
        let mut report = Map::new();
        report.insert("time".into(), json!(iso_now()));
        report.insert("transport".into(), json!(tname));
        let adapter = probe::probe_adapter(elm, &mut say)?;
        for n in adapter["notes"].as_array().into_iter().flatten() {
            println!("  * {}", str_of(n));
        }
        println!(
            "  Behaves like ELM327 v{}; voltage {}",
            str_of(&adapter["behaves_like"]),
            str_of(&adapter["voltage"])
        );
        report.insert("adapter".into(), adapter);
        println!("\n== Vehicle ==");
        let vehicle = probe::probe_vehicle(elm, &mut say, sniff)?;
        report.insert("vehicle".into(), vehicle);
        elm.cmd("ATD", 2.0)?;
        Ok(Json::Object(report))
    })?;
    let jp = reports.join(format!("probe-{}.json", s));
    fs::write(&jp, dumps(&report, Some(2)))?;
    let mp = reports.join(format!("probe-{}.md", s));
    fs::write(&mp, to_markdown(&report))?;
    println!("\nReport: {}\nJSON:   {}\nRaw log: {}", mp.display(), jp.display(), log.display());
    Ok(())
}

fn parse_pid_list(s: &str) -> Result<Vec<u8>, CliError> {
    s.split(',')
        .map(|p| {
            let t = p.trim();
            let t = t.strip_prefix("0x").or_else(|| t.strip_prefix("0X")).unwrap_or(t);
            u8::from_str_radix(&t.replace('_', ""), 16).map_err(|_| {
                CliError::Adapter(AdapterError::new(format!(
                    "ValueError: invalid literal for int() with base 16: {}",
                    repr_str(p)
                )))
            })
        })
        .collect()
}

fn cmd_stream(a: &Args, reports: &Path) -> Result<(), CliError> {
    fs::create_dir_all(reports)?;
    let pids = a.pids.as_deref().map(parse_pid_list).transpose()?;
    let log: Option<PathBuf> = a.log.then(|| reports.join(format!("stream-{}.log", stamp())));
    let conn = open_elm(a, log.as_deref())?;
    with_conn(conn, |elm, _| Ok(stream::run(elm, pids.as_deref(), a.csv.as_deref(), a.duration, a.quiet)?))
}

fn cmd_sniff(a: &Args, reports: &Path) -> Result<(), CliError> {
    fs::create_dir_all(reports)?;
    let s = stamp();
    let conn = open_elm(a, Some(&reports.join(format!("sniff-{}.log", s))))?;
    let seconds = a.seconds.unwrap_or(10.0);
    with_conn(conn, |elm, _| {
        let (ok, lines) = elm.connect_vehicle(20.0)?;
        if !ok {
            println!("No reply from the car: {}", lines.join(" | "));
            return Ok(());
        }
        let res = probe::sniff(elm, seconds, &mut say)?;
        for (cid, n) in res["ids"].as_object().into_iter().flatten().take(50) {
            println!("  {}: {}", cid, n);
        }
        fs::write(reports.join(format!("sniff-{}.json", s)), dumps(&res, Some(2)))?;
        Ok(())
    })
}

fn cmd_o2diag(a: &Args, reports: &Path) -> Result<(), CliError> {
    fs::create_dir_all(reports)?;
    let s = stamp();
    let conn = open_elm(a, Some(&reports.join(format!("o2diag-{}.log", s))))?;
    let rep = with_conn(conn, |elm, _| Ok(diag::run(elm, &mut say)?))?;
    let p = reports.join(format!("o2diag-{}.json", s));
    fs::write(&p, dumps(&rep, Some(2)))?;
    println!("\nSaved {}", p.display());
    Ok(())
}

fn cmd_term(a: &Args) -> Result<(), CliError> {
    let conn = open_elm(a, None)?;
    println!("Raw terminal. Type AT/OBD commands (e.g. ATRV, 010C). Empty line or Ctrl+C to quit.");
    console::catch_ctrl_c();
    with_conn(conn, |elm, _| {
        let stdin = std::io::stdin();
        loop {
            print!("> ");
            let _ = std::io::stdout().flush();
            let mut line = String::new();
            match stdin.lock().read_line(&mut line) {
                Ok(0) | Err(_) => break,
                Ok(_) => {}
            }
            if console::interrupted() {
                break;
            }
            let c = line.trim();
            if c.is_empty() {
                break;
            }
            for l in elm.cmd(c, 10.0)? {
                println!("{}", l);
            }
        }
        Ok(())
    })
}

/// Run the CLI with `args` (the arguments after the program name); reports go to `reports_dir`.
/// Returns the process exit status.
pub fn run(args: &[String], reports_dir: &Path) -> i32 {
    let (sub, a) = match parse_args(args) {
        Parsed::Run(s, a) => (s, a),
        Parsed::Help(h) => {
            print!("{}", h);
            return 0;
        }
        Parsed::Error(e) => {
            eprintln!("{}", e);
            return 2;
        }
    };
    let r = match sub.as_str() {
        "scan" => cmd_scan(),
        "probe" => cmd_probe(&a, reports_dir),
        "stream" => cmd_stream(&a, reports_dir),
        "sniff" => cmd_sniff(&a, reports_dir),
        "o2diag" => cmd_o2diag(&a, reports_dir),
        _ => cmd_term(&a),
    };
    let _ = std::io::stdout().flush();
    match r {
        Ok(()) => 0,
        Err(CliError::Exit(m)) => {
            eprintln!("{}", m);
            1
        }
        Err(CliError::Adapter(e)) => {
            eprintln!("Error: {}", e);
            1
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn args(v: &[&str]) -> Vec<String> {
        v.iter().map(|s| s.to_string()).collect()
    }

    #[test]
    fn parses_options() {
        match parse_args(&args(&["stream", "--tcp=127.0.0.1:1", "--pids", "0C,0D", "--dur", "5", "--quiet"])) {
            Parsed::Run(s, a) => {
                assert_eq!(s, "stream");
                assert_eq!(a.tcp.as_deref(), Some("127.0.0.1:1"));
                assert_eq!(a.pids.as_deref(), Some("0C,0D"));
                assert_eq!(a.duration, Some(5.0));
                assert!(a.quiet && !a.log);
            }
            _ => panic!("should parse"),
        }
        assert!(matches!(parse_args(&args(&["probe", "--port", "COM5", "--ble", "x"])), Parsed::Error(_)));
        assert!(matches!(parse_args(&args(&["dashboard"])), Parsed::Error(_)));
        assert!(matches!(parse_args(&args(&["sniff", "--seconds", "abc"])), Parsed::Error(_)));
        assert!(matches!(parse_args(&args(&["scan", "--port", "COM1"])), Parsed::Error(_)));
        assert!(matches!(parse_args(&args(&["probe", "-h"])), Parsed::Help(_)));
    }

    #[test]
    fn mac_from_hwid() {
        assert_eq!(
            mac_in_hwid(r"BTHENUM\{00001101-0000-1000-8000-00805F9B34FB}_LOCALMFG&0002\7&2A1B3C4D&0&001DA5000123_C00000000"),
            "001DA5000123"
        );
        assert_eq!(mac_in_hwid("USB VID:PID=0403:6001"), "");
    }

    #[test]
    fn pid_list() {
        assert_eq!(parse_pid_list("0C, 0d,0x05").ok(), Some(vec![0x0C, 0x0D, 0x05]));
        assert!(parse_pid_list("0C,zz").is_err());
    }
}
