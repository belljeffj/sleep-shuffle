package cloud.jefflab.sleepshuffle

import android.graphics.Color
import android.os.Bundle
import android.util.Log
import android.view.KeyEvent
import android.view.MotionEvent
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import cloud.jefflab.sleepshuffle.ui.HomeScreen
import cloud.jefflab.sleepshuffle.ui.PlayerScreen
import cloud.jefflab.sleepshuffle.ui.SettingsScreen
import cloud.jefflab.sleepshuffle.ui.SetupScreen
import cloud.jefflab.sleepshuffle.ui.SleepTheme

private enum class Screen { Setup, Home, Player, Settings }

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Playback.init(applicationContext)
        Updater.checkOnLaunch(applicationContext)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.BLACK),
            navigationBarStyle = SystemBarStyle.dark(Color.BLACK),
        )
        setContent {
            SleepTheme { App(this) }
        }
        // Android eats the first D-pad press after touch to leave touch mode, so the app never
        // sees it. Treat leaving touch mode as picking up the controller.
        window.decorView.viewTreeObserver.addOnTouchModeChangeListener { inTouch ->
            if (!inTouch) Gamepad.active.value = true
        }
    }

    /** Keys whose press was consumed by Gamepad handling; their repeats and release are swallowed too. */
    private val swallowed = mutableSetOf<Int>()

    override fun onResume() {
        super.onResume()
        // Launched with a controller attached (e.g. docked to the TV): show focus straight away.
        if (Gamepad.controllerConnected()) Gamepad.active.value = true
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) Gamepad.active.value = false
        return super.dispatchTouchEvent(ev)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (!Gamepad.isControllerKey(event)) return super.dispatchKeyEvent(event)
        val e = Gamepad.normalize(event, Playback.prefs.swapAB)
        val code = e.keyCode
        Log.d("SleepShuffleKeys", "${KeyEvent.keyCodeToString(code)} action=${e.action} rep=${e.repeatCount} active=${Gamepad.active.value} swallowed=$swallowed hook=${Gamepad.interceptor != null}")

        if (code in swallowed) {
            if (e.action == KeyEvent.ACTION_UP) swallowed.remove(code)
            return true
        }

        if (code == Gamepad.SELECT && e.action == KeyEvent.ACTION_UP && Gamepad.swallowSelectRelease) {
            Gamepad.swallowSelectRelease = false
            return true
        }

        if (e.action == KeyEvent.ACTION_DOWN && e.repeatCount == 0) {
            val wasActive = Gamepad.active.value
            Gamepad.active.value = true
            // The first controller press after touch only brings up the focus highlight.
            if (Gamepad.interceptor?.invoke(e) == true || !wasActive) {
                swallowed += code
                return true
            }
        }

        val handled = super.dispatchKeyEvent(e)
        if (code == Gamepad.BACK) {
            if (!handled && e.action == KeyEvent.ACTION_UP) onBackPressedDispatcher.onBackPressed()
            return true
        }
        // Report every controller button as handled so Android doesn't send a second, fallback key.
        return handled || KeyEvent.isGamepadButton(event.keyCode)
    }
}

@Composable
private fun App(activity: ComponentActivity) {
    val prefs = Playback.prefs
    var screen by remember {
        val phase = Playback.state.value.phase
        mutableStateOf(
            when {
                !prefs.signedIn -> Screen.Setup
                phase == Phase.Playing || phase == Phase.Connecting -> Screen.Player
                else -> Screen.Home
            },
        )
    }

    when (screen) {
        Screen.Setup -> SetupScreen(onDone = { screen = Screen.Home })
        Screen.Home -> HomeScreen(
            onPlay = { key, timer ->
                Playback.start(key, timer)
                screen = Screen.Player
            },
            onSettings = { screen = Screen.Settings },
        )
        Screen.Player -> PlayerScreen(
            activity = activity,
            onExit = {
                Playback.stop()
                screen = Screen.Home
            },
        )
        Screen.Settings -> SettingsScreen(
            onBack = { screen = Screen.Home },
            onSignedOut = { screen = Screen.Setup },
        )
    }
}
