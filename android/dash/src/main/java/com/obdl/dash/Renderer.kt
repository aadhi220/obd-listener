package com.obdl.dash

import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import com.obdl.obd.Channel
import com.obdl.obd.Channels
import com.obdl.obd.Vehicle
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

/**
 * Port of obddash/static/widgets.js. Same widgets, same props, same geometry, so a layout looks the same on the
 * PC and the head unit. Paint/Path/RectF objects are reused (no per-frame allocation churn on a slow CPU).
 */
object Renderer {
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val txt = Paint(Paint.ANTI_ALIAS_FLAG)
    private val bold = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    private val rect = RectF()
    private val path = Path()
    private val dash = DashPathEffect(floatArrayOf(4f, 4f), 0f)
    private const val DEG = (180.0 / Math.PI).toFloat()

    enum class A { LEFT, CENTER, RIGHT }
    enum class B { MIDDLE, TOP, BOTTOM }

    private fun text(c: Canvas, s: String, x: Float, y: Float, size: Float, color: Int, a: A = A.CENTER, heavy: Boolean = true, b: B = B.MIDDLE): Float {
        txt.textSize = max(6f, size); txt.color = color; txt.typeface = if (heavy) bold else Typeface.DEFAULT
        txt.textAlign = when (a) { A.LEFT -> Paint.Align.LEFT; A.CENTER -> Paint.Align.CENTER; A.RIGHT -> Paint.Align.RIGHT }
        val fm = txt.fontMetrics
        val yy = when (b) { B.MIDDLE -> y - (fm.ascent + fm.descent) / 2; B.TOP -> y - fm.ascent; B.BOTTOM -> y - fm.descent }
        c.drawText(s, x, yy, txt)
        return txt.measureText(s)
    }

    /** The note for an empty channel whose car numbers (gears, engine size) are not set, or null. */
    private fun note(id: String, v: Any?): String? = if (v == null) Vehicle.current.missingNote(id) else null

    /**
     * A muted note no wider than [maxW]: one line, scaled down to fit; on a narrow widget it breaks before " in "
     * so the two halves can stay larger.
     */
    private fun fitNote(c: Canvas, s: String, x: Float, y: Float, maxSize: Float, maxW: Float, color: Int, a: A = A.CENTER) {
        fun fit(t: String): Float {
            txt.textSize = maxSize; txt.typeface = Typeface.DEFAULT
            val tw = txt.measureText(t)
            return if (tw <= maxW || tw <= 0f) maxSize else maxSize * maxW / tw
        }
        val one = fit(s)
        val cut = s.indexOf(" in ")
        if (one < maxSize * 0.6f && cut > 0) {
            val l1 = s.substring(0, cut); val l2 = s.substring(cut + 1)
            val two = min(fit(l1), fit(l2))
            if (two > one) {
                text(c, l1, x, y - two * 0.6f, two, color, a, false)
                text(c, l2, x, y + two * 0.6f, two, color, a, false)
                return
            }
        }
        text(c, s, x, y, one, color, a, false)
    }

    private fun panel(c: Canvas, w: Float, h: Float, T: Theme, wd: Widget) {
        if (!wd.bool("panel", true)) return
        fill.color = T.panel; rect.set(1f, 1f, w - 1, h - 1)
        val r = min(14f, w / 12); c.drawRoundRect(rect, r, r, fill)
    }

    private fun color(s: String, def: Int) = if (s.startsWith("#")) try { android.graphics.Color.parseColor(s) } catch (_: Exception) { def } else def
    private fun lim(wd: Widget, ch: Channel?, k: String) = wd.num(k) ?: if (k == "min") ch?.min ?: 0.0 else ch?.max ?: 100.0

    fun zone(wd: Widget, v: Any?, T: Theme): Int {
        val x = v as? Double ?: return T.ink
        fun ge(k: String) = wd.num(k)?.let { x >= it } ?: false
        fun le(k: String) = wd.num(k)?.let { x <= it } ?: false
        return when { ge("alarmHigh") || le("alarmLow") -> T.alarm; ge("warnHigh") || le("warnLow") -> T.warn; else -> color(wd.str("color"), T.ink) }
    }

