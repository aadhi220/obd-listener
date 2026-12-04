package com.obdl.dash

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
import com.obdl.obd.Vehicle

/** The phone's settings: adapter, car, recording, dashboard layouts, build extras, and this device's role. Saved on leaving. */
class PhoneSettingsActivity : PhoneScreen() {
    private var form: Form? = null
    private val sections = HashMap<Extension, View>()
    /** The kind of the chosen Bluetooth adapter: "bt" (classic) or "ble". Set when the user picks one from the list. */
    private var btKind = "bt"

    /** The editable fields of the current render. */
    private class Form(val kinds: RadioGroup, val bleId: Int, val mac: EditText, val tcp: EditText, val gears: EditText,
                       val disp: EditText, val fuel: Spinner, val record: CheckBox, val layout: Spinner, val url: EditText,
                       val auto: CheckBox)

    override fun onPause() { save(); super.onPause() }

    private fun save() {
        val f = form ?: return
        val s = Settings.get(this)
        val before = Triple(s.sourceKind, s.bleMac, s.tcp)
        s.sourceKind = if (f.kinds.checkedRadioButtonId == f.bleId) btKind else "tcp"
        s.bleMac = f.mac.text.toString().trim(); s.tcp = f.tcp.text.toString().trim()
        s.record = f.record.isChecked
        s.autoConnect = f.auto.isChecked
        s.layout = f.layout.selectedItem?.toString() ?: s.layout
        s.dashUrl = f.url.text.toString().trim()
        s.save(this)
        Recorder.enabled = s.record
        Vehicle.save(this, f.gears.text.toString(), f.disp.text.toString(), Vehicle.FUELS.keys.toList()[f.fuel.selectedItemPosition.coerceAtLeast(0)])
        Vehicle.load(this)
        if (Connection.on && before != Triple(s.sourceKind, s.bleMac, s.tcp)) Connection.reconnect(this)
    }

    private fun radio(label: String) = RadioButton(this).apply {
        text = label; textSize = 15f; setTextColor(ui.c.ink); buttonTintList = ColorStateList.valueOf(ui.c.accent); id = View.generateViewId()
    }

