package com.questps5.remote.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.WindowManager
import androidx.appcompat.app.AppCompatActivity
import com.questps5.remote.R
import com.questps5.remote.input.DualSenseInputMapper
import com.questps5.remote.media.HardwareVideoDecoder
import com.questps5.remote.media.HapticsEngine
import com.questps5.remote.media.OpusAudioPlayer
import com.questps5.remote.protocol.Ps5Discovery
import com.questps5.remote.protocol.Ps5Session
import com.questps5.remote.protocol.SessionCallbacks
import com.questps5.remote.protocol.StreamConfig
import com.questps5.remote.protocol.VideoCodec
import com.questps5.remote.storage.ConsoleStore
import com.questps5.remote.storage.SavedConsole
import com.questps5.remote.storage.StreamPreset
import com.questps5.remote.xr.QuestTouchToPs5Mapper
import com.questps5.remote.xr.XrCinemaEngine
import com.questps5.remote.xr.XrHudRenderer

/**
 * Primary Meta Quest 3 Immersive OpenXR 3D Cinema & Passthrough Activity.
 * Renders PS5 video zero-copy onto a curved XrCompositionLayerCylinderKHR,
 * supports live Passthrough dimming, Quest 3 Touch Plus controllers + DualSense Bluetooth,
 * stereo rumble + PS5 HD haptics, and an interactive 3D laser-pointer HUD.
 */
class XrCinemaActivity : AppCompatActivity(), XrCinemaEngine.Callback, SessionCallbacks {

    private lateinit var store: ConsoleStore
    private lateinit var locCtx: Context
    private val xrEngine = XrCinemaEngine()
    private val hudRenderer = XrHudRenderer()
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile private var videoSurface: Surface? = null
    @Volatile private var hudSurface: Surface? = null

    private var videoDecoder: HardwareVideoDecoder? = null
    private var audioPlayer: OpusAudioPlayer? = null
    private var hapticsEngine: HapticsEngine? = null
    private var session: Ps5Session? = null

    private lateinit var dualSenseMapper: DualSenseInputMapper
    private lateinit var questTouchMapper: QuestTouchToPs5Mapper

    @Volatile private var streaming = false
    @Volatile private var hudVisible = true
    @Volatile private var screenWidth = 3.4f
    @Volatile private var screenDistance = 2.6f
    @Volatile private var screenCurvature = 0.65f
    @Volatile private var passthroughOpacity = 0.35f
    @Volatile private var hapticsEnabled = true

    @Volatile private var statusLine = ""
    @Volatile private var statsLine = ""
    @Volatile private var activeW = 1920
    @Volatile private var activeH = 1080
    @Volatile private var lastPtrU = -1f
    @Volatile private var lastPtrV = -1f
    @Volatile private var prevTriggerClick = false
    @Volatile private var lastHudRedrawMs = 0L

    private var activeConsole: SavedConsole? = null
    private var presetIdx = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        store = ConsoleStore(this)
        locCtx = store.localizedContext(this)
        statusLine = locCtx.getString(R.string.xr_status_ready)
        presetIdx = store.getSelectedPresetIndex()
        activeConsole = store.listConsoles().firstOrNull()

        dualSenseMapper = DualSenseInputMapper(
            onToggleHud = { toggleHud() },
            onStateChanged = { st -> session?.updateControllerState(st) }
        )

