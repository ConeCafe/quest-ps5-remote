package com.questps5.remote.protocol

import java.util.ArrayDeque
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * DualSense controller state and PS5 Takion v12 feedback state/history encoders.
 */
data class ControllerState(
    var buttons: Int = 0,
    var l2: Int = 0,          // 0..255
    var r2: Int = 0,          // 0..255
    var leftX: Short = 0,     // -32768..32767
    var leftY: Short = 0,
    var rightX: Short = 0,
    var rightY: Short = 0,
    var gyroX: Float = 0f,
    var gyroY: Float = 0f,
    var gyroZ: Float = 0f,
    var accelX: Float = 0f,
    var accelY: Float = 1f,
    var accelZ: Float = 0f,
    var orientX: Float = 0f,
    var orientY: Float = 0f,
    var orientZ: Float = 0f,
    var orientW: Float = 1f,
    var touchId: Int = -1,      // -1 = finger up, 0..127 = active touch pointer id
    var touchX: Int = 960,      // 0..1920
    var touchY: Int = 471       // 0..942
) {
    fun copyState(): ControllerState = copy()

    companion object {
        const val BTN_CROSS = 1 shl 0
        const val BTN_CIRCLE = 1 shl 1
        const val BTN_SQUARE = 1 shl 2
        const val BTN_TRIANGLE = 1 shl 3
        const val BTN_DPAD_LEFT = 1 shl 4
        const val BTN_DPAD_RIGHT = 1 shl 5
        const val BTN_DPAD_UP = 1 shl 6
        const val BTN_DPAD_DOWN = 1 shl 7
        const val BTN_L1 = 1 shl 8
        const val BTN_R1 = 1 shl 9
        const val BTN_L3 = 1 shl 10
        const val BTN_R3 = 1 shl 11
        const val BTN_OPTIONS = 1 shl 12
        const val BTN_SHARE = 1 shl 13
        const val BTN_TOUCHPAD = 1 shl 14
        const val BTN_PS = 1 shl 15
        const val ANALOG_L2 = 1 shl 16
        const val ANALOG_R2 = 1 shl 17
    }
}

object FeedbackCodec {
    const val STATE_V12_SIZE = 0x1c
    private const val GYRO_MIN = -30.0f
    private const val GYRO_MAX = 30.0f
    private const val ACCEL_MIN = -5.0f
    private const val ACCEL_MAX = 5.0f
    private val SQRT1_2 = (1.0 / sqrt(2.0)).toFloat()

    /**
     * Encodes PS5 Takion v12 feedback state payload (28 bytes).
     */
    fun encodeStateV12(state: ControllerState): ByteArray {
        val buf = ByteArray(STATE_V12_SIZE)
        buf[0x0] = 0xa0.toByte()
        putU16Le(buf, 0x1, scaleFloat(state.gyroX, GYRO_MIN, GYRO_MAX))
        putU16Le(buf, 0x3, scaleFloat(state.gyroY, GYRO_MIN, GYRO_MAX))
        putU16Le(buf, 0x5, scaleFloat(state.gyroZ, GYRO_MIN, GYRO_MAX))
        putU16Le(buf, 0x7, scaleFloat(state.accelX, ACCEL_MIN, ACCEL_MAX))
        putU16Le(buf, 0x9, scaleFloat(state.accelY, ACCEL_MIN, ACCEL_MAX))
        putU16Le(buf, 0xb, scaleFloat(state.accelZ, ACCEL_MIN, ACCEL_MAX))

        val qc = compressQuaternion(state.orientX, state.orientY, state.orientZ, state.orientW)
        buf[0xd] = (qc and 0xff).toByte()
        buf[0xe] = ((qc ushr 8) and 0xff).toByte()
        buf[0xf] = ((qc ushr 16) and 0xff).toByte()
        buf[0x10] = ((qc ushr 24) and 0xff).toByte()

        putU16Be(buf, 0x11, state.leftX.toInt() and 0xffff)
        putU16Be(buf, 0x13, state.leftY.toInt() and 0xffff)
        putU16Be(buf, 0x15, state.rightX.toInt() and 0xffff)
        putU16Be(buf, 0x17, state.rightY.toInt() and 0xffff)

        // v12 extension bytes
        buf[0x19] = 0x00
        buf[0x1a] = 0x00
        buf[0x1b] = 0x01
        return buf
    }

