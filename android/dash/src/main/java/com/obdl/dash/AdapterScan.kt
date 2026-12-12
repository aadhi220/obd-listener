package com.obdl.dash

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.os.Handler
import android.os.Looper

/**
 * Finding OBD adapters: the classic and LE devices already paired with this device, and an 8-second Bluetooth LE
 * scan. Scan results and messages arrive on the main thread.
 */
object AdapterScan {
    const val SECONDS = 8

    /** A device the user can pick. [kind] is the Settings source kind: "bt" (classic) or "ble". */
    class Found(val name: String, val address: String, val kind: String)

    /** Paired devices, OBD-looking names first. Classic and dual-mode devices use the classic serial link. */
    @SuppressLint("MissingPermission")
    fun paired(): List<Found> = try {
        BluetoothAdapter.getDefaultAdapter()?.bondedDevices.orEmpty().map { d ->
            Found(d.name ?: "(no name)", d.address, if (d.type == android.bluetooth.BluetoothDevice.DEVICE_TYPE_LE) "ble" else "bt")
        }.sortedByDescending { looksLikeObd(it.name) }
    } catch (_: SecurityException) { emptyList() }

    /** Common names of ELM327 adapters and clones. */
    fun looksLikeObd(name: String) = Regex("obd|elm|v-?link|vgate|icar|konnwei|veepeak|carista|obdlink|scan", RegexOption.IGNORE_CASE).containsMatchIn(name)

    /**
     * Android 7 and newer silently ignore a 6th scan start within 30 s: no error, just no results. The app's
     * recent start times (elapsedRealtime, main thread only), so the next start can wait until it is allowed.
     */
    private val starts = ArrayDeque<Long>()
    private const val MAX_STARTS = 5
    private const val WINDOW_MS = 30_000L

    /** How long the next scan start must wait, in ms (0: it can start now). Drops starts older than the window. */
    internal fun waitBeforeStart(now: Long, times: ArrayDeque<Long> = starts): Long {
        while (times.isNotEmpty() && now - times.first() >= WINDOW_MS) times.removeFirst()
        if (times.size < MAX_STARTS) return 0
        // a little extra, so the system's own count has let go of the oldest start too
        return times.first() + WINDOW_MS - now + 500
    }

    /**
     * Starts the scan, at once or as soon as Android allows another one. Returns a function that ends it early
     * (call it on the main thread); [onDone] runs once either way. A scan must end before connecting: many phones
     * fail a Bluetooth LE connect during a scan.
     */
    @SuppressLint("MissingPermission")
    fun start(onFound: (name: String, address: String, rssi: Int) -> Unit, onMessage: (String) -> Unit, onDone: () -> Unit = {}): () -> Unit {
        val none = {}
        val main = Handler(Looper.getMainLooper())
        val ad = BluetoothAdapter.getDefaultAdapter()
        if (ad == null) { onMessage("This device has no Bluetooth."); onDone(); return none }
        if (!ad.isEnabled) { onMessage("Bluetooth is off. Turn it on to find your adapter."); onDone(); return none }
        // some old head units and tablets have classic Bluetooth only
        val scanner = ad.bluetoothLeScanner ?: run {
            onMessage("This device can't scan for Bluetooth LE adapters. Pair a classic adapter in Bluetooth settings; it then shows in the list.")
            onDone(); return none
        }
        val seen = HashSet<String>()
        var done = false  // read and written on the main thread only
        lateinit var finish: Runnable
        val cb = object : ScanCallback() {
            override fun onScanResult(type: Int, r: ScanResult) {
                val a = r.device.address
                if (!seen.add(a)) return
                val name = r.scanRecord?.deviceName ?: r.device.name ?: "(no name)"
                main.post { if (!done) onFound(name, a, r.rssi) }
            }

            override fun onScanFailed(errorCode: Int) {
                main.post {
                    if (!done) { onMessage("The Bluetooth scan didn't start. Turn Bluetooth off and on, then tap Scan again."); finish.run() }
                }
            }
        }
        finish = Runnable {
            if (!done) { done = true; try { scanner.stopScan(cb) } catch (_: Exception) { }; onDone() }
        }
        val begin = Runnable {
            if (done) return@Runnable
            try {
                if (!ad.isEnabled) { onMessage("Bluetooth is off. Turn it on to find your adapter."); finish.run(); return@Runnable }
                starts.addLast(android.os.SystemClock.elapsedRealtime())
                scanner.startScan(cb)
                onMessage("Scanning $SECONDS s…")
                main.postDelayed(finish, SECONDS * 1000L)
            } catch (_: SecurityException) {
                onMessage("The app needs the ${Connection.permissionName()} permission to scan."); finish.run()
            } catch (_: Exception) {
                // Bluetooth switched off between the wait and the start
                onMessage("The Bluetooth scan didn't start. Turn Bluetooth off and on, then tap Scan again."); finish.run()
            }
        }
        val wait = waitBeforeStart(android.os.SystemClock.elapsedRealtime())
        if (wait > 0) { onMessage("Scanning…"); main.postDelayed(begin, wait) } else begin.run()
        if (done) return none
        return { main.removeCallbacks(begin); main.removeCallbacks(finish); finish.run() }
    }
}
