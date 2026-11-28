//! Runs a listener on a scratch data folder and opens a pairing code, for testing with
//! `tools/sync_client.py pair <link> --host 127.0.0.1` and `check-laptop`.
//!
//!     cargo run -p obdl-sync --example listen -- [data dir] [seconds]
//!
//! Without a data dir a new folder under the system temp dir is used. Drives go to `<data dir>/drives`.

use std::path::PathBuf;
use std::time::Duration;

fn main() {
    let mut args = std::env::args().skip(1);
    let dir = args
        .next()
        .map(PathBuf::from)
        .unwrap_or_else(|| std::env::temp_dir().join(format!("obdl-sync-listen-{}", obdl_sync::proto::random_hex(4))));
    let seconds: u64 = args.next().and_then(|s| s.parse().ok()).unwrap_or(600);
    std::fs::create_dir_all(&dir).expect("create data dir");
    println!("data dir: {}", dir.display());
    let listener = obdl_sync::SyncListener::new(&dir, &dir.join("drives"));
    let pairing = listener.new_pairing();
    if let Some(e) = pairing.get("error") {
        eprintln!("pairing failed: {e}");
        std::process::exit(1);
    }
    println!("LINK {}", pairing["link"].as_str().unwrap_or(""));
    println!("status: {}", listener.status());
    std::thread::sleep(Duration::from_secs(seconds));
    println!("status: {}", listener.status());
    listener.stop();
}
