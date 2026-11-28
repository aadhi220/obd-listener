//! OBD Listener: one program with the dashboard, replay, phone sync and the adapter tools.
//!
//! ```text
//! obd-listener                 dashboard on the adapter used last, opens the browser (also what a double-click does)
//! obd-listener dash  [...]     dashboard
//! obd-listener listen [...]    adapter tools: scan, probe, stream, sniff, o2diag, term
//! ```

mod app;
mod hub;
mod http;
mod live;
mod net;
mod paths;
mod replay;
mod settings;
mod tools;
mod update;

use std::net::SocketAddr;

const VERSION: &str = env!("CARGO_PKG_VERSION");
const DEFAULT_PORT: u16 = 8780;
/// Tried when Windows has reserved the default port (Hyper-V and WSL reserve large ranges around 8000-9000).
const FALLBACK_PORTS: std::ops::RangeInclusive<u16> = 18780..=18789;

fn usage() -> String {
    format!(
        "OBD Listener {VERSION}

  obd-listener                  dashboard in your browser (set up the adapter on its Connection page)
  obd-listener dash --ble MAC   dashboard on a BLE OBD adapter (find it with: obd-listener listen scan)
  obd-listener dash --port COM5 dashboard on a Bluetooth Classic / USB adapter
  obd-listener dash --tcp 192.168.0.10:35000   dashboard on a Wi-Fi adapter
  obd-listener dash --replay drive.csv         play a recorded drive
  obd-listener listen probe --ble MAC          what your adapter and car support (report in Documents/OBD Listener)
  obd-listener marks FILE|FOLDER               MARK presses in recordings and what the car was doing
  obd-listener check-layouts                   sanity-check the bundled layouts
  obd-listener <dash|listen> --help            all options
"
    )
}

const DASH_HELP: &str = "usage: obd-listener dash [--tcp HOST:PORT | --ble MAC | --port COMx | --replay FILE] [--speed X]
                         [--host H] [--http-port N] [--no-sync]

Configurable OBD dashboard. Without a source it reconnects to the adapter used last (or waits for one to be
chosen on the Connection page).

  --tcp HOST:PORT   Wi-Fi adapter, e.g. 192.168.0.10:35000
  --ble MAC         BLE adapter MAC or name
  --port COMx       Bluetooth Classic / USB serial COM port
  --replay FILE     recorded CSV to play back
  --speed X         replay speed (default 1)
  --host H          0.0.0.0 to open the dashboard from the head unit/phone (default 127.0.0.1)
  --http-port N     dashboard port, tried first (default 8780; falls back when Windows has reserved it)
  --no-sync         don't accept drives from paired phones
";

struct DashOpts {
    kind: Option<String>,
    target: Option<String>,
    speed: f64,
    host: String,
    port: Option<u16>,
    sync: bool,
}

fn parse_dash(args: &[String]) -> Result<DashOpts, String> {
    let mut o = DashOpts { kind: None, target: None, speed: 1.0, host: "127.0.0.1".into(), port: None, sync: true };
    let mut it = args.iter();
    while let Some(a) = it.next() {
        let (flag, inline) = match a.split_once('=') {
            Some((f, v)) if f.starts_with("--") => (f.to_string(), Some(v.to_string())),
            _ => (a.clone(), None),
        };
        let mut val = || inline.clone().or_else(|| it.next().cloned()).ok_or_else(|| format!("{flag} needs a value"));
        let source = |o: &mut DashOpts, k: &str, v: String| {
            if o.kind.is_some() {
                return Err("choose one of --tcp, --ble, --port, --replay".to_string());
            }
            o.kind = Some(k.into());
            o.target = Some(v);
            Ok(())
        };
        match flag.as_str() {
            "--tcp" => source(&mut o, "tcp", val()?)?,
            "--ble" => source(&mut o, "ble", val()?)?,
            "--port" => source(&mut o, "serial", val()?)?,
            "--replay" => source(&mut o, "replay", val()?)?,
            "--speed" => o.speed = obdl_core::py::float(&val()?).ok_or("--speed is a number")?,
            "--host" => o.host = val()?,
            "--http-port" => o.port = Some(val()?.parse().map_err(|_| "--http-port is a port number")?),
            "--no-sync" => o.sync = false,
            "-h" | "--help" => return Err(String::new()),
            other => return Err(format!("unrecognized argument: {other}")),
        }
    }
    Ok(o)
}

/// Bind the dashboard: the requested port (8780 unless `--http-port`), the port remembered from last time, 8780,
/// 18780-18789, then any free port. Windows (Hyper-V / WSL) reserves changing port ranges, 8275-8974 on some PCs.
/// The port that worked is remembered so bookmarks and a head unit's saved URL keep working. If another OBD
/// Listener already answers on a port, returns `Err(Some(port))` so the caller opens that one instead of starting
/// a second copy.
fn bind_dashboard(host: &str, requested: u16) -> Result<std::net::TcpListener, Option<u16>> {
    let remembered = settings::http_port();
    let list = net::candidates(requested, remembered, DEFAULT_PORT, FALLBACK_PORTS);
    match net::bind_first(host, &list, |m| println!("{m}")) {
        Ok((l, tried)) => {
            let actual = l.local_addr().map(|a| a.port()).unwrap_or(tried);
            if Some(actual) != remembered && tried != 0 {
                settings::save_http_port(actual);
            }
            Ok(l)
        }
        Err(net::NoPort::Running(p)) => Err(Some(p)),
        Err(net::NoPort::None) => {
            eprintln!("No free port for the dashboard.");
            Err(None)
        }
    }
}

