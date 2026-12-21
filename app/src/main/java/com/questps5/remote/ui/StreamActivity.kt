package com.questps5.remote.ui

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.questps5.remote.R
import com.questps5.remote.input.DualSenseInputMapper
import com.questps5.remote.media.HardwareVideoDecoder
import com.questps5.remote.media.HapticsEngine
import com.questps5.remote.media.OpusAudioPlayer
import com.questps5.remote.protocol.Ps5Registration
import com.questps5.remote.protocol.Ps5Session
import com.questps5.remote.protocol.SessionCallbacks
import com.questps5.remote.protocol.StreamConfig
import com.questps5.remote.protocol.VideoCodec
import com.questps5.remote.storage.ConsoleStore
import com.questps5.remote.storage.StreamPreset

/**
 * Fullscreen low-latency Quest 3 2D cinema SurfaceView for active PS5 Remote Play streaming.
 */
class StreamActivity : AppCompatActivity(), SurfaceHolder.Callback, SessionCallbacks {

    companion object {
        const val EXTRA_HOST = "host"
        const val EXTRA_NICKNAME = "nickname"
        const val EXTRA_REGIST_KEY_HEX = "regist_key_hex"
        const val EXTRA_RP_KEY_HEX = "rp_key_hex"
        const val EXTRA_PRESET_IDX = "preset_idx"
    }

    private lateinit var store: ConsoleStore
    private lateinit var locCtx: Context
    private lateinit var surfaceView: SurfaceView
    private lateinit var statusBanner: TextView
    private lateinit var hudBar: LinearLayout
    private lateinit var statsText: TextView

    private var videoDecoder: HardwareVideoDecoder? = null
    private var audioPlayer: OpusAudioPlayer? = null
    private var hapticsEngine: HapticsEngine? = null
    private var session: Ps5Session? = null
    private lateinit var inputMapper: DualSenseInputMapper

    private val mainHandler = Handler(Looper.getMainLooper())
    private val hideHudRunnable = Runnable { hudBar.visibility = View.GONE }

    private var host: String = ""
    private var nickname: String = "PS5"
    private lateinit var registKey: ByteArray
    private lateinit var rpKey: ByteArray
    private lateinit var preset: StreamPreset
    @Volatile private var activeVideoWidth: Int = 1920
    @Volatile private var activeVideoHeight: Int = 1080

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        store = ConsoleStore(this)
        locCtx = store.localizedContext(this)

        host = intent.getStringExtra(EXTRA_HOST) ?: run { finish(); return }
        nickname = intent.getStringExtra(EXTRA_NICKNAME) ?: "PS5"
        val rkHex = intent.getStringExtra(EXTRA_REGIST_KEY_HEX) ?: run { finish(); return }
        val rpHex = intent.getStringExtra(EXTRA_RP_KEY_HEX) ?: run { finish(); return }
        val presetIdx = intent.getIntExtra(EXTRA_PRESET_IDX, 0).coerceIn(0, StreamPreset.ALL.lastIndex)
        preset = StreamPreset.ALL[presetIdx]

        val rawRk = Ps5Registration.hexToBytes(rkHex)
        registKey = ByteArray(16).also { System.arraycopy(rawRk, 0, it, 0, minOf(rawRk.size, 16)) }
        rpKey = Ps5Registration.hexToBytes(rpHex)

        inputMapper = DualSenseInputMapper(
            onToggleHud = { mainHandler.post { toggleHud() } },
            onStateChanged = { state -> session?.updateControllerState(state) }
        )

