package com.obdl.dash

/** A Wi-Fi adapter's address as people type it: "192.168.0.10:35000", or just the host (port 35000). */
object TcpAddress {
    const val DEFAULT_PORT = 35000
    private val HOST = Regex("^[A-Za-z0-9.-]+$")

    /**
     * Tidies what was typed: drops a leading "http://" (or any scheme), a path or trailing "/", and spaces, and
     * reads "host port" as "host:port". Returns "host:port", or null when it isn't an address.
     */
    fun normalise(raw: String): String? {
        var s = raw.trim().replace(Regex("^[A-Za-z][A-Za-z0-9+.-]*://"), "")
        s = s.substringBefore('/').trim()
        s = s.replace(Regex("\\s*:\\s*"), ":").replace(Regex("\\s+"), ":")
        if (s.isEmpty()) return null
        val parts = s.split(':')
        if (parts.size > 2) return null
        val host = parts[0]
        if (!HOST.matches(host) || host.startsWith('.') || host.endsWith('.') || host.startsWith('-')) return null
        val port = if (parts.size == 2) parts[1].takeIf { it.length in 1..5 && it.all(Char::isDigit) }?.toInt() ?: return null
            else DEFAULT_PORT
        if (port !in 1..65535) return null
        return "$host:$port"
    }

    /** Host and port, or null when [raw] isn't an address. */
    fun parse(raw: String): Pair<String, Int>? = normalise(raw)?.let { it.substringBefore(':') to it.substringAfter(':').toInt() }

    /** The words shown under the address field when it isn't valid. */
    const val HELP = "Enter the address as numbers and a port, like 192.168.0.10:35000."
}

/** A Bluetooth adapter address typed by hand, like 00:1D:A5:68:98:8B. */
object BtAddress {
    private val MAC = Regex("^([0-9A-Fa-f]{2}[:-]){5}[0-9A-Fa-f]{2}$")

    /** The address in Android's form (upper case, colons), or null when it isn't one. */
    fun normalise(raw: String): String? = raw.trim().takeIf { MAC.matches(it) }?.replace('-', ':')?.uppercase()

    const val HELP = "That isn't a Bluetooth address. It looks like 00:1D:A5:68:98:8B. Tap Find to pick it instead."
}
