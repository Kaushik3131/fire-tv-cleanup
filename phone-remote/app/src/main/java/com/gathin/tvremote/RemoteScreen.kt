package com.gathin.tvremote

import android.view.HapticFeedbackConstants
import android.view.View
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlin.math.atan2
import kotlin.math.hypot

private fun View.tick() = performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
private fun View.confirm() = performHapticFeedback(
    if (android.os.Build.VERSION.SDK_INT >= 30) HapticFeedbackConstants.CONFIRM else HapticFeedbackConstants.VIRTUAL_KEY)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RemoteScreen(model: TvModel, openSetup: (SetupStep) -> Unit) {
    val conn by model.conn.collectAsStateLifecycle()
    val now by model.now.collectAsStateLifecycle()
    var toast by remember { mutableStateOf<String?>(null) }
    var sheet by remember { mutableStateOf<String?>(null) }   // warn, redirect, settings
    val say: (String) -> Unit = { toast = it }

    val notice by model.notice.collectAsStateLifecycle()
    LaunchedEffect(notice) {
        notice?.let { toast = it; model.noticeShown() }
    }

    LaunchedEffect(toast) {
        if (toast != null) { delay(2600); toast = null }
    }

    Box(Modifier.fillMaxSize().background(Palette.Bg)) {
        Column(
            Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().padding(horizontal = 20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            TopBar(model.store.tvName ?: "Fire TV", conn, onStatus = { model.reconnect() },
                onPower = { model.power() },
                onSettings = { sheet = "settings" })
            Gap(14)
            if (now.available) NowPlayingCard(now, model, say, onWarn = { sheet = "warn" },
                onRedirect = { sheet = "redirect" })
            androidx.compose.foundation.layout.BoxWithConstraints(Modifier.weight(1f).fillMaxWidth(),
                contentAlignment = Alignment.Center) {
                // As large as fits: 86% of the width, or the height left over on shorter screens.
                DPad(model, minOf(maxWidth * 0.86f, maxHeight * 0.96f))
            }
            VolumeBar(model)
            Gap(18)
            BottomKeys(model)
            Gap(18)
        }
        AnimatedVisibility(toast != null, Modifier.align(Alignment.BottomCenter).padding(bottom = 120.dp),
            enter = fadeIn(), exit = fadeOut()) {
            Box(Modifier.clip(RoundedCornerShape(50)).background(Palette.Raised).padding(horizontal = 18.dp, vertical = 10.dp)) {
                Label(toast ?: "", 14, Palette.Text, FontWeight.Medium)
            }
        }
    }

    if (sheet != null) {
        val state = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(onDismissRequest = { sheet = null }, sheetState = state, containerColor = Palette.Surface) {
            Column(Modifier.padding(horizontal = 22.dp).padding(bottom = 28.dp)) {
                when (sheet) {
                    "warn" -> WarnSheet(model) { say(it); sheet = null }
                    "redirect" -> RedirectSheet(model) { say(it); sheet = null }
                    else -> SettingsSheet(model, openSetup = { sheet = null; openSetup(it) })
                }
            }
        }
    }
}

@Composable
private fun TopBar(name: String, conn: Connection, onStatus: () -> Unit, onPower: () -> Unit, onSettings: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(top = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Label(name, 22, Palette.Text, FontWeight.SemiBold, maxLines = 1)
            Gap(4)
            Row(Modifier.clip(RoundedCornerShape(50)).clickable(onClick = onStatus).padding(vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically) {
                StatusDot(when (conn.link) {
                    Link.CONNECTED -> Palette.Ok
                    Link.CONNECTING, Link.WAKING -> Palette.Amber
                    else -> Palette.Red
                })
                HGap(8)
                Label(conn.message, 14, Palette.Dim)
            }
        }
        PowerButton(onPower)
        HGap(10)
        Box(Modifier.size(44.dp).clip(CircleShape).background(Palette.Surface).clickable(onClick = onSettings),
            contentAlignment = Alignment.Center) {
            Icon(Icons.Filled.Settings, "Settings", tint = Palette.Dim, modifier = Modifier.size(22.dp))
        }
    }
}

// ---- Now Playing ------------------------------------------------------------------------------------

@Composable
private fun NowPlayingCard(s: NowState, model: TvModel, say: (String) -> Unit, onWarn: () -> Unit,
                           onRedirect: () -> Unit) {
    val np = s.now
    var clock by remember { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) { while (true) { delay(1000); clock = System.currentTimeMillis() } }

    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(22.dp)).background(Palette.Surface).padding(14.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.width(112.dp).aspectRatio(16f / 9f).clip(RoundedCornerShape(12.dp)).background(Palette.Raised),
                contentAlignment = Alignment.Center) {
                if (s.art != null) Image(s.art, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                else Label(if (np?.isYouTube == true) "YouTube" else "TV", 12, Palette.Faint)
            }
            HGap(12)
            Column(Modifier.weight(1f)) {
                Label(np?.title ?: if (np?.app == null) "Nothing playing" else "", 15, Palette.Text,
                    FontWeight.SemiBold, maxLines = 2)
                if (!np?.channel.isNullOrBlank()) { Gap(2); Label(np!!.channel!!, 13, Palette.Dim, maxLines = 1) }
                Gap(6)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    val (word, color) = when (np?.state) {
                        "playing" -> "Playing" to Palette.Ok
                        "paused" -> "Paused" to Palette.Amber
                        "buffering" -> "Loading" to Palette.Amber
                        else -> (if (np?.app == null) "Idle" else "Stopped") to Palette.Faint
                    }
                    StatusDot(if (s.reachable) color else Palette.Faint)
                    HGap(6)
                    Label(if (np != null && np.state == "playing" && np.positionMs > 0)
                        "$word · ${mmss(np.positionNow(clock))}" else word, 12, Palette.Dim)
                    HGap(10)
                    Label(updated(s, clock), 12, Palette.Faint, maxLines = 1)
                }
            }
        }
        s.message?.let { Gap(8); Label(it, 12, Palette.Amber) }
        Gap(12)
        // Only the buttons that make sense now, wrapped onto two lines rather than scrolled out of sight.
        @OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
        androidx.compose.foundation.layout.FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            val playing = np?.state == "playing" || np?.state == "buffering"
            val paused = np?.state == "paused"
            val video = playing || paused
            if (playing) Chip("Pause") { model.supervise({ it.pause() }, "Paused", say) }
            if (paused) Chip("Resume") { model.supervise({ it.play() }, "Resumed", say) }
            if (video) Chip("Warn", Palette.Amber, onWarn)
            Chip("Play something else", onClick = onRedirect)
            if (video) Chip("Stop") { model.supervise({ it.stop() }, "Stopped, home screen on", say) }
            if (video && np?.title != null) Chip("Watch here") { model.watchOnPhone(say) }
        }
    }
}

