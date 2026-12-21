package com.questps5.remote.protocol

import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

data class StreamConfig(
    val hostAddress: String,
    val registKey: ByteArray,
    val rpKey: ByteArray,
    val width: Int = 1920,
    val height: Int = 1080,
    val maxFps: Int = 60,
    val bitrateKbps: Int = 30000,
    val codec: VideoCodec = VideoCodec.H265,
    val enableDualSense: Boolean = true,
    val maxReportedPacketLoss: Double = 0.01,
    val language: String = "en"
)

interface SessionCallbacks {
    fun onStatus(message: String)
    fun onVideoConfig(width: Int, height: Int, codec: VideoCodec, codecHeader: ByteArray)
    fun onVideoFrame(frameData: ByteArray, isKeyFrame: Boolean)
    fun onAudioConfig(channels: Int, sampleRate: Int, frameSize: Int)
    fun onAudioFrame(opusPacket: ByteArray)
    fun onRumble(left: Int, right: Int) {}
    fun onHapticsOpus(opusPacket: ByteArray) {}
    fun onConnected()
    fun onDisconnected(reason: String)
    fun onStats(fps: Int, bitrateMbps: Double, fecRecovered: Long, framesDropped: Long)
}

/**
 * Top-level PS5 Remote Play session orchestrator:
 * TCP 9295 init/ctrl -> Senkusha MTU/RTT -> UDP 9296 Takion v12 -> BIG/BANG/ECDH/GKCrypt -> STREAMINFO -> Media + DualSense.
 */
