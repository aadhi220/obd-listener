// Windows version resource for the exe (shown in Explorer's Properties > Details).
fn main() {
    println!("cargo:rerun-if-changed=build.rs");
    let rustc = std::env::var("RUSTC").unwrap_or_else(|_| "rustc".into());
    if let Ok(out) = std::process::Command::new(rustc).arg("--version").output() {
        let v = String::from_utf8_lossy(&out.stdout);
        if let Some(ver) = v.split_whitespace().nth(1) {
            println!("cargo:rustc-env=OBDL_RUSTC={ver}");
        }
    }
    if std::env::var("CARGO_CFG_TARGET_OS").as_deref() == Ok("windows") {
        let mut res = winresource::WindowsResource::new();
        res.set("FileDescription", "OBD Listener: OBD-II dashboard and adapter tools");
        res.set("ProductName", "OBD Listener");
        res.set("OriginalFilename", "obd-listener.exe");
        res.set("LegalCopyright", "");
        if let Err(e) = res.compile() {
            println!("cargo:warning=no version resource: {e}");
        }
    }
}