@Composable
private fun Chip(text: String, color: Color = Palette.Text, onClick: () -> Unit) {
    val view = LocalView.current
    Box(Modifier.clip(RoundedCornerShape(50)).background(Palette.Raised)
        .clickable { view.tick(); onClick() }.padding(horizontal = 14.dp, vertical = 9.dp)) {
        Label(text, 13, color, FontWeight.Medium, maxLines = 1)
    }
}

private fun mmss(ms: Long): String {
    val s = ms / 1000
    return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
}

private fun updated(s: NowState, now: Long): String {
    val at = s.now?.updatedAt ?: return ""
    val ago = ((now - at) / 1000).coerceAtLeast(0)
    return when {
        !s.reachable -> "offline"
        ago < 5 -> "just now"
        ago < 60 -> "${ago}s ago"
        ago < 3600 -> "${ago / 60} min ago"
        else -> "${ago / 3600} h ago"
    }
}

// ---- D-pad --------------------------------------------------------------------------------------------

private enum class Zone { UP, DOWN, LEFT, RIGHT, CENTER }

@Composable
private fun DPad(model: TvModel, side: androidx.compose.ui.unit.Dp) {
    val view = LocalView.current
    var pressed by remember { mutableStateOf<Zone?>(null) }
    val centerScale by animateFloatAsState(if (pressed == Zone.CENTER) 0.94f else 1f, label = "ok")

    Box(
        Modifier.size(side)
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown()
                    val c = Offset(size.width / 2f, size.height / 2f)
                    val d = down.position - c
                    val r = size.width / 2f
                    val dist = hypot(d.x, d.y)
                    if (dist > r) return@awaitEachGesture
                    val zone = if (dist < r * 0.36f) Zone.CENTER else {
                        val a = Math.toDegrees(atan2(d.y, d.x).toDouble())
                        when {
                            a >= -45 && a < 45 -> Zone.RIGHT
                            a >= 45 && a < 135 -> Zone.DOWN
                            a >= -135 && a < -45 -> Zone.UP
                            else -> Zone.LEFT
                        }
                    }
                    pressed = zone
                    when (zone) {
                        Zone.CENTER -> { view.confirm(); model.tap(FireTv.Key.SELECT) }
                        else -> {
                            view.tick()
                            model.startHold(when (zone) {
                                Zone.UP -> FireTv.Key.UP; Zone.DOWN -> FireTv.Key.DOWN
                                Zone.LEFT -> FireTv.Key.LEFT; else -> FireTv.Key.RIGHT
                            })
                        }
                    }
                    waitForUpOrCancellation()
                    model.stopHold()
                    pressed = null
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val r = size.minDimension / 2
            val c = center
            drawCircle(Palette.Surface, r)
            drawCircle(Palette.Ring, r, style = Stroke(1.dp.toPx()))
            // Pressed quarter: a soft glow on that side of the ring.
            pressed?.takeIf { it != Zone.CENTER }?.let { z ->
                val start = when (z) { Zone.RIGHT -> -45f; Zone.DOWN -> 45f; Zone.LEFT -> 135f; else -> 225f }
                drawArc(Palette.Raised, start, 90f, true, topLeft = Offset(c.x - r, c.y - r), size = Size(2 * r, 2 * r))
            }
            // Direction chevrons.
            val k = r * 0.78f
            val w = r * 0.07f
            val stroke = Stroke(2.4.dp.toPx(), cap = StrokeCap.Round)
            fun chevron(tip: Offset, dx: Float, dy: Float, on: Boolean) {
                val p = Path().apply {
                    moveTo(tip.x - dy * w - dx * w, tip.y - dx * w - dy * w)
                    lineTo(tip.x, tip.y)
                    lineTo(tip.x + dy * w - dx * w, tip.y + dx * w - dy * w)
                }
                drawPath(p, if (on) Palette.Text else Palette.Dim, style = stroke)
            }
            chevron(Offset(c.x, c.y - k), 0f, -1f, pressed == Zone.UP)
            chevron(Offset(c.x, c.y + k), 0f, 1f, pressed == Zone.DOWN)
            chevron(Offset(c.x - k, c.y), -1f, 0f, pressed == Zone.LEFT)
            chevron(Offset(c.x + k, c.y), 1f, 0f, pressed == Zone.RIGHT)
        }
        Box(Modifier.fillMaxWidth(0.36f).aspectRatio(1f).scale(centerScale).clip(CircleShape)
            .background(if (pressed == Zone.CENTER) Palette.Ring else Palette.Raised),
            contentAlignment = Alignment.Center) {
            Label("OK", 17, Palette.Text, FontWeight.SemiBold)
        }
    }
}

