package com.obdl.dash

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInstaller
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import javax.net.ssl.HttpsURLConnection

/**
 * In-app updates from the public GitHub releases. Nothing is downloaded or installed without a tap: the quiet
 * check (at most once a day, only with a network) just remembers that a newer release exists, which shows as a
 * ring around the dashboard's status dot and in settings. "Download and install" fetches the APK, checks its
 * SHA-256 against the release's SHA256SUMS.txt and hands it to the system installer, which asks to confirm.
 */
object Updater {
    const val LATEST = "https://api.github.com/repos/aadhi220/obd-listener-releases/releases/latest"
    const val PAGE = "https://github.com/aadhi220/obd-listener-releases/releases/latest"
    private const val DAY = 24 * 3600 * 1000L
    private const val MAX_APK = 100L * 1024 * 1024
    const val ACTION_STATUS = "com.obdl.dash.UPDATE_STATUS"

    class Release(val version: String, val notes: String, val page: String, val apkName: String, val apkUrl: String,
                  val apkSize: Long, val sumsUrl: String) {
        fun toJson(): String = JSONObject().put("version", version).put("notes", notes).put("page", page).put("apkName", apkName)
            .put("apkUrl", apkUrl).put("apkSize", apkSize).put("sumsUrl", sumsUrl).toString()

        companion object {
            fun fromStored(s: String) = try {
                val o = JSONObject(s)
                Release(o.getString("version"), o.optString("notes"), o.optString("page", PAGE), o.getString("apkName"),
                    o.getString("apkUrl"), o.optLong("apkSize"), o.getString("sumsUrl"))
            } catch (_: Exception) { null }

            /** The GitHub API's latest-release answer. */
            fun fromGitHub(o: JSONObject): Release {
                val tag = o.getString("tag_name")
                if (UpdateCheck.parseVersion(tag) == null) throw Exception("unexpected release tag $tag")
                val version = tag.trim().removePrefix("v").removePrefix("V")
                var apk: JSONObject? = null; var sums: JSONObject? = null
                val assets = o.optJSONArray("assets")
                for (i in 0 until (assets?.length() ?: 0)) {
                    val a = assets!!.getJSONObject(i)
                    when (a.optString("name")) { "obd-dash-$version.apk" -> apk = a; "SHA256SUMS.txt" -> sums = a }
                }
                if (apk == null) throw Exception("release $version has no app")
                if (sums == null) throw Exception("release $version has no checksum file")
                return Release(version, o.optString("body").trim(), o.optString("html_url", PAGE), apk.getString("name"),
                    apk.getString("browser_download_url"), apk.optLong("size"), sums.getString("browser_download_url"))
            }
        }
    }

    // ------------------------------------------------------------------ state shared by every panel
    enum class Phase { IDLE, CHECKING, UP_TO_DATE, AVAILABLE, DOWNLOADING, NEEDS_PERMISSION, INSTALLING, ERROR }
    @Volatile var phase = Phase.IDLE; private set
    @Volatile var message = ""; private set
    @Volatile var release: Release? = null; private set
    @Volatile var done = 0L; private set
    /** A newer release is known: the dashboard draws a ring around its status dot. */
    @Volatile var hint = false; private set

    private val main = Handler(Looper.getMainLooper())
    private val listeners = LinkedHashSet<() -> Unit>()
    fun listen(f: () -> Unit) { listeners.add(f) }
    fun unlisten(f: () -> Unit) { listeners.remove(f) }
    private fun set(p: Phase, msg: String = "") {
        main.post { phase = p; message = msg; listeners.toList().forEach { it() } }
    }
    private fun notifyProgress() = main.post { listeners.toList().forEach { it() } }

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("updates", Context.MODE_PRIVATE)

    private fun debuggable(ctx: Context) = ctx.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0

    /**
     * The installed version name. A debug build can pretend to be another one
     * (`adb shell am start -n com.obdl.dash/.MainActivity --es updateas 0.5.0`) to try the update flow.
     */
    fun current(ctx: Context): String {
        if (debuggable(ctx)) prefs(ctx).getString("updateAs", null)?.takeIf { UpdateCheck.parseVersion(it) != null }?.let { return it }
        return installed(ctx).first
    }

