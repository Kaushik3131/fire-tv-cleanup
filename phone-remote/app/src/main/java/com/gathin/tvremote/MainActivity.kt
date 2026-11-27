package com.gathin.tvremote

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.toArgb
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.StateFlow

/** Opens straight to the remote once a TV is paired; setup only the first time or from Settings. */
class MainActivity : ComponentActivity() {

    private val model: TvModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Palette.Bg.toArgb()),
            navigationBarStyle = SystemBarStyle.dark(Palette.Bg.toArgb()),
        )
        setContent {
            RemoteTheme {
                val paired by model.paired.collectAsStateLifecycle()
                // First run: the whole setup, start to finish (it keeps going after the PIN pairs the TV).
                var setup by remember { mutableStateOf(if (!model.store.paired) SetupStep.FIND else null) }
                val step = setup ?: if (!paired) SetupStep.FIND else null
                if (step != null) {
                    BackHandler(enabled = paired) { setup = null }
                    SetupScreen(model, step) { setup = null; model.reconnect(); model.startNowPlaying() }
                } else {
                    RemoteScreen(model) { setup = it }
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        model.onForeground()
    }

    override fun onStop() {
        model.onBackground()             // stops any held direction and the Now Playing feed
        super.onStop()
    }

    override fun onPause() {
        model.stopHold()                 // a dialog or the notification shade over the app: let go too
        super.onPause()
    }
}

@Composable
fun <T> StateFlow<T>.collectAsStateLifecycle(): State<T> = collectAsStateWithLifecycle()
