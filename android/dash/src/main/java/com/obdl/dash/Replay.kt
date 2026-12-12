package com.obdl.dash

import com.obdl.obd.Channels
import java.io.File
import java.text.SimpleDateFormat
import java.util.Locale

/**
 * A recorded drive ("time,channel,value" CSV from Recorder or the PC dashboard), held as primitive arrays so a
 * long drive stays small on a 1 GB head unit.
 */
class ReplayData private constructor(
    val name: String,
    val t0: Double,                 // Unix seconds of the first value
    val dur: Double,
    val time: DoubleArray,          // seconds from t0, sorted
    val chan: IntArray,             // index into channels
    val num: DoubleArray,           // numeric value (NaN for text)
    val text: Map<Int, String>,     // event index -> text value
    val channels: List<String>,
    val marks: List<Double>,        // seconds from t0
) {
    val size get() = time.size

    fun value(i: Int): Any = text[i] ?: num[i]

    /** Index of the first event with time > t. */
    fun after(t: Double): Int {
        var lo = 0; var hi = time.size
        while (lo < hi) { val m = (lo + hi) ushr 1; if (time[m] <= t) lo = m + 1 else hi = m }
        return lo
    }

    /** Peak speed and rpm per bucket, for the timeline. Short gaps (slow sampling) are bridged. */
    fun overview(buckets: Int): Pair<FloatArray, FloatArray> {
        val sp = FloatArray(buckets) { Float.NaN }; val rp = FloatArray(buckets) { Float.NaN }
        val si = channels.indexOf("speed"); val ri = channels.indexOf("rpm")
        val span = maxOf(dur, 1e-6)
        for (i in time.indices) {
            val arr = when (chan[i]) { si -> sp; ri -> rp; else -> continue }
            val k = minOf(buckets - 1, (time[i] / span * buckets).toInt())
            val v = num[i].toFloat()
            if (!v.isNaN() && (arr[k].isNaN() || v > arr[k])) arr[k] = v
        }
        val fill = maxOf(1, (15.0 / span * buckets).toInt())
        for (arr in arrayOf(sp, rp)) {
            var last = Float.NaN; var gap = 0
            for (k in arr.indices) {
                if (arr[k].isNaN()) { gap++; if (!last.isNaN() && gap <= fill) arr[k] = last } else { last = arr[k]; gap = 0 }
            }
        }
        return sp to rp
    }

    companion object {
        /** Reads a recording; skips derived channels (recomputed during playback) and unknown ones. */
        fun load(f: File): ReplayData {
            val iso = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS", Locale.US)
            val isoNoMs = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US)
            val ids = HashMap<String, Int>(); val names = ArrayList<String>()
            var t = DoubleArray(4096); var c = IntArray(4096); var v = DoubleArray(4096)
            val text = HashMap<Int, String>()
            var n = 0
            f.bufferedReader().useLines { lines ->
                val it = lines.iterator()
                if (!it.hasNext() || !it.next().startsWith("time,channel,value")) throw IllegalArgumentException("not a drive recording")
                var lastTs = ""; var lastSec = 0.0
                for (line in it) {
                    val a = line.indexOf(','); val b = line.indexOf(',', a + 1)
                    if (a <= 0 || b <= a) continue
                    val ch = line.substring(a + 1, b)
                    val def = Channels.BY_ID[ch]
                    if (ch != "mark" && (def == null || def.pid == null)) continue
                    val ts = line.substring(0, a)
                    if (ts != lastTs) {  // many values share a timestamp: parse each once
                        lastSec = ((try { iso.parse(ts) } catch (_: Exception) { null }
                            ?: try { isoNoMs.parse(ts) } catch (_: Exception) { null })?.time ?: continue) / 1000.0
                        lastTs = ts
                    }
                    val raw = line.substring(b + 1)
                    if (n == t.size) { t = t.copyOf(n * 2); c = c.copyOf(n * 2); v = v.copyOf(n * 2) }
                    t[n] = lastSec
                    c[n] = ids.getOrPut(ch) { names.add(ch); names.size - 1 }
                    val isText = ch == "mark" || def?.kind == "text"
                    val d = if (isText) null else (raw.toDoubleOrNull() ?: continue)  // skip unreadable numbers
                    if (d == null) { v[n] = Double.NaN; text[n] = raw } else v[n] = d
                    n++
                }
            }
            if (n == 0) throw IllegalArgumentException("no data in ${f.name}")
            // sort by time (files are written in order, but merge-safe), then make times relative
            val order = (0 until n).sortedBy { t[it] }
            val t0 = t[order[0]]
            val time = DoubleArray(n) { t[order[it]] - t0 }
            val chan = IntArray(n) { c[order[it]] }
            val num = DoubleArray(n) { v[order[it]] }
            val txt = HashMap<Int, String>()
            val inv = IntArray(n); for (k in 0 until n) inv[order[k]] = k
            for ((old, s) in text) txt[inv[old]] = s
            val markIdx = names.indexOf("mark")
            val marks = if (markIdx < 0) emptyList() else (0 until n).filter { chan[it] == markIdx }.map { time[it] }
            return ReplayData(f.name, t0, time[n - 1], time, chan, num, txt, names, marks)
        }

        /** Recordings on this unit, newest first: waiting to upload and already uploaded. */
        fun list(dir: File): List<File> =
            (dir.listFiles().orEmpty().toList() + File(dir, "uploaded").listFiles().orEmpty().toList())
                .filter { it.isFile && it.name.endsWith(".csv") && it.length() > 100 }
                .sortedByDescending { it.name.removePrefix("drive-") }
    }
}

