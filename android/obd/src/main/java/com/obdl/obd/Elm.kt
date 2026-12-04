package com.obdl.obd

/** ELM327 command layer: init, protocol search, Service 01 reads (multi-PID on CAN), DTCs. Same logic as obdlisten/elm.py. */
class Elm(private val t: Transport) {
    var protocol = 0
    var protocolName = ""
    var version = ""
    val isCan get() = protocol in 6..12
    private val is29 get() = protocol in intArrayOf(7, 9, 10)

    fun cmd(c: String, timeoutMs: Long = 2000): List<String> {
        t.resetInput()
        t.write("$c\r".toByteArray(Charsets.US_ASCII))
        val (raw, done) = t.readUntilPrompt(timeoutMs)
        val norm = c.replace(" ", "").uppercase()
        val lines = raw.replace(">", "").split('\r', '\n').map { it.trim() }
            .filter { it.isNotEmpty() && it.replace(" ", "").uppercase() != norm }.toMutableList()
        if (!done) lines.add("<TIMEOUT>")
        return lines
    }

    fun init(): String {
        t.write("\r".toByteArray()); t.readUntilPrompt(1000)
        val l = cmd("ATZ", 5000)
        version = l.firstOrNull { it.uppercase().contains("ELM") || it.uppercase().contains("STN") } ?: l.joinToString(" ")
        for (c in listOf("ATE0", "ATL0", "ATS0", "ATH1", "ATAT1", "ATSP0")) cmd(c)
        return version
    }

    /** Returns (connected, reply lines). Takes a few seconds while the adapter searches protocols. */
    fun connectVehicle(timeoutMs: Long = 15000): Pair<Boolean, List<String>> {
        val lines = cmd("0100", timeoutMs)
        val ok = lines.any { isHex(it.replace(" ", "")) }
        protocol = 0
        if (ok) {
            var n = cmd("ATDPN").firstOrNull()?.uppercase() ?: ""
            if (n.length == 2 && n[0] == 'A') n = n.substring(1)
            if (n.length == 1) protocol = n.toIntOrNull(16) ?: 0
            protocolName = cmd("ATDP").joinToString(" | ")
        }
        return ok to lines
    }

    /** Group reply lines per ECU and reassemble ISO-TP multi-frame messages. */
    fun parse(lines: List<String>): Map<String, List<ByteArray>> {
        if (isCan) return ElmParse.can(lines, is29)  // strict: drops replies that lost characters or frames
        val frames = LinkedHashMap<String, MutableList<ByteArray>>()
        for (l in lines) {
            val h = l.replace(" ", "")
            if (h.isEmpty() || !isHex(h) || h.length % 2 == 1) continue
            val b = hexBytes(h)
            if (b.size < 5) continue
            frames.getOrPut("%02X".format(b[2].toInt() and 0xFF)) { mutableListOf() }.add(b.copyOfRange(3, b.size - 1))
        }
        return frames
    }

    /** Positive responses per ECU for a request. */
    fun query(service: Int, data: ByteArray = ByteArray(0), timeoutMs: Long = 3000): Map<String, List<ByteArray>> {
        val sb = StringBuilder("%02X".format(service))
        for (b in data) sb.append("%02X".format(b.toInt() and 0xFF))
        val res = LinkedHashMap<String, MutableList<ByteArray>>()
        for ((ecu, msgs) in parse(cmd(sb.toString(), timeoutMs)))
            for (m in msgs) if (m.isNotEmpty() && (m[0].toInt() and 0xFF) == service + 0x40) res.getOrPut(ecu) { mutableListOf() }.add(m)
        return res
    }

    fun supported01(): Set<Int> {
        val out = HashSet<Int>()
        var base = 0
        while (base <= 0xE0) {
            var got = false
            for (msgs in query(0x01, byteArrayOf(base.toByte())).values) for (m in msgs) {
                if (m.size >= 6 && (m[1].toInt() and 0xFF) == base) {
                    val mask = ((m[2].toLong() and 0xFF) shl 24) or ((m[3].toLong() and 0xFF) shl 16) or ((m[4].toLong() and 0xFF) shl 8) or (m[5].toLong() and 0xFF)
                    for (i in 0 until 32) if (mask and (1L shl (31 - i)) != 0L) out.add(base + i + 1)
                    got = true
                }
            }
            if (!got || (base + 0x20) !in out) break
            base += 0x20
        }
        return out.filter { it % 0x20 != 0 }.toSet()
    }

