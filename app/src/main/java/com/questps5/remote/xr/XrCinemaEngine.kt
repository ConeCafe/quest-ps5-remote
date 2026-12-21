package com.questps5.remote.xr

import android.app.Activity
import android.view.Surface
import com.questps5.remote.protocol.ControllerState
import kotlin.math.abs

/**
 * JNI bridge to the native C++ OpenXR 3D Cinema + Passthrough + Touch Plus engine.
 */
class XrCinemaEngine {

    interface Callback {
        fun onXrSurfacesReady(videoSurface: Surface, hudSurface: Surface)
        fun onXrTouchInput(
            packedMask: Int,
            leftStickX: Float,
            leftStickY: Float,
            rightStickX: Float,
            rightStickY: Float,
            leftGripDown: Boolean,
            rightGripDown: Boolean,
            pointerU: Float,
            pointerV: Float,
            pointerTrigger: Boolean
        )
        fun onXrError(message: String)
        fun onXrSessionEnded()
    }

    fun start(activity: Activity, callback: Callback): Boolean = nativeStart(activity, callback)
    fun stop() = nativeStop()

    fun setCinemaState(
        videoActive: Boolean,
        hudVisible: Boolean,
        screenWidth: Float,
        screenDistance: Float,
        screenCurvature: Float,
        passthroughOpacity: Float
    ) = nativeSetCinemaState(videoActive, hudVisible, screenWidth, screenDistance, screenCurvature, passthroughOpacity)

    fun recenter() = nativeRecenter()

    fun setStereoHaptics(leftAmp: Float, rightAmp: Float, freqHz: Float) =
        nativeSetStereoHaptics(leftAmp, rightAmp, freqHz)

    private external fun nativeStart(activity: Activity, callback: Callback): Boolean
    private external fun nativeStop()
    private external fun nativeSetCinemaState(
        videoActive: Boolean,
        hudVisible: Boolean,
        screenWidth: Float,
        screenDistance: Float,
        screenCurvature: Float,
        passthroughOpacity: Float
    )
    private external fun nativeRecenter()
    private external fun nativeSetStereoHaptics(leftAmp: Float, rightAmp: Float, freqHz: Float)

    companion object {
        init {
            System.loadLibrary("quest_ps5_xr")
        }
    }
}

/**
 * Translates Quest 3 Touch Plus OpenXR inputs into PS5 DualSense [ControllerState],
 * plus cinema chord shortcuts (Left Grip + Right Grip + Sticks/Buttons).
 */
