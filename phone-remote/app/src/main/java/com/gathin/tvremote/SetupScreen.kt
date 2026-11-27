package com.gathin.tvremote

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

enum class SetupStep { FIND, PIN, TAILSCALE, TAIL_PIN, NOW_PLAYING }

/**
 * First-time setup, also reached from Settings to change one part:
 * find the TV (discovery or typed address) → Amazon PIN → Tailscale address (PIN again only if needed) →
 * Now Playing code. Every step after the first PIN can be skipped.
 */
@Composable
fun SetupScreen(model: TvModel, start: SetupStep, finish: () -> Unit) {
    var step by remember { mutableStateOf(start) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var host by remember { mutableStateOf(model.store.homeHost ?: "") }
    var chosen by remember { mutableStateOf<FoundTv?>(null) }
    var tail by remember { mutableStateOf(model.store.tailHost ?: "") }
    var code by remember { mutableStateOf("") }
    var found by remember { mutableStateOf<List<FoundTv>?>(null) }
    val scope = rememberCoroutineScope()
    val fromSettings = remember { start != SetupStep.FIND || model.store.paired }

    fun run(block: suspend () -> Unit) {
        if (busy) return
        busy = true; error = null
        scope.launch { try { block() } finally { busy = false } }
    }

    fun next(s: SetupStep?) {
        code = ""; error = null
        if (s == null) finish() else step = s
    }

    LaunchedEffect(step) {
        if (step == SetupStep.FIND && found == null) found = model.discover()
    }

    Column(
        Modifier.fillMaxSize().background(Palette.Bg).statusBarsPadding().navigationBarsPadding().imePadding()
            .verticalScroll(rememberScrollState()).padding(24.dp),
    ) {
        Gap(28)
        Label(when (step) {
            SetupStep.FIND -> "Find your TV"
            SetupStep.PIN, SetupStep.TAIL_PIN -> "Enter the PIN"
            SetupStep.TAILSCALE -> "Away from home"
            SetupStep.NOW_PLAYING -> "Now Playing"
        }, 30, Palette.Text, FontWeight.Bold)
        Gap(8)
        Label(when (step) {
            SetupStep.FIND -> "Your phone and TV on the same Wi-Fi, TV switched on."
            SetupStep.PIN -> "Your TV shows a 4-digit PIN now."
            SetupStep.TAIL_PIN -> "Your TV shows a new 4-digit PIN, for the Tailscale address."
            SetupStep.TAILSCALE -> "Tailscale lets this remote reach the TV from anywhere. Enter the TV's Tailscale " +
                "address (it starts with 100.), from the Tailscale app."
            SetupStep.NOW_PLAYING -> "See what's playing on the TV, and pause it or show a message, from anywhere. " +
                "Needs the home-screen app on the TV and Tailscale."
        }, 16, Palette.Dim)
        Gap(24)

        when (step) {
            SetupStep.FIND -> {
                val list = found
                if (list == null) Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(18.dp), color = Palette.Accent, strokeWidth = 2.dp)
                    HGap(10); Label("Looking on this Wi-Fi…", 14, Palette.Dim)
                } else {
                    list.forEach { tv ->
                        Box(Modifier.fillMaxWidth().padding(vertical = 4.dp).clip(RoundedCornerShape(14.dp))
                            .background(if (chosen == tv) Palette.Ring else Palette.Surface)
                            .clickable { chosen = tv; host = tv.host }.padding(16.dp)) {
                            Column {
                                Label(tv.name, 16, Palette.Text, FontWeight.Medium)
                                Label(tv.host, 13, Palette.Dim)
                            }
                        }
                    }
                    if (list.isEmpty()) Label("No TV found automatically. Type its address below " +
                        "(TV: Settings › My Fire TV › About › Network).", 14, Palette.Dim)
                    Gap(4)
                    Label("Search again", 14, Palette.Accent, FontWeight.Medium,
                        Modifier.clip(RoundedCornerShape(8.dp)).clickable { found = null; scope.launch { found = model.discover() } }
                            .padding(vertical = 8.dp))
                }
                Gap(14)
                Field(host, { host = it.trim(); chosen = null }, "TV address (e.g. 192.168.1.102)")
                Gap(20)
                Pill("Show PIN on TV", Modifier.fillMaxWidth(), primary = true, enabled = host.isNotBlank() && !busy) {
                    run {
                        val e = model.showPin(host)
                        if (e != null) error = e
                        else next(if (host.startsWith("100.")) SetupStep.TAIL_PIN.also { tail = host } else SetupStep.PIN)
                    }
                }
            }

            SetupStep.PIN, SetupStep.TAIL_PIN -> {
                val tailPin = step == SetupStep.TAIL_PIN
                Field(code, { code = it.filter(Char::isDigit).take(4) }, "PIN", number = true)
                Gap(20)
                Pill("Pair", Modifier.fillMaxWidth(), primary = true, enabled = code.length == 4 && !busy) {
                    run {
                        val e = model.verifyPin(if (tailPin) tail else host, code, tailPin,
                            chosen?.name, chosen?.wakeMac)
                        if (e != null) error = e
                        else next(when {
                            fromSettings -> null
                            tailPin -> SetupStep.NOW_PLAYING
                            else -> SetupStep.TAILSCALE
                        })
                    }
                }
                Gap(10)
                Pill("Show the PIN again", Modifier.fillMaxWidth()) {
                    run { model.showPin(if (tailPin) tail else host)?.let { error = it } }
                }
            }

            SetupStep.TAILSCALE -> {
                Field(tail, { tail = it.trim() }, "TV's Tailscale address (100.x.x.x)")
                Gap(8)
                Label("Turn Tailscale on on this phone first.", 13, Palette.Faint)
                Gap(20)
                Pill("Check and save", Modifier.fillMaxWidth(), primary = true, enabled = tail.isNotBlank() && !busy) {
                    run {
                        when (val r = model.setTailscale(tail)) {
                            null -> next(if (fromSettings && model.store.companionToken != null) null else SetupStep.NOW_PLAYING)
                            "pin" -> {
                                val e = model.showPin(tail)
                                if (e != null) error = e else next(SetupStep.TAIL_PIN)
                            }
                            else -> error = r
                        }
                    }
                }
                Gap(10)
                Pill(if (fromSettings) "Cancel" else "Skip for now", Modifier.fillMaxWidth()) {
                    next(if (fromSettings) null else SetupStep.NOW_PLAYING)
                }
            }

            SetupStep.NOW_PLAYING -> {
                var asked by remember { mutableStateOf(false) }
                if (!asked) {
                    Pill("Show code on TV", Modifier.fillMaxWidth(), primary = true,
                        enabled = !busy && model.store.tailHost != null) {
                        run { val e = model.startNowPlayingPairing(); if (e != null) error = e else asked = true }
                    }
                    if (model.store.tailHost == null) { Gap(8); Label("Add the Tailscale address first.", 13, Palette.Faint) }
                } else {
                    Field(code, { code = it.filter(Char::isDigit).take(6) }, "6-digit code on the TV", number = true)
                    Gap(20)
                    Pill("Pair Now Playing", Modifier.fillMaxWidth(), primary = true, enabled = code.length == 6 && !busy) {
                        run { val e = model.finishNowPlayingPairing(code); if (e != null) error = e else next(null) }
                    }
                }
                Gap(10)
                Pill(if (fromSettings) "Cancel" else "Skip for now", Modifier.fillMaxWidth()) { next(null) }
            }
        }

        error?.let { Gap(16); Label(it, 14, Palette.Red) }
        if (busy) { Gap(16); CircularProgressIndicator(Modifier.size(20.dp), color = Palette.Accent, strokeWidth = 2.dp) }
        if (fromSettings && step == SetupStep.FIND) {
            Gap(10); Pill("Cancel", Modifier.fillMaxWidth()) { finish() }
        }
    }
}
