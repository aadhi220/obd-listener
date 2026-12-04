package com.obdl.dash

import android.app.Activity
import android.app.Dialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import com.obdl.obd.Vehicle

class MainActivity : Activity() {
    private lateinit var dash: DashView
    private val ui = Handler(Looper.getMainLooper())

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        applyIntent(intent)
        phoneDash = intent?.getBooleanExtra("phoneDash", false) == true
        // phone first: a new install on a phone goes straight to the phone screens; a device that looks like a
        // head unit gets asked
        if (Settings.get(this).mode == "" && !looksLikeHeadUnit()) { val s = Settings.get(this); setMode(s, Settings.PHONE); s.save(this) }
        if (Settings.get(this).mode == Settings.PHONE && !phoneDash) { openPhoneMode(); return }
        setOrientation()
        dash = DashView(this, ::openSettings) { Connection.request("dtc") }
        setContentView(dash)
        loadLayout()
        if (phoneDash) { startPhoneDash(intent?.getStringExtra("open"), intent?.getStringExtra("file")); return }
        if (Settings.get(this).mode == "") { ui.post { pickMode() }; return }
        startHeadUnit()
        if (intent?.getBooleanExtra("pair", false) == true) ui.post { showPairQr() }
        replayExtra(intent)
    }

    /**
     * The dashboard on a phone, opened from the phone screen: full screen (no dead strip), no sync listener,
     * Back returns to the phone screen. open = "live" (connect to the adapter), "replay" or "codes".
     */
    private var phoneDash = false
    private var phoneOpen: String? = null

    private fun startPhoneDash(open: String?, file: String? = null) {
        phoneOpen = open
        started = true
        when (open) {
            "replay" -> ui.post { file?.let { java.io.File(it) }?.takeIf { it.isFile }?.let { startReplay(it) } ?: pickReplay(null) }
            "codes" -> { ensurePermissions(); Connection.connect(this); ui.post { showCodes() } }
            // keep the link the phone's home screen made, if any
            else -> { ensurePermissions(); Connection.connect(this) }
        }
    }

    /** The head unit is always landscape; a phone's dashboard turns with the phone (portrait reflows the layout). */
    private fun setOrientation() {
        requestedOrientation = if (phoneDash) android.content.pm.ActivityInfo.SCREEN_ORIENTATION_FULL_USER
            else android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
    }

    /** No phone radio and a landscape screen: most likely a car head unit. */
    private fun looksLikeHeadUnit() = !packageManager.hasSystemFeature(PackageManager.FEATURE_TELEPHONY) &&
        resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE

    /** --es replay drive-20261124-020946.csv (or "latest") starts a replay; handy for testing. */
    private fun replayExtra(i: Intent?) {
        val name = i?.getStringExtra("replay") ?: return
        val files = ReplayData.list(Recorder.dir(this))
        (if (name == "latest") files.firstOrNull() else files.firstOrNull { it.name == name })?.let { startReplay(it) }
    }

    private fun startHeadUnit() { started = true; ensurePermissions(); restartPoller(); startSync(); checkForUpdate() }

    /** Lets the build's extensions start their work (the GitHub build's quiet update check rings the status dot). */
    private fun checkForUpdate() { Extensions.started(this) { if (::dash.isInitialized) dash.invalidate() } }

    /** Phone sync listener: lives as long as the app (like the OBD poller), so it works behind Open Head Unit too. */
    private var sync: SyncServer? = null
    private fun startSync() { if (sync == null) sync = SyncServer(applicationContext).also { it.start() } }
    private var started = false

    private fun openPhoneMode() { startActivity(Intent(this, PhoneActivity::class.java)); finish() }

    override fun onNewIntent(i: Intent) {
        super.onNewIntent(i)
        if (!applyIntent(i)) return
        if (i.getBooleanExtra("phoneDash", false)) {
            phoneDash = true; setIntent(i); setOrientation(); loadLayout()
            endReplay(); startPhoneDash(i.getStringExtra("open"), i.getStringExtra("file")); return
        }
        if (Settings.get(this).mode == Settings.PHONE) { Connection.disconnect(); openPhoneMode(); return }
        loadLayout(); if (started) restartPoller()
        if (i.getBooleanExtra("pair", false)) showPairQr()
        replayExtra(i)
    }

    /** adb shell am start -n com.obdl.dash/.MainActivity --es source tcp --es tcp HOST:PORT (handy for testing). */
    private fun applyIntent(i: Intent?): Boolean {
        val e = i?.extras ?: return false
        val s = Settings.get(this)
        e.getString("source")?.let { s.sourceKind = it }
        e.getString("tcp")?.let { s.tcp = it }
        e.getString("ble")?.let { s.bleMac = it }
        e.getString("layout")?.let { s.layout = it }
        e.getString("dash")?.let { s.dashUrl = it }
        // "safearea" = unusable part of each side, "left,top,right,bottom" in percent (0,0,0,30) or fractions;
        // "safe" = the bottom side only (older form)
        e.getString("safearea")?.let { SafeArea.parse(it) }?.let { s.safe = it }
        e.getString("safe")?.toFloatOrNull()?.let { s.safe = s.safe.withSide(3, if (it > 1f) it / 100f else it) }
        e.getString("record")?.let { s.record = it == "1" || it.equals("true", true) }
        e.getString("mode")?.let { if (it == Settings.HEAD_UNIT || it == Settings.PHONE) setMode(s, it) }
        Extensions.extras(this, e)
        s.save(this)
        return true
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) immersive()
    }

    override fun onResume() { super.onResume(); immersive(); Extensions.resumed(this) }

    @Suppress("DEPRECATION")
    private fun immersive(v: View = window.decorView) {
        v.systemUiVisibility = (View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
            or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
            or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN)
    }

    private fun loadLayout() {
        val s = Settings.get(this)
        Vehicle.load(this)  // the car's gear ratios and engine data for the derived channels
        Recorder.enabled = s.record
        dash.safe = if (phoneDash) SafeArea.NONE else s.safe  // a phone screen has no dead edges
        dash.allowPortrait = phoneDash
        // phones start on the full-screen PC-size layout instead of the head unit's short one
        val names = LayoutStore.names(this)
        var name = if (phoneDash && s.layout.endsWith("-headunit") && s.layout.removeSuffix("-headunit") in names)
            s.layout.removeSuffix("-headunit") else s.layout
        // a layout that is no longer bundled (older versions had others) falls back to the everyday one
        if (name !in names) name = if (phoneDash) LayoutStore.DEFAULT_PHONE else LayoutStore.DEFAULT
        dash.layout = try { LayoutStore.load(this, name) } catch (_: Exception) {
            names.firstOrNull()?.let { LayoutStore.load(this, it) }
        }
    }

    private fun restartPoller() {
        endReplay()
        Connection.reconnect(this)
    }

    /** On a phone the connection belongs to the phone screens, which stay open behind the dashboard. */
    override fun onDestroy() {
        // only a head unit that actually started owns the connection; a launch that just hands over to the phone
        // screens must not cut the link they open
        if (started && !phoneDash) { Connection.disconnect(); Recorder.stop() }
        player?.shutdown(); sync?.shutdown(); ui.removeCallbacksAndMessages(null); super.onDestroy()
    }

    // ------------------------------------------------------------------ replay of recorded drives
    private var player: ReplayPlayer? = null

    /** Stops live polling (and so the current recording) and plays the file with a timeline bar. */
    private fun startReplay(f: java.io.File, status: TextView? = null, onStarted: () -> Unit = {}) {
        status?.text = "loading ${f.name}…"
        Thread {
            val data = try { ReplayData.load(f) } catch (e: Exception) {
                ui.post { status?.text = "can't replay ${f.name}: ${e.message}" }; return@Thread
            }
            ui.post {
                Connection.disconnect()
                endReplay()
                Store.clear(); Store.dtc = null
                val pl = ReplayPlayer(data).also { it.isDaemon = true }
                player = pl
                dash.onReplayExit = { exitReplay() }
                dash.replay = pl
                pl.start()
                onStarted()
            }
        }.start()
    }

    /** ✕ on the replay bar: back to the phone screen if that is where the replay was opened, else live data. */
    private fun exitReplay() { if (phoneDash && phoneOpen == "replay") finish() else restartPoller() }

    private fun endReplay() {
        val pl = player ?: return
        pl.shutdown()
        try { pl.join(500) } catch (_: InterruptedException) { }
        player = null; Store.clock = null
        if (::dash.isInitialized) dash.replay = null
    }

    /** Recordings on this device; on a phone also the drives collected from head units. */
    private fun replayFiles(): List<java.io.File> {
        val own = ReplayData.list(Recorder.dir(this))
        if (!phoneDash) return own
        val collected = java.io.File(getExternalFilesDir(null) ?: filesDir, "drives").listFiles().orEmpty()
            .filter { it.isDirectory }.flatMap { ReplayData.list(it) }
        return (own + collected).sortedByDescending { it.name.removePrefix("drive-") }
    }

    private fun pickReplay(settings: Dialog?) {
        val files = replayFiles().take(60)
        topDialog { col, d ->
            col.addView(label("Replay a drive", 20, "#e8ecf2"))
            col.addView(label("Live data and recording pause while replaying. Tap ✕ on the replay bar to go back."))
            val status = label("")
            col.addView(status)
            if (files.isEmpty()) col.addView(label(if (phoneDash) "No drives on this phone yet: sync with the head unit, or record one with the live dashboard." else "No recordings on this unit yet."))
            val fmt = java.text.SimpleDateFormat("d MMM yyyy  HH:mm", java.util.Locale.US)
            val nameFmt = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US)
            for (f in files) {
                val whenText = try { fmt.format(nameFmt.parse(f.name.removePrefix("drive-").removeSuffix(".csv"))!!) } catch (_: Exception) { f.name }
                val kb = f.length() / 1024
                val tag = when { f.parentFile?.name == "uploaded" -> "  ·  uploaded"; f.parentFile?.parentFile?.name == "drives" -> "  ·  from head unit"; else -> "" }
                col.addView(btn("$whenText  ·  ${if (kb >= 1024) "%.1f MB".format(kb / 1024.0) else "$kb KB"}$tag") {
                    startReplay(f, status) { d.dismiss(); settings?.dismiss() }
                })
            }
            col.addView(btn("Close") { d.dismiss(); if (phoneDash && phoneOpen == "replay" && player == null) finish() })
        }
    }

    private fun ensurePermissions() { Connection.askPermissions(this) }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, res: IntArray) {
        super.onRequestPermissionsResult(code, perms, res)
        restartPoller()
    }

    // ------------------------------------------------------------------ settings panel (top of the screen only)
    private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private fun topDialog(build: (LinearLayout, Dialog) -> Unit): Dialog {
        val d = Dialog(this, android.R.style.Theme_Black_NoTitleBar)
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(14), dp(20), dp(14)) }
        build(col, d)
        val scroll = ScrollView(this).apply { addView(col); setBackgroundColor(kit.c.surface) }
        d.setContentView(scroll)
        fitToSafeArea(d)  // never reaches the unusable edges
        d.window?.apply {
            setBackgroundDrawable(ColorDrawable(kit.c.surface))
            addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
            // show without stealing focus first, so the system bars don't pop up over the dashboard
            addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
        }
        d.setOnDismissListener { immersive() }
        d.show()
        d.window?.let { immersive(it.decorView); it.clearFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE) }
        return d
    }

    /** The safe area in screen pixels (the whole screen on a phone). */
    private fun safeRect(): android.graphics.Rect {
        val root = window.decorView
        val w = if (root.width > 0) root.width else resources.displayMetrics.widthPixels
        val h = if (root.height > 0) root.height else resources.displayMetrics.heightPixels
        val a = if (phoneDash) SafeArea.NONE else Settings.get(this).safe
        return android.graphics.Rect((w * a.left).toInt(), (h * a.top).toInt(), (w * (1 - a.right)).toInt(), (h * (1 - a.bottom)).toInt())
    }

    /** Places a dialog window exactly over the safe area. */
    private fun fitToSafeArea(d: Dialog) {
        val safe = safeRect()
        d.window?.apply {
            setGravity(Gravity.TOP or Gravity.START)
            attributes = attributes.apply { x = safe.left; y = safe.top }
            setLayout(safe.width(), safe.height())
        }
    }

    /** Full-screen safe-area editor; saves straight to the settings and redraws the dashboard. */
    private fun editSafeArea(onSaved: (SafeArea) -> Unit = {}) {
        val d = Dialog(this, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        d.setContentView(SafeAreaEditor(this, Settings.get(this).safe) { area ->
            if (area != null) {
                val s = Settings.get(this); s.safe = area; s.save(this)
                dash.safe = area; onSaved(area)
            }
            d.dismiss()
        })
        d.window?.apply {
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
            addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
        }
        d.setOnDismissListener { immersive() }
        d.show()
        d.window?.let { immersive(it.decorView); it.clearFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE) }
    }

    /** Dialog design system (Ui.kt), always dark: the dashboard is used in the car at night. */
    private val kit by lazy { Ui(this, dark = true) }
    private val HEADING = "#e8ecf2"; private val BODY = "#c9d1dc"
    private fun label(s: String, size: Int = 16, color: String = "") = TextView(this).apply {
        text = s; textSize = (if (color == HEADING) size else minOf(size, 16)).toFloat()
        setTextColor(when (color) { HEADING, BODY -> kit.c.ink; else -> kit.c.ink2 })
        if (color == HEADING) typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
        setLineSpacing(0f, 1.15f)
        setPadding(0, dp(if (color == HEADING) 12 else 6), 0, dp(4))
    }
    private fun btn(s: String, kind: Ui.Kind = Ui.Kind.SECONDARY, f: () -> Unit) = kit.button(s, kind, f).apply {
        // stacked buttons get a gap; row() replaces these params for side-by-side buttons
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) }
    }
    private fun row(vararg v: View) = kit.row(*v).apply { setPadding(0, dp(4), 0, dp(4)) }
    private fun edit(s: String, numeric: Boolean = false) = kit.input(s, numeric)
    private fun check(s: String, on: Boolean) = android.widget.CheckBox(this).apply {
        text = s; textSize = 15f; setTextColor(kit.c.ink); isChecked = on
        buttonTintList = android.content.res.ColorStateList.valueOf(kit.c.accent)
    }
    private fun openSettings() {
        val s = Settings.get(this)
        topDialog { col, d ->
            col.addView(label("Settings", 20, "#e8ecf2")); col.addView(label("${Store.state} · ${Store.source}"))
            Extensions.all.forEach { x -> x.section(this, kit)?.let { col.addView(it) } }
            val kinds = RadioGroup(this).apply { orientation = RadioGroup.HORIZONTAL }
            val rBle = RadioButton(this).apply { text = "Bluetooth OBD adapter"; textSize = 15f; setTextColor(kit.c.ink); buttonTintList = android.content.res.ColorStateList.valueOf(kit.c.accent); id = View.generateViewId() }
            val rTcp = RadioButton(this).apply { text = "Wi-Fi adapter"; textSize = 15f; setTextColor(kit.c.ink); buttonTintList = android.content.res.ColorStateList.valueOf(kit.c.accent); id = View.generateViewId() }
            kinds.addView(rBle); kinds.addView(rTcp)
            kinds.check(if (s.sourceKind == "tcp") rTcp.id else rBle.id)
            col.addView(kinds)
            btKind = if (s.sourceKind == "ble") "ble" else "bt"
            val mac = kit.input(s.bleMac, hint = "Tap Find to choose your adapter"); val found = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            val kindLabel = label(kindText())
            col.addView(label("Bluetooth adapter address")); col.addView(row(mac, btn("Find") { scan(found, mac, kindLabel) })); col.addView(kindLabel); col.addView(found)
            col.addView(label("A classic Bluetooth adapter must be paired with this unit first, in Android's Bluetooth settings (PIN usually 1234 or 0000)."))
            val tcp = edit(s.tcp)
            col.addView(label("Wi-Fi adapter (host:port)")); col.addView(tcp)
            val names = LayoutStore.names(this)
            val spin = Spinner(this).apply {
                adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, names)
                setSelection(maxOf(0, names.indexOf(s.layout)))
            }
            col.addView(label("Layout")); col.addView(spin)
            val url = edit(s.dashUrl); val syncMsg = label("")
            col.addView(label("PC dashboard address (to sync layouts)"))
            col.addView(row(url, btn("Sync layouts") {
                syncMsg.text = "syncing…"
                Thread {
                    val msg = try { "synced: " + LayoutStore.sync(this, url.text.toString()).joinToString(", ") } catch (e: Exception) { "sync failed: ${e.message}" }
                    ui.post {
                        syncMsg.text = msg
                        spin.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, LayoutStore.names(this))
                    }
                }.start()
            }))
            col.addView(syncMsg)
            // the car's numbers for the estimated gear and the fuel estimate (Sync layouts also brings them from the PC)
            val car = Vehicle.load(this)
            col.addView(label("Your car", 18, "#e8ecf2"))
            col.addView(label("Gear ratios: km/h at 1000 rpm in each gear, first gear first (the PC dashboard can measure them)"))
            val carGears = kit.input(car.gearsText(), hint = "e.g. 7.2 13.6 20.2 28.3 34.0")
            col.addView(carGears)
            val carDisp = kit.input(if (car.displacementL > 0) car.displacementL.toString() else "", hint = "Engine size in litres, e.g. 1.2")
                .apply { inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL }
            val fuels = Vehicle.FUELS.keys.toList()
            val carFuel = Spinner(this).apply {
                adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item,
                    listOf("Petrol (E0)", "Petrol E10", "Petrol E20"))
                setSelection(maxOf(0, fuels.indexOf(car.fuel)))
            }
            col.addView(row(carDisp, carFuel))
            if (!phoneDash) {
                col.addView(label("Safe area", 18, "#e8ecf2"))
                val safeInfo = label("Usable part of the screen: ${s.safe.describe()} left out. Nothing is drawn or tapped outside it.")
                if (s.safe.isNone()) safeInfo.text = "Usable part of the screen: the whole screen."
                col.addView(safeInfo)
                col.addView(btn("Edit safe area (all four sides)") {
                    editSafeArea { a ->
                        safeInfo.text = if (a.isNone()) "Saved: the whole screen is used." else "Saved: ${a.describe()} left out."
                        fitToSafeArea(d)
                    }
                })
            }
            col.addView(label("Drive recording", 18, "#e8ecf2"))
            val rec = check("Record every drive (tap REC · MARK on the dashboard to mark a moment)", s.record)

            col.addView(rec)
            val recInfo = label(Recorder.summary(this))
            col.addView(recInfo)
            if (!phoneDash) col.addView(btn("Upload recordings to PC dashboard") {
                recInfo.text = "uploading…"
                val target = url.text.toString()
                Thread {
                    val msg = try { Recorder.upload(this, target) } catch (e: Exception) { "upload failed: ${e.message}" }
                    ui.post { recInfo.text = msg + "\n" + Recorder.summary(this) }
                }.start()
            })
            col.addView(btn("Replay a drive (timeline, seek, MARKs)") { pickReplay(d) })
            col.addView(row(
                btn("Read codes") { d.dismiss(); showCodes() },
                btn("Clear codes…", Ui.Kind.DANGER) { confirmClear() },
            ))
            if (phoneDash) col.addView(btn("Back to the phone screen") { d.dismiss(); finish() }) else syncSection(col, d)
            col.addView(row(
                btn("Apply", Ui.Kind.PRIMARY) {
                    s.sourceKind = if (kinds.checkedRadioButtonId == rBle.id) btKind else "tcp"
                    s.bleMac = mac.text.toString().trim(); s.tcp = tcp.text.toString().trim()
                    s.layout = spin.selectedItem?.toString() ?: s.layout; s.dashUrl = url.text.toString().trim()
                    s.safe = Settings.get(this).safe  // saved by the safe-area editor; keep it
                    s.record = rec.isChecked
                    Vehicle.save(this, carGears.text.toString(), carDisp.text.toString(), fuels[carFuel.selectedItemPosition.coerceAtLeast(0)])
                    s.save(this); d.dismiss(); loadLayout(); ensurePermissions(); restartPoller()
                },
                btn("Close") { d.dismiss() },
            ))
        }
    }

    // ------------------------------------------------------------------ mode picker and phone pairing
    private fun setMode(s: Settings, mode: String) {
        if (s.deviceName == Settings.defaultName(s.mode)) s.deviceName = Settings.defaultName(mode)
        s.mode = mode
    }

    /** First launch: one tap, all in the top of the screen. */
    private fun pickMode() {
        topDialog { col, d ->
            d.setCancelable(false)
            col.addView(label("How will you use this device?", 22, "#e8ecf2"))
            col.addView(label("You can change this later in settings."))
            col.addView(btn("Head unit in the car: dashboard, OBD adapter, drive recording", Ui.Kind.PRIMARY) {
                val s = Settings.get(this); setMode(s, Settings.HEAD_UNIT); s.save(this); d.dismiss(); startHeadUnit()
            })
            col.addView(btn("Phone: carries drives from the head unit to a laptop, layouts back") {
                val s = Settings.get(this); setMode(s, Settings.PHONE); s.save(this); d.dismiss(); openPhoneMode()
            })
        }
    }

    private fun syncStatus(): String {
        val sv = sync ?: return "Sync listener: off"
        if (!sv.running) return "Sync listener: not running · ${sv.lastError}"
        val ips = SyncServer.addresses().joinToString(", ") { "$it:${Pairing.PORT}" }.ifEmpty { "no network" }
        val mdns = if (sv.advertised.isNotEmpty()) "visible as “${sv.advertised}”" else "not advertised${if (sv.lastError.isNotEmpty()) " (${sv.lastError})" else ""}"
        return "Sync listener: $ips  ·  $mdns  ·  ${sv.requests.get()} requests"
    }

    private fun syncSection(col: LinearLayout, settings: Dialog) {
        val s = Settings.get(this)
        col.addView(label("Phone sync", 18, "#e8ecf2"))
        col.addView(label("This head unit: ${s.deviceName}  ·  id ${s.deviceId.take(8)}"))
        col.addView(label(syncStatus()))
        val phones = Pairing.peers(this, Pairing.PHONES)
        if (phones.isEmpty()) col.addView(label("No phones paired yet."))
        phones.forEach { p ->
            val seen = if (p.lastSeen > 0) "  ·  last sync " + java.text.SimpleDateFormat("d MMM HH:mm", java.util.Locale.US).format(java.util.Date(p.lastSeen)) else "  ·  not synced yet"
            col.addView(row(label("${p.name}  ·  id ${p.id.take(8)}$seen", 16, "#e8ecf2"),
                btn("Unpair", Ui.Kind.GHOST) { Pairing.removePeer(this, Pairing.PHONES, p.id); settings.dismiss(); openSettings() }))
        }
        Pairing.pending(this)?.let { pend ->
            val at = java.text.SimpleDateFormat("d MMM HH:mm", java.util.Locale.US).format(java.util.Date(pend.createdAt))
            col.addView(row(label("Pairing code from $at: waiting for the phone's first sync"),
                btn("Cancel code") { Pairing.cancelPending(this); settings.dismiss(); openSettings() }))
        }
        col.addView(row(
            btn("Pair a phone", Ui.Kind.PRIMARY) { settings.dismiss(); showPairQr() },
            btn("Switch to phone mode") {
                val st = Settings.get(this); setMode(st, Settings.PHONE); st.save(this)
                settings.dismiss(); Connection.disconnect(); openPhoneMode()
            },
        ))
    }

    /**
     * QR for the phone's camera: QR on the left, steps on the right, sized to the usable top of the screen.
     * Shown only on request and closed after 2 minutes; the key stays valid until a phone uses it or a new
     * code replaces it.
     */
    private fun showPairQr() {
        val s = Settings.get(this)
        val pend = Pairing.newPending(this)
        val link = Pairing.link(s.deviceId, s.deviceName, pend.key)
        val safe = safeRect()
        topDialog { col, d ->
            val qr = QrView(this).apply { matrix = Qr.encode(link) }
            val side = minOf(safe.height(), safe.width() / 2) - dp(20)
            val info = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), 0, 0, 0) }
            info.addView(label("Pair a phone", 22, "#e8ecf2"))
            info.addView(label("1. Install ${PhoneScreen.appName(this)} on the phone and choose Phone mode.\n" +
                "2. Point the phone's camera at this code.\n" +
                "3. Tap the obdsync link it shows, then tap Pair.", 17, "#c9d1dc"))
            info.addView(label("Head unit: ${s.deviceName}  ·  id ${s.deviceId.take(8)}"))
            val left = label("")
            info.addView(left)
            info.addView(row(btn("Done", Ui.Kind.PRIMARY) { d.dismiss() }))
            val wrap = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                addView(qr, LinearLayout.LayoutParams(side, side))
                addView(info, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            }
            col.setPadding(dp(10), dp(10), dp(16), dp(10))
            col.addView(wrap)
            val until = System.currentTimeMillis() + Pairing.QR_SECONDS * 1000L
            val tick = object : Runnable {
                override fun run() {
                    val sec = ((until - System.currentTimeMillis()) / 1000).toInt()
                    if (sec <= 0 || !d.isShowing) { if (d.isShowing) d.dismiss(); return }
                    left.text = "Closes in %d:%02d".format(sec / 60, sec % 60)
                    ui.postDelayed(this, 1000)
                }
            }
            left.text = "Closes in %d:%02d".format(Pairing.QR_SECONDS / 60, Pairing.QR_SECONDS % 60)
            ui.postDelayed(tick, 1000)  // the dialog is shown right after this builder returns
        }
    }

    /** Reads stored and pending codes through the adapter and shows them as soon as they arrive. */
    private fun showCodes() {
        Store.dtc = null; Store.dtcError = null
        Connection.request("dtc")
        topDialog { col, d ->
            col.addView(label("Trouble codes", 20, "#e8ecf2"))
            val body = label("Asking the car…", 17, "#c9d1dc")
            col.addView(body)
            col.addView(row(
                btn("Read again") { Store.dtc = null; Store.dtcError = null; body.text = "Asking the car…"; Connection.request("dtc") },
                btn("Clear codes…", Ui.Kind.DANGER) { confirmClear() },
                btn("Close") { d.dismiss() },
            ))
            val started = System.currentTimeMillis()
            var askedLive = Store.state == "live"
            val tick = object : Runnable {
                override fun run() {
                    if (!d.isShowing) return
                    // a request made while still connecting fails with "car not connected": ask again once live
                    if (!askedLive && Store.state == "live") { askedLive = true; Store.dtcError = null; Connection.request("dtc") }
                    val dtc = Store.dtc; val err = Store.dtcError?.takeIf { askedLive }
                    body.text = when {
                        dtc != null -> codesText(dtc)
                        err != null -> "Couldn't read codes: $err" + if (Store.state != "live") "\nState: ${Store.state} ${Store.detail}" else ""
                        else -> "Asking the car…  (${Store.state}${if (Store.detail.isNotEmpty()) " · " + Store.detail.take(60) else ""})" +
                            if (System.currentTimeMillis() - started > 20000) "\nThe car isn't answering yet: is the ignition on and the adapter in range?" else ""
                    }
                    ui.postDelayed(this, 500)
                }
            }
            ui.postDelayed(tick, 300)
        }
    }

    /** The codes with their titles, one per line, grouped by kind; or "No codes". */
    private fun codesText(d: com.obdl.obd.DtcReport): String {
        if (d.isEmpty) return "No codes: the engine computer reports nothing stored, pending or permanent."
        val info = DtcInfo.get(this)
        fun group(name: String, codes: List<String>) = if (codes.isEmpty()) null else
            "$name:\n" + codes.joinToString("\n") { c -> info.describe(c).let { "  $c  ${it.title}  ·  ${DtcInfo.severityText(it.severity)}" } }
        val ff = d.freeze?.let { f -> "\nFreeze frame for ${f.code}: " + FreezeText.line(f) }
        return listOfNotNull(group("Stored", d.stored), group("Pending", d.pending), group("Permanent", d.permanent), ff).joinToString("\n")
    }

    private fun confirmClear() {
        topDialog { col, d ->
            col.addView(label("Clear all trouble codes?", 20, "#e8ecf2"))
            col.addView(label("This erases stored codes, freeze-frame data and readiness monitors, and turns the check-engine light off. It cannot be undone."))
            col.addView(row(btn("Cancel") { d.dismiss() }, btn("Clear codes", Ui.Kind.DANGER) { Connection.request("clear"); d.dismiss() }))
        }
    }

    /** The kind of Bluetooth adapter picked in settings: "bt" (classic) or "ble". */
    private var btKind = "bt"
    private fun kindText() = if (btKind == "ble") "Bluetooth LE adapter" else "Classic Bluetooth adapter"

    /** Paired adapters first, then a Bluetooth LE scan. Tapping one fills in its address and kind. */
    private fun scan(list: LinearLayout, target: EditText, kindLabel: TextView) {
        list.removeAllViews()
        fun pick(address: String, kind: String) { target.setText(address); btKind = kind; kindLabel.text = kindText() }
        val paired = AdapterScan.paired()
        paired.forEach { f -> list.addView(btn("${f.name}  ${f.address}  ·  paired${if (f.kind == "ble") ", LE" else ""}") { pick(f.address, f.kind) }) }
        val seen = paired.map { it.address }.toHashSet()
        AdapterScan.start(
            onFound = { name, address, rssi -> if (seen.add(address)) list.addView(btn("$name  $address  $rssi dBm  ·  LE") { pick(address, "ble") }) },
            onMessage = { list.addView(label(it)) },
        )
    }
}
