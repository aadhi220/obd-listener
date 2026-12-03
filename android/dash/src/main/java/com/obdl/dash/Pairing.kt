package com.obdl.dash

import android.content.Context
import android.net.Uri
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.security.SecureRandom

/**
 * Device-to-device pairing for sync (docs/SYNC_DESIGN.md).
 *
 * A listener (head unit, laptop) shows an obdsync://pair link as a QR code. The phone opens the link and stores
 * the listener's id and key. The listener keeps the key as "pending" until the phone's first signed request,
 * then binds it to the phone's id (trust on first use, done by SyncServer).
 */
object Pairing {
    const val PORT = 8790
    const val PROTOCOL = 1
    const val QR_SECONDS = 120
    private const val PREFS = "obdsync"
    private val rnd = SecureRandom()

    /** A paired device. On the phone: a listener it syncs with. On a listener: a phone allowed to sync. */
    data class Peer(val id: String, val name: String, val key: String, val port: Int, val pairedAt: Long,
                    val counter: Long = 0, val lastIp: String = "", val lastSeen: Long = 0) {
        fun json() = JSONObject().put("id", id).put("name", name).put("key", key).put("port", port)
            .put("pairedAt", pairedAt).put("counter", counter).put("lastIp", lastIp).put("lastSeen", lastSeen)
        companion object {
            fun of(o: JSONObject) = Peer(o.getString("id"), o.optString("name"), o.getString("key"),
                o.optInt("port", PORT), o.optLong("pairedAt"), o.optLong("counter"), o.optString("lastIp"),
                o.optLong("lastSeen"))
        }
    }

    fun keyBytes(key: String): ByteArray = Base64.decode(key, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)

    /** Key shown in the last pairing QR that no phone has used yet (listener side). */
    data class Pending(val key: String, val createdAt: Long)

    fun randomHex(bytes: Int) = ByteArray(bytes).also { rnd.nextBytes(it) }.joinToString("") { "%02x".format(it) }
    fun newKey(): String = Base64.encodeToString(ByteArray(32).also { rnd.nextBytes(it) },
        Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Kept apart so switching a device between modes never mixes the two roles' keys. */
    const val LISTENERS = "listeners"  // phone mode: head units and laptops this phone syncs with
    const val PHONES = "phones"        // head-unit mode: phones allowed to sync with this head unit

    fun peers(ctx: Context, list: String): List<Peer> {
        val a = try { JSONArray(prefs(ctx).getString(list, "[]")) } catch (_: Exception) { JSONArray() }
        return (0 until a.length()).mapNotNull { try { Peer.of(a.getJSONObject(it)) } catch (_: Exception) { null } }
    }

    private fun savePeers(ctx: Context, list: String, peers: List<Peer>, durable: Boolean = false) {
        val a = JSONArray(); peers.forEach { a.put(it.json()) }
        val e = prefs(ctx).edit().putString(list, a.toString())
        if (durable) e.commit() else e.apply()
    }

    /** durable = written to storage before returning: the sync listener saves replay counters this way, so a
     *  request that got an answer can't be replayed after the app restarts. */
    @Synchronized fun addPeer(ctx: Context, list: String, p: Peer, durable: Boolean = false) =
        savePeers(ctx, list, peers(ctx, list).filter { it.id != p.id } + p, durable)
    @Synchronized fun removePeer(ctx: Context, list: String, id: String) =
        savePeers(ctx, list, peers(ctx, list).filter { it.id != id })

    fun pending(ctx: Context): Pending? {
        val p = prefs(ctx)
        val k = p.getString("pendingKey", null) ?: return null
        return Pending(k, p.getLong("pendingAt", 0))
    }

    /** New pairing key for a QR. Replaces any unused one, so only the latest QR can be used to pair. */
    fun newPending(ctx: Context): Pending {
        val p = Pending(newKey(), System.currentTimeMillis())
        prefs(ctx).edit().putString("pendingKey", p.key).putLong("pendingAt", p.createdAt).apply()
        return p
    }

    fun cancelPending(ctx: Context, durable: Boolean = false) {
        val e = prefs(ctx).edit().remove("pendingKey").remove("pendingAt")
        if (durable) e.commit() else e.apply()
    }

    /** obdsync://pair?v=1&id=..&name=..&key=..&port=8790 */
    fun link(id: String, name: String, key: String, port: Int = PORT): String =
        "obdsync://pair?v=$PROTOCOL&id=$id&name=${enc(name)}&key=$key&port=$port"

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    /** Parsed and checked pairing link, or an error message for the user. */
    sealed class Parsed {
        data class Ok(val id: String, val name: String, val key: String, val port: Int) : Parsed()
        data class Bad(val why: String) : Parsed()
    }

    private val ID_RE = Regex("^[0-9a-f]{32}$")
    private val KEY_RE = Regex("^[A-Za-z0-9_-]{43}$")

    fun parse(uri: Uri?): Parsed {
        if (uri == null || uri.scheme != "obdsync" || uri.host != "pair") return Parsed.Bad("Not a pairing link.")
        val v = uri.getQueryParameter("v")?.toIntOrNull()
        if (v != PROTOCOL) return Parsed.Bad("This pairing code needs a newer version of the app (code version $v).")
        val id = uri.getQueryParameter("id")?.lowercase() ?: ""
        val key = uri.getQueryParameter("key") ?: ""
        val port = uri.getQueryParameter("port")?.toIntOrNull() ?: PORT
        val name = (uri.getQueryParameter("name") ?: "").filter { !it.isISOControl() }.trim().take(40)
        if (!ID_RE.matches(id)) return Parsed.Bad("The pairing code has a bad device id.")
        if (!KEY_RE.matches(key) || Base64.decode(key, Base64.URL_SAFE or Base64.NO_PADDING).size != 32)
            return Parsed.Bad("The pairing code has a bad key.")
        if (port !in 1..65535) return Parsed.Bad("The pairing code has a bad port.")
        return Parsed.Ok(id, name.ifEmpty { "Device ${id.take(6)}" }, key, port)
    }
}
