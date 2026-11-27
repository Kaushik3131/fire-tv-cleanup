package com.gathin.tvremote

import com.gathin.tvremote.protocol.WakeOnLan
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress

/**
 * Amazon's Fire TV remote service, the same one the official Fire TV app uses. No ADB.
 * Protocol from Firehose Remote's reverse-engineering notes (docs/protocol.md, MIT):
 *  - HTTPS on 8080, fixed key `X-Api-Key: 0987654321` (the same on every TV), plus `X-Client-Token` after pairing.
 *  - The service only runs after DIAL `POST http://<tv>:8009/apps/FireTVRemote` (seen on this TV 2026-11-23:
 *    8080 closed until that request, then listening on all addresses, Tailscale included).
 *  - A body-less `POST /v1/FireTV?action=dpad_up` is one complete press; held directions are repeated presses,
 *    never an open keyDown (a keyDown whose keyUp gets lost scrolls for as long as 54 s).
 * All calls block: use Dispatchers.IO.
 */
object FireTv {

    const val API_KEY = "0987654321"
    const val PORT = 8080
    const val DIAL_PORT = 8009

    enum class Key(val action: String, val media: Boolean = false) {
        UP("dpad_up"), DOWN("dpad_down"), LEFT("dpad_left"), RIGHT("dpad_right"), SELECT("select"),
        BACK("back"), HOME("home"), MENU("menu"), PLAY_PAUSE("play", media = true),
        VOLUME_UP("volume_up"), VOLUME_DOWN("volume_down"), MUTE("mute"),
        POWER("power"), SLEEP("sleep"),   // power: the TV's own power key; sleep: screen off (Firehose notes)
    }

    /** What the TV says it supports (GET /v1/FireTV): volume keys, and power ("NotSupported" or a level). */
    data class Caps(val volume: Boolean?, val power: String?)

    fun capabilities(host: String, token: String): Caps? {
        val r = Http.request("GET", "${base(host)}/v1/FireTV", headers(token), tv = true)
        if (!r.ok) return null
        return runCatching {
            val o = JSONObject(r.text)
            Caps(if (o.has("isVolumeControlsSupported")) o.getBoolean("isVolumeControlsSupported") else null,
                o.optString("powerCapabilityLevelOfSupport").ifBlank { null })
        }.getOrNull()
    }

    private fun base(host: String) = "https://$host:$PORT"

    private fun headers(token: String?) = buildMap {
        put("X-Api-Key", API_KEY)
        put("Content-Type", "application/json")
        if (token != null) put("X-Client-Token", token)
    }

    /** Is the TV there at all? DIAL answers even while Amazon's remote service is stopped. */
    fun dialAlive(host: String, timeoutMs: Int): Boolean =
        Http.request("GET", "http://$host:$DIAL_PORT/apps/FireTVRemote", connectMs = timeoutMs, readMs = timeoutMs).ok

    /** Starts Amazon's remote service (and wakes a lightly sleeping TV). */
    fun dialStart(host: String): Boolean =
        Http.request("POST", "http://$host:$DIAL_PORT/apps/FireTVRemote", connectMs = 2000, readMs = 2000).ok

    /** Any HTTP answer from 8080 means the remote service is up (403 without a token is normal). */
    fun serviceUp(host: String, timeoutMs: Int = 1200): Boolean =
        Http.request("GET", "${base(host)}/v1/FireTV/status", headers(null), connectMs = timeoutMs,
            readMs = timeoutMs, tv = true).answered

    fun showPin(host: String, phoneName: String): Reply =
        Http.request("POST", "${base(host)}/v1/FireTV/pin/display", headers(null),
            JSONObject().put("friendlyName", phoneName).toString(), tv = true)

    /** Returns the token, or null. The TV may first answer "OK" before the token is ready: retried. */
    fun verifyPin(host: String, pin: String): String? {
        repeat(3) { attempt ->
            val r = Http.request("POST", "${base(host)}/v1/FireTV/pin/verify", headers(null),
                JSONObject().put("pin", pin).toString(), tv = true)
            if (!r.ok) return null
            val token = runCatching { JSONObject(r.text).optString("description") }.getOrNull().orEmpty()
            if (token.isNotEmpty() && token != "OK" && token.length <= 512 && token.none { it.isWhitespace() })
                return token
            if (attempt < 2) Thread.sleep(1000)
        }
        return null
    }

    /** True when [token] is accepted on [host]. */
    fun tokenWorks(host: String, token: String): Boolean =
        Http.request("GET", "${base(host)}/v1/FireTV", headers(token), tv = true).ok

    /** One complete press. */
    fun press(host: String, token: String, key: Key): Reply {
        val url = if (key.media) "${base(host)}/v1/media?action=${key.action}"
        else "${base(host)}/v1/FireTV?action=${key.action}"
        return Http.request("POST", url, headers(token), connectMs = 2000, readMs = 2500, tv = true)
    }

    /** Wake-on-LAN magic packet to the home network's broadcast addresses (home Wi-Fi only; can't cross Tailscale). */
    fun wakeOnLan(mac: String) {
        runCatching {
            val packet = WakeOnLan.magicPacket(mac)
            DatagramSocket().use { s ->
                s.broadcast = true
                for (target in listOf("255.255.255.255")) {
                    s.send(DatagramPacket(packet, packet.size, InetAddress.getByName(target), WakeOnLan.PORT))
                }
            }
        }
    }
}
