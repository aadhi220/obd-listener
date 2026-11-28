//! The SVG must match the reference renderer byte for byte; the fixtures were produced by it from synthetic
//! inputs (made-up ids and keys).

use std::path::PathBuf;

use obdl_sync::qr;

fn fixtures() -> PathBuf {
    PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("tests").join("fixtures")
}

#[test]
fn named_fixtures_match() {
    for name in ["short", "hello", "pair_ascii", "pair_fallback_port", "pair_unicode", "v7", "v10_max"] {
        let text = std::fs::read_to_string(fixtures().join(format!("{name}.txt"))).unwrap();
        let want = std::fs::read_to_string(fixtures().join(format!("{name}.svg"))).unwrap();
        assert_eq!(qr::svg(&text), want, "fixture {name}");
    }
}

#[test]
fn every_version_matches() {
    let raw = std::fs::read_to_string(fixtures().join("versions.json")).unwrap();
    let cases: serde_json::Value = serde_json::from_str(&raw).unwrap();
    let mut sizes = std::collections::BTreeSet::new();
    for c in cases.as_array().unwrap() {
        let text = c["text"].as_str().unwrap();
        let size = c["size"].as_u64().unwrap() as usize;
        assert_eq!(qr::encode(text.as_bytes()).unwrap().len(), size, "size for {} bytes", text.len());
        assert_eq!(qr::svg(text), c["svg"].as_str().unwrap(), "svg for {} bytes", text.len());
        sizes.insert(size);
    }
    assert_eq!(sizes.len(), 10, "fixtures cover versions 1-10");
}

#[test]
fn too_long_is_refused() {
    assert!(qr::encode(&[b'z'; 214]).is_none());
    assert!(qr::try_svg(&"z".repeat(214)).is_none());
    assert_eq!(qr::svg(&"z".repeat(214)), "");
    assert!(qr::try_svg(&"z".repeat(qr::MAX_BYTES)).is_some());
}