    fun fmt(v: Any?, wd: Widget?, ch: Channel?): String = when (v) {
        null -> "–"
        is Boolean -> if (v) "ON" else "OFF"
        is Double -> "%.${wd?.num("decimals")?.toInt() ?: ch?.decimals ?: 0}f".format(v)
        else -> v.toString()
    }

    fun draw(c: Canvas, wd: Widget, T: Theme, now: Double) {
        val w = wd.w; val h = wd.h
        when (wd.type) {
            "dial" -> dial(c, w, h, wd, T)
            "bar" -> bar(c, w, h, wd, T)
            "number" -> number(c, w, h, wd, T)
            "chart" -> chart(c, w, h, wd, T, now)
            "lamp" -> lamp(c, w, h, wd, T, now)
            "text" -> textWidget(c, w, h, wd, T)
            "dtc" -> dtc(c, w, h, wd, T)
            else -> { panel(c, w, h, T, wd); text(c, "?" + wd.type, w / 2, h / 2, 14f, T.alarm) }
        }
    }

    private fun dial(c: Canvas, w: Float, h: Float, wd: Widget, T: Theme) {
        val ch = Channels.BY_ID[wd.channel]; val v = Store.values[wd.channel]
        panel(c, w, h, T, wd)
        val mn = lim(wd, ch, "min"); val mx = lim(wd, ch, "max")
        val r = min(w, h) * 0.42f; val cx = w / 2; val cy = h / 2 + r * 0.08f
        val sw = ((wd.num("sweep") ?: 240.0) * Math.PI / 180).toFloat(); val a0 = (Math.PI / 2 + (2 * Math.PI - sw) / 2).toFloat()
        fun ang(x: Double) = a0 + sw * ((x - mn) / (if (mx - mn == 0.0) 1.0 else mx - mn)).coerceIn(0.0, 1.0).toFloat()
        val lw = r * 0.09f
        fun arc(rr: Float, from: Float, to: Float, col: Int, width: Float, round: Boolean = false) {
            stroke.color = col; stroke.strokeWidth = width; stroke.strokeCap = if (round) Paint.Cap.ROUND else Paint.Cap.BUTT
            rect.set(cx - rr, cy - rr, cx + rr, cy + rr); c.drawArc(rect, from * DEG, (to - from) * DEG, false, stroke)
        }
        arc(r, a0, a0 + sw, T.line, lw)
        fun band(f: Double?, t: Double?, col: Int) { if (f != null && t != null) arc(r + lw * 0.27f, ang(f), ang(t), col, lw * 0.45f) }
        band(wd.num("warnHigh"), wd.num("alarmHigh") ?: mx, T.warn); band(wd.num("alarmHigh"), mx, T.alarm)
        band(mn, wd.num("alarmLow"), T.alarm); band(wd.num("alarmLow") ?: mn, wd.num("warnLow"), T.warn)
        val raw = (mx - mn) / max(1.0, (wd.num("ticks") ?: 7.0) - 1); val mag = 10.0.pow(floor(log10(raw)))
        val step = listOf(1.0, 2.0, 2.5, 5.0, 10.0).map { it * mag }.firstOrNull { it >= raw * 0.95 } ?: raw
        var x = ceil(mn / step) * step
        stroke.strokeCap = Paint.Cap.BUTT
        while (x <= mx + step * 1e-6) {
            val a = ang(x); val co = cos(a); val si = sin(a)
            stroke.color = T.muted; stroke.strokeWidth = max(1f, r * 0.015f)
            c.drawLine(cx + co * (r - lw * 0.6f), cy + si * (r - lw * 0.6f), cx + co * (r - lw * 1.3f), cy + si * (r - lw * 1.3f), stroke)
            val lab = if (abs(mx) >= 1000) trimNum(x / 1000) else if (step < 1) trimNum(x) else Math.round(x).toString()
            text(c, lab, cx + co * (r - lw * 2.3f), cy + si * (r - lw * 2.3f), r * 0.11f, T.muted, heavy = false)
            x += step
        }
        val z = zone(wd, v, T); val col = if (z == T.ink) color(wd.str("color"), T.accent) else z
        if (v is Double) {
            if (wd.str("style") == "arc") arc(r, a0, ang(v), col, lw)
            else {
                val a = ang(v); stroke.color = col; stroke.strokeWidth = max(2f, r * 0.035f); stroke.strokeCap = Paint.Cap.ROUND
                c.drawLine(cx - cos(a) * r * 0.12f, cy - sin(a) * r * 0.12f, cx + cos(a) * (r - lw * 0.2f), cy + sin(a) * (r - lw * 0.2f), stroke)
                fill.color = col; c.drawCircle(cx, cy, r * 0.06f, fill)
            }
        }
        val nt = note(wd.channel, v)
        if (nt != null) fitNote(c, nt, cx, cy + r * 0.42f, r * 0.16f, r * 1.5f, T.muted)
        else text(c, fmt(v, wd, ch), cx, cy + r * 0.42f, r * 0.3f, zone(wd, v, T))
        val lbl = wd.str("label").ifEmpty { ch?.name ?: wd.channel }; val un = wd.str("unit").ifEmpty { ch?.unit ?: "" }
        text(c, if (un.isNotBlank() && !lbl.equals(un, true)) "$lbl · $un" else lbl, cx, cy + r * 0.72f, r * 0.11f, T.muted, heavy = false)
    }

