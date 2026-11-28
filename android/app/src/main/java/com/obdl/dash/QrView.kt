package com.obdl.dash

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.View

/** Draws a QR matrix as the largest square that fits, with the 4-module light quiet zone scanners need. */
class QrView(ctx: Context) : View(ctx) {
    var matrix: Array<BooleanArray>? = null
        set(v) { field = v; invalidate() }
    private val dark = Paint().apply { color = Color.BLACK; isAntiAlias = false }
    private val light = Paint().apply { color = Color.WHITE }

    override fun onDraw(c: Canvas) {
        val m = matrix ?: return
        val n = m.size + 8
        val cell = minOf(width, height) / n  // whole pixels per module keeps edges sharp
        if (cell <= 0) return
        val side = cell * n
        val ox = (width - side) / 2f; val oy = (height - side) / 2f
        c.drawRect(ox, oy, ox + side, oy + side, light)
        for (y in m.indices) for (x in m.indices) if (m[y][x]) {
            val l = ox + (x + 4) * cell; val t = oy + (y + 4) * cell
            c.drawRect(l, t, l + cell, t + cell, dark)
        }
    }
}