// ---- Back / Home / Play-Pause --------------------------------------------------------------------------

@Composable
private fun BottomKeys(model: TvModel) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly,
        verticalAlignment = Alignment.CenterVertically) {
        RoundKey("Back", { model.tap(FireTv.Key.BACK) }) {
            Icon(Icons.Filled.ArrowBack, null, tint = Palette.Text, modifier = Modifier.size(28.dp))
        }
        RoundKey("Home", { model.tap(FireTv.Key.HOME) }) {
            Icon(Icons.Filled.Home, null, tint = Palette.Text, modifier = Modifier.size(28.dp))
        }
        RoundKey("Play/Pause", { model.tap(FireTv.Key.PLAY_PAUSE) }) { PlayPauseGlyph() }
    }
}

@Composable
private fun RoundKey(label: String, onClick: () -> Unit, icon: @Composable () -> Unit) {
    val view = LocalView.current
    var down by remember { mutableStateOf(false) }
    val scale by animateFloatAsState(if (down) 0.92f else 1f, label = label)
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Box(
            Modifier.size(76.dp).scale(scale).clip(CircleShape)
                .background(if (down) Palette.Ring else Palette.Surface)
                .pointerInput(Unit) {
                    awaitEachGesture {
                        awaitFirstDown()
                        down = true
                        view.tick()
                        val up = waitForUpOrCancellation()
                        down = false
                        if (up != null) onClick()
                    }
                },
            contentAlignment = Alignment.Center,
        ) { icon() }
        Gap(6)
        Label(label, 12, Palette.Faint)
    }
}

@Composable
private fun PlayPauseGlyph() {
    Canvas(Modifier.size(width = 34.dp, height = 22.dp)) {
        val h = size.height
        val tri = Path().apply { moveTo(0f, 0f); lineTo(h * 0.85f, h / 2); lineTo(0f, h); close() }
        drawPath(tri, Palette.Text)
        val bw = h * 0.22f
        val x = size.width - bw * 3
        drawRoundRect(Palette.Text, Offset(x, 0f), Size(bw, h), androidx.compose.ui.geometry.CornerRadius(bw / 3))
        drawRoundRect(Palette.Text, Offset(x + bw * 2, 0f), Size(bw, h), androidx.compose.ui.geometry.CornerRadius(bw / 3))
    }
}

