package com.obdl.dash

/**
 * Minimal QR code encoder: byte mode, error correction level M, versions 1-10 (up to 213 bytes).
 * Enough for the obdsync:// pairing link; no library needed.
 *
 * Returns the module matrix as [y][x], true = dark. Draw it with a 4-module light quiet zone.
 */
object Qr {
    private const val MAX_VERSION = 10
    // level M, index = version
    private val ECC_PER_BLOCK = intArrayOf(0, 10, 16, 26, 18, 24, 16, 18, 22, 22, 26)
    private val NUM_BLOCKS = intArrayOf(0, 1, 1, 1, 2, 2, 4, 4, 4, 5, 5)
    private val ALIGN = arrayOf(
        intArrayOf(), intArrayOf(), intArrayOf(6, 18), intArrayOf(6, 22), intArrayOf(6, 26), intArrayOf(6, 30),
        intArrayOf(6, 34), intArrayOf(6, 22, 38), intArrayOf(6, 24, 42), intArrayOf(6, 26, 46), intArrayOf(6, 28, 50),
    )

    fun encode(text: String): Array<BooleanArray> = encode(text.toByteArray(Charsets.UTF_8))

    fun encode(data: ByteArray): Array<BooleanArray> {
        var ver = 1
        while (ver <= MAX_VERSION && 4 + countBits(ver) + 8 * data.size > dataCodewords(ver) * 8) ver++
        require(ver <= MAX_VERSION) { "QR payload too long (${data.size} bytes)" }
        val q = Matrix(ver)
        q.drawFunctionPatterns()
        q.drawCodewords(addEccAndInterleave(ver, dataBits(ver, data)))
        var best = 0; var bestScore = Int.MAX_VALUE
        for (m in 0 until 8) {
            q.applyMask(m); q.drawFormatBits(m)
            val s = q.penalty()
            if (s < bestScore) { best = m; bestScore = s }
            q.applyMask(m)  // XOR again to undo
        }
        q.applyMask(best); q.drawFormatBits(best)
        return q.modules
    }

    private fun countBits(ver: Int) = if (ver <= 9) 8 else 16

    private fun rawModules(ver: Int): Int {
        var r = (16 * ver + 128) * ver + 64
        if (ver >= 2) {
            val n = ver / 7 + 2
            r -= (25 * n - 10) * n - 55
            if (ver >= 7) r -= 36
        }
        return r
    }

    private fun dataCodewords(ver: Int) = rawModules(ver) / 8 - ECC_PER_BLOCK[ver] * NUM_BLOCKS[ver]

    /** Mode indicator, length, payload, terminator and pad bytes, as codewords. */
    private fun dataBits(ver: Int, data: ByteArray): ByteArray {
        val cap = dataCodewords(ver) * 8
        val bits = ArrayList<Boolean>(cap)
        fun put(v: Int, n: Int) { for (i in n - 1 downTo 0) bits.add((v ushr i) and 1 == 1) }
        put(0x4, 4); put(data.size, countBits(ver))
        for (b in data) put(b.toInt() and 0xFF, 8)
        put(0, minOf(4, cap - bits.size))
        put(0, (8 - bits.size % 8) % 8)
        var pad = 0xEC
        while (bits.size < cap) { put(pad, 8); pad = pad xor 0xEC xor 0x11 }
        return ByteArray(cap / 8) { i -> var v = 0; for (j in 0 until 8) v = (v shl 1) or (if (bits[i * 8 + j]) 1 else 0); v.toByte() }
    }

    private fun addEccAndInterleave(ver: Int, data: ByteArray): ByteArray {
        val numBlocks = NUM_BLOCKS[ver]; val eccLen = ECC_PER_BLOCK[ver]
        val raw = rawModules(ver) / 8
        val numShort = numBlocks - raw % numBlocks
        val shortLen = raw / numBlocks
        val div = rsDivisor(eccLen)
        val blocks = ArrayList<ByteArray>()
        var k = 0
        for (i in 0 until numBlocks) {
            val len = shortLen - eccLen + if (i < numShort) 0 else 1
            val dat = data.copyOfRange(k, k + len); k += len
            val ecc = rsRemainder(dat, div)
            // short blocks get a placeholder byte so every block has the same length while interleaving
            blocks.add(if (i < numShort) dat + byteArrayOf(0) + ecc else dat + ecc)
        }
        val out = ByteArray(raw); var n = 0
        for (i in blocks[0].indices) for (j in blocks.indices) {
            if (i != shortLen - eccLen || j >= numShort) out[n++] = blocks[j][i]
        }
        return out
    }

    // Reed-Solomon over GF(256), polynomial 0x11D
    private fun gfMul(x: Int, y: Int): Int {
        var z = 0
        for (i in 7 downTo 0) { z = (z shl 1) xor ((z ushr 7) * 0x11D); z = z xor (((y ushr i) and 1) * x) }
        return z
    }

    private fun rsDivisor(degree: Int): IntArray {
        val r = IntArray(degree); r[degree - 1] = 1
        var root = 1
        for (i in 0 until degree) {
            for (j in r.indices) { r[j] = gfMul(r[j], root); if (j + 1 < r.size) r[j] = r[j] xor r[j + 1] }
            root = gfMul(root, 0x02)
        }
        return r
    }

    private fun rsRemainder(data: ByteArray, div: IntArray): ByteArray {
        val r = IntArray(div.size)
        for (b in data) {
            val f = (b.toInt() and 0xFF) xor r[0]
            System.arraycopy(r, 1, r, 0, r.size - 1); r[r.size - 1] = 0
            for (i in r.indices) r[i] = r[i] xor gfMul(div[i], f)
        }
        return ByteArray(r.size) { r[it].toByte() }
    }

