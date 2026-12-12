package com.obdl.dash

import android.content.Intent
import java.io.File
import java.text.SimpleDateFormat
import java.util.Locale

/** Recorded drives on this phone (its own and those carried from head units). Tap one to replay it on the dashboard. */
class DrivesActivity : PhoneScreen() {
    override fun render() {
        topBar("Drives")
        with(ui) {
            val files = all(this@DrivesActivity)
            if (files.isEmpty()) {
                col.addView(card(title("No drives yet"),
                    muted("Drives are recorded while the dashboard or the home screen is connected to the car (Settings, Record every drive). " +
                        "Drives from a paired head unit arrive here when the phone syncs.")))
                return
            }
            col.addView(muted("${files.size} ${if (files.size == 1) "drive" else "drives"}, newest first. Tap one to replay it with a timeline. Live data pauses while it plays and comes back when you close the replay."))
            col.addView(space(10))
            val fmt = SimpleDateFormat("EEE d MMM yyyy, HH:mm", Locale.US)
            val nameFmt = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US)
            val list = card()
            files.take(200).forEachIndexed { i, f ->
                if (i > 0) list.addView(divider())
                val whenText = try { fmt.format(nameFmt.parse(f.name.removePrefix("drive-").removeSuffix(".csv"))!!) } catch (_: Exception) { f.name }
                val kb = f.length() / 1024
                val size = if (kb >= 1024) "%.1f MB".format(kb / 1024.0) else "$kb KB"
                val from = when { f.parentFile?.parentFile?.name == "drives" -> " · from head unit"; f.parentFile?.name == "uploaded" -> " · uploaded"; else -> "" }
                val item = column().apply {
                    addView(body(whenText)); addView(caption(size + from))
                    isClickable = true; isFocusable = true
                    background = android.graphics.drawable.RippleDrawable(
                        android.content.res.ColorStateList.valueOf((c.ink and 0x00FFFFFF) or 0x22000000), null, rounded(android.graphics.Color.WHITE, 8f))
                    setPadding(0, dp(4), 0, dp(4))
                    setOnClickListener {
                        startActivity(Intent(this@DrivesActivity, MainActivity::class.java)
                            .putExtra("phoneDash", true).putExtra("open", "replay").putExtra("file", f.absolutePath))
                    }
                }
                list.addView(item)
            }
            col.addView(list)
        }
    }

    companion object {
        /** This phone's recordings plus the drives collected from head units, newest first. */
        fun all(ctx: android.content.Context): List<File> {
            // the drive being recorded isn't finished: replaying it would cut the link and stop the recording
            val current = Recorder.file.takeIf { Recorder.open }
            val own = ReplayData.list(Recorder.dir(ctx)).filter { it != current }
            val collected = File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "drives").listFiles().orEmpty()
                .filter { it.isDirectory }.flatMap { ReplayData.list(it) }
            return (own + collected).sortedByDescending { it.name.removePrefix("drive-") }
        }
    }
}
