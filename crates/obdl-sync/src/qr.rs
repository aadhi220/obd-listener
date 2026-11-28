//! Minimal QR code encoder: byte mode, error correction level M, versions 1-10 (up to 213 bytes), plus SVG
//! output.
//!
//! The algorithm matches the Android app's `Qr.kt` and the dashboard's SVG renderer step for step (same mask
//! choice, same module order in the SVG path), so the same text always gives the same picture on every device.

const ECC_PER_BLOCK: [usize; 11] = [0, 10, 16, 26, 18, 24, 16, 18, 22, 22, 26];
const NUM_BLOCKS: [usize; 11] = [0, 1, 1, 1, 2, 2, 4, 4, 4, 5, 5];
const ALIGN: [&[usize]; 11] = [
    &[],
    &[],
    &[6, 18],
    &[6, 22],
    &[6, 26],
    &[6, 30],
    &[6, 34],
    &[6, 22, 38],
    &[6, 24, 42],
    &[6, 26, 46],
    &[6, 28, 50],
];
/// Largest version this encoder produces.
pub const MAX_VERSION: usize = 10;
/// Most bytes that fit (version 10, level M).
pub const MAX_BYTES: usize = 213;

fn raw_modules(ver: usize) -> usize {
    let mut r = (16 * ver + 128) * ver + 64;
    if ver >= 2 {
        let n = ver / 7 + 2;
        r -= (25 * n - 10) * n - 55;
        if ver >= 7 {
            r -= 36;
        }
    }
    r
}

fn data_codewords(ver: usize) -> usize {
    raw_modules(ver) / 8 - ECC_PER_BLOCK[ver] * NUM_BLOCKS[ver]
}

fn count_bits(ver: usize) -> usize {
    if ver <= 9 {
        8
    } else {
        16
    }
}

fn gf_mul(x: u8, y: u8) -> u8 {
    let mut z: u32 = 0;
    for i in (0..8).rev() {
        z = (z << 1) ^ ((z >> 7) * 0x11D);
        z ^= ((y as u32 >> i) & 1) * x as u32;
    }
    z as u8
}

fn rs_divisor(degree: usize) -> Vec<u8> {
    let mut r = vec![0u8; degree];
    r[degree - 1] = 1;
    let mut root = 1u8;
    for _ in 0..degree {
        for j in 0..degree {
            r[j] = gf_mul(r[j], root);
            if j + 1 < degree {
                r[j] ^= r[j + 1];
            }
        }
        root = gf_mul(root, 0x02);
    }
    r
}

fn rs_remainder(data: &[u8], div: &[u8]) -> Vec<u8> {
    let mut r = vec![0u8; div.len()];
    for &b in data {
        let f = b ^ r.remove(0);
        r.push(0);
        for (i, &d) in div.iter().enumerate() {
            r[i] ^= gf_mul(d, f);
        }
    }
    r
}

struct Grid {
    size: usize,
    module: Vec<bool>,
    func: Vec<bool>,
}

impl Grid {
    fn get(&self, x: usize, y: usize) -> bool {
        self.module[y * self.size + x]
    }

    fn setf(&mut self, x: usize, y: usize, dark: bool) {
        self.module[y * self.size + x] = dark;
        self.func[y * self.size + x] = true;
    }

    fn format_bits(&mut self, mask: u32) {
        let size = self.size;
        let d = mask; // level M = 0b00
        let mut rem = d;
        for _ in 0..10 {
            rem = (rem << 1) ^ ((rem >> 9) * 0x537);
        }
        let b = ((d << 10) | rem) ^ 0x5412;
        let bit = |i: usize| (b >> i) & 1 == 1;
        for i in 0..6 {
            self.setf(8, i, bit(i));
        }
        self.setf(8, 7, bit(6));
        self.setf(8, 8, bit(7));
        self.setf(7, 8, bit(8));
        for i in 9..15 {
            self.setf(14 - i, 8, bit(i));
        }
        for i in 0..8 {
            self.setf(size - 1 - i, 8, bit(i));
        }
        for i in 8..15 {
            self.setf(8, size - 15 + i, bit(i));
        }
        self.setf(8, size - 8, true);
    }

    fn apply_mask(&mut self, m: usize) {
        for y in 0..self.size {
            for x in 0..self.size {
                let i = y * self.size + x;
                if !self.func[i] && mask_hit(m, x, y) {
                    self.module[i] = !self.module[i];
                }
            }
        }
    }

