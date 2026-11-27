package com.gathin.tvremote

import android.content.Context
import android.net.wifi.WifiManager
import com.gathin.tvremote.protocol.Ssdp
import org.json.JSONArray
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.InetAddress
import java.net.MulticastSocket
import java.net.SocketTimeoutException

/** A saved YouTube link to send the TV to instead. */
data class SafeLink(val title: String, val url: String)

/**
 * Everything saved about the one TV: both addresses, the Amazon pairing token for each, the TV certificate's key,
 * and the Now Playing token. Private app storage; backups are off in the manifest.
 */
class Store(context: Context) {

    private val p = context.getSharedPreferences("tv", Context.MODE_PRIVATE)

    var tvName: String? by str("name")
    var homeHost: String? by str("home_host")
    var tailHost: String? by str("tail_host")
    var homeToken: String? by str("home_token")
    var tailToken: String? by str("tail_token")
    var certKey: String? by str("cert_key")
    var wakeMac: String? by str("wake_mac")
    var companionToken: String? by str("companion_token")

    val paired get() = (homeHost != null && homeToken != null) || (tailHost != null && tailToken != null)

    var safeLinks: List<SafeLink>
        get() = runCatching {
            val a = JSONArray(p.getString("safe_links", null) ?: return DEFAULT_LINKS)
            List(a.length()) { a.getJSONObject(it).let { o -> SafeLink(o.getString("t"), o.getString("u")) } }
        }.getOrDefault(DEFAULT_LINKS)
        set(v) = p.edit().putString("safe_links",
            JSONArray(v.map { JSONObject().put("t", it.title).put("u", it.url) }).toString()).apply()

    fun forget() = p.edit().clear().apply()

    private fun str(key: String) = object : kotlin.properties.ReadWriteProperty<Any?, String?> {
        override fun getValue(thisRef: Any?, property: kotlin.reflect.KProperty<*>) = p.getString(key, null)
        override fun setValue(thisRef: Any?, property: kotlin.reflect.KProperty<*>, value: String?) {
            p.edit().apply { if (value == null) remove(key) else putString(key, value) }.apply()
        }
    }

    companion object {
        val DEFAULT_LINKS = listOf(
            SafeLink("Baby Shark Dance · Pinkfong", "https://www.youtube.com/watch?v=XqZsoesa55w"),
        )
        val WARNINGS = listOf(
            "This video isn't suitable. Please choose something else.",
            "Time for a break. Please switch off the TV.",
            "Please watch something from your saved list.",
        )
    }
}

/** A Fire TV found on home Wi-Fi. */
data class FoundTv(val host: String, val name: String, val wakeMac: String?)

/** SSDP/DIAL search on the home network, as the official app does (Firehose's Ssdp parser). Blocking. */
object Discovery {

    fun search(context: Context, windowMs: Long = 2500): List<FoundTv> {
        val wifi = context.applicationContext.getSystemService(WifiManager::class.java)
        val lock = wifi?.createMulticastLock("tvremote-discovery")?.apply { setReferenceCounted(false); acquire() }
        val found = linkedMapOf<String, Ssdp.SsdpResponse>()
        try {
            MulticastSocket().use { s ->
                s.timeToLive = 1
                s.soTimeout = 250
                val msg = Ssdp.searchRequest().toByteArray()
                val group = InetAddress.getByName(Ssdp.MULTICAST_GROUP)
                repeat(Ssdp.RETRIES) {
                    s.send(DatagramPacket(msg, msg.size, group, Ssdp.MULTICAST_PORT))
                    Thread.sleep(150)
                }
                val buf = ByteArray(4096)
                val until = System.currentTimeMillis() + windowMs
                while (System.currentTimeMillis() < until && found.size < Ssdp.MAX_RESPONDERS) {
                    val pkt = DatagramPacket(buf, buf.size)
                    try {
                        s.receive(pkt)
                    } catch (e: SocketTimeoutException) {
                        continue
                    }
                    val ip = pkt.address.hostAddress ?: continue
                    val r = Ssdp.parseResponse(String(pkt.data, 0, pkt.length), ip) ?: continue
                    found.putIfAbsent(ip, r)
                }
            }
        } catch (e: Exception) {
            // No Wi-Fi or multicast blocked: manual entry still works.
        } finally {
            lock?.release()
        }
        return found.values.map { r ->
            val name = Http.request("GET", r.location, connectMs = 1500, readMs = 1500)
                .takeIf { it.ok }?.let { Ssdp.parseFriendlyName(it.text) }
            FoundTv(r.sourceIp, name ?: r.sourceIp, r.wakeupMac)
        }
    }
}
