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
    fun sync(ctx: Context, baseUrl: String): List<String> {
        val base = baseUrl.trimEnd('/')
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