    @Suppress("DEPRECATION")
    fun installed(ctx: Context): Pair<String, Long> {
        val pi = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        val code = if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode else pi.versionCode.toLong()
        return (pi.versionName ?: "0") to code
    }

    fun setPretend(ctx: Context, v: String?) {
        if (!debuggable(ctx)) return
        prefs(ctx).edit().apply { if (v.isNullOrEmpty()) remove("updateAs") else putString("updateAs", v) }.apply()
        load(ctx)
    }

    /** On start: what the last check found, if it is still newer than this install. */
    fun load(ctx: Context) {
        val r = prefs(ctx).getString("found", null)?.let { Release.fromStored(it) }
        val newer = r != null && UpdateCheck.isNewer(r.version, current(ctx))
        hint = newer
        if (phase == Phase.IDLE || phase == Phase.AVAILABLE || phase == Phase.UP_TO_DATE) {
            release = if (newer) r else null
            phase = if (newer) Phase.AVAILABLE else Phase.IDLE
        }
    }

    @Suppress("DEPRECATION")
    fun online(ctx: Context) = try {
        (ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager).activeNetworkInfo?.isConnected == true
    } catch (_: Exception) { true }

    /** At most once a day and only with a network; never downloads. [onDone] runs on the main thread. */
    fun quietCheck(ctx: Context, onDone: () -> Unit = {}) {
        val app = ctx.applicationContext
        load(app)
        val last = prefs(app).getLong("lastCheck", 0)
        if (System.currentTimeMillis() - last < DAY || !online(app) || phase != Phase.IDLE && phase != Phase.AVAILABLE) { onDone(); return }
        Thread {
            try { remember(app, fetchLatest()) } catch (_: Exception) { /* try again next start */ }
            main.post { load(app); listeners.toList().forEach { it() }; onDone() }
        }.apply { isDaemon = true }.start()
    }

    private fun remember(ctx: Context, r: Release) {
        prefs(ctx).edit().putLong("lastCheck", System.currentTimeMillis()).putString("found", r.toJson()).apply()
    }

    /** "Check for updates". */
    fun check(ctx: Context) {
        val app = ctx.applicationContext
        if (phase == Phase.CHECKING || phase == Phase.DOWNLOADING || phase == Phase.INSTALLING) return
        if (!online(app)) { set(Phase.ERROR, "No network. Connect to Wi-Fi or a hotspot and try again."); return }
        set(Phase.CHECKING)
        Thread {
            try {
                val r = fetchLatest()
                remember(app, r)
                val newer = UpdateCheck.isNewer(r.version, current(app))
                main.post { release = if (newer) r else null; hint = newer }
                set(if (newer) Phase.AVAILABLE else Phase.UP_TO_DATE, if (newer) "" else "You have the latest version (${r.version}).")
            } catch (e: Exception) {
                set(Phase.ERROR, "Couldn't check: ${e.message ?: e.javaClass.simpleName}")
            }
        }.apply { isDaemon = true }.start()
    }

    private fun open(url: String): HttpURLConnection {
        if (!url.startsWith("https://")) throw Exception("refusing a non-HTTPS link")
        return (URL(url).openConnection() as HttpsURLConnection).apply {
            connectTimeout = 15000; readTimeout = 30000; instanceFollowRedirects = true
            setRequestProperty("User-Agent", "obd-dash")
        }
    }

    private fun httpError(c: HttpURLConnection): Exception = when (val code = c.responseCode) {
        403, 429 -> Exception("GitHub is limiting update checks; try again in an hour")
        404 -> Exception("no published release found")
        else -> Exception("GitHub answered $code")
    }

    fun fetchLatest(): Release {
        val c = open(LATEST).apply { setRequestProperty("Accept", "application/vnd.github+json") }
        try {
            if (c.responseCode != 200) throw httpError(c)
            val text = c.inputStream.bufferedReader().use { it.readText() }
            return Release.fromGitHub(JSONObject(text))
        } finally { c.disconnect() }
    }

    private fun fetchText(url: String): String {
        val c = open(url)
        try {
            if (c.responseCode != 200) throw httpError(c)
            return c.inputStream.bufferedReader().use { it.readText() }
        } finally { c.disconnect() }
    }

