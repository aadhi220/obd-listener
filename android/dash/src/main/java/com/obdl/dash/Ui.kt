package com.obdl.dash

import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView

/**
 * The app's design system in code: the same palette, type scale and components as the PC dashboard
 * (obddash/static/css/tokens.css). Zinc neutrals, one cyan accent, status colours that always come with a word.
 * The head unit is always dark (night driving); the phone follows the system setting.
 */
class Ui(private val ctx: Context, dark: Boolean = isNight(ctx)) {
    class Palette(
        val bg: Int, val surface: Int, val surface2: Int, val sunken: Int, val ink: Int, val ink2: Int, val ink3: Int,
        val line: Int, val lineStrong: Int, val accent: Int, val accentInk: Int, val accentSoft: Int,
        val ok: Int, val okSoft: Int, val warn: Int, val warnSoft: Int, val bad: Int, val badSoft: Int,
    )

    enum class Kind { PRIMARY, SECONDARY, DANGER, GHOST }
    enum class Tone { NEUTRAL, OK, WARN, BAD, ACCENT }

    val c: Palette = if (dark) DARK else LIGHT

    fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), ctx.resources.displayMetrics).toInt()
    private fun dpf(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, ctx.resources.displayMetrics)

    fun rounded(fill: Int, radiusDp: Float = 12f, stroke: Int = 0, strokeDp: Int = 1) = GradientDrawable().apply {
        setColor(fill); cornerRadius = dpf(radiusDp)
        if (stroke != 0) setStroke(dp(strokeDp), stroke)
    }

    // ------------------------------------------------------------------ text
    private fun text(s: CharSequence, sp: Float, color: Int, bold: Boolean = false) = TextView(ctx).apply {
        text = s; textSize = sp; setTextColor(color); setLineSpacing(0f, 1.15f)
        if (bold) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    fun display(s: CharSequence) = text(s, 26f, c.ink, true).apply { letterSpacing = -0.01f }
    fun title(s: CharSequence) = text(s, 18f, c.ink, true).apply { setPadding(0, 0, 0, dp(4)) }
    fun body(s: CharSequence) = text(s, 15f, c.ink)
    fun muted(s: CharSequence) = text(s, 14f, c.ink2)
    fun caption(s: CharSequence) = text(s, 12f, c.ink3)
    /** Small uppercase section label, as used in the web inspector. */
    fun overline(s: String) = text(s.uppercase(), 12f, c.ink2, true).apply { letterSpacing = 0.06f; setPadding(0, dp(4), 0, dp(6)) }

    fun badge(s: String, tone: Tone = Tone.NEUTRAL) = text(s, 12f, when (tone) {
        Tone.OK -> c.ok; Tone.WARN -> c.warn; Tone.BAD -> c.bad; Tone.ACCENT -> c.accent; Tone.NEUTRAL -> c.ink2
    }, true).apply {
        background = rounded(when (tone) {
            Tone.OK -> c.okSoft; Tone.WARN -> c.warnSoft; Tone.BAD -> c.badSoft; Tone.ACCENT -> c.accentSoft; Tone.NEUTRAL -> c.sunken
        }, 999f)
        setPadding(dp(10), dp(3), dp(10), dp(3))
    }

    // ------------------------------------------------------------------ controls
    fun button(s: String, kind: Kind = Kind.SECONDARY, onClick: () -> Unit) = Button(ctx).apply {
        text = s; isAllCaps = false; textSize = 15f; minHeight = dp(48); minimumHeight = dp(48); stateListAnimator = null
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setPadding(dp(16), 0, dp(16), 0)
        val (fill, ink, stroke) = when (kind) {
            Kind.PRIMARY -> Triple(c.accent, c.accentInk, 0)
            Kind.SECONDARY -> Triple(c.surface, c.ink, c.lineStrong)
            Kind.DANGER -> Triple(c.surface, c.bad, c.bad)
            Kind.GHOST -> Triple(Color.TRANSPARENT, c.ink2, 0)
        }
        setTextColor(ColorStateList(arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()), intArrayOf(c.ink3, ink)))
        background = RippleDrawable(ColorStateList.valueOf((c.ink and 0x00FFFFFF) or 0x22000000), rounded(fill, 10f, stroke), rounded(Color.WHITE, 10f))
        setOnClickListener { onClick() }
    }

    fun input(s: String, numeric: Boolean = false, hint: String = "") = EditText(ctx).apply {
        setText(s); textSize = 16f; setTextColor(c.ink); setHintTextColor(c.ink3); this.hint = hint; setSingleLine()
        background = rounded(c.sunken, 10f, c.lineStrong); setPadding(dp(12), dp(10), dp(12), dp(10))
        if (numeric) inputType = InputType.TYPE_CLASS_NUMBER
    }

    // ------------------------------------------------------------------ layout
    fun column(padH: Int = 0, padV: Int = 0) = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL; setPadding(dp(padH), dp(padV), dp(padH), dp(padV))
    }

    /** Children side by side with equal width and a gap. */
    fun row(vararg v: View, gapDp: Int = 8) = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        v.forEachIndexed { i, child ->
            addView(child, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { if (i > 0) marginStart = dp(gapDp) })
        }
    }

    /** One flexible child and fixed-width trailing views. */
    fun split(main: View, vararg trailing: View) = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        addView(main, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        trailing.forEach { addView(it, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(8) }) }
    }

    fun card(vararg children: View) = column(16, 14).apply {
        background = rounded(c.surface, 14f, c.line)
        children.forEach { addView(it) }
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(12) }
    }

    fun space(h: Int = 8) = View(ctx).apply { layoutParams = LinearLayout.LayoutParams(1, dp(h)) }
    fun divider() = View(ctx).apply {
        setBackgroundColor(c.line)
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1).apply { topMargin = dp(10); bottomMargin = dp(10) }
    }

    /** Adds views with a small vertical gap between them. */
    fun LinearLayout.addAll(vararg v: View, gapDp: Int = 8) = v.forEach { child ->
        if (childCount > 0) addView(space(gapDp))
        addView(child)
    }

    fun windowBackground() = ColorDrawable(c.bg)

    companion object {
        private fun hex(s: String) = Color.parseColor(s)
        val DARK = Palette(
            bg = hex("#0e0e11"), surface = hex("#18181b"), surface2 = hex("#1f1f23"), sunken = hex("#0a0a0c"),
            ink = hex("#f4f4f5"), ink2 = hex("#a1a1aa"), ink3 = hex("#71717a"), line = hex("#27272a"), lineStrong = hex("#3f3f46"),
            accent = hex("#22d3ee"), accentInk = hex("#0e0e11"), accentSoft = hex("#083344"),
            ok = hex("#34d399"), okSoft = hex("#022c22"), warn = hex("#fbbf24"), warnSoft = hex("#2d1b02"), bad = hex("#fb7185"), badSoft = hex("#2a0a12"),
        )
        val LIGHT = Palette(
            bg = hex("#f4f4f5"), surface = hex("#ffffff"), surface2 = hex("#fafafa"), sunken = hex("#f4f4f5"),
            ink = hex("#18181b"), ink2 = hex("#52525b"), ink3 = hex("#71717a"), line = hex("#e4e4e7"), lineStrong = hex("#d4d4d8"),
            accent = hex("#0e7490"), accentInk = hex("#ffffff"), accentSoft = hex("#cffafe"),
            ok = hex("#047857"), okSoft = hex("#d1fae5"), warn = hex("#b45309"), warnSoft = hex("#fef3c7"), bad = hex("#be123c"), badSoft = hex("#ffe4e6"),
        )
        fun isNight(ctx: Context) =
            (ctx.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
    }
}
