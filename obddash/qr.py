"""Minimal QR code encoder: byte mode, error correction level M, versions 1-10 (up to 213 bytes), plus SVG output.

Same algorithm as the Android app's Qr.kt, so the laptop can show its pairing QR without a library.
"""
from __future__ import annotations

ECC_PER_BLOCK = [0, 10, 16, 26, 18, 24, 16, 18, 22, 22, 26]
NUM_BLOCKS = [0, 1, 1, 1, 2, 2, 4, 4, 4, 5, 5]
ALIGN = [[], [], [6, 18], [6, 22], [6, 26], [6, 30], [6, 34], [6, 22, 38], [6, 24, 42], [6, 26, 46], [6, 28, 50]]
MAX_VERSION = 10


def _raw_modules(ver: int) -> int:
    r = (16 * ver + 128) * ver + 64
    if ver >= 2:
        n = ver // 7 + 2
        r -= (25 * n - 10) * n - 55
        if ver >= 7:
            r -= 36
    return r


def _data_codewords(ver: int) -> int:
    return _raw_modules(ver) // 8 - ECC_PER_BLOCK[ver] * NUM_BLOCKS[ver]


def _count_bits(ver: int) -> int:
    return 8 if ver <= 9 else 16


def _gf_mul(x: int, y: int) -> int:
    z = 0
    for i in range(7, -1, -1):
        z = (z << 1) ^ ((z >> 7) * 0x11D)
        z ^= ((y >> i) & 1) * x
    return z


def _rs_divisor(degree: int) -> list[int]:
    r = [0] * degree
    r[-1] = 1
    root = 1
    for _ in range(degree):
        for j in range(degree):
            r[j] = _gf_mul(r[j], root)
            if j + 1 < degree:
                r[j] ^= r[j + 1]
        root = _gf_mul(root, 0x02)
    return r


def _rs_remainder(data: bytes, div: list[int]) -> list[int]:
    r = [0] * len(div)
    for b in data:
        f = b ^ r.pop(0)
        r.append(0)
        for i, d in enumerate(div):
            r[i] ^= _gf_mul(d, f)
    return r


