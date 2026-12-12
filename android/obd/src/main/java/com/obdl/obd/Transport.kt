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
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import java.io.ByteArrayOutputStream
import java.io.Closeable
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

/**
 * Lets another thread stop a transport that is still opening. A blocking connect() only ends when its socket is
 * closed, so the transport hands the socket it is connecting to [track], and [cancel] closes it.
 */
class OpenGuard {
    @Volatile var cancelled = false
        private set
    @Volatile private var pending: Closeable? = null

    fun track(c: Closeable?) {
        pending = c
        if (cancelled) quietClose(c)
    }

    fun cancel() { cancelled = true; quietClose(pending) }

    /** Throws when [cancel] was called, so an opening transport stops between attempts. */
    fun stopIfCancelled() { if (cancelled) throw IllegalStateException("check stopped") }

    private fun quietClose(c: Closeable?) { try { c?.close() } catch (_: Exception) { } }
}

/**
 * Wi-Fi ELM327 adapters. The adapter's network has no internet, so with mobile data on Android keeps mobile data as
 * the default network and a plain socket would go there. With a [ctx], the socket is bound to the Wi-Fi network.
 */
class TcpTransport(host: String, port: Int, ctx: Context? = null, guard: OpenGuard? = null) : Transport {
    private val sock: Socket
    private val inp: InputStream
    private val out: OutputStream
    private val buf = ByteArrayOutputStream()
    override val name = "tcp:$host:$port"

    init {
        val local = host == "localhost" || host.startsWith("127.")
        var wifiFound = true
        sock = if (ctx != null && !local) openOnWifi(ctx).let { (s, found) -> wifiFound = found; s } else Socket()
        guard?.track(sock)
        guard?.stopIfCancelled()
        try {
            sock.connect(InetSocketAddress(host, port), 5000)
        } catch (e: Exception) {
            try { sock.close() } catch (_: Exception) { }
            guard?.stopIfCancelled()
            // the likeliest reason, said plainly: the phone isn't on any Wi-Fi network
            if (!wifiFound) throw IllegalStateException("not on Wi-Fi: ${e.message ?: e}")
            throw e
        }
        guard?.track(null)
        sock.soTimeout = 20
        sock.tcpNoDelay = true
        inp = sock.getInputStream()
        out = sock.getOutputStream()
    }

    companion object {
        /**
         * An unconnected socket that goes over Wi-Fi when Wi-Fi isn't the default network (an adapter's network has
         * no internet, so the phone keeps mobile data as the default). The flag is false when the phone has no
         * Wi-Fi network at all (the socket then goes over whatever network is the default). Never throws.
         */
        @Suppress("DEPRECATION")
        fun openOnWifi(ctx: Context): Pair<Socket, Boolean> {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return Socket() to true
            // a VPN reports the Wi-Fi under it as its own transport: count only plain Wi-Fi
            fun plainWifi(c: NetworkCapabilities?) = c != null &&
                c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) && !c.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            var sock: Socket? = null
            return try {
                val wifi = cm.allNetworks.firstOrNull { plainWifi(cm.getNetworkCapabilities(it)) } ?: return Socket() to false
                if (Build.VERSION.SDK_INT < 23) {
                    // Network.bindSocket is API 23; on 21-22 the network's own socket factory makes a socket bound to it
                    val defaultIsWifi = cm.activeNetworkInfo?.type == ConnectivityManager.TYPE_WIFI
                    if (!defaultIsWifi) sock = try { wifi.socketFactory.createSocket() } catch (_: Throwable) { null }
                    return (sock ?: Socket()) to true
                }
                sock = Socket()
                val defaultIsWifi = cm.activeNetwork?.let { plainWifi(cm.getNetworkCapabilities(it)) } == true
                if (!defaultIsWifi) wifi.bindSocket(sock)
                sock to true
            } catch (_: Throwable) { (sock ?: Socket()) to true }  // no ACCESS_NETWORK_STATE, or the network just went: connect as before
        }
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
class ClassicTransport(mac: String, private val guard: OpenGuard? = null) : Transport {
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
            // a stopped check ends here instead of trying the next way (each connect can take several seconds)
            if (Thread.currentThread().isInterrupted) guard?.cancel()
            guard?.stopIfCancelled()
            var s: BluetoothSocket? = null
            try { s = make(); guard?.track(s); s.connect(); guard?.track(null); return s } catch (e: Exception) {
                last = e; try { s?.close() } catch (_: Exception) { }
                guard?.stopIfCancelled()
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
    @Volatile private var discoveryRetried = false

    private val cb = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, state: Int) {
            if (state == BluetoothProfile.STATE_CONNECTED) g.discoverServices()
            else if (state == BluetoothProfile.STATE_DISCONNECTED) { failure = "BLE disconnected (status $status)"; ready.countDown() }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                // discovery often fails once right after connecting on older stacks: try once more, then give up
                // with the dropped-link wording (a failed discovery says nothing about the adapter's characteristics)
                if (!discoveryRetried) { discoveryRetried = true; if (try { g.discoverServices() } catch (_: Exception) { false }) return }
                failure = "BLE disconnected (status $status)"; ready.countDown(); return
            }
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
        val ad = BluetoothAdapter.getDefaultAdapter() ?: throw IllegalStateException("no Bluetooth adapter")
        // with Bluetooth off connectGatt fails without a callback: say so now instead of timing out
        if (!ad.isEnabled) throw IllegalStateException("Bluetooth is off")
        val dev: BluetoothDevice = ad.getRemoteDevice(mac.uppercase())
        gatt = if (Build.VERSION.SDK_INT >= 23) dev.connectGatt(ctx, false, cb, BluetoothDevice.TRANSPORT_LE)
        else dev.connectGatt(ctx, false, cb)
        if (gatt == null) throw IllegalStateException("can't start a Bluetooth LE connection. Turn Bluetooth off and on, then try again")
        // close the GATT on any way out (a timeout, or a stopped check interrupting the wait), or it stays open
        // in the background, can still connect, and then holds the adapter
        val inTime = try { ready.await(20, TimeUnit.SECONDS) } catch (e: Throwable) { close(); throw e }
        if (!inTime) { close(); throw IllegalStateException("BLE connect timeout") }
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
