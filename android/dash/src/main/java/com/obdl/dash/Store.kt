package com.obdl.dash

import com.obdl.obd.Channels
import java.util.concurrent.ConcurrentHashMap

/** Latest values + compact numeric history (primitive ring buffers: cheap on a 1 GB head unit). */
object Store {
    class Hist(cap: Int = 3000) {
        val t = DoubleArray(cap); val v = FloatArray(cap); var start = 0; var n = 0
        @Synchronized fun add(tt: Double, vv: Double) {
            val i = (start + n) % t.size
            t[i] = tt; v[i] = vv.toFloat()
            if (n < t.size) n++ else start = (start + 1) % t.size
        }
        /** Calls f(t, v) for samples newer than since (oldest first). */
        @Synchronized fun forEachSince(since: Double, f: (Double, Float) -> Unit) {
            var k = 0
            while (k < n && t[(start + k) % t.size] < since) k++
            if (k > 0) k--  // one point before the window so lines start at the edge
            while (k < n) { val i = (start + k) % t.size; f(t[i], v[i]); k++ }
        }
    }

    val values = ConcurrentHashMap<String, Any>()
    val hist = ConcurrentHashMap<String, Hist>()
    @Volatile var version = 0L
    @Volatile var state = "starting"
    @Volatile var detail = ""
    @Volatile var source = ""
    @Volatile var valuesPerSec = 0.0
    /** The last code reading (stored, pending, permanent, freeze frame), or null before the first. */
    @Volatile var dtc: com.obdl.obd.DtcReport? = null
    @Volatile var dtcError: String? = null
    /** channel id -> wanted Hz, set by the view for the visible page. */
    @Volatile var wanted: Map<String, Double> = emptyMap()
    /** channel id -> wanted Hz, for a part of the build that shows values outside the app's own screens. */
    @Volatile var shared: Map<String, Double> = emptyMap()

    /** During a replay, the recording's clock (so charts show the recorded time window at any speed). */
    @Volatile var clock: (() -> Double)? = null

    fun now() = clock?.invoke() ?: (System.currentTimeMillis() / 1000.0)

    /** live = false for replayed values: those must never be written into a new recording. */
    fun publish(raw: Map<String, Any?>, t: Double = now(), live: Boolean = true) {
        val changed = HashSet<String>()
        for ((k, v) in raw) if (v != null) { values[k] = v; changed.add(k); record(k, v, t) }
        if (changed.isEmpty()) return
        if (live) Recorder.onValues(raw, t)
        for ((k, v) in Channels.derive(values, changed, t)) { values[k] = v; record(k, v, t) }
        version++
    }

    private fun record(k: String, v: Any, t: Double) {
        val d = when (v) { is Double -> v; is Boolean -> if (v) 1.0 else 0.0; else -> return }
        hist.getOrPut(k) { Hist() }.add(t, d)
    }

    fun clear() { values.clear(); hist.clear(); Channels.resetDerived(); version++ }
}
