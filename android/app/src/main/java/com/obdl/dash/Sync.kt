package com.obdl.dash

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Signed sync requests (docs/SYNC_DESIGN.md, "Protocol" and "Security").
 *
 * Every request carries X-Sync-Device (the phone's id), X-Sync-Counter, X-Sync-Nonce and
 * X-Sync-Sig = hex(HMAC-SHA256(key, "OBDSYNC1\n" + METHOD + "\n" + target + "\n" + counter + "\n" + nonce + "\n" +
 * hex(sha256(body)))), where target is the request path with its query exactly as sent.
 */
object SyncAuth {
    fun sha256Hex(b: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(b).hex()
    fun ByteArray.hex() = joinToString("") { "%02x".format(it) }

    fun sign(key: ByteArray, method: String, target: String, counter: Long, nonce: String, bodySha: String): String {
        val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }
        return mac.doFinal("OBDSYNC1\n$method\n$target\n$counter\n$nonce\n$bodySha".toByteArray()).hex()
    }

    /** Constant-time comparison, so timing doesn't reveal how much of a forged signature matched. */
    fun same(a: String, b: String) = MessageDigest.isEqual(a.toByteArray(), b.toByteArray())
}

/**
 * Per-device replay window: the highest counter seen plus a bitmap of the 64 below it (as in IPsec).
 * Accepts each counter once and tolerates parallel requests arriving slightly out of order.
 */
class ReplayWindow(var highest: Long) {
    // restored from a saved counter (app restart): which counters were used is unknown, so all of them count as used
    private var bits = if (highest > 0) -1L else 0L

    /** Checks without recording; call accept() only after the signature verified. */
    fun fresh(c: Long): Boolean {
        if (c <= 0) return false
        if (c > highest) return true
        val d = highest - c
        return d < 64 && (bits and (1L shl d.toInt())) == 0L
    }

    fun accept(c: Long) {
        if (c > highest) {
            val s = c - highest
            bits = if (s >= 64) 0L else bits shl s.toInt()
            bits = bits or 1L; highest = c
        } else bits = bits or (1L shl (highest - c).toInt())
    }
}

/** Finished drive recordings with cached sha256 (hashing 300 MB on every manifest would be slow). */
object DriveIndex {
    private val NAME = Regex("^[A-Za-z0-9_.-]{1,80}\\.csv$")
    private var cache: JSONObject? = null

    private fun cacheFile(ctx: Context) = File(ctx.filesDir, "drive-sha256.json")

    fun files(ctx: Context): List<File> {
        val dir = Recorder.dir(ctx)
        Recorder.expire()
        val current = Recorder.file.takeIf { Recorder.open }
        return (dir.listFiles().orEmpty().toList() + File(dir, "uploaded").listFiles().orEmpty().toList())
            .filter { it.isFile && NAME.matches(it.name) && it != current }
            .sortedBy { it.name }
    }

    fun find(ctx: Context, name: String): File? =
        if (!NAME.matches(name)) null else files(ctx).firstOrNull { it.name == name }

    @Synchronized fun sha256(ctx: Context, f: File): String {
        val c = cache ?: (try { JSONObject(cacheFile(ctx).readText()) } catch (_: Exception) { JSONObject() }).also { cache = it }
        val key = "${f.name}|${f.length()}|${f.lastModified()}"
        c.optString(key).takeIf { it.isNotEmpty() }?.let { return it }
        val md = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { inp -> val buf = ByteArray(64 * 1024); while (true) { val n = inp.read(buf); if (n < 0) break; md.update(buf, 0, n) } }
        val h = md.digest().joinToString("") { "%02x".format(it) }
        // drop entries for files that no longer exist, then save
        val live = files(ctx).map { "${it.name}|${it.length()}|${it.lastModified()}" }.toSet()
        c.keys().asSequence().toList().filter { it !in live && it != key }.forEach { c.remove(it) }
        c.put(key, h)
        try { cacheFile(ctx).writeText(c.toString()) } catch (_: Exception) { }
        return h
    }
}

/**
 * The head unit's sync listener: plain HTTP/1.1 on port 8790, only while the dashboard is open.
 * Endpoints: GET /sync/v1/hello, /sync/v1/manifest, /sync/v1/drives/<name> (Range supported).
 * Unknown devices and bad or replayed signatures all get the same bare 401.
 */
class SyncServer(private val ctx: Context, private val port: Int = Pairing.PORT) {
    @Volatile var running = false; private set
    @Volatile var lastError = ""; private set
    @Volatile var advertised = ""; private set
    val requests = AtomicInteger(0)
    private var server: ServerSocket? = null
    private val pool = Executors.newFixedThreadPool(4)
    private val windows = HashMap<String, ReplayWindow>()
    private var nsd: NsdManager? = null
    private var nsdListener: NsdManager.RegistrationListener? = null

    fun start() {
        if (running) return
        try {
            val s = ServerSocket()
            s.reuseAddress = true
            s.bind(InetSocketAddress(port), 8)
            server = s; running = true; lastError = ""
            Thread({ acceptLoop(s) }, "sync-accept").apply { isDaemon = true }.start()
            advertise()
        } catch (e: Exception) { lastError = "can't listen on port $port: ${e.message}" }
    }

    fun stop() {
        running = false
        try { server?.close() } catch (_: Exception) { }
        server = null
        try { nsdListener?.let { nsd?.unregisterService(it) } } catch (_: Exception) { }
        nsdListener = null; advertised = ""
    }

    fun shutdown() { stop(); pool.shutdownNow() }

    /** mDNS / DNS-SD: _obdsync._tcp with TXT id and v, so the phone can find this unit on its hotspot. */
    private fun advertise() {
        val s = Settings.get(ctx)
        val info = NsdServiceInfo().apply {
            serviceName = s.deviceName; serviceType = "_obdsync._tcp"; setPort(this@SyncServer.port)  // not NsdServiceInfo.port
            if (Build.VERSION.SDK_INT >= 21) { setAttribute("id", s.deviceId); setAttribute("v", Pairing.PROTOCOL.toString()) }
        }
        val l = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(i: NsdServiceInfo) { advertised = i.serviceName }
            override fun onRegistrationFailed(i: NsdServiceInfo, code: Int) { advertised = ""; lastError = "mDNS registration failed ($code)" }
            override fun onServiceUnregistered(i: NsdServiceInfo) { advertised = "" }
            override fun onUnregistrationFailed(i: NsdServiceInfo, code: Int) { }
        }
        try {
            nsd = ctx.getSystemService(Context.NSD_SERVICE) as NsdManager
            nsd?.registerService(info, NsdManager.PROTOCOL_DNS_SD, l); nsdListener = l
        } catch (e: Exception) { lastError = "mDNS unavailable: ${e.message}" }
    }

    private fun acceptLoop(s: ServerSocket) {
        while (running) {
            val c = try { s.accept() } catch (_: Exception) { break }
            try { pool.execute { handle(c) } } catch (_: Exception) { try { c.close() } catch (_: Exception) { } }
        }
    }

    // ------------------------------------------------------------------ HTTP
    private class Req(val method: String, val target: String, val headers: Map<String, String>, val body: ByteArray) {
        val path get() = target.substringBefore('?')
        fun h(k: String) = headers[k.lowercase()]
    }

    private fun readLine(inp: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = inp.read()
            if (b < 0) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) return sb.toString().trimEnd('\r')
            if (sb.length > 8192) throw IllegalStateException("header line too long")
            sb.append(b.toChar())
        }
    }

    private fun parse(inp: InputStream): Req? {
        val line = readLine(inp) ?: return null
        val parts = line.split(' ')
        if (parts.size < 3) return null
        val headers = HashMap<String, String>()
        var count = 0
        while (true) {
            val h = readLine(inp) ?: return null
            if (h.isEmpty()) break
            if (++count > 64) return null
            val i = h.indexOf(':'); if (i > 0) headers[h.substring(0, i).trim().lowercase()] = h.substring(i + 1).trim()
        }
        val n = headers["content-length"]?.toIntOrNull() ?: 0
        if (n < 0 || n > MAX_BODY) return null
        val body = ByteArray(n); var got = 0
        while (got < n) { val r = inp.read(body, got, n - got); if (r < 0) return null; got += r }
        return Req(parts[0], parts[1], headers, body)
    }

    private fun respond(out: OutputStream, code: Int, body: ByteArray, type: String = "application/json",
                        extra: Map<String, String> = emptyMap()) {
        val reason = when (code) { 200 -> "OK"; 206 -> "Partial Content"; 400 -> "Bad Request"; 401 -> "Unauthorized"
            404 -> "Not Found"; 405 -> "Method Not Allowed"; 416 -> "Range Not Satisfiable"; else -> "Error" }
        val sb = StringBuilder("HTTP/1.1 $code $reason\r\nContent-Type: $type\r\nContent-Length: ${body.size}\r\n")
        extra.forEach { (k, v) -> sb.append("$k: $v\r\n") }
        sb.append("Connection: close\r\nCache-Control: no-store\r\n\r\n")
        out.write(sb.toString().toByteArray()); out.write(body); out.flush()
    }

    private fun json(out: OutputStream, code: Int, o: Any) = respond(out, code, o.toString().toByteArray())

    private fun handle(sock: Socket) {
        sock.use { s ->
            try {
                s.soTimeout = 15000
                val inp = BufferedInputStream(s.getInputStream()); val out = s.getOutputStream()
                val req = parse(inp) ?: return json(out, 400, JSONObject().put("error", "bad request"))
                requests.incrementAndGet()
                val peer = authenticate(req, s) ?: return json(out, 401, JSONObject().put("error", "unauthorized"))
                route(req, peer, out)
            } catch (_: Exception) { } finally { gracefulClose(s) }
        }
    }

    /** Stop sending and let the phone close first, so the end of a response is never cut off by a hang-up. */
    private fun gracefulClose(s: Socket) {
        try {
            s.getOutputStream().flush()
            s.shutdownOutput()
            s.soTimeout = 3000
            val inp = s.getInputStream(); val buf = ByteArray(1024)
            while (inp.read(buf) >= 0) { }
        } catch (_: Exception) { }
    }

    // ------------------------------------------------------------------ auth
    /** Returns the paired phone, binding the pending pairing key on its first valid request. Null = 401. */
    private fun authenticate(r: Req, sock: Socket): Pairing.Peer? {
        val dev = r.h("x-sync-device")?.lowercase() ?: return null
        val counter = r.h("x-sync-counter")?.toLongOrNull() ?: return null
        val nonce = r.h("x-sync-nonce") ?: return null
        val sig = r.h("x-sync-sig")?.lowercase() ?: return null
        if (!Regex("^[0-9a-f]{32}$").matches(dev) || !Regex("^[0-9a-f]{16,64}$").matches(nonce)) return null
        val bodySha = SyncAuth.sha256Hex(r.body)
        fun ok(key: String) = SyncAuth.same(SyncAuth.sign(Pairing.keyBytes(key), r.method, r.target, counter, nonce, bodySha), sig)
        val ip = (sock.inetAddress?.hostAddress ?: "")
        synchronized(windows) {
            var peer = Pairing.peers(ctx, Pairing.PHONES).firstOrNull { it.id == dev }
            if (peer == null || !ok(peer.key)) {
                // trust on first use: a phone may claim the pending key from the last pairing QR. This also
                // covers a paired phone that scanned a new code (its old key is replaced).
                val pend = Pairing.pending(ctx) ?: return null
                if (!ok(pend.key)) return null
                val name = r.h("x-sync-name")?.let { try { URLDecoder.decode(it, "UTF-8") } catch (_: Exception) { null } }
                    ?.filter { !it.isISOControl() }?.trim()?.take(40)?.ifEmpty { null } ?: peer?.name ?: "Phone ${dev.take(6)}"
                peer = Pairing.Peer(dev, name, pend.key, Pairing.PORT, System.currentTimeMillis())
                Pairing.cancelPending(ctx, durable = true)
                windows[dev] = ReplayWindow(0)
            }
            val w = windows.getOrPut(dev) { ReplayWindow(peer.counter) }
            if (!w.fresh(counter)) return null
            w.accept(counter)
            val updated = peer.copy(counter = w.highest, lastIp = ip, lastSeen = System.currentTimeMillis())
            Pairing.addPeer(ctx, Pairing.PHONES, updated, durable = true)
            return updated
        }
    }

    // ------------------------------------------------------------------ endpoints
    private fun route(r: Req, peer: Pairing.Peer, out: OutputStream) {
        if (r.method != "GET") return json(out, 405, JSONObject().put("error", "method not allowed"))
        val s = Settings.get(ctx)
        when {
            r.path == "/sync/v1/hello" -> {
                val free = try { Recorder.dir(ctx).usableSpace } catch (_: Exception) { -1L }
                json(out, 200, JSONObject().put("id", s.deviceId).put("name", s.deviceName).put("role", "headunit")
                    .put("protocol", Pairing.PROTOCOL).put("app", BuildConfigInfo.version(ctx)).put("free", free)
                    .put("you", JSONObject().put("id", peer.id).put("name", peer.name)))
            }
            r.path == "/sync/v1/manifest" -> {
                val drives = JSONArray()
                for (f in DriveIndex.files(ctx)) drives.put(JSONObject().put("id", "${s.deviceId}/${f.name}")
                    .put("name", f.name).put("size", f.length()).put("sha256", DriveIndex.sha256(ctx, f))
                    .put("uploaded", f.parentFile?.name == "uploaded"))
                json(out, 200, JSONObject().put("device", s.deviceId).put("drives", drives)
                    .put("layouts", JSONArray()).put("tombstones", JSONArray()))
            }
            r.path.startsWith("/sync/v1/drives/") -> {
                val name = try { URLDecoder.decode(r.path.removePrefix("/sync/v1/drives/"), "UTF-8") } catch (_: Exception) { "" }
                val f = DriveIndex.find(ctx, name) ?: return json(out, 404, JSONObject().put("error", "no such drive"))
                sendFile(r, f, out)
            }
            else -> json(out, 404, JSONObject().put("error", "not found"))
        }
    }

    /** Whole file or "Range: bytes=N-" (resume). X-Content-SHA256 is always the whole file's hash. */
    private fun sendFile(r: Req, f: File, out: OutputStream) {
        val len = f.length()
        var start = 0L
        r.h("range")?.let { rg ->
            val m = Regex("^bytes=(\\d+)-$").find(rg.trim()) ?: return json(out, 416, JSONObject().put("error", "only bytes=N- ranges"))
            start = m.groupValues[1].toLong()
            if (start > len) return json(out, 416, JSONObject().put("error", "range past end"))
        }
        val sha = DriveIndex.sha256(ctx, f)
        val n = len - start
        val head = StringBuilder(if (start > 0) "HTTP/1.1 206 Partial Content\r\n" else "HTTP/1.1 200 OK\r\n")
        head.append("Content-Type: text/csv\r\nContent-Length: $n\r\nAccept-Ranges: bytes\r\nX-Content-SHA256: $sha\r\n")
        if (start > 0) head.append("Content-Range: bytes $start-${len - 1}/$len\r\n")
        head.append("Connection: close\r\nCache-Control: no-store\r\n\r\n")
        out.write(head.toString().toByteArray())
        RandomAccessFile(f, "r").use { raf ->
            raf.seek(start)
            val buf = ByteArray(64 * 1024); var left = n
            while (left > 0) { val k = raf.read(buf, 0, minOf(buf.size.toLong(), left).toInt()); if (k < 0) break; out.write(buf, 0, k); left -= k }
        }
        out.flush()
    }

    companion object {
        const val MAX_BODY = 64 * 1024  // no uploads to the head unit yet (layouts come in milestone 5)

        /** This device's IPv4 addresses, for the settings screen. */
        fun addresses(): List<String> = try {
            NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback }
                .flatMap { it.inetAddresses.toList() }.filterIsInstance<Inet4Address>().map { it.hostAddress ?: "" }
                .filter { it.isNotEmpty() }
        } catch (_: Exception) { emptyList() }
    }
}

object BuildConfigInfo {
    fun version(ctx: Context): String = try {
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "?"
    } catch (_: Exception) { "?" }
}
