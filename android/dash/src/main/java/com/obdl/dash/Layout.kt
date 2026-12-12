package com.obdl.dash

import android.content.Context
import android.graphics.Color
import com.obdl.obd.Vehicle
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** Same JSON format as obddash/layouts (see obddash/SCHEMA.md). */
class Widget(val o: JSONObject) {
    val type: String = o.optString("type")
    val x get() = o.optDouble("x", 0.0).toFloat()
    val y get() = o.optDouble("y", 0.0).toFloat()
    val w get() = o.optDouble("w", 100.0).toFloat()
    val h get() = o.optDouble("h", 100.0).toFloat()
    fun str(k: String, def: String = "") = if (o.has(k) && !o.isNull(k)) o.optString(k, def) else def
    /** Number or null for "" / missing (meaning: use the channel default). */
    fun num(k: String): Double? {
        if (!o.has(k) || o.isNull(k)) return null
        val v = o.opt(k)
        return when (v) { is Number -> v.toDouble(); is String -> v.toDoubleOrNull(); else -> null }
    }
    fun bool(k: String, def: Boolean) = if (o.has(k)) o.optBoolean(k, def) else def
    val channel get() = str("channel")
    val chartChannels get() = str("channels").split(',').map { it.trim() }.filter { it.isNotEmpty() }.take(3)
    fun channelsUsed(): List<String> = when (type) {
        "chart" -> chartChannels
        "text" -> Regex("\\{(\\w+)\\}").findAll(str("text")).map { it.groupValues[1] }.toList()
        "dtc" -> emptyList()
        else -> listOf(channel).filter { it.isNotEmpty() }
    }
    val rate get() = num("rate") ?: when (type) { "dial" -> 8.0; "chart" -> 6.0; "bar" -> 4.0; "number" -> 2.0; else -> 1.0 }
}

class Page(val name: String, val widgets: List<Widget>)

class Theme(private val o: JSONObject?) {
    private fun c(k: String, d: String) = try { Color.parseColor(o?.optString(k, d)?.ifEmpty { d } ?: d) } catch (_: Exception) { Color.parseColor(d) }
    val bg = c("bg", "#0b0e13"); val panel = c("panel", "#141922"); val ink = c("ink", "#e8ecf2"); val muted = c("muted", "#8a93a4")
    val line = c("line", "#262d39"); val accent = c("accent", "#4c9aff"); val ok = c("ok", "#3ecf8e"); val warn = c("warn", "#f5b74a")
    val alarm = c("alarm", "#ff5d5d")
}

class Layout(val name: String, val w: Float, val h: Float, val theme: Theme, val pages: List<Page>) {
    companion object {
        fun parse(name: String, s: String): Layout {
            val o = JSONObject(s)
            val cv = o.optJSONObject("canvas")
            val pages = ArrayList<Page>()
            val pa = o.optJSONArray("pages") ?: JSONArray()
            for (i in 0 until pa.length()) {
                val p = pa.getJSONObject(i)
                val ws = p.optJSONArray("widgets") ?: JSONArray()
                pages.add(Page(p.optString("name", "Page ${i + 1}"), (0 until ws.length()).map { Widget(ws.getJSONObject(it)) }))
            }
            if (pages.isEmpty()) pages.add(Page("Page 1", emptyList()))
            return Layout(name, cv?.optDouble("w", 1024.0)?.toFloat() ?: 1024f, cv?.optDouble("h", 420.0)?.toFloat() ?: 420f,
                Theme(o.optJSONObject("theme")), pages)
        }
    }
}

/** Bundled layouts (assets/layouts, copied from obddash at build time) + layouts synced from the PC dashboard. */
object LayoutStore {
    /** The everyday layouts; the others each help diagnose one problem (see obddash/make_layouts.py). */
    const val DEFAULT = "drive-headunit"
    const val DEFAULT_PHONE = "drive"

    private fun dir(ctx: Context) = File(ctx.filesDir, "layouts").apply { mkdirs() }

    /** Plain names for the bundled layouts. A layout synced from the PC keeps its own name. */
    private val LABELS = linkedMapOf(
        "drive" to "Everyday driving", "economy" to "Fuel economy", "charging" to "Charging system",
        "overheating" to "Overheating", "rough-idle" to "Rough idle", "hesitation" to "Hesitation",
        "mixture" to "Mixture (air and fuel)", "o2-test" to "O2 sensor test", "throttle" to "Throttle")

    /** What the layout list shows for [name], e.g. "Everyday driving" for "drive". */
    fun label(name: String): String {
        val head = name.endsWith("-headunit")
        val base = LABELS[name.removeSuffix("-headunit")] ?: return name
        return if (head) "$base (head unit)" else base
    }