// ---- sheets --------------------------------------------------------------------------------------------

@Composable
private fun WarnSheet(model: TvModel, done: (String) -> Unit) {
    var custom by remember { mutableStateOf("") }
    Label("Show a message on the TV", 20, Palette.Text, FontWeight.SemiBold)
    Gap(4)
    Label("The video pauses and your message fills the screen.", 14, Palette.Dim)
    Gap(16)
    Store.WARNINGS.forEach { w ->
        Box(Modifier.fillMaxWidth().padding(vertical = 4.dp).clip(RoundedCornerShape(14.dp)).background(Palette.Raised)
            .clickable { model.supervise({ it.warn(w) }, "Message shown on the TV", done) }.padding(14.dp)) {
            Label(w, 15, Palette.Text)
        }
    }
    Gap(12)
    Field(custom, { custom = it.take(200) }, "Your own message")
    Gap(12)
    Row2 {
        Pill("Show", Modifier.weight(1f), primary = true, color = Palette.Amber, enabled = custom.isNotBlank()) {
            model.supervise({ it.warn(custom.trim()) }, "Message shown on the TV", done)
        }
        Pill("Close message", Modifier.weight(1f)) {
            model.supervise({ it.clearWarning() }, "Message closed", done)
        }
    }
}

@Composable
private fun RedirectSheet(model: TvModel, done: (String) -> Unit) {
    var links by remember { mutableStateOf(model.store.safeLinks) }
    var url by remember { mutableStateOf("") }
    var title by remember { mutableStateOf("") }
    Label("Play something else", 20, Palette.Text, FontWeight.SemiBold)
    Gap(4)
    Label("The TV switches to this video in YouTube.", 14, Palette.Dim)
    Gap(14)
    LazyColumn(Modifier.height((links.size.coerceAtMost(5) * 58).dp)) {
        items(links) { l ->
            Row(Modifier.fillMaxWidth().padding(vertical = 4.dp).clip(RoundedCornerShape(14.dp))
                .background(Palette.Raised).clickable {
                    model.supervise({ it.open(l.url) }, "Opening on the TV", done)
                }.padding(start = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                Label(l.title, 15, Palette.Text, modifier = Modifier.weight(1f).padding(vertical = 14.dp), maxLines = 1)
                Box(Modifier.size(46.dp).clickable {
                    links = links - l; model.store.safeLinks = links
                }, contentAlignment = Alignment.Center) {
                    Icon(Icons.Filled.Close, "Remove", tint = Palette.Faint, modifier = Modifier.size(18.dp))
                }
            }
        }
    }
    Gap(12)
    Field(url, { url = it.trim() }, "YouTube link")
    Gap(8)
    Field(title, { title = it }, "Name (optional)")
    Gap(12)
    val valid = url.startsWith("https://") && (url.contains("youtube.com/") || url.contains("youtu.be/"))
    Row2 {
        Pill("Play now", Modifier.weight(1f), primary = true, enabled = valid) {
            model.supervise({ it.open(url) }, "Opening on the TV", done)
        }
        Pill("Save", Modifier.weight(1f), enabled = valid) {
            links = links + SafeLink(title.ifBlank { url }, url); model.store.safeLinks = links
            url = ""; title = ""
        }
    }
}

@Composable
private fun SettingsSheet(model: TvModel, openSetup: (SetupStep) -> Unit) {
    val s = model.store
    var confirmForget by remember { mutableStateOf(false) }
    Label("Settings", 20, Palette.Text, FontWeight.SemiBold)
    Gap(14)
    SettingRow("Home Wi-Fi address", s.homeHost ?: "Not set") { openSetup(SetupStep.FIND) }
    SettingRow("Tailscale address", s.tailHost?.let { if (s.tailToken != null) it else "$it · not verified" }
        ?: "Not set") { openSetup(SetupStep.TAILSCALE) }
    SettingRow("Now Playing", if (s.companionToken != null) "Paired" else "Not paired") { openSetup(SetupStep.NOW_PLAYING) }
    Gap(16)
    if (!confirmForget) Pill("Forget this TV", Modifier.fillMaxWidth(), color = Palette.Red) { confirmForget = true }
    else Row2 {
        Pill("Cancel", Modifier.weight(1f)) { confirmForget = false }
        Pill("Forget", Modifier.weight(1f), primary = true, color = Palette.Red) {
            model.forgetTv(); openSetup(SetupStep.FIND)
        }
    }
}

@Composable
private fun SettingRow(title: String, value: String, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).clickable(onClick = onClick)
        .padding(vertical = 12.dp, horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Label(title, 15, Palette.Text, FontWeight.Medium)
            Label(value, 13, Palette.Dim)
        }
        Label("Change", 14, Palette.Accent)
    }
}

