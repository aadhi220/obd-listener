package com.obdl.dash

import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import com.obdl.obd.Channels

/**
 * The phone's home screen: the adapter connection with a few live values, and one tile per job (dashboard,
 * trouble codes, drives, paired devices, plus tiles a build adds). Settings sit behind the gear at the top.
 * Opened from the launcher when the app is in phone mode.
 */
class PhoneActivity : PhoneScreen() {
    override val refreshMs = 1000L

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        // pairing links used to open this screen; hand any that still arrive to the devices screen
        forwardLink(intent)
        Extensions.started(this) { redraw() }
        autoConnectPending = true
    }

    /** Set when the app opens: the first resume connects if Settings say so. Leaving and coming back doesn't. */
    private var autoConnectPending = false

    override fun onNewIntent(i: Intent) { super.onNewIntent(i); setIntent(i); forwardLink(i) }

    private fun forwardLink(i: Intent?) {
        if (i == null) return
        if ((i.action == Intent.ACTION_VIEW && i.data != null) || i.hasExtra("synchost")) {
            startActivity(Intent(i).setClass(this, DevicesActivity::class.java)); i.data = null; i.removeExtra("synchost")
            // a head unit opened only for the link: the devices screen goes back to its dashboard
            if (Settings.get(this).mode == Settings.HEAD_UNIT) finish()
        }
    }

    /** Sync starts by itself whenever the app comes to the front (design: "auto-sync on open"). */
    override fun onResume() {
        // the values on the connection card; the dashboard sets its own page's channels when it opens
        Store.wanted = HOME_VALUES.associateWith { 1.0 }
        super.onResume()
        Extensions.resumed(this)
        if (autoConnectPending) {
            autoConnectPending = false
            val s = Settings.get(this)
            // never ask for permissions on its own: only connect when nothing is missing
            if (s.mode == Settings.PHONE && s.autoConnect && Connection.configured(this) && !Connection.on &&
                (s.sourceKind == "tcp" || Connection.missingPermissions(this).isEmpty())) { Connection.connect(this); redrawNow() }
        }
        if (Settings.get(this).mode == Settings.PHONE && Pairing.peers(this, Pairing.LISTENERS).isNotEmpty())
            Thread { PhoneSync.syncAll(applicationContext, null) { redraw() } }.apply { isDaemon = true }.start()
    }

    override fun onPause() { super.onPause(); if (isFinishing) PhoneSync.cancel = true }

    /** Leaving the app from its home screen ends the adapter connection (and so the recording). */
    override fun onDestroy() {
        if (isFinishing && Settings.get(this).mode == Settings.PHONE) Connection.disconnect()
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, res: IntArray) {
        super.onRequestPermissionsResult(code, perms, res)
        if (code == Connection.REQUEST && Connection.missingPermissions(this).isEmpty()) Connection.reconnect(this)
        redrawNow()
    }

    // ------------------------------------------------------------------ connection card, updated in place
    private var shownKey = ""
    private val stats = HashMap<String, TextView>()
    private var detailView: TextView? = null

    private fun stateKey() = "${Connection.on}|${Store.state}|${Connection.configured(this)}|${Recorder.recording}|${PhoneSync.running}"

    override fun onTick() {
        if (stateKey() != shownKey) { redrawNow(); return }
        for ((id, v) in stats) v.text = valueText(id)
        detailView?.text = detailText()
    }

    private fun valueText(id: String): String {
        val ch = Channels.BY_ID[id] ?: return "–"
        val v = Store.values[id] as? Double ?: return "–"
        return "%.${minOf(ch.decimals, 1)}f".format(v)
    }

    private fun detailText(): String = when {
        !Connection.on -> ""
        Store.state == "live" -> listOfNotNull(Store.detail.removePrefix("AUTO, ").takeIf { it.isNotEmpty() }, "%.0f values/s".format(Store.valuesPerSec),
            if (Recorder.recording) "recording this drive" else null).joinToString(" · ")
        else -> Store.detail.take(120)
    }

    override fun render() {
        shownKey = stateKey(); stats.clear()
        val s = Settings.get(this)
        topBar(appName(this), back = false, iconButton(R.drawable.ic_settings, "Settings") { open(PhoneSettingsActivity::class.java) })
        with(ui) {
            for (n in Extensions.notices()) col.addView(badge(n, Ui.Tone.ACCENT),
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(10) })

            // the adapter connection
            val card = card(split(title("Your car"), badge(Connection.stateText(), Connection.tone())))
            if (Connection.on && Store.state == "live") {
                val grid = row(*HOME_VALUES.map { stat(it) }.toTypedArray())
                card.addView(space(6)); card.addView(grid)
            }
            val detail = muted(detailText()).also { detailView = it }
            if (detailText().isNotEmpty()) { card.addView(space(6)); card.addView(detail) }
            card.addView(space(12))
            when {
                !Connection.configured(this@PhoneActivity) -> {
                    card.addView(muted("No adapter chosen yet. Setup finds it and checks that it and the car answer."))
                    card.addView(space(10))
                    card.addView(button("Set up adapter", Ui.Kind.PRIMARY) { open(SetupActivity::class.java) })
                }
                Connection.on -> card.addView(button("Disconnect") { Connection.disconnect(); redrawNow() })
                else -> {
                    card.addView(caption(Connection.adapterText(this@PhoneActivity)))
                    card.addView(space(8))
                    card.addView(button("Connect", Ui.Kind.PRIMARY) { connect() })
                }
            }
            if (Pairing.peers(this@PhoneActivity, Pairing.LISTENERS).any { PhoneSync.role(it.id) != "laptop" }) {
                card.addView(space(8))
                card.addView(caption("The adapter takes one connection at a time: if the head unit is using it, the phone can't."))
            }
            col.addView(card)

            // one tile per job
            val (held, _) = PhoneSync.held(this@PhoneActivity)
            val codes = Store.dtc?.let { (stored, pending) ->
                if (stored.isEmpty() && pending.isEmpty()) "No codes at last read" else "${stored.size} stored, ${pending.size} pending"
            } ?: "Read and clear"
            val tiles = listOf(
                Tile("Dashboard", "Gauges and charts, live") { openDash("live") },
                Tile("Trouble codes", codes) { open(CodesActivity::class.java) },
                Tile("Drives", if (held == 0) "None recorded yet" else "$held recorded · replay") { open(DrivesActivity::class.java) },
                Tile("Paired devices", if (PhoneSync.running) "Syncing…" else "Head unit and PC sync") { open(DevicesActivity::class.java) },
            ) + Extensions.tiles(this@PhoneActivity)
            val perRow = if (resources.configuration.screenWidthDp >= 600) 4 else 2
            tiles.chunked(perRow).forEach { chunk ->
                val views = chunk.map { tileView(it) } + List(perRow - chunk.size) { View(this@PhoneActivity) }
                col.addView(row(*views.toTypedArray(), gapDp = 12).apply {
                    layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(12) }
                })
            }
        }
    }

    private fun stat(id: String): View = with(ui) {
        val ch = Channels.BY_ID[id]
        column().apply {
            addView(caption(SHORT[id] ?: ch?.name ?: id))
            val v = text(valueText(id), 22f).also { stats[id] = it }
            addView(v)
            addView(caption(ch?.unit ?: ""))
        }
    }

    private fun text(s: String, sp: Float) = TextView(this).apply {
        text = s; textSize = sp; setTextColor(ui.c.ink)
        typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
    }

    private fun tileView(t: Tile): View = with(ui) {
        column(14, 14).apply {
            minimumHeight = dp(96); gravity = Gravity.TOP
            addView(title(t.title)); addView(caption(t.caption))
            background = android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf((c.ink and 0x00FFFFFF) or 0x22000000), rounded(c.surface, 14f, c.line), rounded(android.graphics.Color.WHITE, 14f))
            isClickable = true; isFocusable = true; contentDescription = "${t.title}. ${t.caption}"
            setOnClickListener { t.open(this@PhoneActivity) }
        }
    }

    private fun connect() {
        if (Connection.askPermissions(this)) Connection.reconnect(this)
        redrawNow()
    }

    private fun open(c: Class<*>) = startActivity(Intent(this, c))

    /** The dashboard (MainActivity) in phone mode; Back returns here. */
    private fun openDash(open: String) {
        if (Connection.configured(this) && Connection.askPermissions(this)) Connection.connect(this)
        startActivity(Intent(this, MainActivity::class.java).putExtra("phoneDash", true).putExtra("open", open))
    }

    companion object {
        val HOME_VALUES = listOf("speed", "rpm", "coolant", "voltage")
        private val SHORT = mapOf("speed" to "Speed", "rpm" to "Engine", "coolant" to "Coolant", "voltage" to "Battery")
    }
}
