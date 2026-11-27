package com.gathin.tvremote

import android.app.Application
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

enum class Route(val label: String) { HOME("Home Wi-Fi"), TAILNET("Tailscale") }

enum class Link { CONNECTING, WAKING, CONNECTED, NOT_RESPONDING, NEEDS_PAIRING, CERT_CHANGED }

data class Connection(val link: Link, val route: Route? = null) {
    val message: String
        get() = when (link) {
            Link.CONNECTING -> "Connecting"
            Link.WAKING -> "Waking TV"
            Link.CONNECTED -> route?.label ?: "Connected"
            Link.NOT_RESPONDING -> "TV not responding"
            Link.NEEDS_PAIRING -> "Pair again in Settings"
            Link.CERT_CHANGED -> "TV identity changed — pair again"
        }
}

/** Now Playing as the card shows it. */
data class NowState(
    val available: Boolean = false,      // paired with the launcher's Now Playing
    val reachable: Boolean = false,
    val now: NowPlaying? = null,
    val art: ImageBitmap? = null,
    val receivedAt: Long = 0,
    val message: String? = null,
    val videoId: String? = null,         // found by searching YouTube for the title + channel
)

/**
 * The remote's brain. Prefers the home Wi-Fi address when it answers and falls back to the Tailscale address,
 * re-deciding whenever the phone's network changes or a press fails.
 */
private val VIDEO_ID = Regex("[A-Za-z0-9_-]{11}")
private val VOLUME_KEYS = setOf(FireTv.Key.VOLUME_UP, FireTv.Key.VOLUME_DOWN, FireTv.Key.MUTE)

class TvModel(app: Application) : AndroidViewModel(app) {

    val store = Store(app)
    private val cm = app.getSystemService(ConnectivityManager::class.java)

    private val _conn = MutableStateFlow(Connection(Link.CONNECTING))
    val conn: StateFlow<Connection> = _conn
    private val _now = MutableStateFlow(NowState(available = store.companionToken != null))
    val now: StateFlow<NowState> = _now
    private val _paired = MutableStateFlow(store.paired)
    val paired: StateFlow<Boolean> = _paired

    private val routeLock = Mutex()
    private var route: Route? = null
    private var holdJob: Job? = null
    private var nowJob: Job? = null
    private var foreground = false

    init {
        Http.pinnedKey = store.certKey
    }

    private fun host(r: Route) = if (r == Route.HOME) store.homeHost else store.tailHost
    private fun token(r: Route) = if (r == Route.HOME) store.homeToken else store.tailToken

    // ---- foreground / network --------------------------------------------------------------------