    fn penalty(&self) -> i64 {
        let size = self.size;
        let mut p: i64 = 0;
        const PAT: [bool; 11] = [true, false, true, true, true, false, true, false, false, false, false];
        let mut rpat = PAT;
        rpat.reverse();
        let mut line = |vals: &[bool]| {
            let mut run = 1i64;
            for k in 1..size {
                if vals[k] == vals[k - 1] {
                    run += 1;
                } else {
                    if run >= 5 {
                        p += run - 2;
                    }
                    run = 1;
                }
            }
            if run >= 5 {
                p += run - 2;
            }
            for k in 0..size.saturating_sub(10) {
                let seg = &vals[k..k + 11];
                if seg == PAT {
                    p += 40;
                }
                if seg == rpat {
                    p += 40;
                }
            }
        };
        let mut col = vec![false; size];
        for y in 0..size {
            line(&self.module[y * size..(y + 1) * size]);
        }
        for x in 0..size {
            for (y, c) in col.iter_mut().enumerate() {
                *c = self.get(x, y);
            }
            line(&col);
        }
        let dark = self.module.iter().filter(|&&d| d).count() as i64;
        for y in 0..size - 1 {
            for x in 0..size - 1 {
                let c = self.get(x, y);
                if c == self.get(x + 1, y) && c == self.get(x, y + 1) && c == self.get(x + 1, y + 1) {
                    p += 3;
                }
            }
        }
        let total = (size * size) as i64;
        let kk = ((dark * 20 - total * 10).abs() + total - 1) / total - 1;
        p + kk.max(0) * 10
    }
}

fn mask_hit(m: usize, x: usize, y: usize) -> bool {
    match m {
        0 => (x + y) % 2 == 0,
        1 => y % 2 == 0,
        2 => x % 3 == 0,
        3 => (x + y) % 3 == 0,
        4 => (x / 3 + y / 2) % 2 == 0,
        5 => x * y % 2 + x * y % 3 == 0,
        6 => (x * y % 2 + x * y % 3) % 2 == 0,
        _ => ((x + y) % 2 + x * y % 3) % 2 == 0,
    }
}