fn open_browser(url: &str) {
    #[cfg(windows)]
    let r = std::process::Command::new("cmd").args(["/c", "start", "", url]).spawn();
    #[cfg(target_os = "macos")]
    let r = std::process::Command::new("open").arg(url).spawn();
    #[cfg(all(unix, not(target_os = "macos")))]
    let r = std::process::Command::new("xdg-open").arg(url).spawn();
    if r.is_err() {
        println!("Open {url} in your browser.");
    }
}

fn browse_host(host: &str) -> &str {
    if host == "0.0.0.0" || host == "::" || host.is_empty() { "127.0.0.1" } else { host }
}

fn serve(o: DashOpts, open: bool) -> i32 {
    let (kind, target) = match o.kind {
        Some(k) => (k, o.target),
        None => settings::saved_adapter(),
    };
    let (kind, target) = if kind == "replay" {
        let t = target.map(|t| paths::resolve(std::path::Path::new(&t)).to_string_lossy().into_owned());
        (kind, t)
    } else {
        (kind, target)
    };
    let listener = match bind_dashboard(&o.host, o.port.unwrap_or(DEFAULT_PORT)) {
        Ok(l) => l,
        Err(Some(p)) => {
            let url = format!("http://127.0.0.1:{p}");
            println!("OBD Listener is already running: {url}");
            if open {
                open_browser(&url);
            }
            return 0;
        }
        Err(None) => return 1,
    };
    let port = listener.local_addr().map(|a| a.port()).unwrap_or(0);
    let rt = match tokio::runtime::Builder::new_multi_thread().worker_threads(2).enable_all().build() {
        Ok(rt) => rt,
        Err(e) => {
            eprintln!("Error: {e}");
            return 1;
        }
    };
    let app = app::App::new(&kind, target.clone(), o.speed, o.sync);
    let shown = target.clone().map(|t| format!("{kind}:{t}")).unwrap_or_else(|| format!("{kind}:None"));
    let url = format!("http://{}:{}", browse_host(&o.host), port);
    println!("Dashboard: {url}  (source {shown})");
    if open {
        std::thread::spawn(move || {
            std::thread::sleep(std::time::Duration::from_millis(800));
            open_browser(&url);
        });
    }
    let router = http::router(app.clone());
    let res = rt.block_on(async move {
        let l = tokio::net::TcpListener::from_std(listener)?;
        let shutdown = async {
            let _ = tokio::signal::ctrl_c().await;
        };
        axum::serve(l, router.into_make_service_with_connect_info::<SocketAddr>()).with_graceful_shutdown(shutdown).await
    });
    app.shutdown();
    rt.shutdown_timeout(std::time::Duration::from_secs(1));
    match res {
        Ok(()) => 0,
        Err(e) => {
            eprintln!("Error: {e}");
            1
        }
    }
}

fn start() -> i32 {
    println!("{}", usage());
    println!("Data folder: {}\n", paths::data_root().display());
    println!("Starting the dashboard. Close this window to stop.\n");
    let o = DashOpts { kind: None, target: None, speed: 1.0, host: "127.0.0.1".into(), port: None, sync: true };
    serve(o, true)
}

fn run(args: &[String]) -> i32 {
    let Some(cmd) = args.first() else { return start() };
    let rest = &args[1..];
    match cmd.as_str() {
        "dash" => match parse_dash(rest) {
            Ok(o) => serve(o, false),
            Err(e) if e.is_empty() => {
                print!("{DASH_HELP}");
                0
            }
            Err(e) => {
                eprint!("{DASH_HELP}\nerror: {e}\n");
                2
            }
        },
        "listen" => obdl_adapter::cli::run(rest, &paths::reports_dir()),
        "marks" => tools::marks(rest),
        "check-layouts" => tools::check_layouts(),
        "dev" => match rest.first().map(String::as_str) {
            Some("derive") => tools::derive_trace(&rest[1..]),
            _ => {
                eprintln!("usage: obd-listener dev derive FILE");
                2
            }
        },
        "-V" | "--version" | "version" => {
            println!("{VERSION}");
            0
        }
        _ => {
            print!("{}", usage());
            0
        }
    }
}

fn main() {
    let args: Vec<String> = std::env::args().skip(1).collect();
    let double_clicked = args.is_empty();
    let code = run(&args);
    if code != 0 && double_clicked {
        println!("\nPress Enter to close.");
        let mut s = String::new();
        let _ = std::io::stdin().read_line(&mut s);
    }
    std::process::exit(code);
}
