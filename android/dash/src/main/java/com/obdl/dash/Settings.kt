package com.obdl.dash

import android.content.Context
import android.os.Build

/** Persistent settings (SharedPreferences). */
class Settings(
    var sourceKind: String,   // "ble" (Bluetooth LE adapter), "bt" (classic Bluetooth adapter) or "tcp" (Wi-Fi adapter)
    var bleMac: String,       // the Bluetooth adapter's address, LE or classic (the name predates classic support)
    var tcp: String,
    var layout: String,
    var dashUrl: String,      // PC dashboard to sync layouts from; "" when not used
    var safe: SafeArea,       // usable part of the screen; nothing is drawn or touched outside it
    var record: Boolean,      // record every drive
    var mode: String,         // "headunit", "phone", or "" before the first-launch choice
    val deviceId: String,     // random 128-bit id (hex), made on first launch, used by sync
    var deviceName: String,
    var autoConnect: Boolean, // phone: connect to the adapter when the app opens (head units always connect)
) {
    fun save(ctx: Context) {
        ctx.getSharedPreferences("obddash", Context.MODE_PRIVATE).edit()
            .putString("sourceKind", sourceKind).putString("bleMac", bleMac).putString("tcp", tcp)
            .putString("layout", layout).putString("dashUrl", dashUrl).putFloat("safeLeft", safe.left).putFloat("safeTop", safe.top)
            .putFloat("safeRight", safe.right).putFloat("safeBottom", safe.bottom)
            .putBoolean("record", record).putString("mode", mode).putString("deviceId", deviceId)
            .putString("deviceName", deviceName).putBoolean("autoConnect", autoConnect).apply()
    }

    companion object {
        const val HEAD_UNIT = "headunit"
        const val PHONE = "phone"
        private const val OLD_DASH_URL = "http://192.168.1.100:8780"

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
                p.getString("tcp", "")!!, p.getString("layout", LayoutStore.DEFAULT)!!,
                // older versions filled in a made-up PC address; treat it as not set
                p.getString("dashUrl", "")!!.let { if (it == OLD_DASH_URL) "" else it }, SafeArea(p.getFloat("safeLeft", 0f), p.getFloat("safeTop", 0f),
                    p.getFloat("safeRight", 0f), p.getFloat("safeBottom", SafeArea.HEAD_UNIT_DEFAULT.bottom)).clamped(),
                p.getBoolean("record", true), mode, id,
                p.getString("deviceName", null) ?: defaultName(mode), p.getBoolean("autoConnect", false))
        }

        fun defaultName(mode: String) = if (mode == PHONE) (Build.MODEL ?: "Phone") else "Car head unit"
    }
}
