//! Prints what the analysis computes for recordings, as JSON lines (used to compare with other builds).
//!
//!     cargo run --release -p obdl-core --example analyze -- summary|overview FILE...
//!     cargo run --release -p obdl-core --example analyze -- health DATED... -- HISTORY...

use std::path::PathBuf;

use obdl_core::analysis;
use serde_json::json;

fn main() {
    let args: Vec<String> = std::env::args().skip(1).collect();
    let mode = args.first().cloned().unwrap_or_default();
    let files: Vec<PathBuf> = args.iter().skip(1).map(PathBuf::from).collect();
    match mode.as_str() {
        "summary" => {
            for f in files {
                let r = analysis::summarize(&f).map(serde_json::Value::Object).unwrap_or_else(|e| json!({"error": e.0}));
                println!("{}", r);
            }
        }
        "overview" => {
            for f in files {
                println!("{}", analysis::overview(&f, 400).unwrap_or_else(|e| json!({"error": e.0})));
            }
        }
        "health" => {
            let split = files.iter().position(|p| p.as_os_str() == "--").unwrap_or(files.len());
            let dated = &files[..split];
            let hist = if split < files.len() { &files[split + 1..] } else { &[][..] };
            let mut h = analysis::health(dated, hist);
            h.as_object_mut().unwrap().remove("generated");
            println!("{}", h);
        }
        _ => eprintln!("usage: analyze summary|overview FILE... | health DATED... -- HISTORY..."),
    }
}
