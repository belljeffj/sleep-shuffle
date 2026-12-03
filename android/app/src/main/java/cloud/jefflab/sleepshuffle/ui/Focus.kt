package cloud.jefflab.sleepshuffle.ui

import androidx.compose.foundation.focusGroup
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.key
import cloud.jefflab.sleepshuffle.Gamepad

/** True while the last input came from a controller. */
@Composable
fun padActive(): Boolean = Gamepad.active.collectAsState().value

/** Requests focus, ignoring the case where the target isn't on screen (yet). */
fun FocusRequester.tryFocus() {
    runCatching { requestFocus() }
}

/**
 * While a controller is in use, puts focus on [requester] when this first shows, when the
 * controller is picked up, and whenever [key] changes, as long as [enabled] at that moment.
 * Changing [enabled] alone doesn't move focus; pass it as [key] too when it should.
 */
@Composable
fun FocusWhenPad(requester: FocusRequester, enabled: Boolean = true, key: Any? = Unit) {
    val pad = padActive()
    val on by rememberUpdatedState(enabled)
    LaunchedEffect(pad, key) {
        if (pad && on) {
            withFrameNanos { }
            requester.tryFocus()
        }
    }
}

/** Keeps controller focus inside an overlay so it can't wander onto the screen behind it. */
@OptIn(ExperimentalComposeUiApi::class)
@Suppress("DEPRECATION")
fun Modifier.trapFocus(): Modifier = this
    .focusProperties { exit = { FocusRequester.Cancel } }
    .focusGroup()

/** Select after A/B mapping (A, or B when swapped), plus Enter from a keyboard. */
fun KeyEvent.isSelect(): Boolean = key == Key.DirectionCenter || key == Key.Enter || key == Key.NumPadEnter
