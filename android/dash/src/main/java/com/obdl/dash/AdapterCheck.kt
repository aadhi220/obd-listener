package com.obdl.dash

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.obdl.obd.BleTransport
import com.obdl.obd.ClassicTransport
import com.obdl.obd.Elm
import com.obdl.obd.OpenGuard
import com.obdl.obd.TcpTransport
import com.obdl.obd.Transport

/**
 * A step-by-step test of an adapter before it is saved: the link, the adapter's chip, the car, the values the
 * car offers and how fast the adapter answers. Runs on its own thread with its own link, so the shared
 * [Connection] must be off while it runs (the adapter takes one connection at a time). [onChange] is called on
 * the main thread after every change.
 */
class AdapterCheck(
    private val ctx: Context,
    val kind: String,       // "ble", "bt" or "tcp"
    val address: String,    // Bluetooth address, or host:port for Wi-Fi
    private val onChange: () -> Unit,
) : Thread("adapter-check") {
    enum class State { WAITING, RUNNING, OK, WARN, BAD, SKIPPED }

    class Step(val title: String) {
        @Volatile var state = State.WAITING
        @Volatile var detail = ""
    }

    val link = Step("Connect to the adapter")
    val chip = Step("Adapter answers")
    val car = Step("Car answers")
    val data = Step("Values the car offers")
    val speed = Step("Adapter speed")
    val steps = listOf(link, chip, car, data, speed)

    @Volatile var finished = false
        private set

    /** The overall result in one sentence, once [finished]. */
    @Volatile var verdict = ""
        private set

    /** True when the adapter can be used: it answered, even if the car didn't (the ignition may be off). */
    val usable get() = finished && (chip.state == State.OK || chip.state == State.WARN)

    @Volatile private var transport: Transport? = null
    @Volatile private var cancelled = false
    private val main = Handler(Looper.getMainLooper())

    private fun changed() = main.post(onChange)

    private fun set(s: Step, state: State, detail: String = s.detail) { s.state = state; s.detail = detail; changed() }

    /** Ends an open still in progress too: [guard] closes the socket that is connecting. */
    private val guard = OpenGuard()

    fun cancel() { cancelled = true; guard.cancel(); interrupt(); transport?.close() }

    override fun run() {
        try { check() } catch (e: Exception) {
            if (!cancelled) {
                steps.firstOrNull { it.state == State.RUNNING }?.let { set(it, State.BAD, Connection.sentence(Connection.plain(e).take(160))) }
            }
        } finally {
            transport?.close(); transport = null
            for (s in steps) if (s.state == State.WAITING || s.state == State.RUNNING) s.state = State.SKIPPED
            verdict = verdictText()
            finished = true
            changed()
        }
    }

    private fun check() {
        set(link, State.RUNNING, when (kind) { "tcp" -> "Opening $address…"; else -> "Connecting to $address…" })
        val t = try { open() } catch (e: Exception) { if (!cancelled) set(link, State.BAD, linkHint(e)); return }
        transport = t
        if (cancelled) return
        set(link, State.OK, when (kind) { "ble" -> "Bluetooth LE link open"; "bt" -> "Classic Bluetooth link open"; else -> "Wi-Fi link open" })

        set(chip, State.RUNNING, "Resetting the adapter…")
        val elm = Elm(t)
        val version = elm.init()
        if (cancelled) return
        when {
            !version.uppercase().contains("ELM") && !version.uppercase().contains("STN") ->
                { set(chip, State.BAD, if (version.isBlank()) "Nothing answered. Is this an OBD adapter, and is it the only app connected to it?"
                    else "It answered, but not like an OBD adapter. Is this the right device?"); return }
            version.contains("2.1") -> set(chip, State.WARN, "$version. Many “v2.1” adapters are cheap clones that miss commands; it may still work.")
            else -> set(chip, State.OK, version)
        }

        set(car, State.RUNNING, "Asking the car (the adapter searches the protocols; this takes up to 15 s)…")
        var ok = false
        for (attempt in 1..2) {
            if (cancelled) return
            val (answered, _) = elm.connectVehicle()
            if (answered) { ok = true; break }
            car.detail = "No answer yet. Trying again…"; changed()
        }
        if (!ok) {
            set(car, State.WARN, "The adapter works but the car didn't answer. Switch the ignition on (the engine can stay off) and check again.")
            return
        }
        set(car, State.OK, elm.protocolName.removePrefix("AUTO, ").ifEmpty { "Connected" })

        set(data, State.RUNNING, "Reading the list of supported values…")
        val sup = elm.supported01()
        if (cancelled) return
        set(data, if (sup.size >= 4) State.OK else State.WARN,
            if (sup.isEmpty()) "The car listed no live values." else "${sup.size} live values (speed, rpm, temperatures and more)")

        set(speed, State.RUNNING, "Timing 10 requests…")
        val pid = if (0x0C in sup) 0x0C else sup.firstOrNull() ?: 0x0C
        val t0 = System.currentTimeMillis()
        var answers = 0
        repeat(10) { if (!cancelled && elm.readPids(listOf(pid)).isNotEmpty()) answers++ }
        if (cancelled) return
        val ms = (System.currentTimeMillis() - t0) / 10
        val perSec = if (ms > 0) 1000.0 / ms * (if (elm.isCan) 6 else 1) else 0.0
        val text = "$ms ms per request, $answers of 10 answered" + if (elm.isCan) " (about %.0f values/s with grouped requests)".format(perSec) else ""
        set(speed, when { answers < 7 -> State.BAD; ms > 300 -> State.WARN; else -> State.OK },
            if (answers < 7) "$text. The adapter drops requests: values will freeze now and then." else if (ms > 300) "$text. Slow: gauges will update slowly." else text)
    }

    private fun open(): Transport = when (kind) {
        "ble" -> BleTransport(ctx, address)
        "bt" -> ClassicTransport(address, guard)
        else -> {
            val (h, p) = TcpAddress.parse(address) ?: throw IllegalArgumentException("invalid port")
            TcpTransport(h, p, ctx, guard)
        }
    }

    private fun linkHint(e: Exception): String {
        val msg = e.message ?: e.toString()
        if (msg.contains("Bluetooth is off")) return "Bluetooth is off. Turn it on and check again."
        if (msg.contains("no Bluetooth adapter")) return "This device has no Bluetooth. Choose a Wi-Fi adapter instead."
        if (kind == "bt" && msg.contains("can't open the Bluetooth adapter")) return "Can't open the adapter. Check it is plugged in and its light is on, " +
            "and that it is paired in Android's Bluetooth settings. Close other OBD apps and switch the head unit off, then check again."
        val why = Connection.plain(e)
        val whyS = Connection.sentence(why)
        return when (kind) {
            // a wrong address is fixed in the field, so the network hints would only mislead
            "tcp" -> if (badAddress(e, why)) "That address isn't valid. ${TcpAddress.HELP}"
                else if (msg.startsWith("not on Wi-Fi")) "$why, then check again."
                else "$whyS Is the phone on the adapter's Wi-Fi network, and is the address right (often 192.168.0.10:35000)? " +
                    "If mobile data or a VPN is on, turn it off and check again. If the head unit or another phone is connected to the adapter, disconnect it first."
            "bt" -> "$whyS Is the adapter plugged in, and paired in Android's Bluetooth settings? Another app or the head unit may be using it."
            else -> "$whyS Is the adapter plugged in and close by? Another app or the head unit may be using it."
        }
    }

    /** True when [e] means the address itself is wrong or can't be looked up, not that the network failed. */
    private fun badAddress(e: Exception, why: String): Boolean =
        e is java.net.UnknownHostException || e.cause is java.net.UnknownHostException ||
            TcpAddress.parse(address) == null || why.startsWith("That address isn't valid")

    private fun verdictText(): String = when {
        cancelled -> "Check stopped."
        link.state == State.BAD -> "Couldn't reach the adapter."
        chip.state == State.BAD -> "Something answered, but not an OBD adapter."
        car.state == State.WARN -> "The adapter works. The car didn't answer: switch the ignition on and check again, or use it as it is."
        speed.state == State.BAD -> "It works, but the adapter is unreliable."
        steps.any { it.state == State.WARN } -> "It works, with a warning below."
        steps.all { it.state == State.OK } -> "All good: the adapter and the car answer."
        else -> "Check finished."
    }
}
