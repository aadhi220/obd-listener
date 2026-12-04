package com.obdl.dash

import com.obdl.obd.Channels
import com.obdl.obd.FreezeFrame

/** Freeze-frame values as labels and values with units, in the order the car was asked for them. */
object FreezeText {
    class Item(val label: String, val value: String)

    fun items(f: FreezeFrame): List<Item> = f.values.mapNotNull { (pid, v) ->
        val ch = Channels.BY_PID[pid] ?: return@mapNotNull null
        val value = when (v) {
            is Double -> "%.${ch.decimals}f".format(v) + if (ch.unit.isNotEmpty()) " ${ch.unit}" else ""
            else -> v.toString()
        }
        Item(ch.name, value)
    }

    fun line(f: FreezeFrame) = items(f).joinToString("  ·  ") { "${it.label} ${it.value}" }
}
