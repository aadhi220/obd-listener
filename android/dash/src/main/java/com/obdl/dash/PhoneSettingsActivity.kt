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

    /** The editable fields of the current render. */
    private class Form(val kinds: RadioGroup, val bleId: Int, val mac: EditText, val tcp: EditText, val gears: EditText,
                       val disp: EditText, val fuel: Spinner, val record: CheckBox, val layout: Spinner, val url: EditText)

    override fun onPause() { save(); super.onPause() }

    private fun save() {
        val f = form ?: return
        val s = Settings.get(this)
        val before = Triple(s.sourceKind, s.bleMac, s.tcp)
        s.sourceKind = if (f.kinds.checkedRadioButtonId == f.bleId) "ble" else "tcp"
        s.bleMac = f.mac.text.toString().trim(); s.tcp = f.tcp.text.toString().trim()
        s.record = f.record.isChecked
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
            kinds.check(if (s.sourceKind == "ble") rBle.id else rTcp.id)
            val mac = input(s.bleMac, hint = "Tap Scan to find your adapter")
            val found = column()
            val tcp = input(s.tcp, hint = "192.168.0.10:35000")
            val bleBox = column().apply {
                addView(caption("Adapter address")); addView(space(4))
                addView(split(mac, button("Scan") { scan(found, mac) })); addView(found)
            }
            val tcpBox = column().apply { addView(caption("Adapter address (host:port)")); addView(space(4)); addView(tcp) }
            fun showKind() { bleBox.visibility = if (kinds.checkedRadioButtonId == rBle.id) View.VISIBLE else View.GONE; tcpBox.visibility = if (bleBox.visibility == View.VISIBLE) View.GONE else View.VISIBLE }
            kinds.setOnCheckedChangeListener { _, _ -> showKind() }
            showKind()
            col.addView(card(title("OBD adapter"), muted("Most cheap ELM327 adapters are Bluetooth. Plug it in and switch the ignition on before scanning."),
                space(6), kinds, space(6), bleBox, tcpBox))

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

            form = Form(kinds, rBle.id, mac, tcp, gears, disp, fuel, record, layout, url)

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

    private fun scan(list: LinearLayout, target: EditText) {
        if (!Connection.askPermissions(this, forScan = true)) return
        list.removeAllViews()
        val msg = ui.caption("")
        list.addView(msg)
        AdapterScan.start(
            onFound = { name, address, rssi ->
                list.addView(ui.button("$name  ·  $address  ·  $rssi dBm") { target.setText(address) }.apply {
                    layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = ui.dp(6) }
                })
            },
            onMessage = { msg.text = it },
            onDone = { if (list.childCount <= 1) msg.text = "No adapters found. Is it plugged in, with the ignition on?" else msg.text = "Tap your adapter. Names like OBDII, OBDBLE, V-LINK or IOS-Vlink are typical." },
        )
    }
}