// ---- power and volume ----------------------------------------------------------------------------------

/** Red power button: switches a sleeping TV on, or sends the TV's power key. */
@Composable
private fun PowerButton(onClick: () -> Unit) {
    val view = LocalView.current
    var down by remember { mutableStateOf(false) }
    val scale by animateFloatAsState(if (down) 0.9f else 1f, label = "power")
    Box(
        Modifier.size(44.dp).scale(scale).clip(CircleShape).background(Palette.Red.copy(alpha = if (down) 0.85f else 1f))
            .pointerInput(Unit) {
                awaitEachGesture {
                    awaitFirstDown()
                    down = true
                    val up = waitForUpOrCancellation()
                    down = false
                    if (up != null) { view.confirm(); onClick() }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.size(20.dp)) {
            val w = 2.2.dp.toPx()
            val r = size.minDimension / 2 - w
            drawArc(Color.White, -60f, 300f, false, topLeft = Offset(center.x - r, center.y - r), size = Size(2 * r, 2 * r),
                style = Stroke(w, cap = StrokeCap.Round))
            drawLine(Color.White, Offset(center.x, center.y - r - w / 2), Offset(center.x, center.y - r * 0.15f), w,
                cap = StrokeCap.Round)
        }
    }
}

/** One capsule: volume down, mute, volume up. Holding + or - keeps stepping, like the TV remote. */
@Composable
private fun VolumeBar(model: TvModel) {
    Row(
        Modifier.fillMaxWidth(0.86f).height(58.dp).clip(RoundedCornerShape(50)).background(Palette.Surface),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        VolumeZone(Modifier.weight(1f), "Volume down", onDown = { model.startHold(FireTv.Key.VOLUME_DOWN) },
            onUp = { model.stopHold() }) { VolumeGlyph(plus = false) }
        Box(Modifier.width(1.dp).height(26.dp).background(Palette.Line))
        VolumeZone(Modifier.weight(1f), "Mute", onDown = {}, onUp = { model.tap(FireTv.Key.MUTE) }) { MuteGlyph() }
        Box(Modifier.width(1.dp).height(26.dp).background(Palette.Line))
        VolumeZone(Modifier.weight(1f), "Volume up", onDown = { model.startHold(FireTv.Key.VOLUME_UP) },
            onUp = { model.stopHold() }) { VolumeGlyph(plus = true) }
    }
}

@Composable
private fun VolumeZone(modifier: Modifier, label: String, onDown: () -> Unit, onUp: () -> Unit,
                       icon: @Composable () -> Unit) {
    val view = LocalView.current
    var down by remember { mutableStateOf(false) }
    Box(
        modifier.fillMaxSize().background(if (down) Palette.Ring else Color.Transparent)
            .pointerInput(Unit) {
                awaitEachGesture {
                    awaitFirstDown()
                    down = true
                    view.tick()
                    onDown()
                    waitForUpOrCancellation()
                    down = false
                    onUp()
                }
            },
        contentAlignment = Alignment.Center,
    ) { icon() }
}

@Composable
private fun VolumeGlyph(plus: Boolean) {
    Canvas(Modifier.size(18.dp)) {
        val w = 2.4.dp.toPx()
        drawLine(Palette.Text, Offset(0f, center.y), Offset(size.width, center.y), w, cap = StrokeCap.Round)
        if (plus) drawLine(Palette.Text, Offset(center.x, 0f), Offset(center.x, size.height), w, cap = StrokeCap.Round)
    }
}

/** Speaker with a slash. */
@Composable
private fun MuteGlyph() {
    Canvas(Modifier.size(24.dp)) {
        val s = size.minDimension
        val body = Path().apply {
            moveTo(s * 0.12f, s * 0.38f); lineTo(s * 0.30f, s * 0.38f); lineTo(s * 0.52f, s * 0.18f)
            lineTo(s * 0.52f, s * 0.82f); lineTo(s * 0.30f, s * 0.62f); lineTo(s * 0.12f, s * 0.62f); close()
        }
        drawPath(body, Palette.Text)
        val w = 2.2.dp.toPx()
        drawLine(Palette.Text, Offset(s * 0.64f, s * 0.36f), Offset(s * 0.92f, s * 0.64f), w, cap = StrokeCap.Round)
        drawLine(Palette.Text, Offset(s * 0.92f, s * 0.36f), Offset(s * 0.64f, s * 0.64f), w, cap = StrokeCap.Round)
    }
}
