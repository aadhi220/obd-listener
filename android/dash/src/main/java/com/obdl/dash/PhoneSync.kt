package com.obdl.dash

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Phone side of sync (docs/SYNC_DESIGN.md, milestone 4): find each paired listener on the current network,
 * then pull drives it has that this phone doesn't, resuming partial downloads and checking sha256.
 *
 * Received drives go to Android/data/com.obdl.dash/files/drives/<listener id>/ (reachable over USB).
 */
object PhoneSync {
    private val rnd = SecureRandom()

    /** Progress per paired listener id, shown on the phone screen. */
    data class Status(val state: String, val detail: String = "", val done: Int = 0, val total: Int = 0,
                      val newDrives: Int = 0, val at: Long = System.currentTimeMillis())

    val status = ConcurrentHashMap<String, Status>()
    @Volatile var running = false; private set
    @Volatile var cancel = false

    class Http(val code: Int, val headers: Map<String, String>, val body: ByteArray)

    // ------------------------------------------------------------------ signed requests
    /** Next counter for this listener, saved to storage before the request goes out (never reused). */
    @Synchronized private fun nextCounter(ctx: Context, id: String): Pair<Pairing.Peer, Long>? {
        val p = Pairing.peers(ctx, Pairing.LISTENERS).firstOrNull { it.id == id } ?: return null
        val c = p.counter + 1
        val upd = p.copy(counter = c)
        Pairing.addPeer(ctx, Pairing.LISTENERS, upd, durable = true)
        return upd to c
    }

    private fun open(ctx: Context, id: String, host: String, port: Int, target: String, range: Long = 0,
                     timeoutMs: Int = 4000, method: String = "GET", body: ByteArray? = null): HttpURLConnection? {
        val (peer, counter) = nextCounter(ctx, id) ?: return null
        val nonce = ByteArray(16).also { rnd.nextBytes(it) }.joinToString("") { "%02x".format(it) }
        val bodySha = SyncAuth.sha256Hex(body ?: ByteArray(0))
        val sig = SyncAuth.sign(Pairing.keyBytes(peer.key), method, target, counter, nonce, bodySha)
        val s = Settings.get(ctx)
        val c = URL("http://$host:$port$target").openConnection() as HttpURLConnection
        c.connectTimeout = timeoutMs; c.readTimeout = 20000; c.useCaches = false
        c.setRequestProperty("X-Sync-Device", s.deviceId)
        c.setRequestProperty("X-Sync-Counter", counter.toString())
        c.setRequestProperty("X-Sync-Nonce", nonce)
        c.setRequestProperty("X-Sync-Sig", sig)
        c.setRequestProperty("X-Sync-Name", URLEncoder.encode(s.deviceName, "UTF-8").replace("+", "%20"))
        c.setRequestProperty("Connection", "close")
        if (range > 0) c.setRequestProperty("Range", "bytes=$range-")
        c.requestMethod = method
        if (body != null) {
            c.doOutput = true
            c.setFixedLengthStreamingMode(body.size)
            c.setRequestProperty("Content-Type", "text/csv")
            c.setRequestProperty("X-Content-SHA256", bodySha)
        }
        return c
    }

    private fun getJson(ctx: Context, id: String, host: String, port: Int, target: String, timeoutMs: Int = 4000): JSONObject? {
        val c = open(ctx, id, host, port, target, timeoutMs = timeoutMs) ?: return null
        return try {
            if (c.responseCode != 200) null else JSONObject(c.inputStream.bufferedReader().readText())
        } catch (_: Exception) { null } finally { c.disconnect() }
    }

    /** True when the device at host answers a hello signed with this listener's key and has its id. */
    private fun isListener(ctx: Context, id: String, host: String, port: Int): Boolean {
        val h = getJson(ctx, id, host, port, "/sync/v1/hello", 1500) ?: return false
        if (h.optString("id") != id) return false
        roles[id] = h.optString("role", "headunit")
        return true
    }

    /** What each listener said it is in its hello: "headunit" (pull drives from it) or "laptop" (push to it). */
    private val roles = ConcurrentHashMap<String, String>()

