package com.obdl.dash

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Full-screen safe-area editor. The box is the usable area; the dimmed edges are left alone by the dashboard.
 * Drag any edge of the box, or use the − / + buttons in its middle (1 % steps). The controls sit in the middle
 * of the box, so they stay reachable whatever the edges are set to. [onDone] gets the new area, or null on Cancel.
 */
@SuppressLint("ViewConstructor")
class SafeAreaEditor(ctx: Context, start: SafeArea, private val onDone: (SafeArea?) -> Unit) : View(ctx) {
    var area = start.clamped()
        private set

    private val d = resources.displayMetrics.density
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val box = RectF()
    private val panel = RectF()
    private val buttons = ArrayList<Pair<RectF, () -> Unit>>()
    private var pressed = -1   // index into buttons (they are rebuilt on every draw, in the same order)
    private var dragSide = -1

    private val accent = Color.parseColor("#4c9aff")
    private val ink = Color.parseColor("#e8ecf2")
    private val muted = Color.parseColor("#8a93a4")

    init { setBackgroundColor(Color.BLACK) }

    private fun boxRect() = box.set(width * area.left, height * area.top, width * (1 - area.right), height * (1 - area.bottom))

    override fun onDraw(c: Canvas) {
        boxRect()
        // the unused edges: dark red with a "not used" note where there is room
        p.style = Paint.Style.FILL; p.color = Color.parseColor("#2a1014")
        c.drawRect(0f, 0f, width.toFloat(), height.toFloat(), p)
        p.color = Color.parseColor("#0b0e13"); c.drawRect(box, p)
        p.color = Color.parseColor("#c7707a"); p.textSize = 14 * d; p.textAlign = Paint.Align.CENTER
        if (box.top > 24 * d) c.drawText("not used", width / 2f, box.top / 2 + 5 * d, p)
        if (height - box.bottom > 24 * d) c.drawText("not used", width / 2f, (box.bottom + height) / 2 + 5 * d, p)
        if (box.left > 70 * d) c.drawText("not used", box.left / 2, height / 2f, p)
        if (width - box.right > 70 * d) c.drawText("not used", (box.right + width) / 2, height / 2f, p)

        // the box and a grab handle on each edge
        p.style = Paint.Style.STROKE; p.strokeWidth = 2 * d; p.color = accent; p.pathEffect = DashPathEffect(floatArrayOf(10 * d, 6 * d), 0f)
        c.drawRect(box, p); p.pathEffect = null
        p.style = Paint.Style.FILL
        val hl = 56 * d; val ht = 8 * d
        fun handle(cx: Float, cy: Float, horizontal: Boolean, on: Boolean) {
            p.color = if (on) Color.WHITE else accent
            if (horizontal) c.drawRoundRect(cx - hl / 2, cy - ht / 2, cx + hl / 2, cy + ht / 2, ht / 2, ht / 2, p)
            else c.drawRoundRect(cx - ht / 2, cy - hl / 2, cx + ht / 2, cy + hl / 2, ht / 2, ht / 2, p)
        }
        handle(box.left, box.centerY(), false, dragSide == 0)
        handle(box.centerX(), box.top, true, dragSide == 1)
        handle(box.right, box.centerY(), false, dragSide == 2)
        handle(box.centerX(), box.bottom, true, dragSide == 3)

        // controls, centred in the box (kept on screen if the box is smaller than they are)
        buttons.clear()
        val rowH = 46 * d; val pw = minOf(360 * d, width - 16 * d); val ph = 34 * d + 4 * rowH + 60 * d
        // the panel stays put while it fits in the box, so repeated − / + taps land on the same button;
        // it moves back to the box's middle only once an edge crosses it
        if (panel.isEmpty || panel.width() != pw || !box.contains(panel)) {
            val cx = box.centerX().coerceIn(pw / 2 + 8 * d, width - pw / 2 - 8 * d)
            val cy = box.centerY().coerceIn(ph / 2 + 8 * d, height - ph / 2 - 8 * d)
            panel.set(cx - pw / 2, cy - ph / 2, cx + pw / 2, cy + ph / 2)
        }
        p.color = Color.parseColor("#141922"); c.drawRoundRect(panel, 14 * d, 14 * d, p)
        p.textAlign = Paint.Align.LEFT; p.color = ink; p.textSize = 17 * d; p.isFakeBoldText = true
        c.drawText("Safe area", panel.left + 16 * d, panel.top + 26 * d, p); p.isFakeBoldText = false
        p.color = muted; p.textSize = 12 * d; p.textAlign = Paint.Align.RIGHT
        c.drawText("drag an edge, or −  +", panel.right - 16 * d, panel.top + 25 * d, p)
        val bw = 54 * d
        for (i in 0..3) {
            val top = panel.top + 34 * d + i * rowH
            val mid = top + rowH / 2
            p.textAlign = Paint.Align.LEFT; p.color = ink; p.textSize = 16 * d
            c.drawText(SafeArea.SIDES[i].replaceFirstChar { it.uppercase() }, panel.left + 16 * d, mid + 6 * d, p)
            val plus = RectF(panel.right - 12 * d - bw, top + 4 * d, panel.right - 12 * d, top + rowH - 4 * d)
            val value = RectF(plus.left - 8 * d - 70 * d, plus.top, plus.left - 8 * d, plus.bottom)
            val minus = RectF(value.left - 8 * d - bw, plus.top, value.left - 8 * d, plus.bottom)
            button(c, minus, "−") { step(i, -0.01f) }
            button(c, plus, "+") { step(i, 0.01f) }
            p.textAlign = Paint.Align.CENTER; p.color = ink; p.textSize = 17 * d; p.isFakeBoldText = true
            c.drawText("${SafeArea.pct(area.side(i))} %", value.centerX(), value.centerY() + 6 * d, p); p.isFakeBoldText = false
        }
        val by = panel.bottom - 54 * d
        val gap = 8 * d; val w3 = (pw - 24 * d - 2 * gap) / 3
        val reset = RectF(panel.left + 12 * d, by, panel.left + 12 * d + w3, by + 44 * d)
        val cancel = RectF(reset.right + gap, by, reset.right + gap + w3, by + 44 * d)
        val save = RectF(cancel.right + gap, by, cancel.right + gap + w3, by + 44 * d)
        button(c, reset, "Whole screen") { area = SafeArea.NONE; invalidate() }
        button(c, cancel, "Cancel") { onDone(null) }
        button(c, save, "Save", primary = true) { onDone(area) }
    }

