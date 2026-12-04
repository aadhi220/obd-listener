package com.obdl.obd

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.os.Build
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Byte pipe to an ELM327. Every reply ends with the '>' prompt. */
interface Transport {
    val name: String
    fun write(data: ByteArray)
    /** Returns (text, gotPrompt). */
    fun readUntilPrompt(timeoutMs: Long): Pair<String, Boolean>
    fun resetInput()
    fun close()
}

/** Wi-Fi ELM327 adapters. */
class TcpTransport(host: String, port: Int) : Transport {
    private val sock = Socket()
    private val inp: InputStream
    private val out: OutputStream
    private val buf = ByteArrayOutputStream()
    override val name = "tcp:$host:$port"

    init {
        sock.connect(InetSocketAddress(host, port), 5000)
        sock.soTimeout = 20
        sock.tcpNoDelay = true
        inp = sock.getInputStream()
        out = sock.getOutputStream()
    }

    override fun write(data: ByteArray) { out.write(data); out.flush() }

    override fun readUntilPrompt(timeoutMs: Long): Pair<String, Boolean> {
        val end = System.currentTimeMillis() + timeoutMs
        val tmp = ByteArray(1024)
        while (System.currentTimeMillis() < end) {
            val b = buf.toByteArray()
            val i = b.indexOf('>'.code.toByte())
            if (i >= 0) {
                buf.reset(); buf.write(b, i + 1, b.size - i - 1)
                return String(b, 0, i + 1, Charsets.US_ASCII) to true
            }
            try {
                val n = inp.read(tmp)
                if (n < 0) break
                buf.write(tmp, 0, n)
            } catch (_: SocketTimeoutException) { }
        }
        val s = String(buf.toByteArray(), Charsets.US_ASCII); buf.reset()
        return s to false
    }

    override fun resetInput() {
        buf.reset()
        val tmp = ByteArray(1024)
        try { while (inp.available() > 0 && inp.read(tmp) > 0) { } } catch (_: Exception) { }
    }

    override fun close() { try { sock.close() } catch (_: Exception) { } }
}

/**
 * Classic Bluetooth ELM327 adapters (the common "OBDII" clones): the serial port profile over RFCOMM. The
 * adapter must be paired in Android's Bluetooth settings first. A reader thread fills a buffer, so reads can
 * time out like the other transports.
 */
@SuppressLint("MissingPermission")
class ClassicTransport(mac: String) : Transport {
    override val name = "bt:$mac"
    private val lock = Object()
    private val rx = ByteArrayOutputStream()
    private val sock: BluetoothSocket
    private val out: OutputStream
    @Volatile private var failure: String? = null
    @Volatile private var closed = false

    init {
        val ad = BluetoothAdapter.getDefaultAdapter() ?: throw IllegalStateException("no Bluetooth adapter")
        if (!ad.isEnabled) throw IllegalStateException("Bluetooth is off")
        val dev = ad.getRemoteDevice(mac.uppercase())
        try { ad.cancelDiscovery() } catch (_: Exception) { }  // discovery slows RFCOMM connects down a lot
        sock = open(dev)
        out = sock.outputStream
        val inp = sock.inputStream
        Thread({
            val b = ByteArray(1024)
            try {
                while (true) {
                    val n = inp.read(b)
                    if (n < 0) break
                    synchronized(lock) { rx.write(b, 0, n); lock.notifyAll() }
                }
            } catch (_: Exception) { }
            if (!closed) failure = "Bluetooth connection lost"
            synchronized(lock) { lock.notifyAll() }
        }, "bt-reader").apply { isDaemon = true; start() }
    }

    /** The standard SPP socket, then the insecure one, then channel 1 directly: cheap clones differ. */
    private fun open(dev: BluetoothDevice): BluetoothSocket {
        val ways = listOf<() -> BluetoothSocket>(
            { dev.createRfcommSocketToServiceRecord(SPP) },
            { dev.createInsecureRfcommSocketToServiceRecord(SPP) },
            { dev.javaClass.getMethod("createRfcommSocket", Int::class.javaPrimitiveType).invoke(dev, 1) as BluetoothSocket },
        )
        var last: Exception? = null
        for (make in ways) {
            var s: BluetoothSocket? = null
            try { s = make(); s.connect(); return s } catch (e: Exception) {
                last = e; try { s?.close() } catch (_: Exception) { }
            }
        }
        throw IllegalStateException("can't open the Bluetooth adapter (is it paired and switched on?): ${last?.message ?: last}")
    }

    override fun write(data: ByteArray) {
        failure?.let { throw IllegalStateException(it) }
        out.write(data); out.flush()
    }

    override fun readUntilPrompt(timeoutMs: Long): Pair<String, Boolean> {
        val end = System.currentTimeMillis() + timeoutMs
        synchronized(lock) {
            while (true) {
                val b = rx.toByteArray()
                val i = b.indexOf('>'.code.toByte())
                if (i >= 0) {
                    rx.reset(); rx.write(b, i + 1, b.size - i - 1)
                    return String(b, 0, i + 1, Charsets.US_ASCII) to true
                }
                failure?.let { throw IllegalStateException(it) }
                val left = end - System.currentTimeMillis()
                if (left <= 0) break
                lock.wait(left)
            }
            val s = String(rx.toByteArray(), Charsets.US_ASCII); rx.reset()
            return s to false
        }
    }

    override fun resetInput() { synchronized(lock) { rx.reset() } }

    override fun close() { closed = true; try { sock.close() } catch (_: Exception) { } }

    companion object {
        /** Serial port profile. */
        val SPP: UUID = UUID.fromString("00001101-0000-1000-8000-00805f9b34fb")
    }
}