    // ------------------------------------------------------------------ discovery
    /** mDNS: _obdsync._tcp services with a TXT id, collected for a few seconds. id -> host. */
    private fun mdns(ctx: Context, seconds: Long): Map<String, Pair<String, Int>> {
        val found = ConcurrentHashMap<String, Pair<String, Int>>()
        val nsd = ctx.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return found
        val queue = java.util.concurrent.LinkedBlockingQueue<NsdServiceInfo>()
        val listener = object : NsdManager.DiscoveryListener {
            override fun onServiceFound(i: NsdServiceInfo) { if (i.serviceType.contains("_obdsync._tcp")) queue.offer(i) }
            override fun onServiceLost(i: NsdServiceInfo) { }
            override fun onDiscoveryStarted(t: String) { }
            override fun onDiscoveryStopped(t: String) { }
            override fun onStartDiscoveryFailed(t: String, e: Int) { }
            override fun onStopDiscoveryFailed(t: String, e: Int) { }
        }
        try { nsd.discoverServices("_obdsync._tcp", NsdManager.PROTOCOL_DNS_SD, listener) } catch (_: Exception) { return found }
        val end = System.currentTimeMillis() + seconds * 1000
        try {
            // resolve one service at a time (NsdManager refuses parallel resolves on older Android)
            while (System.currentTimeMillis() < end && !cancel) {
                val svc = queue.poll(200, TimeUnit.MILLISECONDS) ?: continue
                val latch = CountDownLatch(1)
                nsd.resolveService(svc, object : NsdManager.ResolveListener {
                    override fun onResolveFailed(i: NsdServiceInfo, e: Int) { latch.countDown() }
                    override fun onServiceResolved(i: NsdServiceInfo) {
                        val id = i.attributes["id"]?.let { String(it) }
                        val host = i.host?.hostAddress
                        if (id != null && host != null) found[id] = host to i.port
                        latch.countDown()
                    }
                })
                latch.await(3, TimeUnit.SECONDS)
            }
        } finally { try { nsd.stopServiceDiscovery(listener) } catch (_: Exception) { } }
        return found
    }