    private fun button(c: Canvas, r: RectF, label: String, primary: Boolean = false, action: () -> Unit) {
        buttons.add(r to action)
        p.style = Paint.Style.FILL
        p.color = when { pressed == buttons.size - 1 -> Color.parseColor("#2f3a4f"); primary -> accent; else -> Color.parseColor("#1b2230") }
        c.drawRoundRect(r, 10 * d, 10 * d, p)
        p.color = if (primary) Color.WHITE else ink; p.textAlign = Paint.Align.CENTER; p.textSize = 15 * d; p.isFakeBoldText = true
        c.drawText(label, r.centerX(), r.centerY() + 5 * d, p); p.isFakeBoldText = false
    }

    private fun step(side: Int, by: Float) {
        area = area.withSide(side, ((area.side(side) + by) * 100).roundToInt() / 100f)
        invalidate()
    }

    /** The box edge under the finger, within a generous grab distance, or -1. */
    private fun edgeAt(x: Float, y: Float): Int {
        val grab = 36 * d
        val near = listOf(
            0 to abs(x - box.left), 1 to abs(y - box.top), 2 to abs(x - box.right), 3 to abs(y - box.bottom))
            .filter { (side, dist) -> dist <= grab && (if (side % 2 == 0) y in box.top - grab..box.bottom + grab else x in box.left - grab..box.right + grab) }
        return near.minByOrNull { it.second }?.first ?: -1
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                pressed = buttons.indexOfFirst { it.first.contains(e.x, e.y) }
                dragSide = if (pressed < 0 && !panel.contains(e.x, e.y)) edgeAt(e.x, e.y) else -1
                invalidate()
            }
            MotionEvent.ACTION_MOVE -> if (dragSide >= 0) {
                val v = when (dragSide) { 0 -> e.x / width; 1 -> e.y / height; 2 -> 1 - e.x / width; else -> 1 - e.y / height }
                area = area.withSide(dragSide, (v.coerceIn(0f, 1f) * 100).roundToInt() / 100f)
                invalidate()
            }
            MotionEvent.ACTION_UP -> {
                val hit = buttons.getOrNull(pressed)
                pressed = -1; dragSide = -1
                if (hit != null && hit.first.contains(e.x, e.y)) hit.second()
                invalidate()
            }
            MotionEvent.ACTION_CANCEL -> { pressed = -1; dragSide = -1; invalidate() }
        }
        return true
    }
}