/// Encodes `data` as a QR symbol: `rows[y][x]`, true = dark. `None` when it doesn't fit in version 10.
pub fn encode(data: &[u8]) -> Option<Vec<Vec<bool>>> {
    let mut ver = 1;
    while ver <= MAX_VERSION && 4 + count_bits(ver) + 8 * data.len() > data_codewords(ver) * 8 {
        ver += 1;
    }
    if ver > MAX_VERSION {
        return None;
    }
    let cap = data_codewords(ver) * 8;
    let mut bits: Vec<u8> = Vec::with_capacity(cap);
    fn put(bits: &mut Vec<u8>, v: usize, n: usize) {
        for i in (0..n).rev() {
            bits.push(((v >> i) & 1) as u8);
        }
    }
    put(&mut bits, 0x4, 4);
    put(&mut bits, data.len(), count_bits(ver));
    for &b in data {
        put(&mut bits, b as usize, 8);
    }
    let term = 4.min(cap - bits.len());
    put(&mut bits, 0, term);
    let fill = (8 - bits.len() % 8) % 8;
    put(&mut bits, 0, fill);
    let mut pad = 0xECusize;
    while bits.len() < cap {
        put(&mut bits, pad, 8);
        pad ^= 0xEC ^ 0x11;
    }
    let words: Vec<u8> = bits.chunks(8).map(|c| c.iter().fold(0u8, |a, &b| (a << 1) | b)).collect();

    // error correction and interleaving
    let (nb, ecc) = (NUM_BLOCKS[ver], ECC_PER_BLOCK[ver]);
    let raw = raw_modules(ver) / 8;
    let nshort = nb - raw % nb;
    let short_len = raw / nb;
    let div = rs_divisor(ecc);
    let mut blocks: Vec<Vec<u8>> = Vec::with_capacity(nb);
    let mut k = 0;
    for i in 0..nb {
        let ln = short_len - ecc + usize::from(i >= nshort);
        let dat = &words[k..k + ln];
        k += ln;
        let e = rs_remainder(dat, &div);
        let mut bl = dat.to_vec();
        if i < nshort {
            bl.push(0);
        }
        bl.extend(e);
        blocks.push(bl);
    }
    let mut out = Vec::with_capacity(raw);
    for i in 0..blocks[0].len() {
        for (j, bl) in blocks.iter().enumerate() {
            if i != short_len - ecc || j >= nshort {
                out.push(bl[i]);
            }
        }
    }

    let size = ver * 4 + 17;
    let mut g = Grid { size, module: vec![false; size * size], func: vec![false; size * size] };
    for i in 0..size {
        g.setf(6, i, i % 2 == 0);
        g.setf(i, 6, i % 2 == 0);
    }
    for (cx, cy) in [(3i64, 3i64), (size as i64 - 4, 3), (3, size as i64 - 4)] {
        for dy in -4i64..=4 {
            for dx in -4i64..=4 {
                let (x, y) = (cx + dx, cy + dy);
                if 0 <= x && x < size as i64 && 0 <= y && y < size as i64 {
                    let d = dx.abs().max(dy.abs());
                    g.setf(x as usize, y as usize, d != 2 && d != 4);
                }
            }
        }
    }
    let al = ALIGN[ver];
    if !al.is_empty() {
        let last = al.len() - 1;
        for i in 0..al.len() {
            for j in 0..al.len() {
                if (i == 0 && j == 0) || (i == 0 && j == last) || (i == last && j == 0) {
                    continue;
                }
                for dy in -2i64..=2 {
                    for dx in -2i64..=2 {
                        let x = (al[i] as i64 + dx) as usize;
                        let y = (al[j] as i64 + dy) as usize;
                        g.setf(x, y, dx.abs().max(dy.abs()) != 1);
                    }
                }
            }
        }
    }

    g.format_bits(0);
    if ver >= 7 {
        let mut rem = ver as u32;
        for _ in 0..12 {
            rem = (rem << 1) ^ ((rem >> 11) * 0x1F25);
        }
        let b = ((ver as u32) << 12) | rem;
        for i in 0..18 {
            let d = (b >> i) & 1 == 1;
            let (a, c) = (size - 11 + i % 3, i / 3);
            g.setf(a, c, d);
            g.setf(c, a, d);
        }
    }

    // data in the zigzag pattern
    let mut i = 0usize;
    let mut right = size as i64 - 1;
    while right >= 1 {
        if right == 6 {
            right = 5;
        }
        for vert in 0..size {
            for j in 0..2 {
                let x = (right - j) as usize;
                let y = if ((right + 1) & 2) == 0 { size - 1 - vert } else { vert };
                if !g.func[y * size + x] && i < out.len() * 8 {
                    g.module[y * size + x] = (out[i >> 3] >> (7 - (i & 7))) & 1 == 1;
                    i += 1;
                }
            }
        }
        right -= 2;
    }

    let mut best = 0;
    let mut best_score: Option<i64> = None;
    for m in 0..8 {
        g.apply_mask(m);
        g.format_bits(m as u32);
        let s = g.penalty();
        if best_score.is_none_or(|b| s < b) {
            best = m;
            best_score = Some(s);
        }
        g.apply_mask(m);
    }
    g.apply_mask(best);
    g.format_bits(best as u32);
    Some((0..size).map(|y| g.module[y * size..(y + 1) * size].to_vec()).collect())
}

/// The QR code for `text` as an SVG with a 4-module light quiet zone, 6 px per module. `None` when the text is
/// longer than [`MAX_BYTES`] bytes of UTF-8.
pub fn try_svg(text: &str) -> Option<String> {
    let m = encode(text.as_bytes())?;
    let n = m.len() + 8;
    let module = 6;
    let mut path = String::new();
    for (y, row) in m.iter().enumerate() {
        for (x, &d) in row.iter().enumerate() {
            if d {
                path.push_str(&format!("M{},{}h1v1h-1z", x + 4, y + 4));
            }
        }
    }
    Some(format!(
        "<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 {n} {n}\" width=\"{w}\" height=\"{w}\" \
         shape-rendering=\"crispEdges\"><rect width=\"{n}\" height=\"{n}\" fill=\"#fff\"/>\
         <path d=\"{path}\" fill=\"#000\"/></svg>",
        w = n * module
    ))
}

/// The QR code for `text` as an SVG (see [`try_svg`]); an empty string when the text doesn't fit in a QR code.
pub fn svg(text: &str) -> String {
    try_svg(text).unwrap_or_default()
}
