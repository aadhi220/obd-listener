//! Text formats the reports and logs share with earlier tools: Python's `repr()` of strings and containers,
//! `str()` of values, and `json.dumps` (ASCII-escaped, `indent=2`), so files written here diff cleanly against
//! files written before.

use serde_json::Value as Json;

use obdl_core::py;

/// Bytes decoded as ASCII, anything above 0x7F replaced by U+FFFD.
pub fn ascii_lossy(b: &[u8]) -> String {
    b.iter().map(|&c| if c < 0x80 { c as char } else { '\u{FFFD}' }).collect()
}

fn printable(c: char) -> bool {
    let u = c as u32;
    if u < 0x80 {
        return (0x20..0x7F).contains(&u);
    }
    // C1 controls, no-break space and soft hyphen are the non-printables that show up in practice
    !(0x80..=0xA0).contains(&u) && u != 0xAD && !(0x2028..=0x2029).contains(&u) && !(0xD800..=0xDFFF).contains(&u)
}

/// Python `repr(str)`.
pub fn repr_str(s: &str) -> String {
    let q = if s.contains('\'') && !s.contains('"') { '"' } else { '\'' };
    let mut out = String::with_capacity(s.len() + 2);
    out.push(q);
    for c in s.chars() {
        match c {
            '\\' => out.push_str("\\\\"),
            '\n' => out.push_str("\\n"),
            '\r' => out.push_str("\\r"),
            '\t' => out.push_str("\\t"),
            c if c == q => {
                out.push('\\');
                out.push(c);
            }
            c if printable(c) => out.push(c),
            c => {
                let u = c as u32;
                if u < 0x100 {
                    out.push_str(&format!("\\x{:02x}", u));
                } else if u < 0x10000 {
                    out.push_str(&format!("\\u{:04x}", u));
                } else {
                    out.push_str(&format!("\\U{:08x}", u));
                }
            }
        }
    }
    out.push(q);
    out
}

fn num_repr(n: &serde_json::Number) -> String {
    if n.is_f64() {
        py::repr(n.as_f64().unwrap_or(f64::NAN))
    } else {
        n.to_string()
    }
}

/// Python `repr()` of a JSON-like value (dict, list, str, int, float, bool, None).
pub fn repr(v: &Json) -> String {
    match v {
        Json::Null => "None".into(),
        Json::Bool(b) => (if *b { "True" } else { "False" }).into(),
        Json::Number(n) => num_repr(n),
        Json::String(s) => repr_str(s),
        Json::Array(a) => format!("[{}]", a.iter().map(repr).collect::<Vec<_>>().join(", ")),
        Json::Object(m) => format!(
            "{{{}}}",
            m.iter().map(|(k, v)| format!("{}: {}", repr_str(k), repr(v))).collect::<Vec<_>>().join(", ")
        ),
    }
}

/// Python `str()` of a JSON-like value: strings bare, everything else as `repr`.
pub fn str_of(v: &Json) -> String {
    match v {
        Json::String(s) => s.clone(),
        other => repr(other),
    }
}

fn json_str(s: &str, out: &mut String) {
    out.push('"');
    for c in s.chars() {
        match c {
            '"' => out.push_str("\\\""),
            '\\' => out.push_str("\\\\"),
            '\n' => out.push_str("\\n"),
            '\r' => out.push_str("\\r"),
            '\t' => out.push_str("\\t"),
            '\u{08}' => out.push_str("\\b"),
            '\u{0C}' => out.push_str("\\f"),
            ' '..='~' => out.push(c),
            c => {
                let mut buf = [0u16; 2];
                for u in c.encode_utf16(&mut buf) {
                    out.push_str(&format!("\\u{:04x}", u));
                }
            }
        }
    }
    out.push('"');
}

fn json_num(n: &serde_json::Number) -> String {
    if n.is_f64() {
        let f = n.as_f64().unwrap_or(f64::NAN);
        if f.is_nan() {
            "NaN".into()
        } else if f.is_infinite() {
            (if f > 0.0 { "Infinity" } else { "-Infinity" }).into()
        } else {
            py::repr(f)
        }
    } else {
        n.to_string()
    }
}

fn dump(v: &Json, indent: Option<usize>, level: usize, out: &mut String) {
    let nl = |out: &mut String, lvl: usize| {
        if let Some(n) = indent {
            out.push('\n');
            out.push_str(&" ".repeat(n * lvl));
        }
    };
    let item_sep = if indent.is_some() { "," } else { ", " };
    match v {
        Json::Null => out.push_str("null"),
        Json::Bool(b) => out.push_str(if *b { "true" } else { "false" }),
        Json::Number(n) => out.push_str(&json_num(n)),
        Json::String(s) => json_str(s, out),
        Json::Array(a) => {
            if a.is_empty() {
                out.push_str("[]");
                return;
            }
            out.push('[');
            for (i, x) in a.iter().enumerate() {
                if i > 0 {
                    out.push_str(item_sep);
                }
                nl(out, level + 1);
                dump(x, indent, level + 1, out);
            }
            nl(out, level);
            out.push(']');
        }
        Json::Object(m) => {
            if m.is_empty() {
                out.push_str("{}");
                return;
            }
            out.push('{');
            for (i, (k, x)) in m.iter().enumerate() {
                if i > 0 {
                    out.push_str(item_sep);
                }
                nl(out, level + 1);
                json_str(k, out);
                out.push_str(": ");
                dump(x, indent, level + 1, out);
            }
            nl(out, level);
            out.push('}');
        }
    }
}

/// Python `json.dumps(v, indent=indent)` (default `ensure_ascii=True`).
pub fn dumps(v: &Json, indent: Option<usize>) -> String {
    let mut out = String::new();
    dump(v, indent, 0, &mut out);
    out
}

/// Python `s[:n]` on characters.
pub fn head(s: &str, n: usize) -> String {
    s.chars().take(n).collect()
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn repr_strings() {
        assert_eq!(repr_str("ATZ\r\n\r\nELM327 v1.5\r\n\r\n>"), "'ATZ\\r\\n\\r\\nELM327 v1.5\\r\\n\\r\\n>'");
        assert_eq!(repr_str("it's"), "\"it's\"");
        assert_eq!(repr_str("a'b\"c"), "'a\\'b\"c'");
        assert_eq!(repr_str("x\u{FFFD}\u{7f}\0"), "'x\u{FFFD}\\x7f\\x00'");
    }

    #[test]
    fn repr_containers() {
        let v = json!({"7E8": ["P0133"], "n": 1.0, "ok": true, "none": null, "i": 3});
        assert_eq!(repr(&v), "{'7E8': ['P0133'], 'n': 1.0, 'ok': True, 'none': None, 'i': 3}");
    }

    #[test]
    fn dumps_like_python() {
        let v = json!({"a": [], "b": {}, "c": [1, 2.5], "u": "0.1 \u{b0}C", "e": 1e-5});
        assert_eq!(
            dumps(&v, Some(2)),
            "{\n  \"a\": [],\n  \"b\": {},\n  \"c\": [\n    1,\n    2.5\n  ],\n  \"u\": \"0.1 \\u00b0C\",\n  \"e\": 1e-05\n}"
        );
        assert_eq!(dumps(&json!({"a": [1, 2]}), None), "{\"a\": [1, 2]}");
    }
}