        setContentView(buildUi())
        surfaceView.holder.addCallback(this)
    }

    private fun buildUi(): View {
        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            setOnClickListener { toggleHud() }
        }

        surfaceView = SurfaceView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.CENTER
            )
            isFocusable = true
            isFocusableInTouchMode = true
        }
        root.addView(surfaceView)

        // Centered connection status overlay
        statusBanner = TextView(this).apply {
            text = locCtx.getString(R.string.stream_connecting, nickname, host)
            textSize = 18f
            setTextColor(Color.WHITE)
            setPadding(dp(24), dp(14), dp(24), dp(14))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#CC161B22"))
                cornerRadius = dp(12).toFloat()
            }
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
        }
        root.addView(statusBanner)

        // Top HUD bar (auto-hides during gameplay)
        hudBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#AA0D1117"))
            setPadding(dp(18), dp(10), dp(18), dp(10))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP
            )
        }

        statsText = TextView(this).apply {
            text = "$nickname · ${preset.width}x${preset.height} ${preset.codec.name}"
            textSize = 14f
            setTextColor(Color.parseColor("#C9D1D9"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        hudBar.addView(statsText)

        hudBar.addView(hudButton(locCtx.getString(R.string.xr_btn_touchpad), "#238636") {
            inputMapper.pulseTouchpadClick()
        })
        hudBar.addView(hudButton(locCtx.getString(R.string.xr_btn_ps), "#1F6FEB") {
            inputMapper.pulsePsButton()
            session?.sendPsHome()
        })
        hudBar.addView(hudButton(locCtx.getString(R.string.xr_btn_keyframe), "#30363D") {
            session?.requestKeyFrame()
        })
        hudBar.addView(hudButton(locCtx.getString(R.string.stream_btn_disconnect), "#B62324") {
            stopAndClose()
        })

        root.addView(hudBar)
        return root
    }

    private fun hudButton(label: String, bgHex: String, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            isAllCaps = false
            textSize = 13f
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                setColor(Color.parseColor(bgHex))
                cornerRadius = dp(8).toFloat()
            }
            setPadding(dp(14), dp(4), dp(14), dp(4))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                dp(38)
            ).apply { leftMargin = dp(8) }
            setOnClickListener { onClick() }
        }

    private fun toggleHud() {
        mainHandler.removeCallbacks(hideHudRunnable)
        if (hudBar.visibility == View.VISIBLE) {
            hudBar.visibility = View.GONE
        } else {
            hudBar.visibility = View.VISIBLE
            mainHandler.postDelayed(hideHudRunnable, 4000)
        }
    }

    // ---- SurfaceHolder.Callback ----

    override fun surfaceCreated(holder: SurfaceHolder) {
        videoDecoder = HardwareVideoDecoder(
            surface = holder.surface,
            onError = { err -> onStatus(err) },
            onRequestIdr = { session?.requestKeyFrame() }
        )
        audioPlayer = OpusAudioPlayer { err ->
            onStatus(err)
        }
        hapticsEngine = HapticsEngine().also { it.start() }

        val cfg = StreamConfig(
            hostAddress = host,
            registKey = registKey,
            rpKey = rpKey,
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

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        stopResources()
    }

    // ---- DualSense Bluetooth Input Capture ----

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (inputMapper.onKeyEvent(event)) return true
        // Prevent accidental B / Back key from closing the stream; toggle HUD instead
        if (event.keyCode == KeyEvent.KEYCODE_BACK) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                toggleHud()
            }
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        if (inputMapper.onMotionEvent(event)) return true
        return super.dispatchGenericMotionEvent(event)
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (inputMapper.onTouchpadEvent(event)) return true
        return super.dispatchTouchEvent(event)
    }

    // ---- SessionCallbacks ----

    override fun onStatus(message: String) {
        mainHandler.post {
            if (statusBanner.visibility == View.VISIBLE) {
                statusBanner.text = message
            }
        }
    }

    override fun onVideoConfig(width: Int, height: Int, codec: VideoCodec, codecHeader: ByteArray) {
        activeVideoWidth = width
        activeVideoHeight = height
        mainHandler.post {
            // Force native surface resolution (e.g. 1920x1080) so Quest 3 compositor never downscales
            surfaceView.holder.setFixedSize(width, height)
        }
        videoDecoder?.configure(width, height, codec, codecHeader)
    }

    override fun onVideoFrame(frameData: ByteArray, isKeyFrame: Boolean) {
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
        mainHandler.post {
            statusBanner.visibility = View.GONE
            mainHandler.removeCallbacks(hideHudRunnable)
            mainHandler.postDelayed(hideHudRunnable, 3500)
        }
    }

    override fun onDisconnected(reason: String) {
        mainHandler.post {
            statusBanner.visibility = View.VISIBLE
            statusBanner.text = locCtx.getString(R.string.stream_disconnected, reason)
            hudBar.visibility = View.VISIBLE
        }
    }

    override fun onStats(fps: Int, bitrateMbps: Double, fecRecovered: Long, framesDropped: Long) {
        mainHandler.post {
            statsText.text = "$nickname · ${activeVideoWidth}x${activeVideoHeight} ${preset.codec.name} · " +
                "${fps} FPS · ${"%.1f".format(bitrateMbps)} Mbps · FEC:$fecRecovered Drop:$framesDropped"
        }
    }

    private fun stopResources() {
        mainHandler.removeCallbacks(hideHudRunnable)
        session?.stop()
        session = null
        videoDecoder?.release()
        videoDecoder = null
        audioPlayer?.release()
        audioPlayer = null
        hapticsEngine?.stop()
        hapticsEngine = null
    }

    private fun stopAndClose() {
        stopResources()
        finish()
    }

    override fun onDestroy() {
        stopResources()
        super.onDestroy()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}