    private fun fetchFile(url: String, dest: File, onBytes: (Long) -> Unit) {
        val c = open(url)
        try {
            if (c.responseCode != 200) throw httpError(c)
            var n = 0L
            c.inputStream.use { inp ->
                dest.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val k = inp.read(buf)
                        if (k < 0) break
                        n += k
                        if (n > MAX_APK) throw Exception("the download is larger than expected")
                        out.write(buf, 0, k)
                        onBytes(n)
                    }
                }
            }
        } finally { c.disconnect() }
    }

    fun canInstall(ctx: Context) = Build.VERSION.SDK_INT < 26 || ctx.packageManager.canRequestPackageInstalls()

    /** Android 8+: the per-app "Install unknown apps" switch for this app. */
    fun openInstallSetting(act: Activity) {
        if (Build.VERSION.SDK_INT < 26) return
        try {
            act.startActivity(Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${act.packageName}")))
        } catch (_: Exception) {
            act.startActivity(Intent(android.provider.Settings.ACTION_SECURITY_SETTINGS))
        }
    }

    /** "Download and install": download, verify, then the system installer (which asks the user to confirm). */
    fun downloadAndInstall(act: Activity) {
        val r = release ?: return
        val app = act.applicationContext
        if (phase == Phase.DOWNLOADING || phase == Phase.INSTALLING) return
        if (!canInstall(app)) { set(Phase.NEEDS_PERMISSION); return }
        set(Phase.DOWNLOADING); done = 0
        Thread {
            val dir = File(app.cacheDir, "updates").apply { mkdirs(); listFiles()?.forEach { it.delete() } }
            val apk = File(dir, r.apkName)
            try {
                val sums = UpdateCheck.parseSums(fetchText(r.sumsUrl))
                var last = 0L
                fetchFile(r.apkUrl, apk) { n -> done = n; if (n - last > 128 * 1024) { last = n; notifyProgress() } }
                val hash = apk.inputStream().use { UpdateCheck.sha256Hex(it) }
                UpdateCheck.verify(hash, r.apkName, sums)?.let { throw Exception("$it. The download was deleted.") }
                @Suppress("DEPRECATION")
                val pkg = app.packageManager.getPackageArchiveInfo(apk.path, 0)?.packageName
                if (pkg != app.packageName) throw Exception("the download isn't OBD Dash")
                set(Phase.INSTALLING, "Confirm the update on the screen that opens.")
                install(app, apk)
            } catch (e: Exception) {
                apk.delete()
                set(Phase.ERROR, "Update failed: ${e.message ?: e.javaClass.simpleName}")
            }
        }.apply { isDaemon = true }.start()
    }

    private fun install(ctx: Context, apk: File) {
        val installer = ctx.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply { setAppPackageName(ctx.packageName) }
        val id = installer.createSession(params)
        installer.openSession(id).use { s ->
            s.openWrite(apk.name, 0, apk.length()).use { out ->
                apk.inputStream().use { it.copyTo(out, 64 * 1024) }
                s.fsync(out)
            }
            val intent = Intent(ctx, UpdateReceiver::class.java).setAction(ACTION_STATUS)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
            s.commit(PendingIntent.getBroadcast(ctx, id, intent, flags).intentSender)
        }
    }

    /** From [UpdateReceiver]: the installer's answer. */
    internal fun installStatus(ctx: Context, status: Int, msg: String?) {
        File(ctx.cacheDir, "updates").listFiles()?.forEach { if (status != PackageInstaller.STATUS_PENDING_USER_ACTION) it.delete() }
        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> set(Phase.INSTALLING, "Confirm the update on the screen that opened.")
            PackageInstaller.STATUS_SUCCESS -> set(Phase.UP_TO_DATE, "Updated. Open the app again if it closed.")
            PackageInstaller.STATUS_FAILURE_ABORTED -> set(Phase.AVAILABLE, "Update cancelled.")
            PackageInstaller.STATUS_FAILURE_CONFLICT, PackageInstaller.STATUS_FAILURE_INCOMPATIBLE ->
                set(Phase.ERROR, "This install is signed with a different key (a debug or self-built app), so Android refused the update. " +
                    "Uninstall this app first, then install the release from GitHub.")
            PackageInstaller.STATUS_FAILURE_STORAGE -> set(Phase.ERROR, "Not enough storage to install the update.")
            else -> set(Phase.ERROR, "Install failed${if (!msg.isNullOrEmpty()) ": $msg" else "."}")
        }
    }

    // ------------------------------------------------------------------ the panel (head-unit settings and phone screen)
    /** A card showing the version, Check for updates and, when there is one, Download and install. */
    fun panel(act: Activity, kit: Ui): LinearLayout {
        load(act)
        val card = kit.card()
        val render = {
            card.removeAllViews()
            with(kit) {
                val (name, code) = installed(act)
                val pretend = current(act).takeIf { it != name }?.let { " (testing as $it)" } ?: ""
                card.addView(split(title("App updates"), badge("v$name", Ui.Tone.NEUTRAL)))
                card.addView(caption("OBD Dash $name, build $code$pretend. Updates are installed only when you tap the button."))
                card.addView(space(10))
                val r = release
                when (phase) {
                    Phase.CHECKING -> card.addView(muted("Checking GitHub for a new version…"))
                    Phase.DOWNLOADING -> {
                        val total = r?.apkSize ?: 0
                        card.addView(muted(if (total > 0) "Downloading ${r?.version}… ${minOf(100, done * 100 / total)} %" else "Downloading…"))
                    }
                    Phase.INSTALLING -> card.addView(muted(message))
                    Phase.NEEDS_PERMISSION -> card.addView(muted("Android needs your OK before OBD Dash can install its own updates. " +
                        "Tap Allow, turn on “Allow from this source”, come back and tap Download and install again."))
                    Phase.UP_TO_DATE -> card.addView(badge(message.ifEmpty { "Up to date" }, Ui.Tone.OK), wrap())
                    Phase.ERROR -> card.addView(muted(message).apply { setTextColor(kit.c.bad) })
                    else -> if (message.isNotEmpty()) card.addView(muted(message))
                }
                val offer = r != null && phase != Phase.UP_TO_DATE
                if (offer && phase != Phase.DOWNLOADING && phase != Phase.INSTALLING) {
                    card.addView(space(8)); card.addView(badge("${r!!.version} is available", Ui.Tone.ACCENT), wrap())
                }
                // buttons before the notes, so they stay high in the head unit's touchable area
                card.addView(space(10))
                val busy = phase == Phase.CHECKING || phase == Phase.DOWNLOADING || phase == Phase.INSTALLING
                val check = button("Check for updates") { check(act) }.apply { isEnabled = !busy }
                when {
                    phase == Phase.NEEDS_PERMISSION -> card.addView(row(
                        button("Allow installs", Ui.Kind.PRIMARY) { openInstallSetting(act) },
                        button("Download and install ${r?.version ?: ""}") { downloadAndInstall(act) }))
                    offer -> card.addView(row(
                        button("Download and install ${r!!.version}", Ui.Kind.PRIMARY) { downloadAndInstall(act) }.apply { isEnabled = !busy }, check))
                    else -> card.addView(check)
                }
                if (offer && r!!.notes.isNotEmpty()) {
                    card.addView(caption("What's new in ${r.version}").apply { setPadding(0, dp(12), 0, 0) })
                    card.addView(caption(r.notes).apply { maxLines = 6; ellipsize = TextUtils.TruncateAt.END; setPadding(0, dp(4), 0, 0) })
                }
            }
        }
        val l = { render() }
        card.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) { listen(l); if (phase == Phase.NEEDS_PERMISSION && canInstall(act)) set(Phase.AVAILABLE) else render() }
            override fun onViewDetachedFromWindow(v: View) { unlisten(l) }
        })
        render()
        return card
    }

    private fun wrap() = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)

    /** Back from the "Install unknown apps" screen: the panel re-checks the permission when shown again. */
    fun resumed(ctx: Context) { if (phase == Phase.NEEDS_PERMISSION && canInstall(ctx)) set(Phase.AVAILABLE) }
}

/** Receives the installer's status for a commit; asks the user to confirm when Android wants that. */
class UpdateReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, i: Intent) {
        val status = i.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            val confirm = if (Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                else @Suppress("DEPRECATION") i.getParcelableExtra(Intent.EXTRA_INTENT)
            if (confirm != null) {
                try { ctx.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (e: Exception) {
                    Updater.installStatus(ctx, PackageInstaller.STATUS_FAILURE, "couldn't open the installer (${e.message})"); return
                }
            }
        }
        Updater.installStatus(ctx, status, i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE))
    }
}
