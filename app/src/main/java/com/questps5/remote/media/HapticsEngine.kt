package com.questps5.remote.media

import android.os.Build
import android.os.CombinedVibration
import android.os.VibrationEffect
import android.view.InputDevice
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Clean stereo rumble engine for Bluetooth DualSense and Meta Quest 3 Touch Plus.
 * Driven strictly by PS5 DATA_TYPE_RUMBLE packets with a 300ms watchdog auto-stop
 * so controllers can never get stuck vibrating.
 */
class HapticsEngine(
    private val onStereoHaptics: (leftAmp: Float, rightAmp: Float, frequencyHz: Float) -> Unit = { _, _, _ -> }
) {
    private val running = AtomicBoolean(false)
    private var watchdog: Thread? = null

    @Volatile var enabled: Boolean = true
        set(value) {
            field = value
            if (!value) {
                rumbleLeft = 0f
                rumbleRight = 0f
                dispatchStereo(0f, 0f, 0f, force = true)
            }
        }

    @Volatile private var rumbleLeft = 0f
    @Volatile private var rumbleRight = 0f
    @Volatile private var lastRumbleMs = 0L
    @Volatile private var lastGamepadRumbleMs = 0L

    fun start() {
        if (!running.compareAndSet(false, true)) return
        rumbleLeft = 0f
        rumbleRight = 0f
        dispatchStereo(0f, 0f, 0f, force = true)
        watchdog = Thread({ watchdogLoop() }, "PS5-Haptics").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        running.set(false)
        watchdog?.interrupt()
        watchdog = null
        rumbleLeft = 0f
        rumbleRight = 0f
        dispatchStereo(0f, 0f, 0f, force = true)
    }

    /**
     * Called on Takion DATA_TYPE_RUMBLE (left=strong low-freq, right=weak high-freq, 0..255).
     */
    fun onRumble(left: Int, right: Int) {
        if (!running.get() || !enabled) return
        val l = ((left and 0xff) / 255f).let { if (it < 0.05f) 0f else it }
        val r = ((right and 0xff) / 255f).let { if (it < 0.05f) 0f else it }
        rumbleLeft = l
        rumbleRight = r
        lastRumbleMs = System.currentTimeMillis()
        dispatchStereo(l, r, 160f, force = (l == 0f && r == 0f))
    }

    /**
     * Reserved for raw 3 kHz PS5 HD haptics packets (ignored for rumble motors to avoid noise buzz).
     */
    fun onHdHapticsOpus(@Suppress("UNUSED_PARAMETER") payload: ByteArray) {
        // PS5 0x02 haptics packets are 3 kHz raw voice-coil waveforms, not Opus.
        // Do not feed into motor rumble to prevent continuous buzzing.
    }

    private fun watchdogLoop() {
        try {
            while (running.get()) {
                Thread.sleep(60)
                if ((rumbleLeft > 0f || rumbleRight > 0f) &&
                    System.currentTimeMillis() - lastRumbleMs > 300L
                ) {
                    rumbleLeft = 0f
                    rumbleRight = 0f
                    dispatchStereo(0f, 0f, 0f, force = true)
                }
            }
        } catch (_: InterruptedException) {
            // Stopped cleanly
        }
    }

    private fun dispatchStereo(left: Float, right: Float, freqHz: Float, force: Boolean) {
        onStereoHaptics(left, right, freqHz)

        val now = System.currentTimeMillis()
        if (!force && now - lastGamepadRumbleMs < 25L && (left > 0f || right > 0f)) return
        lastGamepadRumbleMs = now

        vibrateBluetoothGamepad(left, right)
    }

    private fun vibrateBluetoothGamepad(left: Float, right: Float) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        val ids = InputDevice.getDeviceIds()
        for (id in ids) {
            val dev = InputDevice.getDevice(id) ?: continue
            val isGamepad = (dev.sources and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD ||
                (dev.sources and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK
            if (!isGamepad) continue

            val vm = dev.vibratorManager
            val vibIds = vm.vibratorIds
            if (vibIds.isEmpty()) continue

            if (left <= 0.01f && right <= 0.01f) {
                runCatching { vm.cancel() }
                continue
            }

            val ampL = (left * 255f).toInt().coerceIn(1, 255)
            val ampR = (right * 255f).toInt().coerceIn(1, 255)
            runCatching {
                val builder = CombinedVibration.startParallel()
                if (vibIds.size >= 2) {
                    builder.addVibrator(vibIds[0], VibrationEffect.createOneShot(120L, ampL))
                    builder.addVibrator(vibIds[1], VibrationEffect.createOneShot(120L, ampR))
                } else {
                    builder.addVibrator(vibIds[0], VibrationEffect.createOneShot(120L, maxOf(ampL, ampR)))
                }
                vm.vibrate(builder.combine())
            }
        }
    }
}
