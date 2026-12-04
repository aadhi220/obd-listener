package com.obdl.dash

import org.json.JSONObject

/**
 * Turns a landscape layout into a portrait one for phones held upright, so the same layout files work both
 * ways. Each page is cut into bands (rows of the page with a clear gap between them) and columns (side by side
 * with a clear gap) until only rows of widgets are left, in reading order. Those rows are stacked top to bottom
 * on a canvas half as wide as the original, with long rows wrapped and every line scaled to fill the width.
 * The result is usually taller than the screen; the dashboard scrolls it.
 */
object Reflow {
    /** Widgets on a line may grow up to this much; a line that is too wide shrinks to fit. */
    private const val MAX_GROW = 1.25f
    /** A line may shrink to this much of its size before it wraps instead. */
    private const val MIN_SHRINK = 0.85f
    /** A dial takes at most this share of the width: a round gauge the width of a phone is too much. */
    private const val DIAL_SHARE = 0.7f
    /** Widget types that read fine stretched sideways: a line holding only one of them fills the width. */
    private val WIDE = setOf("bar", "chart", "lamp", "text", "dtc")

    fun portrait(l: Layout): Layout {
        val width = l.w / 2
        val pages = l.pages.map { p -> Page(p.name, stack(rows(p.widgets), width, margin(p.widgets))) }
        val h = pages.maxOfOrNull { p -> p.widgets.maxOfOrNull { it.y + it.h } ?: 0f } ?: l.h
        return Layout(l.name, width, maxOf(h + margin(l.pages.flatMap { it.widgets }), 1f), l.theme, pages)
    }

    /** The page's own outer margin (its smallest left or top edge), kept between 6 and 24 canvas units. */
    private fun margin(ws: List<Widget>) = (ws.minOfOrNull { minOf(it.x, it.y) } ?: 12f).coerceIn(6f, 24f)

    // ------------------------------------------------------------------ cutting a page into rows
    /** Rows of side-by-side widgets in reading order. */
    fun rows(ws: List<Widget>): List<List<Widget>> {
        if (ws.size <= 1) return if (ws.isEmpty()) emptyList() else listOf(ws)
        val bands = split(ws, { it.y }, { it.y + it.h })
        if (bands.size > 1) return bands.flatMap { rows(it) }
        val cols = split(ws, { it.x }, { it.x + it.w })
        if (cols.size > 1) return if (cols.all { it.size == 1 }) listOf(cols.map { it[0] }) else cols.flatMap { rows(it) }
        // overlapping widgets that can't be cut apart: keep them as one row, left to right
        return listOf(ws.sortedWith(compareBy({ it.y }, { it.x })))
    }

    /** Groups widgets whose [start, end) ranges overlap (by more than a unit); groups come out in order. */
    private fun split(ws: List<Widget>, start: (Widget) -> Float, end: (Widget) -> Float): List<List<Widget>> {
        val out = ArrayList<MutableList<Widget>>()
        var groupEnd = Float.NEGATIVE_INFINITY
        for (w in ws.sortedBy(start)) {
            if (out.isEmpty() || start(w) >= groupEnd - 1f) { out.add(mutableListOf(w)); groupEnd = end(w) }
            else { out.last().add(w); groupEnd = maxOf(groupEnd, end(w)) }
        }
        return out
    }

    // ------------------------------------------------------------------ stacking rows on the narrow canvas
    private fun stack(rows: List<List<Widget>>, width: Float, m: Float): List<Widget> {
        val inner = width - 2 * m
        val out = ArrayList<Widget>()
        var y = m
        for (line in rows.flatMap { wrap(it, inner, m) }) {
            val gaps = m * (line.size - 1)
            val sum = line.sumOf { it.w.toDouble() }.toFloat()
            var k = minOf((inner - gaps) / sum, MAX_GROW)
            line.filter { it.type == "dial" }.forEach { k = minOf(k, inner * DIAL_SHARE / it.w) }
            val fill = line.size == 1 && line[0].type in WIDE
            val lineW = if (fill) inner else sum * k + gaps
            var x = m + (inner - lineW) / 2
            var lineH = 0f
            for (w in line) {
                val nw = if (fill) inner else w.w * k
                var nh = w.h * k
                if (w.type == "chart") nh = maxOf(nh, minOf(w.h, width * 0.4f))  // charts stay tall enough to read
                out.add(moved(w, x, y, nw, nh))
                x += nw + m; lineH = maxOf(lineH, nh)
            }
            y += lineH + m
        }
        return out
    }

    /** Breaks a row into lines that fit [inner] after shrinking at most to [MIN_SHRINK]; a wider widget gets a line of its own. */
    private fun wrap(row: List<Widget>, inner: Float, gap: Float): List<List<Widget>> {
        val lines = ArrayList<MutableList<Widget>>()
        var used = 0f
        for (w in row) {
            if (lines.isEmpty() || used + gap + w.w > inner / MIN_SHRINK) { lines.add(mutableListOf(w)); used = w.w }
            else { lines.last().add(w); used += gap + w.w }
        }
        return lines
    }

    private fun moved(w: Widget, x: Float, y: Float, nw: Float, nh: Float) = Widget(JSONObject(w.o.toString()).apply {
        put("x", x.toDouble()); put("y", y.toDouble()); put("w", nw.toDouble()); put("h", nh.toDouble())
    })
}
