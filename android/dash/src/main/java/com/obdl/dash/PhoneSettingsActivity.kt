package com.obdl.dash

import android.app.AlertDialog
import android.content.Intent
import android.content.res.ColorStateList
import android.text.InputType
import android.view.View
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.Spinner
import android.widget.TextView
import com.obdl.obd.Vehicle

/** The phone's settings: adapter, car, recording, dashboard layouts, build extras, and this device's role. Saved on leaving. */
class PhoneSettingsActivity : PhoneScreen() {
    private var form: Form? = null
    private val sections = HashMap<Extension, View>()
    /** The kind of the chosen Bluetooth adapter: "bt" (classic) or "ble". Set by the Classic / LE choice or a Find result. */
    private var btKind = "bt"
    /** The layout names behind the layout list (the list shows their plain labels). */
    private var layoutNames: List<String> = emptyList()

    /** The editable fields of the current render. */
    private class Form(val kinds: RadioGroup, val bleId: Int, val mac: EditText, val tcp: EditText, val gears: EditText,
                       val disp: EditText, val fuel: Spinner, val record: CheckBox, val layout: Spinner, val url: EditText,
                       val auto: CheckBox)

    /** Ends a running Find scan: a Bluetooth LE connect during a scan fails on many phones. */
    private var stopScan: (() -> Unit)? = null

    override fun onPause() { stopScan?.invoke(); stopScan = null; save(); super.onPause() }

    /** Rotated: the form is one column and fits any width, so it stays as it is and keeps what is typed and the scroll place. */
    override fun onScreenSizeChanged() {}

