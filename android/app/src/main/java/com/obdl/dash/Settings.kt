package com.obdl.dash

import android.content.Context
import android.os.Build

/** Persistent settings (SharedPreferences). */
class Settings(
    var sourceKind: String,   // "ble" (Bluetooth OBD adapter) or "tcp" (Wi-Fi adapter)
    var bleMac: String,
    var tcp: String,
    var layout: String,
    var dashUrl: String,      // PC dashboard to sync layouts from
    var safeBottom: Float,    // fraction of the screen height at the bottom that must stay unused
    var record: Boolean,      // record every drive
    var mode: String,         // "headunit", "phone", or "" before the first-launch choice
    val deviceId: String,     // random 128-bit id (hex), made on first launch, used by sync
    var deviceName: String,
) {
    fun save(ctx: Context) {
        ctx.getSharedPreferences("obddash", Context.MODE_PRIVATE).edit()
            .putString("sourceKind", sourceKind).putString("bleMac", bleMac).putString("tcp", tcp)
            .putString("layout", layout).putString("dashUrl", dashUrl).putFloat("safeBottom", safeBottom)
            .putBoolean("record", record).putString("mode", mode).putString("deviceId", deviceId)
            .putString("deviceName", deviceName).apply()
    }

    companion object {
        const val HEAD_UNIT = "headunit"
        const val PHONE = "phone"

        fun get(ctx: Context): Settings {
            val p = ctx.getSharedPreferences("obddash", Context.MODE_PRIVATE)
            // installs from before the mode picker were all head units
            val mode = p.getString("mode", null) ?: if (p.contains("sourceKind")) HEAD_UNIT else ""
            var id = p.getString("deviceId", null)
            if (id == null) {
                id = Pairing.randomHex(16)
                p.edit().putString("deviceId", id).apply()
            }
            return Settings(
                p.getString("sourceKind", "ble")!!, p.getString("bleMac", "")!!,
                p.getString("tcp", "192.168.0.10:35000")!!, p.getString("layout", LayoutStore.DEFAULT)!!,
                p.getString("dashUrl", "http://192.168.1.100:8780")!!, p.getFloat("safeBottom", 0.30f),
                p.getBoolean("record", true), mode, id,
                p.getString("deviceName", null) ?: defaultName(mode))
        }

        fun defaultName(mode: String) = if (mode == PHONE) (Build.MODEL ?: "Phone") else "Car head unit"
    }
}