class Ps5Session(
    private val config: StreamConfig,
    private val callbacks: SessionCallbacks
) {
    companion object {
        const val STREAM_PORT = 9296
        const val SENKUSHA_PORT = 9297
        private const val TAKION_VERSION_PS5 = 12
    }

    private val running = AtomicBoolean(false)
    private var sessionThread: Thread? = null

    private var ctrlClient: Ps5CtrlClient? = null
    private var takion: TakionTransport? = null
    private var feedbackSender: FeedbackSender? = null
    private var congestionThread: Thread? = null
    private var statsThread: Thread? = null

    private val bangLatch = CountDownLatch(1)
    private val streamInfoLatch = CountDownLatch(1)
    @Volatile private var earlyStreamInfo: ProtoWire.StreamInfoMessage? = null
    @Volatile private var remoteDisconnectReason: String? = null
    @Volatile private var bangAccepted = false

    private lateinit var ecdh: Secp256k1Ecdh
    private lateinit var handshakeKey: ByteArray

    private val videoAssembler = VideoFrameAssembler(
        onProfileSelected = { w, h, hdr -> callbacks.onVideoConfig(w, h, config.codec, hdr) },
        onVideoFrame = { data, key -> callbacks.onVideoFrame(data, key) },
        onCorruptFrames = { s, e ->
            takion?.sendMessageData(1, 2, ProtoWire.encodeCorruptFrame(s, e))
        },
        onRequestIdr = {
            takion?.sendMessageData(1, 2, ProtoWire.encodeIdrRequest())
        },
        onLog = { callbacks.onStatus(it) }
    )

    private val audioBuffer = AudioJitterBuffer { opusFrame ->
        callbacks.onAudioFrame(opusFrame)
    }

    fun start() {
        if (!running.compareAndSet(false, true)) return
        sessionThread = Thread({ runSession() }, "PS5-Session").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        sessionThread?.interrupt()
        cleanup("Stopped by user")
    }

    fun updateControllerState(state: ControllerState) {
        feedbackSender?.updateState(state)
    }

    fun sendPsHome() {
        ctrlClient?.sendGoHome()
    }

    fun requestKeyFrame() {
        takion?.sendMessageData(1, 2, ProtoWire.encodeIdrRequest())
    }

    private fun runSession() {
        var quitReason = "Disconnected"
        try {
            callbacks.onStatus("Connecting control channel (${config.hostAddress}:9295)...")
            val ctrl = Ps5CtrlClient(
                hostAddress = config.hostAddress,
                registKey = config.registKey,
                rpKey = config.rpKey,
                videoCodec = config.codec,
                enableDualSense = config.enableDualSense,
                onLog = { callbacks.onStatus(it) },
                onError = { err ->
                    remoteDisconnectReason = err
                    running.set(false)
                }
            )
            ctrlClient = ctrl
            val sessionId = ctrl.start(10_000)

            // Fast Senkusha probe (with LAN fallback if console skips or times out)
            val (mtuIn, rttMs) = runSenkushaProbe(config.hostAddress)
            callbacks.onStatus("Network ready: MTU=$mtuIn RTT=${rttMs}ms")

            handshakeKey = ByteArray(16).also { SecureRandom().nextBytes(it) }
            ecdh = Secp256k1Ecdh.generate()

            callbacks.onStatus("Opening Takion v12 UDP stream (${config.hostAddress}:$STREAM_PORT)...")
            val tk = TakionTransport(
                hostAddress = config.hostAddress,
                port = STREAM_PORT,
                protocolVersion = TAKION_VERSION_PS5,
                enableCrypt = true,
                onData = { dataType, payload -> handleTakionData(dataType, payload) },
                onAvPacket = { pkt -> handleAvPacket(pkt) },
                onDisconnect = {
                    if (remoteDisconnectReason == null) remoteDisconnectReason = "Stream socket closed"
                    bangLatch.countDown()
                    streamInfoLatch.countDown()
                },
                onLog = { callbacks.onStatus(it) }
            )
            takion = tk
            tk.connect(5000)

            // Send BIG with LaunchSpec + ECDH pubkey/sig
            sendBig(tk, ctrl.rpCrypt, sessionId, mtuIn, rttMs)

            if (!bangLatch.await(5000, TimeUnit.MILLISECONDS) || !bangAccepted) {
                throw IllegalStateException(remoteDisconnectReason ?: "BANG handshake failed or timed out")
            }
            callbacks.onStatus("BANG + ECDH encryption active")

            earlyStreamInfo?.let {
                applyStreamInfo(tk, it)
                earlyStreamInfo = null
            }
            if (!streamInfoLatch.await(5000, TimeUnit.MILLISECONDS)) {
                throw IllegalStateException(remoteDisconnectReason ?: "STREAMINFO timeout")
            }
            callbacks.onStatus("Stream started (${config.width}x${config.height} ${config.maxFps}fps ${config.codec.name})")

            // Start DualSense feedback sender
            val fb = FeedbackSender(
                sendState = { seq, payload -> tk.sendFeedbackState(seq, payload) },
                sendHistory = { seq, cnt, payload -> tk.sendFeedbackHistory(seq, cnt, payload) }
            )
            feedbackSender = fb
            fb.start()

            // Start 200ms congestion control thread (clamp loss to prevent aggressive LAN bitrate drops)
            congestionThread = Thread({
                while (running.get() && remoteDisconnectReason == null) {
                    try {
                        Thread.sleep(200)
                        var (rx, lost) = videoAssembler.drainPacketStats()
                        val total = rx + lost
                        if (total > 0) {
                            val ratio = lost.toDouble() / total.toDouble()
                            if (ratio > config.maxReportedPacketLoss) {
                                lost = (total * config.maxReportedPacketLoss).toInt()
                                rx = total - lost
                            }
                        }
                        tk.sendCongestion(rx, lost)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
            }, "PS5-Congestion").apply { isDaemon = true; start() }

            // Start 1s telemetry stats thread
            statsThread = Thread({
                var prevFrames = 0L
                var prevBytes = 0L
                while (running.get() && remoteDisconnectReason == null) {
                    try {
                        Thread.sleep(1000)
                        val curFrames = videoAssembler.totalFramesDelivered.get()
                        val curBytes = videoAssembler.totalBytesDelivered.get()
                        val fps = (curFrames - prevFrames).toInt()
                        val mbps = ((curBytes - prevBytes) * 8.0) / 1_000_000.0
                        prevFrames = curFrames
                        prevBytes = curBytes
                        callbacks.onStats(
                            fps = fps,
                            bitrateMbps = mbps,
                            fecRecovered = videoAssembler.totalFecRecovered.get(),
                            framesDropped = videoAssembler.totalFramesDropped.get()
                        )
                    } catch (_: InterruptedException) {
                        break
                    }
                }
            }, "PS5-Stats").apply { isDaemon = true; start() }

            callbacks.onConnected()

            // 1s heartbeat loop
            while (running.get() && remoteDisconnectReason == null) {
                try {
                    Thread.sleep(1000)
                    if (!running.get() || remoteDisconnectReason != null) break
                    tk.sendMessageData(1, 1, ProtoWire.encodeHeartbeat())
                } catch (_: InterruptedException) {
                    break
                }
            }
            quitReason = remoteDisconnectReason ?: "Session ended"
        } catch (e: Exception) {
            quitReason = e.message ?: e.javaClass.simpleName
        } finally {
            running.set(false)
            cleanup(quitReason)
        }
    }

    private fun handleTakionData(dataType: Int, payload: ByteArray) {
        when (dataType) {
            TakionTransport.DATA_TYPE_RUMBLE -> {
                if (payload.size == 3) {
                    val left = payload[1].toInt() and 0xff
                    val right = payload[2].toInt() and 0xff
                    callbacks.onRumble(left, right)
                }
                return
            }
            TakionTransport.DATA_TYPE_PROTOBUF -> Unit
            else -> return
        }
        val msg = runCatching { ProtoWire.decodeTakionMessage(payload) }.getOrNull() ?: return

        when (msg.type) {
            ProtoWire.TYPE_BANG -> {
                val bang = msg.bang ?: return
                if (!bang.versionAccepted || !bang.encryptedKeyAccepted) {
                    remoteDisconnectReason = "PS5 rejected BIG handshake (ver=${bang.versionAccepted}, key=${bang.encryptedKeyAccepted})"
                    bangLatch.countDown()
                    return
                }
                val remotePub = bang.ecdhPubKey
                if (remotePub == null || remotePub.size != 65) {
                    remoteDisconnectReason = "PS5 BANG missing ECDH public key"
                    bangLatch.countDown()
                    return
                }
                try {
                    val sharedSecret = ecdh.deriveSharedSecret(remotePub)
                    val localCrypt = GkCrypt(2, handshakeKey, sharedSecret)
                    val remoteCrypt = GkCrypt(3, handshakeKey, sharedSecret)
                    takion?.setCrypt(localCrypt, remoteCrypt)
                    bangAccepted = true
                } catch (e: Exception) {
                    remoteDisconnectReason = "ECDH derivation failed: ${e.message}"
                }
                bangLatch.countDown()
            }
            ProtoWire.TYPE_STREAMINFO -> {
                val si = msg.streamInfo ?: return
                if (!bangAccepted) {
                    earlyStreamInfo = si
                } else {
                    takion?.let { applyStreamInfo(it, si) }
                }
            }
            ProtoWire.TYPE_DISCONNECT -> {
                remoteDisconnectReason = "PS5 disconnected: ${msg.disconnectReason ?: "unknown"}"
                bangLatch.countDown()
                streamInfoLatch.countDown()
            }
        }
    }

    private fun applyStreamInfo(tk: TakionTransport, si: ProtoWire.StreamInfoMessage) {
        videoAssembler.setProfiles(si.resolutions)
        si.audioHeader?.let { ah ->
            audioBuffer.reset()
            callbacks.onAudioConfig(ah.channels, ah.rate, ah.frameSize)
        }
        tk.sendMessageData(1, 9, ProtoWire.encodeStreamInfoAck())
        tk.sendMessageData(1, 1, ProtoWire.encodeControllerConnection(config.enableDualSense))
        tk.sendMessageData(1, 1, ProtoWire.encodeMicStreamInfo())
        streamInfoLatch.countDown()
    }

    private fun handleAvPacket(pkt: TakionAvPacket) {
        val remoteCrypt = takion?.gkCryptRemote ?: return
        remoteCrypt.cryptInPlace(pkt.keyPos + GkCrypt.BLOCK_SIZE, pkt.data, 0, pkt.data.size)
        if (pkt.isVideo) {
            videoAssembler.onPacket(pkt)
        } else if (pkt.isHaptics) {
            // Unpack bundled Opus HD Haptics frames (source units) for DualSense/Quest haptics
            val srcCount = pkt.audioSourceUnitsCount
            val unitSize = pkt.audioUnitSize
            if (pkt.codec == 5 && unitSize > 0 && srcCount > 0 && pkt.data.size >= unitSize * srcCount) {
                for (i in 0 until srcCount) {
                    callbacks.onHapticsOpus(pkt.data.copyOfRange(i * unitSize, (i + 1) * unitSize))
                }
            }
        } else {
            audioBuffer.onPacket(pkt)
        }
    }

    private fun sendBig(
        tk: TakionTransport,
        rpCrypt: RpCrypt,
        sessionId: String,
        mtu: Int,
        rttMs: Int
    ) {
        val launchSpecJson = formatLaunchSpecJson(config, handshakeKey, mtu, rttMs)
        val plainWithNull = (launchSpecJson + "\u0000").toByteArray(StandardCharsets.UTF_8)

        // Sony protocol quirk: encrypt an all-zero buffer with AES-128-CFB counter=0, then XOR plaintext.
        val keystream = rpCrypt.encrypt(0L, ByteArray(plainWithNull.size))
        for (i in plainWithNull.indices) {
            keystream[i] = (keystream[i].toInt() xor plainWithNull[i].toInt()).toByte()
        }
        val launchSpecB64 = Base64.getEncoder().encodeToString(keystream)

        val pubKey = ecdh.publicKeyUncompressed()
        val sig = ecdh.signPublicKey(handshakeKey)

        val bigBytes = ProtoWire.encodeBig(
            clientVersion = TAKION_VERSION_PS5,
            sessionKey = sessionId,
            launchSpecB64 = launchSpecB64,
            ecdhPubKey = pubKey,
            ecdhSig = sig
        )

        val effectiveMtu = (mtu - 50).coerceAtLeast(500)
        var offset = 0
        var remaining = bigBytes.size
        var first = true
        while ((effectiveMtu < remaining + 26) || (effectiveMtu < remaining + 25 && !first)) {
            val chunkSize = if (first) effectiveMtu - 26 else effectiveMtu - 25
            val slice = bigBytes.copyOfRange(offset, offset + chunkSize)
            tk.sendMessageData(0, 1, slice, continuation = !first)
            first = false
            offset += chunkSize
            remaining -= chunkSize
        }
        if (remaining > 0) {
            val slice = bigBytes.copyOfRange(offset, offset + remaining)
            tk.sendMessageData(1, 1, slice, continuation = !first)
        }
    }

    /**
     * Quick Senkusha handshake on UDP 9297 to prime PS5's stream readiness; falls back safely to LAN defaults.
     */
    private fun runSenkushaProbe(host: String): Pair<Int, Int> {
        val protoAckLatch = CountDownLatch(1)
        val bangSenkushaLatch = CountDownLatch(1)
        var tk: TakionTransport? = null
        return try {
            val t0 = System.nanoTime()
            tk = TakionTransport(
                hostAddress = host,
                port = SENKUSHA_PORT,
                protocolVersion = 7,
                enableCrypt = false,
                onData = { dt, pl ->
                    if (dt == TakionTransport.DATA_TYPE_PROTOBUF) {
                        val m = runCatching { ProtoWire.decodeTakionMessage(pl) }.getOrNull()
                        when (m?.type) {
                            ProtoWire.TYPE_TAKIONPROTOCOLREQUESTACK -> protoAckLatch.countDown()
                            ProtoWire.TYPE_BANG -> bangSenkushaLatch.countDown()
                        }
                    }
                }
            )
            tk.connect(2500)
            tk.sendMessageData(1, 1, ProtoWire.encodeTakionProtocolRequest(9))
            if (protoAckLatch.await(2000, TimeUnit.MILLISECONDS)) {
                tk.sendMessageData(1, 1, ProtoWire.encodeBig(9, "", "", null, null, ByteArray(0)))
                bangSenkushaLatch.await(2000, TimeUnit.MILLISECONDS)
            }
            val rttMs = ((System.nanoTime() - t0) / 2_000_000L).toInt().coerceIn(1, 50)
            tk.sendMessageData(1, 1, ProtoWire.encodeDisconnect())
            1454 to rttMs
        } catch (_: Exception) {
            1454 to 2
        } finally {
            tk?.close()
        }
    }

    private fun cleanup(reason: String) {
        feedbackSender?.stop()
        feedbackSender = null
        congestionThread?.interrupt()
        congestionThread = null
        statsThread?.interrupt()
        statsThread = null
        runCatching { takion?.sendMessageData(1, 1, ProtoWire.encodeDisconnect()) }
        takion?.close()
        takion = null
        ctrlClient?.stop()
        ctrlClient = null
        callbacks.onDisconnected(reason)
    }
}

internal fun formatLaunchSpecJson(
    config: StreamConfig,
    handshakeKey: ByteArray,
    mtu: Int,
    rttMs: Int
): String {
    val hkB64 = Base64.getEncoder().encodeToString(handshakeKey)
    return "{" +
        "\"sessionId\":\"sessionId4321\"," +
        "\"streamResolutions\":[{" +
            "\"resolution\":{\"width\":${config.width},\"height\":${config.height}}," +
            "\"maxFps\":${config.maxFps}," +
            "\"score\":10" +
        "}]," +
        "\"network\":{" +
            "\"bwKbpsSent\":${config.bitrateKbps}," +
            "\"bwLoss\":0.001000," +
            "\"mtu\":$mtu," +
            "\"rtt\":$rttMs," +
            "\"ports\":[53,2053]" +
        "}," +
        "\"slotId\":1," +
        "\"appSpecification\":{" +
            "\"minFps\":30," +
            "\"minBandwidth\":0," +
            "\"extTitleId\":\"ps3\"," +
            "\"version\":1," +
            "\"timeLimit\":1," +
            "\"startTimeout\":100," +
            "\"afkTimeout\":100," +
            "\"afkTimeoutDisconnect\":100" +
        "}," +
        "\"konan\":{" +
            "\"ps3AccessToken\":\"accessToken\"," +
            "\"ps3RefreshToken\":\"refreshToken\"" +
        "}," +
        "\"requestGameSpecification\":{" +
            "\"model\":\"bravia_tv\"," +
            "\"platform\":\"android\"," +
            "\"audioChannels\":\"5.1\"," +
            "\"language\":\"${config.language}\"," +
            "\"acceptButton\":\"X\"," +
            "\"connectedControllers\":[\"xinput\",\"ds3\",\"ds4\"]," +
            "\"yuvCoefficient\":\"bt601\"," +
            "\"videoEncoderProfile\":\"hw4.1\"," +
            "\"audioEncoderProfile\":\"audio1\"," +
            "\"adaptiveStreamMode\": \"resize\"" +
        "}," +
        "\"userProfile\":{" +
            "\"onlineId\":\"psnId\"," +
            "\"npId\":\"npId\"," +
            "\"region\":\"US\"," +
            "\"languagesUsed\":[\"en\",\"jp\"]" +
        "}," +
        "\"videoCodec\":\"${config.codec.launchSpecName}\"," +
        "\"dynamicRange\":\"${config.codec.dynamicRange}\"," +
        "\"handshakeKey\":\"$hkB64\"" +
    "}"
}