    private fun trimNum(d: Double): String { val s = "%.2f".format(d).trimEnd('0').trimEnd('.'); return if (s == "-0") "0" else s }

    private fun bar(c: Canvas, w: Float, h: Float, wd: Widget, T: Theme) {
        val ch = Channels.BY_ID[wd.channel]; val v = Store.values[wd.channel]
        panel(c, w, h, T, wd)
        val mn = lim(wd, ch, "min"); val mx = lim(wd, ch, "max")
        val f = ((v as? Double)?.let { (it - mn) / (if (mx - mn == 0.0) 1.0 else mx - mn) } ?: 0.0).coerceIn(0.0, 1.0).toFloat()
        val z = zone(wd, v, T); val col = if (z == T.ink) color(wd.str("color"), T.accent) else z
        val p = min(w, h) * 0.12f
        val label = wd.str("label").ifEmpty { ch?.name ?: wd.channel }; val unit = wd.str("unit").ifEmpty { ch?.unit ?: "" }
        val nt = note(wd.channel, v)
        if (wd.str("orient") == "v") {
            val bx = w * 0.3f; val bw = w * 0.4f; val by = p + h * 0.12f; val bh = h - by - h * 0.2f
            fill.color = T.line; c.drawRect(bx, by, bx + bw, by + bh, fill); fill.color = col; c.drawRect(bx, by + bh * (1 - f), bx + bw, by + bh, fill)
            if (nt != null) fitNote(c, nt, w / 2, p + h * 0.08f, min(w * 0.12f, h * 0.06f), w - 2 * p, T.muted)
            else text(c, "${fmt(v, wd, ch)} $unit", w / 2, p + h * 0.04f, min(w * 0.16f, h * 0.09f), z, b = B.TOP)
            text(c, label, w / 2, h - p, min(w * 0.11f, h * 0.06f), T.muted, heavy = false, b = B.BOTTOM)
        } else {
            val bh = h * 0.22f; val by = h - p - bh
            fill.color = T.line; c.drawRect(p, by, w - p, by + bh, fill); fill.color = col; c.drawRect(p, by, p + (w - 2 * p) * f, by + bh, fill)
            text(c, label, p, p, h * 0.2f, T.muted, A.LEFT, false, B.TOP)
            // the note goes on the empty bar, which is wider than the space beside the label
            if (nt != null) fitNote(c, nt, w / 2, by + bh / 2, bh * 0.6f, w - 4 * p, T.muted)
            else text(c, "${fmt(v, wd, ch)} $unit", w - p, p, h * 0.26f, z, A.RIGHT, true, B.TOP)
        }
    }