/**
 * Plays a ReplayData into Store with pause, speed and seek. A seek clears the dashboard and replays the
 * PREROLL seconds before the target instantly, so gauges, charts and derived channels match that moment.
 */
class ReplayPlayer(val data: ReplayData) : Thread("replay") {
    @Volatile var stopFlag = false
    @Volatile var speed = 1.0; private set
    @Volatile var paused = false; private set
    @Volatile var ended = false; private set
    private val lock = Object()
    private var seekTo: Double? = 0.0
    private var anchorPos = 0.0
    private var anchorWall = System.nanoTime()

    fun position(): Double = synchronized(lock) {
        if (paused || ended) anchorPos else minOf(data.dur, anchorPos + (System.nanoTime() - anchorWall) / 1e9 * speed)
    }

    private fun reanchor() { anchorPos = position(); anchorWall = System.nanoTime() }

    fun setSpeed(s: Double) = synchronized(lock) { reanchor(); speed = s.coerceIn(0.1, 20.0) }
    fun togglePause() = synchronized(lock) {
        if (ended) { seekTo = 0.0; paused = false; return@synchronized }
        reanchor(); paused = !paused
    }
    fun seek(pos: Double) = synchronized(lock) { seekTo = pos.coerceIn(0.0, data.dur) }

    override fun run() {
        val myClock = { data.t0 + position() }
        Store.clock = myClock
        Store.state = "replay"; Store.source = data.name; Store.detail = ""
        var i = 0
        try {
            while (!stopFlag) {
                // a live link started from another screen (Trouble codes, adapter setup) wins over the replay
                if (Connection.on) break
                val target = synchronized(lock) { val s = seekTo; seekTo = null; s }
                if (target != null) i = jump(target)
                if (Store.state != "replay") { Store.state = "replay"; Store.source = data.name; Store.detail = "" }
                if (paused || ended) { sleep(50); continue }
                val pos = position()
                while (i < data.size && data.time[i] <= pos) { emit(i); i++ }
                if (i >= data.size) synchronized(lock) { anchorPos = data.dur; ended = true; Store.version++ }
                sleep(20)
            }
        } catch (_: InterruptedException) {
        } finally {
            if (Store.clock === myClock) Store.clock = null
        }
    }

    private fun emit(i: Int) {
        Store.publish(mapOf(data.channels[data.chan[i]] to data.value(i)), data.t0 + data.time[i], live = false)
    }

    private fun jump(pos: Double): Int {
        Store.clear()
        val a = data.after(pos - PREROLL); val b = data.after(pos)
        for (k in a until b) emit(k)
        synchronized(lock) { anchorPos = pos; anchorWall = System.nanoTime(); ended = false }
        Store.version++
        return b
    }

    fun shutdown() { stopFlag = true; interrupt() }

    companion object { const val PREROLL = 120.0 }
}