    /** Service 01 read of up to 6 PIDs. Returns pid -> data bytes from the first ECU that answered. */
    fun readPids(pids: List<Int>, timeoutMs: Long = 1500): Map<Int, ByteArray> {
        val out = HashMap<Int, ByteArray>()
        val r = query(0x01, ByteArray(pids.size) { pids[it].toByte() }, timeoutMs)
        val msgs = r["7E8"] ?: r.values.firstOrNull() ?: return out
        // all or nothing per message: a reply that doesn't add up byte for byte is a transmission error
        for (m in msgs) ElmParse.pids(m, pids, Channels.LEN)?.let { out.putAll(it) }
        return out
    }

    /** Stored (03), pending (07) and permanent (0A) codes, and the freeze frame. Cars from before 2010 often
     *  don't support permanent codes: they come back empty. */
    fun report(): DtcReport {
        val stored = dtcs(0x03); val pending = dtcs(0x07)
        val permanent = try { dtcs(0x0A) } catch (_: Exception) { emptyList() }
        val freeze = try { freezeFrame() } catch (_: Exception) { null }
        return DtcReport(stored, pending, permanent, freeze)
    }

    /**
     * Freeze frame 0: the code that stored it (service 02, PID 02) and a set of values the car saved at that
     * moment. Null when the car has none. Replies are 42, PID, frame number, data.
     */
    fun freezeFrame(): FreezeFrame? {
        fun ask(pid: Int): ByteArray? = query(0x02, byteArrayOf(pid.toByte(), 0), 2000).values.firstOrNull()
            ?.firstOrNull { it.size >= 3 && (it[1].toInt() and 0xFF) == pid }?.let { it.copyOfRange(3, it.size) }
        val trigger = ask(0x02) ?: return null
        if (trigger.size < 2 || (trigger[0].toInt() == 0 && trigger[1].toInt() == 0)) return null
        val code = codeOf(trigger[0].toInt() and 0xFF, trigger[1].toInt() and 0xFF)
        // PIDs the car keeps in the frame: the 02 00 bitmap, or the usual set if it doesn't answer that
        val bitmap = ask(0x00)
        val supported = if (bitmap != null && bitmap.size >= 4) (1..32).filter { i ->
            (bitmap[(i - 1) / 8].toInt() shr (7 - (i - 1) % 8)) and 1 == 1 }.toSet() else FREEZE_PIDS.toSet()
        val values = LinkedHashMap<Int, Any>()
        for (pid in FREEZE_PIDS) {
            if (pid !in supported) continue
            val d = ask(pid) ?: continue
            Channels.decode(pid, d)?.let { values[pid] = it }
        }
        return FreezeFrame(code, values)
    }

    fun dtcs(service: Int): List<String> {
        val codes = sortedSetOf<String>()
        for (msgs in query(service, timeoutMs = 5000).values) {
            val raw = java.io.ByteArrayOutputStream()
            for (m in msgs) if (isCan) raw.write(m, 2, maxOf(0, m.size - 2)) else raw.write(m, 1, m.size - 1)
            val b = raw.toByteArray()
            var i = 0
            while (i + 1 < b.size) {
                val b1 = b[i].toInt() and 0xFF; val b2 = b[i + 1].toInt() and 0xFF
                if (b1 != 0 || b2 != 0) codes.add(codeOf(b1, b2))
                i += 2
            }
        }
        return codes.toList()
    }

    fun clearDtcs(): Boolean = query(0x04, timeoutMs = 5000).isNotEmpty()

    companion object {
        /** The values worth showing from a freeze frame, in display order. */
        val FREEZE_PIDS = listOf(0x0D, 0x0C, 0x05, 0x04, 0x03, 0x06, 0x07, 0x0B, 0x0F, 0x11, 0x0E, 0x42)

        /** Two raw bytes to a code such as P0133 (SAE J2012: two bits system, two bits digit, then three hex digits). */
        fun codeOf(b1: Int, b2: Int) = "${"PCBU"[b1 shr 6]}${(b1 shr 4) and 3}${"%X".format(b1 and 0xF)}${"%02X".format(b2)}"

        fun isHex(s: String) = s.isNotEmpty() && s.all { it in '0'..'9' || it in 'A'..'F' || it in 'a'..'f' }
        fun hexBytes(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }
}

/** One reading of the car's trouble codes. */
class DtcReport(val stored: List<String>, val pending: List<String>, val permanent: List<String>, val freeze: FreezeFrame?) {
    val all get() = (stored + pending + permanent).distinct()
    val isEmpty get() = stored.isEmpty() && pending.isEmpty() && permanent.isEmpty()
}

/** The values the car saved when [code] was stored, by PID, decoded like live values. */
class FreezeFrame(val code: String, val values: Map<Int, Any>)
