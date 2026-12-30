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
        dash = DashView(this, ::openSettings) {
            // a phone has a full codes screen; the head unit reads them into the dashboard's codes widget
            if (phoneDash) startActivity(Intent(this, CodesActivity::class.java)) else Connection.request("dtc")
        }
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
        // the hint waits for a dashboard that can show something: not under the "no adapter" panel
        if (open == "replay" || Connection.configured(this)) firstVisitHint()
        when (open) {
            "replay" -> ui.post { file?.let { java.io.File(it) }?.takeIf { it.isFile }?.let { startReplay(it) } ?: pickReplay(null) }
            // no adapter yet: connecting would only ask for a permission out of the blue and fail; send them to setup
            "codes" -> if (Connection.configured(this)) { if (Connection.askPermissions(this)) Connection.connect(this); ui.post { showCodes() } }
                else ui.post { noAdapter() }
            // keep the link the phone's home screen made, if any
            else -> if (Connection.configured(this)) { if (Connection.askPermissions(this)) Connection.connect(this) } else ui.post { noAdapter() }
        }
    }

    /** The first time a phone opens the dashboard, say how to move around it. */
    private fun firstVisitHint() {
        val prefs = getSharedPreferences("obddash", MODE_PRIVATE)
        if (prefs.getBoolean("phoneDashHint", false)) return
        prefs.edit().putBoolean("phoneDashHint", true).apply()
        val pages = (dash.layout?.pages?.size ?: 1) > 1
        dash.showHint((if (pages) "Swipe left or right for more pages.\n" else "") +
            "Tap the gear at the top right for settings.\n" +
            if (phoneOpen == "replay") "Press Back to return to your drives." else "Press Back to return to the home screen.", 6000)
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

    private fun startHeadUnit() {
        started = true
        Connection.hold(HOLDER)
        // another part of the build may have the link up already: starting over would only lose a few seconds of the drive
        if (!Connection.on) restartPoller()
        startSync(); checkForUpdate()
    }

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

    override fun onResume() {
        super.onResume(); immersive(); Extensions.resumed(this)
        // a live link started from another screen (Trouble codes, adapter setup) ends a replay: live data wins
        if (player != null && Connection.on) endReplay()
        // back from app settings with the Bluetooth permission now allowed: connect
        if (waitingForPermission && linkAllowed()) resumeAfterPermission()
        // back from the phone's Settings: a new layout or recording choice applies straight away
        if (phoneDash && ::dash.isInitialized) { val keep = dash.page; val before = dash.layout; loadLayout(); if (dash.layout?.name == before?.name) dash.page = keep }
    }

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

    /**
     * Connects with the current settings. A Bluetooth adapter needs the permission first: without it the link
     * stays off and Android's dialog is shown (or, once Android stops asking, a panel that says how to allow it),
     * instead of a poller that fails and retries forever.
     */
    private fun restartPoller() {
        endScan()
        endReplay()
        if (!linkAllowed()) {
            Connection.disconnect()
            permissionOffDetail()
            if (Connection.askPermissions(this)) Connection.reconnect(this)
            return
        }
        Connection.reconnect(this)
    }

    /** A Wi-Fi adapter needs no permission; a Bluetooth one needs Nearby devices (Location on Android 6 to 11). */
    private fun linkAllowed() = Settings.get(this).sourceKind == "tcp" || Connection.missingPermissions(this).isEmpty()

    /** The dashboard's status line says why it isn't connecting. */
    private fun permissionOffDetail() {
        Store.detail = "Bluetooth permission is off. Allow ${Connection.permissionName()} in app settings to connect."
        Store.version++
    }

    private companion object { const val HOLDER = "dashboard" }

    /** Set while the app waits for the user to allow the permission in app settings; resuming then connects. */
    private var waitingForPermission = false

    /** The Bluetooth permission was refused: say what it is for and how to switch it on. */
    private fun permissionOff() {
        permissionOffDetail()
        waitingForPermission = true
        topDialog { col, d ->
            col.addView(label("Bluetooth permission is off", 22, HEADING))
            col.addView(label(Connection.permissionWhy()))
            if (Connection.permissionBlocked(this)) {
                col.addView(label(Connection.permissionBlockedText() + " Then come back here; the app connects by itself."))
                col.addView(btn("Open app settings", Ui.Kind.PRIMARY) { d.dismiss(); Connection.openAppSettings(this) })
            } else {
                col.addView(label("Tap Allow, then choose Allow in the dialog."))
                col.addView(btn("Allow", Ui.Kind.PRIMARY) { d.dismiss(); if (Connection.askPermissions(this)) resumeAfterPermission() })
            }
            col.addView(btn("Not now") { d.dismiss() })
        }
    }

    /** The permission is there now: connect the way this screen would have. */
    private fun resumeAfterPermission() {
        waitingForPermission = false
        if (!phoneDash) restartPoller()
        else if (Connection.configured(this) && player == null) Connection.reconnect(this)
    }

    /** The phone's link was on when a replay began: bring it back when the replay ends. */
    private var resumeLive = false

    /** On a phone the connection belongs to the phone screens, which stay open behind the dashboard. */
    override fun onDestroy() {
        // only a head unit that actually started owns the connection; a launch that just hands over to the phone
        // screens must not cut the link they open
        endScan()
        if (started && !phoneDash) Connection.letGo(HOLDER)
        // a replay leaves nothing behind: no replay clock, and the phone's link comes back if the replay cut it
        endReplay()
        if (phoneDash && resumeLive && !Connection.on) Connection.reconnect(applicationContext)
        sync?.shutdown(); ui.removeCallbacksAndMessages(null); super.onDestroy()
    }

    // ------------------------------------------------------------------ replay of recorded drives
    private var player: ReplayPlayer? = null

    /** Stops live polling (and so the current recording) and plays the file with a timeline bar. */
    private fun startReplay(f: java.io.File, status: TextView? = null, onStarted: () -> Unit = {}) {
        status?.text = "loading ${f.name}…"
        Thread {
            val data = try { ReplayData.load(f) } catch (e: Exception) {
                ui.post { if (!isFinishing && !isDestroyed) status?.text = "Can't replay this drive: ${e.message}" }; return@Thread
            }
            ui.post {
                // the screen closed while the file loaded: don't cut the link or start a player nobody stops
                if (isFinishing || isDestroyed) return@post
                resumeLive = resumeLive || (phoneDash && Connection.on)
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
    private fun exitReplay() {
        if (phoneDash && phoneOpen == "replay") { finish(); return }  // onDestroy brings the link back
        // a phone that had no link before the replay stays disconnected; anything else goes back to live data
        if (phoneDash && !resumeLive && !Connection.on) { endReplay(); return }
        resumeLive = false; restartPoller()
    }

    private fun endReplay() {
        val pl = player ?: return
        pl.shutdown()
        try { pl.join(500) } catch (_: InterruptedException) { }
        player = null; Store.clock = null
        // no link behind the replay: don't leave the replay badge showing
        if (!Connection.on) { Store.state = "off"; Store.detail = ""; Store.version++ }
        if (::dash.isInitialized) dash.replay = null
    }

    /** Recordings on this device; on a phone also the drives collected from head units. */
    private fun replayFiles(): List<java.io.File> {
        // the drive being recorded isn't finished: replaying it would cut the link and stop the recording
        val current = Recorder.file.takeIf { Recorder.open }
        val own = ReplayData.list(Recorder.dir(this)).filter { it != current }
        if (!phoneDash) return own
        val collected = java.io.File(getExternalFilesDir(null) ?: filesDir, "drives").listFiles().orEmpty()
            .filter { it.isDirectory }.flatMap { ReplayData.list(it) }
        return (own + collected).sortedByDescending { it.name.removePrefix("drive-") }
    }

    private fun pickReplay(settings: Dialog?) {
        val files = replayFiles().take(60)
        topDialog { col, d ->
            col.addView(label("Replay a drive", 20, "#e8ecf2"))
            col.addView(label(if (phoneDash) "Live data and recording pause while a drive plays. Tap ✕ on the replay bar to stop."
                else "Live data and recording pause while a drive plays. Tap ✕ on the replay bar to stop; live data comes back."))
            val status = label("")
            col.addView(status)
            if (files.isEmpty()) col.addView(label(if (phoneDash) "No drives on this phone yet. A drive is recorded whenever the phone is connected to the car. Drives from a paired head unit arrive when the phone syncs." else "No recordings on this unit yet."))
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
            // Back works like Close: a replay opened from the phone with nothing picked has nothing to show
            d.setOnCancelListener { if (phoneDash && phoneOpen == "replay" && player == null) finish() }
        }
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, res: IntArray) {
        super.onRequestPermissionsResult(code, perms, res)
        Connection.permissionResult(this, code, res)
        if (code != Connection.REQUEST || isFinishing || isDestroyed) return
        // asked for Find in settings: its list already says to tap Find again; the link stays as it is
        if (askedForScan) { askedForScan = false; return }
        // an empty result is a cancelled or overlapping request, not a refusal
        if (res.isEmpty()) return
        // connect only once the permission is given; a refusal gets a panel that says how to allow it
        if (linkAllowed()) resumeAfterPermission() else permissionOff()
    }

    /** The phone's dashboard opened before any adapter was set up: one step to setup, or back home. */
    private fun noAdapter() {
        topDialog { col, d ->
            d.setOnCancelListener { finish() }
            col.addView(label("No adapter set up yet", 22, HEADING))
            col.addView(label("Set up your OBD adapter first. Setup finds it and checks that it and the car answer. It takes about a minute."))
            col.addView(btn("Set up adapter", Ui.Kind.PRIMARY) {
                d.dismiss(); startActivity(Intent(this, SetupActivity::class.java)); finish()
            })
            col.addView(btn("Back to the home screen") { d.dismiss(); finish() })
        }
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
            // a phone has no dead edges and turns: fill the screen so the dialog follows a rotation
            if (phoneDash) setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            else setLayout(safe.width(), safe.height())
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
    /**
     * The phone's dashboard menu: only what belongs to the dashboard. The adapter, car and recording live in the
     * phone's Settings screen, so there is one place for each choice.
     */
    private fun openPhoneMenu() {
        val s = Settings.get(this)
        topDialog { col, d ->
            col.addView(label("Dashboard", 20, HEADING))
            col.addView(label(if (Connection.configured(this)) "${Connection.stateText()} · ${Connection.adapterText(this)}" else "No adapter set up yet."))
            col.addView(label("Layout", 18, HEADING))
            col.addView(label("Changes straight away. Everyday driving is the normal view; the others each help check one problem. Swipe left or right on the dashboard for its other pages."))
            val all = LayoutStore.names(this)
            val names = LayoutStore.phoneNames(all)
            val shownName = dash.layout?.name ?: LayoutStore.forPhone(s.layout, all)
            val spin = Spinner(this).apply {
                adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, names.map(LayoutStore::label))
                setSelection(maxOf(0, names.indexOf(shownName)))
                onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
                    override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, pos: Int, id: Long) {
                        val pick = names.getOrNull(pos) ?: return
                        if (pick == dash.layout?.name) return
                        val st = Settings.get(this@MainActivity); st.layout = pick; st.save(this@MainActivity); loadLayout()
                    }
                    override fun onNothingSelected(parent: android.widget.AdapterView<*>?) { }
                }
            }
            col.addView(spin)
            col.addView(btn("Replay a drive") { pickReplay(d) })
            col.addView(btn("Trouble codes") { d.dismiss(); startActivity(Intent(this, CodesActivity::class.java)) })
            col.addView(btn("All settings (adapter, car, recording)") { d.dismiss(); startActivity(Intent(this, PhoneSettingsActivity::class.java)) })
            col.addView(btn("Back to the home screen") { d.dismiss(); finish() })
            col.addView(btn("Close", Ui.Kind.PRIMARY) { d.dismiss() })
        }
    }

    /** The head unit's settings panel; a phone gets [openPhoneMenu] instead. */
    private fun openSettings() {
        if (phoneDash) { openPhoneMenu(); return }
        val s = Settings.get(this)
        topDialog { col, d ->
            col.addView(label("Settings", 20, "#e8ecf2")); col.addView(label("${Connection.stateText()} · ${Connection.adapterText(this)}"))
            Extensions.all.forEach { x -> x.section(this, kit)?.let { col.addView(it) } }
            val kinds = RadioGroup(this).apply { orientation = RadioGroup.HORIZONTAL }
            fun radio(t: String) = RadioButton(this).apply { text = t; textSize = 15f; setTextColor(kit.c.ink); buttonTintList = android.content.res.ColorStateList.valueOf(kit.c.accent); id = View.generateViewId() }
            val rBle = radio("Bluetooth adapter"); val rTcp = radio("Wi-Fi adapter")
            kinds.addView(rBle); kinds.addView(rTcp)
            kinds.check(if (s.sourceKind == "tcp") rTcp.id else rBle.id)
            col.addView(kinds)
            // a typed address is classic unless the saved adapter is LE: most cheap ELM327 adapters are classic
            btKind = if (s.sourceKind == "ble" && s.bleMac.isNotBlank()) "ble" else "bt"
            val mac = kit.input(s.bleMac, hint = "Tap Find to choose your adapter"); val found = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            val btKinds = RadioGroup(this).apply { orientation = RadioGroup.HORIZONTAL }
            val rClassic = radio("Classic Bluetooth (most cheap ELM327 adapters)"); val rLe = radio("Bluetooth LE")
            btKinds.addView(rClassic); btKinds.addView(rLe)
            btKinds.check(if (btKind == "ble") rLe.id else rClassic.id)
            btKinds.setOnCheckedChangeListener { _, id -> btKind = if (id == rLe.id) "ble" else "bt" }
            val setKind: (String) -> Unit = { k -> btKinds.check(if (k == "ble") rLe.id else rClassic.id) }
            val btBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            btBox.addView(label("Bluetooth adapter address")); btBox.addView(row(mac, btn("Find") { scan(found, mac, setKind) }))
            btBox.addView(found); btBox.addView(btKinds)
            btBox.addView(label("A classic Bluetooth adapter must be paired with this unit first, in Android's Bluetooth settings (PIN usually 1234 or 0000)."))
            val tcp = kit.input(s.tcp, hint = "192.168.0.10:35000")
            val tcpBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            tcpBox.addView(label("Wi-Fi adapter address (most use 192.168.0.10:35000)")); tcpBox.addView(tcp)
            col.addView(btBox); col.addView(tcpBox)
            fun showKind() { val bt = kinds.checkedRadioButtonId == rBle.id; btBox.visibility = if (bt) View.VISIBLE else View.GONE; tcpBox.visibility = if (bt) View.GONE else View.VISIBLE }
            kinds.setOnCheckedChangeListener { _, _ -> showKind() }
            showKind()
            // the head unit's own list: its short layouts with plain names, not the PC-size twins
            val all = LayoutStore.names(this)
            var headNames = LayoutStore.headUnitNames(all)
            val spin = Spinner(this).apply {
                adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, headNames.map(LayoutStore::headUnitLabel))
                setSelection(maxOf(0, headNames.indexOf(LayoutStore.forHeadUnit(s.layout, all))))
            }
            col.addView(label("Layout")); col.addView(spin)
            // the car's numbers for the estimated gear and the fuel estimate; built here so Sync layouts can refill them
            // when it brings the PC's car numbers (they are shown further down)
            val car = Vehicle.load(this)
            val carGears = kit.input(car.gearsText(), hint = "e.g. 7.2 13.6 20.2 28.3 34.0")
            val carDisp = kit.input(car.displacementText(), hint = "Engine size in litres, e.g. 1.2")
                .apply { inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL }
            val fuels = Vehicle.FUELS.keys.toList()
            val carFuel = Spinner(this).apply {
                adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, PhoneSettingsActivity.FUEL_LABELS)
                setSelection(maxOf(0, fuels.indexOf(car.fuel)))
            }
            // what the fields held when the dialog opened (filled in below), to tell whether Close would lose anything
            var opened: MutableList<Any?> = mutableListOf()
            val url = kit.input(s.dashUrl, hint = "http://192.168.1.20:8780"); val syncMsg = label("")
            col.addView(label("PC dashboard address (optional). If you run the PC dashboard (obddash), enter its address to copy its layouts and car numbers, and to upload drives. Leave it empty if you don't use it."))
            col.addView(row(url, btn("Sync layouts") {
                val target = url.text.toString()
                if (target.isBlank()) { syncMsg.text = "Enter the PC's address first."; return@btn }
                syncMsg.text = "Syncing…"
                Thread {
                    var synced: List<String>? = null
                    val msg = try {
                        synced = LayoutStore.sync(this, target)
                        "Synced: " + synced.joinToString(", ") { LayoutStore.label(it) }
                    } catch (e: Exception) { "Sync failed. " + LayoutStore.syncError(e) }
                    ui.post {
                        syncMsg.text = msg
                        val got = synced ?: return@post
                        // keep the layout that was chosen; the list only gains or loses synced layouts
                        val keep = headNames.getOrNull(spin.selectedItemPosition)
                        val now = LayoutStore.names(this)
                        headNames = LayoutStore.headUnitNames(now)
                        spin.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, headNames.map(LayoutStore::headUnitLabel))
                        spin.setSelection(maxOf(0, headNames.indexOf(LayoutStore.forHeadUnit(keep ?: LayoutStore.DEFAULT, now))))
                        if ("car settings" in got) {
                            // show the PC's car numbers, so Save doesn't write the old ones back over them
                            val c = Vehicle.load(this)
                            carGears.setText(c.gearsText()); carDisp.setText(c.displacementText())
                            carFuel.setSelection(maxOf(0, fuels.indexOf(c.fuel)))
                            // they are saved already, so they are not a change Close should ask about
                            if (opened.size >= 9) { opened[6] = carGears.text.toString(); opened[7] = carDisp.text.toString(); opened[8] = carFuel.selectedItemPosition }
                        }
                    }
                }.start()
            }))
            col.addView(syncMsg)
            col.addView(label("Your car (optional)", 18, "#e8ecf2"))
            col.addView(label("Gears: your speed in km/h at 1000 rpm in each gear, lowest gear first. To find one, drive steadily in that gear and divide km/h by rpm, times 1000 (50 km/h at 2000 rpm = 25). " +
                "Easier: sync drives to your phone and tap Measure from my drives in its Settings. Until gears are set, the gear gauge says Add gears in Settings."))
            col.addView(carGears)
            col.addView(label("Engine size in litres (1197 cc = 1.2), needed for the fuel-use estimate, and the fuel. Check the label on the fuel pump. Diesel cars: the fuel estimate is for petrol engines and will be wrong."))
            col.addView(carDisp); col.addView(carFuel)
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
            col.addView(label("Drive recording", 18, "#e8ecf2"))
            val rec = check("Record every drive (while recording, tap the REC pill on the dashboard to mark a moment)", s.record)

            col.addView(rec)
            val recInfo = label(Recorder.summary(this))
            col.addView(recInfo)
            col.addView(btn("Upload recordings to PC dashboard") {
                val target = url.text.toString()
                if (target.isBlank()) { recInfo.text = "Enter the PC dashboard's address above first.\n" + Recorder.summary(this); return@btn }
                recInfo.text = "Uploading…"
                Thread {
                    val msg = try { Recorder.upload(this, target) } catch (e: Exception) { "Upload failed. " + LayoutStore.syncError(e) }
                    ui.post { recInfo.text = msg + "\n" + Recorder.summary(this) }
                }.start()
            })
            col.addView(btn("Replay a drive (timeline, seek, marks)") { pickReplay(d) })
            col.addView(row(
                btn("Read codes") { d.dismiss(); showCodes() },
                btn("Clear codes…", Ui.Kind.DANGER) { confirmClear() },
            ))
            syncSection(col, d)

            // the layout is compared by name: a sync rebuilds the list, so its position can change
            fun snapshot(): MutableList<Any?> = mutableListOf(kinds.checkedRadioButtonId == rBle.id, btKind, mac.text.toString(), tcp.text.toString(),
                headNames.getOrNull(spin.selectedItemPosition), url.text.toString(), carGears.text.toString(), carDisp.text.toString(),
                carFuel.selectedItemPosition, rec.isChecked)
            opened = snapshot()
            val saveMsg = label("").apply { setTextColor(kit.c.bad) }
            /** Saves the form. Returns false, and says why under the buttons, when something can't be saved. */
            fun saveAll(): Boolean {
                val bt = kinds.checkedRadioButtonId == rBle.id
                val macOk = BtAddress.normalise(mac.text.toString())
                val tcpOk = TcpAddress.normalise(tcp.text.toString())
                // an empty address keeps the adapter as it was; one that can't work is refused
                val problem = when {
                    bt && mac.text.isNotBlank() && macOk == null -> BtAddress.HELP
                    !bt && tcp.text.isNotBlank() && tcpOk == null -> TcpAddress.HELP
                    else -> Vehicle.gearsProblem(carGears.text.toString())
                        ?: if (Vehicle.parseDisplacement(carDisp.text.toString()) == null) Vehicle.DISPLACEMENT_HELP else null
                }
                if (problem != null) { saveMsg.text = problem; return false }
                val oldLink = Triple(s.sourceKind, s.bleMac, s.tcp)
                if (bt && macOk != null) { s.sourceKind = btKind; s.bleMac = macOk }
                if (!bt && tcpOk != null) { s.sourceKind = "tcp"; s.tcp = tcpOk }
                s.layout = headNames.getOrNull(spin.selectedItemPosition) ?: s.layout; s.dashUrl = url.text.toString().trim()
                s.safe = Settings.get(this).safe  // saved by the safe-area editor; keep it
                s.record = rec.isChecked
                Vehicle.save(this, carGears.text.toString(), carDisp.text.toString(), fuels[carFuel.selectedItemPosition.coerceAtLeast(0)])
                s.save(this); d.dismiss(); loadLayout()
                // reconnect only for a new adapter, or when nothing is running (no link and no replay)
                if (oldLink != Triple(s.sourceKind, s.bleMac, s.tcp) || (!Connection.on && player == null)) restartPoller()
                return true
            }
            /** Close and Back ask before dropping changes. */
            fun close() {
                if (snapshot() == opened) { d.dismiss(); return }
                topDialog { c2, d2 ->
                    c2.addView(label("Save your changes?", 20, "#e8ecf2"))
                    c2.addView(label("You changed some settings. They are only kept if you save them."))
                    c2.addView(row(
                        btn("Save", Ui.Kind.PRIMARY) { d2.dismiss(); saveAll() },
                        btn("Discard") { d2.dismiss(); d.dismiss() },
                        btn("Keep editing") { d2.dismiss() },
                    ))
                }
            }
            col.addView(row(
                btn("Save", Ui.Kind.PRIMARY) { saveAll() },
                btn("Close") { close() },
            ))
            col.addView(saveMsg)
            d.setOnKeyListener { _, code, ev ->
                if (code == android.view.KeyEvent.KEYCODE_BACK && ev.action == android.view.KeyEvent.ACTION_UP) { close(); true }
                else code == android.view.KeyEvent.KEYCODE_BACK
            }
            // Android 13+ may hand Back to a callback instead of the key listener
            if (Build.VERSION.SDK_INT >= 33)
                d.onBackInvokedDispatcher.registerOnBackInvokedCallback(android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT) { close() }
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
            col.addView(label("Not sure? Choose phone or tablet. You can change this later in Settings."))
            col.addView(btn("Car head unit: full-screen dashboard that records every drive", Ui.Kind.PRIMARY) {
                val s = Settings.get(this); setMode(s, Settings.HEAD_UNIT); s.save(this); d.dismiss(); startHeadUnit()
            })
            col.addView(btn("Phone or tablet: connect to the adapter, read trouble codes, see gauges and drives") {
                val s = Settings.get(this); setMode(s, Settings.PHONE); s.save(this); d.dismiss(); openPhoneMode()
            })
        }
    }

    /** Whether phones can sync with this unit, in a few plain words. */
    private fun syncStatus(): String {
        val sv = sync ?: return "Phone sync is off."
        if (!sv.running) return "Phone sync isn't working${if (sv.lastError.isNotEmpty()) ": ${sv.lastError}" else "."}"
        if (SyncServer.addresses().isEmpty()) return "Phones can't reach this unit: it isn't on Wi-Fi."
        return "Ready for phones to sync."
    }

    /** The technical side of [syncStatus], shown behind Details. */
    private fun syncDetails(): String {
        val sv = sync ?: return "The sync listener is off."
        val ips = SyncServer.addresses().joinToString(", ") { "$it:${Pairing.PORT}" }.ifEmpty { "no network" }
        val mdns = if (sv.advertised.isNotEmpty()) "visible as “${sv.advertised}”" else "not advertised${if (sv.lastError.isNotEmpty()) " (${sv.lastError})" else ""}"
        return "Address: $ips  ·  $mdns  ·  ${sv.requests.get()} requests"
    }

    private fun syncSection(col: LinearLayout, settings: Dialog) {
        val s = Settings.get(this)
        col.addView(label("Phone sync", 18, "#e8ecf2"))
        col.addView(label("This head unit: ${s.deviceName}"))
        val details = label(syncDetails()).apply { visibility = View.GONE }
        col.addView(row(label(syncStatus()), btn("Details", Ui.Kind.GHOST) {
            details.visibility = if (details.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }))
        col.addView(details)
        val phones = Pairing.peers(this, Pairing.PHONES)
        // the id only tells apart two phones with the same name
        val sameName = phones.groupBy { it.name }.filterValues { it.size > 1 }.keys
        if (phones.isEmpty()) col.addView(label("No phones paired yet."))
        phones.forEach { p ->
            val seen = if (p.lastSeen > 0) "  ·  last sync " + java.text.SimpleDateFormat("d MMM HH:mm", java.util.Locale.US).format(java.util.Date(p.lastSeen)) else "  ·  not synced yet"
            col.addView(row(label("${p.name}${if (p.name in sameName) "  ·  id ${p.id.take(8)}" else ""}$seen", 16, "#e8ecf2"),
                btn("Unpair", Ui.Kind.GHOST) { Pairing.removePeer(this, Pairing.PHONES, p.id); settings.dismiss(); openSettings() }))
        }
        Pairing.pending(this)?.let { pend ->
            val at = java.text.SimpleDateFormat("d MMM HH:mm", java.util.Locale.US).format(java.util.Date(pend.createdAt))
            col.addView(row(label("Pairing code from $at: waiting for the phone's first sync"),
                btn("Cancel code") { Pairing.cancelPending(this); settings.dismiss(); openSettings() }))
        }
        col.addView(row(
            btn("Pair a phone", Ui.Kind.PRIMARY) { settings.dismiss(); showPairQr() },
            btn("Switch to phone mode") { confirmPhoneMode(settings) },
        ))
    }

    /** Phone mode changes the whole app, so it asks first. */
    private fun confirmPhoneMode(settings: Dialog) {
        topDialog { col, d ->
            col.addView(label("Use this device as a phone instead?", 20, "#e8ecf2"))
            col.addView(label("The app opens on a home screen for trouble codes, the dashboard and recorded drives. It connects to the adapter only when you ask. " +
                "To come back, tap the gear at the top right of the home screen, then tap Use this device as the head unit instead."))
            col.addView(row(btn("Cancel") { d.dismiss() }, btn("Switch", Ui.Kind.PRIMARY) {
                d.dismiss()
                val st = Settings.get(this); setMode(st, Settings.PHONE); st.save(this)
                settings.dismiss(); Connection.disconnect(); openPhoneMode()
            }))
        }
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
                    // a request made while still connecting fails with "The car isn't connected": ask again once live
                    if (!askedLive && Store.state == "live") { askedLive = true; Store.dtcError = null; Connection.request("dtc") }
                    val dtc = Store.dtc; val err = Store.dtcError?.takeIf { askedLive }
                    body.text = when {
                        dtc != null -> codesText(dtc)
                        err != null -> "Couldn't read codes. ${Connection.sentence(Connection.plain(err))}" + if (Store.state != "live") "\nState: ${Store.state} ${Store.detail}" else ""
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
            col.addView(label("This erases stored and pending codes, freeze-frame data and readiness monitors, and turns the check-engine light off. It cannot be undone. Permanent codes stay until the car's own checks pass."))
            val note = label("")
            col.addView(row(btn("Cancel") { d.dismiss() }, btn("Clear codes", Ui.Kind.DANGER) {
                if (Store.state != "live") { note.text = "The car isn't connected, so nothing was cleared. Turn the ignition on, wait for the dashboard to connect, then try again."; return@btn }
                Connection.request("clear"); d.dismiss()
            }))
            col.addView(note)
        }
    }

    /** Set while Find's permission dialog is open, so its answer doesn't restart the link. */
    private var askedForScan = false

    /** The kind of Bluetooth adapter picked in settings: "bt" (classic) or "ble". */
    private var btKind = "bt"

    /** Paired adapters first, then a Bluetooth LE scan. Tapping one fills in its address and kind. */
    private fun scan(list: LinearLayout, target: EditText, setKind: (String) -> Unit) {
        endScan()
        list.removeAllViews()
        askedForScan = true
        if (!Connection.askPermissions(this, forScan = true)) {
            list.addView(label(if (Connection.permissionBlocked(this, forScan = true)) Connection.permissionBlockedText()
                else "${Connection.permissionWhy()} Choose Allow in the dialog, then tap Find again."))
            if (Connection.permissionBlocked(this, forScan = true)) list.addView(btn("Open app settings") { Connection.openAppSettings(this) })
            return
        }
        askedForScan = false
        fun pick(address: String, kind: String) { target.setText(address); setKind(kind) }
        val paired = AdapterScan.paired()
        paired.forEach { f -> list.addView(btn("${f.name}  ${f.address}  ·  paired${if (f.kind == "ble") ", LE" else ""}") { pick(f.address, f.kind) }) }
        val seen = paired.map { it.address }.toHashSet()
        var note: TextView? = null
        stopScan = AdapterScan.start(
            onFound = { name, address, rssi -> if (seen.add(address)) list.addView(btn("$name  $address  $rssi dBm  ·  LE") { pick(address, "ble") }) },
            // one line that updates ("Scanning…" while Android makes a scan wait, then the scan itself)
            onMessage = { m -> note?.let { it.text = m } ?: label(m).also { note = it; list.addView(it) } },
            onDone = { stopScan = null },
        )
    }

    /** Ends Find's scan early: a Bluetooth LE connect during a scan fails on many units. */
    private var stopScan: (() -> Unit)? = null
    private fun endScan() { stopScan?.invoke(); stopScan = null }
}
