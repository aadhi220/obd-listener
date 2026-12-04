package com.obdl.dash

import android.app.AlertDialog
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.LinearLayout
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Paired head units and laptops: sync status, Sync and Unpair, and pairing a new one. obdsync://pair links
 * from the camera arrive at the home screen, which hands them here.
 */
class DevicesActivity : PhoneScreen() {
    override fun onCreate(b: Bundle?) { super.onCreate(b); handleLink(intent) }
    override fun onNewIntent(i: Intent) { super.onNewIntent(i); setIntent(i); handleLink(i) }

    private fun startSync(only: String?) {
        // a sync already running queues this request itself (PhoneSync.syncAll)
        Thread { PhoneSync.syncAll(applicationContext, only) { redraw() } }.apply { isDaemon = true }.start()
        redraw()
    }

    override fun render() {
        topBar("Paired devices")
        with(ui) {
            val peers = Pairing.peers(this@DevicesActivity, Pairing.LISTENERS)
            val (n, bytes) = PhoneSync.held(this@DevicesActivity)
            val conf = PhoneSync.confirmed(this@DevicesActivity).length()
            val dev = card(split(title("Devices"), badge("$n drives here", Ui.Tone.NEUTRAL)))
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

            val pair = card(title("Pair a new device"),
                muted("On the head unit: tap the dot at the top right, then Pair a phone. On the PC: Phone sync, then Pair a phone. " +
                    "Point this phone's camera at the code and tap the obdsync link.\n\nIf the camera only shows the text, copy it and tap Paste."))
            pair.addView(space(12))
            pair.addView(button("Paste pairing link") { pasteLink() })
            col.addView(pair)
        }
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
            i.removeExtra("synchost"); redraw(); startSync(null)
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
                        redraw(); startSync(r.id)
                    }.show()
            }
        }
    }

    private fun confirmUnpair(p: Pairing.Peer) {
        AlertDialog.Builder(this).setTitle("Unpair ${p.name}?")
            .setMessage("This phone forgets its key. Pair again with a new code from that device to sync with it.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Unpair") { _, _ -> Pairing.removePeer(this, Pairing.LISTENERS, p.id); redraw() }.show()
    }

    /** A refused link on a device still in head-unit mode goes back to the dashboard. */
    private fun alert(title: String, msg: String) {
        AlertDialog.Builder(this).setTitle(title).setMessage(msg).setPositiveButton("OK", null)
            .setOnDismissListener { if (Settings.get(this).mode == Settings.HEAD_UNIT) finish() }.show()
    }
}
