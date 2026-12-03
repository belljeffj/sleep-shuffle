package cloud.jefflab.sleepshuffle

import android.view.InputDevice
import android.view.KeyEvent
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * Game controller input. The activity routes every controller key through here so the whole
 * app can be driven from a controller, for example with the tablet mirrored to a TV.
 *
 * - A selects (it becomes DPAD_CENTER, which Compose buttons already understand).
 * - B goes back (it becomes BUTTON_B; if nothing on screen uses it, it acts as the Back key).
 * - "Swap A and B" in Settings flips the two, for controllers in a Nintendo layout.
 */
object Gamepad {
    /** True while the last input came from a controller. Focus rings only show while it is. */
    val active = MutableStateFlow(false)

    /**
     * Screen-level hook that sees controller key presses before anything on screen does.
     * The player uses it so the first press only brings up the controls. Return true to consume.
     * It receives keys after A/B mapping: DPAD_CENTER means select, BUTTON_B means back.
     */
    @Volatile
    var interceptor: ((KeyEvent) -> Boolean)? = null

    /**
     * Set when a hold-to-confirm finishes while A is still held, so letting go of A
     * doesn't also click whatever took focus next.
     */
    @Volatile
    var swallowSelectRelease = false

    /** The "select" button after mapping. */
    const val SELECT = KeyEvent.KEYCODE_DPAD_CENTER

    /** The "back" button after mapping. */
    const val BACK = KeyEvent.KEYCODE_BUTTON_B

    private val dpadKeys = setOf(
        KeyEvent.KEYCODE_DPAD_UP,
        KeyEvent.KEYCODE_DPAD_DOWN,
        KeyEvent.KEYCODE_DPAD_LEFT,
        KeyEvent.KEYCODE_DPAD_RIGHT,
        KeyEvent.KEYCODE_DPAD_CENTER,
    )

    private fun has(source: Int, flag: Int) = source and flag == flag

    /** Controller buttons and controller D-pads. Keyboard arrows and media keys don't count. */
    fun isControllerKey(e: KeyEvent): Boolean {
        if (KeyEvent.isGamepadButton(e.keyCode)) return true
        if (e.keyCode !in dpadKeys) return false
        val src = e.source
        return has(src, InputDevice.SOURCE_GAMEPAD) ||
            has(src, InputDevice.SOURCE_JOYSTICK) ||
            (has(src, InputDevice.SOURCE_DPAD) && !has(src, InputDevice.SOURCE_KEYBOARD))
    }

    /** True if a physical controller is connected right now. */
    fun controllerConnected(): Boolean = InputDevice.getDeviceIds().any { id ->
        val d = InputDevice.getDevice(id) ?: return@any false
        !d.isVirtual && (has(d.sources, InputDevice.SOURCE_GAMEPAD) || has(d.sources, InputDevice.SOURCE_JOYSTICK))
    }

    /** Maps the physical confirm/cancel buttons to SELECT/BACK, honouring the swap setting. */
    fun normalize(e: KeyEvent, swapAB: Boolean): KeyEvent {
        val confirm = if (swapAB) KeyEvent.KEYCODE_BUTTON_B else KeyEvent.KEYCODE_BUTTON_A
        val cancel = if (swapAB) KeyEvent.KEYCODE_BUTTON_A else KeyEvent.KEYCODE_BUTTON_B
        val code = when (e.keyCode) {
            confirm -> SELECT
            cancel -> BACK
            else -> return e
        }
        return KeyEvent(
            e.downTime, e.eventTime, e.action, code, e.repeatCount, e.metaState,
            e.deviceId, e.scanCode, e.flags, e.source,
        )
    }
}
