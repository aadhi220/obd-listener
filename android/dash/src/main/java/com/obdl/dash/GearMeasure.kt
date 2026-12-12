package com.obdl.dash

import java.io.File
import java.util.Locale

/**
 * Finds the car's gears (km/h per 1000 rpm) from recorded drives. While a gear is engaged and the clutch is up,
 * speed/rpm stays fixed, so steady stretches pile up around one value per gear. A histogram of those values shows
 * one peak per gear; clutch-in moments and shifts are spread thin and drop out.
 */
object GearMeasure {
    /** One gear: km/h at 1000 rpm and how many steady samples back it. */
    class Gear(val kmhPer1000: Double, val samples: Int)

    /** The gears found, lowest first, and how many drives had steady driving in them. */
    class Result(val gears: List<Gear>, val drives: Int) {
        /** The gears as the Settings field takes them, e.g. "7.4 13.8 20.5". */
        fun text() = gears.joinToString(" ") { String.format(Locale.US, "%.1f", it.kmhPer1000) }
    }

    /** Speed and rpm events of one drive, in time order: [time] seconds, [isRpm] tells which channel [value] is. */
    class Track(val time: DoubleArray, val isRpm: BooleanArray, val value: DoubleArray)

    const val MIN_SPEED = 12.0
    const val MIN_RPM = 1100.0
    const val MAX_RPM = 4500.0
    const val STEADY_S = 3.0
    const val BIN = 0.2
    const val MAX_GEARS = 6
    /** A steady stretch may wander this much (fraction of its mean) and still count as one gear. */
    private const val STEADY_TOL = 0.05
    /** Peaks closer than this (fraction) are one gear. */
    private const val MERGE = 0.08
    /** A speed and an rpm reading this far apart in time are not paired. */
    private const val PAIR_S = 1.5
    /** A gap this long ends a steady stretch. */
    private const val GAP_S = 2.0
    private const val MIN_PEAK = 15
    private const val MIN_TOTAL = 60

    /** Speed and rpm of a loaded drive; null when it has neither. */
    fun track(d: ReplayData): Track? {
        val si = d.channels.indexOf("speed"); val ri = d.channels.indexOf("rpm")
        if (si < 0 || ri < 0) return null
        val idx = (0 until d.size).filter { (d.chan[it] == si || d.chan[it] == ri) && !d.num[it].isNaN() }
        return Track(DoubleArray(idx.size) { d.time[idx[it]] }, BooleanArray(idx.size) { d.chan[idx[it]] == ri },
            DoubleArray(idx.size) { d.num[idx[it]] })
    }

    /** Loads each recording in turn (only one is held at a time) and measures them together. Unreadable files are skipped. */
    fun measureFiles(files: List<File>): Result =
        measure(files.mapNotNull { f -> try { track(ReplayData.load(f)) } catch (_: Exception) { null } })

    /** Steady speed/rpm ratios of one drive: values of r = speed/rpm*1000 from stretches that held for [STEADY_S] or longer. */
    fun steadyRatios(t: Track): DoubleArray {
        val out = ArrayList<Double>()
        var speed = Double.NaN; var speedT = Double.NaN
        var rpm = Double.NaN; var rpmT = Double.NaN
        val run = ArrayList<Double>(); var runStart = 0.0; var runLast = 0.0; var runSum = 0.0
        fun flush() {
            if (run.isNotEmpty() && runLast - runStart >= STEADY_S) out.addAll(run)
            run.clear(); runSum = 0.0
        }
        for (i in t.time.indices) {
            val now = t.time[i]
            if (t.isRpm[i]) { rpm = t.value[i]; rpmT = now } else { speed = t.value[i]; speedT = now }
            if (speed.isNaN() || rpm.isNaN() || Math.abs(speedT - rpmT) > PAIR_S) continue
            val ok = speed > MIN_SPEED && rpm in MIN_RPM..MAX_RPM
            if (!ok) { flush(); continue }
            val r = speed / rpm * 1000.0
            if (run.isNotEmpty()) {
                val mean = runSum / run.size
                if (now - runLast > GAP_S || Math.abs(r - mean) > mean * STEADY_TOL) flush()
            }
            if (run.isEmpty()) runStart = now
            run.add(r); runSum += r; runLast = now
        }
        flush()
        return out.toDoubleArray()
    }

    /** Gears from the steady stretches of all [tracks]. Empty gears when there is too little steady driving. */
    fun measure(tracks: List<Track>): Result {
        val all = ArrayList<Double>(); var drives = 0
        for (t in tracks) {
            val r = steadyRatios(t)
            if (r.isNotEmpty()) { drives++; r.forEach { all.add(it) } }
        }
        return Result(fromRatios(all.toDoubleArray()), drives)
    }

    /** Histogram peaks of [ratios] (0.2 wide bins), merged when within 8 %, up to six, lowest first. */
    fun fromRatios(ratios: DoubleArray): List<Gear> {
        if (ratios.size < MIN_TOTAL) return emptyList()
        val bins = (100.0 / BIN).toInt()
        val h = IntArray(bins)
        for (r in ratios) { val k = (r / BIN).toInt(); if (k in 0 until bins) h[k]++ }
        // light smoothing so a peak split over two bins still reads as one
        val s = IntArray(bins) { (if (it > 0) h[it - 1] else 0) + h[it] + (if (it < bins - 1) h[it + 1] else 0) }
        val need = maxOf(MIN_PEAK, (ratios.size * 0.03).toInt())
        val peaks = ArrayList<Gear>()
        for (k in 0 until bins) {
            val left = if (k > 0) s[k - 1] else 0; val right = if (k < bins - 1) s[k + 1] else 0
            if (s[k] == 0 || s[k] < left || s[k] <= right) continue
            // the gear's value: mean of the samples within half the merge distance of the peak
            val centre = (k + 0.5) * BIN
            var sum = 0.0; var n = 0
            for (r in ratios) if (Math.abs(r - centre) <= centre * MERGE / 2) { sum += r; n++ }
            if (n >= need) peaks.add(Gear(sum / n, n))
        }
        peaks.sortBy { it.kmhPer1000 }
        val merged = ArrayList<Gear>()
        for (p in peaks) {
            val last = merged.lastOrNull()
            if (last != null && p.kmhPer1000 - last.kmhPer1000 < last.kmhPer1000 * MERGE) {
                // keep the stronger peak's value; the samples were largely counted by both
                if (p.samples > last.samples) merged[merged.size - 1] = p
            } else merged.add(p)
        }
        return merged.sortedByDescending { it.samples }.take(MAX_GEARS).sortedBy { it.kmhPer1000 }
    }
}
