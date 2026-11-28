package com.obdl.dash

/** Channel registry and decoding, mirroring obddash/channels.py so the same layout files work on both. */
class Channel(val id: String, val name: String, val unit: String, val min: Double, val max: Double,
              val decimals: Int, val pid: Int? = null, val inputs: List<String> = emptyList(), val kind: String = "number")

object Channels {
    val ALL: List<Channel> = listOf(
        Channel("rpm", "Engine RPM", "rpm", 0.0, 7000.0, 0, 0x0C),
        Channel("speed", "Vehicle speed", "km/h", 0.0, 200.0, 0, 0x0D),
        Channel("coolant", "Coolant temperature", "°C", 40.0, 120.0, 0, 0x05),
        Channel("iat", "Intake air temperature", "°C", 0.0, 90.0, 0, 0x0F),
        Channel("map", "Manifold pressure", "kPa", 0.0, 110.0, 0, 0x0B),
        Channel("load", "Engine load", "%", 0.0, 100.0, 0, 0x04),
        Channel("abs_load", "Absolute load", "%", 0.0, 120.0, 0, 0x43),
        Channel("throttle", "Throttle position (A)", "%", 0.0, 100.0, 1, 0x11),
        Channel("throttle_rel", "Relative throttle", "%", 0.0, 100.0, 1, 0x45),
        Channel("throttle_b", "Throttle position (B)", "%", 0.0, 100.0, 1, 0x47),
        Channel("throttle_cmd", "Commanded throttle", "%", 0.0, 100.0, 1, 0x4C),
        Channel("pedal_d", "Accelerator pedal D", "%", 0.0, 100.0, 1, 0x49),
        Channel("pedal_e", "Accelerator pedal E", "%", 0.0, 100.0, 1, 0x4A),
        Channel("timing", "Ignition timing", "°", -20.0, 50.0, 1, 0x0E),
        Channel("stft", "Short-term fuel trim", "%", -25.0, 25.0, 1, 0x06),
        Channel("ltft", "Long-term fuel trim", "%", -25.0, 25.0, 1, 0x07),
        Channel("o2_b1s1", "O2 sensor 1 (upstream)", "V", 0.0, 1.0, 3, 0x14),
        Channel("o2_b1s2", "O2 sensor 2 (downstream)", "V", 0.0, 1.0, 3, 0x15),
        Channel("voltage", "Control module voltage", "V", 10.0, 16.0, 2, 0x42),
        Channel("baro", "Barometric pressure", "kPa", 70.0, 110.0, 0, 0x33),
        Channel("purge", "EVAP purge", "%", 0.0, 100.0, 0, 0x2E),
        Channel("runtime", "Run time", "s", 0.0, 7200.0, 0, 0x1F),
        Channel("dist_mil", "Distance with MIL on", "km", 0.0, 1000.0, 0, 0x21),
        Channel("dist_clear", "Distance since codes cleared", "km", 0.0, 10000.0, 0, 0x31),
        Channel("fuel_status", "Fuel system status", "", 0.0, 0.0, 0, 0x03, kind = "text"),
        Channel("monitor", "Monitor status", "", 0.0, 0.0, 0, 0x01, kind = "text"),
        Channel("mil", "Check-engine light", "", 0.0, 1.0, 0, inputs = listOf("monitor"), kind = "bool"),
        Channel("dtc_count", "Stored DTC count", "", 0.0, 10.0, 0, inputs = listOf("monitor")),
        Channel("closed_loop", "Closed loop", "", 0.0, 1.0, 0, inputs = listOf("fuel_status"), kind = "bool"),
        Channel("fault_mode", "Fuel open loop (fault)", "", 0.0, 1.0, 0, inputs = listOf("fuel_status"), kind = "bool"),
        Channel("gear", "Gear (estimated)", "", 0.0, 5.0, 0, inputs = listOf("speed", "rpm"), kind = "text"),
        Channel("boost", "Vacuum / boost", "kPa", -100.0, 10.0, 0, inputs = listOf("map", "baro")),
        Channel("trim_total", "Total fuel trim", "%", -50.0, 50.0, 1, inputs = listOf("stft", "ltft")),
        Channel("fuel_lph", "Fuel rate (estimated)", "L/h", 0.0, 30.0, 1, inputs = listOf("map", "rpm", "iat", "stft", "ltft")),
        Channel("kmpl", "Economy (estimated)", "km/L", 0.0, 40.0, 1, inputs = listOf("fuel_lph", "speed")),
        Channel("o2_activity", "O2 switching", "per 10 s", 0.0, 30.0, 0, inputs = listOf("o2_b1s1")),
        Channel("o2_dead", "O2 signal dead", "", 0.0, 1.0, 0, inputs = listOf("o2_b1s1", "rpm", "coolant"), kind = "bool"),
    )
    val BY_ID = ALL.associateBy { it.id }
    val BY_PID = ALL.filter { it.pid != null }.associateBy { it.pid!! }

    /** Reply length per PID, needed to split multi-PID responses. */
    val LEN: Map<Int, Int> = mapOf(0x01 to 4, 0x03 to 2, 0x04 to 1, 0x05 to 1, 0x06 to 1, 0x07 to 1, 0x0B to 1, 0x0C to 2,
        0x0D to 1, 0x0E to 1, 0x0F to 1, 0x11 to 1, 0x14 to 2, 0x15 to 2, 0x1F to 2, 0x21 to 2, 0x2E to 1, 0x31 to 2,
        0x33 to 1, 0x42 to 2, 0x43 to 2, 0x45 to 1, 0x47 to 1, 0x49 to 1, 0x4A to 1, 0x4C to 1)

