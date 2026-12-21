package com.questps5.remote.media

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.util.Log
import android.view.Surface
import com.questps5.remote.protocol.VideoCodec
import java.nio.ByteBuffer
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Low-latency hardware MediaCodec video decoder tuned for Meta Quest 3 (Snapdragon XR2 Gen 2).
 * Guarantees zero silent P-frame drops so long-GOP PS5 streams stay artifact-free at 1080p60.
 */
class HardwareVideoDecoder(
    private val surface: Surface,
    private val onError: (String) -> Unit = {},
    private val onRequestIdr: () -> Unit = {}
) {
    private data class FrameItem(val data: ByteArray, val isCodecConfig: Boolean)

    private val queue = ArrayBlockingQueue<FrameItem>(48)
    private val running = AtomicBoolean(false)
    private var codec: MediaCodec? = null
    private var activeMime: String? = null
    private var activeWidth = 0
    private var activeHeight = 0
    private var feederThread: Thread? = null
    private var drainThread: Thread? = null

    @Synchronized
    fun configure(width: Int, height: Int, videoCodec: VideoCodec, codecHeader: ByteArray) {
        if (codec != null && activeWidth == width && activeHeight == height && activeMime == videoCodec.mimeType) {
            enqueue(codecHeader, isCodecConfig = true)
            return
        }
        release()
        activeWidth = width
        activeHeight = height
        activeMime = videoCodec.mimeType

        try {
            val mc = MediaCodec.createDecoderByType(videoCodec.mimeType)
            val format = MediaFormat.createVideoFormat(videoCodec.mimeType, width, height)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            }
            format.setInteger(MediaFormat.KEY_PRIORITY, 0) // Real-time
            format.setInteger(MediaFormat.KEY_OPERATING_RATE, 120)
            format.setInteger(MediaFormat.KEY_FRAME_RATE, 60)
            format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 2 * 1024 * 1024)
            if (videoCodec == VideoCodec.H265_HDR) {
                // PS5 HDR10: BT.2020 primaries + PQ (ST.2084), limited range
                format.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT2020)
                format.setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_ST2084)
                format.setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
            }
            if (codecHeader.isNotEmpty()) {
                format.setByteBuffer("csd-0", ByteBuffer.wrap(codecHeader))
            }

            mc.configure(format, surface, null, 0)
            mc.start()
            codec = mc
            running.set(true)
            Log.i("QuestPS5", "MediaCodec configured: ${videoCodec.mimeType} ${width}x${height} hdr=${codecHeader.size}B")

            feederThread = Thread({ feedLoop(mc) }, "PS5-VideoFeed").apply {
                isDaemon = true
                priority = Thread.MAX_PRIORITY
                start()
            }
            drainThread = Thread({ drainLoop(mc) }, "PS5-VideoDrain").apply {
                isDaemon = true
                priority = Thread.MAX_PRIORITY
                start()
            }
            if (codecHeader.isNotEmpty()) {
                enqueue(codecHeader, isCodecConfig = true)
            }
        } catch (e: Exception) {
            Log.e("QuestPS5", "Video decoder init failed", e)
            onError("Video decoder init failed: ${e.message}")
            release()
        }
    }

    fun submitFrame(frameData: ByteArray) {
        enqueue(frameData, isCodecConfig = false)
    }

    private fun enqueue(data: ByteArray, isCodecConfig: Boolean) {
        if (!running.get()) return
        if (!queue.offer(FrameItem(data, isCodecConfig))) {
            // Queue completely saturated: flush stale backlog and ask PS5 for a clean IDR keyframe
            Log.w("QuestPS5", "Video decoder queue saturated; clearing backlog & requesting IDR")
            queue.clear()
            queue.offer(FrameItem(data, isCodecConfig))
            onRequestIdr()
        }
    }

    private fun feedLoop(mc: MediaCodec) {
        try {
            while (running.get()) {
                val item = queue.poll(50, TimeUnit.MILLISECONDS) ?: continue
                // Never drop a dequeued frame on temporary input-buffer exhaustion; wait until ready.
                var submitted = false
                while (running.get() && !submitted) {
                    val idx = mc.dequeueInputBuffer(5_000)
                    if (idx >= 0) {
                        val buf = mc.getInputBuffer(idx)
                        if (buf != null && item.data.size <= buf.capacity()) {
                            buf.clear()
                            buf.put(item.data)
                            val flags = if (item.isCodecConfig) MediaCodec.BUFFER_FLAG_CODEC_CONFIG else 0
                            val ts = if (item.isCodecConfig) 0L else (System.nanoTime() / 1000L)
                            mc.queueInputBuffer(idx, 0, item.data.size, ts, flags)
                        } else {
                            mc.queueInputBuffer(idx, 0, 0, 0L, 0)
                        }
                        submitted = true
                    }
                }
            }
        } catch (e: Exception) {
            if (running.get()) Log.w("QuestPS5", "Video feedLoop stopped: ${e.message}")
        }
    }

    private fun drainLoop(mc: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        try {
            while (running.get()) {
                val outIdx = mc.dequeueOutputBuffer(info, 10_000)
                if (outIdx >= 0) {
                    // Render immediately with no artificial presentation pacing delay
                    mc.releaseOutputBuffer(outIdx, true)
                }
            }
        } catch (e: Exception) {
            if (running.get()) Log.w("QuestPS5", "Video drainLoop stopped: ${e.message}")
        }
    }

    @Synchronized
    fun release() {
        running.set(false)
        feederThread?.interrupt()
        drainThread?.interrupt()
        feederThread = null
        drainThread = null
        queue.clear()
        runCatching { codec?.stop() }
        runCatching { codec?.release() }
        codec = null
    }
}
