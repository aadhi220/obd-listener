package com.obdl.dash

import android.app.Activity
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import com.obdl.obd.Channels

/**
 * Live readings for another app on the same head unit, such as a launcher that shows the engine speed.
 * An app gets them only after the user allowed it once in [ShareActivity]. While one is listening, the link to
 * the adapter is up even without the dashboard on the screen.
 *
 * The other app binds with the action [LiveService.ACTION] and talks through a Messenger:
 * - it sends [LiveService.LISTEN] with its own Messenger in replyTo and the channel ids it wants in "channels";
 * - it gets [LiveService.READINGS] a few times a second: "state" (as on the dashboard), and one entry per
 *   channel id, a Double, a Boolean or a String. Entries are there only while the car is answering;
 * - or it gets [LiveService.REFUSED] and has to start [ShareActivity] for a result first.
 */
class LiveService : Service() {
    private class Client(val out: Messenger, val channels: List<String>)

    private val main = Handler(Looper.getMainLooper())
    private val clients = LinkedHashMap<IBinder, Client>()
    private var sent = -1L
    private var sentAt = 0L
    private var offSince = 0L

    private val inbox = Messenger(object : Handler(Looper.getMainLooper()) {
        override fun handleMessage(m: Message) {
            val out = m.replyTo ?: return
            when (m.what) {
                LISTEN -> {
                    if (!LiveShare.allowed(this@LiveService, m.sendingUid)) { send(out, REFUSED, Bundle()); return }
                    val ids = m.data?.getStringArray("channels").orEmpty().filter { it in Channels.BY_ID }.take(MAX_CHANNELS)
                    if (clients.put(out.binder, Client(out, ids)) == null)
                        try { out.binder.linkToDeath({ main.post { drop(out.binder) } }, 0) } catch (_: Exception) { drop(out.binder); return }
                    changed()
                }
                STOP -> drop(out.binder)
            }
        }
    })

    override fun onBind(i: Intent): IBinder = inbox.binder

    override fun onDestroy() { clients.clear(); changed(); super.onDestroy() }

    private fun drop(b: IBinder) { if (clients.remove(b) != null) changed() }

    private fun changed() {
        Store.shared = clients.values.flatMap { it.channels }.associateWith { if (it in FAST) 4.0 else 0.5 }
        main.removeCallbacks(tick); sent = -1L
        if (clients.isEmpty()) LiveShare.letGoSoon()
        else { LiveShare.hold(); main.post(tick) }
    }

    private val tick = object : Runnable {
        override fun run() {
            keepLink()
            val now = System.currentTimeMillis()
            // a quiet car still gets a sign of life, so the other app can tell old values from a steady engine
            if (Store.version != sent || now - sentAt > 1000) { sent = Store.version; sentAt = now; push() }
            main.postDelayed(this, 200)
        }
    }

    /** Brings the link up, or back after a replay ended. A head unit only: a phone connects when its user says so. */
    private fun keepLink() {
        if (Connection.on || Store.clock != null) { offSince = 0L; return }
        val now = System.currentTimeMillis()
        if (offSince == 0L) offSince = now
        // a replay cuts the link a moment before its clock starts: don't grab the adapter in between
        if (now - offSince < 1500) return
        offSince = 0L
        if (Settings.get(this).mode == Settings.HEAD_UNIT && Connection.configured(this) &&
            (Settings.get(this).sourceKind == "tcp" || Connection.missingPermissions(this).isEmpty())) Connection.connect(this)
    }

    private fun push() {
        val live = Store.clock == null && Store.state == "live"
        val state = when {
            Store.clock != null -> "replay"
            Settings.get(this).mode != Settings.HEAD_UNIT -> "phone mode"
            !Connection.configured(this) -> "no adapter"
            else -> Store.state
        }
        for (c in clients.values.toList()) send(c.out, READINGS, Bundle().apply {
            putString("state", state)
            if (live) for (id in c.channels) when (val v = Store.values[id]) {
                is Double -> putDouble(id, v)
                is Boolean -> putBoolean(id, v)
                is String -> putString(id, v)
            }
        })
    }

