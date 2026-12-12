package com.obdl.obd

import android.content.Context
import org.json.JSONObject

/**
 * The car's own numbers: gear ratios (km/h per 1000 rpm, first gear first) for the estimated gear, and the engine
 * size and fuel for the fuel estimate. Nothing car-specific is built in; until these are set (in settings, or
 * pulled from the PC dashboard with Sync layouts) the gear and fuel-estimate channels stay empty.
 */
data class Vehicle(val gears: DoubleArray = DoubleArray(0), val displacementL: Double = 0.0, val fuel: String = "petrol",
                   val ve: Double = 0.85) {
    val afr get() = FUELS[fuel]?.first ?: 14.7
    val density get() = FUELS[fuel]?.second ?: 745.0

    /**
     * What to tell the driver when a channel stays empty because these numbers are missing, or null when the
     * channel doesn't need them or they are set. Kept short so it fits a small gauge.
     */
    fun missingNote(channel: String): String? = when (channel) {
        "gear" -> if (gears.isEmpty()) GEARS_NOTE else null
        "fuel_lph", "kmpl" -> if (displacementL <= 0) ENGINE_NOTE else null
        else -> null
    }

    fun gearsText() = gears.joinToString(" ") { if (it == Math.floor(it)) it.toLong().toString() else it.toString() }

    /**
     * The engine size as a field shows it, e.g. "1.2" or "1.197"; "" when not set. Rounded to 3 decimals, because
     * it is stored as a float and would otherwise read back as 1.2000000476837158.
     */
    fun displacementText(): String = if (displacementL <= 0) "" else
        java.math.BigDecimal(displacementL).setScale(3, java.math.RoundingMode.HALF_UP).stripTrailingZeros().toPlainString()

    companion object {
        /** id -> (stoichiometric air/fuel ratio, density g/L), as in the PC dashboard. */
        val FUELS = linkedMapOf("petrol" to (14.7 to 745.0), "e10" to (14.1 to 750.0), "e20" to (13.8 to 755.0))

        @Volatile var current = Vehicle()

        const val GEARS_NOTE = "Add gears in Settings"
        const val ENGINE_NOTE = "Add engine size in Settings"

        fun parseGears(s: String) = s.split(Regex("[\\s,;]+")).mapNotNull { it.toDoubleOrNull() }
            .filter { it > 0.5 && it < 100 }.sorted().take(8).toDoubleArray()

        /**
         * Engine size from what was typed: litres (1.2 or 1,2), or cc (1197 becomes 1.197). 0 when blank, null when
         * it can't be an engine size.
         */
        fun parseDisplacement(s: String): Double? {
            val t = s.trim().replace(',', '.').removeSuffix("cc").removeSuffix("l").removeSuffix("L").trim()
            if (t.isEmpty()) return 0.0
            val v = t.toDoubleOrNull() ?: return null
            return when (v) {
                in 0.3..8.0 -> v
                in 300.0..8000.0 -> v / 1000.0
                else -> null
            }
        }

        const val DISPLACEMENT_HELP = "Engine size not saved: enter litres, e.g. 1.2"

        /** Why the typed gear figures can't be used, or null when they can (blank is fine: it hides the gear). */
        fun gearsProblem(s: String): String? {
            val words = s.split(Regex("[\\s,;]+")).filter { it.isNotBlank() }
            if (words.isEmpty()) return null
            val parsed = parseGears(s)
            if (parsed.size != words.size || words.size > 8)
                return "Gear figures not saved: type numbers only, lowest gear first, e.g. 7.2 13.6 20.2."
            if (parsed.all { it < 5 }) return "These look like gearbox ratios, not km/h per 1000 rpm. Gear figures not saved."
            // first gear is about 6 km/h per 1000 rpm or more on any car; smaller numbers are a typo or a comma decimal
            if (parsed.any { it < 3 }) return "Gear figures not saved: each is usually between 5 and 60. Use a dot for decimals, e.g. 7.2."
            return null
        }

        private fun prefs(ctx: Context) = ctx.getSharedPreferences("obddash", Context.MODE_PRIVATE)

        fun load(ctx: Context): Vehicle {
            val p = prefs(ctx)
            val v = Vehicle(parseGears(p.getString("carGears", "") ?: ""), p.getFloat("carDisplacement", 0f).toDouble(),
                p.getString("carFuel", "petrol")?.takeIf { it in FUELS } ?: "petrol")
            current = v
            return v
        }

        fun save(ctx: Context, gears: String, displacement: String, fuel: String) {
            val d = parseDisplacement(displacement) ?: 0.0
            prefs(ctx).edit().putString("carGears", parseGears(gears).joinToString(" "))
                .putFloat("carDisplacement", d.toFloat()).putString("carFuel", if (fuel in FUELS) fuel else "petrol").apply()
            load(ctx)
        }

        /** Take the PC dashboard's /api/vehicle answer, if it has anything set. Returns whether it did. */
        fun fromPc(ctx: Context, body: String): Boolean {
            val v = JSONObject(body).optJSONObject("vehicle") ?: return false
            val gears = v.optJSONArray("gears")
            val g = if (gears == null) "" else (0 until gears.length()).joinToString(" ") { gears.optDouble(it).toString() }
            val disp = if (v.isNull("displacement_l")) "" else v.optDouble("displacement_l").toString()
            if (g.isBlank() && disp.isBlank()) return false
            save(ctx, g, disp, v.optString("fuel", "petrol"))
            return true
        }
    }
}
