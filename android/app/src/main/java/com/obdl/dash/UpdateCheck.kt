package com.obdl.dash

import java.io.InputStream
import java.security.MessageDigest

/** Version comparison and checksum checks for in-app updates. Plain Kotlin, so unit tests run on the JVM. */
object UpdateCheck {
    /** `v0.5.1`, `0.5.1` or `0.5` as numbers; anything after `-` or `+` (a pre-release tag) is ignored. */
    fun parseVersion(s: String): List<Long>? {
        val t = s.trim().removePrefix("v").removePrefix("V")
        val core = t.split('-', '+').first()
        if (core.isEmpty()) return null
        val parts = core.split('.').map { p -> if (p.isNotEmpty() && p.all { it in '0'..'9' }) p.toLongOrNull() ?: return null else return null }
        return parts.takeIf { it.size in 1..4 }
    }

    /** Negative, zero or positive like compareTo, with missing parts as zero; null when either doesn't parse. */
    fun compare(a: String, b: String): Int? {
        val x = parseVersion(a) ?: return null
        val y = parseVersion(b) ?: return null
        for (i in 0 until maxOf(x.size, y.size)) {
            val c = x.getOrElse(i) { 0 }.compareTo(y.getOrElse(i) { 0 })
            if (c != 0) return c
        }
        return 0
    }

    /** True only when [latest] parses and is strictly newer than [current]. */
    fun isNewer(latest: String, current: String) = (compare(latest, current) ?: 0) > 0

    /** `sha256sum` output: `<64 hex>  <name>` per line (a `*` before the name marks binary mode). */
    fun parseSums(text: String): Map<String, String> {
        val out = HashMap<String, String>()
        for (raw in text.lines()) {
            val line = raw.trim()
            val sp = line.indexOfFirst { it.isWhitespace() }
            if (sp < 0) continue
            val hash = line.substring(0, sp)
            val name = line.substring(sp).trim().removePrefix("*")
            if (hash.length == 64 && hash.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' } && name.isNotEmpty()) out[name] = hash.lowercase()
        }
        return out
    }

    fun sha256Hex(input: InputStream): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(64 * 1024)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            md.update(buf, 0, n)
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    /** Null when [actual] is the checksum listed for [name]; otherwise why not. */
    fun verify(actual: String, name: String, sums: Map<String, String>): String? {
        val want = sums[name] ?: return "$name is not listed in SHA256SUMS.txt"
        return if (want == actual.lowercase()) null else "checksum mismatch for $name"
    }
}
