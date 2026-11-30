package com.obdl.dash

import kotlin.math.roundToInt

/**
 * The usable part of the screen, as the fraction cut off each side (0.3 = 30 % of the width or height).
 * Head-unit screens often have edges that are covered, hard to reach or don't take touches; the dashboard,
 * its buttons and every dialog stay inside this area, and touches outside it are ignored.
 */
data class SafeArea(val left: Float = 0f, val top: Float = 0f, val right: Float = 0f, val bottom: Float = 0f) {

    /** Each side 0-80 %, and at least 20 % of the screen left usable in each direction. */
    fun clamped(): SafeArea {
        fun c(v: Float) = if (v.isNaN()) 0f else v.coerceIn(0f, MAX)
        val l = c(left); val t = c(top)
        return SafeArea(l, t, c(right).coerceAtMost(MAX - l), c(bottom).coerceAtMost(MAX - t))
    }

    fun isNone() = left == 0f && top == 0f && right == 0f && bottom == 0f

    fun side(i: Int) = when (i) { 0 -> left; 1 -> top; 2 -> right; else -> bottom }

    fun withSide(i: Int, v: Float) = when (i) {
        0 -> copy(left = v); 1 -> copy(top = v); 2 -> copy(right = v); else -> copy(bottom = v)
    }.clamped()

    /** "left 5 % · bottom 30 %", or "whole screen". */
    fun describe() = if (isNone()) "whole screen" else
        (0..3).filter { side(it) > 0f }.joinToString(" · ") { "${SIDES[it]} ${pct(side(it))} %" }

    /** "l,t,r,b" in percent, as the adb "safearea" extra takes it. */
    fun encode() = (0..3).joinToString(",") { pct(side(it)).toString() }

    companion object {
        const val MAX = 0.8f
        val SIDES = listOf("left", "top", "right", "bottom")
        val NONE = SafeArea()
        /** The head-unit default before anything is set: the bottom 30 % is unusable. */
        val HEAD_UNIT_DEFAULT = SafeArea(bottom = 0.30f)

        fun pct(v: Float) = (v * 100).roundToInt()

        /** "l,t,r,b" as percentages (5,0,0,30) or fractions (0.05,0,0,0.3). Null when it doesn't parse. */
        fun parse(s: String): SafeArea? {
            val v = s.split(',', ';', ' ').filter { it.isNotBlank() }.map { it.trim().toFloatOrNull() ?: return null }
            if (v.size != 4) return null
            val f = v.map { if (v.any { x -> x > 1f }) it / 100f else it }
            return SafeArea(f[0], f[1], f[2], f[3]).clamped()
        }
    }
}