    /** Find asked for the Bluetooth permission: when the answer comes, Find runs again (if given) or explains (if not). */
    private var findAfterPermission = false
    private var permDenied = false
    private var lastFind: (() -> Unit)? = null

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, res: IntArray) {
        super.onRequestPermissionsResult(code, perms, res)
        Connection.permissionResult(this, code, res)
        permDenied = Connection.missingPermissions(this, forScan = true).isNotEmpty()
        if (permDenied) findAfterPermission = false
        redrawNow()
    }

    /**
     * Saves the form. An address that is empty or can't work is not saved: the adapter stays as it was, so tapping
     * the other adapter kind just to look changes nothing. Car numbers that can't be right keep their old value
     * (the screen said so under the field while typing).
     */
    private fun save() {
        val f = form ?: return
        val s = Settings.get(this)
        val before = Triple(s.sourceKind, s.bleMac, s.tcp)
        if (f.kinds.checkedRadioButtonId == f.bleId) {
            BtAddress.normalise(f.mac.text.toString())?.let { s.sourceKind = btKind; s.bleMac = it }
        } else {
            TcpAddress.normalise(f.tcp.text.toString())?.let { s.sourceKind = "tcp"; s.tcp = it }
        }
        s.record = f.record.isChecked
        s.autoConnect = f.auto.isChecked
        layoutNames.getOrNull(f.layout.selectedItemPosition)?.let { s.layout = it }
        s.dashUrl = f.url.text.toString().trim()
        s.save(this)
        Recorder.enabled = s.record
        val old = Vehicle.load(this)
        val gears = f.gears.text.toString().let { if (Vehicle.gearsProblem(it) == null) it else old.gearsText() }
        val disp = f.disp.text.toString().let { if (Vehicle.parseDisplacement(it) != null) it else old.displacementText() }
        Vehicle.save(this, gears, disp, Vehicle.FUELS.keys.toList()[f.fuel.selectedItemPosition.coerceAtLeast(0)])
        Vehicle.load(this)
        if (Connection.on && before != Triple(s.sourceKind, s.bleMac, s.tcp)) Connection.reconnect(this)
    }

    private fun radio(label: String) = RadioButton(this).apply {
        text = label; textSize = 15f; setTextColor(ui.c.ink); buttonTintList = ColorStateList.valueOf(ui.c.accent); id = View.generateViewId()
    }

    /** Runs [check] now and after every change to [field]. */
    private fun watch(field: EditText, check: () -> Unit) {
        field.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(t: CharSequence?, a: Int, b: Int, d: Int) {}
            override fun onTextChanged(t: CharSequence?, a: Int, b: Int, d: Int) {}
            override fun afterTextChanged(e: android.text.Editable?) = check()
        })
        check()
    }

    /** A red line under a field, shown only while what was typed can't be saved. */
    private fun problem(): TextView = ui.caption("").apply { setTextColor(ui.c.bad); visibility = View.GONE }

    private fun show(line: TextView, msg: String?) { line.text = msg ?: ""; line.visibility = if (msg == null) View.GONE else View.VISIBLE }

    override fun render() {
        val s = Settings.get(this)
        topBar("Settings")
        with(ui) {
            // adapter
            val kinds = RadioGroup(this@PhoneSettingsActivity).apply { orientation = RadioGroup.VERTICAL }
            val rBle = radio("Bluetooth adapter"); val rTcp = radio("Wi-Fi adapter")
            kinds.addView(rBle); kinds.addView(rTcp)
            kinds.check(if (s.sourceKind == "tcp") rTcp.id else rBle.id)
            // a typed address is classic unless the saved adapter is LE: most cheap ELM327 adapters are classic
            btKind = if (s.sourceKind == "ble" && s.bleMac.isNotBlank()) "ble" else "bt"
            // only the address in use is filled in, so picking the other kind with an empty field changes nothing
            val mac = input(if (s.sourceKind != "tcp") s.bleMac else "", hint = "Tap Find to choose your adapter")
            val btKinds = RadioGroup(this@PhoneSettingsActivity).apply { orientation = RadioGroup.VERTICAL }
            val rClassic = radio("Classic Bluetooth (most cheap ELM327 adapters)"); val rLe = radio("Bluetooth LE")
            btKinds.addView(rClassic); btKinds.addView(rLe)
            btKinds.check(if (btKind == "ble") rLe.id else rClassic.id)
            btKinds.setOnCheckedChangeListener { _, id -> btKind = if (id == rLe.id) "ble" else "bt" }
            val setKind: (String) -> Unit = { k -> btKinds.check(if (k == "ble") rLe.id else rClassic.id) }
            val macHelp = problem()
            watch(mac) { val t = mac.text.toString(); show(macHelp, if (t.isBlank() || BtAddress.normalise(t) != null) null else BtAddress.HELP) }
            val found = column()
            if (permDenied && Connection.missingPermissions(this@PhoneSettingsActivity, forScan = true).isNotEmpty())
                found.addView(permissionCard(true) { permDenied = false; find(found, mac, setKind) })
            val tcp = input(if (s.sourceKind == "tcp") s.tcp else "", hint = "192.168.0.10:35000")
            val bleBox = column().apply {
                addView(caption("Adapter address")); addView(space(4))
                addView(split(mac, button("Find") { find(found, mac, setKind) })); addView(macHelp); addView(found)
                addView(space(4)); addView(caption("Kind of adapter")); addView(btKinds)
                addView(space(6))
                addView(caption("A classic Bluetooth adapter must be paired with this phone first, in Android's Bluetooth settings. Its PIN is usually 1234 or 0000."))
                addView(button("Open Bluetooth settings", Ui.Kind.GHOST) {
                    try { startActivity(Intent(android.provider.Settings.ACTION_BLUETOOTH_SETTINGS)) } catch (_: Exception) { }
                })
            }
            // says at once when the address can't work, instead of failing later on the home screen
            val tcpHelp = problem()
            watch(tcp) { val t = tcp.text.toString(); show(tcpHelp, if (t.isBlank() || TcpAddress.normalise(t) != null) null else TcpAddress.HELP) }
            val tcpBox = column().apply {
                addView(caption("Adapter address and port")); addView(space(4)); addView(tcp); addView(tcpHelp)
                addView(caption("Most Wi-Fi adapters use 192.168.0.10:35000. Your adapter's leaflet says if yours differs. " +
                    "Join the adapter's Wi-Fi network first."))
            }
            fun showKind() { bleBox.visibility = if (kinds.checkedRadioButtonId == rBle.id) View.VISIBLE else View.GONE; tcpBox.visibility = if (bleBox.visibility == View.VISIBLE) View.GONE else View.VISIBLE }
            kinds.setOnCheckedChangeListener { _, _ -> showKind() }
            showKind()
            val auto = CheckBox(this@PhoneSettingsActivity).apply {
                text = "Connect when the app opens"; textSize = 15f; setTextColor(c.ink); isChecked = s.autoConnect
                buttonTintList = ColorStateList.valueOf(c.accent)
            }
            col.addView(card(title("OBD adapter"),
                muted(if (Connection.configured(this@PhoneSettingsActivity)) Connection.adapterText(this@PhoneSettingsActivity) else "No adapter chosen yet. Tap Set up adapter."),
                space(10),
                row(button("Set up adapter", Ui.Kind.PRIMARY) { save(); form = null; startActivity(Intent(this@PhoneSettingsActivity, SetupActivity::class.java)) }),
                space(4), auto,
                caption("If the link drops, the app reconnects by itself, waiting a little longer each time."),
                space(10), overline("Or enter the address by hand"),
                caption("Only if Set up adapter can't find it. An empty or wrong address is not saved, so the adapter above stays in use."),
                kinds, space(6), bleBox, tcpBox))

            // car
            val car = Vehicle.load(this@PhoneSettingsActivity)
            val gears = input(car.gearsText(), hint = "e.g. 7.2 13.6 20.2 28.3 34.0")
            val gearsHelp = problem()
            watch(gears) { show(gearsHelp, Vehicle.gearsProblem(gears.text.toString())) }
            val measureMsg = caption("").apply { visibility = View.GONE }
            val measure = button("Measure from my drives") {}
            measure.setOnClickListener {
                measure.isEnabled = false
                show(measureMsg, "Measuring… this can take a minute. The gears are saved when it is done.")
                Thread {
                    val files = DrivesActivity.all(this@PhoneSettingsActivity).take(MEASURE_DRIVES)
                    val r = GearMeasure.measureFiles(files)
                    main.post {
                        measure.isEnabled = true
                        if (r.gears.size < 2) {
                            // the record box is built further down; read the one showing now
                            val recording = form?.record?.isChecked ?: Settings.get(this@PhoneSettingsActivity).record
                            show(measureMsg, when {
                                files.isEmpty() && !recording -> "Drive recording is off, so there are no drives to measure. " +
                                    "Turn on Record every drive below, connect, drive for 10 minutes using every gear, then tap Measure again."
                                files.isEmpty() -> "No recorded drives yet. Connect to the adapter, drive for 10 minutes using every gear, " +
                                    "then tap Measure again."
                                else -> "Not enough driving yet. Drive for 10 minutes using every gear, then tap Measure again."
                            })
                            return@post
                        }
                        // saved at once, so the result is kept even if the user left this screen while it ran;
                        // the engine size and fuel stay as saved (a field being typed is saved on leaving)
                        val old = Vehicle.load(this@PhoneSettingsActivity)
                        Vehicle.save(this@PhoneSettingsActivity, r.text(), old.displacementText(), old.fuel)
                        // the screen may have redrawn while measuring: fill the field that is showing now
                        (form?.gears ?: gears).setText(r.text())
                        show(measureMsg, "Found ${r.gears.size} gears from ${r.drives} drive${if (r.drives == 1) "" else "s"}: ${r.text()}. " +
                            "Saved. A gear used only briefly (often 1st) can be missing. Drive a little longer in it, or type it in front.")
                    }
                }.start()
            }
            val disp = input(car.displacementText(), hint = "e.g. 1.2")
                .apply { inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL }
            val dispHelp = problem()
            watch(disp) { show(dispHelp, if (Vehicle.parseDisplacement(disp.text.toString()) == null) Vehicle.DISPLACEMENT_HELP else null) }
            val fuels = Vehicle.FUELS.keys.toList()
            val fuel = Spinner(this@PhoneSettingsActivity).apply {
                adapter = ArrayAdapter(this@PhoneSettingsActivity, android.R.layout.simple_spinner_dropdown_item, FUEL_LABELS)
                setSelection(maxOf(0, fuels.indexOf(car.fuel)))
            }
            col.addView(card(title("Your car"), muted("Optional. Used for the estimated gear and the fuel-use estimate."), space(8),
                caption("Gears: your speed at 1000 rpm in each gear. Tap Measure, or type them, lowest first."),
                gears, gearsHelp, space(6), measure, measureMsg, space(8),
                caption("Engine size in litres (1197 cc = 1.2). Needed for the fuel-use estimate."), disp, dispHelp, space(8),
                caption("Fuel. Check the label on the fuel pump. Diesel cars: the fuel estimate is for petrol engines and will be wrong."),
                fuel))

            // recording
            val record = CheckBox(this@PhoneSettingsActivity).apply {
                text = "Record every drive"; textSize = 15f; setTextColor(c.ink); isChecked = s.record
                buttonTintList = ColorStateList.valueOf(c.accent)
            }
            col.addView(card(title("Drive recording"), record,
                caption("While connected, the values are saved to a file on this phone, one per drive. Replay them from Drives. " +
                    "While recording, tap the REC pill on the dashboard to mark a moment. In a replay, Next mark jumps to it.")))

            // dashboard layouts: the phone's own list, with plain names
            val all = LayoutStore.names(this@PhoneSettingsActivity)
            layoutNames = LayoutStore.phoneNames(all)
            val current = LayoutStore.forPhone(s.layout, all).let { if (it in layoutNames) it else LayoutStore.DEFAULT_PHONE }
            val layout = Spinner(this@PhoneSettingsActivity).apply {
                adapter = ArrayAdapter(this@PhoneSettingsActivity, android.R.layout.simple_spinner_dropdown_item, layoutNames.map(LayoutStore::label))
                setSelection(maxOf(0, layoutNames.indexOf(current)))
            }
            val url = input(s.dashUrl, hint = "http://192.168.1.20:8780")
            val syncMsg = caption("")
            col.addView(card(title("Dashboard"), caption("Layout"), layout,
                caption("Everyday driving is the normal view. The others each help check one problem."), space(8),
                overline("PC dashboard (optional)"),
                caption("If you run the PC dashboard (obddash), enter its address to copy its layouts and car numbers. " +
                    "Leave it empty if you don't use it."),
                split(url, button("Sync") {
                    val target = url.text.toString()
                    if (target.isBlank()) { syncMsg.text = "Enter the PC's address first."; return@button }
                    syncMsg.text = "Syncing…"
                    Thread {
                        var synced: List<String>? = null
                        val msg = try {
                            synced = LayoutStore.sync(this@PhoneSettingsActivity, target)
                            "Synced: " + synced.joinToString(", ") { LayoutStore.label(it) }
                        } catch (e: Exception) { "Sync failed. " + LayoutStore.syncError(e) }
                        val ok = synced != null
                        main.post {
                            syncMsg.text = msg
                            if (!ok) return@post
                            // keep the layout that was chosen; the list only gains or loses synced layouts
                            val keep = layoutNames.getOrNull(layout.selectedItemPosition)
                            val now = LayoutStore.names(this@PhoneSettingsActivity)
                            layoutNames = LayoutStore.phoneNames(now)
                            layout.adapter = ArrayAdapter(this@PhoneSettingsActivity, android.R.layout.simple_spinner_dropdown_item, layoutNames.map(LayoutStore::label))
                            layout.setSelection(maxOf(0, layoutNames.indexOf(keep ?: LayoutStore.DEFAULT_PHONE)))
                            // only when the PC sent car numbers: otherwise gears just measured or typed stay in the fields
                            if (synced?.contains("car settings") == true) redrawCar()
                        }
                    }.start()
                }), syncMsg))

            form = Form(kinds, rBle.id, mac, tcp, gears, disp, fuel, record, layout, url, auto)
            // the permission was just given: carry on with the Find the user tapped, on the views of the latest render
            // (the screen redraws again when it resumes after the dialog)
            lastFind = { find(found, mac, setKind) }
            if (findAfterPermission && Connection.missingPermissions(this@PhoneSettingsActivity, forScan = true).isEmpty()) {
                findAfterPermission = false; permDenied = false
                main.post { lastFind?.invoke() }
            }

            // sections from the build's extensions (the GitHub build's App updates): kept across re-renders,
            // so a download in progress keeps its panel
            for (x in Extensions.all) {
                val v = sections[x] ?: x.section(this@PhoneSettingsActivity, ui)?.also { sections[x] = it } ?: continue
                (v.parent as? android.view.ViewGroup)?.removeView(v)
                col.addView(v)
            }

            col.addView(card(title("This device"),
                muted("This phone: ${s.deviceName}"), space(8),
                caption("Only for a spare phone or tablet that stays in the car as its screen. It shows the dashboard full screen, " +
                    "records every drive and sends the drives to your own phone."),
                space(8),
                button("Use this device as the head unit instead", Ui.Kind.GHOST) { confirmHeadUnit() }))
            col.addView(caption("Changes are saved when you leave this screen.").apply { gravity = android.view.Gravity.CENTER; setPadding(0, dp(4), 0, dp(8)) })
        }
    }

    /** A sync can bring the car's numbers from the PC: show them in the fields, keeping the rest of the form. */
    private fun redrawCar() {
        val f = form ?: return
        val car = Vehicle.load(this)
        f.gears.setText(car.gearsText())
        f.disp.setText(car.displacementText())
        f.fuel.setSelection(maxOf(0, Vehicle.FUELS.keys.toList().indexOf(car.fuel)))
    }

    /** Switching to head-unit mode takes over the whole screen, so it asks first. */
    private fun confirmHeadUnit() {
        AlertDialog.Builder(this).setTitle("Use this phone as the car's head unit?")
            .setMessage("It will show the dashboard full screen, sideways, always connect to the adapter and record every drive. " +
                "To come back, tap the status dot at the top right of the dashboard to open Settings, then tap Switch to phone mode.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Switch") { _, _ ->
                save(); form = null
                Connection.disconnect()
                val st = Settings.get(this)
                st.record = true  // as the message above says: a head unit records every drive
                if (st.deviceName == Settings.defaultName(Settings.PHONE)) st.deviceName = Settings.defaultName(Settings.HEAD_UNIT)
                // the head unit has its own short version of each layout
                val head = st.layout + "-headunit"
                if (!st.layout.endsWith("-headunit") && head in LayoutStore.names(this)) st.layout = head
                st.mode = Settings.HEAD_UNIT; st.save(this)
                startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            }.show()
    }

    /** Lists the paired adapters at once, then adds what a Bluetooth LE scan finds. Tapping one chooses it. */
    private fun find(list: LinearLayout, target: EditText, setKind: (String) -> Unit) {
        stopScan?.invoke(); stopScan = null
        // no Bluetooth at all: say so instead of asking for a permission it can't use
        if (Connection.bluetoothOn() == null) {
            list.removeAllViews(); list.addView(ui.caption("This device has no Bluetooth. Choose Wi-Fi adapter above.")); return
        }
        if (!Connection.askPermissions(this, forScan = true)) { findAfterPermission = true; return }
        list.removeAllViews()
        when (Connection.bluetoothOn()) {
            null -> { list.addView(ui.caption("This device has no Bluetooth. Choose Wi-Fi adapter above.")); return }
            false -> {
                list.addView(ui.caption("Bluetooth is off. Turn it on, then tap Find again."))
                list.addView(ui.button("Turn on Bluetooth", Ui.Kind.PRIMARY) {
                    try { startActivity(Intent(android.bluetooth.BluetoothAdapter.ACTION_REQUEST_ENABLE)) }
                    catch (_: Exception) { try { startActivity(Intent(android.provider.Settings.ACTION_BLUETOOTH_SETTINGS)) } catch (_: Exception) { } }
                })
                return
            }
            true -> {}
        }
        if (Connection.locationOffBlocksScan(this))
            list.addView(ui.caption("Bluetooth LE adapters only show up while Location is on (Android 11 and older). Turn it on in quick settings."))
        fun add(name: String, address: String, kind: String, extra: String) {
            list.addView(ui.button("$name  ·  $address$extra") {
                target.setText(address); setKind(kind)
            }.apply {
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = ui.dp(6) }
            })
        }
        val paired = AdapterScan.paired()
        if (paired.isNotEmpty()) list.addView(ui.overline("Paired with this phone"))
        paired.forEach { add(it.name, it.address, it.kind, if (it.kind == "ble") "  ·  LE" else "") }
        val heading = ui.overline("Bluetooth LE nearby")
        val msg = ui.caption("")
        list.addView(heading); list.addView(msg)
        val seen = paired.map { it.address }.toHashSet()
        stopScan = AdapterScan.start(
            onFound = { name, address, rssi -> if (seen.add(address)) add(name, address, "ble", "  ·  $rssi dBm") },
            onMessage = { msg.text = it },
            onDone = {
                stopScan = null
                // keep a problem the scan reported; otherwise say what to do next
                if (!msg.text.startsWith("Scanning")) return@start
                msg.text = if (seen.size == paired.size && paired.isEmpty())
                    "Nothing found. Check the adapter is in the car's port and its light is on (some need the ignition on). " +
                        "A classic adapter must be paired first, in Bluetooth settings below. Then tap Find again."
                    else "Tap your adapter. Names like OBDII, OBDBLE, V-LINK or IOS-Vlink are typical."
            },
        )
    }

    companion object {
        /** Measure from my drives reads this many of the newest recordings. */
        const val MEASURE_DRIVES = 20
        /** The fuel list's words, in the order of Vehicle.FUELS. */
        val FUEL_LABELS = listOf("Petrol, no ethanol (E0)", "Petrol with up to 10% ethanol (E10)", "Petrol with up to 20% ethanol (E20)")
    }
}
