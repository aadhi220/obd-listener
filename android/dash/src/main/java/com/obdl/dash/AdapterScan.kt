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

    @SuppressLint("MissingPermission")
    fun start(onFound: (name: String, address: String, rssi: Int) -> Unit, onMessage: (String) -> Unit, onDone: () -> Unit = {}) {
        val main = Handler(Looper.getMainLooper())
        val scanner = BluetoothAdapter.getDefaultAdapter()?.bluetoothLeScanner
        if (scanner == null) { onMessage("Bluetooth is off or unavailable"); onDone(); return }
        val seen = HashSet<String>()
        val cb = object : ScanCallback() {
            override fun onScanResult(type: Int, r: ScanResult) {
                val a = r.device.address
                if (!seen.add(a)) return
                val name = r.scanRecord?.deviceName ?: r.device.name ?: "(no name)"
                main.post { onFound(name, a, r.rssi) }
            }
        }
        try {
            scanner.startScan(cb)
            onMessage("Scanning $SECONDS s…")
            main.postDelayed({ try { scanner.stopScan(cb) } catch (_: Exception) { }; onDone() }, SECONDS * 1000L)
        } catch (e: SecurityException) { onMessage("Bluetooth permission needed: ${e.message}"); onDone() }
    }
}