    private val netCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = onNetworkChanged()
        override fun onLost(network: Network) = onNetworkChanged()
    }

    // With Tailscale on, Android's default network is the VPN, which stays the same when the phone moves between
    // Wi-Fi and mobile data (found 2026-11-27: the status stayed on "Home Wi-Fi"). So Wi-Fi itself is watched too.
    private val wifiCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = onNetworkChanged()
        override fun onLost(network: Network) {
            if (route == Route.HOME) route = null    // the home address is gone with Wi-Fi
            onNetworkChanged()
        }
    }
    private val wifiRequest = android.net.NetworkRequest.Builder()
        .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        .build()

    fun onForeground() {
        if (foreground) return
        foreground = true
        runCatching { cm.registerDefaultNetworkCallback(netCallback) }
        runCatching { cm.registerNetworkCallback(wifiRequest, wifiCallback) }
        if (store.paired) reconnect()
        startNowPlaying()
    }

    /**
     * While the app is open, keeps Amazon's remote service running (it stops when idle, and the first press after
     * that costs a refused try, a DIAL start and a wait: 2-3 s over mobile data) and the pooled connection warm.
     */
    private var warmJob: Job? = null

    private fun keepWarm() {
        if (warmJob?.isActive == true) return
        warmJob = viewModelScope.launch {
            while (isActive && foreground) {
                val r = route
                if (r != null) {
                    val h = host(r)!!
                    val alive = withContext(Dispatchers.IO) { FireTv.serviceUp(h, 2500) || FireTv.dialStart(h) }
                    if (!alive) resolve(force = true)   // this address stopped answering: pick again
                }
                delay(15_000)
            }
        }
    }

    fun onBackground() {
        foreground = false
        warmJob?.cancel()
        stopHold()                       // a held direction never outlives the screen
        nowJob?.cancel()
        runCatching { cm.unregisterNetworkCallback(netCallback) }
        runCatching { cm.unregisterNetworkCallback(wifiCallback) }
    }

    private var settleJob: Job? = null

    private fun onNetworkChanged() {
        stopHold()                       // the network under a held press went away
        if (!foreground || !store.paired) return
        if (route == Route.HOME && !onWifi()) route = null
        settleJob?.cancel()              // Wi-Fi going away fires several callbacks: act once, after they settle
        settleJob = viewModelScope.launch {
            delay(800)
            reconnect()
            nowJob?.cancel()             // its long request may be stuck on the old network
            startNowPlaying()
        }
    }

    /** A real Wi-Fi network is up (not the VPN, which reports its underlying transport too). */
    private fun onWifi(): Boolean = runCatching {
        @Suppress("DEPRECATION")
        cm.allNetworks.any {
            val c = cm.getNetworkCapabilities(it)
            c != null && c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) && !c.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        }
    }.getOrDefault(false)

    fun reconnect() {
        viewModelScope.launch { resolve(force = true) }
    }

    /** Picks the address to use: home Wi-Fi when it answers, else Tailscale. Wakes the TV if neither does. */
    private suspend fun resolve(force: Boolean = false): Route? = routeLock.withLock {
        if (!force && route != null) return route
        _conn.value = Connection(Link.CONNECTING)
        lastResolveWoke = false
        val found = withContext(Dispatchers.IO) { probe() } ?: run {
            _conn.value = Connection(Link.WAKING)
            withContext(Dispatchers.IO) { wake() }.also { lastResolveWoke = it != null }
        }
        route = found
        _conn.value = if (found != null) Connection(Link.CONNECTED, found) else Connection(Link.NOT_RESPONDING)
        if (found != null && foreground) keepWarm()
        found
    }

    private fun candidates(): List<Route> = buildList {
        if (store.homeHost != null && store.homeToken != null && onWifi()) add(Route.HOME)
        if (store.tailHost != null && store.tailToken != null) add(Route.TAILNET)
    }

    private fun probe(): Route? = candidates().firstOrNull { r ->
        FireTv.dialAlive(host(r)!!, if (r == Route.HOME) 900 else 3000)
    }

    /** DIAL start (light sleep) plus Wake-on-LAN on home Wi-Fi (deep sleep), for up to ~25 s. */
    private fun wake(): Route? {
        val list = candidates()
        if (list.isEmpty()) return null
        val until = System.currentTimeMillis() + 25_000
        while (System.currentTimeMillis() < until) {
            if (Route.HOME in list) store.wakeMac?.let { FireTv.wakeOnLan(it) }
            for (r in list) {
                if (FireTv.dialStart(host(r)!!)) return r
            }
            Thread.sleep(2500)
        }
        return null
    }

    // ---- presses -----------------------------------------------------------------------------------

    private val pressLock = Mutex()

    /** One press. Returns false when the TV couldn't be reached (the status line says why). */
    suspend fun press(key: FireTv.Key): Boolean = pressLock.withLock {
        val r = resolve() ?: return false
        val h = host(r)!!
        val t = token(r)!!
        var reply = withContext(Dispatchers.IO) { FireTv.press(h, t, key) }
        if (!reply.answered) {
            if (reply.error?.message?.contains("certificate changed") == true) {
                _conn.value = Connection(Link.CERT_CHANGED, r)
                return false
            }
            // Amazon's remote service stops when idle: start it through DIAL, wait for it, press again.
            // Not when the home address failed and Wi-Fi is gone: go straight to Tailscale.
            val homeGone = r == Route.HOME && !onWifi()
            val started = !homeGone && withContext(Dispatchers.IO) {
                FireTv.dialStart(h) && waitFor(6000) { FireTv.serviceUp(h, 2500) }
            }
            reply = if (started) withContext(Dispatchers.IO) { FireTv.press(h, t, key) } else reply
            if (!reply.answered) {
                val again = resolve(force = true) ?: return false
                reply = withContext(Dispatchers.IO) { FireTv.press(host(again)!!, token(again)!!, key) }
            }
        }
        when {
            reply.ok -> {
                if (_conn.value.link != Link.CONNECTED) _conn.value = Connection(Link.CONNECTED, route)
                true
            }
            reply.code == 401 || reply.code == 403 -> {
                _conn.value = Connection(Link.NEEDS_PAIRING, route); false
            }
            !reply.answered -> {
                _conn.value = Connection(Link.NOT_RESPONDING); route = null; false
            }
            else -> true   // the TV answered; some keys report odd codes but still act
        }
    }

    fun tap(key: FireTv.Key) {
        viewModelScope.launch {
            val ok = press(key)
            if (ok && key in VOLUME_KEYS) checkVolumeSupport()
        }
    }

    // ---- power and volume ---------------------------------------------------------------------------

    private var lastResolveWoke = false
    private var caps: FireTv.Caps? = null
    private val _notice = MutableStateFlow<String?>(null)
    /** A short message for the screen (shown once, then cleared by the UI). */
    val notice: StateFlow<String?> = _notice
    fun noticeShown() { _notice.value = null }

    private suspend fun checkVolumeSupport() {
        val r = route ?: return
        if (caps == null) caps = withContext(Dispatchers.IO) { FireTv.capabilities(host(r)!!, token(r)!!) }
        if (caps?.volume == false) _notice.value = "This TV doesn't take volume from the app"
    }

    /**
     * The red button. TV asleep: the wake-up is the "on" (no power key after it, which would switch it straight
     * back off). TV on: the TV's own power key, or "sleep" (screen off) if the TV refuses that.
     */
    fun power() {
        stopHold()
        viewModelScope.launch {
            pressLock.withLock {
                val r = resolve()
                if (r == null) { _notice.value = "TV not responding"; return@withLock }
                if (lastResolveWoke) { lastResolveWoke = false; _notice.value = "Switching the TV on"; return@withLock }
                val h = host(r)!!
                val t = token(r)!!
                val reply = withContext(Dispatchers.IO) { FireTv.press(h, t, FireTv.Key.POWER) }
                _notice.value = when {
                    reply.ok -> "Power"
                    !reply.answered -> {
                        // Amazon's service was asleep, so the TV most likely is: starting it is the wake-up.
                        withContext(Dispatchers.IO) { FireTv.dialStart(h) }
                        "Switching the TV on"
                    }
                    else -> {
                        val sleep = withContext(Dispatchers.IO) { FireTv.press(h, t, FireTv.Key.SLEEP) }
                        if (sleep.ok) "Screen off" else "This TV doesn't take power from the app (${reply.code})"
                    }
                }
            }
        }
    }

    /**
     * Held direction: one press now, then a press every 220 ms (Firehose's measured one-tile step) until [stopHold].
     * Each press is complete on its own, so lifting the finger, leaving the app or losing the network stops
     * movement within one step; nothing is left held down on the TV.
     */
    fun startHold(key: FireTv.Key) {
        holdJob?.cancel()
        holdJob = viewModelScope.launch {
            if (!press(key)) return@launch
            delay(380)
            while (isActive) {
                val started = System.currentTimeMillis()
                if (!press(key)) break
                delay((220 - (System.currentTimeMillis() - started)).coerceAtLeast(30))
            }
        }
    }

    fun stopHold() {
        holdJob?.cancel()
        holdJob = null
    }

    private fun waitFor(maxMs: Long = 3000, check: () -> Boolean): Boolean {
        val until = System.currentTimeMillis() + maxMs
        while (System.currentTimeMillis() < until) {
            if (check()) return true
            Thread.sleep(250)
        }
        return false
    }

    // ---- Now Playing ---------------------------------------------------------------------------------

    private fun companion(): TvCompanion? {
        val h = store.tailHost ?: return null
        val t = store.companionToken ?: return null
        return TvCompanion(h, t)
    }

    fun startNowPlaying() {
        val c = companion()
        if (c == null) {
            _now.value = NowState(available = false)
            return
        }
        if (nowJob?.isActive == true) return
        nowJob = viewModelScope.launch {
            var since = 0L
            var artShown = -1
            var lookedUp: String? = null
            var foundId: String? = null
            var foundArt: ImageBitmap? = null
            var failures = 0
            while (isActive) {
                val r = withContext(Dispatchers.IO) { c.now(since) }
                if (r.ok) {
                    failures = 0
                    val np = runCatching { NowPlaying.parse(r.text) }.getOrNull()
                    if (np != null) {
                        since = np.version
                        var art = _now.value.art
                        if (np.artVersion != artShown) {
                            art = if (np.artVersion == 0) null else withContext(Dispatchers.IO) {
                                c.art().takeIf { it.ok }?.body?.let { b ->
                                    BitmapFactory.decodeByteArray(b, 0, b.size)?.asImageBitmap()
                                }
                            }
                            artShown = np.artVersion
                        }
                        val key = "${np.title}|${np.channel}"
                        if (np.title != null && key != lookedUp) {
                            lookedUp = key
                            foundId = np.mediaId?.takeIf { VIDEO_ID.matches(it) }
                                ?: withContext(Dispatchers.IO) { YouTubeLookup.findId(np.title, np.channel) }
                            foundArt = foundId?.let { id ->
                                withContext(Dispatchers.IO) {
                                    Http.request("GET", YouTubeLookup.thumbnailUrl(id), connectMs = 4000, readMs = 6000)
                                        .takeIf { it.ok }?.body?.let { b -> BitmapFactory.decodeByteArray(b, 0, b.size)?.asImageBitmap() }
                                }
                            }
                        } else if (np.title == null) { lookedUp = null; foundId = null; foundArt = null }
                        // The TV's own picture when YouTube shares one, else YouTube's thumbnail for the found video.
                        _now.value = NowState(true, true, np, art ?: foundArt, System.currentTimeMillis(),
                            if (!np.listening) "Now Playing access is off on the TV" else null, foundId)
                    }
                } else {
                    failures++
                    val msg = when {
                        r.code == 401 -> "Pair Now Playing again in Settings"
                        !r.answered -> "Can't reach the TV over Tailscale"
                        else -> "Now Playing unavailable"
                    }
                    _now.value = _now.value.copy(available = true, reachable = false, message = msg)
                    if (r.code == 401) break
                    since = 0
                    delay(if (failures < 3) 3000 else 10_000)
                }
            }
        }
    }

    /** Supervision actions; each returns a short message for the screen. */
    fun supervise(action: suspend (TvCompanion) -> Reply, done: String, onResult: (String) -> Unit) {
        val c = companion() ?: return onResult("Pair Now Playing first")
        viewModelScope.launch {
            val r = withContext(Dispatchers.IO) { action(c) }
            onResult(when {
                r.ok -> done
                r.code == 409 -> "Nothing is playing"
                r.code == 401 -> "Pair Now Playing again"
                !r.answered -> "TV not responding"
                else -> "Didn't work (${r.code})"
            })
        }
    }

    /** Opens the same video on this phone, at the TV's position. */
    fun watchOnPhone(onResult: (String) -> Unit) {
        val np = _now.value.now ?: return onResult("Nothing to show")
        val title = np.title ?: return onResult("The TV didn't share a title")
        viewModelScope.launch {
            val id = np.mediaId?.takeIf { VIDEO_ID.matches(it) } ?: _now.value.videoId
            val start = np.positionNow() / 1000
            val link = if (id != null) "https://www.youtube.com/watch?v=$id&t=${start}s"
            else withContext(Dispatchers.IO) { YouTubeLookup.find(title, np.channel, start) }
            if (link == null) {
                onResult("Couldn't find it on YouTube")
                val q = Uri.encode(listOfNotNull(title, np.channel).joinToString(" "))
                open("https://www.youtube.com/results?search_query=$q")
            } else open(link)
        }
    }

    private fun open(url: String) {
        getApplication<Application>().startActivity(
            Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    // ---- setup ---------------------------------------------------------------------------------------

    suspend fun discover(): List<FoundTv> = withContext(Dispatchers.IO) { Discovery.search(getApplication()) }

    /** Asks the TV at [host] to show its PIN. Returns null when shown, else a message. */
    suspend fun showPin(host: String): String? = withContext(Dispatchers.IO) {
        if (!FireTv.dialAlive(host, 3000)) return@withContext "No Fire TV answers at $host"
        if (!FireTv.serviceUp(host)) {
            FireTv.dialStart(host)
            waitFor { FireTv.serviceUp(host, 800) }
        }
        val r = FireTv.showPin(host, "${Build.MANUFACTURER} ${Build.MODEL}".trim())
        when {
            r.ok -> null
            r.error?.message?.contains("certificate changed") == true -> "This isn't the TV paired before"
            !r.answered -> "The TV's remote service didn't answer"
            else -> "The TV refused (${r.code})"
        }
    }

    /** Checks the PIN and saves the token for that address. Returns null on success, else a message. */
    suspend fun verifyPin(host: String, pin: String, asTailscale: Boolean, name: String?, mac: String?): String? =
        withContext(Dispatchers.IO) {
            val token = FireTv.verifyPin(host, pin) ?: return@withContext "Wrong or expired PIN"
            if (store.certKey == null) {
                store.certKey = Http.lastSeenKey
                Http.pinnedKey = store.certKey
            }
            if (asTailscale) {
                store.tailHost = host; store.tailToken = token
            } else {
                store.homeHost = host; store.homeToken = token
                if (name != null) store.tvName = name
                if (mac != null) store.wakeMac = mac
            }
            _paired.value = store.paired
            route = null
            null
        }

    /**
     * Saves the Tailscale address. Returns null when it works with the home pairing already (no second PIN),
     * "pin" when this address needs its own PIN, or a message.
     */
    suspend fun setTailscale(host: String): String? = withContext(Dispatchers.IO) {
        if (!host.startsWith("100.")) return@withContext "Tailscale addresses start with 100."
        if (!FireTv.dialAlive(host, 4000)) return@withContext "No answer at $host — is Tailscale on here and on the TV?"
        store.tailHost = host
        val home = store.homeToken
        if (home != null) {
            if (!FireTv.serviceUp(host)) { FireTv.dialStart(host); waitFor { FireTv.serviceUp(host, 800) } }
            if (FireTv.tokenWorks(host, home)) {
                store.tailToken = home
                _paired.value = store.paired
                return@withContext null
            }
        }
        "pin"
    }

    suspend fun startNowPlayingPairing(): String? = withContext(Dispatchers.IO) {
        val h = store.tailHost ?: return@withContext "Add the TV's Tailscale address first"
        val hello = TvCompanion(h, null).hello()
        when {
            !hello.answered -> "The launcher on the TV didn't answer. Is the new launcher installed, with Now Playing access?"
            !TvCompanion(h, null).startPairing().ok -> "The TV refused"
            else -> null
        }
    }

    suspend fun finishNowPlayingPairing(code: String): String? = withContext(Dispatchers.IO) {
        val h = store.tailHost ?: return@withContext "No Tailscale address"
        val token = TvCompanion(h, null).finishPairing(code) ?: return@withContext "Wrong or expired code"
        store.companionToken = token
        null
    }.also { if (it == null) { nowJob?.cancel(); startNowPlaying() } }

    fun forgetTv() {
        stopHold()
        nowJob?.cancel()
        store.forget()
        Http.pinnedKey = null
        route = null
        _paired.value = false
        _now.value = NowState()
    }

    override fun onCleared() {
        onBackground()
        super.onCleared()
    }
}