    private fun number(c: Canvas, w: Float, h: Float, wd: Widget, T: Theme) {
        val ch = Channels.BY_ID[wd.channel]; val v = Store.values[wd.channel]
        panel(c, w, h, T, wd)
        val left = wd.str("align") == "left"; val x = if (left) w * 0.08f else w / 2; val a = if (left) A.LEFT else A.CENTER
        val s = fmt(v, wd, ch); val size = min(h * 0.5f, (w * 1.6f) / max(3, s.length + 1))
        text(c, wd.str("label").ifEmpty { ch?.name ?: wd.channel }, x, h * 0.2f, min(h * 0.15f, w * 0.09f), T.muted, a, false)
        val nt = note(wd.channel, v)
        if (nt != null) { fitNote(c, nt, x, h * 0.56f, min(h * 0.16f, w * 0.1f), if (left) w * 0.86f else w * 0.88f, T.muted, a); return }
        text(c, s, x, h * 0.56f, size, zone(wd, v, T), a)
        val unit = wd.str("unit").ifEmpty { ch?.unit ?: "" }
        if (unit.isNotEmpty()) text(c, unit, x, h * 0.86f, min(h * 0.13f, w * 0.08f), T.muted, a, false)
    }

    private fun chart(c: Canvas, w: Float, h: Float, wd: Widget, T: Theme, now: Double) {
        val ids = wd.chartChannels; val win = wd.num("window") ?: 60.0
        panel(c, w, h, T, wd)
        val ch0 = ids.firstOrNull()?.let { Channels.BY_ID[it] }
        val ymin = wd.num("ymin") ?: ch0?.min ?: 0.0; val ymax = wd.num("ymax") ?: ch0?.max ?: 1.0
        fun axisLabel(v: Double) = if (abs(ymax - ymin) < 5) "%.2f".format(v) else Math.round(v).toString()
        txt.textSize = h * 0.065f
        val labW = maxOf(txt.measureText(axisLabel(ymin)), txt.measureText(axisLabel(ymax)))
        val p = min(w, h) * 0.06f; val top = h * 0.17f; val bot = h - p * 1.6f; val left = max(p * 2.4f, labW + 8); val right = w - p
        fun Y(v: Double) = (bot - (bot - top) * (v - ymin) / (if (ymax - ymin == 0.0) 1.0 else ymax - ymin)).toFloat()
        fun X(t: Double) = (left + (right - left) * (1 - (now - t) / win)).toFloat()
        stroke.color = T.line; stroke.strokeWidth = 1f; stroke.pathEffect = null
        for (v in doubleArrayOf(ymin, (ymin + ymax) / 2, ymax)) {
            c.drawLine(left, Y(v), right, Y(v), stroke)
            text(c, axisLabel(v), left - 4, Y(v), h * 0.065f, T.muted, A.RIGHT, false)
        }
        wd.num("ref")?.let { stroke.color = T.warn; stroke.pathEffect = dash; c.drawLine(left, Y(it), right, Y(it), stroke); stroke.pathEffect = null }
        val cols = intArrayOf(color(wd.str("color"), T.accent), T.warn, T.ok)
        var lx = left
        val fs = min(h * 0.07f, 18f)
        c.save(); c.clipRect(left, top - 2, right, bot + 2)
        ids.forEachIndexed { k, id ->
            path.reset(); var prevT = -1.0
            Store.hist[id]?.forEachSince(now - win) { t, v ->
                val yy = Y(v.toDouble().coerceIn(ymin, ymax)); val xx = X(t)
                if (prevT < 0 || t - prevT > 3) path.moveTo(xx, yy) else path.lineTo(xx, yy)
                prevT = t
            }
            stroke.color = cols[k]; stroke.strokeWidth = max(1.5f, h * 0.008f); stroke.strokeJoin = Paint.Join.ROUND; stroke.strokeCap = Paint.Cap.ROUND
            c.drawPath(path, stroke)
        }
        c.restore()
        // channels that stay empty until the car's numbers are set say so in the empty plot
        ids.mapNotNull { note(it, Store.values[it]) }.distinct().forEachIndexed { i, nt ->
            fitNote(c, nt, (left + right) / 2, (top + bot) / 2 + i * min(h * 0.09f, 24f), min(h * 0.07f, 18f), right - left - 8, T.muted)
        }
        ids.forEachIndexed { k, id ->
            val ch = Channels.BY_ID[id]
            lx += text(c, "${ch?.name ?: id}: ${fmt(Store.values[id], null, ch)} ${ch?.unit ?: ""}", lx, top * 0.5f, fs, cols[k], A.LEFT) + fs * 1.5f
        }
        val lbl = wd.str("label")
        if (lbl.isNotEmpty()) { txt.textSize = fs; if (right - txt.measureText(lbl) > lx) text(c, lbl, right, top * 0.5f, fs, T.muted, A.RIGHT, false) }
    }

