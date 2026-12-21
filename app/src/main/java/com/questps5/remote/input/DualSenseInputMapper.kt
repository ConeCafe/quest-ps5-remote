package com.questps5.remote.input

import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import com.questps5.remote.protocol.ControllerState
import kotlin.math.abs

/**
 * Maps Bluetooth-paired PS5 DualSense (and standard Android gamepads) on Meta Quest 3
 * directly into PS5 Remote Play [ControllerState], including full DualSense touchpad click/touch.
 */
class DualSenseInputMapper(
    private val deadzone: Float = 0.08f,
    private val onToggleHud: () -> Unit = {},
    private val onStateChanged: (ControllerState) -> Unit
) {
    private val state = ControllerState()
    private var dpadAxisButtons = 0
    private var dpadKeyButtons = 0
    private var hudComboActive = false
    private var nextTouchId = 0
    private var activeTouchPointerId = -1

    fun isGamepadSource(source: Int): Boolean =
        (source and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD ||
            (source and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK

    private fun isSonyControllerDevice(device: InputDevice?): Boolean {
        if (device == null) return false
        if (device.vendorId == SONY_VENDOR_ID) return true
        val n = device.name.lowercase()
        return n.contains("dualsense") || n.contains("wireless controller") || n.contains("playstation")
    }

    fun onKeyEvent(event: KeyEvent): Boolean {
        val dev = event.device ?: return false
        val sony = isSonyControllerDevice(dev)
        if (!isGamepadSource(event.source) && !sony) {
            return false
        }
        // Never intercept Quest OS system navigation keys
        if (event.keyCode == KeyEvent.KEYCODE_HOME || event.keyCode == KeyEvent.KEYCODE_MENU) {
            return false
        }
        if (event.action != KeyEvent.ACTION_DOWN && event.action != KeyEvent.ACTION_UP) {
            return false
        }
        val pressed = event.action == KeyEvent.ACTION_DOWN

        // DualSense Linux hid-playstation touchpad click often arrives as BTN_LEFT (scanCode 272) or BUTTON_1/14/ASSIST
        if (sony && (event.scanCode == SCAN_BTN_LEFT || event.keyCode == KeyEvent.KEYCODE_ASSIST ||
                event.keyCode == KeyEvent.KEYCODE_BUTTON_14 || event.keyCode == KeyEvent.KEYCODE_BUTTON_13)
        ) {
            setTouchpadClick(pressed)
            return true
        }

        val bit = mapKeyCodeToButtonBit(event.keyCode)
        if (bit == 0) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_BUTTON_L2 -> {
                    state.l2 = if (pressed) 255 else 0
                    emit()
                    return true
                }
                KeyEvent.KEYCODE_BUTTON_R2 -> {
                    state.r2 = if (pressed) 255 else 0
                    emit()
                    return true
                }
                else -> return false
            }
        }

        if (bit == ControllerState.BTN_TOUCHPAD) {
            setTouchpadClick(pressed)
            return true
        }

        if (isDpadBit(bit)) {
            dpadKeyButtons = if (pressed) (dpadKeyButtons or bit) else (dpadKeyButtons and bit.inv())
            syncDpad()
        } else {
            state.buttons = if (pressed) (state.buttons or bit) else (state.buttons and bit.inv())
        }

        // L1 + R1 + Options toggles the Quest HUD directly from DualSense
        val comboMask = ControllerState.BTN_L1 or ControllerState.BTN_R1 or ControllerState.BTN_OPTIONS
        val comboNow = (state.buttons and comboMask) == comboMask
        if (comboNow && !hudComboActive) {
            hudComboActive = true
            onToggleHud()
        } else if (!comboNow) {
            hudComboActive = false
        }

        emit()
        return true
    }

    /**
     * Captures DualSense touchpad click and finger touch events (reported by Android 12+ as
     * SOURCE_TOUCHPAD or SOURCE_MOUSE on the Sony Wireless Controller Touchpad sub-device).
     */
    fun onTouchpadEvent(event: MotionEvent): Boolean {
        val dev = event.device ?: return false
        if (!isSonyControllerDevice(dev)) return false
        val isTouchpadOrMouse = (event.source and InputDevice.SOURCE_TOUCHPAD) == InputDevice.SOURCE_TOUCHPAD ||
            (event.source and InputDevice.SOURCE_MOUSE) == InputDevice.SOURCE_MOUSE
        if (!isTouchpadOrMouse) return false

        // Map touchpad coordinates if device exposes X/Y ranges
        val xRange = dev.getMotionRange(MotionEvent.AXIS_X)
        val yRange = dev.getMotionRange(MotionEvent.AXIS_Y)
        val tx = if (xRange != null && xRange.range > 1f) {
            (((event.x - xRange.min) / xRange.range) * 1920f).toInt().coerceIn(0, 1920)
        } else {
            960
        }
        val ty = if (yRange != null && yRange.range > 1f) {
            (((event.y - yRange.min) / yRange.range) * 942f).toInt().coerceIn(0, 942)
        } else {
            471
        }

        val primaryDown = (event.buttonState and MotionEvent.BUTTON_PRIMARY) != 0
        when (event.actionMasked) {
            MotionEvent.ACTION_BUTTON_PRESS -> {
                setTouchpadClick(true, tx, ty)
                return true
            }
            MotionEvent.ACTION_BUTTON_RELEASE -> {
                setTouchpadClick(false, tx, ty)
                return true
            }
            MotionEvent.ACTION_DOWN -> {
                if (activeTouchPointerId < 0) {
                    activeTouchPointerId = nextTouchId
                    nextTouchId = (nextTouchId + 1) and 0x7f
                }
                state.touchId = activeTouchPointerId
                state.touchX = tx
                state.touchY = ty
                if (primaryDown) {
                    state.buttons = state.buttons or ControllerState.BTN_TOUCHPAD
                }
                emit()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (activeTouchPointerId >= 0) {
                    state.touchId = activeTouchPointerId
                    state.touchX = tx
                    state.touchY = ty
                }
                if (primaryDown) {
                    state.buttons = state.buttons or ControllerState.BTN_TOUCHPAD
                } else {
                    state.buttons = state.buttons and ControllerState.BTN_TOUCHPAD.inv()
                }
                emit()
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                state.buttons = state.buttons and ControllerState.BTN_TOUCHPAD.inv()
                state.touchId = -1
                activeTouchPointerId = -1
                emit()
                return true
            }
        }
        return false
    }

    fun onMotionEvent(event: MotionEvent): Boolean {
        if (onTouchpadEvent(event)) return true
        if ((event.source and InputDevice.SOURCE_JOYSTICK) != InputDevice.SOURCE_JOYSTICK) {
            return false
        }
        if (event.action != MotionEvent.ACTION_MOVE) return false

        val lx = floatToShort(applyDeadzone(event.getAxisValue(MotionEvent.AXIS_X)))
        val ly = floatToShort(applyDeadzone(event.getAxisValue(MotionEvent.AXIS_Y)))
        val rx = floatToShort(applyDeadzone(event.getAxisValue(MotionEvent.AXIS_Z)))
        val ry = floatToShort(applyDeadzone(event.getAxisValue(MotionEvent.AXIS_RZ)))

        val l2Raw = maxOf(
            event.getAxisValue(MotionEvent.AXIS_LTRIGGER),
            event.getAxisValue(MotionEvent.AXIS_BRAKE)
        ).coerceIn(0f, 1f)
        val r2Raw = maxOf(
            event.getAxisValue(MotionEvent.AXIS_RTRIGGER),
            event.getAxisValue(MotionEvent.AXIS_GAS)
        ).coerceIn(0f, 1f)
        val l2Val = (l2Raw * 255f).toInt().coerceIn(0, 255)
        val r2Val = (r2Raw * 255f).toInt().coerceIn(0, 255)

        val hatX = event.getAxisValue(MotionEvent.AXIS_HAT_X)
        val hatY = event.getAxisValue(MotionEvent.AXIS_HAT_Y)
        var dpad = 0
        if (hatX < -0.5f) dpad = dpad or ControllerState.BTN_DPAD_LEFT
        if (hatX > 0.5f) dpad = dpad or ControllerState.BTN_DPAD_RIGHT
        if (hatY < -0.5f) dpad = dpad or ControllerState.BTN_DPAD_UP
        if (hatY > 0.5f) dpad = dpad or ControllerState.BTN_DPAD_DOWN

        val changed = lx != state.leftX || ly != state.leftY ||
            rx != state.rightX || ry != state.rightY ||
            l2Val != state.l2 || r2Val != state.r2 ||
            dpad != dpadAxisButtons

        if (changed) {
            state.leftX = lx
            state.leftY = ly
            state.rightX = rx
            state.rightY = ry
            state.l2 = l2Val
            state.r2 = r2Val
            dpadAxisButtons = dpad
            syncDpad()
            emit()
        }
        return true
    }

    /**
     * Press/release the PS5 touchpad click along with a finger touch contact so every PS5 game
     * (including games checking active touchpad touch count for map/inventory) registers it reliably.
     */
    fun setTouchpadClick(pressed: Boolean, x: Int = 960, y: Int = 471) {
        if (pressed) {
            if (activeTouchPointerId < 0) {
                activeTouchPointerId = nextTouchId
                nextTouchId = (nextTouchId + 1) and 0x7f
            }
            state.touchId = activeTouchPointerId
            state.touchX = x
            state.touchY = y
            state.buttons = state.buttons or ControllerState.BTN_TOUCHPAD
        } else {
            state.buttons = state.buttons and ControllerState.BTN_TOUCHPAD.inv()
            state.touchId = -1
            activeTouchPointerId = -1
        }
        emit()
    }

    fun pulseTouchpadClick() {
        setTouchpadClick(true)
        Thread {
            Thread.sleep(100)
            setTouchpadClick(false)
        }.start()
    }

    fun pulsePsButton() {
        state.buttons = state.buttons or ControllerState.BTN_PS
        emit()
        Thread {
            Thread.sleep(120)
            state.buttons = state.buttons and ControllerState.BTN_PS.inv()
            emit()
        }.start()
    }

    fun reset() {
        state.buttons = 0
        state.l2 = 0
        state.r2 = 0
        state.leftX = 0
        state.leftY = 0
        state.rightX = 0
        state.rightY = 0
        state.touchId = -1
        activeTouchPointerId = -1
        dpadAxisButtons = 0
        dpadKeyButtons = 0
        emit()
    }

    private fun syncDpad() {
        val dpadMask = ControllerState.BTN_DPAD_UP or ControllerState.BTN_DPAD_DOWN or
            ControllerState.BTN_DPAD_LEFT or ControllerState.BTN_DPAD_RIGHT
        state.buttons = (state.buttons and dpadMask.inv()) or dpadAxisButtons or dpadKeyButtons
    }

    private fun isDpadBit(bit: Int): Boolean =
        bit == ControllerState.BTN_DPAD_UP ||
            bit == ControllerState.BTN_DPAD_DOWN ||
            bit == ControllerState.BTN_DPAD_LEFT ||
            bit == ControllerState.BTN_DPAD_RIGHT

    private fun mapKeyCodeToButtonBit(keyCode: Int): Int = when (keyCode) {
        KeyEvent.KEYCODE_BUTTON_A -> ControllerState.BTN_CROSS
        KeyEvent.KEYCODE_BUTTON_B -> ControllerState.BTN_CIRCLE
        KeyEvent.KEYCODE_BUTTON_X -> ControllerState.BTN_SQUARE
        KeyEvent.KEYCODE_BUTTON_Y -> ControllerState.BTN_TRIANGLE
        KeyEvent.KEYCODE_DPAD_UP -> ControllerState.BTN_DPAD_UP
        KeyEvent.KEYCODE_DPAD_DOWN -> ControllerState.BTN_DPAD_DOWN
        KeyEvent.KEYCODE_DPAD_LEFT -> ControllerState.BTN_DPAD_LEFT
        KeyEvent.KEYCODE_DPAD_RIGHT -> ControllerState.BTN_DPAD_RIGHT
        KeyEvent.KEYCODE_BUTTON_L1 -> ControllerState.BTN_L1
        KeyEvent.KEYCODE_BUTTON_R1 -> ControllerState.BTN_R1
        KeyEvent.KEYCODE_BUTTON_THUMBL -> ControllerState.BTN_L3
        KeyEvent.KEYCODE_BUTTON_THUMBR -> ControllerState.BTN_R3
        KeyEvent.KEYCODE_BUTTON_START -> ControllerState.BTN_OPTIONS
        KeyEvent.KEYCODE_BUTTON_SELECT -> ControllerState.BTN_SHARE
        KeyEvent.KEYCODE_BUTTON_MODE -> ControllerState.BTN_PS
        KeyEvent.KEYCODE_BUTTON_1 -> ControllerState.BTN_TOUCHPAD
        else -> 0
    }

    private fun applyDeadzone(v: Float): Float =
        if (abs(v) < deadzone) 0f else v.coerceIn(-1f, 1f)

    private fun floatToShort(v: Float): Short =
        (v * 32767f).toInt().coerceIn(-32768, 32767).toShort()

    private fun emit() {
        onStateChanged(state.copyState())
    }

    companion object {
        private const val SONY_VENDOR_ID = 0x054c
        private const val SCAN_BTN_LEFT = 272
    }
}
