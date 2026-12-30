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

    /** What needs the link to stay up on a head unit: the dashboard, or another part of the build. */
    private val holders = HashSet<String>()

    @Synchronized fun hold(who: String) { holders.add(who) }

    /** Ends the link once nothing needs it any more. */
    @Synchronized fun letGo(who: String) { if (holders.remove(who) && holders.isEmpty()) disconnect() }

    /** Connects if not connected yet. */
    @Synchronized fun connect(ctx: Context) { if (!on) reconnect(ctx) }

    /** Drops the link and connects again with the current settings. */
    @Synchronized fun reconnect(ctx: Context) {
        poller?.shutdown()
        // a live link always runs on the real clock, never on a replay's
        Store.clock = null
        Store.clear(); Store.dtc = null; Store.dtcError = null
        poller = Poller(ctx.applicationContext).also { it.isDaemon = true; it.start() }
    }

    /**
     * Ends the link on purpose, and with it the drive recording (a dropout only pauses it, see [Recorder.pause]).
     * Returns the stopping poller, so a caller that needs the adapter free can wait for it to let go.
     */
    @Synchronized fun disconnect(): Poller? {
        val p = poller ?: return null
        p.shutdown(); poller = null
        // finish the drive file now, so sync can offer it; a late value from the stopping poller is dropped
        Recorder.stop()
        Store.state = "off"; Store.detail = ""; Store.valuesPerSec = 0.0
        Store.version++
        return p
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

    /**
     * An exception in plain words. Some cases are told apart by type, because their message alone is unclear
     * (an unknown host's message is only the host name).
     */
    fun plain(e: Throwable): String = when (e) {
        is java.net.UnknownHostException -> "That address isn't valid. Check the adapter's address"
        is SecurityException -> "The app needs the ${permissionName()} permission. Allow it for this app in Android settings"
        is IllegalArgumentException -> if ((e.message ?: "").contains("port", true)) "That address isn't valid. Check the adapter's address"
            else plain(e.message ?: e.toString())
        else -> plain(e.message ?: e.toString())
    }

    /** The usual link errors in plain words; anything else as the system says it. */
    fun plain(m: String): String = when {
        m.contains("Need android.permission", true) || m.contains("SecurityException") ->
            "The app needs the ${permissionName()} permission. Allow it for this app in Android settings"
        m.startsWith("not on Wi-Fi") -> "The phone isn't on the adapter's Wi-Fi network. Join it in Wi-Fi settings"
        m.contains("Unable to resolve host", true) || m.contains("port out of range", true) -> "That address isn't valid. Check the adapter's address"
        m.contains("ECONNREFUSED") -> "Nothing answers at that address"
        m.contains("ENETUNREACH") || m.contains("EHOSTUNREACH") -> "The phone can't reach that network"
        m.contains("serial-like characteristic") -> "This Bluetooth device isn't an OBD adapter"
        m.contains("BLE disconnected") -> "The adapter closed the connection"
        m.contains("BLE write refused") -> "The adapter stopped answering"
        m.contains("car stopped answering") -> "The car stopped answering. Is the ignition off?"
        m.contains("can't open the Bluetooth adapter") -> "Can't open the adapter. Is it paired in Android's Bluetooth settings, and plugged in?"
        m.contains("Broken pipe", true) || m.contains("Connection reset", true) || m.contains("connection lost", true) ->
            "The link to the adapter dropped"
        m.contains("Bluetooth is off") -> "Bluetooth is off. Turn it on in quick settings"
        m.contains("no Bluetooth adapter") -> "This device has no Bluetooth"
        m.contains("timeout", true) || m.contains("timed out", true) || m.contains("ETIMEDOUT") -> "No answer in time"
        else -> m.take(120)
    }

    /** [s] ending in one full stop: plain() texts may already end in '?' or '.', so a blind "." would read "?.". */
    fun sentence(s: String): String = s.trimEnd().let { if (it.endsWith('.') || it.endsWith('?') || it.endsWith('!')) it else "$it." }

    /** Whether an adapter has been chosen yet (a Wi-Fi adapter always has an address). */
    fun configured(ctx: Context): Boolean = Settings.get(ctx).let { if (it.sourceKind == "tcp") it.tcp.isNotBlank() else it.bleMac.isNotBlank() }

    /** The chosen adapter in a few words, e.g. "Classic Bluetooth adapter 00:1D:A5:68:98:8B". */
    fun adapterText(ctx: Context): String = if (!configured(ctx)) "No adapter chosen yet" else Settings.get(ctx).let { s ->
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

    /**
     * The Bluetooth permissions still missing. On Android 6 to 11 only the scan needs one (Location): connecting
     * to an adapter needs none, so a paired or saved adapter works without it. [forScan] asks about the scan.
     */
    fun missingPermissions(ctx: Context, forScan: Boolean = false): List<String> =
        if (Build.VERSION.SDK_INT < 23 || (Build.VERSION.SDK_INT < 31 && !forScan)) emptyList()
        else blePermissions().filter { ctx.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }

    /**
     * Asks for what is missing; the activity's onRequestPermissionsResult gets [REQUEST]. Returns true if nothing
     * was missing. A Wi-Fi adapter needs none, unless the user is about to scan for Bluetooth adapters.
     */
    fun askPermissions(act: Activity, forScan: Boolean = false): Boolean {
        if (!forScan && Settings.get(act).sourceKind == "tcp") return true
        val missing = missingPermissions(act, forScan)
        if (missing.isEmpty()) return true
        if (Build.VERSION.SDK_INT >= 23) act.requestPermissions(missing.toTypedArray(), REQUEST)
        return false
    }

    /**
     * Call from onRequestPermissionsResult. Remembers that the user really said no once (Android then shows its
     * rationale flag; a dialog dismissed with Back doesn't count), which is how [permissionBlocked] tells "never
     * asked" from "Android won't ask again" (the rationale flag is false for both). Forgotten once allowed.
     */
    fun permissionResult(act: Activity, code: Int, @Suppress("UNUSED_PARAMETER") res: IntArray) {
        if (code != REQUEST || Build.VERSION.SDK_INT < 23) return
        val missing = blePermissions().filter { act.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        val p = act.getSharedPreferences("obddash", Context.MODE_PRIVATE).edit()
        if (missing.isEmpty()) p.remove("permDenied")
        else if (missing.any { act.shouldShowRequestPermissionRationale(it) }) p.putBoolean("permDenied", true)
        p.apply()
    }

    /** True when a Bluetooth permission is missing and Android no longer shows its dialog: only app settings can fix it. */
    fun permissionBlocked(act: Activity, forScan: Boolean = false): Boolean {
        if (Build.VERSION.SDK_INT < 23) return false
        val missing = missingPermissions(act, forScan)
        if (missing.isEmpty()) return false
        if (!act.getSharedPreferences("obddash", Context.MODE_PRIVATE).getBoolean("permDenied", false)) return false
        return missing.none { act.shouldShowRequestPermissionRationale(it) }
    }

    /** The permission's name as Android's settings show it: Nearby devices on 12+, Location on 6 to 11. */
    fun permissionName(): String = if (Build.VERSION.SDK_INT >= 31) "Nearby devices" else "Location"

    /** Why the app asks, in the words of the dialog the user is about to see. */
    fun permissionWhy(): String = if (Build.VERSION.SDK_INT >= 31)
        "To find and connect to a Bluetooth adapter, the app needs the Nearby devices permission."
    else "To find Bluetooth adapters, Android 11 and older need the Location permission. The app never reads or stores your location."

    /** What to do once Android stops asking. */
    fun permissionBlockedText(): String =
        "Android won't ask again. Open app settings, tap Permissions, then ${permissionName()}, and choose Allow."

    /** Opens this app's page in Android settings, where permissions are switched on. */
    fun openAppSettings(act: Activity) {
        try {
            act.startActivity(android.content.Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                android.net.Uri.fromParts("package", act.packageName, null)))
        } catch (_: Exception) { }
    }

    /** Bluetooth on this device: null if it has none. */
    fun bluetoothOn(): Boolean? = try { android.bluetooth.BluetoothAdapter.getDefaultAdapter()?.isEnabled } catch (_: Exception) { false }

    /**
     * Android 6 to 11 return no Bluetooth LE scan results while the system Location switch is off, even with the
     * permission given. True when that is the case now.
     */
    fun locationOffBlocksScan(ctx: Context): Boolean {
        if (Build.VERSION.SDK_INT < 23 || Build.VERSION.SDK_INT >= 31) return false
        return try {
            if (Build.VERSION.SDK_INT >= 28) {
                val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as android.location.LocationManager
                lm.isLocationEnabled.not()
            } else {
                @Suppress("DEPRECATION")
                android.provider.Settings.Secure.getInt(ctx.contentResolver, android.provider.Settings.Secure.LOCATION_MODE,
                    android.provider.Settings.Secure.LOCATION_MODE_OFF) == android.provider.Settings.Secure.LOCATION_MODE_OFF
            }
        } catch (_: Exception) { false }
    }

    const val REQUEST = 1
}
