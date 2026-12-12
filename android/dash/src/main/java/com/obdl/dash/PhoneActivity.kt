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
        // only a fresh start: a light/dark switch recreates the screen and must not undo a manual Disconnect
        if (b == null) autoConnectPending = true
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
        Connection.permissionResult(this, code, res)
        permDenied = Connection.missingPermissions(this).isNotEmpty()
        if (code == Connection.REQUEST && !permDenied) Connection.reconnect(this)
        redrawNow()
    }

    /** The last permission dialog was answered with no: the connection card says what to do. */
    private var permDenied = false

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

    /** One plain line under the badge. Protocol names and the adapter's own replies stay off this screen. */
    private fun detailText(): String = when {
        !Connection.on -> ""
        Store.state == "live" -> "Reading %.0f values a second".format(Store.valuesPerSec) + if (Recorder.recording) " · recording this drive" else ""
        Store.state == "waiting for ignition" -> "The adapter answers. Switch the ignition on. The engine can stay off."
        Store.state == "connecting" || Store.state == "starting" -> "Connecting to the adapter…"
        else -> Store.detail.take(120)  // errors: already in plain words
    }

    override fun render() {
        shownKey = stateKey(); stats.clear()
        val s = Settings.get(this)
        topBar(appName(this), back = false, iconButton(R.drawable.ic_settings, "Settings") { open(PhoneSettingsActivity::class.java) })
        with(ui) {
            // notices (e.g. a newer release) are handled in Settings: a tap opens it
            for (n in Extensions.notices()) col.addView(badge(n, Ui.Tone.ACCENT).apply {
                    isClickable = true; isFocusable = true; setOnClickListener { open(PhoneSettingsActivity::class.java) } },
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(10) })

            // the adapter connection
            val card = card(split(title("OBD adapter"), badge(Connection.stateText(), Connection.tone())))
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
                Connection.on && Store.state == "error" -> {
                    card.addView(muted("The app keeps trying by itself. If it keeps failing, check the adapter."))
                    card.addView(space(10))
                    card.addView(row(
                        button("Try again now", Ui.Kind.PRIMARY) { Connection.reconnect(this@PhoneActivity); redrawNow() },
                        button("Check adapter") { checkAdapter() },
                    ))
                    if (s.sourceKind != "tcp" && Connection.bluetoothOn() == false) {
                        card.addView(space(8))
                        card.addView(button("Turn on Bluetooth") { turnOnBluetooth() })
                    } else if (s.sourceKind == "tcp") {
                        card.addView(space(8))
                        card.addView(button("Open Wi-Fi settings") { openWifiSettings() })
                    }
                    card.addView(space(8))
                    card.addView(button("Disconnect", Ui.Kind.GHOST) { Connection.disconnect(); redrawNow() })
                }
                Connection.on && Store.state == "waiting for ignition" -> {
                    card.addView(caption("Ignition is on and nothing changes? Check the adapter."))
                    card.addView(space(8))
                    card.addView(row(
                        button("Check adapter") { checkAdapter() },
                        button("Disconnect") { Connection.disconnect(); redrawNow() },
                    ))
                }
                Connection.on -> card.addView(button("Disconnect") { Connection.disconnect(); redrawNow() })
                else -> {
                    card.addView(caption(Connection.adapterText(this@PhoneActivity)))
                    card.addView(space(8))
                    val bt = s.sourceKind != "tcp"
                    val missing = bt && Connection.missingPermissions(this@PhoneActivity).isNotEmpty()
                    if (missing && Connection.permissionBlocked(this@PhoneActivity)) {
                        card.addView(muted(Connection.permissionBlockedText()))
                        card.addView(space(8))
                        card.addView(button("Open app settings", Ui.Kind.PRIMARY) { Connection.openAppSettings(this@PhoneActivity) })
                    } else {
                        if (missing && permDenied) {
                            card.addView(muted(Connection.permissionWhy() + " Tap Connect, then choose Allow."))
                            card.addView(space(8))
                        }
                        val btOff = bt && !missing && Connection.bluetoothOn() == false
                        if (btOff) {
                            card.addView(muted("Bluetooth is off. Turn it on, then tap Connect."))
                            card.addView(space(8))
                            card.addView(button("Turn on Bluetooth", Ui.Kind.PRIMARY) { turnOnBluetooth() })
                            card.addView(space(8))
                        }
                        card.addView(row(
                            button("Connect", if (btOff) Ui.Kind.SECONDARY else Ui.Kind.PRIMARY) { connect() },
                            button("Change adapter", Ui.Kind.GHOST) { open(SetupActivity::class.java) },
                        ))
                    }
                }
            }
            if (Pairing.peers(this@PhoneActivity, Pairing.LISTENERS).any { PhoneSync.role(it.id) != "laptop" }) {
                card.addView(space(8))
                card.addView(caption("The adapter takes one connection at a time: if the head unit is using it, the phone can't."))
            }
            col.addView(card)

            // one tile per job
            val (held, _) = PhoneSync.held(this@PhoneActivity)
            val codes = Store.dtc?.let { d ->
                if (d.isEmpty) "No codes at last read" else "${d.all.size} ${if (d.all.size == 1) "code" else "codes"} at last read"
            } ?: "Read, explain and clear"
            val tiles = listOf(
                // before setup, the dashboard has nothing to show: the tile leads into setup instead
                if (Connection.configured(this@PhoneActivity)) Tile("Dashboard", "Gauges and charts, live") { openDash("live") }
                else Tile("Dashboard", "Set up the adapter first") { open(SetupActivity::class.java) },
                Tile("Trouble codes", codes) { open(CodesActivity::class.java) },
                Tile("Drives", if (held == 0) "None recorded yet" else "$held recorded · replay") { open(DrivesActivity::class.java) },
                Tile("Head unit & PC", if (PhoneSync.running) "Syncing…" else "Sync drives with a car screen or computer") { open(DevicesActivity::class.java) },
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

    /** Adapter setup, starting with a check of the saved adapter. */
    private fun checkAdapter() = startActivity(Intent(this, SetupActivity::class.java).putExtra("check", true))

    /** Android's own "turn on Bluetooth?" dialog, or the Bluetooth settings page if that can't be shown. */
    private fun turnOnBluetooth() {
        try { startActivity(Intent(android.bluetooth.BluetoothAdapter.ACTION_REQUEST_ENABLE)) }
        catch (_: Exception) { try { startActivity(Intent(android.provider.Settings.ACTION_BLUETOOTH_SETTINGS)) } catch (_: Exception) { } }
    }

    private fun openWifiSettings() {
        try { startActivity(Intent(android.provider.Settings.ACTION_WIFI_SETTINGS)) } catch (_: Exception) { }
    }

    /** The dashboard (MainActivity) in phone mode; Back returns here. */
    private fun openDash(open: String) {
        // the dashboard asks for a missing permission itself: asking here too would stack two dialogs
        if (Connection.configured(this) && (Settings.get(this).sourceKind == "tcp" || Connection.missingPermissions(this).isEmpty()))
            Connection.connect(this)
        startActivity(Intent(this, MainActivity::class.java).putExtra("phoneDash", true).putExtra("open", open))
    }

    companion object {
        val HOME_VALUES = listOf("speed", "rpm", "coolant", "voltage")
        private val SHORT = mapOf("speed" to "Speed", "rpm" to "Engine", "coolant" to "Coolant", "voltage" to "Battery")
    }
}
