package com.obdl.dash

/**
 * Pure parsing of ELM327 CAN replies (no Android dependencies, so it can be tested on a PC).
 *
 * The cheap BLE adapters sometimes lose a character or a whole CAN frame. A reply that's short by one byte can
 * still look like valid PIDs, with every value after the gap shifted. That's where readings such as STFT −94 %,
 * 32 V or 118 km/h between 57 and 52 come from. So every structural check here throws the whole message away
 * rather than guessing.
 */
object ElmParse {
    private fun isHex(s: String) = s.isNotEmpty() && s.all { it in '0'..'9' || it in 'A'..'F' || it in 'a'..'f' }
    private fun hexBytes(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    /**
     * CAN reply lines (headers on) → complete ISO-TP messages per ECU. A line with an odd number of hex digits
     * (a lost character) spoils that ECU's whole reply; incomplete or out-of-sequence multi-frame messages are
     * dropped. Non-hex lines (SEARCHING..., NO DATA) are ignored.
     */
    fun can(lines: List<String>, is29: Boolean): Map<String, List<ByteArray>> {
        val hl = if (is29) 8 else 3
        val frames = LinkedHashMap<String, MutableList<ByteArray>>()
        val spoiled = HashSet<String>()
        for (l in lines) {
            val h = l.replace(" ", "")
            if (!isHex(h) || h.length < hl + 2) continue
            val ecu = if (is29) h.substring(hl - 2, hl).uppercase() else h.substring(0, hl).uppercase()
            val body = h.substring(hl)
            if (body.length % 2 == 1 || body.length > 16) { spoiled.add(ecu); continue }
            frames.getOrPut(ecu) { mutableListOf() }.add(hexBytes(body))
        }
        val out = LinkedHashMap<String, List<ByteArray>>()
        for ((ecu, fl) in frames) {
            if (ecu in spoiled) continue
            val msgs = mutableListOf<ByteArray>()
            var cur: java.io.ByteArrayOutputStream? = null
            var need = 0
            var seq = 0
            for (f in fl) {
                if (f.isEmpty()) continue
                val pci = f[0].toInt() and 0xFF
                when (pci shr 4) {
                    0 -> {  // single frame: the declared length must fit in the frame
                        val n = pci and 0xF
                        if (n in 1..7 && f.size >= 1 + n) msgs.add(f.copyOfRange(1, 1 + n))
                        cur = null
                    }
                    1 -> {  // first frame of a multi-frame message
                        cur = null
                        if (f.size == 8) {
                            need = ((pci and 0xF) shl 8) or (f[1].toInt() and 0xFF)
                            cur = java.io.ByteArrayOutputStream().also { it.write(f, 2, 6) }
                            seq = 1
                        }
                    }
                    2 -> {  // consecutive frame: sequence number must be the next one (a lost frame drops the message)
                        val c = cur
                        if (c != null && (pci and 0xF) == seq && f.size >= 2) {
                            c.write(f, 1, minOf(f.size - 1, need - c.size()))
                            seq = (seq + 1) and 0xF
                            if (c.size() >= need) { msgs.add(c.toByteArray()); cur = null }
                        } else cur = null
                    }
                }
            }
            // a multi-frame message still incomplete here lost frames: dropped
            out[ecu] = msgs
        }
        return out
    }

    /**
     * Service 01 response body (41 pid data pid data ...) → pid -> data, or null when its structure doesn't
     * add up: an unrequested or repeated PID, an unknown length in a multi-PID reply, or bytes left over or
     * missing at the end. All or nothing.
     */
    fun pids(m: ByteArray, requested: List<Int>, len: Map<Int, Int>): Map<Int, ByteArray>? {
        if (m.isEmpty() || (m[0].toInt() and 0xFF) != 0x41) return null
        val out = LinkedHashMap<Int, ByteArray>()
        var i = 1
        while (i < m.size) {
            val pid = m[i].toInt() and 0xFF
            if (pid !in requested || pid in out) return null
            val n = len[pid] ?: (if (requested.size == 1) m.size - i - 1 else return null)
            if (n <= 0 || i + 1 + n > m.size) return null
            out[pid] = m.copyOfRange(i + 1, i + 1 + n)
            i += 1 + n
        }
        return if (i == m.size && out.isNotEmpty()) out else null
    }
}
