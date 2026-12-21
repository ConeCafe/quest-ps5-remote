package com.questps5.remote.media

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Low-latency Opus audio decoder (Android MediaCodec audio/opus -> AudioTrack PCM16).
 * Uses zero native libraries; runs directly on Quest 3 Android audio pipeline.
 */
class OpusAudioPlayer(
    private val onError: (String) -> Unit = {}
) {
    private val queue = ArrayBlockingQueue<ByteArray>(32)
    private val running = AtomicBoolean(false)
    private var codec: MediaCodec? = null
    private var audioTrack: AudioTrack? = null
    private var workerThread: Thread? = null
    private var ptsUs = 0L

    @Synchronized
    fun configure(channels: Int, sampleRate: Int, frameSize: Int) {
        release()
        val ch = channels.coerceIn(1, 2)
        val rate = if (sampleRate > 0) sampleRate else 48_000
        val channelMask = if (ch == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO

        try {
            val minBuf = AudioTrack.getMinBufferSize(rate, channelMask, AudioFormat.ENCODING_PCM_16BIT)
            val track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_GAME)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(rate)
                        .setChannelMask(channelMask)
                        .build()
                )
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                .setBufferSizeInBytes(maxOf(minBuf * 2, 7680)) // ~40 ms: absorbs Wi-Fi jitter without crackle
                .build()
            track.play()
            audioTrack = track

            val mc = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS)
            val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, rate, ch)
            format.setByteBuffer("csd-0", ByteBuffer.wrap(buildOpusHead(ch, rate)))
            format.setByteBuffer("csd-1", longToLeBytes(0L))
            format.setByteBuffer("csd-2", longToLeBytes(80_000_000L))
            mc.configure(format, null, null, 0)
            mc.start()
            codec = mc

            running.set(true)
            val frameDurationUs = ((frameSize.coerceAtLeast(240) * 1_000_000L) / rate).coerceAtLeast(5_000L)
            workerThread = Thread({ audioLoop(mc, track, frameDurationUs) }, "PS5-OpusAudio").apply {
                isDaemon = true
                start()
            }
        } catch (e: Exception) {
            onError("Opus audio init failed: ${e.message}")
            release()
        }
    }

    fun submitOpusFrame(opusPacket: ByteArray) {
        if (!running.get()) return
        if (!queue.offer(opusPacket)) {
            queue.poll()
            queue.offer(opusPacket)
        }
    }

    private fun audioLoop(mc: MediaCodec, track: AudioTrack, frameDurationUs: Long) {
        val info = MediaCodec.BufferInfo()
        try {
            while (running.get()) {
                val pkt = queue.poll(20, TimeUnit.MILLISECONDS)
                if (pkt != null) {
                    val inIdx = mc.dequeueInputBuffer(5_000)
                    if (inIdx >= 0) {
                        val inBuf = mc.getInputBuffer(inIdx)
                        if (inBuf != null && pkt.size <= inBuf.capacity()) {
                            inBuf.clear()
                            inBuf.put(pkt)
                            ptsUs += frameDurationUs
                            mc.queueInputBuffer(inIdx, 0, pkt.size, ptsUs, 0)
                        }
                    }
                }
                while (running.get()) {
                    val outIdx = mc.dequeueOutputBuffer(info, 0)
                    if (outIdx >= 0) {
                        val outBuf = mc.getOutputBuffer(outIdx)
                        if (outBuf != null && info.size > 0) {
                            val pcm = ByteArray(info.size)
                            outBuf.position(info.offset)
                            outBuf.get(pcm)
                            track.write(pcm, 0, pcm.size, AudioTrack.WRITE_NON_BLOCKING)
                        }
                        mc.releaseOutputBuffer(outIdx, false)
                    } else {
                        break
                    }
                }
            }
        } catch (_: Exception) {
            // Stopped
        }
    }

    @Synchronized
    fun release() {
        running.set(false)
        workerThread?.interrupt()
        workerThread = null
        queue.clear()
        runCatching { codec?.stop() }
        runCatching { codec?.release() }
        codec = null
        runCatching { audioTrack?.stop() }
        runCatching { audioTrack?.release() }
        audioTrack = null
    }

    private fun buildOpusHead(channels: Int, sampleRate: Int): ByteArray =
        ByteBuffer.allocate(19).order(ByteOrder.LITTLE_ENDIAN)
            .put("OpusHead".toByteArray(Charsets.US_ASCII))
            .put(1) // version
            .put(channels.toByte())
            .putShort(0) // pre-skip
            .putInt(sampleRate)
            .putShort(0) // output gain
            .put(0) // channel mapping family
            .array()

    private fun longToLeBytes(v: Long): ByteBuffer =
        ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(v).apply { flip() }
}
