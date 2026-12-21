package com.questps5.remote.protocol

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom
import java.util.TreeMap
import java.util.concurrent.atomic.AtomicBoolean

data class TakionAvPacket(
    val isVideo: Boolean,
    val isHaptics: Boolean,
    val usesNaluInfoStructs: Boolean,
    val packetIndex: Int,
    val frameIndex: Int,
    val unitIndex: Int,
    val unitsInFrameTotal: Int,
    val unitsInFrameFec: Int,
    val codec: Int,
    val adaptiveStreamIndex: Int,
    val keyPos: Long,
    val data: ByteArray
) {
    val audioUnitSize: Int get() = (unitsInFrameFec ushr 8) and 0xff
    val audioSourceUnitsCount: Int get() = unitsInFrameFec and 0x0f
    val audioFecUnitsCount: Int get() = (unitsInFrameFec ushr 4) and 0x0f
}

/**
 * PS5 Takion UDP transport (SCTP-inspired handshake, reliable DATA/DATA_ACK, GMAC, AV v12/v7, Feedback, Congestion).
 */
class TakionTransport(
    private val hostAddress: String,
    private val port: Int,
    val protocolVersion: Int, // 12 for PS5 stream (9296), 7 for Senkusha (9297)
    private val enableCrypt: Boolean,
    private val onData: (dataType: Int, payload: ByteArray) -> Unit,
    private val onDataAck: (seqNum: Int) -> Unit = {},
    private val onAvPacket: (TakionAvPacket) -> Unit = {},
    private val onDisconnect: () -> Unit = {},
    private val onLog: (String) -> Unit = {}
) {
    companion object {
        const val PACKET_CONTROL = 0
        const val PACKET_FEEDBACK_HISTORY = 1
        const val PACKET_VIDEO = 2
        const val PACKET_AUDIO = 3
        const val PACKET_CONGESTION = 5
        const val PACKET_FEEDBACK_STATE = 6

        const val CHUNK_DATA = 0
        const val CHUNK_INIT = 1
        const val CHUNK_INIT_ACK = 2
        const val CHUNK_DATA_ACK = 3
        const val CHUNK_COOKIE = 0x0a
        const val CHUNK_COOKIE_ACK = 0x0b

        const val DATA_TYPE_PROTOBUF = 0
        const val DATA_TYPE_RUMBLE = 7
        const val DATA_TYPE_PAD_INFO = 9
        const val DATA_TYPE_TRIGGER_EFFECTS = 11

        private const val A_RWND = 0x19000
        private const val STREAMS = 0x64
        private const val MSG_HEADER_SIZE = 16
        private const val COOKIE_SIZE = 32
    }

    private var socket: DatagramSocket? = null
    private lateinit var remoteAddr: InetAddress

    private val running = AtomicBoolean(false)
    private var recvThread: Thread? = null
    private var resendThread: Thread? = null

    private val localTag: Int = SecureRandom().nextInt().let { if (it == 0) 0x4823 else it }
    private var remoteTag: Int = 0
    private var localSeqNum: Int = localTag
    private var remoteExpectedSeq: Int = 0

    private val localCryptLock = Any()
    private val seqLock = Any()
    private val sendBufLock = Any()

    @Volatile var gkCryptLocal: GkCrypt? = null
    @Volatile var gkCryptRemote: GkCrypt? = null
    private var localKeyPos: Long = 0L
    private val remoteKeyState = KeyPosState()

    private val postponedPackets = ArrayList<ByteArray>()
    private val dataReorderQueue = TreeMap<Int, ByteArray> { a, b -> seq32Compare(a, b) }
    private val videoReorderQueue = TreeMap<Int, TakionAvPacket> { a, b -> seq16Compare(a, b) }
    private var videoQueueInitialized = false
    private var videoExpectedSeq = 0
    private var videoHeadWaitStartNs = 0L
    private val unackedSendBuffer = LinkedHashMap<Int, SentEntry>()

    private data class SentEntry(val packet: ByteArray, var lastSentMs: Long, var retries: Int = 0)

    fun setCrypt(local: GkCrypt, remote: GkCrypt) {
        synchronized(localCryptLock) {
            gkCryptLocal = local
            gkCryptRemote = remote
        }
    }

    /**
     * Connects UDP socket and performs INIT -> INIT_ACK -> COOKIE -> COOKIE_ACK handshake.
     */
    fun connect(timeoutMs: Int = 5000) {
        remoteAddr = InetAddress.getByName(hostAddress)
        val sock = DatagramSocket()
        sock.receiveBufferSize = 2 * 1024 * 1024
        sock.sendBufferSize = 256 * 1024
        sock.soTimeout = timeoutMs
        sock.connect(remoteAddr, port)
        socket = sock

        // INIT -> INIT_ACK
        var cookie: ByteArray? = null
        for (attempt in 1..3) {
            sendInit()
            val ack = recvHandshakePacket(CHUNK_INIT_ACK)
            if (ack != null && ack.size >= 16 + COOKIE_SIZE) {
                val bb = ByteBuffer.wrap(ack).order(ByteOrder.BIG_ENDIAN)
                remoteTag = bb.int
                // a_rwnd, outbound, inbound, initial_seq
                bb.int; bb.short; bb.short; bb.int
                remoteExpectedSeq = remoteTag
                cookie = ack.copyOfRange(16, 16 + COOKIE_SIZE)
                break
            }
            onLog("Takion($port) INIT retry $attempt")
        }
        val validCookie = cookie ?: throw IllegalStateException("Takion($port) INIT_ACK timeout")

        // COOKIE -> COOKIE_ACK
        var cookieAcked = false
        for (attempt in 1..3) {
            sendCookie(validCookie)
            val ack = recvHandshakePacket(CHUNK_COOKIE_ACK)
            if (ack != null) {
                cookieAcked = true
                break
            }
            onLog("Takion($port) COOKIE retry $attempt")
        }
        if (!cookieAcked) throw IllegalStateException("Takion($port) COOKIE_ACK timeout")

        onLog("Takion($port) v$protocolVersion handshake OK (remoteTag=0x${Integer.toHexString(remoteTag)})")
        sock.soTimeout = 5
        running.set(true)

        recvThread = Thread({ recvLoop() }, "Takion-Recv-$port").apply {
            isDaemon = true
            start()
        }
        resendThread = Thread({ resendLoop() }, "Takion-Resend-$port").apply {
            isDaemon = true
            start()
        }
    }

    fun close() {
        running.set(false)
        runCatching { socket?.close() }
        socket = null
        recvThread?.interrupt()
        resendThread?.interrupt()
    }

    fun sendRaw(buf: ByteArray) {
        val sock = socket ?: return
        runCatching {
            sock.send(DatagramPacket(buf, buf.size, remoteAddr, port))
        }
    }

    fun sendMessageData(chunkFlags: Int, channel: Int, payload: ByteArray, continuation: Boolean = false): Int {
        val keyPos = advanceLocalKeyPos(payload.size)
        val extra = if (continuation) 8 else 9
        val packetSize = 1 + MSG_HEADER_SIZE + extra + payload.size
        val pkt = ByteArray(packetSize)
        pkt[0] = PACKET_CONTROL.toByte()
        writeMessageHeader(pkt, 1, remoteTag, keyPos, CHUNK_DATA, chunkFlags, extra + payload.size)

        val seqNum = synchronized(seqLock) { localSeqNum++ }
        val base = 1 + MSG_HEADER_SIZE
        putIntBe(pkt, base, seqNum)
        putShortBe(pkt, base + 4, channel)
        putShortBe(pkt, base + 6, 0)
        if (!continuation) pkt[base + 8] = 0
        System.arraycopy(payload, 0, pkt, base + extra, payload.size)

        signAndSend(pkt, keyPos)
        synchronized(sendBufLock) {
            unackedSendBuffer[seqNum] = SentEntry(pkt, System.currentTimeMillis())
        }
        return seqNum
    }

    fun sendCongestion(received: Int, lost: Int) {
        val keyPos = advanceLocalKeyPos(15)
        val pkt = ByteArray(15)
        pkt[0] = PACKET_CONGESTION.toByte()
        putShortBe(pkt, 1, 0)
        putShortBe(pkt, 3, received and 0xffff)
        putShortBe(pkt, 5, lost and 0xffff)
        putIntBe(pkt, 7, 0) // gmac slot
        putIntBe(pkt, 11, keyPos.toInt())
        signAndSend(pkt, keyPos)
    }

    fun sendFeedbackState(seqNum: Int, statePayload: ByteArray) {
        val pkt = ByteArray(12 + statePayload.size)
        pkt[0] = PACKET_FEEDBACK_STATE.toByte()
        putShortBe(pkt, 1, seqNum and 0xffff)
        pkt[3] = 0
        System.arraycopy(statePayload, 0, pkt, 12, statePayload.size)
        encryptAndSendFeedback(pkt)
    }

    fun sendFeedbackHistory(seqNum: Int, eventCount: Int, historyPayload: ByteArray) {
        val pkt = ByteArray(12 + historyPayload.size)
        pkt[0] = PACKET_FEEDBACK_HISTORY.toByte()
        putShortBe(pkt, 1, seqNum and 0xffff)
        pkt[3] = (if (eventCount > 0) eventCount - 1 else 0).toByte()
        System.arraycopy(historyPayload, 0, pkt, 12, historyPayload.size)
        encryptAndSendFeedback(pkt)
    }

    private fun encryptAndSendFeedback(pkt: ByteArray) {
        synchronized(localCryptLock) {
            val crypt = gkCryptLocal ?: return
            val payloadSize = pkt.size - 12
            val keyPos = advanceLocalKeyPosLocked(payloadSize + GkCrypt.BLOCK_SIZE)
            crypt.cryptInPlace(keyPos + GkCrypt.BLOCK_SIZE, pkt, 12, payloadSize)
            putIntBe(pkt, 4, keyPos.toInt())
            putIntBe(pkt, 8, 0)
            val mac = crypt.computeGmac(keyPos, pkt, pkt.size)
            System.arraycopy(mac, 0, pkt, 8, GkCrypt.GMAC_SIZE)
            sendRaw(pkt)
        }
    }

    private fun sendDataAck(cumulativeSeq: Int) {
        val totalSize = 1 + MSG_HEADER_SIZE + 12
        val keyPos = advanceLocalKeyPos(totalSize)
        val pkt = ByteArray(totalSize)
        pkt[0] = PACKET_CONTROL.toByte()
        writeMessageHeader(pkt, 1, remoteTag, keyPos, CHUNK_DATA_ACK, 0, 12)
        val base = 1 + MSG_HEADER_SIZE
        putIntBe(pkt, base, cumulativeSeq)
        putIntBe(pkt, base + 4, A_RWND)
        putShortBe(pkt, base + 8, 0)
        putShortBe(pkt, base + 10, 0)
        signAndSend(pkt, keyPos)
    }

    private fun sendInit() {
        val pkt = ByteArray(1 + MSG_HEADER_SIZE + 16)
        pkt[0] = PACKET_CONTROL.toByte()
        writeMessageHeader(pkt, 1, 0, 0L, CHUNK_INIT, 0, 16)
        val pl = 1 + MSG_HEADER_SIZE
        putIntBe(pkt, pl, localTag)
        putIntBe(pkt, pl + 4, A_RWND)
        putShortBe(pkt, pl + 8, STREAMS)
        putShortBe(pkt, pl + 10, STREAMS)
        putIntBe(pkt, pl + 12, localSeqNum)
        sendRaw(pkt)
    }

    private fun sendCookie(cookie: ByteArray) {
        val pkt = ByteArray(1 + MSG_HEADER_SIZE + COOKIE_SIZE)
        pkt[0] = PACKET_CONTROL.toByte()
        writeMessageHeader(pkt, 1, remoteTag, 0L, CHUNK_COOKIE, 0, COOKIE_SIZE)
        System.arraycopy(cookie, 0, pkt, 1 + MSG_HEADER_SIZE, COOKIE_SIZE)
        sendRaw(pkt)
    }

    private fun recvHandshakePacket(expectedChunk: Int): ByteArray? {
        val sock = socket ?: return null
        val buf = ByteArray(512)
        val deadline = System.currentTimeMillis() + sock.soTimeout
        while (System.currentTimeMillis() < deadline) {
            val dp = DatagramPacket(buf, buf.size)
            try {
                sock.receive(dp)
                if (dp.length < 1 + MSG_HEADER_SIZE) continue
                if ((buf[0].toInt() and 0x0f) != PACKET_CONTROL) continue
                val tag = getIntBe(buf, 1)
                if (tag != localTag) continue
                val chunkType = buf[1 + 0x0c].toInt() and 0xff
                val chunkSize = getShortBe(buf, 1 + 0x0e)
                if (chunkType != expectedChunk) continue
                val payloadLen = chunkSize - 4
                if (payloadLen < 0 || dp.length < 1 + MSG_HEADER_SIZE + payloadLen) continue
                return buf.copyOfRange(1 + MSG_HEADER_SIZE, 1 + MSG_HEADER_SIZE + payloadLen)
            } catch (_: SocketTimeoutException) {
                return null
            }
        }
        return null
    }

    private fun recvLoop() {
        val buf = ByteArray(2048)
        try {
            while (running.get()) {
                val sock = socket ?: break
                if (gkCryptRemote != null && postponedPackets.isNotEmpty()) {
                    val copy = postponedPackets.toList()
                    postponedPackets.clear()
                    for (p in copy) handlePacket(p)
                }
                val dp = DatagramPacket(buf, buf.size)
                try {
                    sock.receive(dp)
                    if (dp.length <= 0) continue
                    handlePacket(buf.copyOf(dp.length))
                } catch (_: SocketTimeoutException) {
                    flushVideoReorderQueue()
                }
            }
        } catch (e: Exception) {
            if (running.get()) onLog("Takion($port) recv ended: ${e.message}")
        } finally {
            if (running.get()) {
                running.set(false)
                onDisconnect()
            }
        }
    }

    private fun resendLoop() {
        while (running.get()) {
            try {
                Thread.sleep(150)
            } catch (_: InterruptedException) {
                break
            }
            val now = System.currentTimeMillis()
            val toResend = ArrayList<ByteArray>()
            synchronized(sendBufLock) {
                val it = unackedSendBuffer.entries.iterator()
                while (it.hasNext()) {
                    val entry = it.next().value
                    if (now - entry.lastSentMs >= 300) {
                        if (entry.retries >= 10) {
                            it.remove()
                        } else {
                            entry.retries++
                            entry.lastSentMs = now
                            toResend.add(entry.packet)
                        }
                    }
                }
            }
            for (pkt in toResend) sendRaw(pkt)
        }
    }

    private fun handlePacket(pkt: ByteArray) {
        val baseType = pkt[0].toInt() and 0x0f
        if (!verifyRemoteMac(baseType, pkt)) return

        when (baseType) {
            PACKET_CONTROL -> handleControlPacket(pkt)
            PACKET_VIDEO, PACKET_AUDIO -> {
                if (enableCrypt && gkCryptRemote == null) {
                    if (postponedPackets.size < 32) postponedPackets.add(pkt)
                } else {
                    val av = parseAvPacket(pkt, protocolVersion, remoteKeyState) ?: return
                    if (av.isVideo && protocolVersion >= 9) {
                        enqueueVideoPacket(av)
                    } else {
                        onAvPacket(av)
                    }
                }
            }
        }
    }

    private fun handleControlPacket(pkt: ByteArray) {
        if (pkt.size < 1 + MSG_HEADER_SIZE) return
        val tag = getIntBe(pkt, 1)
        if (tag != localTag) return
        val keyPosLow = getIntBe(pkt, 1 + 8).toLong() and 0xffffffffL
        remoteKeyState.requestPos(keyPosLow, true)

        val chunkType = pkt[1 + 0x0c].toInt() and 0xff
        val chunkLen = getShortBe(pkt, 1 + 0x0e)
        val payloadLen = chunkLen - 4
        if (payloadLen < 0 || pkt.size < 1 + MSG_HEADER_SIZE + payloadLen) return
        val payload = pkt.copyOfRange(1 + MSG_HEADER_SIZE, 1 + MSG_HEADER_SIZE + payloadLen)

        when (chunkType) {
            CHUNK_DATA -> {
                if (payload.size < 9) return
                val seqNum = getIntBe(payload, 0)
                if (seq32Compare(seqNum, remoteExpectedSeq) < 0) {
                    sendDataAck(remoteExpectedSeq - 1)
                    return
                }
                dataReorderQueue[seqNum] = payload
                var acked = false
                var lastSeq = remoteExpectedSeq - 1
                while (true) {
                    val next = dataReorderQueue.remove(remoteExpectedSeq) ?: break
                    lastSeq = remoteExpectedSeq
                    remoteExpectedSeq++
                    acked = true
                    val dataType = next[8].toInt() and 0xff
                    val body = next.copyOfRange(9, next.size)
                    onData(dataType, body)
                }
                if (acked) sendDataAck(lastSeq)
            }
            CHUNK_DATA_ACK -> {
                if (payload.size < 12) return
                val cumSeq = getIntBe(payload, 0)
                val ackedSeqs = ArrayList<Int>()
                synchronized(sendBufLock) {
                    val it = unackedSendBuffer.keys.iterator()
                    while (it.hasNext()) {
                        val s = it.next()
                        if (seq32Compare(s, cumSeq) <= 0) {
                            ackedSeqs.add(s)
                            it.remove()
                        }
                    }
                }
                for (s in ackedSeqs) onDataAck(s)
            }
        }
    }

    private fun verifyRemoteMac(baseType: Int, pkt: ByteArray): Boolean {
        val crypt = gkCryptRemote ?: return true
        val macOff = macOffset(baseType)
        val kpOff = keyPosOffset(baseType)
        if (macOff < 0 || kpOff < 0 || pkt.size < maxOf(macOff + 4, kpOff + 4)) return false

        val kpLow = getIntBe(pkt, kpOff).toLong() and 0xffffffffL
        val keyPos = remoteKeyState.requestPos(kpLow, false)
        val receivedMac = pkt.copyOfRange(macOff, macOff + 4)

        val computed = computePacketMac(crypt, baseType, pkt, keyPos)
        if (!receivedMac.contentEquals(computed)) {
            onLog("Takion($port) GMAC mismatch type=$baseType keyPos=$keyPos")
            return false
        }
        remoteKeyState.commit(keyPos)
        return true
    }

    private fun signAndSend(pkt: ByteArray, keyPos: Long) {
        synchronized(localCryptLock) {
            val crypt = gkCryptLocal
            val baseType = pkt[0].toInt() and 0x0f
            val macOff = macOffset(baseType)
            if (macOff >= 0) {
                if (crypt != null) {
                    val mac = computePacketMac(crypt, baseType, pkt, keyPos)
                    System.arraycopy(mac, 0, pkt, macOff, 4)
                } else {
                    putIntBe(pkt, macOff, 0)
                }
            }
            sendRaw(pkt)
        }
    }

    private fun computePacketMac(crypt: GkCrypt, baseType: Int, pkt: ByteArray, keyPos: Long): ByteArray {
        val macOff = macOffset(baseType)
        val kpOff = keyPosOffset(baseType)
        val savedMac = pkt.copyOfRange(macOff, macOff + 4)
        putIntBe(pkt, macOff, 0)
        var savedKp: ByteArray? = null
        if (baseType == PACKET_CONTROL || baseType == PACKET_CONGESTION) {
            savedKp = pkt.copyOfRange(kpOff, kpOff + 4)
            putIntBe(pkt, kpOff, 0)
        }
        val tag = crypt.computeGmac(keyPos, pkt, pkt.size)
        if (savedKp != null) System.arraycopy(savedKp, 0, pkt, kpOff, 4)
        System.arraycopy(savedMac, 0, pkt, macOff, 4)
        return tag
    }

    private fun advanceLocalKeyPos(dataSize: Int): Long =
        synchronized(localCryptLock) { advanceLocalKeyPosLocked(dataSize) }

    private fun advanceLocalKeyPosLocked(dataSize: Int): Long {
        if (gkCryptLocal == null) return 0L
        val step = dataSize + (dataSize % GkCrypt.BLOCK_SIZE)
        val cur = localKeyPos
        localKeyPos += step.toLong()
        return cur
    }

    private fun macOffset(baseType: Int): Int = when (baseType) {
        PACKET_CONTROL -> 5
        PACKET_VIDEO, PACKET_AUDIO -> 0x0a
        PACKET_CONGESTION -> 7
        else -> -1
    }

    private fun keyPosOffset(baseType: Int): Int = when (baseType) {
        PACKET_CONTROL -> 9
        PACKET_VIDEO, PACKET_AUDIO -> 0x0e
        PACKET_CONGESTION -> 0x0b
        else -> -1
    }

    private fun writeMessageHeader(
        buf: ByteArray,
        offset: Int,
        tag: Int,
        keyPos: Long,
        chunkType: Int,
        chunkFlags: Int,
        payloadDataSize: Int
    ) {
        putIntBe(buf, offset, tag)
        putIntBe(buf, offset + 4, 0)
        putIntBe(buf, offset + 8, keyPos.toInt())
        buf[offset + 0x0c] = chunkType.toByte()
        buf[offset + 0x0d] = chunkFlags.toByte()
        putShortBe(buf, offset + 0x0e, payloadDataSize + 4)
    }

    private fun enqueueVideoPacket(av: TakionAvPacket) {
        val seq = av.packetIndex and 0xffff
        if (!videoQueueInitialized) {
            videoQueueInitialized = true
            videoExpectedSeq = (seq - av.unitIndex) and 0xffff
            videoHeadWaitStartNs = 0L
        }
        val diff = seq16Compare(seq, videoExpectedSeq)
        if (diff < 0) return // late packet already skipped
        if (diff > 1024) {
            // Large discontinuity: resync window
            videoReorderQueue.clear()
            videoExpectedSeq = seq
            videoHeadWaitStartNs = 0L
        }
        videoReorderQueue[seq] = av
        flushVideoReorderQueue()
    }

    private fun flushVideoReorderQueue() {
        if (!videoQueueInitialized || videoReorderQueue.isEmpty()) return
        val now = System.nanoTime()
        while (true) {
            var progressed = false
            while (true) {
                val pkt = videoReorderQueue.remove(videoExpectedSeq) ?: break
                videoExpectedSeq = (videoExpectedSeq + 1) and 0xffff
                progressed = true
                onAvPacket(pkt)
            }
            if (progressed) videoHeadWaitStartNs = 0L
            if (videoReorderQueue.isEmpty()) break

            val overflow = videoReorderQueue.size >= 256
            if (videoHeadWaitStartNs == 0L) {
                videoHeadWaitStartNs = now
                if (!overflow) break
            }
            val waitedNs = now - videoHeadWaitStartNs
            if (!overflow && waitedNs < 14_000_000L) break

            // Skip missing gap to the earliest buffered packet
            val nextSeq = videoReorderQueue.firstKey()
            videoExpectedSeq = nextSeq
            videoHeadWaitStartNs = 0L
        }
    }

    private fun seq32Compare(a: Int, b: Int): Int = a - b
    private fun seq16Compare(a: Int, b: Int): Int = ((a - b).toShort()).toInt()

    internal object PacketCodec {
        fun parseAvPacket(buf: ByteArray, version: Int, keyState: KeyPosState): TakionAvPacket? {
            if (buf.size < 20) return null
            val baseType = buf[0].toInt() and 0x0f
            if (baseType != PACKET_VIDEO && baseType != PACKET_AUDIO) return null
            val isVideo = baseType == PACKET_VIDEO
            val usesNaluInfo = ((buf[0].toInt() ushr 4) and 1) != 0

            if (version == 7) {
                var off = 0x12
                val pktIdx = getShortBe(buf, 1)
                val frameIdx = getShortBe(buf, 3)
                val dw2 = getIntBe(buf, 5)
                val unitIdx = (dw2 ushr 21) and 0x7ff
                val unitsTotal = ((dw2 ushr 10) and 0x7ff) + 1
                val unitsFec = dw2 and 0x3ff
                val codec = buf[9].toInt() and 0xff
                val kp = getIntBe(buf, 0x0e).toLong() and 0xffffffffL
                var adaptiveIdx = 0
                if (isVideo) {
                    if (buf.size < off + 3) return null
                    adaptiveIdx = (buf[off + 2].toInt() and 0xff) ushr 5
                    off += 3
                }
                if (usesNaluInfo) off += 3
                if (off > buf.size) return null
                return TakionAvPacket(
                    isVideo = isVideo,
                    isHaptics = false,
                    usesNaluInfoStructs = usesNaluInfo,
                    packetIndex = pktIdx,
                    frameIndex = frameIdx,
                    unitIndex = unitIdx,
                    unitsInFrameTotal = unitsTotal,
                    unitsInFrameFec = unitsFec,
                    codec = codec,
                    adaptiveStreamIndex = adaptiveIdx,
                    keyPos = kp,
                    data = buf.copyOfRange(off, buf.size)
                )
            }

            // Takion v12 (PS5) / v9
            val v12 = version >= 12
            val minHeader = if (v12) (if (isVideo) 0x17 else 0x13) else (if (isVideo) 0x17 else 0x12)
            if (buf.size - 1 < minHeader + 1) return null

            val pktIdx = getShortBe(buf, 1)
            val frameIdx = getShortBe(buf, 3)
            val dw2 = getIntBe(buf, 5)
            val unitIdx: Int
            val unitsTotal: Int
            val unitsFec: Int
            if (isVideo) {
                unitIdx = (dw2 ushr 21) and 0x7ff
                unitsTotal = ((dw2 ushr 10) and 0x7ff) + 1
                unitsFec = dw2 and 0x3ff
            } else {
                unitIdx = (dw2 ushr 24) and 0xff
                unitsTotal = ((dw2 ushr 16) and 0xff) + 1
                unitsFec = dw2 and 0xffff
            }
            val codec = buf[9].toInt() and 0xff
            val kpLow = getIntBe(buf, 1 + 0x0d).toLong() and 0xffffffffL
            val keyPos = keyState.requestPos(kpLow, true)

            var off = 1 + 0x11
            var adaptiveIdx = 0
            if (isVideo) {
                adaptiveIdx = (buf[off + 2].toInt() and 0xff) ushr 5
                off += 3
            } else {
                off += 1
            }
            if (usesNaluInfo) off += 3

            var isHaptics = false
            if (v12 && !isVideo) {
                isHaptics = (buf[off].toInt() and 0xff) == 0x02
                off += 1
            }
            if (off > buf.size) return null

            return TakionAvPacket(
                isVideo = isVideo,
                isHaptics = isHaptics,
                usesNaluInfoStructs = usesNaluInfo,
                packetIndex = pktIdx,
                frameIndex = frameIdx,
                unitIndex = unitIdx,
                unitsInFrameTotal = unitsTotal,
                unitsInFrameFec = unitsFec,
                codec = codec,
                adaptiveStreamIndex = adaptiveIdx,
                keyPos = keyPos,
                data = buf.copyOfRange(off, buf.size)
            )
        }
    }

    private fun parseAvPacket(buf: ByteArray, version: Int, keyState: KeyPosState): TakionAvPacket? =
        PacketCodec.parseAvPacket(buf, version, keyState)
}

internal fun putIntBe(buf: ByteArray, off: Int, v: Int) {
    buf[off] = ((v ushr 24) and 0xff).toByte()
    buf[off + 1] = ((v ushr 16) and 0xff).toByte()
    buf[off + 2] = ((v ushr 8) and 0xff).toByte()
    buf[off + 3] = (v and 0xff).toByte()
}

internal fun putShortBe(buf: ByteArray, off: Int, v: Int) {
    buf[off] = ((v ushr 8) and 0xff).toByte()
    buf[off + 1] = (v and 0xff).toByte()
}

internal fun getIntBe(buf: ByteArray, off: Int): Int =
    ((buf[off].toInt() and 0xff) shl 24) or
        ((buf[off + 1].toInt() and 0xff) shl 16) or
        ((buf[off + 2].toInt() and 0xff) shl 8) or
        (buf[off + 3].toInt() and 0xff)

internal fun getShortBe(buf: ByteArray, off: Int): Int =
    ((buf[off].toInt() and 0xff) shl 8) or (buf[off + 1].toInt() and 0xff)