    /** This phone's local /24 networks (its hotspot and Wi-Fi), excluding mobile data. */
    fun subnets(): List<Pair<String, String>> = try {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback && !it.name.startsWith("rmnet") && !it.name.startsWith("ccmni") }
            .flatMap { ni -> ni.interfaceAddresses.filter { it.address is Inet4Address && it.networkPrefixLength in 20..24 }
                .map { (it.address.hostAddress ?: "") to ni.name } }
            .filter { it.first.isNotEmpty() }
    } catch (_: Exception) { emptyList() }

    /** Hosts on the local /24s with the port open. Android 10+ hides the ARP table, so this is the fallback. */
    private fun probe(ports: Set<Int>): List<Pair<String, Int>> {
        val targets = ArrayList<Pair<String, Int>>()
        for ((ip, _) in subnets()) {
            val base = ip.substringBeforeLast('.')
            for (h in 1..254) { val a = "$base.$h"; if (a != ip) ports.forEach { targets.add(a to it) } }
        }
        val open = java.util.Collections.synchronizedList(ArrayList<Pair<String, Int>>())
        val pool = Executors.newFixedThreadPool(48)
        for (t in targets) pool.execute {
            if (cancel) return@execute
            try { Socket().use { it.connect(InetSocketAddress(t.first, t.second), 350); open.add(t) } } catch (_: Exception) { }
        }
        pool.shutdown(); pool.awaitTermination(20, TimeUnit.SECONDS)
        return open.toList()
    }

    // ------------------------------------------------------------------ sync
    fun drivesDir(ctx: Context, id: String) =
        File(File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "drives"), id).apply { mkdirs() }

    /** Drives received from all listeners: count and bytes. */
    fun held(ctx: Context): Pair<Int, Long> {
        val all = File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "drives").walkTopDown()
            .filter { it.isFile && it.name.endsWith(".csv") }.toList() + ReplayData.list(Recorder.dir(ctx))
        return all.size to all.sumOf { it.length() }
    }

    /** Role a listener gave in its last hello (null until it has been reached once). */
    fun role(id: String): String? = roles[id]

    @Volatile private var rerun = false

    /** Syncs every paired listener (or one). Blocking: call from a background thread. A request that arrives
     *  while a sync runs (say, a device paired meanwhile) is queued: the run goes round once more for all. */
    fun syncAll(ctx: Context, only: String? = null, onChange: () -> Unit) {
        synchronized(this) { if (running) { rerun = true; return }; running = true; cancel = false; rerun = false }
        try {
            var target = only
            do {
                rerun = false
                runOnce(ctx, target, onChange)
                target = null
            } while (rerun && !cancel)
        } finally { running = false; onChange() }
    }

    private fun runOnce(ctx: Context, only: String?, onChange: () -> Unit) {
        run {
            val peers = Pairing.peers(ctx, Pairing.LISTENERS).filter { only == null || it.id == only }
            if (peers.isEmpty()) return
            peers.forEach { status[it.id] = Status("looking") }; onChange()
            val where = HashMap<String, Pair<String, Int>>()
            // 1. the address each listener last answered on
            for (p in peers) if (p.lastIp.isNotEmpty() && isListener(ctx, p.id, p.lastIp, p.port)) where[p.id] = p.lastIp to p.port
            // 2. mDNS
            if (where.size < peers.size && !cancel) {
                val m = mdns(ctx, 4)
                for (p in peers) if (p.id !in where) m[p.id]?.let { (h, port) -> if (isListener(ctx, p.id, h, port)) where[p.id] = h to port }
            }
            // 3. probe the phone's own subnets (its hotspot in the car)
            if (where.size < peers.size && !cancel) {
                peers.filter { it.id !in where }.forEach { status[it.id] = Status("looking", "Searching this Wi-Fi network…") }; onChange()
                val open = probe(peers.filter { it.id !in where }.map { it.port }.toSet())
                for (p in peers) if (p.id !in where) open.filter { it.second == p.port }
                    .firstOrNull { isListener(ctx, p.id, it.first, it.second) }?.let { where[p.id] = it }
            }
            // head units first, so drives collected in this run go on to a laptop in the same run
            for (p in peers.sortedBy { if (roles[it.id] == "laptop") 1 else 0 }) {
                if (cancel) break
                val w = where[p.id]
                if (w == null) {
                    status[p.id] = Status("not found", if (subnets().isEmpty()) "This phone isn't on Wi-Fi or a hotspot. Join the same network as the device, then tap Sync."
                        else "Not on this network. Check the device is on and joined to the same Wi-Fi, then tap Sync. Some hotspots stop devices from seeing each other.")
                    onChange(); continue
                }
                Pairing.peers(ctx, Pairing.LISTENERS).firstOrNull { it.id == p.id }?.let {
                    Pairing.addPeer(ctx, Pairing.LISTENERS, it.copy(lastIp = w.first, lastSeen = System.currentTimeMillis()), durable = true)
                }
                if (roles[p.id] == "laptop") push(ctx, p.id, w.first, w.second, onChange)
                else pull(ctx, p.id, w.first, w.second, onChange)
            }
        }
    }

    // ------------------------------------------------------------------ phone -> laptop
    private fun confirmedFile(ctx: Context) = File(ctx.filesDir, "confirmed-on-laptop.json")

    /** sha256 -> time a laptop confirmed holding the drive (the 14-day cleanup in milestone 7 uses this). */
    @Synchronized fun confirmed(ctx: Context): JSONObject =
        try { JSONObject(confirmedFile(ctx).readText()) } catch (_: Exception) { JSONObject() }

    @Synchronized private fun confirm(ctx: Context, shas: Collection<String>) {
        val c = confirmed(ctx)
        val now = System.currentTimeMillis()
        for (s in shas) if (!c.has(s)) c.put(s, now)
        try { confirmedFile(ctx).writeText(c.toString()) } catch (_: Exception) { }
    }

    /** Drives on this phone with where they came from: collected from a head unit (its id = folder name), or
     *  recorded by the phone's own live dashboard (this phone's id). The drive being recorded is left out. */
    private fun localDrives(ctx: Context): List<Pair<File, String>> {
        val collected = File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "drives").listFiles().orEmpty().filter { it.isDirectory }
            .flatMap { dir -> dir.listFiles().orEmpty().filter { it.isFile && it.name.endsWith(".csv") }.map { it to dir.name } }
        val me = Settings.get(ctx).deviceId
        Recorder.expire()
        val current = Recorder.file.takeIf { Recorder.open }
        val own = ReplayData.list(Recorder.dir(ctx)).filter { it != current }.map { it to me }
        return collected + own
    }

    /** Sends the laptop every drive it doesn't confirm holding (by sha256), smallest first. */
    private fun push(ctx: Context, id: String, host: String, port: Int, onChange: () -> Unit) {
        status[id] = Status("syncing", "Checking which drives the PC already has…"); onChange()
        val man = getJson(ctx, id, host, port, "/sync/v1/manifest", 8000)
        if (man == null) { status[id] = Status("error", "Couldn't read the PC's drive list. Tap Sync to try again."); onChange(); return }
        val arr = man.optJSONArray("drives") ?: org.json.JSONArray()
        val has = (0 until arr.length()).map { arr.getJSONObject(it).getString("sha256") }.toHashSet()
        val local = localDrives(ctx).map { (f, src) -> Triple(f, src, sha256(f)) }
        confirm(ctx, local.filter { it.third in has }.map { it.third })
        val todo = local.filter { it.third !in has }.sortedBy { it.first.length() }
        var done = 0; var failed = ""
        for ((f, src, sha) in todo) {
            if (cancel) break
            status[id] = Status("syncing", "Sending ${f.name}", done, todo.size); onChange()
            val err = upload(ctx, id, host, port, f, src, sha)
            if (err == null) { done++; confirm(ctx, listOf(sha)) } else failed = err
        }
        status[id] = when {
            cancel -> Status("stopped", "$done of ${todo.size} sent. The rest go next time.", done, todo.size, done)
            failed.isNotEmpty() -> Status("error", "$done of ${todo.size} sent. ${failed.replaceFirstChar { it.uppercase() }}.", done, todo.size, done)
            todo.isEmpty() -> Status("done", "Your PC has all ${local.size} drives.")
            else -> Status("done", "$done drive${if (done == 1) "" else "s"} sent.", done, todo.size, done)
        }
        onChange()
    }

    private fun upload(ctx: Context, id: String, host: String, port: Int, f: File, source: String, sha: String): String? {
        val body = try { f.readBytes() } catch (e: Exception) { return "can't read ${f.name}" }
        if (SyncAuth.sha256Hex(body) != sha) return "${f.name} changed while sending"
        val target = "/sync/v1/drives/" + URLEncoder.encode(f.name, "UTF-8") + "?source=" + URLEncoder.encode(source, "UTF-8")
        for (attempt in 1..3) {
            val c = open(ctx, id, host, port, target, timeoutMs = 8000, method = "PUT", body = body) ?: return "not paired"
            try {
                c.outputStream.use { it.write(body) }
                val code = c.responseCode
                val resp = try { JSONObject(c.inputStream.bufferedReader().readText()) } catch (_: Exception) { null }
                if (code == 200 && resp?.optString("sha256") == sha) return null
                if (code in 400..499) return "the PC refused ${f.name} (HTTP $code)"
            } catch (_: Exception) {
                // connection dropped: try again
            } finally { c.disconnect() }
        }
        return "couldn't send ${f.name}"
    }

    private fun pull(ctx: Context, id: String, host: String, port: Int, onChange: () -> Unit) {
        status[id] = Status("syncing", "Checking which drives are new…"); onChange()
        val man = getJson(ctx, id, host, port, "/sync/v1/manifest", 8000)
        if (man == null) { status[id] = Status("error", "Couldn't read the head unit's drive list. Tap Sync to try again."); onChange(); return }
        val dir = drivesDir(ctx, id)
        val drives = man.optJSONArray("drives") ?: org.json.JSONArray()
        val todo = (0 until drives.length()).map { drives.getJSONObject(it) }.filter { d ->
            val f = File(dir, d.getString("name"))
            !(f.exists() && f.length() == d.getLong("size") && sha256(f) == d.getString("sha256"))
        }.sortedBy { it.getLong("size") }  // small first, the largest last
        var done = 0; var failed = ""
        for (d in todo) {
            if (cancel) break
            status[id] = Status("syncing", "Copying ${d.getString("name")}", done, todo.size); onChange()
            val err = download(ctx, id, host, port, dir, d.getString("name"), d.getLong("size"), d.getString("sha256"))
            if (err == null) done++ else failed = err
        }
        status[id] = when {
            cancel -> Status("stopped", "$done of ${todo.size} new drives copied. The rest come next time.", done, todo.size, done)
            failed.isNotEmpty() -> Status("error", "$done of ${todo.size} copied. ${failed.replaceFirstChar { it.uppercase() }}.", done, todo.size, done)
            todo.isEmpty() -> Status("done", "Up to date (${drives.length()} drives).")
            else -> Status("done", "$done new drive${if (done == 1) "" else "s"} copied.", done, todo.size, done)
        }
        onChange()
    }

    /** Downloads to <name>.part, resuming from its length, and keeps it only if the sha256 matches. */
    private fun download(ctx: Context, id: String, host: String, port: Int, dir: File, name: String, size: Long, sha: String): String? {
        val part = File(dir, "$name.part")
        for (attempt in 1..3) {
            if (part.exists() && part.length() > size) part.delete()
            val from = if (part.exists()) part.length() else 0L
            val c = open(ctx, id, host, port, "/sync/v1/drives/" + URLEncoder.encode(name, "UTF-8"), from) ?: return "not paired"
            try {
                val code = c.responseCode
                if (code != 200 && code != 206) { if (code == 416) part.delete(); continue }
                val append = code == 206 && from > 0
                FileOutputStream(part, append).use { out -> c.inputStream.use { it.copyTo(out, 64 * 1024) } }
            } catch (_: Exception) {
                continue  // connection dropped: the next attempt resumes from what arrived
            } finally { c.disconnect() }
            if (part.length() < size) continue
            if (sha256(part) == sha) {
                val f = File(dir, name); f.delete()
                return if (part.renameTo(f)) null else "couldn't save $name"
            }
            part.delete()  // corrupt: start over
        }
        return "couldn't copy $name"
    }

    private fun sha256(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { inp -> val buf = ByteArray(64 * 1024); while (true) { val n = inp.read(buf); if (n < 0) break; md.update(buf, 0, n) } }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}