    /**
     * Encodes a single button or analog trigger history event (2 or 3 bytes).
     */
    fun encodeButtonEvent(buttonBit: Int, value: Int): ByteArray? {
        val v = value and 0xff
        val pressed = v != 0
        return when (buttonBit) {
            ControllerState.BTN_CROSS -> byteArrayOf(0x80.toByte(), 0x88.toByte(), v.toByte())
            ControllerState.BTN_CIRCLE -> byteArrayOf(0x80.toByte(), 0x89.toByte(), v.toByte())
            ControllerState.BTN_SQUARE -> byteArrayOf(0x80.toByte(), 0x8a.toByte(), v.toByte())
            ControllerState.BTN_TRIANGLE -> byteArrayOf(0x80.toByte(), 0x8b.toByte(), v.toByte())
            ControllerState.BTN_DPAD_UP -> byteArrayOf(0x80.toByte(), 0x80.toByte(), v.toByte())
            ControllerState.BTN_DPAD_DOWN -> byteArrayOf(0x80.toByte(), 0x81.toByte(), v.toByte())
            ControllerState.BTN_DPAD_LEFT -> byteArrayOf(0x80.toByte(), 0x82.toByte(), v.toByte())
            ControllerState.BTN_DPAD_RIGHT -> byteArrayOf(0x80.toByte(), 0x83.toByte(), v.toByte())
            ControllerState.BTN_L1 -> byteArrayOf(0x80.toByte(), 0x84.toByte(), v.toByte())
            ControllerState.BTN_R1 -> byteArrayOf(0x80.toByte(), 0x85.toByte(), v.toByte())
            ControllerState.ANALOG_L2 -> byteArrayOf(0x80.toByte(), 0x86.toByte(), v.toByte())
            ControllerState.ANALOG_R2 -> byteArrayOf(0x80.toByte(), 0x87.toByte(), v.toByte())
            ControllerState.BTN_L3 -> byteArrayOf(0x80.toByte(), (if (pressed) 0xaf else 0x8f).toByte())
            ControllerState.BTN_R3 -> byteArrayOf(0x80.toByte(), (if (pressed) 0xb0 else 0x90).toByte())
            ControllerState.BTN_OPTIONS -> byteArrayOf(0x80.toByte(), (if (pressed) 0xac else 0x8c).toByte())
            ControllerState.BTN_SHARE -> byteArrayOf(0x80.toByte(), (if (pressed) 0xad else 0x8d).toByte())
            ControllerState.BTN_TOUCHPAD -> byteArrayOf(0x80.toByte(), (if (pressed) 0xb1 else 0x91).toByte())
            ControllerState.BTN_PS -> byteArrayOf(0x80.toByte(), (if (pressed) 0xae else 0x8e).toByte())
            else -> null
        }
    }

    /**
     * Encodes a 5-byte DualSense touchpad contact event (pointerId 0..127, x 0..1920, y 0..942).
     */
    fun encodeTouchpadEvent(down: Boolean, pointerId: Int, x: Int, y: Int): ByteArray {
        val cx = x.coerceIn(0, 1920)
        val cy = y.coerceIn(0, 942)
        return byteArrayOf(
            (if (down) 0xd0 else 0xc0).toByte(),
            (pointerId and 0x7f).toByte(),
            ((cx ushr 4) and 0xff).toByte(),
            ((((cx and 0x0f) shl 4) or ((cy ushr 8) and 0x0f)) and 0xff).toByte(),
            (cy and 0xff).toByte()
        )
    }

    private fun scaleFloat(value: Float, min: Float, max: Float): Int {
        val clamped = value.coerceIn(min, max)
        return (65535.0f * (clamped - min) / (max - min)).toInt() and 0xffff
    }