    /**
     * The layouts a phone offers: a "-headunit" layout is left out when its plain twin exists (the phone shows the
     * twin anyway). The everyday layout comes first, then the bundled ones in a fixed order, then synced ones.
     */
    fun phoneNames(all: List<String>): List<String> {
        val shown = all.filter { !(it.endsWith("-headunit") && it.removeSuffix("-headunit") in all) }
        val order = LABELS.keys.toList()
        return shown.sortedWith(compareBy({ order.indexOf(it).let { i -> if (i < 0) order.size else i } }, { it }))
    }

    /**
     * The layouts a head unit offers: each "-headunit" layout, plus plain layouts that have no "-headunit" twin
     * (the twin is the PC-sized one, too big for the head unit's screen). Same order as [phoneNames].
     */
    fun headUnitNames(all: List<String>): List<String> {
        val shown = all.filter { it.endsWith("-headunit") || "$it-headunit" !in all }
        val order = LABELS.keys.toList()
        return shown.sortedWith(compareBy({ order.indexOf(it.removeSuffix("-headunit")).let { i -> if (i < 0) order.size else i } }, { it }))
    }

    /** What a head unit's layout list shows for [name]: the plain label, without "(head unit)". */
    fun headUnitLabel(name: String): String = label(name).removeSuffix(" (head unit)")

    /** The name a head unit uses for [name]: its "-headunit" twin when there is one. */
    fun forHeadUnit(name: String, all: List<String>): String {
        val head = name.removeSuffix("-headunit") + "-headunit"
        return if (head in all) head else name
    }

    /** The name a phone uses for [name]: its plain twin when [name] is a "-headunit" layout that has one. */
    fun forPhone(name: String, all: List<String>): String {
        val plain = name.removeSuffix("-headunit")
        return if (name != plain && plain in all) plain else name
    }

    /** The PC dashboard's address as typed, made usable: "http://" added when missing, no trailing "/". */
    fun baseUrl(raw: String): String {
        val t = raw.trim().trimEnd('/')
        if (t.isEmpty()) throw IllegalArgumentException("no address")
        return if (Regex("^[A-Za-z][A-Za-z0-9+.-]*://").containsMatchIn(t)) t else "http://$t"
    }

    /** Why a sync or upload to the PC dashboard failed, in plain words. */
    fun syncError(e: Throwable): String = when (e) {
        is IllegalArgumentException, is java.net.MalformedURLException ->
            "That address isn't valid. Type it like http://192.168.1.20:8780."
        is java.net.UnknownHostException, is java.net.ConnectException, is java.net.SocketTimeoutException,
        is java.net.NoRouteToHostException -> "Can't reach the PC. Is the PC dashboard running, and is the PC on the same Wi-Fi?"
        is org.json.JSONException, is IllegalStateException ->
            "Something answered, but it isn't the PC dashboard. Check the address and the port (usually 8780)."
        else -> "Can't reach the PC. Is the PC dashboard running, and is the PC on the same Wi-Fi?"
    }

    fun names(ctx: Context): List<String> {
        val s = sortedSetOf<String>()
        ctx.assets.list("layouts")?.filter { it.endsWith(".json") }?.forEach { s.add(it.removeSuffix(".json")) }
        dir(ctx).listFiles()?.filter { it.name.endsWith(".json") }?.forEach { s.add(it.name.removeSuffix(".json")) }
        return s.toList()
    }

    fun load(ctx: Context, name: String): Layout {
        val f = File(dir(ctx), "$name.json")
        val text = if (f.exists()) f.readText() else ctx.assets.open("layouts/$name.json").bufferedReader().readText()
        return Layout.parse(name, text)
    }

    /**
     * Mirror the PC dashboard's layouts (obddash): every layout there is saved here, and layouts synced earlier
     * that the PC no longer has are removed. Returns the names synced.
     */
    fun sync(ctx: Context, address: String): List<String> {
        val base = baseUrl(address)
        val list = JSONObject(get("$base/api/layouts")).getJSONArray("layouts")
        val done = ArrayList<String>()
        for (i in 0 until list.length()) {
            val n = list.getString(i)
            if (!Regex("^[A-Za-z0-9_-]{1,60}$").matches(n)) continue
            val body = get("$base/api/layouts/" + URLEncoder.encode(n, "UTF-8"))
            Layout.parse(n, body)  // validate before saving
            File(dir(ctx), "$n.json").writeText(body)
            done.add(n)
        }
        dir(ctx).listFiles()?.filter { it.name.endsWith(".json") && it.name.removeSuffix(".json") !in done }?.forEach { it.delete() }
        // the car's gear ratios and engine data, if they're set on the PC (older dashboards don't have this)
        try { if (Vehicle.fromPc(ctx, get("$base/api/vehicle"))) done.add("car settings") } catch (_: Exception) { }
        return done
    }

    private fun get(url: String): String {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 4000; c.readTimeout = 6000
        try {
            if (c.responseCode != 200) throw IllegalStateException("HTTP ${c.responseCode} from $url")
            return c.inputStream.bufferedReader().readText()
        } finally { c.disconnect() }
    }
}
