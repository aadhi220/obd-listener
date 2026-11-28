package com.obdl.dash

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

    fun gearsText() = gears.joinToString(" ") { if (it == Math.floor(it)) it.toLong().toString() else it.toString() }

    companion object {
        /** id -> (stoichiometric air/fuel ratio, density g/L), as in the PC dashboard. */
        val FUELS = linkedMapOf("petrol" to (14.7 to 745.0), "e10" to (14.1 to 750.0), "e20" to (13.8 to 755.0))

        @Volatile var current = Vehicle()

        fun parseGears(s: String) = s.split(Regex("[\\s,;]+")).mapNotNull { it.toDoubleOrNull() }
            .filter { it > 0.5 && it < 100 }.sorted().take(8).toDoubleArray()

        private fun prefs(ctx: Context) = ctx.getSharedPreferences("obddash", Context.MODE_PRIVATE)

        fun load(ctx: Context): Vehicle {
            val p = prefs(ctx)
            val v = Vehicle(parseGears(p.getString("carGears", "") ?: ""), p.getFloat("carDisplacement", 0f).toDouble(),
                p.getString("carFuel", "petrol")?.takeIf { it in FUELS } ?: "petrol")
            current = v
            return v
        }

        fun save(ctx: Context, gears: String, displacement: String, fuel: String) {
            val d = displacement.trim().toDoubleOrNull()?.takeIf { it in 0.3..8.0 } ?: 0.0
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
