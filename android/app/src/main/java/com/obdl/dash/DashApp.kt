package com.obdl.dash

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Bundle

/** The GitHub build: the shared app plus the in-app updater, which checks this repo's GitHub releases, and live values for other apps. */
class DashApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Extensions.add(UpdaterExtension)
        Extensions.add(LiveShare)
    }
}

/** Hooks the updater into the shared screens: a quiet daily check, the update notice and the App updates panel. */
object UpdaterExtension : Extension {
    override fun started(act: Activity, changed: () -> Unit) = Updater.quietCheck(act, changed)
    override fun resumed(act: Activity) = Updater.resumed(act)
    override fun extras(ctx: Context, e: Bundle) { e.getString("updateas")?.let { Updater.setPretend(ctx, it) } }  // debug builds only
    override fun notice() = if (Updater.hint) "Update available. Tap here, or the gear at the top, then App updates." else null
    override fun section(act: Activity, kit: Ui) = Updater.panel(act, kit)
}