    private fun compressQuaternion(x: Float, y: Float, z: Float, w: Float): Int {
        val q = floatArrayOf(x, y, z, w)
        var largest = 0
        for (i in 1..3) {
            if (abs(q[i]) > abs(q[largest])) largest = i
        }
        var r = (if (q[largest] < 0f) 1 else 0) or (largest shl 1)
        for (i in 0..2) {
            val qi = if (i < largest) i else i + 1
            var v = q[qi].coerceIn(-SQRT1_2, SQRT1_2)
            v = (v + SQRT1_2) * (0x1ff.toFloat() / (2.0f * SQRT1_2))
            r = r or ((v.toInt() and 0x1ff) shl (3 + i * 9))
        }
        return r
    }

    private fun putU16Le(buf: ByteArray, off: Int, v: Int) {
        buf[off] = (v and 0xff).toByte()
        buf[off + 1] = ((v ushr 8) and 0xff).toByte()
    }

    private fun putU16Be(buf: ByteArray, off: Int, v: Int) {
        buf[off] = ((v ushr 8) and 0xff).toByte()
        buf[off + 1] = (v and 0xff).toByte()
    }
}

/**
 * Maintains the recent DualSense history ring buffer and produces per-event history packets
 * so PS5 applies every button press/release reliably even with UDP loss.
 */
