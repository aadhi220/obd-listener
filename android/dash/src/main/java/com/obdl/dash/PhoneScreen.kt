package com.obdl.dash

import android.app.Activity
import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView

/**
 * Base for the phone screens: follows the system light/dark setting, keeps clear of the system bars, and
 * rebuilds its content with [render]. A screen that shows live values sets [refreshMs] and is redrawn while
 * it is in front.
 */
abstract class PhoneScreen : Activity() {
    protected lateinit var ui: Ui
    protected lateinit var col: LinearLayout
    protected val main = Handler(Looper.getMainLooper())

    /** Redraw period while in front, 0 for screens that redraw only when something happens. */
    protected open val refreshMs = 0L

    /** Builds the screen into [col], which is empty when this is called. */
    protected abstract fun render()

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        shownSize = sizeOf(resources.configuration)
        paintWindow()
        col = ui.column(16, 12)
        val scroll = ScrollView(this).apply { addView(col); isFillViewport = true }
        // edge-to-edge on new Android: keep content clear of the status and navigation bars
        @Suppress("DEPRECATION")
        scroll.setOnApplyWindowInsetsListener { v, ins ->
            v.setPadding(ins.systemWindowInsetLeft, ins.systemWindowInsetTop, ins.systemWindowInsetRight, ins.systemWindowInsetBottom)
            ins
        }
        setContentView(scroll)
    }

    /** Picks the palette for the current light/dark setting and colours the window and system bars with it. */
    private fun paintWindow() {
        ui = Ui(this)
        window.setBackgroundDrawable(ui.windowBackground())
        @Suppress("DEPRECATION")
        window.statusBarColor = ui.c.bg
        @Suppress("DEPRECATION")
        window.navigationBarColor = ui.c.bg
        if (android.os.Build.VERSION.SDK_INT >= 23) {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = if (Ui.isNight(this)) 0 else View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
        }
    }

    /**
     * True for a screen that holds state a recreate would lose (a wizard step, a running check): a light/dark
     * switch then repaints it in place. Other screens are recreated.
     */
    protected open val repaintInPlace = false

    /** The screen size and orientation the content was last built for. */
    private var shownSize = Triple(0, 0, 0)

    private fun sizeOf(cfg: android.content.res.Configuration) = Triple(cfg.screenWidthDp, cfg.screenHeightDp, cfg.orientation)

    /**
     * The screens handle config changes themselves (see the manifest), so rotating does not recreate them.
     * Light/dark switched: rebuild with the new palette. Size or orientation changed: lay the screen out again
     * with [onScreenSizeChanged], so the home tiles go from 2 to 4 per row when the screen turns wide.
     */
    override fun onConfigurationChanged(cfg: android.content.res.Configuration) {
        super.onConfigurationChanged(cfg)
        val sizeChanged = sizeOf(cfg) != shownSize
        shownSize = sizeOf(cfg)
        if (Ui.isNight(this) != (ui.c === Ui.DARK)) {
            if (repaintInPlace) { paintWindow(); redrawNow() } else recreate()
        } else if (sizeChanged) onScreenSizeChanged()
    }

    /** The screen was rotated or resized. Redraws, so the layout fits; a screen with typed, unsaved fields may keep them instead. */
    protected open fun onScreenSizeChanged() = redrawNow()

    private val tick = object : Runnable {
        override fun run() { onTick(); if (refreshMs > 0) main.postDelayed(this, refreshMs) }
    }

    override fun onResume() { super.onResume(); redrawNow(); if (refreshMs > 0) main.postDelayed(tick, refreshMs) }
    override fun onPause() { super.onPause(); main.removeCallbacks(tick) }
    override fun onDestroy() { main.removeCallbacksAndMessages(null); super.onDestroy() }

    /** Called every [refreshMs] while in front. Redraws the whole screen unless a screen updates only parts. */
    protected open fun onTick() = redrawNow()

    fun redrawNow() { col.removeAllViews(); render() }

    private var redrawQueued = false
    /** Redraw soon, from any thread; several calls in a row make one redraw. */
    fun redraw() = main.post {
        if (!redrawQueued) { redrawQueued = true; main.postDelayed({ redrawQueued = false; if (!isFinishing) redrawNow() }, 150) }
    }

    /** The top bar's back arrow; a screen with steps of its own goes back one step instead. */
    protected open fun onBackArrow() = finish()

    /** Screen title with a back arrow, and optional actions on the right. */
    protected fun topBar(title: String, back: Boolean = true, vararg actions: View) = with(ui) {
        val bar = LinearLayout(this@PhoneScreen).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        if (back) bar.addView(iconButton(R.drawable.ic_back, "Back") { onBackArrow() })
        val t = if (back) title(title).apply { setPadding(dp(4), 0, 0, 0) } else display(title)
        bar.addView(t, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        actions.forEach { bar.addView(it) }
        col.addView(bar)
        col.addView(space(if (back) 8 else 4))
    }

    /** A 48 dp borderless icon button for the top bar, tinted to the text colour. */
    protected fun iconButton(icon: Int, description: String, onClick: () -> Unit): android.widget.ImageView = with(ui) {
        android.widget.ImageView(this@PhoneScreen).apply {
            setImageResource(icon); imageTintList = android.content.res.ColorStateList.valueOf(c.ink)
            scaleType = android.widget.ImageView.ScaleType.CENTER; contentDescription = description
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
            background = android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf((c.ink and 0x00FFFFFF) or 0x22000000), null, rounded(android.graphics.Color.WHITE, 999f))
            isClickable = true; isFocusable = true
            setOnClickListener { onClick() }
        }
    }

    /**
     * The Bluetooth permission card: why it is needed and an Allow button, or, once Android has stopped asking,
     * how to switch it on in app settings with a button that opens them. [denied] adds a line saying it wasn't given.
     */
    protected fun permissionCard(denied: Boolean = false, onAllow: () -> Unit): View = with(ui) {
        if (Connection.permissionBlocked(this@PhoneScreen, forScan = true))
            card(title("Bluetooth permission is off"), muted(Connection.permissionBlockedText()), space(10),
                button("Open app settings", Ui.Kind.PRIMARY) { Connection.openAppSettings(this@PhoneScreen) })
        else card(muted(Connection.permissionWhy() + if (denied) "\nThe permission wasn't given. Tap Allow, then choose Allow in the dialog." else ""),
            space(10), button("Allow", Ui.Kind.PRIMARY) { onAllow() })
    }

    companion object {
        /** The app's name as installed (each build names itself). */
        fun appName(ctx: Context): String = ctx.applicationInfo.loadLabel(ctx.packageManager).toString()
    }
}
