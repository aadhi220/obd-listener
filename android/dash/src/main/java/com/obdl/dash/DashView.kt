package com.obdl.dash

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.min

/**
 * Draws the current layout page inside the usable "safe area" (see [SafeArea]). Nothing is drawn outside it,
 * and a touch that starts outside it is ignored. Everything below works in safe-area coordinates.
 */
@SuppressLint("ViewConstructor")
class DashView(ctx: Context, private val onSettings: () -> Unit, private val onDtcTap: () -> Unit) : View(ctx) {
    var layout: Layout? = null
        set(v) { field = v; page = 0; updateWanted(); invalidate() }
    var page = 0
        set(v) { val n = layout?.pages?.size ?: 1; field = ((v % n) + n) % n; updateWanted(); invalidate() }
    var safe = SafeArea.HEAD_UNIT_DEFAULT
        set(v) { field = v.clamped(); invalidate() }

    /** Set while replaying a recorded drive: a timeline bar takes the bottom of the usable area. */
    var replay: ReplayPlayer? = null
        set(v) { field = v; overview = v?.data?.overview(OVERVIEW_BUCKETS); scrub = null; invalidate() }
    var onReplayExit: () -> Unit = {}
    private var overview: Pair<FloatArray, FloatArray>? = null
    private var scrub: Double? = null   // timeline position under the finger while dragging
    private val rbPlay = RectF(); private val rbBack = RectF(); private val rbFwd = RectF(); private val rbMark = RectF()
    private val rbTrack = RectF(); private val rbSpeed = RectF(); private val rbExit = RectF()
    private var downTarget: RectF? = null
    private val clockFmt = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US)

    private var lastVersion = -1L
    private var scale = 1f; private var ox = 0f
    private val gear = RectF()
    private val markPill = RectF()
    private var flashUntil = 0L
    private var flashText = ""
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)

    companion object {
        const val OVERVIEW_BUCKETS = 300
        const val MARK_LEAD = 5.0  // jumping to a MARK starts a little before it, to show the lead-up
    }
    private val ticker = object : Runnable {
        override fun run() {
            val l = layout
            val animated = Recorder.recording || replay != null || System.currentTimeMillis() < flashUntil ||
                (l != null && l.pages[page].widgets.any { it.type == "chart" || (it.type == "lamp" && it.bool("blink", false)) })
            if (Store.version != lastVersion || animated) invalidate()
            postDelayed(this, if (animated) 66L else 100L)  // ~15 fps with charts, 10 fps otherwise
        }
    }

    init { setBackgroundColor(Color.BLACK) }
    override fun onAttachedToWindow() { super.onAttachedToWindow(); post(ticker) }
    override fun onDetachedFromWindow() { removeCallbacks(ticker); super.onDetachedFromWindow() }

    private fun safeX() = width * safe.left
    private fun safeY() = height * safe.top
    private fun safeW() = width * (1 - safe.left - safe.right)
    private fun safeH() = height * (1 - safe.top - safe.bottom)
    private fun barH() = if (replay != null) 64 * resources.displayMetrics.density else 0f
    private fun contentH() = safeH() - barH()

    fun updateWanted() {
        val l = layout ?: return
        val m = HashMap<String, Double>()
        for (w in l.pages[page].widgets) for (id in w.channelsUsed()) m[id] = maxOf(m[id] ?: 0.0, w.rate)
        Store.wanted = m
    }

    override fun onDraw(c: Canvas) {
        lastVersion = Store.version
        val l = layout ?: return
        val sh = contentH()
        val sw = safeW()
        scale = min(sw / l.w, sh / l.h); ox = (sw - l.w * scale) / 2
        c.save(); c.translate(safeX(), safeY()); c.clipRect(0f, 0f, sw, safeH())
        p.color = l.theme.bg; c.drawRect(0f, 0f, sw, safeH(), p)
        val now = Store.now()
        c.save(); c.translate(ox, 0f); c.scale(scale, scale)
        for (w in l.pages[page].widgets) {
            c.save(); c.translate(w.x, w.y); c.clipRect(0f, 0f, w.w, w.h)
            try { Renderer.draw(c, w, l.theme, now) } catch (_: Exception) { }
            c.restore()
        }
        c.restore()
        drawOverlay(c, l, sh)
        replay?.let { drawReplayBar(c, l, it, sh, safeH()) }
        c.restore()
    }

    private fun fmt(s: Double): String {
        val x = s.toLong().coerceAtLeast(0)
        return if (x >= 3600) "%d:%02d:%02d".format(x / 3600, x / 60 % 60, x % 60) else "%d:%02d".format(x / 60, x % 60)
    }

    /** Play/pause, -10 s, +10 s, next MARK, timeline with speed/rpm overview and MARK ticks, time, speed, exit. */
    private fun drawReplayBar(c: Canvas, l: Layout, r: ReplayPlayer, top: Float, bottom: Float) {
        val d = resources.displayMetrics.density
        val th = l.theme
        val sw = safeW()
        p.color = th.panel; c.drawRect(0f, top, sw, bottom, p)
        p.color = th.line; c.drawRect(0f, top, sw, top + 1 * d, p)
        val bh = bottom - top; val pad = 6 * d; val bw = 58 * d
        var x = pad
        fun slot(rect: RectF, w: Float = bw) { rect.set(x, top + pad, x + w, bottom - pad); x += w + pad }
        slot(rbPlay); slot(rbBack); slot(rbFwd)
        if (r.data.marks.isNotEmpty()) slot(rbMark) else rbMark.setEmpty()
        val right = sw - pad
        rbExit.set(right - bw, top + pad, right, bottom - pad)
        rbSpeed.set(rbExit.left - pad - bw, top + pad, rbExit.left - pad, bottom - pad)
        val timeW = 118 * d
        rbTrack.set(x + 4 * d, top + pad, rbSpeed.left - pad - timeW, bottom - pad)

        fun button(rect: RectF, label: String, on: Boolean = false) {
            p.color = if (on) th.accent else Color.argb(255, 27, 34, 48)
            c.drawRoundRect(rect, 10 * d, 10 * d, p)
            p.color = if (on) Color.WHITE else th.ink; p.textSize = 17 * d; p.textAlign = Paint.Align.CENTER; p.isFakeBoldText = true
            c.drawText(label, rect.centerX(), rect.centerY() + 6 * d, p); p.isFakeBoldText = false
        }
        button(rbPlay, if (r.paused || r.ended) "▶" else "❚❚", true)
        button(rbBack, "−10s"); button(rbFwd, "+10s")
        if (!rbMark.isEmpty) button(rbMark, "M ▶")
        button(rbSpeed, if (r.speed < 1) "½×" else "%d×".format(r.speed.toInt()))
        button(rbExit, "✕")

        // timeline
        val dur = maxOf(r.data.dur, 1e-6)
        val tr = rbTrack
        val pos = scrub ?: r.position()
        fun xAt(s: Double) = tr.left + (s / dur * tr.width()).toFloat()
        p.color = th.line; c.drawRoundRect(tr, 6 * d, 6 * d, p)
        overview?.let { (sp, rp) ->
            val n = sp.size; val w = tr.width() / n
            val smax = maxOf(40f, sp.filter { !it.isNaN() }.maxOrNull() ?: 0f)
            val rmax = maxOf(3000f, rp.filter { !it.isNaN() }.maxOrNull() ?: 0f)
            p.color = th.accent; p.alpha = 110
            for (k in 0 until n) if (!sp[k].isNaN()) {
                val h = sp[k] / smax * (tr.height() - 4 * d); c.drawRect(tr.left + k * w, tr.bottom - 2 * d - h, tr.left + (k + 1) * w + 0.5f, tr.bottom - 2 * d, p)
            }
            p.alpha = 255; p.color = th.warn; p.strokeWidth = 1.5f * d
            var px = Float.NaN; var py = 0f
            for (k in 0 until n) {
                if (rp[k].isNaN()) { px = Float.NaN; continue }
                val cx = tr.left + (k + 0.5f) * w; val cy = tr.bottom - 2 * d - rp[k] / rmax * (tr.height() - 4 * d)
                if (!px.isNaN()) c.drawLine(px, py, cx, cy, p)
                px = cx; py = cy
            }
        }
        p.color = th.alarm
        for (m in r.data.marks) { val mx = xAt(m); c.drawRect(mx - 1.5f * d, tr.top, mx + 1.5f * d, tr.bottom, p) }
        p.color = Color.argb(40, 255, 255, 255); c.drawRect(tr.left, tr.top, xAt(pos), tr.bottom, p)
        p.color = th.ink; c.drawRect(xAt(pos) - 1.5f * d, tr.top - 2 * d, xAt(pos) + 1.5f * d, tr.bottom + 2 * d, p)

        // time: position / length, and the recording's clock time under it
        p.textAlign = Paint.Align.CENTER; p.color = th.ink; p.textSize = 15 * d
        val tx = tr.right + pad + timeW / 2
        c.drawText("${fmt(pos)} / ${fmt(dur)}", tx, top + bh / 2 - 1 * d, p)
        p.color = th.muted; p.textSize = 12 * d
        val clock = clockFmt.format(java.util.Date(((r.data.t0 + pos) * 1000).toLong()))
        c.drawText(if (r.ended) "end · $clock" else clock, tx, top + bh / 2 + 15 * d, p)
    }

    private fun speedNext(s: Double) = when { s < 1 -> 1.0; s < 2 -> 2.0; s < 4 -> 4.0; s < 8 -> 8.0; else -> 0.5 }

    private fun trackPos(x: Float): Double {
        val r = replay ?: return 0.0
        return ((x - rbTrack.left) / rbTrack.width()).coerceIn(0f, 1f) * r.data.dur
    }

    /** Touches inside the replay bar. Returns true when handled. */
    private fun barTouch(e: MotionEvent): Boolean {
        val r = replay ?: return false
        val inBar = e.y >= contentH() && e.y <= safeH()
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (!inBar) return false
                val slop = 10 * resources.displayMetrics.density
                downTarget = listOf(rbPlay, rbBack, rbFwd, rbMark, rbSpeed, rbExit).firstOrNull { !it.isEmpty && e.x in it.left..it.right }
                if (downTarget == null && e.x >= rbTrack.left - slop && e.x <= rbTrack.right + slop) { scrub = trackPos(e.x); downTarget = rbTrack }
                invalidate(); return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (downTarget == null) return false
                if (downTarget === rbTrack) { scrub = trackPos(e.x); invalidate() }
                return true
            }
            MotionEvent.ACTION_UP -> {
                val t = downTarget ?: return false
                downTarget = null
                when {
                    t === rbTrack -> { r.seek(trackPos(e.x)); scrub = null }
                    !t.contains(e.x, e.y) -> { }
                    t === rbPlay -> r.togglePause()
                    t === rbBack -> r.seek(r.position() - 10)
                    t === rbFwd -> r.seek(r.position() + 10)
                    t === rbMark -> {
                        val p = r.position()
                        val next = r.data.marks.map { maxOf(0.0, it - MARK_LEAD) }.firstOrNull { it > p + 1 }
                            ?: r.data.marks.firstOrNull()?.let { maxOf(0.0, it - MARK_LEAD) }  // wrap to the first
                        next?.let { r.seek(it) }
                    }
                    t === rbSpeed -> r.setSpeed(speedNext(r.speed))
                    t === rbExit -> onReplayExit()
                }
                invalidate(); return true
            }
            MotionEvent.ACTION_CANCEL -> { downTarget = null; scrub = null; return false }
        }
        return false
    }

    /** Page dots, connection status and the settings button: all inside the safe area. */
    private fun drawOverlay(c: Canvas, l: Layout, sh: Float) {
        val d = resources.displayMetrics.density
        val n = l.pages.size
        if (n > 1) for (i in 0 until n) {
            p.color = if (i == page) l.theme.ink else l.theme.line
            c.drawCircle(safeW() / 2f + (i - (n - 1) / 2f) * 14 * d, sh - 7 * d, 3.5f * d, p)
        }
        val s = 40 * d
        val sw = safeW()
        gear.set(sw - s - 4 * d, 4 * d, sw - 4 * d, 4 * d + s)
        p.color = when (Store.state) { "live" -> l.theme.ok; "replay" -> l.theme.accent; "error" -> l.theme.alarm; else -> l.theme.warn }
        p.alpha = 200; c.drawCircle(gear.centerX(), gear.centerY(), 7 * d, p); p.alpha = 255
        if (Extensions.hasNotice()) {  // e.g. a newer release: settings show what it is
            p.color = l.theme.accent; p.style = Paint.Style.STROKE; p.strokeWidth = 2.5f * d
            c.drawCircle(gear.centerX(), gear.centerY(), 12 * d, p); p.style = Paint.Style.FILL
        }
        if (Store.state != "live" && Store.state != "replay") {
            p.color = l.theme.muted; p.textSize = 13 * d; p.textAlign = Paint.Align.RIGHT
            c.drawText("${Store.state} ${Store.detail}".take(70), gear.left - 4 * d, gear.centerY() + 4 * d, p)
        }
        // REC · MARK pill, top-left. Big enough to hit while driving; tap = mark this moment in the recording.
        markPill.setEmpty()
        if (Recorder.recording) {
            val secs = (System.currentTimeMillis() - Recorder.startedAt) / 1000
            val flashing = System.currentTimeMillis() < flashUntil
            val label = if (flashing) flashText else "REC %d:%02d  ·  MARK".format(secs / 60, secs % 60)
            p.textSize = 16 * d; p.textAlign = Paint.Align.LEFT; p.isFakeBoldText = true
            val tw = p.measureText(label)
            markPill.set(6 * d, 6 * d, 6 * d + 34 * d + tw + 14 * d, 6 * d + 44 * d)
            p.color = if (flashing) l.theme.warn else Color.argb(215, 20, 25, 34)
            c.drawRoundRect(markPill, 22 * d, 22 * d, p)
            p.color = l.theme.alarm
            if (flashing || (System.currentTimeMillis() / 500) % 2 == 0L) c.drawCircle(markPill.left + 20 * d, markPill.centerY(), 7 * d, p)
            p.color = if (flashing) Color.BLACK else l.theme.ink
            c.drawText(label, markPill.left + 34 * d, markPill.centerY() + 6 * d, p)
            p.isFakeBoldText = false
        }
    }

    private var downX = 0f; private var downY = 0f; private var downT = 0L
    private val longPress = Runnable { onSettings() }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        val x0 = safeX(); val y0 = safeY()
        // a touch that starts outside the safe area is ignored entirely; one that starts inside is followed out
        if (e.actionMasked == MotionEvent.ACTION_DOWN && (e.x < x0 || e.x > x0 + safeW() || e.y < y0 || e.y > y0 + safeH())) return false
        val local = MotionEvent.obtain(e)
        local.offsetLocation(-x0, -y0)
        try { return touch(local) } finally { local.recycle() }
    }

    private fun touch(e: MotionEvent): Boolean {
        if (barTouch(e)) { removeCallbacks(longPress); return true }
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { downX = e.x; downY = e.y; downT = System.currentTimeMillis(); postDelayed(longPress, 900) }
            MotionEvent.ACTION_MOVE -> if (abs(e.x - downX) > 30 || abs(e.y - downY) > 30) removeCallbacks(longPress)
            MotionEvent.ACTION_UP -> {
                removeCallbacks(longPress)
                val dx = e.x - downX
                if (abs(dx) > safeW() * 0.12f && abs(dx) > abs(e.y - downY)) page += if (dx < 0) 1 else -1
                else if (System.currentTimeMillis() - downT < 600) tap(e.x, e.y)
            }
            MotionEvent.ACTION_CANCEL -> removeCallbacks(longPress)
        }
        return true
    }

    private fun tap(x: Float, y: Float) {
        val pad = 12 * resources.displayMetrics.density
        if (x >= gear.left - pad && y <= gear.bottom + pad) { onSettings(); return }
        if (!markPill.isEmpty && x <= markPill.right + pad && y <= markPill.bottom + pad) {
            val n = Recorder.marks + 1
            if (Recorder.mark("mark $n")) { flashText = "MARKED #$n"; flashUntil = System.currentTimeMillis() + 1500; invalidate() }
            return
        }
        val l = layout ?: return
        val lx = (x - ox) / scale; val ly = y / scale
        l.pages[page].widgets.firstOrNull { it.type == "dtc" && lx in it.x..(it.x + it.w) && ly in it.y..(it.y + it.h) }?.let { onDtcTap() }
    }
}
