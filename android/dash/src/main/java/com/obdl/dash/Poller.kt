package com.obdl.dash

import android.content.Context
import com.obdl.obd.BleTransport
import com.obdl.obd.Channels
import com.obdl.obd.ClassicTransport
import com.obdl.obd.Elm
import com.obdl.obd.TcpTransport
import com.obdl.obd.Transport
import java.util.concurrent.LinkedBlockingQueue

/**
 * Background thread: connect (BLE or TCP), wait for the ignition, then poll PIDs by priority.
 * Each PID is polled at the highest rate any widget on the visible page wants; on CAN up to 6 PIDs go in one
 * request, so the BLE clone's ~6.5 requests/s become ~20-40 values/s.
 */
class Poller(private val ctx: Context) : Thread("obd-poller") {
    @Volatile var stopFlag = false
    private val cmds = LinkedBlockingQueue<String>()
    private var transport: Transport? = null

    fun request(cmd: String) { cmds.offer(cmd) }

    private fun open(): Transport {
        val s = Settings.get(ctx)
        if (s.sourceKind != "tcp" && s.bleMac.isBlank())
            throw IllegalStateException("No OBD adapter chosen yet: open Settings and find your adapter")
        return when (s.sourceKind) {
            "ble" -> BleTransport(ctx, s.bleMac)
            "bt" -> ClassicTransport(s.bleMac)
            else -> { val (h, p) = s.tcp.split(":").let { it[0] to (it.getOrNull(1)?.toIntOrNull() ?: 35000) }; TcpTransport(h, p) }
        }
    }

    override fun run() {
        var failures = 0
        while (!stopFlag) {
            try {
                Store.state = "connecting"; Store.detail = if (failures > 0) "attempt ${failures + 1}" else ""
                val t = open(); transport = t
                Store.source = t.name
                val elm = Elm(t)
                Store.detail = elm.init()
                Store.state = "waiting for ignition"
                while (!stopFlag) {
                    val (ok, lines) = elm.connectVehicle()
                    if (ok) break
                    Store.detail = lines.joinToString(" | ").take(80)
                    Recorder.expire()
                    serviceCommands(null)
                    sleep(2000)
                }
                val sup = elm.supported01()
                Store.state = "live"; Store.detail = elm.protocolName
                failures = 0
                Recorder.start(ctx)  // one recording per ignition cycle (resumes the same file after a short dropout)
                poll(elm, sup)
            } catch (e: Exception) {
                if (stopFlag) break  // shut down on purpose (settings, replay): leave the status to whoever is next
                // reconnect by itself, waiting longer each time (3, 6, 12, 24, then every 30 s) to spare the battery
                failures++
                val wait = minOf(3000L shl minOf(failures - 1, 4), 30_000L)
                Store.state = "error"; Store.detail = Connection.plain(e.message ?: e.toString()).take(100) + " · retrying in ${wait / 1000} s"
                Recorder.pause()
                try { sleep(wait) } catch (_: InterruptedException) { }
            } finally {
                Recorder.pause()  // kept open briefly: if the car answers again soon, the drive continues in the same file
                transport?.close(); transport = null
            }
        }
    }

    private fun poll(elm: Elm, sup: Set<Int>) {
        val last = HashMap<Int, Long>()
        var misses = 0
        val reqTimes = ArrayDeque<Pair<Long, Int>>()
        while (!stopFlag) {
            serviceCommands(elm)
            val want = HashMap<Int, Double>()
            for ((cid, hz) in Store.wanted) for (p in Channels.rawInputs(listOf(cid))) if (p in sup) want[p] = maxOf(want[p] ?: 0.0, hz)
            // while recording, always log a core set at 1 Hz so the file is complete whatever page is on screen
            if (Recorder.recording) for (p in RECORD_BASELINE) if (p in sup) want[p] = maxOf(want[p] ?: 0.0, 1.0)
            if (want.isEmpty()) for ((p, hz) in KEEPALIVE) if (p in sup) want[p] = hz
            val now = System.currentTimeMillis()
            val due = want.entries.map { (p, hz) -> (now - (last[p] ?: 0L)) / 1000.0 * hz to p }
                .filter { it.first >= 1.0 }.sortedByDescending { it.first }.map { it.second }
            if (due.isEmpty()) { sleep(5); continue }
            val batch = if (elm.isCan && Channels.LEN.containsKey(due[0]))
                listOf(due[0]) + due.drop(1).filter { Channels.LEN.containsKey(it) }.take(5) else listOf(due[0])
            val vals = elm.readPids(batch)
            val t = System.currentTimeMillis()
            for (p in batch) last[p] = t
            val out = HashMap<String, Any?>()
            for ((pid, raw) in vals) Channels.BY_PID[pid]?.let { out[it.id] = Channels.decode(pid, raw) }
            misses = if (out.isEmpty()) misses + 1 else 0
            if (misses >= 8) throw IllegalStateException("car stopped answering (ignition off?)")
            Store.publish(out, t / 1000.0)
            reqTimes.addLast(t to out.size)
            while (reqTimes.isNotEmpty() && reqTimes.first().first < t - 5000) reqTimes.removeFirst()
            Store.valuesPerSec = reqTimes.sumOf { it.second } / 5.0
        }
    }

    private fun serviceCommands(elm: Elm?) {
        while (true) {
            val c = cmds.poll() ?: return
            if (elm == null) { Store.dtcError = "car not connected"; Store.version++; continue }
            try {
                when (c) {
                    "dtc" -> { Store.dtc = elm.report(); Store.dtcError = null; readMil(elm) }
                    "clear" -> {
                        // read what is being cleared first, so the drive keeps a record of it
                        val before = elm.dtcs(0x03) to elm.dtcs(0x07)
                        val ok = elm.clearDtcs()
                        Store.dtc = elm.report()
                        readMil(elm)
                        if (ok) {
                            val by = if (Settings.get(ctx).mode == Settings.PHONE) "phone" else "head unit"
                            Recorder.event("dtc_clear", "codes=${before.first.joinToString(" ")};" +
                                "pending=${before.second.joinToString(" ")};by=$by")
                        }
                    }
                }
            } catch (e: Exception) { Store.dtcError = e.message }
            Store.version++
        }
    }

    /** The check-engine light and code count (PID 01) read with the codes, so the two never disagree. */
    private fun readMil(elm: Elm) {
        try { elm.readPids(listOf(0x01))[0x01]?.let { raw -> Channels.decode(0x01, raw)?.let { Store.publish(mapOf("monitor" to it)) } } }
        catch (_: Exception) { }
    }

    fun shutdown() { stopFlag = true; interrupt(); transport?.close() }

    companion object {
        val KEEPALIVE = mapOf(0x0C to 1.0, 0x05 to 0.2, 0x03 to 0.5, 0x01 to 0.1)
        /** rpm, speed, MAP, load, coolant, IAT, STFT, LTFT, O2 1+2, pedal, throttle cmd/actual, timing, voltage,
         *  fuel status, monitor status: enough to diagnose an episode from any recording. */
        val RECORD_BASELINE = listOf(0x0C, 0x0D, 0x0B, 0x04, 0x05, 0x0F, 0x06, 0x07, 0x14, 0x15, 0x49, 0x4C, 0x11,
            0x0E, 0x42, 0x03, 0x01)
    }
}
