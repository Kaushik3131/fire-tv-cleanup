package com.gathin.tvremote

import org.json.JSONObject
import java.net.URLEncoder

/** What the TV says is playing (from the launcher's media-session reader). Blank fields are unknown. */
data class NowPlaying(
    val version: Long,
    val app: String?,
    val title: String?,
    val channel: String?,
    val state: String,          // playing, paused, buffering, stopped, error, none
    val mediaId: String?,
    val positionMs: Long,
    val positionAt: Long,       // wall-clock ms when positionMs was measured
    val durationMs: Long,
    val updatedAt: Long,
    val artVersion: Int,
    val listening: Boolean,
    val keys: String,
) {
    val isYouTube get() = app == "com.amazon.firetv.youtube"

    /** Position now, extrapolated while playing. */
    fun positionNow(now: Long = System.currentTimeMillis()): Long =
        if (state == "playing" && positionAt > 0) positionMs + (now - positionAt).coerceAtLeast(0) else positionMs

    companion object {
        fun parse(text: String): NowPlaying {
            val o = JSONObject(text)
            fun s(k: String) = if (o.isNull(k)) null else o.optString(k).ifBlank { null }
            return NowPlaying(
                version = o.optLong("version"), app = s("app"), title = s("title"), channel = s("channel"),
                state = o.optString("state", "none"), mediaId = s("mediaId"), positionMs = o.optLong("positionMs"),
                positionAt = o.optLong("positionAt"), durationMs = o.optLong("durationMs"),
                updatedAt = o.optLong("updatedAt"), artVersion = o.optInt("art"),
                listening = o.optBoolean("listening", true), keys = o.optString("keys"),
            )
        }
    }
}

/**
 * The launcher's small server on the TV (CompanionServer), reachable only over Tailscale and, after pairing, only
 * by this phone. Blocking: use Dispatchers.IO.
 */
class TvCompanion(private val host: String, private val token: String?) {

    private val base = "http://$host:$PORT"
    private val auth get() = buildMap {
        put("Content-Type", "application/json")
        if (token != null) put("Authorization", "Bearer $token")
    }

    fun hello(): Reply = Http.request("GET", "$base/v1/hello", connectMs = 3000, readMs = 3000)
    fun startPairing(): Reply = Http.request("POST", "$base/v1/pair/start", auth, connectMs = 3000)

    fun finishPairing(code: String): String? {
        val r = Http.request("POST", "$base/v1/pair/finish", auth, JSONObject().put("code", code).toString())
        return if (r.ok) runCatching { JSONObject(r.text).getString("token") }.getOrNull() else null
    }

    /** Waits on the TV (up to 25 s) for anything newer than [since]. */
    fun now(since: Long): Reply =
        Http.request("GET", "$base/v1/now?since=$since", auth, connectMs = 4000, readMs = 35_000)

    fun art(): Reply = Http.request("GET", "$base/v1/art", auth, connectMs = 4000, readMs = 8000)
    fun pause() = post("/v1/pause")
    fun play() = post("/v1/play")
    fun stop() = post("/v1/stop")
    fun open(url: String) = post("/v1/open", JSONObject().put("url", url).toString())
    fun warn(text: String) = post("/v1/warn", JSONObject().put("text", text).toString())
    fun clearWarning() = post("/v1/warn/clear")

    private fun post(path: String, body: String? = null) =
        Http.request("POST", "$base$path", auth, body ?: "{}", connectMs = 4000, readMs = 6000)

    companion object {
        const val PORT = 8765
    }
}

/**
 * Finds the YouTube link for what's on the TV. YouTube's TV app doesn't share the video's link, only the title and
 * channel, so this searches youtube.com for the title and takes the first result from that exact channel.
 */
object YouTubeLookup {

    private val VIDEO = Regex("\"videoRenderer\":\\{\"videoId\":\"([A-Za-z0-9_-]{11})\"")
    private val OWNER = Regex("\"(?:ownerText|longBylineText)\":\\{\"runs\":\\[\\{\"text\":\"((?:[^\"\\\\]|\\\\.)*)\"")

    /** Returns a watch link starting at [startSec], or null when no result from [channel] matches. */
    fun find(title: String, channel: String?, startSec: Long): String? =
        findId(title, channel)?.let { link(it, startSec) }

    /** YouTube's own thumbnail for a video ID (320x180). */
    fun thumbnailUrl(id: String) = "https://i.ytimg.com/vi/$id/mqdefault.jpg"

    /** The video ID of the first search result from exactly [channel], or null. */
    fun findId(title: String, channel: String?): String? {
        val q = URLEncoder.encode(if (channel != null) "$title $channel" else title, "UTF-8")
        val r = Http.request(
            "GET", "https://www.youtube.com/results?search_query=$q&hl=en",
            // A desktop browser: with a phone browser YouTube redirects to m.youtube.com, whose page is shaped differently.
            mapOf("User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126 Safari/537.36",
                "Accept-Language" to "en"),
            connectMs = 5000, readMs = 8000,
        )
        if (!r.ok) return null
        val html = r.text
        for (m in VIDEO.findAll(html)) {
            val id = m.groupValues[1]
            if (channel == null) return id
            val window = html.substring(m.range.last, minOf(html.length, m.range.last + 6000))
            val owner = OWNER.find(window)?.groupValues?.get(1)?.let(::unescape)
            if (owner != null && owner.equals(channel, ignoreCase = true)) return id
        }
        return null
    }

    private fun link(id: String, startSec: Long) =
        "https://www.youtube.com/watch?v=$id" + if (startSec > 5) "&t=${startSec}s" else ""

    private fun unescape(s: String) = runCatching { JSONObject("{\"v\":\"$s\"}").getString("v") }.getOrDefault(s)
}