    private val FUEL = mapOf(1 to "open loop (cold)", 2 to "closed loop", 4 to "open loop (load/decel)",
        8 to "open loop (fault)", 16 to "closed loop (fault)")

    fun decode(pid: Int, d: ByteArray): Any? {
        fun a() = d[0].toInt() and 0xFF
        fun ab() = (a() shl 8) or (d[1].toInt() and 0xFF)
        if (d.isEmpty()) return null
        return when (pid) {
            0x0C -> ab() / 4.0
            0x0D, 0x0B, 0x33 -> a().toDouble()
            0x05, 0x0F -> a() - 40.0
            0x04, 0x11, 0x45, 0x47, 0x49, 0x4A, 0x4C, 0x2E -> a() * 100.0 / 255
            0x43 -> ab() * 100.0 / 255
            0x0E -> a() / 2.0 - 64
            0x06, 0x07 -> (a() - 128) * 100.0 / 128
            0x14, 0x15 -> a() / 200.0
            0x42 -> ab() / 1000.0
            0x1F, 0x21, 0x31 -> ab().toDouble()
            0x03 -> FUEL[a()] ?: "0x%02X".format(a())
            0x01 -> if (d.size >= 4) d.joinToString("") { "%02x".format(it) } else null
            else -> null
        }
    }

    /** All PIDs needed (recursively) for these channels. */
    fun rawInputs(ids: Collection<String>): Set<Int> {
        val pids = HashSet<Int>(); val seen = HashSet<String>(); val todo = ArrayDeque(ids)
        while (todo.isNotEmpty()) {
            val c = BY_ID[todo.removeFirst()] ?: continue
            if (!seen.add(c.id)) continue
            c.pid?.let { pids.add(it) }
            todo.addAll(c.inputs)
        }
        return pids
    }

    // ------------------------------------------------------------------ derived channels
    private val o2Hist = ArrayDeque<Pair<Double, Double>>()
    private var o2Since: Double? = null

    /** Forget derived-channel history (new data source, or a replay seek). */
    fun resetDerived() { synchronized(o2Hist) { o2Hist.clear() }; o2Since = null }

    fun derive(v: Map<String, Any>, changed: Set<String>, now: Double): Map<String, Any> {
        val out = HashMap<String, Any>()
        fun n(k: String) = (out[k] ?: v[k]) as? Double
        if ("monitor" in changed) (v["monitor"] as? String)?.let {
            val b0 = it.substring(0, 2).toInt(16); out["mil"] = b0 and 0x80 != 0; out["dtc_count"] = (b0 and 0x7F).toDouble()
        }
        if ("fuel_status" in changed) (v["fuel_status"] as? String)?.let {
            out["closed_loop"] = it.startsWith("closed"); out["fault_mode"] = it.contains("fault")
        }
        val car = Vehicle.current
        val gears = car.gears
        // the gear needs the car's gear ratios (settings); without them the channel stays empty
        if (("speed" in changed || "rpm" in changed) && gears.isNotEmpty()) {
            val rpm = n("rpm"); val spd = n("speed")
            if (rpm != null && spd != null) out["gear"] = when {
                rpm < 400 -> "-"
                spd < 3 -> "N"
                else -> {
                    val r = spd / rpm * 1000
                    val i = gears.indices.minBy { kotlin.math.abs(gears[it] - r) }
                    if (kotlin.math.abs(gears[i] - r) < gears[i] * 0.12) "${i + 1}" else "N"
                }
            }
        }
        if (("map" in changed || "baro" in changed)) n("map")?.let { out["boost"] = it - (n("baro") ?: 99.0) }
        if (("stft" in changed || "ltft" in changed)) { val s = n("stft"); val l = n("ltft"); if (s != null && l != null) out["trim_total"] = s + l }
        // the fuel estimate needs the engine size (settings)
        if (("map" in changed || "rpm" in changed) && car.displacementL > 0) {
            val map = n("map"); val rpm = n("rpm")
            if (map != null && rpm != null) {
                val tk = (n("iat") ?: 40.0) + 273.15
                val airGs = map * 1000 * car.displacementL * 1e-3 * car.ve * (rpm / 120) / (287 * tk) * 1000
                val trim = 1 + ((n("stft") ?: 0.0) + (n("ltft") ?: 0.0)) / 100
                out["fuel_lph"] = if (rpm > 300) airGs / car.afr * trim * 3600 / car.density else 0.0
            }
        }
        if ("speed" in changed || "fuel_lph" in out) {
            val l = n("fuel_lph"); val s = n("speed")
            if (l != null && s != null) out["kmpl"] = if (l > 0.2 && s > 3) minOf(s / l, 40.0) else 0.0
        }
        if ("o2_b1s1" in changed) n("o2_b1s1")?.let { o2 ->
            o2Hist.addLast(now to o2)
            while (o2Hist.isNotEmpty() && o2Hist.first().first < now - 10) o2Hist.removeFirst()
            var x = 0; var prev: Double? = null
            for ((_, y) in o2Hist) { if (prev != null && (prev - 0.45) * (y - 0.45) < 0) x++; prev = y }
            out["o2_activity"] = x.toDouble()
            val running = (n("rpm") ?: 0.0) > 400; val warm = (n("coolant") ?: 0.0) >= 70
            o2Since = if (o2 in 0.39..0.49 && running && warm) (o2Since ?: now) else null
            out["o2_dead"] = o2Since?.let { now - it >= 5 } ?: false
        }
        return out
    }
}
