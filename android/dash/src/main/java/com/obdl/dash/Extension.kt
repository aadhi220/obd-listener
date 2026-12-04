package com.obdl.dash

import android.app.Activity
import android.content.Context
import android.os.Bundle
import android.view.View
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A part that one build adds to the shared app, such as the GitHub build's in-app updater. A build registers its
 * extensions in its Application class; the shared screens call these hooks and show what they return. Every hook
 * has a default, so an extension implements only what it needs.
 */
interface Extension {
    /** A screen (head-unit dashboard or phone screen) has started. Call [changed] to have it redrawn. */
    fun started(act: Activity, changed: () -> Unit) {}

    /** A screen came back to the front. */
    fun resumed(act: Activity) {}

    /** Extras of a launch intent (adb testing). */
    fun extras(ctx: Context, e: Bundle) {}

    /** A short message for the user, or null. Non-null rings the dashboard's status dot and shows on the phone screen. */
    fun notice(): String? = null

    /** A section for head-unit settings and the phone's settings screen, or null. */
    fun section(act: Activity, kit: Ui): View? = null

    /** Extra tiles for the phone's home screen, after the built-in ones. */
    fun tiles(act: Activity): List<Tile> = emptyList()
}

/** A home-screen tile: a job the user can open. [caption] is one short line under the title. */
class Tile(val title: String, val caption: String, val open: (Activity) -> Unit)

object Extensions {
    private val list = CopyOnWriteArrayList<Extension>()

    fun add(e: Extension) { if (e !in list) list.add(e) }
    val all: List<Extension> get() = list

    fun started(act: Activity, changed: () -> Unit) = list.forEach { it.started(act, changed) }
    fun resumed(act: Activity) = list.forEach { it.resumed(act) }
    fun extras(ctx: Context, e: Bundle) = list.forEach { it.extras(ctx, e) }
    fun hasNotice() = list.any { it.notice() != null }
    fun notices() = list.mapNotNull { it.notice() }
    fun tiles(act: Activity) = list.flatMap { it.tiles(act) }
}