        questTouchMapper = QuestTouchToPs5Mapper(
            onAdjustCinema = { dSize, dCurve, dPt ->
                screenWidth = (screenWidth + dSize).coerceIn(1.6f, 5.5f)
                screenCurvature = (screenCurvature + dCurve).coerceIn(0.0f, 1.0f)
                passthroughOpacity = (passthroughOpacity + dPt).coerceIn(0.0f, 1.0f)
                syncCinemaState()
                scheduleHudRedraw(force = true)
            },
            onRecenter = { xrEngine.recenter() },
            onToggleHud = { toggleHud() },
            onPsButton = {
                dualSenseMapper.pulsePsButton()
                session?.sendPsHome()
            },
            onDisconnect = { disconnectStream() },
            onStateChanged = { st -> session?.updateControllerState(st) }
        )
    }

    override fun onResume() {
        super.onResume()
        locCtx = store.localizedContext(this)
        if (!streaming) statusLine = locCtx.getString(R.string.xr_status_ready)
        activeConsole = store.listConsoles().firstOrNull()
        presetIdx = store.getSelectedPresetIndex()
        xrEngine.start(this, this)
    }

    override fun onPause() {
        disconnectStream()
        xrEngine.stop()
        videoSurface = null
        hudSurface = null
        super.onPause()
    }

    // ---- XrCinemaEngine.Callback (called from OpenXR native thread) ----

    override fun onXrSurfacesReady(videoSurface: Surface, hudSurface: Surface) {
        this.videoSurface = videoSurface
        this.hudSurface = hudSurface
        Log.i("QuestPS5XR", "XR surfaces ready")
        syncCinemaState()
        scheduleHudRedraw(force = true)
    }

    override fun onXrTouchInput(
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
    ) {
        val hudActive = hudVisible || !streaming
        val pointerMoved = kotlin.math.abs(pointerU - lastPtrU) > 0.004f ||
            kotlin.math.abs(pointerV - lastPtrV) > 0.004f
        lastPtrU = pointerU
        lastPtrV = pointerV

        if (hudActive) {
            if (pointerTrigger && !prevTriggerClick) {
                val hit = hudRenderer.hitTest(pointerU, pointerV)
                if (hit != null) {
                    mainHandler.post { handleHudAction(hit) }
                }
            }
            if (pointerMoved) {
                scheduleHudRedraw(force = false)
            }
        }
        prevTriggerClick = pointerTrigger

        val suppressGame = !streaming || (hudVisible && pointerU in 0f..1f && pointerV in 0f..1f)
        questTouchMapper.update(
            packedMask = packedMask,
            lsX = leftStickX,
            lsY = leftStickY,
            rsX = rightStickX,
            rsY = rightStickY,
            leftGripDown = leftGripDown,
            rightGripDown = rightGripDown,
            suppressGameplay = suppressGame
        )
    }

    override fun onXrError(message: String) {
        Log.e("QuestPS5XR", "OpenXR error: $message")
        // Graceful fallback to 2D MainActivity if OpenXR fails to initialize
        mainHandler.post {
            val intent = Intent(this, MainActivity::class.java).putExtra("xr_error", message)
            startActivity(intent)
            finish()
        }
    }

    override fun onXrSessionEnded() {
        mainHandler.post {
            disconnectStream()
        }
    }

    // ---- DualSense Bluetooth Input (works alongside Quest Touch Plus) ----

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (dualSenseMapper.onKeyEvent(event)) return true
        // Prevent accidental B / Back key from exiting the 3D Cinema while streaming
        if (streaming && event.keyCode == KeyEvent.KEYCODE_BACK) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                toggleHud()
            }
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        if (dualSenseMapper.onMotionEvent(event)) return true
        return super.dispatchGenericMotionEvent(event)
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (dualSenseMapper.onTouchpadEvent(event)) return true
        return super.dispatchTouchEvent(event)
    }

    // ---- HUD Button Actions ----

    private fun handleHudAction(id: String) {
        when (id) {
            "toggle_lang" -> {
                store.toggleLanguage()
                locCtx = store.localizedContext(this)
                if (!streaming) statusLine = locCtx.getString(R.string.xr_status_ready)
                scheduleHudRedraw(force = true)
            }
            "connect" -> startStream()
            "wake" -> wakePs5()
            "preset" -> {
                presetIdx = (presetIdx + 1) % StreamPreset.ALL.size
                store.setSelectedPresetIndex(presetIdx)
                scheduleHudRedraw(force = true)
            }
            "pair" -> {
                disconnectStream()
                startActivity(Intent(this, MainActivity::class.java))
            }
            "touchpad" -> dualSenseMapper.pulseTouchpadClick()
            "ps_btn" -> {
                dualSenseMapper.pulsePsButton()
                session?.sendPsHome()
            }
            "idr" -> session?.requestKeyFrame()
            "recenter" -> xrEngine.recenter()
            "hide_hud" -> {
                hudVisible = false
                syncCinemaState()
            }
            "size_down" -> {
                screenWidth = (screenWidth - 0.35f).coerceIn(1.6f, 5.5f)
                syncCinemaState()
            }
            "size_up" -> {
                screenWidth = (screenWidth + 0.35f).coerceIn(1.6f, 5.5f)
                syncCinemaState()
            }
            "curve_down" -> {
                screenCurvature = (screenCurvature - 0.15f).coerceIn(0.0f, 1.0f)
                syncCinemaState()
            }
            "curve_up" -> {
                screenCurvature = (screenCurvature + 0.15f).coerceIn(0.0f, 1.0f)
                syncCinemaState()
            }
            "pt_down" -> {
                passthroughOpacity = (passthroughOpacity - 0.15f).coerceIn(0.0f, 1.0f)
                syncCinemaState()
            }
            "pt_up" -> {
                passthroughOpacity = (passthroughOpacity + 0.15f).coerceIn(0.0f, 1.0f)
                syncCinemaState()
            }
            "toggle_haptics" -> {
                hapticsEnabled = !hapticsEnabled
                hapticsEngine?.enabled = hapticsEnabled
                if (!hapticsEnabled) xrEngine.setStereoHaptics(0f, 0f, 0f)
            }
            "disconnect" -> disconnectStream()
            "exit" -> {
                disconnectStream()
                finish()
            }
        }
        scheduleHudRedraw(force = true)
    }

    private fun toggleHud() {
        hudVisible = !hudVisible
        syncCinemaState()
        scheduleHudRedraw(force = true)
    }

    private fun wakePs5() {
        val console = activeConsole ?: return
        statusLine = locCtx.getString(R.string.xr_status_waking, console.nickname, console.hostAddress)
        scheduleHudRedraw(force = true)
        Thread {
            runCatching {
                Ps5Discovery.sendWakeup(console.hostAddress, console.registKeyBytes())
                statusLine = locCtx.getString(R.string.xr_status_woke, console.nickname)
            }.onFailure {
                statusLine = locCtx.getString(R.string.xr_status_wake_error, it.message ?: "")
            }
            scheduleHudRedraw(force = true)
        }.start()
    }

    private fun startStream() {
        val console = activeConsole ?: run {
            statusLine = locCtx.getString(R.string.xr_status_pair_first)
            scheduleHudRedraw(force = true)
            return
        }
        val vSurf = videoSurface ?: run {
            statusLine = locCtx.getString(R.string.xr_status_waiting_surface)
            scheduleHudRedraw(force = true)
            return
        }

        disconnectStream()
        val preset = StreamPreset.ALL[presetIdx]
        statusLine = locCtx.getString(R.string.xr_status_connecting, console.nickname, console.hostAddress)
        scheduleHudRedraw(force = true)

        videoDecoder = HardwareVideoDecoder(
            surface = vSurf,
            onError = { err -> onStatus(err) },
            onRequestIdr = { session?.requestKeyFrame() }
        )
        audioPlayer = OpusAudioPlayer { err -> onStatus(err) }
        hapticsEngine = HapticsEngine { leftAmp, rightAmp, freqHz ->
            xrEngine.setStereoHaptics(leftAmp, rightAmp, freqHz)
        }.also {
            it.enabled = hapticsEnabled
            it.start()
        }

        val cfg = StreamConfig(
            hostAddress = console.hostAddress,
            registKey = console.registKeyBytes(),
            rpKey = console.rpKeyBytes(),
            width = preset.width,
            height = preset.height,
            maxFps = preset.maxFps,
            bitrateKbps = preset.bitrateKbps,
            codec = preset.codec,
            enableDualSense = true,
            language = if (store.getLanguageCode() == "es") "sp" else "en"
        )
        session = Ps5Session(cfg, this).also { it.start() }
    }

    private fun disconnectStream() {
        streaming = false
        hudVisible = true
        syncCinemaState()
        session?.stop()
        session = null
        videoDecoder?.release()
        videoDecoder = null
        audioPlayer?.release()
        audioPlayer = null
        hapticsEngine?.stop()
        hapticsEngine = null
        xrEngine.setStereoHaptics(0f, 0f, 0f)
        scheduleHudRedraw(force = true)
    }

    // ---- SessionCallbacks ----

    override fun onStatus(message: String) {
        statusLine = message
        scheduleHudRedraw(force = true)
    }

    override fun onVideoConfig(width: Int, height: Int, codec: VideoCodec, codecHeader: ByteArray) {
        activeW = width
        activeH = height
        videoDecoder?.configure(width, height, codec, codecHeader)
    }

    override fun onVideoFrame(frameData: ByteArray, isKeyFrame: Boolean) {
        if (!streaming) {
            streaming = true
            hudVisible = false
            syncCinemaState()
        }
        videoDecoder?.submitFrame(frameData)
    }

    override fun onAudioConfig(channels: Int, sampleRate: Int, frameSize: Int) {
        audioPlayer?.configure(channels, sampleRate, frameSize)
    }

    override fun onAudioFrame(opusPacket: ByteArray) {
        audioPlayer?.submitOpusFrame(opusPacket)
    }

    override fun onRumble(left: Int, right: Int) {
        hapticsEngine?.onRumble(left, right)
    }

    override fun onHapticsOpus(opusPacket: ByteArray) {
        hapticsEngine?.onHdHapticsOpus(opusPacket)
    }

    override fun onConnected() {
        statusLine = locCtx.getString(R.string.xr_status_connected)
        streaming = true
        hudVisible = false
        syncCinemaState()
        scheduleHudRedraw(force = true)
    }

    override fun onDisconnected(reason: String) {
        statusLine = locCtx.getString(R.string.xr_status_disconnected, reason)
        streaming = false
        hudVisible = true
        syncCinemaState()
        scheduleHudRedraw(force = true)
    }

    override fun onStats(fps: Int, bitrateMbps: Double, fecRecovered: Long, framesDropped: Long) {
        val preset = StreamPreset.ALL[presetIdx]
        statsLine = "${activeConsole?.nickname ?: "PS5"} · ${activeW}x${activeH} ${preset.codec.name} · " +
            "${fps} FPS · ${"%.1f".format(bitrateMbps)} Mbps · FEC:$fecRecovered Drop:$framesDropped"
        if (hudVisible) scheduleHudRedraw(force = false)
    }

    private fun syncCinemaState() {
        xrEngine.setCinemaState(
            videoActive = streaming,
            hudVisible = hudVisible,
            screenWidth = screenWidth,
            screenDistance = screenDistance,
            screenCurvature = screenCurvature,
            passthroughOpacity = passthroughOpacity
        )
    }

    private fun scheduleHudRedraw(force: Boolean) {
        val surf = hudSurface ?: return
        val now = System.currentTimeMillis()
        if (!force && now - lastHudRedrawMs < 33L) return
        lastHudRedrawMs = now

        val console = activeConsole
        val model = XrHudRenderer.HudModel(
            streaming = streaming,
            consoleName = console?.nickname ?: "PS5",
            consoleIp = console?.hostAddress ?: "",
            hasPairedConsole = console != null,
            presetLabel = StreamPreset.ALL[presetIdx].label(locCtx),
            statusLine = statusLine,
            statsLine = statsLine,
            screenWidthMeters = screenWidth,
            screenCurvature = screenCurvature,
            passthroughOpacity = passthroughOpacity,
            hapticsEnabled = hapticsEnabled,
            pointerU = lastPtrU,
            pointerV = lastPtrV
        )
        hudRenderer.render(locCtx, surf, model)
    }
}