def encode(text: str | bytes) -> list[list[bool]]:
    data = text.encode() if isinstance(text, str) else text
    ver = 1
    while ver <= MAX_VERSION and 4 + _count_bits(ver) + 8 * len(data) > _data_codewords(ver) * 8:
        ver += 1
    if ver > MAX_VERSION:
        raise ValueError(f"QR payload too long ({len(data)} bytes)")
    cap = _data_codewords(ver) * 8
    bits: list[int] = []

    def put(v, n):
        bits.extend((v >> i) & 1 for i in range(n - 1, -1, -1))

    put(0x4, 4)
    put(len(data), _count_bits(ver))
    for b in data:
        put(b, 8)
    put(0, min(4, cap - len(bits)))
    put(0, (8 - len(bits) % 8) % 8)
    pad = 0xEC
    while len(bits) < cap:
        put(pad, 8)
        pad ^= 0xEC ^ 0x11
    words = bytes(int("".join(map(str, bits[i:i + 8])), 2) for i in range(0, cap, 8))

    # error correction and interleaving
    nb, ecc = NUM_BLOCKS[ver], ECC_PER_BLOCK[ver]
    raw = _raw_modules(ver) // 8
    nshort = nb - raw % nb
    short_len = raw // nb
    div = _rs_divisor(ecc)
    blocks, k = [], 0
    for i in range(nb):
        ln = short_len - ecc + (0 if i < nshort else 1)
        dat = words[k:k + ln]
        k += ln
        e = _rs_remainder(dat, div)
        blocks.append(list(dat) + ([0] if i < nshort else []) + e)
    out = []
    for i in range(len(blocks[0])):
        for j, bl in enumerate(blocks):
            if i != short_len - ecc or j >= nshort:
                out.append(bl[i])

    size = ver * 4 + 17
    mod = [[False] * size for _ in range(size)]
    func = [[False] * size for _ in range(size)]

    def setf(x, y, dark):
        mod[y][x] = dark
        func[y][x] = True

    for i in range(size):
        setf(6, i, i % 2 == 0)
        setf(i, 6, i % 2 == 0)
    for cx, cy in ((3, 3), (size - 4, 3), (3, size - 4)):
        for dy in range(-4, 5):
            for dx in range(-4, 5):
                x, y = cx + dx, cy + dy
                if 0 <= x < size and 0 <= y < size:
                    d = max(abs(dx), abs(dy))
                    setf(x, y, d != 2 and d != 4)
    al = ALIGN[ver]
    last = len(al) - 1
    for i in range(len(al)):
        for j in range(len(al)):
            if (i == 0 and j == 0) or (i == 0 and j == last) or (i == last and j == 0):
                continue
            for dy in range(-2, 3):
                for dx in range(-2, 3):
                    setf(al[i] + dx, al[j] + dy, max(abs(dx), abs(dy)) != 1)

    def format_bits(mask):
        d = mask  # level M = 0b00
        rem = d
        for _ in range(10):
            rem = (rem << 1) ^ ((rem >> 9) * 0x537)
        b = ((d << 10) | rem) ^ 0x5412
        bit = lambda i: (b >> i) & 1 == 1  # noqa: E731
        for i in range(6):
            setf(8, i, bit(i))
        setf(8, 7, bit(6)); setf(8, 8, bit(7)); setf(7, 8, bit(8))  # noqa: E702
        for i in range(9, 15):
            setf(14 - i, 8, bit(i))
        for i in range(8):
            setf(size - 1 - i, 8, bit(i))
        for i in range(8, 15):
            setf(8, size - 15 + i, bit(i))
        setf(8, size - 8, True)

    format_bits(0)
    if ver >= 7:
        rem = ver
        for _ in range(12):
            rem = (rem << 1) ^ ((rem >> 11) * 0x1F25)
        b = (ver << 12) | rem
        for i in range(18):
            d = (b >> i) & 1 == 1
            a, c = size - 11 + i % 3, i // 3
            setf(a, c, d)
            setf(c, a, d)

    # data in the zigzag pattern
    i = 0
    right = size - 1
    while right >= 1:
        if right == 6:
            right = 5
        for vert in range(size):
            for j in range(2):
                x = right - j
                y = size - 1 - vert if ((right + 1) & 2) == 0 else vert
                if not func[y][x] and i < len(out) * 8:
                    mod[y][x] = (out[i >> 3] >> (7 - (i & 7))) & 1 == 1
                    i += 1
        right -= 2

    masks = [
        lambda x, y: (x + y) % 2 == 0, lambda x, y: y % 2 == 0, lambda x, y: x % 3 == 0,
        lambda x, y: (x + y) % 3 == 0, lambda x, y: (x // 3 + y // 2) % 2 == 0,
        lambda x, y: x * y % 2 + x * y % 3 == 0, lambda x, y: (x * y % 2 + x * y % 3) % 2 == 0,
        lambda x, y: ((x + y) % 2 + x * y % 3) % 2 == 0,
    ]

    def apply(m):
        f = masks[m]
        for y in range(size):
            for x in range(size):
                if not func[y][x] and f(x, y):
                    mod[y][x] = not mod[y][x]

    def penalty():
        p = 0
        pat = [True, False, True, True, True, False, True, False, False, False, False]
        rpat = pat[::-1]

        def line(vals):
            nonlocal p
            run = 1
            for k in range(1, size):
                if vals[k] == vals[k - 1]:
                    run += 1
                else:
                    if run >= 5:
                        p += run - 2
                    run = 1
            if run >= 5:
                p += run - 2
            for k in range(size - 10):
                seg = vals[k:k + 11]
                if seg == pat:
                    p += 40
                if seg == rpat:
                    p += 40

        for y in range(size):
            line(mod[y])
        for x in range(size):
            line([mod[y][x] for y in range(size)])
        dark = sum(sum(r) for r in mod)
        for y in range(size - 1):
            for x in range(size - 1):
                c = mod[y][x]
                if c == mod[y][x + 1] == mod[y + 1][x] == mod[y + 1][x + 1]:
                    p += 3
        total = size * size
        kk = (abs(dark * 20 - total * 10) + total - 1) // total - 1
        return p + max(0, kk) * 10

    best, best_score = 0, None
    for m in range(8):
        apply(m)
        format_bits(m)
        s = penalty()
        if best_score is None or s < best_score:
            best, best_score = m, s
        apply(m)
    apply(best)
    format_bits(best)
    return mod


def svg(text: str, module: int = 6) -> str:
    """The QR code as an SVG with a 4-module light quiet zone."""
    m = encode(text)
    n = len(m) + 8
    path = "".join(f"M{x + 4},{y + 4}h1v1h-1z" for y, row in enumerate(m) for x, d in enumerate(row) if d)
    return (f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 {n} {n}" width="{n * module}" height="{n * module}" '
            f'shape-rendering="crispEdges"><rect width="{n}" height="{n}" fill="#fff"/>'
            f'<path d="{path}" fill="#000"/></svg>')