    private fun send(to: Messenger, what: Int, b: Bundle) {
        try { to.send(Message.obtain(null, what).apply { data = b }) } catch (_: Exception) { drop(to.binder) }
    }

    companion object {
        const val ACTION = "com.obdl.dash.LIVE"
        const val LISTEN = 1
        const val STOP = 2
        const val READINGS = 10
        const val REFUSED = 11
        private const val MAX_CHANNELS = 12
        private val FAST = setOf("rpm", "speed", "load", "throttle", "boost", "map", "gear", "pedal_d")
    }
}

/** Who may read the live values, and how long the link stays up for them. */
object LiveShare : Extension {
    private const val KEY = "shareWith"
    private const val HOLDER = "shared"
    private val main = Handler(Looper.getMainLooper())
    // apps change screens in between: a short gap must not cut the link and split the drive
    private val letGo = Runnable { Connection.letGo(HOLDER) }

    fun hold() { main.removeCallbacks(letGo); Connection.hold(HOLDER) }
    fun letGoSoon() { main.removeCallbacks(letGo); main.postDelayed(letGo, 20_000) }

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("obddash", Context.MODE_PRIVATE)
    fun apps(ctx: Context): Set<String> = prefs(ctx).getStringSet(KEY, emptySet())!!.toSet()
    fun set(ctx: Context, pkg: String, on: Boolean) =
        prefs(ctx).edit().putStringSet(KEY, if (on) apps(ctx) + pkg else apps(ctx) - pkg).apply()

    fun allowed(ctx: Context, uid: Int): Boolean =
        ctx.packageManager.getPackagesForUid(uid).orEmpty().any { it in apps(ctx) }

    fun name(ctx: Context, pkg: String): String = try {
        ctx.packageManager.let { it.getApplicationLabel(it.getApplicationInfo(pkg, 0)).toString() }
    } catch (_: Exception) { pkg }

    /** In settings, only once an app has been allowed: who reads along, and a way to stop it. */
    override fun section(act: Activity, kit: Ui): View? {
        if (apps(act).isEmpty()) return null
        val card = kit.card(kit.title("Apps that read live values"))
        for (pkg in apps(act)) {
            var row: View? = null
            row = kit.split(kit.body(name(act, pkg)), kit.button("Stop sharing") { set(act, pkg, false); row?.visibility = View.GONE })
            card.addView(row)
        }
        return card
    }
}

/** Asks the user whether the app that opened this may read the live values. Start it for a result. */
class ShareActivity : Activity() {
    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        // only a start for a result says for certain who is asking
        val pkg = callingPackage
        if (pkg == null) { finish(); return }
        if (pkg in LiveShare.apps(this)) { setResult(RESULT_OK); finish(); return }
        val name = LiveShare.name(this, pkg)
        val kit = Ui(this, dark = true)
        fun answer(yes: Boolean) { if (yes) { LiveShare.set(this, pkg, true); setResult(RESULT_OK) }; finish() }
        val card = kit.card(
            kit.title("Share live car values with $name?"),
            kit.muted("$name can then show values such as engine speed and coolant temperature. While it is on the screen, " +
                "OBD Dash connects to the adapter and records the drive. You can stop this in OBD Dash settings."),
            kit.space(14),
            kit.row(kit.button("Don't allow") { answer(false) }, kit.button("Allow", Ui.Kind.PRIMARY) { answer(true) }),
        )
        // high on the screen: the lower part of some head units takes no touches
        setContentView(FrameLayout(this).apply {
            setBackgroundColor(0x99000000.toInt())
            addView(card, FrameLayout.LayoutParams(minOf(kit.dp(560), resources.displayMetrics.widthPixels - kit.dp(48)),
                FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = kit.dp(40) })
        })
    }
}
