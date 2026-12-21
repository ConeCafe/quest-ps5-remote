package com.questps5.remote.protocol

import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

enum class VideoCodec(val streamingType: Int, val launchSpecName: String, val dynamicRange: String, val mimeType: String) {
    H264(1, "avc", "SDR", "video/avc"),
    H265(2, "hevc", "SDR", "video/hevc"),
    H265_HDR(3, "hevc", "HDR", "video/hevc")
}

/**
 * Handles PS5 TCP 9295 session initialization (/sie/ps5/rp/sess/init) and
 * persistent encrypted control channel (/sie/ps5/rp/sess/ctrl).
 */
class Ps5CtrlClient(
    private val hostAddress: String,
    private val registKey: ByteArray,
    private val rpKey: ByteArray,
    private val videoCodec: VideoCodec,
    private val enableDualSense: Boolean = true,
    private val onLog: (String) -> Unit = {},
    private val onError: (String) -> Unit = {},
    private val onLoginPinRequired: () -> Unit = {}
) {
    companion object {
        const val PORT = 9295
        private const val OS_TYPE = "Win10.0.0"

        private const val MSG_DISPLAY_A = 0x01
        private const val MSG_LOGIN_PIN_REQ = 0x04
        private const val MSG_LOGIN = 0x05
        private const val MSG_DUALSENSE_CONNECT = 0x11
        private const val MSG_ENABLE_DUALSENSE = 0x13
        private const val MSG_GO_HOME = 0x14
        private const val MSG_DISPLAY_B = 0x16
        private const val MSG_SESSION_ID = 0x33
        private const val MSG_MIC_TOGGLE = 0x36
        private const val MSG_GOTO_BED = 0x50
        private const val MSG_HEARTBEAT_REQ = 0xfe
        private const val MSG_HEARTBEAT_REP = 0x1fe
        private const val MSG_DISPLAY_DEVICES = 0x910
        private const val MSG_LOGIN_PIN_REP = 0x8004
    }

    lateinit var rpCrypt: RpCrypt
        private set

    @Volatile
    var sessionId: String? = null
        private set

    private var socket: Socket? = null
    private var output: OutputStream? = null
    private val writeLock = Any()
    private val running = AtomicBoolean(false)
    private var readerThread: Thread? = null

    private var cryptCounterLocal: Long = 0
    private var cryptCounterRemote: Long = 0
    private val sessionIdLatch = CountDownLatch(1)

    /**
     * Step 1: Request RP-Nonce via GET /sie/ps5/rp/sess/init.
     */
    fun requestSessionNonce(timeoutMs: Int = 5000): ByteArray {
        val registKeyTrimmed = registKey.takeWhile { it != 0.toByte() }.toByteArray()
        val registKeyHex = registKeyTrimmed.joinToString("") { "%02x".format(it) }
        val req = (
            "GET /sie/ps5/rp/sess/init HTTP/1.1\r\n" +
            "Host: $hostAddress:$PORT\r\n" +
            "User-Agent: remoteplay Windows\r\n" +
            "Connection: close\r\n" +
            "Content-Length: 0\r\n" +
            "RP-Registkey: $registKeyHex\r\n" +
            "Rp-Version: 1.0\r\n\r\n"
        ).toByteArray(StandardCharsets.US_ASCII)

        Socket().use { sock ->
            sock.soTimeout = timeoutMs
            sock.connect(InetSocketAddress(hostAddress, PORT), timeoutMs)
            sock.getOutputStream().write(req)
            sock.getOutputStream().flush()

            val (code, headers, _) = HttpWire.readHttpHeaderAndPrefix(sock.getInputStream())
            if (code != 200) {
                val reason = headers["rp-application-reason"] ?: "unknown"
                throw IllegalStateException("Session init failed HTTP $code (reason=$reason)")
            }
            val nonceB64 = headers["rp-nonce"]
                ?: throw IllegalStateException("Missing RP-Nonce header")
            val nonce = Base64.getDecoder().decode(nonceB64)
            require(nonce.size == RpCrypt.KEY_SIZE) { "Invalid RP-Nonce size ${nonce.size}" }
            onLog("Session init OK, RP-Nonce received")
            return nonce
        }
    }

    /**
     * Step 2: Connect TCP control channel (/sie/ps5/rp/sess/ctrl) and wait for Session ID.
     */
    fun start(timeoutMs: Int = 10_000): String {
        val nonce = requestSessionNonce(5000)
        rpCrypt = RpCrypt.forPs5Auth(nonce, rpKey)
        cryptCounterLocal = 0
        cryptCounterRemote = 0

        Thread.sleep(15)

        val did = generateDeviceId()
        val authEnc = rpCrypt.encrypt(cryptCounterLocal++, registKey.copyOf(16))
        val didEnc = rpCrypt.encrypt(cryptCounterLocal++, did)
        val osTypeBytes = (OS_TYPE + "\u0000").toByteArray(StandardCharsets.US_ASCII)
        val osTypeEnc = rpCrypt.encrypt(cryptCounterLocal++, osTypeBytes)
        val bitrateEnc = rpCrypt.encrypt(cryptCounterLocal++, ByteArray(4))
        val stType = videoCodec.streamingType
        val stBytes = byteArrayOf(
            (stType and 0xff).toByte(),
            ((stType ushr 8) and 0xff).toByte(),
            ((stType ushr 16) and 0xff).toByte(),
            ((stType ushr 24) and 0xff).toByte()
        )
        val stEnc = rpCrypt.encrypt(cryptCounterLocal++, stBytes)

        val b64 = Base64.getEncoder()
        val req = (
            "GET /sie/ps5/rp/sess/ctrl HTTP/1.1\r\n" +
            "Host: $hostAddress:$PORT\r\n" +
            "User-Agent: remoteplay Windows\r\n" +
            "Connection: keep-alive\r\n" +
            "Content-Length: 0\r\n" +
            "RP-Auth: ${b64.encodeToString(authEnc)}\r\n" +
            "RP-Version: 1.0\r\n" +
            "RP-Did: ${b64.encodeToString(didEnc)}\r\n" +
            "RP-ControllerType: 3\r\n" +
            "RP-ClientType: 11\r\n" +
            "RP-OSType: ${b64.encodeToString(osTypeEnc)}\r\n" +
            "RP-ConPath: 1\r\n" +
            "RP-PadProcNo: 3\r\n" +
            "RP-StartBitrate: ${b64.encodeToString(bitrateEnc)}\r\n" +
            "RP-StreamingType: ${b64.encodeToString(stEnc)}\r\n\r\n"
        ).toByteArray(StandardCharsets.US_ASCII)

        val sock = Socket()
        sock.tcpNoDelay = true
        sock.soTimeout = 5000
        sock.connect(InetSocketAddress(hostAddress, PORT), 5000)
        socket = sock
        output = sock.getOutputStream()

        sock.getOutputStream().write(req)
        sock.getOutputStream().flush()

        val input = sock.getInputStream()
        val (code, headers, _) = HttpWire.readHttpHeaderAndPrefix(input)
        if (code != 200) {
            stop()
            throw IllegalStateException("Ctrl HTTP $code (reason=${headers["rp-application-reason"]})")
        }

        headers["rp-server-type"]?.let { stB64 ->
            val raw = Base64.getDecoder().decode(stB64)
            if (raw.size == 16) {
                val dec = rpCrypt.decrypt(cryptCounterRemote++, raw)
                onLog("Ctrl connected, serverType=${dec[0].toInt() and 0xff}")
            }
        }

        sock.soTimeout = 0
        running.set(true)
        readerThread = Thread({ readLoop(input) }, "PS5-Ctrl-Read").apply {
            isDaemon = true
            start()
        }

        val gotId = sessionIdLatch.await(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
        if (!gotId || sessionId.isNullOrEmpty()) {
            // Fallback session ID generation per protocol
            val fallback = generateFallbackSessionId()
            sessionId = fallback
            onLog("Using fallback sessionId")
            sendEnableFeatures()
        }
        return sessionId!!
    }

    fun sendLoginPin(pin: String) {
        val bytes = pin.toByteArray(StandardCharsets.US_ASCII)
        sendMessage(MSG_LOGIN_PIN_REP, bytes)
    }

    fun sendGoHome() {
        val payload = ByteArray(16)
        payload[1] = 0xff.toByte()
        sendMessage(MSG_GO_HOME, payload)
    }

    fun sendStandby() {
        sendMessage(MSG_GOTO_BED, null)
    }

    fun stop() {
        running.set(false)
        runCatching { socket?.close() }
        socket = null
        output = null
        readerThread?.interrupt()
    }

    private fun readLoop(input: InputStream) {
        val header = ByteArray(8)
        try {
            while (running.get()) {
                if (!readExact(input, header, 8)) break
                val bb = ByteBuffer.wrap(header).order(ByteOrder.BIG_ENDIAN)
                val payloadSize = bb.int
                val msgType = bb.short.toInt() and 0xffff
                // bytes 6..7 unused
                if (payloadSize < 0 || payloadSize > 65536) {
                    throw IllegalStateException("Invalid ctrl payload size $payloadSize")
                }
                val payload = if (payloadSize > 0) {
                    val enc = ByteArray(payloadSize)
                    if (!readExact(input, enc, payloadSize)) break
                    rpCrypt.decrypt(cryptCounterRemote++, enc)
                } else {
                    ByteArray(0)
                }
                handleMessage(msgType, payload)
            }
        } catch (e: Exception) {
            if (running.get()) {
                onError("Ctrl loop error: ${e.message}")
            }
        } finally {
            sessionIdLatch.countDown()
        }
    }

    private fun handleMessage(msgType: Int, payload: ByteArray) {
        when (msgType) {
            MSG_SESSION_ID -> {
                if (payload.size >= 25) {
                    val sid = String(payload, 1, payload.size - 1, StandardCharsets.US_ASCII)
                    sessionId = sid
                    onLog("Received Session ID (${sid.length} chars)")
                    sessionIdLatch.countDown()
                    sendEnableFeatures()
                }
            }
            MSG_HEARTBEAT_REQ -> {
                sendMessage(MSG_HEARTBEAT_REP, null)
            }
            MSG_LOGIN_PIN_REQ -> {
                onLog("Console requested Login PIN")
                onLoginPinRequired()
            }
            MSG_LOGIN -> {
                val state = payload.firstOrNull()?.toInt() ?: -1
                onLog("Ctrl login state=$state")
            }
            MSG_DISPLAY_A, MSG_DISPLAY_B -> {
                // Content protection display state updates
            }
        }
    }

    private fun sendEnableFeatures() {
        if (enableDualSense) {
            sendMessage(MSG_ENABLE_DUALSENSE, byteArrayOf(0x00, 0x40, 0x00))
            sendMessage(
                MSG_DUALSENSE_CONNECT,
                byteArrayOf(
                    0xa0.toByte(), 0xab.toByte(), 0x51, 0xbd.toByte(), 0xd1.toByte(), 0x7e,
                    0x00, 0x00, 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(),
                    0xff.toByte(), 0x00, 0x00, 0x00
                )
            )
        }
        val micMute = byteArrayOf(0, 1, 0, 89)
        sendMessage(MSG_MIC_TOGGLE, micMute)
        sendMessage(MSG_DISPLAY_DEVICES, ByteArray(4))
    }

    private fun sendMessage(type: Int, payload: ByteArray?) {
        val out = output ?: return
        synchronized(writeLock) {
            val enc = if (payload != null && payload.isNotEmpty()) {
                rpCrypt.encrypt(cryptCounterLocal++, payload)
            } else {
                null
            }
            val len = enc?.size ?: 0
            val header = ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN)
                .putInt(len)
                .putShort(type.toShort())
                .putShort(0)
                .array()
            runCatching {
                out.write(header)
                if (enc != null) out.write(enc)
                out.flush()
            }
        }
    }

    private fun readExact(input: InputStream, buf: ByteArray, count: Int): Boolean {
        var off = 0
        while (off < count) {
            val n = input.read(buf, off, count - off)
            if (n < 0) return false
            off += n
        }
        return true
    }

    private fun generateDeviceId(): ByteArray {
        val did = ByteArray(32)
        val prefix = byteArrayOf(0x00, 0x18, 0x00, 0x00, 0x00, 0x07, 0x00, 0x40, 0x00, 0x80.toByte())
        System.arraycopy(prefix, 0, did, 0, prefix.size)
        val rnd = ByteArray(32 - prefix.size - 6)
        SecureRandom().nextBytes(rnd)
        System.arraycopy(rnd, 0, did, prefix.size, rnd.size)
        return did
    }

    private fun generateFallbackSessionId(): String {
        val ts = (System.currentTimeMillis() / 1000L).toString()
        val rnd = ByteArray(48).also { SecureRandom().nextBytes(it) }
        return ts + Base64.getEncoder().encodeToString(rnd)
    }
}