/** BLE ELM327 clones ("OBDBLE", Vgate, ...): a serial-like notify/write characteristic pair. */
@SuppressLint("MissingPermission")
class BleTransport(ctx: Context, mac: String) : Transport {
    override val name = "ble:$mac"
    private val lock = Object()
    private val rx = ByteArrayOutputStream()
    private var gatt: BluetoothGatt? = null
    private var writeChar: BluetoothGattCharacteristic? = null
    private var writeNoResponse = false
    private val ready = CountDownLatch(1)
    @Volatile private var failure: String? = null
    @Volatile private var writeDone: CountDownLatch? = null

    private val cb = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, state: Int) {
            if (state == BluetoothProfile.STATE_CONNECTED) g.discoverServices()
            else if (state == BluetoothProfile.STATE_DISCONNECTED) { failure = "BLE disconnected (status $status)"; ready.countDown() }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            val pair = pickCharacteristics(g)
            if (pair == null) { failure = "no serial-like characteristic pair"; ready.countDown(); return }
            val (notify, write) = pair
            writeChar = write
            writeNoResponse = write.properties and BluetoothGattCharacteristic.PROPERTY_WRITE == 0
            g.setCharacteristicNotification(notify, true)
            val cccd = notify.getDescriptor(CCCD)
            if (cccd != null) {
                @Suppress("DEPRECATION")
                cccd.value = if (notify.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0)
                    BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE else BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
                @Suppress("DEPRECATION")
                g.writeDescriptor(cccd)
            } else ready.countDown()
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) { ready.countDown() }

        @Deprecated("old API, kept for Android < 13 head units")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            @Suppress("DEPRECATION") val v = c.value ?: return
            synchronized(lock) { rx.write(v, 0, v.size); lock.notifyAll() }
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            writeDone?.countDown()
        }
    }

    init {
        val dev: BluetoothDevice = BluetoothAdapter.getDefaultAdapter()?.getRemoteDevice(mac.uppercase())
            ?: throw IllegalStateException("no Bluetooth adapter")
        gatt = if (Build.VERSION.SDK_INT >= 23) dev.connectGatt(ctx, false, cb, BluetoothDevice.TRANSPORT_LE)
        else dev.connectGatt(ctx, false, cb)
        if (!ready.await(20, TimeUnit.SECONDS)) { close(); throw IllegalStateException("BLE connect timeout") }
        failure?.let { close(); throw IllegalStateException(it) }
    }

    override fun write(data: ByteArray) {
        val g = gatt ?: throw IllegalStateException("not connected")
        val c = writeChar ?: throw IllegalStateException("no write characteristic")
        var i = 0
        while (i < data.size) {
            val chunk = data.copyOfRange(i, minOf(i + 20, data.size))
            val latch = CountDownLatch(1); writeDone = latch
            @Suppress("DEPRECATION")
            c.writeType = if (writeNoResponse) BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE else BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            @Suppress("DEPRECATION")
            c.value = chunk
            @Suppress("DEPRECATION")
            if (!g.writeCharacteristic(c)) throw IllegalStateException("BLE write refused")
            latch.await(1, TimeUnit.SECONDS)
            failure?.let { throw IllegalStateException(it) }
            i += 20
        }
    }

    override fun readUntilPrompt(timeoutMs: Long): Pair<String, Boolean> {
        val end = System.currentTimeMillis() + timeoutMs
        synchronized(lock) {
            while (true) {
                val b = rx.toByteArray()
                val i = b.indexOf('>'.code.toByte())
                if (i >= 0) {
                    rx.reset(); rx.write(b, i + 1, b.size - i - 1)
                    return String(b, 0, i + 1, Charsets.US_ASCII) to true
                }
                val left = end - System.currentTimeMillis()
                if (left <= 0) break
                lock.wait(left)
                failure?.let { throw IllegalStateException(it) }
            }
            val s = String(rx.toByteArray(), Charsets.US_ASCII); rx.reset()
            return s to false
        }
    }

    override fun resetInput() { synchronized(lock) { rx.reset() } }

    override fun close() {
        try { gatt?.disconnect(); gatt?.close() } catch (_: Exception) { }
        gatt = null
    }

    companion object {
        val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        // (service, notify, write) prefixes used by common clones; the real 'OBDBLE' uses FFF0/FFF1/FFF2
        private val KNOWN = listOf(
            Triple("0000fff0", "0000fff1", "0000fff2"), Triple("0000ffe0", "0000ffe1", "0000ffe1"),
            Triple("000018f0", "00002af0", "00002af1"), Triple("e7810a71", "bef8d6c9", "bef8d6c9"))
        private val STANDARD = setOf("00001800", "00001801", "0000180a", "0000180f")

        fun pickCharacteristics(g: BluetoothGatt): Pair<BluetoothGattCharacteristic, BluetoothGattCharacteristic>? {
            val all = g.services.flatMap { it.characteristics }
            val byPrefix = all.associateBy { it.uuid.toString().substring(0, 8) }
            for ((_, n, w) in KNOWN) {
                val nc = byPrefix[n]; val wc = byPrefix[w]
                if (nc != null && wc != null) return nc to wc
            }
            for (s in g.services) {
                if (s.uuid.toString().substring(0, 8) in STANDARD) continue
                val n = s.characteristics.firstOrNull { it.properties and (BluetoothGattCharacteristic.PROPERTY_NOTIFY or BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0 }
                val w = s.characteristics.firstOrNull { it.properties and (BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0 }
                if (n != null && w != null) return n to w
            }
            return null
        }
    }
}