    override fun render() {
        val s = Settings.get(this)
        topBar("Settings")
        with(ui) {
            // adapter
            val kinds = RadioGroup(this@PhoneSettingsActivity).apply { orientation = RadioGroup.VERTICAL }
            val rBle = radio("Bluetooth adapter"); val rTcp = radio("Wi-Fi adapter")
            kinds.addView(rBle); kinds.addView(rTcp)
            kinds.check(if (s.sourceKind == "tcp") rTcp.id else rBle.id)
            if (s.sourceKind == "ble" || s.sourceKind == "bt") btKind = s.sourceKind
            val mac = input(s.bleMac, hint = "Tap Find to choose your adapter")
            val kindLabel = caption(kindText())
            val found = column()
            val tcp = input(s.tcp, hint = "192.168.0.10:35000")
            val bleBox = column().apply {
                addView(caption("Adapter address")); addView(space(4))
                addView(split(mac, button("Find") { find(found, mac, kindLabel) })); addView(kindLabel); addView(found)
                addView(space(6))
                addView(caption("A classic Bluetooth adapter must be paired with this phone first, in Android's Bluetooth settings. Its PIN is usually 1234 or 0000."))
                addView(button("Open Bluetooth settings", Ui.Kind.GHOST) {
                    try { startActivity(Intent(android.provider.Settings.ACTION_BLUETOOTH_SETTINGS)) } catch (_: Exception) { }
                })
            }
            val tcpBox = column().apply { addView(caption("Adapter address (host:port)")); addView(space(4)); addView(tcp) }
            fun showKind() { bleBox.visibility = if (kinds.checkedRadioButtonId == rBle.id) View.VISIBLE else View.GONE; tcpBox.visibility = if (bleBox.visibility == View.VISIBLE) View.GONE else View.VISIBLE }
            kinds.setOnCheckedChangeListener { _, _ -> showKind() }
            showKind()
            val auto = CheckBox(this@PhoneSettingsActivity).apply {
                text = "Connect when the app opens"; textSize = 15f; setTextColor(c.ink); isChecked = s.autoConnect
                buttonTintList = ColorStateList.valueOf(c.accent)
            }
            col.addView(card(title("OBD adapter"),
                muted(Connection.adapterText(this@PhoneSettingsActivity) + if (Connection.configured(this@PhoneSettingsActivity)) "" else " (none chosen yet)"),
                space(10),
                row(button("Set up adapter", Ui.Kind.PRIMARY) { save(); form = null; startActivity(Intent(this@PhoneSettingsActivity, SetupActivity::class.java)) }),
                space(4), auto,
                caption("If the link drops, the app reconnects by itself, waiting a little longer each time."),
                space(10), overline("Or enter it by hand"),
                kinds, space(6), bleBox, tcpBox))

            // car
            val car = Vehicle.load(this@PhoneSettingsActivity)
            val gears = input(car.gearsText(), hint = "e.g. 7.2 13.6 20.2 28.3 34.0")
            val disp = input(if (car.displacementL > 0) car.displacementL.toString() else "", hint = "e.g. 1.2")
                .apply { inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL }
            val fuels = Vehicle.FUELS.keys.toList()
            val fuel = Spinner(this@PhoneSettingsActivity).apply {
                adapter = ArrayAdapter(this@PhoneSettingsActivity, android.R.layout.simple_spinner_dropdown_item, listOf("Petrol (E0)", "Petrol E10", "Petrol E20"))
                setSelection(maxOf(0, fuels.indexOf(car.fuel)))
            }
            col.addView(card(title("Your car"), muted("Used for the estimated gear and fuel figures."), space(8),
                caption("Gear ratios: km/h at 1000 rpm in each gear, first gear first"), gears, space(8),
                caption("Engine size in litres, and fuel"), row(disp, fuel)))

            // recording
            val record = CheckBox(this@PhoneSettingsActivity).apply {
                text = "Record every drive"; textSize = 15f; setTextColor(c.ink); isChecked = s.record
                buttonTintList = ColorStateList.valueOf(c.accent)
            }
            col.addView(card(title("Drive recording"), record,
                caption("While connected, the values are saved to a file on this phone, one per drive. Replay them from Drives.")))

            // dashboard layouts
            val names = LayoutStore.names(this@PhoneSettingsActivity)
            val layout = Spinner(this@PhoneSettingsActivity).apply {
                adapter = ArrayAdapter(this@PhoneSettingsActivity, android.R.layout.simple_spinner_dropdown_item, names)
                setSelection(maxOf(0, names.indexOf(s.layout)))
            }
            val url = input(s.dashUrl)
            val syncMsg = caption("")
            col.addView(card(title("Dashboard"), caption("Layout"), layout, space(8),
                caption("PC dashboard address, to copy its layouts and car numbers"),
                split(url, button("Sync") {
                    syncMsg.text = "Syncing…"
                    val target = url.text.toString()
                    Thread {
                        val msg = try { "Synced: " + LayoutStore.sync(this@PhoneSettingsActivity, target).joinToString(", ") } catch (e: Exception) { "Sync failed: ${e.message}" }
                        main.post {
                            syncMsg.text = msg
                            layout.adapter = ArrayAdapter(this@PhoneSettingsActivity, android.R.layout.simple_spinner_dropdown_item, LayoutStore.names(this@PhoneSettingsActivity))
                        }
                    }.start()
                }), syncMsg))

            form = Form(kinds, rBle.id, mac, tcp, gears, disp, fuel, record, layout, url, auto)

            // sections from the build's extensions (the GitHub build's App updates): kept across re-renders,
            // so a download in progress keeps its panel
            for (x in Extensions.all) {
                val v = sections[x] ?: x.section(this@PhoneSettingsActivity, ui)?.also { sections[x] = it } ?: continue
                (v.parent as? android.view.ViewGroup)?.removeView(v)
                col.addView(v)
            }

            col.addView(card(title("This device"),
                muted("${s.deviceName} · id ${s.deviceId.take(8)}"), space(8),
                caption("A car head unit shows the dashboard full screen, records every drive and syncs them to this phone."),
                space(8),
                button("Use this device as the head unit instead", Ui.Kind.GHOST) {
                    save(); form = null
                    Connection.disconnect()
                    val st = Settings.get(this@PhoneSettingsActivity)
                    if (st.deviceName == Settings.defaultName(Settings.PHONE)) st.deviceName = Settings.defaultName(Settings.HEAD_UNIT)
                    st.mode = Settings.HEAD_UNIT; st.save(this@PhoneSettingsActivity)
                    startActivity(Intent(this@PhoneSettingsActivity, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
                }))
            col.addView(caption("Changes are saved when you leave this screen.").apply { gravity = android.view.Gravity.CENTER; setPadding(0, dp(4), 0, dp(8)) })
        }
    }

    private fun kindText() = if (btKind == "ble") "Bluetooth LE" else "Classic Bluetooth"

    /** Lists the paired adapters at once, then adds what a Bluetooth LE scan finds. Tapping one chooses it. */
    private fun find(list: LinearLayout, target: EditText, kindLabel: android.widget.TextView) {
        if (!Connection.askPermissions(this, forScan = true)) return
        list.removeAllViews()
        fun add(name: String, address: String, kind: String, extra: String) {
            list.addView(ui.button("$name  ·  $address$extra") {
                target.setText(address); btKind = kind; kindLabel.text = kindText()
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
        AdapterScan.start(
            onFound = { name, address, rssi -> if (seen.add(address)) add(name, address, "ble", "  ·  $rssi dBm") },
            onMessage = { msg.text = it },
            onDone = {
                msg.text = if (seen.size == paired.size && paired.isEmpty()) "No adapters found. Is it plugged in, with the ignition on?"
                    else "Tap your adapter. Names like OBDII, OBDBLE, V-LINK or IOS-Vlink are typical."
            },
        )
    }
}