class FeedbackSender(
    private val sendState: (seqNum: Int, payload: ByteArray) -> Unit,
    private val sendHistory: (seqNum: Int, eventCount: Int, payload: ByteArray) -> Unit
) {
    private val lock = Object()
    private var currentState = ControllerState()
    private var lastSentState = ControllerState()
    private var historyPrevState = ControllerState()
    private var stateSeqNum = 0
    private var historySeqNum = 0
    private val recentEvents = ArrayDeque<ByteArray>()
    private val pendingHistoryPackets = ArrayDeque<HistoryPacket>()
    private var lastHistoryPacket: HistoryPacket? = null
    private var lastHistorySentMs = 0L
    private var tailResendIndex = TAIL_RESEND_MS.size
    private var stateDirty = false
    @Volatile private var running = false
    private var thread: Thread? = null

    private data class HistoryPacket(val seqNum: Int, val eventCount: Int, val payload: ByteArray)

    fun start() {
        if (running) return
        running = true
        thread = Thread({ loop() }, "PS5-FeedbackSender").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        running = false
        synchronized(lock) { lock.notifyAll() }
        thread?.interrupt()
    }

    fun updateState(newState: ControllerState) {
        synchronized(lock) {
            if (newState == currentState) return
            currentState = newState.copyState()
            recordHistoryDiffLocked(historyPrevState, currentState)
            historyPrevState = currentState.copyState()
            stateDirty = true
            lock.notifyAll()
        }
    }

    private fun recordHistoryDiffLocked(prev: ControllerState, now: ControllerState) {
        // 1. Button releases first (touchpad click must release before finger lifts)
        for (i in 0 until 16) {
            val bit = 1 shl i
            if ((prev.buttons and bit) != 0 && (now.buttons and bit) == 0) {
                FeedbackCodec.encodeButtonEvent(bit, 0)?.let { pushEventLocked(it) }
            }
        }
        // 2. Touchpad finger state changes
        if (prev.touchId != now.touchId && prev.touchId >= 0) {
            pushEventLocked(FeedbackCodec.encodeTouchpadEvent(false, prev.touchId, prev.touchX, prev.touchY))
        } else if (now.touchId >= 0 && (prev.touchId != now.touchId || prev.touchX != now.touchX || prev.touchY != now.touchY)) {
            pushEventLocked(FeedbackCodec.encodeTouchpadEvent(true, now.touchId, now.touchX, now.touchY))
        }
        // 3. Button presses
        for (i in 0 until 16) {
            val bit = 1 shl i
            if ((prev.buttons and bit) == 0 && (now.buttons and bit) != 0) {
                FeedbackCodec.encodeButtonEvent(bit, 0xff)?.let { pushEventLocked(it) }
            }
        }
        // 4. Analog L2/R2
        if (prev.l2 != now.l2) {
            FeedbackCodec.encodeButtonEvent(ControllerState.ANALOG_L2, now.l2)?.let { pushEventLocked(it) }
        }
        if (prev.r2 != now.r2) {
            FeedbackCodec.encodeButtonEvent(ControllerState.ANALOG_R2, now.r2)?.let { pushEventLocked(it) }
        }
    }

    private fun pushEventLocked(ev: ByteArray) {
        recentEvents.addFirst(ev)
        while (recentEvents.size > MAX_HISTORY_EVENTS) recentEvents.removeLast()

        val seq = historySeqNum and 0xffff
        historySeqNum = (historySeqNum + 1) and 0xffff

        val totalSize = recentEvents.sumOf { it.size }
        val payload = ByteArray(totalSize)
        var off = 0
        for (e in recentEvents) {
            System.arraycopy(e, 0, payload, off, e.size)
            off += e.size
        }
        if (pendingHistoryPackets.size >= 32) pendingHistoryPackets.removeFirst()
        pendingHistoryPackets.addLast(HistoryPacket(seq, recentEvents.size, payload))

        while (recentEvents.size > RESEND_EVENT_COUNT) recentEvents.removeLast()
    }

    private fun loop() {
        var lastStateSentMs = 0L
        while (running) {
            var toSendState: ControllerState? = null
            var toSendHistory: HistoryPacket? = null

            synchronized(lock) {
                val now = System.currentTimeMillis()

                if (pendingHistoryPackets.isNotEmpty()) {
                    toSendHistory = pendingHistoryPackets.removeFirst()
                    lastHistoryPacket = toSendHistory
                    lastHistorySentMs = now
                    tailResendIndex = 0
                } else if (tailResendIndex < TAIL_RESEND_MS.size && lastHistoryPacket != null) {
                    val elapsed = now - lastHistorySentMs
                    if (elapsed >= TAIL_RESEND_MS[tailResendIndex]) {
                        toSendHistory = lastHistoryPacket
                        tailResendIndex++
                    }
                }

                val sinceState = now - lastStateSentMs
                val sticksChanged = currentState.leftX != lastSentState.leftX ||
                    currentState.leftY != lastSentState.leftY ||
                    currentState.rightX != lastSentState.rightX ||
                    currentState.rightY != lastSentState.rightY
                if ((sticksChanged && sinceState >= STATE_MIN_INTERVAL_MS) || sinceState >= STATE_MAX_INTERVAL_MS) {
                    toSendState = currentState.copyState()
                    lastSentState = toSendState!!
                    lastStateSentMs = now
                    stateDirty = false
                }

                if (toSendHistory == null && toSendState == null) {
                    var waitMs = (STATE_MAX_INTERVAL_MS - (now - lastStateSentMs)).coerceAtLeast(1L)
                    if (stateDirty) waitMs = minOf(waitMs, STATE_MIN_INTERVAL_MS)
                    if (tailResendIndex < TAIL_RESEND_MS.size && lastHistoryPacket != null) {
                        val rem = (TAIL_RESEND_MS[tailResendIndex] - (now - lastHistorySentMs)).coerceAtLeast(1L)
                        waitMs = minOf(waitMs, rem)
                    }
                    runCatching { lock.wait(waitMs) }
                }
            }

            toSendHistory?.let { sendHistory(it.seqNum, it.eventCount, it.payload) }
            toSendState?.let {
                val seq = stateSeqNum and 0xffff
                stateSeqNum = (stateSeqNum + 1) and 0xffff
                sendState(seq, FeedbackCodec.encodeStateV12(it))
            }
        }
    }

    companion object {
        private const val STATE_MIN_INTERVAL_MS = 8L
        private const val STATE_MAX_INTERVAL_MS = 200L
        private const val MAX_HISTORY_EVENTS = 16
        private const val RESEND_EVENT_COUNT = 8
        private val TAIL_RESEND_MS = longArrayOf(20L, 50L, 100L, 200L)
    }
}
