package com.obdl.dash

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.os.Handler
import android.os.Looper

/** An 8-second Bluetooth LE scan for OBD adapters. Results and messages arrive on the main thread. */
object AdapterScan {
    const val SECONDS = 8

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
