package com.obdl.dash

import android.app.AlertDialog
import android.os.Bundle
import android.widget.TextView

/**
 * Trouble codes on the phone: reads stored, pending and permanent codes and the freeze frame through the shared
 * connection, explains each code in plain words ([DtcInfo]) with how urgent it is, and clears them after a
 * warning. Connects first if needed.
 */
class CodesActivity : PhoneScreen() {
    override val refreshMs = 500L

    /** A read was asked for and has no answer yet. */
    private var asking = false
    /** The last request went out before the car was live: ask again once it is. */
    private var askedLive = false
    private var askedAt = 0L
    private var statusView: TextView? = null
    private var shownKey = ""

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        if (Connection.on) read()
    }

    private fun read() {
        Store.dtc = null; Store.dtcError = null
        asking = true; askedAt = System.currentTimeMillis()
        askedLive = Store.state == "live"
        Connection.request("dtc")
    }

    private fun connectAndRead() {
        if (!Connection.askPermissions(this)) return
        Connection.connect(this); read(); redrawNow()
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, res: IntArray) {
        super.onRequestPermissionsResult(code, perms, res)
        if (code == Connection.REQUEST && Connection.missingPermissions(this).isEmpty()) { Connection.reconnect(this); read() }
        redrawNow()
    }

    private fun key() = "${Connection.on}|${Store.state == "live"}|${System.identityHashCode(Store.dtc)}|${Store.dtcError}|$asking"

    override fun onTick() {
        // a request made while still connecting fails with "car not connected": ask again once live
        if (asking && !askedLive && Store.state == "live") { askedLive = true; Store.dtcError = null; Connection.request("dtc") }
        if (asking && (Store.dtc != null || (Store.dtcError != null && askedLive))) asking = false
        if (key() != shownKey) redrawNow() else statusView?.text = statusText()
    }

    private fun statusText(): String {
        val wait = if (System.currentTimeMillis() - askedAt > 20000) "\nThe car isn't answering yet: is the ignition on and the adapter in range?" else ""
        return "Asking the car…  (${Connection.stateText()}${if (Store.detail.isNotEmpty()) " · " + Store.detail.take(60) else ""})$wait"
    }

    override fun render() {
        shownKey = key(); statusView = null
        topBar("Trouble codes")
        with(ui) {
            if (!Connection.configured(this@CodesActivity)) {
                col.addView(card(muted("Choose your OBD adapter in Settings first."), space(10),
                    button("Open settings", Ui.Kind.PRIMARY) { startActivity(android.content.Intent(this@CodesActivity, PhoneSettingsActivity::class.java)) }))
                return
            }
            if (!Connection.on) {
                col.addView(card(muted("Connect to the adapter to read the car's trouble codes. Switch the ignition on first."), space(10),
                    button("Connect and read", Ui.Kind.PRIMARY) { connectAndRead() }))
                return
            }
            val dtc = Store.dtc
            val err = Store.dtcError?.takeIf { askedLive || !asking }
            when {
                dtc != null -> report(dtc)
                err != null -> col.addView(card(title("Couldn't read codes"), muted(err + if (Store.state != "live") "\nState: ${Connection.stateText()} ${Store.detail}" else "")))
                asking -> col.addView(card(muted(statusText()).also { statusView = it }))
                else -> col.addView(card(muted("Tap Read codes to ask the car.")))
            }
            col.addView(row(
                button("Read codes", Ui.Kind.PRIMARY) { read(); redrawNow() }.apply { isEnabled = !asking },
                // clearing needs the car answering, or the request is lost
                button("Clear codes…", Ui.Kind.DANGER) { confirmClear() }.apply { isEnabled = Store.state == "live" && !asking },
            ))
        }
    }

    /** Codes whose explanation is open; tapping a code opens or closes it. */
    private val open = HashSet<String>()

    /** The summary, one card per kind of code, and the freeze frame. */
    private fun report(d: com.obdl.obd.DtcReport) = with(ui) {
        val info = DtcInfo.get(this@CodesActivity)
        val worst = d.all.maxOfOrNull { info.describe(it).severity }
        val mil = Store.values["mil"] as? Boolean
        val counts = listOf("stored" to d.stored.size, "pending" to d.pending.size, "permanent" to d.permanent.size)
            .filter { it.second > 0 }.joinToString(" · ") { "${it.second} ${it.first}" }
        col.addView(card(
            split(title(when {
                d.isEmpty -> "No codes"
                d.all.size == 1 -> "1 code"
                d.all.size < d.stored.size + d.pending.size + d.permanent.size -> "${d.all.size} different codes"
                else -> "${d.all.size} codes"
            }),
                if (worst == null) badge("All clear", Ui.Tone.OK) else badge(DtcInfo.severityText(worst), DtcInfo.tone(worst))),
            muted(if (d.isEmpty) "The engine computer reports nothing stored, pending or permanent." else counts),
            *listOfNotNull(mil?.let { caption("Check-engine light: ${if (it) "on" else "off"}").apply { setPadding(0, dp(4), 0, 0) } }).toTypedArray(),
        ))
        kind(info, "Stored", "Confirmed faults. These turn the check-engine light on.", d.stored)
        kind(info, "Pending", "Seen once. The car confirms them if they happen again on a later drive.", d.pending)
        kind(info, "Permanent", "Kept by the car until its own tests pass on later drives. Clearing can't remove them.", d.permanent)
        d.freeze?.let { f ->
            val items = FreezeText.items(f)
            if (items.isNotEmpty()) col.addView(card(title("Freeze frame"),
                muted("What the car measured when it stored ${f.code}: a clue to the conditions behind it."), space(6),
                *items.map { split(body(it.label), body(it.value).apply {
                    typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL) }) }.toTypedArray()))
        }
        if (!d.isEmpty) col.addView(caption("Descriptions are general and in plain words; the exact cause depends on the car. Tap a code to read more.")
            .apply { setPadding(dp(4), 0, dp(4), dp(12)) })
    }

    private fun kind(info: DtcInfo, heading: String, about: String, codes: List<String>) = with(ui) {
        if (codes.isEmpty()) return@with
        val card = card(split(title(heading), badge("${codes.size}", Ui.Tone.NEUTRAL)), caption(about))
        codes.forEach { c ->
            val i = info.describe(c)
            card.addView(divider())
            val item = column().apply {
                addView(split(body(c).apply {
                    textSize = 17f; typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
                }, badge(DtcInfo.severityText(i.severity), DtcInfo.tone(i.severity))))
                addView(body(i.title))
                if (c in open) {
                    if (i.meaning.isNotEmpty()) { addView(space(6)); addView(muted(i.meaning)) }
                    if (i.advice.isNotEmpty()) { addView(space(6)); addView(overline("What to do")); addView(body(i.advice)) }
                    if (!i.exact) { addView(space(4)); addView(caption("No description for this exact code yet; this is what its group usually means.")) }
                }
                isClickable = true; isFocusable = true
                contentDescription = "$c, ${i.title}, ${DtcInfo.severityText(i.severity)}"
                background = android.graphics.drawable.RippleDrawable(
                    android.content.res.ColorStateList.valueOf((ui.c.ink and 0x00FFFFFF) or 0x22000000), null, rounded(android.graphics.Color.WHITE, 8f))
                setOnClickListener { if (!open.remove(c)) open.add(c); redrawNow() }
            }
            card.addView(item)
        }
        col.addView(card)
    }

    private fun confirmClear() {
        AlertDialog.Builder(this).setTitle("Clear all trouble codes?")
            .setMessage("This erases stored and pending codes, the freeze frame and the readiness monitors, and turns the check-engine light off. " +
                "It cannot be undone. Permanent codes stay until the car's own tests pass. If the fault is still there, the codes come back.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Clear codes") { _, _ ->
                // the poller reads the codes again right after clearing
                Store.dtc = null; Store.dtcError = null; asking = true; askedAt = System.currentTimeMillis(); askedLive = Store.state == "live"
                Connection.request("clear"); redrawNow()
            }.show()
    }
}
