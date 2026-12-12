package com.obdl.dash

import android.content.Context
import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Drive recorder. One CSV per ignition cycle, written to Android/data/com.obdl.dash/files/rec (reachable over USB).
 * Format "time,channel,value" with local ISO time, the same as the PC dashboard's recordings, so obddash can
 * replay uploaded drives and `python -m obddash.marks` can list MARK presses.
 */
object Recorder {
    @Volatile var enabled = true
    private var w: BufferedWriter? = null
    @Volatile var file: File? = null; private set
    @Volatile var rows = 0; private set
    @Volatile var marks = 0; private set
    @Volatile var startedAt = 0L; private set
    private var lastFlush = 0L
    private val iso = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS", Locale.US)
    private val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US)
    private const val MAX_BYTES = 300L * 1024 * 1024
    private const val MAX_FILES = 300

    /** Connection lost at this time (ms), file kept open in case the car answers again soon; 0 = not paused. */
    @Volatile private var pausedAt = 0L
    private const val RESUME_MS = 120_000L

    /** Writing right now (the REC pill). */
    val recording get() = w != null && pausedAt == 0L
    /** A drive file that isn't finished yet (recording, or paused after a dropout): sync must not offer it. */
    val open get() = w != null

    fun dir(ctx: Context) = File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "rec").apply { mkdirs() }
    private fun uploadedDir(ctx: Context) = File(dir(ctx), "uploaded").apply { mkdirs() }

    @Synchronized fun start(ctx: Context) {
        // the saved setting is read too: [enabled] is only set when Settings or the head-unit dashboard opens,
        // so after a restart a phone would otherwise record although Record every drive is off
        if (!enabled || !Settings.get(ctx).record) return
        if (w != null) {
            // the adapter reconnected: carry on in the same file if the dropout was short (one ignition cycle,
            // one file); after a long gap, finish the old drive and start a new one
            if (pausedAt == 0L) return
            if (System.currentTimeMillis() - pausedAt <= RESUME_MS) { pausedAt = 0L; return }
            stop()
        }
        // storage full or missing: the drive goes on without a recording rather than failing the link
        try {
            rotate(ctx)
            val f = File(dir(ctx), "drive-${stamp.format(Date())}.csv")
            w = BufferedWriter(FileWriter(f), 16 * 1024).also { it.write("time,channel,value\n") }
            file = f; rows = 0; marks = 0; startedAt = System.currentTimeMillis(); lastFlush = startedAt
        } catch (_: Exception) { try { w?.close() } catch (_: Exception) { }; w = null; pausedAt = 0L }
    }

    @Synchronized fun stop() {
        val out = w ?: return
        try { out.flush(); out.close() } catch (_: Exception) { }
        w = null; pausedAt = 0L
        if (rows == 0) file?.delete()
    }

    /** The car stopped answering: keep the file open for a while, the dropout may be brief. */
    @Synchronized fun pause() {
        val out = w ?: return
        try { out.flush() } catch (_: Exception) { }
        if (pausedAt == 0L) pausedAt = System.currentTimeMillis()
    }

    /** Finishes a paused drive once the car has been silent for longer than the resume window. */
    @Synchronized fun expire() {
        if (w != null && pausedAt != 0L && System.currentTimeMillis() - pausedAt > RESUME_MS) stop()
    }

    /** Raw channel values as they arrive from the adapter (derived channels are recomputed on replay). */
    @Synchronized fun onValues(values: Map<String, Any?>, t: Double) {
        val out = w ?: return
        val ts = iso.format(Date((t * 1000).toLong()))
        try {
            for ((k, v) in values) {
                if (v == null) continue
                out.write(ts); out.write(","); out.write(k); out.write(","); out.write(clean(v)); out.write("\n")
                rows++
            }
            val now = System.currentTimeMillis()
            if (now - lastFlush > 2000) { out.flush(); lastFlush = now }
        } catch (_: Exception) { stop() }  // storage full / removed: stop rather than crash the dashboard
    }

    @Synchronized fun mark(label: String): Boolean {
        val out = w ?: return false
        return try {
            out.write("${iso.format(Date())},mark,${clean(label)}\n")
            out.flush(); lastFlush = System.currentTimeMillis()
            marks++
            true
        } catch (_: Exception) { stop(); false }  // storage full / removed: stop recording, never crash on a tap
    }

    /** An event row in the drive (for example "dtc_clear" when trouble codes are cleared), written at once. */
    @Synchronized fun event(channel: String, value: String): Boolean {
        val out = w ?: return false
        return try {
            out.write("${iso.format(Date())},$channel,${clean(value)}\n")
            out.flush(); lastFlush = System.currentTimeMillis()
            true
        } catch (_: Exception) { stop(); false }
    }

    private fun clean(v: Any) = when (v) {
        is Double -> if (v == Math.floor(v) && kotlin.math.abs(v) < 1e9) v.toLong().toString() else "%.4f".format(Locale.US, v).trimEnd('0').trimEnd('.')
        else -> v.toString().replace(',', ';').replace('\n', ' ')
    }

    /** Oldest recordings are deleted first once there are too many or they take too much space. */
    fun rotate(ctx: Context) {
        val all = (dir(ctx).listFiles().orEmpty().toList() + uploadedDir(ctx).listFiles().orEmpty().toList())
            .filter { it.isFile && it.name.endsWith(".csv") && it != file }.sortedBy { it.lastModified() }.toMutableList()
        var total = all.sumOf { it.length() }
        while (all.isNotEmpty() && (total > MAX_BYTES || all.size > MAX_FILES)) {
            val f = all.removeAt(0); total -= f.length(); f.delete()
        }
    }

    fun pending(ctx: Context): List<File> {
        val current = file.takeIf { open }
        return dir(ctx).listFiles().orEmpty().filter { it.isFile && it.name.endsWith(".csv") && it != current }.sortedBy { it.name }
    }

    fun summary(ctx: Context): String {
        val p = pending(ctx); val u = uploadedDir(ctx).listFiles().orEmpty().toList().filter { it.name.endsWith(".csv") }
        val mb = (p + u).sumOf { it.length() } / 1048576.0
        val cur = file?.takeIf { recording }?.let { " · now recording ${it.name} ($rows values, $marks marks)" } ?: ""
        return "%d to upload, %d uploaded, %.1f MB%s\n%s".format(p.size, u.size, mb, cur, dir(ctx).absolutePath)
    }

    /** POST every finished recording to the PC dashboard (/api/upload). Returns a status line. */
    fun upload(ctx: Context, address: String): String {
        val base = LayoutStore.baseUrl(address)
        var ok = 0; var fail = ""
        for (f in pending(ctx)) {
            try {
                val c = URL("$base/api/upload?name=" + URLEncoder.encode(f.name, "UTF-8")).openConnection() as HttpURLConnection
                c.requestMethod = "POST"; c.doOutput = true; c.connectTimeout = 4000; c.readTimeout = 20000
                c.setRequestProperty("Content-Type", "text/csv")
                c.setFixedLengthStreamingMode(f.length())
                f.inputStream().use { inp -> c.outputStream.use { inp.copyTo(it) } }
                val code = c.responseCode; c.disconnect()
                if (code == 200) { f.renameTo(File(uploadedDir(ctx), f.name)); ok++ } else fail = "HTTP $code for ${f.name}"
            } catch (e: Exception) { fail = e.message ?: e.toString(); break }
        }
        return "uploaded $ok" + if (fail.isNotEmpty()) " · stopped: $fail" else ""
    }
}