class QuestTouchToPs5Mapper(
    private val deadzone: Float = 0.10f,
    private val onAdjustCinema: (deltaSize: Float, deltaCurve: Float, deltaPassthrough: Float) -> Unit,
    private val onRecenter: () -> Unit,
    private val onToggleHud: () -> Unit,
    private val onPsButton: () -> Unit,
    private val onDisconnect: () -> Unit,
    private val onStateChanged: (ControllerState) -> Unit
) {
    private val state = ControllerState()
    private var prevState = ControllerState()
    private var menuDownMs = 0L
    private var menuWasDown = false
    private var menuLongFired = false
    private var menuUsedAsDpad = false
    private var nextTouchId = 0
    private var activeTouchId = -1
    private var prevChordMenu = false
    private var prevChordA = false
    private var prevChordB = false
    private var prevChordX = false
    private var prevChordY = false

    fun update(
        packedMask: Int,
        lsX: Float,
        lsY: Float,
        rsX: Float,
        rsY: Float,
        leftGripDown: Boolean,
        rightGripDown: Boolean,
        suppressGameplay: Boolean
    ) {
        val btnA = (packedMask and (1 shl 0)) != 0
        val btnB = (packedMask and (1 shl 1)) != 0
        val btnX = (packedMask and (1 shl 2)) != 0
        val btnY = (packedMask and (1 shl 3)) != 0
        val btnMenu = (packedMask and (1 shl 4)) != 0
        val l3 = (packedMask and (1 shl 5)) != 0
        val r3 = (packedMask and (1 shl 6)) != 0
        val l2 = (packedMask ushr 16) and 0xff
        val r2 = (packedMask ushr 24) and 0xff

        // Cinema shortcut: Left Grip + Right Grip + Menu toggles the 3D Cinema HUD immediately
        if (leftGripDown && rightGripDown && btnMenu) {
            if (!prevChordMenu) {
                prevChordMenu = true
                onToggleHud()
            }
            return
        }
        prevChordMenu = false

        // While HUD is open, holding both grips allows smooth stick adjustments for size/curve/passthrough
        if (leftGripDown && rightGripDown && suppressGameplay) {
            val dSize = applyDz(lsY) * -0.025f
            val dCurve = applyDz(lsX) * 0.015f
            val dPt = applyDz(rsY) * -0.015f
            if (dSize != 0f || dCurve != 0f || dPt != 0f) {
                onAdjustCinema(dSize, dCurve, dPt)
            }
            if (btnA && !prevChordA) onRecenter()
            if (btnB && !prevChordB) onPsButton()
            if (btnX && !prevChordX) onToggleHud()
            if (btnY && !prevChordY) onDisconnect()
            prevChordA = btnA; prevChordB = btnB; prevChordX = btnX; prevChordY = btnY
            return
        }
        prevChordA = false; prevChordB = false; prevChordX = false; prevChordY = false

        if (suppressGameplay) return

        var buttons = 0
        if (btnA) buttons = buttons or ControllerState.BTN_CROSS
        if (btnB) buttons = buttons or ControllerState.BTN_CIRCLE
        if (btnX) buttons = buttons or ControllerState.BTN_SQUARE
        if (btnY) buttons = buttons or ControllerState.BTN_TRIANGLE
        if (leftGripDown) buttons = buttons or ControllerState.BTN_L1
        if (rightGripDown) buttons = buttons or ControllerState.BTN_R1
        if (l3) buttons = buttons or ControllerState.BTN_L3
        if (r3) buttons = buttons or ControllerState.BTN_R3

        // Left Menu (≡) button:
        //  - Hold Menu + move Left or Right Stick = D-Pad (Cruceta ↑↓←→)
        //  - Short tap Menu (without moving stick) = Touchpad Click (Map/Inventory)
        //  - Hold Menu >= 400ms (without moving stick) = Options
        //  - Left Grip + Right Grip + Menu = Toggle 3D Cinema HUD (handled above)
        val now = System.currentTimeMillis()
        var lxOut = lsX
        var lyOut = lsY
        var rxOut = rsX
        var ryOut = rsY
        if (btnMenu) {
            if (!menuWasDown) {
                menuWasDown = true
                menuDownMs = now
                menuLongFired = false
                menuUsedAsDpad = false
            }
            val stickMoved = abs(lsX) > 0.50f || abs(lsY) > 0.50f || abs(rsX) > 0.50f || abs(rsY) > 0.50f
            if (stickMoved) {
                menuUsedAsDpad = true
                val dx = if (abs(lsX) >= abs(rsX)) lsX else rsX
                val dy = if (abs(lsY) >= abs(rsY)) lsY else rsY
                if (dx < -0.50f) buttons = buttons or ControllerState.BTN_DPAD_LEFT
                if (dx > 0.50f) buttons = buttons or ControllerState.BTN_DPAD_RIGHT
                if (dy < -0.50f) buttons = buttons or ControllerState.BTN_DPAD_UP
                if (dy > 0.50f) buttons = buttons or ControllerState.BTN_DPAD_DOWN
                lxOut = 0f; lyOut = 0f; rxOut = 0f; ryOut = 0f
            } else if (!menuUsedAsDpad && now - menuDownMs >= 400L) {
                menuLongFired = true
                buttons = buttons or ControllerState.BTN_OPTIONS
            }
        } else if (menuWasDown) {
            menuWasDown = false
            val tapTouchpad = !menuLongFired && !menuUsedAsDpad
            menuUsedAsDpad = false
            if (tapTouchpad) {
                // Trigger a crisp 95ms Touchpad Click pulse (with center touch contact)
                pulseTouchpad()
                return
            }
        }

        state.buttons = buttons
        state.l2 = l2
        state.r2 = r2
        state.leftX = toShort(applyDz(lxOut))
        state.leftY = toShort(applyDz(lyOut))
        state.rightX = toShort(applyDz(rxOut))
        state.rightY = toShort(applyDz(ryOut))
        if (activeTouchId < 0) {
            state.touchId = -1
        }

        if (state != prevState) {
            prevState = state.copyState()
            onStateChanged(prevState)
        }
    }

    private fun pulseTouchpad() {
        val tid = nextTouchId
        nextTouchId = (nextTouchId + 1) and 0x7f
        activeTouchId = tid
        val down = state.copyState().apply {
            buttons = buttons or ControllerState.BTN_TOUCHPAD
            touchId = tid
            touchX = 960
            touchY = 471
        }
        onStateChanged(down)
        Thread {
            Thread.sleep(95)
            activeTouchId = -1
            val up = state.copyState().apply {
                buttons = buttons and ControllerState.BTN_TOUCHPAD.inv()
                touchId = -1
            }
            prevState = up
            onStateChanged(up)
        }.start()
    }

    private fun applyDz(v: Float): Float = if (abs(v) < deadzone) 0f else v.coerceIn(-1f, 1f)
    private fun toShort(v: Float): Short = (v * 32767f).toInt().coerceIn(-32768, 32767).toShort()
}
