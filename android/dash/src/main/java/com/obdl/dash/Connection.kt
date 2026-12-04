package com.obdl.dash

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build

/**
 * The app's one link to the OBD adapter. Every screen shares it: the phone's home screen, its dashboard and
 * its codes screen, or the head unit's dashboard. The adapter takes one connection at a time, so there is
 * never more than one poller.
 */
object Connection {
    private var poller: Poller? = null

    /** True from connect() until disconnect(), whatever state the link is in (connecting, waiting, live, error). */
    val on: Boolean get() = poller?.let { it.isAlive && !it.stopFlag } == true

    /** Connects if not connected yet. */
    @Synchronized fun connect(ctx: Context) { if (!on) reconnect(ctx) }

    /** Drops the link and connects again with the current settings. */
    @Synchronized fun reconnect(ctx: Context) {
        poller?.shutdown()
        Store.clear(); Store.dtc = null; Store.dtcError = null
        poller = Poller(ctx.applicationContext).also { it.isDaemon = true; it.start() }
    }

    @Synchronized fun disconnect() {
        val p = poller ?: return
        p.shutdown(); poller = null
        Store.state = "off"; Store.detail = ""; Store.valuesPerSec = 0.0
        Store.version++
    }

    /** Commands for the poller: "dtc" reads codes, "clear" clears them. */
    fun request(cmd: String) { poller?.request(cmd) }

    /** A short word for the link's state, for status lines and badges. */
    fun stateText(): String = if (!on) "Not connected" else when (Store.state) {
        "live" -> "Connected"
        "connecting", "starting" -> "Connecting…"
        "waiting for ignition" -> "Waiting for ignition"
        "error" -> "Can't connect"
        else -> Store.state.replaceFirstChar { it.uppercase() }
    }

    fun tone(): Ui.Tone = if (!on) Ui.Tone.NEUTRAL else when (Store.state) {
        "live" -> Ui.Tone.OK
        "error" -> Ui.Tone.BAD
        else -> Ui.Tone.WARN
    }

    /** The usual link errors in plain words; anything else as the system says it. */
    fun plain(m: String): String = when {
        m.contains("ECONNREFUSED") -> "Nothing answers at that address"
        m.contains("ENETUNREACH") || m.contains("EHOSTUNREACH") -> "The phone can't reach that network"
        m.contains("Broken pipe", true) || m.contains("Connection reset", true) || m.contains("connection lost", true) ||
            m.contains("BLE disconnected") -> "The link to the adapter dropped"
        m.contains("timeout", true) || m.contains("timed out", true) || m.contains("ETIMEDOUT") -> "No answer in time"
        else -> m.take(120)
    }

    /** Whether an adapter has been chosen yet (a Wi-Fi adapter always has an address). */
    fun configured(ctx: Context): Boolean = Settings.get(ctx).let { it.sourceKind == "tcp" || it.bleMac.isNotBlank() }

    /** The chosen adapter in a few words, e.g. "Classic Bluetooth adapter 00:1D:A5:68:98:8B". */
    fun adapterText(ctx: Context): String = Settings.get(ctx).let { s ->
        when (s.sourceKind) {
            "ble" -> "Bluetooth LE adapter ${s.bleMac}"
            "bt" -> "Classic Bluetooth adapter ${s.bleMac}"
            else -> "Wi-Fi adapter ${s.tcp}"
        }.trim()
    }

    // ------------------------------------------------------------------ Bluetooth permissions
    fun blePermissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= 31) arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)

    fun missingPermissions(ctx: Context): List<String> =
        if (Build.VERSION.SDK_INT < 23) emptyList()
        else blePermissions().filter { ctx.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }

    /**
     * Asks for what is missing; the activity's onRequestPermissionsResult gets [REQUEST]. Returns true if nothing
     * was missing. A Wi-Fi adapter needs none, unless the user is about to scan for Bluetooth adapters.
     */
    fun askPermissions(act: Activity, forScan: Boolean = false): Boolean {
        if (!forScan && Settings.get(act).sourceKind == "tcp") return true
        val missing = missingPermissions(act)
        if (missing.isEmpty()) return true
        if (Build.VERSION.SDK_INT >= 23) act.requestPermissions(missing.toTypedArray(), REQUEST)
        return false
    }

    const val REQUEST = 1
}
