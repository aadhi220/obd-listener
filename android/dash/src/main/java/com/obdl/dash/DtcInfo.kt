package com.obdl.dash

import android.content.Context

/**
 * Trouble code descriptions in plain words, from assets/dtc/en.txt (see the file's header for its format).
 * Every code gets an answer: its own line, else its family (P03xx), else "Unknown code".
 */
class DtcInfo(private val entries: List<Entry>) {
    /** One line of the file. [pattern] is a code, or a family with 'x' for any character. */
    class Entry(val pattern: String, val severity: Int, val title: String, val meaning: String, val advice: String) {
        val wild = pattern.count { it == 'x' }
        fun matches(code: String) = pattern.length == code.length && pattern.indices.all { pattern[it] == 'x' || pattern[it] == code[it] }
    }

    /** What the app says about one code. [exact] is false when only its family matched. */
    class Info(val code: String, val severity: Int, val title: String, val meaning: String, val advice: String, val exact: Boolean)

    fun describe(code: String): Info {
        val c = code.trim().uppercase()
        val e = entries.filter { it.matches(c) }.minByOrNull { it.wild }
            ?: return Info(c, 2, "Unknown code", "", "", false)
        fun fill(s: String) = s.replace("{n}", c.takeLast(2).toIntOrNull()?.toString() ?: c.takeLast(2))
            .replace("{d}", c.takeLast(1))
        return Info(c, e.severity, fill(e.title), fill(e.meaning), fill(e.advice), e.wild == 0)
    }

    companion object {
        @Volatile private var loaded: DtcInfo? = null

        fun get(ctx: Context): DtcInfo = loaded ?: synchronized(this) {
            loaded ?: parse(ctx.assets.open("dtc/en.txt").bufferedReader().readText()).also { loaded = it }
        }

        /** Parses the file; lines that don't fit the format are skipped. */
        fun parse(text: String): DtcInfo = DtcInfo(text.lineSequence().map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .mapNotNull { line ->
                val f = line.split('|')
                val sev = f.getOrNull(1)?.toIntOrNull()
                if (f.size != 5 || sev == null || sev !in 1..3) null
                else f[0].split(',').map { it.trim() }.filter { it.length == 5 }.map { Entry(it, sev, f[2], f[3], f[4]) }
            }.flatten().toList())

        /** Severity in words: what the driver should do. */
        fun severityText(s: Int) = when (s) { 3 -> "Act now"; 2 -> "Check soon"; else -> "Can wait" }
        fun tone(s: Int) = when (s) { 3 -> Ui.Tone.BAD; 2 -> Ui.Tone.WARN; else -> Ui.Tone.NEUTRAL }
    }
}