    fun lampLit(wd: Widget, v: Any?): Boolean {
        if (v == null) return false
        val t = wd.str("threshold"); val tv = t.toDoubleOrNull()
        return when (wd.str("op", "truthy")) {
            ">" -> v is Double && tv != null && v > tv; "<" -> v is Double && tv != null && v < tv
            ">=" -> v is Double && tv != null && v >= tv; "<=" -> v is Double && tv != null && v <= tv
            "==" -> if (v is Double) v == tv else v.toString() == t
            "!=" -> if (v is Double) v != tv else v.toString() != t
            else -> when (v) { is Boolean -> v; is Double -> v != 0.0; else -> v.toString().isNotEmpty() && v != "off" }
        }
    }

    private fun lamp(c: Canvas, w: Float, h: Float, wd: Widget, T: Theme, now: Double) {
        val on = lampLit(wd, Store.values[wd.channel])
        val blinkOff = wd.bool("blink", false) && on && (floor(now * 2).toLong() % 2 == 1L)
        panel(c, w, h, T, wd)
        val r = min(h * 0.28f, w * 0.14f)
        fill.color = if (on && !blinkOff) color(wd.str("onColor"), T.alarm) else T.line
        c.drawCircle(h * 0.5f, h / 2, r, fill)
        text(c, wd.str("label").ifEmpty { wd.channel }, h * 0.5f + r * 1.8f, h / 2, min(h * 0.28f, w * 0.1f), if (on) T.ink else T.muted, A.LEFT, on)
    }

    private fun textWidget(c: Canvas, w: Float, h: Float, wd: Widget, T: Theme) {
        panel(c, w, h, T, wd)
        val s = Regex("\\{(\\w+)\\}").replace(wd.str("text")) { m -> fmt(Store.values[m.groupValues[1]], null, Channels.BY_ID[m.groupValues[1]]) }
        val al = when (wd.str("align")) { "center" -> A.CENTER; "right" -> A.RIGHT; else -> A.LEFT }
        val x = when (al) { A.CENTER -> w / 2; A.RIGHT -> w - 8; else -> 8f }
        text(c, s, x, h / 2, h * (wd.num("size") ?: 0.5).toFloat(), color(wd.str("color"), T.ink), al)
    }

    private fun dtc(c: Canvas, w: Float, h: Float, wd: Widget, T: Theme) {
        panel(c, w, h, T, wd)
        text(c, wd.str("label").ifEmpty { "Trouble codes" }, 12f, h * 0.16f, h * 0.12f, T.muted, A.LEFT, false)
        val err = Store.dtcError; val d = Store.dtc
        when {
            err != null -> text(c, err, 12f, h * 0.5f, h * 0.1f, T.warn, A.LEFT, false)
            d == null -> text(c, "tap here to read", 12f, h * 0.5f, h * 0.1f, T.muted, A.LEFT, false)
            d.isEmpty -> text(c, "No codes", 12f, h * 0.5f, h * 0.18f, T.ok, A.LEFT)
            else -> (d.stored.map { it to "stored" } + d.pending.map { it to "pending" } + d.permanent.filter { it !in d.stored }
                .map { it to "permanent" }).take(4).forEachIndexed { i, (code, kind) ->
                val y = h * (0.42f + i * 0.17f)
                text(c, code, 12f, y, h * 0.15f, if (kind == "stored") T.alarm else T.warn, A.LEFT)
                text(c, kind, w * 0.45f, y, h * 0.1f, T.muted, A.LEFT, false)
            }
        }
    }
}