    private class Matrix(val ver: Int) {
        val size = ver * 4 + 17
        val modules = Array(size) { BooleanArray(size) }
        val isFunc = Array(size) { BooleanArray(size) }

        fun set(x: Int, y: Int, dark: Boolean) { modules[y][x] = dark; isFunc[y][x] = true }

        fun drawFunctionPatterns() {
            for (i in 0 until size) { set(6, i, i % 2 == 0); set(i, 6, i % 2 == 0) }
            finder(3, 3); finder(size - 4, 3); finder(3, size - 4)
            val a = ALIGN[ver]; val last = a.size - 1
            for (i in a.indices) for (j in a.indices) {
                if ((i == 0 && j == 0) || (i == 0 && j == last) || (i == last && j == 0)) continue
                for (dy in -2..2) for (dx in -2..2) set(a[i] + dx, a[j] + dy, maxOf(Math.abs(dx), Math.abs(dy)) != 1)
            }
            drawFormatBits(0)  // reserves the area; redrawn after masking
            if (ver >= 7) {
                var rem = ver
                repeat(12) { rem = (rem shl 1) xor ((rem ushr 11) * 0x1F25) }
                val bits = (ver shl 12) or rem
                for (i in 0 until 18) {
                    val d = (bits ushr i) and 1 == 1
                    val p = size - 11 + i % 3; val q = i / 3
                    set(p, q, d); set(q, p, d)
                }
            }
        }

        private fun finder(cx: Int, cy: Int) {
            for (dy in -4..4) for (dx in -4..4) {
                val x = cx + dx; val y = cy + dy
                if (x in 0 until size && y in 0 until size) {
                    val dist = maxOf(Math.abs(dx), Math.abs(dy))
                    set(x, y, dist != 2 && dist != 4)
                }
            }
        }

        fun drawFormatBits(mask: Int) {
            val data = (0 shl 3) or mask  // level M = 0b00
            var rem = data
            repeat(10) { rem = (rem shl 1) xor ((rem ushr 9) * 0x537) }
            val bits = ((data shl 10) or rem) xor 0x5412
            fun b(i: Int) = (bits ushr i) and 1 == 1
            for (i in 0..5) set(8, i, b(i))
            set(8, 7, b(6)); set(8, 8, b(7)); set(7, 8, b(8))
            for (i in 9..14) set(14 - i, 8, b(i))
            for (i in 0..7) set(size - 1 - i, 8, b(i))
            for (i in 8..14) set(8, size - 15 + i, b(i))
            set(8, size - 8, true)  // always-dark module
        }

        fun drawCodewords(data: ByteArray) {
            var i = 0
            var right = size - 1
            while (right >= 1) {
                if (right == 6) right = 5  // skip the vertical timing column
                for (vert in 0 until size) for (j in 0..1) {
                    val x = right - j
                    val upward = ((right + 1) and 2) == 0
                    val y = if (upward) size - 1 - vert else vert
                    if (!isFunc[y][x] && i < data.size * 8) {
                        modules[y][x] = ((data[i ushr 3].toInt() ushr (7 - (i and 7))) and 1) == 1
                        i++
                    }
                }
                right -= 2
            }
        }

        fun applyMask(m: Int) {
            for (y in 0 until size) for (x in 0 until size) {
                if (isFunc[y][x]) continue
                val inv = when (m) {
                    0 -> (x + y) % 2 == 0
                    1 -> y % 2 == 0
                    2 -> x % 3 == 0
                    3 -> (x + y) % 3 == 0
                    4 -> (x / 3 + y / 2) % 2 == 0
                    5 -> x * y % 2 + x * y % 3 == 0
                    6 -> (x * y % 2 + x * y % 3) % 2 == 0
                    else -> ((x + y) % 2 + x * y % 3) % 2 == 0
                }
                if (inv) modules[y][x] = !modules[y][x]
            }
        }

        /** Standard penalty rules N1-N4; any mask decodes, this only picks the easiest one to scan. */
        fun penalty(): Int {
            var p = 0
            fun line(get: (Int) -> Boolean) {
                var run = 1
                for (i in 1 until size) {
                    if (get(i) == get(i - 1)) run++ else { if (run >= 5) p += run - 2; run = 1 }
                }
                if (run >= 5) p += run - 2
                // finder-like 1:1:3:1:1 with 4 light modules on one side
                for (i in 0..size - 11) {
                    val a = booleanArrayOf(true, false, true, true, true, false, true, false, false, false, false)
                    var f = true; var r = true
                    for (k in 0 until 11) { val v = get(i + k); if (v != a[k]) f = false; if (v != a[10 - k]) r = false }
                    if (f) p += 40
                    if (r) p += 40
                }
            }
            for (y in 0 until size) line { modules[y][it] }
            for (x in 0 until size) line { modules[it][x] }
            var dark = 0
            for (y in 0 until size) for (x in 0 until size) {
                if (modules[y][x]) dark++
                if (x < size - 1 && y < size - 1) {
                    val c = modules[y][x]
                    if (c == modules[y][x + 1] && c == modules[y + 1][x] && c == modules[y + 1][x + 1]) p += 3
                }
            }
            val total = size * size
            val k = (Math.abs(dark * 20 - total * 10) + total - 1) / total - 1
            p += maxOf(0, k) * 10
            return p
        }
    }
}
