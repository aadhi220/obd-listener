package com.obdl.dash

import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout

/**
 * Guided adapter setup on the phone: Bluetooth or Wi-Fi, then the adapter from a list (paired adapters and a
 * Bluetooth LE scan) or the Wi-Fi address, then [AdapterCheck]. "Use this adapter" saves it and connects.
 */
class SetupActivity : PhoneScreen() {
    private enum class Stage { TYPE, BLUETOOTH, WIFI, CHECK }
    private var stage = Stage.TYPE

    // Bluetooth list: paired adapters, then what the LE scan finds
    private val found = ArrayList<AdapterScan.Found>()
    private var scanning = false
    private var scanNote = ""

    private var wifiAddress = ""
    private var check: AdapterCheck? = null

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        wifiAddress = Settings.get(this).tcp
        intent?.getStringExtra("stage")?.let { if (it == "wifi") stage = Stage.WIFI }
        // Android 13+ hands Back to a callback (apps targeting 16 no longer get onBackPressed)
        if (android.os.Build.VERSION.SDK_INT >= 33)
            onBackInvokedDispatcher.registerOnBackInvokedCallback(android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT) { back() }
    }

    /** Whether the app was connected before a check paused it, and whether the user chose an adapter here. */
    private var wasOn = false
    private var used = false

    /** Leaving setup without choosing goes back to the adapter that was connected before. */
    override fun onDestroy() {
        check?.cancel()
        if (wasOn && !used && isFinishing) Connection.reconnect(this)
        super.onDestroy()
    }

    @Suppress("OVERRIDE_DEPRECATION")
    override fun onBackPressed() = back()

    override fun onBackArrow() = back()

    /** Back steps through the wizard: the check goes back to the list, the list to the type choice. */
    private fun back() {
        when (stage) {
            Stage.TYPE -> finish()
            Stage.BLUETOOTH, Stage.WIFI -> go(Stage.TYPE)
            Stage.CHECK -> { check?.cancel(); go(if (check?.kind == "tcp") Stage.WIFI else Stage.BLUETOOTH) }
        }
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, res: IntArray) {
        super.onRequestPermissionsResult(code, perms, res)
        if (stage == Stage.BLUETOOTH && Connection.missingPermissions(this).isEmpty()) find()
        redrawNow()
    }

    private fun go(s: Stage) {
        stage = s
        if (s == Stage.BLUETOOTH) find()
        redrawNow()
    }

    override fun render() {
        when (stage) {
            Stage.TYPE -> typeStage()
            Stage.BLUETOOTH -> bluetoothStage()
            Stage.WIFI -> wifiStage()
            Stage.CHECK -> checkStage()
        }
    }

    // ------------------------------------------------------------------ 1. adapter type
    private fun typeStage() = with(ui) {
        topBar("Set up your adapter")
        col.addView(muted("Plug the OBD adapter into the car's diagnostic port. It is usually under the dashboard, near the " +
            "steering wheel. Switch the ignition on; the engine can stay off."))
        col.addView(space(16))
        col.addView(choice("Bluetooth adapter", "Most cheap ELM327 adapters. Classic or Bluetooth LE.") { go(Stage.BLUETOOTH) })
        col.addView(choice("Wi-Fi adapter", "The adapter makes its own Wi-Fi network (often called WIFI_OBDII or V-LINK).") { go(Stage.WIFI) })
    }

    private fun choice(title: String, caption: String, onClick: () -> Unit): View = with(ui) {
        column(16, 16).apply {
            addView(title(title)); addView(muted(caption))
            background = android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf((c.ink and 0x00FFFFFF) or 0x22000000), rounded(c.surface, 14f, c.line), rounded(android.graphics.Color.WHITE, 14f))
            isClickable = true; isFocusable = true; contentDescription = "$title. $caption"
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(12) }
        }
    }

    // ------------------------------------------------------------------ 2a. Bluetooth list
    private fun find() {
        if (!Connection.askPermissions(this, forScan = true)) return
        found.clear(); found.addAll(AdapterScan.paired())
        if (scanning) return
        scanning = true; scanNote = ""
        AdapterScan.start(
            onFound = { name, address, _ -> if (found.none { it.address == address }) { found.add(AdapterScan.Found(name, address, "ble")); redraw() } },
            onMessage = { scanNote = it; redraw() },
            onDone = { scanning = false; scanNote = ""; redraw() },
        )
    }

    private fun bluetoothStage() = with(ui) {
        topBar("Choose the adapter")
        if (Connection.missingPermissions(this@SetupActivity).isNotEmpty()) {
            col.addView(card(muted("The app needs the Nearby devices permission to find Bluetooth adapters. It never uses your location."),
                space(10), button("Allow", Ui.Kind.PRIMARY) { find() }))
            return
        }
        val likely = found.filter { AdapterScan.looksLikeObd(it.name) }
        val others = found - likely.toSet()
        if (found.isEmpty()) col.addView(muted(if (scanning) "Looking for adapters…" else "No adapters found yet."))
        if (likely.isNotEmpty()) col.addView(list("Looks like an OBD adapter", likely))
        if (others.isNotEmpty()) col.addView(list(if (likely.isEmpty()) "Bluetooth devices" else "Other devices", others))
        if (scanning) col.addView(caption(scanNote.ifEmpty { "Scanning for Bluetooth LE adapters…" }))
        else col.addView(button("Scan again") { find(); redrawNow() })
        col.addView(space(12))
        col.addView(card(title("Not in the list?"),
            muted("A classic Bluetooth adapter must be paired first: open Bluetooth settings, tap it (names like OBDII or V-LINK), " +
                "enter its PIN (usually 1234 or 0000), then come back here. Bluetooth LE adapters don't pair; they show up in the scan."),
            space(10), button("Open Bluetooth settings") {
                try { startActivity(Intent(android.provider.Settings.ACTION_BLUETOOTH_SETTINGS)) } catch (_: Exception) { }
            }))
    }

    private fun list(heading: String, items: List<AdapterScan.Found>): View = with(ui) {
        card(overline(heading)).apply {
            items.forEachIndexed { i, f ->
                if (i > 0) addView(divider())
                addView(column().apply {
                    addView(body(f.name)); addView(caption("${f.address} · ${if (f.kind == "ble") "Bluetooth LE" else "classic Bluetooth, paired"}"))
                    isClickable = true; isFocusable = true; setPadding(0, dp(6), 0, dp(6))
                    background = android.graphics.drawable.RippleDrawable(
                        android.content.res.ColorStateList.valueOf((c.ink and 0x00FFFFFF) or 0x22000000), null, rounded(android.graphics.Color.WHITE, 8f))
                    setOnClickListener { startCheck(f.kind, f.address) }
                })
            }
        }
    }

    // ------------------------------------------------------------------ 2b. Wi-Fi address
    private fun wifiStage() = with(ui) {
        topBar("Wi-Fi adapter")
        val addr = input(wifiAddress, hint = "192.168.0.10:35000")
        col.addView(card(title("1. Join the adapter's network"),
            muted("Open Wi-Fi settings and connect to the adapter's network (often WIFI_OBDII, V-LINK or OBDII). It has no " +
                "internet; if the phone asks, choose to stay connected."),
            space(10), button("Open Wi-Fi settings") {
                wifiAddress = addr.text.toString().trim()
                try { startActivity(Intent(android.provider.Settings.ACTION_WIFI_SETTINGS)) } catch (_: Exception) { }
            }))
        col.addView(card(title("2. Adapter address"),
            muted("Most Wi-Fi adapters use 192.168.0.10:35000. The adapter's leaflet says if yours differs."),
            space(8), addr, space(10),
            button("Check adapter", Ui.Kind.PRIMARY) { wifiAddress = addr.text.toString().trim(); startCheck("tcp", wifiAddress) }))
    }

    // ------------------------------------------------------------------ 3. adapter check
    private fun startCheck(kind: String, address: String) {
        if (address.isBlank()) return
        check?.cancel()
        if (Connection.on) wasOn = true
        Connection.disconnect()  // the adapter takes one connection at a time
        check = AdapterCheck(applicationContext, kind, address) { if (stage == Stage.CHECK) redraw() }.also { it.isDaemon = true; it.start() }
        stage = Stage.CHECK
        redrawNow()
    }

    private fun checkStage() = with(ui) {
        val c = check ?: run { stage = Stage.TYPE; typeStage(); return }
        topBar("Adapter check")
        col.addView(muted("${when (c.kind) { "ble" -> "Bluetooth LE"; "bt" -> "Classic Bluetooth"; else -> "Wi-Fi" }} adapter ${c.address}"))
        col.addView(space(8))
        val steps = card()
        c.steps.forEachIndexed { i, s ->
            if (i > 0) steps.addView(divider())
            val (word, tone) = when (s.state) {
                AdapterCheck.State.WAITING -> "Waiting" to Ui.Tone.NEUTRAL
                AdapterCheck.State.RUNNING -> "Checking…" to Ui.Tone.ACCENT
                AdapterCheck.State.OK -> "OK" to Ui.Tone.OK
                AdapterCheck.State.WARN -> "Warning" to Ui.Tone.WARN
                AdapterCheck.State.BAD -> "Failed" to Ui.Tone.BAD
                AdapterCheck.State.SKIPPED -> "Skipped" to Ui.Tone.NEUTRAL
            }
            steps.addView(split(body(s.title), badge(word, tone)))
            if (s.detail.isNotEmpty()) steps.addView(caption(s.detail).apply { setPadding(0, dp(4), 0, 0) })
        }
        col.addView(steps)
        if (!c.finished) {
            col.addView(button("Stop") { c.cancel() })
            return
        }
        val tone = when {
            c.steps.all { it.state == AdapterCheck.State.OK } -> Ui.Tone.OK
            c.usable -> Ui.Tone.WARN
            else -> Ui.Tone.BAD
        }
        col.addView(badge(c.verdict, tone).apply { gravity = Gravity.START; setPadding(dp(12), dp(8), dp(12), dp(8)) },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(12) })
        if (c.usable) col.addView(button("Use this adapter", Ui.Kind.PRIMARY) { use(c) })
        col.addView(space(8))
        col.addView(row(
            button("Check again") { startCheck(c.kind, c.address) },
            button("Choose another") { go(if (c.kind == "tcp") Stage.WIFI else Stage.BLUETOOTH) },
        ))
    }

    /** Saves the checked adapter, connects, and goes back to where setup was opened from. */
    private fun use(c: AdapterCheck) {
        val s = Settings.get(this)
        s.sourceKind = c.kind
        if (c.kind == "tcp") s.tcp = c.address else s.bleMac = c.address
        s.autoConnect = true
        s.save(this)
        used = true
        Connection.reconnect(this)
        setResult(RESULT_OK)
        finish()
    }
}
