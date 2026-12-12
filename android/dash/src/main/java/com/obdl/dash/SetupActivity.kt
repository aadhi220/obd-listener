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
    /** Ends the running scan early: a Bluetooth LE connect during a scan fails on many phones. */
    private var stopScan: (() -> Unit)? = null
    /** What the Bluetooth stage last showed, so a change made from quick settings refreshes it. */
    private var shownBt: Boolean? = null
    private var shownLocationOff = false
    /** What the last scan was started under (Bluetooth, permission, Location) and when: refreshes rescan only if it changed. */
    private var scannedFor = ""
    private var scannedAt = 0L

    /** The app's own link, stopping: a check waits until it has let go of the adapter. */
    private var oldPoller: Poller? = null

    private var wifiAddress = ""
    private var check: AdapterCheck? = null

    /** A new check waits while the last one still holds the adapter; [startToken] drops a wait the user left. */
    private var stopping = false
    private var pendingKind = ""
    private var startToken = 0

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        wifiAddress = Settings.get(this).tcp.ifBlank { "192.168.0.10:35000" }  // what most Wi-Fi adapters use
        intent?.getStringExtra("stage")?.let { if (it == "wifi") stage = Stage.WIFI }
        // recreated by the system (font size, language): come back to the same step and remember the old link
        if (b != null) {
            stage = Stage.values().firstOrNull { it.name == b.getString("stage") } ?: stage
            wasOn = b.getBoolean("wasOn"); wifiAddress = b.getString("wifi") ?: wifiAddress
            // the Bluetooth list fills in onResume
        } else if (Connection.on) {
            // the app's own link holds the adapter, and a connected Bluetooth LE adapter stops showing up in a
            // scan: drop it while setting up (leaving without choosing brings it back)
            wasOn = true
            oldPoller = Connection.disconnect()
        }
        // "Check adapter" on the home screen: check the saved adapter straight away (Back goes to its list)
        if (b == null && intent?.getBooleanExtra("check", false) == true && Connection.configured(this)) {
            val s = Settings.get(this)
            if (s.sourceKind == "tcp") startCheck("tcp", s.tcp)
            else if (Connection.missingPermissions(this).isEmpty() && Connection.bluetoothOn() == true) startCheck(s.sourceKind, s.bleMac)
        }
        // Android 13+ hands Back to a callback (apps targeting 16 no longer get onBackPressed)
        if (android.os.Build.VERSION.SDK_INT >= 33)
            onBackInvokedDispatcher.registerOnBackInvokedCallback(android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT) { back() }
    }

    /** Whether the app was connected before a check paused it, and whether the user chose an adapter here. */
    private var wasOn = false
    private var used = false

    /** A check can't survive a recreate: come back to the list it was started from. */
    override fun onSaveInstanceState(out: Bundle) {
        super.onSaveInstanceState(out)
        val kind = check?.kind ?: pendingKind
        out.putString("stage", (if (stage == Stage.CHECK) (if (kind == "tcp") Stage.WIFI else Stage.BLUETOOTH) else stage).name)
        out.putBoolean("wasOn", wasOn); out.putString("wifi", wifiAddress)
    }

    /** Leaving setup without choosing goes back to the adapter that was connected before. */
    override fun onDestroy() {
        endScan()
        check?.cancel()
        if (wasOn && !used && isFinishing) Connection.reconnect(this)
        super.onDestroy()
    }

    @Suppress("OVERRIDE_DEPRECATION")
    override fun onBackPressed() = back()

    /**
     * Light/dark switched: repaint with the new palette in place instead of recreating the screen, so the wizard
     * keeps its step, a running check keeps going and the earlier connection still comes back on leaving.
     */
    override val repaintInPlace = true

    override fun onBackArrow() = back()

    /** Back steps through the wizard: the check goes back to the list, the list to the type choice. */
    private fun back() {
        when (stage) {
            Stage.TYPE -> finish()
            Stage.BLUETOOTH, Stage.WIFI -> go(Stage.TYPE)
            Stage.CHECK -> stopCheck()
        }
    }

    /** Stops the check (or a check waiting to start) and goes back to the list at once. */
    private fun stopCheck() {
        startToken++
        val kind = check?.kind ?: pendingKind
        check?.cancel()
        stopping = false
        go(if (kind == "tcp") Stage.WIFI else Stage.BLUETOOTH)
    }

    /** The permission dialog was answered with no. */
    private var permDenied = false

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, res: IntArray) {
        super.onRequestPermissionsResult(code, perms, res)
        Connection.permissionResult(this, code, res)
        permDenied = Connection.missingPermissions(this, forScan = true).isNotEmpty()
        if (stage == Stage.BLUETOOTH && !permDenied) find()
        // Android 11 and older: Location only gates the scan, so paired classic adapters still list without it
        else if (stage == Stage.BLUETOOTH && Connection.bluetoothOn() == true) addPaired()
        redrawNow()
    }

    /**
     * Coming back from app settings, Bluetooth settings or the "turn on Bluetooth" dialog: refresh the list, so a
     * permission just given, Bluetooth just switched on or an adapter just paired shows at once. Never asks for
     * permissions here (the dialog itself pauses and resumes the screen).
     */
    override fun onResume() {
        refreshBluetooth()
        super.onResume()
        registerReceiver(btChanged, android.content.IntentFilter(android.bluetooth.BluetoothAdapter.ACTION_STATE_CHANGED))
    }

    override fun onPause() {
        try { unregisterReceiver(btChanged) } catch (_: Exception) { }
        super.onPause()
    }

    /** Bluetooth switched on or off from quick settings: the shade doesn't pause the screen, so listen for it. */
    private val btChanged = object : android.content.BroadcastReceiver() {
        override fun onReceive(c: android.content.Context?, i: Intent?) {
            if (stage == Stage.BLUETOOTH) { refreshBluetooth(); redrawNow() }
        }
    }

    /** Back from the quick-settings shade: redraw if Bluetooth or Location changed there. */
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || stage != Stage.BLUETOOTH) return
        if (Connection.bluetoothOn() != shownBt || Connection.locationOffBlocksScan(this) != shownLocationOff) {
            refreshBluetooth(); redrawNow()
        }
    }

    /**
     * Lists the adapters again. Never asks for permissions. Paired adapters always refresh (one may have just been
     * paired in settings); a new scan starts only if what it depends on changed or the last one is old, because
     * Android ignores scans started too often.
     */
    private fun refreshBluetooth() {
        if (stage != Stage.BLUETOOTH) return
        if (Connection.bluetoothOn() != true) { scannedFor = ""; return }  // turned off: scan again once it is back on
        val permOk = Connection.missingPermissions(this, forScan = true).isEmpty()
        // Android 12+ needs Nearby devices even to list paired devices
        if (!permOk && android.os.Build.VERSION.SDK_INT >= 31) return
        addPaired()
        if (!permOk) return
        permDenied = false
        if (!scanning && (scanSig() != scannedFor || android.os.SystemClock.elapsedRealtime() - scannedAt > 60_000)) find()
    }

    private fun scanSig() = "${Connection.bluetoothOn()}|${Connection.missingPermissions(this, forScan = true).isEmpty()}|" +
        "${Connection.locationOffBlocksScan(this)}"

    /** Adds paired adapters not in the list yet, at the top, keeping what a scan found. */
    private fun addPaired() {
        AdapterScan.paired().asReversed().forEach { p -> if (found.none { it.address.equals(p.address, ignoreCase = true) }) found.add(0, p) }
    }

    private fun endScan() { stopScan?.invoke(); stopScan = null }

    private fun go(s: Stage) {
        if (stage == Stage.BLUETOOTH && s != Stage.BLUETOOTH) endScan()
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
        // no Bluetooth at all: don't ask for a permission it can't use (the stage offers Wi-Fi instead)
        if (Connection.bluetoothOn() == null) return
        if (!Connection.askPermissions(this, forScan = true)) {
            // Android 11 and older: no Location means no scan, but paired classic adapters still connect
            if (android.os.Build.VERSION.SDK_INT < 31 && Connection.bluetoothOn() == true) addPaired()
            return
        }
        if (Connection.bluetoothOn() != true) return  // the Bluetooth stage shows a card for that
        // a scan already running keeps going (and keeps what it found): restarting it counts against Android's limit
        if (scanning) { addPaired(); return }
        found.clear(); found.addAll(AdapterScan.paired())
        scanning = true; scanNote = ""
        scannedFor = scanSig(); scannedAt = android.os.SystemClock.elapsedRealtime()
        stopScan = AdapterScan.start(
            onFound = { name, address, _ -> if (found.none { it.address == address }) { found.add(AdapterScan.Found(name, address, "ble")); redraw() } },
            // the progress line is shown by the stage itself; keep only problems, so they stay on screen after the scan
            onMessage = { if (!it.startsWith("Scanning")) { scanNote = it; redraw() } },
            onDone = { scanning = false; stopScan = null; if (!isDestroyed) redraw() },
        )
    }

    /** The adapter saved in settings, if it is a Bluetooth one: listed first, so it can always be checked again. */
    private fun savedAdapter(): AdapterScan.Found? {
        val s = Settings.get(this)
        if (s.sourceKind == "tcp" || s.bleMac.isBlank()) return null
        val name = found.firstOrNull { it.address.equals(s.bleMac, ignoreCase = true) }?.name ?: "Saved adapter"
        return AdapterScan.Found(name, s.bleMac, s.sourceKind)
    }

    private fun bluetoothStage() = with(ui) {
        topBar("Choose the adapter")
        shownBt = Connection.bluetoothOn()
        shownLocationOff = Connection.locationOffBlocksScan(this@SetupActivity)
        if (shownBt == null) {
            col.addView(card(title("No Bluetooth"), muted("This device has no Bluetooth. Use a Wi-Fi adapter instead."), space(10),
                button("Choose Wi-Fi adapter", Ui.Kind.PRIMARY) { go(Stage.WIFI) }))
            return
        }
        val scanAllowed = Connection.missingPermissions(this@SetupActivity, forScan = true).isEmpty()
        if (!scanAllowed && android.os.Build.VERSION.SDK_INT >= 31) {
            col.addView(permissionCard(permDenied) { find() })
            return
        }
        when (shownBt) {
            false -> {
                col.addView(card(title("Bluetooth is off"), muted("Turn it on to find your adapter."), space(10),
                    button("Turn on Bluetooth", Ui.Kind.PRIMARY) {
                        // the list refreshes in onResume once Bluetooth is on
                        try { startActivity(Intent(android.bluetooth.BluetoothAdapter.ACTION_REQUEST_ENABLE)) }
                        catch (_: Exception) { try { startActivity(Intent(android.provider.Settings.ACTION_BLUETOOTH_SETTINGS)) } catch (_: Exception) { } }
                    }))
                return
            }
            else -> {}
        }
        // Android 6 to 11: Location is needed only for the scan; paired classic adapters stay listed below
        if (!scanAllowed) {
            col.addView(scanPermissionCard())
            col.addView(space(12))
        }
        if (shownLocationOff && scanAllowed) {
            col.addView(card(title("Turn on Location"),
                muted("On this Android version, Bluetooth LE adapters only show up while Location is on. The app doesn't use your location."),
                space(10), button("Open Location settings", Ui.Kind.PRIMARY) {
                    try { startActivity(Intent(android.provider.Settings.ACTION_LOCATION_SOURCE_SETTINGS)) } catch (_: Exception) { }
                }))
            col.addView(space(12))
        }
        val saved = savedAdapter()
        if (saved != null) col.addView(list("Your adapter", listOf(saved)))
        val rest = found.filter { !it.address.equals(saved?.address, ignoreCase = true) }
        val likely = rest.filter { AdapterScan.looksLikeObd(it.name) }
        val others = rest - likely.toSet()
        if (rest.isEmpty()) col.addView(muted(when {
            !scanAllowed && saved == null -> "No paired adapters. Pair a classic adapter in Bluetooth settings (see below), " +
                "or allow Location to scan for Bluetooth LE adapters."
            !scanAllowed -> "No other paired adapters. To check your adapter, tap it above."
            scanning -> "Looking for adapters…"
            saved != null -> "No other adapters found. To check your adapter, tap it above."
            else -> "Nothing found. Check the adapter is in the car's port and its light is on (some need the ignition on). " +
                "A classic Bluetooth adapter must be paired first; see below. Then tap Scan again."
        }))
        if (likely.isNotEmpty()) col.addView(list("Looks like an OBD adapter", likely))
        if (others.isNotEmpty()) col.addView(list(if (likely.isEmpty()) "Bluetooth devices" else "Other devices", others))
        if (!scanAllowed) { /* the permission card above starts the scan */ }
        else if (scanning) col.addView(caption("Scanning for Bluetooth LE adapters…"))
        else {
            if (scanNote.isNotEmpty()) col.addView(caption(scanNote))
            col.addView(button("Scan again") { find(); redrawNow() })
        }
        col.addView(space(12))
        col.addView(card(title("Not in the list?"),
            muted("A classic Bluetooth adapter must be paired first: open Bluetooth settings, tap it (names like OBDII or V-LINK), " +
                "enter its PIN (usually 1234 or 0000), then come back here. It shows up in the list. Bluetooth LE adapters don't pair; they show up in the scan."),
            space(8),
            muted("An adapter that the head unit or another app is connected to doesn't show up. Close that app or switch the head unit off, then tap Scan again."),
            space(10), button("Open Bluetooth settings") {
                try { startActivity(Intent(android.provider.Settings.ACTION_BLUETOOTH_SETTINGS)) } catch (_: Exception) { }
            }))
    }

    /** Android 6 to 11: the Location permission card, worded as what it is, needed only to scan for LE adapters. */
    private fun scanPermissionCard(): View = with(ui) {
        val why = "Location is needed only to scan for Bluetooth LE adapters. The app never reads or stores your location. " +
            "A paired classic adapter works without it: tap it below."
        if (Connection.permissionBlocked(this@SetupActivity, forScan = true))
            card(title("Location permission is off"), muted(why), space(6), muted(Connection.permissionBlockedText()), space(10),
                button("Open app settings", Ui.Kind.PRIMARY) { Connection.openAppSettings(this@SetupActivity) })
        else card(title("Scan for Bluetooth LE adapters"),
            muted(why + if (permDenied) "\nThe permission wasn't given. Tap Allow, then choose Allow in the dialog." else ""),
            space(10), button("Allow", Ui.Kind.PRIMARY) { find() })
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
        val addrHelp = caption(TcpAddress.HELP).apply { setTextColor(c.bad); visibility = View.GONE }
        // keep what is typed, so leaving the app and coming back doesn't reset it
        addr.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(t: CharSequence?, a: Int, b: Int, d: Int) {}
            override fun onTextChanged(t: CharSequence?, a: Int, b: Int, d: Int) {}
            override fun afterTextChanged(e: android.text.Editable?) {
                wifiAddress = addr.text.toString().trim()
                if (addrHelp.visibility == View.VISIBLE && TcpAddress.normalise(wifiAddress) != null) addrHelp.visibility = View.GONE
            }
        })
        col.addView(card(title("1. Join the adapter's network"),
            muted("Open Wi-Fi settings and connect to the adapter's network (often WIFI_OBDII, V-LINK or OBDII). It has no " +
                "internet; if the phone asks, choose to stay connected."),
            space(10), button("Open Wi-Fi settings") {
                wifiAddress = addr.text.toString().trim()
                try { startActivity(Intent(android.provider.Settings.ACTION_WIFI_SETTINGS)) } catch (_: Exception) { }
            }))
        col.addView(card(title("2. Adapter address"),
            muted("Most Wi-Fi adapters use 192.168.0.10:35000. The adapter's leaflet says if yours differs."),
            space(8), addr, addrHelp, space(10),
            button("Check adapter", Ui.Kind.PRIMARY) {
                val a = TcpAddress.normalise(addr.text.toString())
                if (a == null) { addrHelp.visibility = View.VISIBLE; return@button }
                wifiAddress = a
                if (addr.text.toString().trim() != a) addr.setText(a)
                startCheck("tcp", a)
            }))
    }

    // ------------------------------------------------------------------ 3. adapter check
    private fun startCheck(kind: String, address: String, waited: Boolean = false) {
        if (address.isBlank()) return
        endScan()
        val old = check
        old?.cancel()
        if (Connection.on) wasOn = true
        Connection.disconnect()?.let { oldPoller = it }  // the adapter takes one connection at a time
        val poller = oldPoller?.takeIf { it.isAlive }
        // wait until the last check and the app's own link have let go of the adapter
        if (((old != null && old.isAlive) || poller != null) && !waited) {
            val token = ++startToken
            stopping = true; pendingKind = kind; check = null
            stage = Stage.CHECK
            redrawNow()
            Thread({
                try {
                    val end = System.currentTimeMillis() + 25_000
                    old?.join(25_000)
                    poller?.join(maxOf(1L, end - System.currentTimeMillis()))
                } catch (_: InterruptedException) { }
                runOnUiThread {
                    if (token != startToken || isFinishing || isDestroyed) return@runOnUiThread
                    stopping = false
                    startCheck(kind, address, waited = true)
                }
            }, "check-wait").apply { isDaemon = true; start() }
            return
        }
        startToken++
        stopping = false
        oldPoller = null
        check = AdapterCheck(applicationContext, kind, address) { if (stage == Stage.CHECK) redraw() }.also { it.isDaemon = true; it.start() }
        stage = Stage.CHECK
        redrawNow()
    }

    private fun checkStage() = with(ui) {
        if (stopping) {
            topBar("Adapter check")
            col.addView(muted("Waiting for the last connection to the adapter to close…"))
            col.addView(space(8))
            col.addView(button("Stop") { stopCheck() })
            return
        }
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
            col.addView(button("Stop") { stopCheck() })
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
        // a Wi-Fi link that failed is most often the phone on the wrong network: offer the settings right here
        if (c.kind == "tcp" && c.link.state == AdapterCheck.State.BAD) {
            col.addView(space(8))
            col.addView(button("Open Wi-Fi settings") { try { startActivity(Intent(android.provider.Settings.ACTION_WIFI_SETTINGS)) } catch (_: Exception) { } })
        }
        col.addView(space(8))
        col.addView(row(
            button("Check again") { startCheck(c.kind, c.address) },
            button(if (c.kind == "tcp") "Change address" else "Choose another") { go(if (c.kind == "tcp") Stage.WIFI else Stage.BLUETOOTH) },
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
