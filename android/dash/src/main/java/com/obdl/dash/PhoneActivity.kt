package com.obdl.dash

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Phone mode: pairs with head units and laptops and (in later milestones) carries drives and layouts between
 * them. Opened from the launcher when the app is in phone mode, and by obdsync://pair links from the camera.
 */
class PhoneActivity : Activity() {
    private lateinit var col: LinearLayout

    private lateinit var ui: Ui

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        ui = Ui(this)
        window.setBackgroundDrawable(ui.windowBackground())
        @Suppress("DEPRECATION")
        window.statusBarColor = ui.c.bg
        @Suppress("DEPRECATION")
        window.navigationBarColor = ui.c.bg
        if (!Ui.isNight(this) && android.os.Build.VERSION.SDK_INT >= 23) {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
        }
        col = ui.column(16, 16)
        val scroll = ScrollView(this).apply { addView(col); isFillViewport = true }
        // edge-to-edge on new Android: keep content clear of the status and navigation bars
        @Suppress("DEPRECATION")
        scroll.setOnApplyWindowInsetsListener { v, ins ->
            v.setPadding(ins.systemWindowInsetLeft, ins.systemWindowInsetTop, ins.systemWindowInsetRight, ins.systemWindowInsetBottom)
            ins
        }
        setContentView(scroll)
        render()
        handleLink(intent)
        Extensions.started(this) { render() }
    }

    private val sections = HashMap<Extension, android.view.View>()

    /** Light/dark switched while open: rebuild with the new palette. */
    override fun onConfigurationChanged(cfg: android.content.res.Configuration) {
        super.onConfigurationChanged(cfg)
        if (Ui.isNight(this) != (ui.c === Ui.DARK)) recreate()
    }
    override fun onNewIntent(i: Intent) { super.onNewIntent(i); setIntent(i); handleLink(i) }

    /** Sync starts by itself whenever the app comes to the front (design: "auto-sync on open"). */
    override fun onResume() {
        super.onResume()
        Extensions.resumed(this)
        if (Settings.get(this).mode == Settings.PHONE && Pairing.peers(this, Pairing.LISTENERS).isNotEmpty()) startSync(null)
    }

    override fun onPause() { super.onPause(); if (isFinishing) PhoneSync.cancel = true }

    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    private var redrawQueued = false
    private fun redraw() { if (!redrawQueued) { redrawQueued = true; main.postDelayed({ redrawQueued = false; render() }, 150) } }

    private fun startSync(only: String?) {
        // a sync already running queues this request itself (PhoneSync.syncAll)
        Thread { PhoneSync.syncAll(applicationContext, only) { redraw() } }.apply { isDaemon = true }.start()
        redraw()
    }

    private fun render() {
        col.removeAllViews()
        val s = Settings.get(this)
        with(ui) {
            col.addView(display("OBD Dash"))
            col.addView(muted("Phone · ${if (s.mode == Settings.PHONE) s.deviceName else Settings.defaultName(Settings.PHONE)}"))
            for (n in Extensions.notices()) col.addView(badge(n, Ui.Tone.ACCENT).apply { setPadding(dp(10), dp(3), dp(10), dp(3)) },
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })
            col.addView(space(16))

            // your car
            val car = card(title("Your car"),
                muted("The live dashboard and trouble codes connect to the OBD adapter directly. Use them when the head unit " +
                    "isn't connected to it: the adapter takes one connection at a time."))
            car.addView(space(12))
            car.addAll(
                button("Live dashboard", Ui.Kind.PRIMARY) { openDash("live") },
                row(button("Replay a drive") { openDash("replay") }, button("Trouble codes") { openDash("codes") }),
            )
            col.addView(car)

            // paired devices
            val peers = Pairing.peers(this@PhoneActivity, Pairing.LISTENERS)
            val (n, bytes) = PhoneSync.held(this@PhoneActivity)
            val conf = PhoneSync.confirmed(this@PhoneActivity).length()
            val dev = card(split(title("Paired devices"), badge("$n drives here", Ui.Tone.NEUTRAL)))
            if (peers.isEmpty()) dev.addView(muted("None yet. Pair the head unit first, then your laptop."))
            val date = SimpleDateFormat("d MMM yyyy", Locale.US)
            peers.forEachIndexed { i, p ->
                if (i > 0) dev.addView(divider()) else dev.addView(space(8))
                val kind = when (PhoneSync.role(p.id)) { "laptop" -> "Laptop"; "headunit" -> "Head unit"; else -> "Device" }
                val info = column().apply {
                    addView(body(p.name).apply { typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL) })
                    addView(caption("$kind · paired ${date.format(Date(p.pairedAt))}" + (if (p.lastIp.isNotEmpty()) " · last at ${p.lastIp}" else "")))
                    PhoneSync.status[p.id]?.let { st ->
                        val tone = when (st.state) { "done" -> Ui.Tone.OK; "error", "not found" -> Ui.Tone.BAD; else -> Ui.Tone.WARN }
                        val prog = if (st.state == "syncing" && st.total > 0) " ${st.done}/${st.total}" else ""
                        addView(space(6))
                        addView(badge("${st.state}$prog", tone), LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
                        if (st.detail.isNotEmpty()) addView(caption(st.detail))
                    }
                }
                dev.addView(split(info, button("Sync") { startSync(p.id) }.apply { isEnabled = !PhoneSync.running },
                    button("Unpair", Ui.Kind.GHOST) { confirmUnpair(p) }))
            }
            dev.addView(space(10))
            dev.addView(caption("%.1f MB on this phone · $conf confirmed on a laptop. To send drives to your PC, open Phone sync in the PC dashboard and pair this phone.".format(bytes / 1048576.0)))
            if (PhoneSync.running) { dev.addView(space(8)); dev.addView(button("Stop syncing", Ui.Kind.DANGER) { PhoneSync.cancel = true }) }
            col.addView(dev)

            // pairing
            val pair = card(title("Pair a new device"),
                muted("On the head unit: tap the dot at the top right, then Pair a phone. On the PC: Phone sync, then Pair a phone. " +
                    "Point this phone's camera at the code and tap the obdsync link.\n\nIf the camera only shows the text, copy it and tap Paste."))
            pair.addView(space(12))
            pair.addView(button("Paste pairing link") { pasteLink() })
            col.addView(pair)

            // sections from the build's extensions (the GitHub build's App updates): kept across re-renders,
            // so a download in progress keeps its panel
            for (x in Extensions.all) {
                val v = sections[x] ?: x.section(this@PhoneActivity, ui)?.also { sections[x] = it } ?: continue
                (v.parent as? android.view.ViewGroup)?.removeView(v)
                col.addView(v)
            }

            col.addView(button("Use this device as the head unit instead", Ui.Kind.GHOST) {
                val st = Settings.get(this@PhoneActivity)
                if (st.deviceName == Settings.defaultName(Settings.PHONE)) st.deviceName = Settings.defaultName(Settings.HEAD_UNIT)
                st.mode = Settings.HEAD_UNIT; st.save(this@PhoneActivity)
                startActivity(Intent(this@PhoneActivity, MainActivity::class.java)); finish()
            })
            col.addView(caption("Device id ${s.deviceId.take(8)}").apply { gravity = android.view.Gravity.CENTER; setPadding(0, dp(8), 0, 0) })
        }
    }
    /** The dashboard (MainActivity) in phone mode; Back returns here. */
    private fun openDash(open: String) {
        startActivity(Intent(this, MainActivity::class.java).putExtra("phoneDash", true).putExtra("open", open))
    }

    private fun pasteLink() {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val t = cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString()?.trim()
        if (t.isNullOrEmpty()) { alert("Nothing to paste", "Copy the obdsync://pair link from the camera app first."); return }
        offer(Uri.parse(t))
    }

    private fun handleLink(i: Intent?) {
        // testing: adb shell am start -n com.obdl.dash/.PhoneActivity --es synchost 127.0.0.1 (with adb reverse)
        i?.getStringExtra("synchost")?.let { h ->
            for (p in Pairing.peers(this, Pairing.LISTENERS)) Pairing.addPeer(this, Pairing.LISTENERS, p.copy(lastIp = h), durable = true)
            i.removeExtra("synchost"); render(); startSync(null)
        }
        if (i?.action != Intent.ACTION_VIEW) return
        val uri = i.data ?: return
        i.data = null  // don't offer the same link again after a rotation
        offer(uri)
    }

    private fun offer(uri: Uri) {
        when (val r = Pairing.parse(uri)) {
            is Pairing.Parsed.Bad -> alert("Can't pair", r.why)
            is Pairing.Parsed.Ok -> {
                val s = Settings.get(this)
                val existing = Pairing.peers(this, Pairing.LISTENERS).firstOrNull { it.id == r.id }
                val msg = StringBuilder()
                if (s.mode == Settings.HEAD_UNIT) msg.append("This device is set up as a head unit. Pairing switches it to phone mode.\n\n")
                msg.append(if (existing != null) "Already paired with “${existing.name}”. Replace its key with the new code?"
                           else "Pair with “${r.name}” (id ${r.id.take(8)})? It will be able to sync drives and layouts with this phone.")
                if (r.id == s.deviceId) { alert("Can't pair", "That code belongs to this device."); return }
                AlertDialog.Builder(this).setTitle("Pair device").setMessage(msg)
                    .setNegativeButton("Cancel", null)
                    .setOnDismissListener { if (Settings.get(this).mode == Settings.HEAD_UNIT) finish() }
                    .setPositiveButton("Pair") { _, _ ->
                        if (s.mode != Settings.PHONE) {
                            if (s.deviceName == Settings.defaultName(s.mode)) s.deviceName = Settings.defaultName(Settings.PHONE)
                            s.mode = Settings.PHONE; s.save(this)
                        }
                        Pairing.addPeer(this, Pairing.LISTENERS, Pairing.Peer(r.id, r.name, r.key, r.port, System.currentTimeMillis()), durable = true)
                        render(); startSync(r.id)
                    }.show()
            }
        }
    }

    private fun confirmUnpair(p: Pairing.Peer) {
        AlertDialog.Builder(this).setTitle("Unpair ${p.name}?")
            .setMessage("This phone forgets its key. Pair again with a new code from that device to sync with it.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Unpair") { _, _ -> Pairing.removePeer(this, Pairing.LISTENERS, p.id); render() }.show()
    }

    /** A refused link on a device still in head-unit mode goes back to the dashboard. */
    private fun alert(title: String, msg: String) {
        AlertDialog.Builder(this).setTitle(title).setMessage(msg).setPositiveButton("OK", null)
            .setOnDismissListener { if (Settings.get(this).mode == Settings.HEAD_UNIT) finish() }.show()
    }
}
