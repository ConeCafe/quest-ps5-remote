package com.questps5.remote.protocol

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets

/**
 * Zero-dependency Protobuf wire encoder/decoder implementing the exact PS5 Takion schema.
 */
object ProtoWire {
    // Wire types
    private const val WIRE_VARINT = 0
    private const val WIRE_FIXED64 = 1
    private const val WIRE_LEN = 2
    private const val WIRE_FIXED32 = 5

    // TakionMessage.PayloadType
    const val TYPE_BIG = 0
    const val TYPE_BANG = 1
    const val TYPE_HEARTBEAT = 3
    const val TYPE_CORRUPTFRAME = 5
    const val TYPE_DISCONNECT = 8
    const val TYPE_SENKUSHA = 12
    const val TYPE_STREAMINFO = 13
    const val TYPE_STREAMINFOACK = 14
    const val TYPE_CONNECTIONQUALITY = 16
    const val TYPE_CONTROLLERCONNECTION = 21
    const val TYPE_IDRREQUEST = 25
    const val TYPE_TAKIONPROTOCOLREQUEST = 31
    const val TYPE_TAKIONPROTOCOLREQUESTACK = 32

    // ControllerConnectionPayload.ControllerType
    const val CTRL_DUALSHOCK4 = 2
    const val CTRL_DUALSENSE = 6

    // SenkushaPayload.Command
    const val SENKUSHA_ECHO = 0
    const val SENKUSHA_MTU = 1
    const val SENKUSHA_CLIENT_MTU = 4

    class Writer {
        private val out = ByteArrayOutputStream()

        fun writeVarint(field: Int, value: Long) {
            writeTag(field, WIRE_VARINT)
            writeRawVarint(value)
        }

        fun writeBool(field: Int, value: Boolean) = writeVarint(field, if (value) 1L else 0L)

        fun writeBytes(field: Int, data: ByteArray) {
            writeTag(field, WIRE_LEN)
            writeRawVarint(data.size.toLong())
            out.write(data)
        }

        fun writeString(field: Int, value: String) =
            writeBytes(field, value.toByteArray(StandardCharsets.UTF_8))

        fun writeMessage(field: Int, block: Writer.() -> Unit) {
            val child = Writer().apply(block).toByteArray()
            writeBytes(field, child)
        }

        fun toByteArray(): ByteArray = out.toByteArray()

        private fun writeTag(field: Int, wireType: Int) {
            writeRawVarint(((field shl 3) or wireType).toLong())
        }

        private fun writeRawVarint(v: Long) {
            var cur = v
            while ((cur and 0x7fL.inv()) != 0L) {
                out.write(((cur and 0x7fL) or 0x80L).toInt())
                cur = cur ushr 7
            }
            out.write((cur and 0x7fL).toInt())
        }
    }

    class Reader(private val buf: ByteArray, private var pos: Int = 0, private val end: Int = buf.size) {
        fun hasNext(): Boolean = pos < end

        fun nextTag(): Pair<Int, Int> {
            val key = readVarint().toInt()
            return (key ushr 3) to (key and 0x07)
        }

        fun readVarint(): Long {
            var shift = 0
            var result = 0L
            while (pos < end && shift < 64) {
                val b = buf[pos++].toInt() and 0xff
                result = result or ((b and 0x7f).toLong() shl shift)
                if ((b and 0x80) == 0) return result
                shift += 7
            }
            throw IllegalArgumentException("Truncated or malformed varint")
        }

        fun readBytes(): ByteArray {
            val len = readVarint().toInt()
            require(len >= 0 && pos + len <= end) { "Invalid length-delimited field length $len" }
            val slice = buf.copyOfRange(pos, pos + len)
            pos += len
            return slice
        }

        fun readString(): String = String(readBytes(), StandardCharsets.UTF_8)

        fun skip(wireType: Int) {
            when (wireType) {
                WIRE_VARINT -> readVarint()
                WIRE_FIXED64 -> pos = minOf(end, pos + 8)
                WIRE_LEN -> {
                    val len = readVarint().toInt()
                    pos = minOf(end, pos + len)
                }
                WIRE_FIXED32 -> pos = minOf(end, pos + 4)
                else -> throw IllegalArgumentException("Unsupported wire type $wireType")
            }
        }
    }

    // ---- Encoders ----

    fun encodeBig(
        clientVersion: Int,
        sessionKey: String,
        launchSpecB64: String,
        ecdhPubKey: ByteArray?,
        ecdhSig: ByteArray?,
        encryptedKey: ByteArray = ByteArray(4)
    ): ByteArray = Writer().apply {
        writeVarint(1, TYPE_BIG.toLong())
        writeMessage(2) {
            writeVarint(1, clientVersion.toLong())
            writeString(2, sessionKey)
            writeString(3, launchSpecB64)
            writeBytes(4, encryptedKey)
            if (ecdhPubKey != null) writeBytes(5, ecdhPubKey)
            if (ecdhSig != null) writeBytes(6, ecdhSig)
        }
    }.toByteArray()

    fun encodeStreamInfoAck(): ByteArray = Writer().apply {
        writeVarint(1, TYPE_STREAMINFOACK.toLong())
    }.toByteArray()

    fun encodeControllerConnection(enableDualSense: Boolean): ByteArray = Writer().apply {
        writeVarint(1, TYPE_CONTROLLERCONNECTION.toLong())
        writeMessage(22) {
            writeBool(2, true)
            writeVarint(3, (if (enableDualSense) CTRL_DUALSENSE else CTRL_DUALSHOCK4).toLong())
        }
    }.toByteArray()

    fun encodeMicStreamInfo(): ByteArray {
        val audioHeader = ByteArray(14)
        audioHeader[0] = 1   // channels (or bits per save order: bits=16, channels=1 -> wire matches Chiaki)
        audioHeader[1] = 16
        // big-endian rate=48000, frameSize=480, unknown=1
        putIntBe(audioHeader, 2, 48000)
        putIntBe(audioHeader, 6, 480)
        putIntBe(audioHeader, 10, 1)
        return Writer().apply {
            writeVarint(1, TYPE_STREAMINFO.toLong())
            writeMessage(15) {
                writeBytes(2, audioHeader)
            }
        }.toByteArray()
    }

    fun encodeHeartbeat(): ByteArray = Writer().apply {
        writeVarint(1, TYPE_HEARTBEAT.toLong())
    }.toByteArray()

    fun encodeDisconnect(reason: String = "Client Disconnecting"): ByteArray = Writer().apply {
        writeVarint(1, TYPE_DISCONNECT.toLong())
        writeMessage(10) {
            writeString(1, reason)
        }
    }.toByteArray()

    fun encodeCorruptFrame(start: Int, end: Int): ByteArray = Writer().apply {
        writeVarint(1, TYPE_CORRUPTFRAME.toLong())
        writeMessage(6) {
            writeVarint(1, (start and 0xffff).toLong())
            writeVarint(2, (end and 0xffff).toLong())
        }
    }.toByteArray()

    fun encodeIdrRequest(): ByteArray = Writer().apply {
        writeVarint(1, TYPE_IDRREQUEST.toLong())
    }.toByteArray()

    fun encodeTakionProtocolRequest(version: Int): ByteArray = Writer().apply {
        writeVarint(1, TYPE_TAKIONPROTOCOLREQUEST.toLong())
        writeMessage(31) {
            writeVarint(1, version.toLong())
        }
    }.toByteArray()

    fun encodeSenkushaEcho(state: Boolean): ByteArray = Writer().apply {
        writeVarint(1, TYPE_SENKUSHA.toLong())
        writeMessage(14) {
            writeVarint(1, SENKUSHA_ECHO.toLong())
            writeMessage(2) { writeBool(1, state) }
        }
    }.toByteArray()

    fun encodeSenkushaMtu(id: Int, mtuReq: Int, num: Int = 1): ByteArray = Writer().apply {
        writeVarint(1, TYPE_SENKUSHA.toLong())
        writeMessage(14) {
            writeVarint(1, SENKUSHA_MTU.toLong())
            writeMessage(3) {
                writeVarint(1, id.toLong())
                writeVarint(2, mtuReq.toLong())
                writeVarint(4, num.toLong())
            }
        }
    }.toByteArray()

    fun encodeSenkushaClientMtu(id: Int, mtuReq: Int, state: Boolean, mtuDown: Int): ByteArray = Writer().apply {
        writeVarint(1, TYPE_SENKUSHA.toLong())
        writeMessage(14) {
            writeVarint(1, SENKUSHA_CLIENT_MTU.toLong())
            writeMessage(5) {
                writeVarint(1, id.toLong())
                writeVarint(2, mtuReq.toLong())
                writeBool(3, state)
                writeVarint(4, mtuDown.toLong())
            }
        }
    }.toByteArray()

    // ---- Decoders ----

    data class BangMessage(
        val serverVersion: Int,
        val token: Int,
        val encryptedKeyAccepted: Boolean,
        val versionAccepted: Boolean,
        val sessionKey: String,
        val ecdhPubKey: ByteArray?,
        val ecdhSig: ByteArray?
    )

    data class VideoProfileHeader(
        val width: Int,
        val height: Int,
        val header: ByteArray
    )

    data class AudioStreamHeader(
        val channels: Int,
        val bits: Int,
        val rate: Int,
        val frameSize: Int
    )

    data class StreamInfoMessage(
        val resolutions: List<VideoProfileHeader>,
        val audioHeader: AudioStreamHeader?
    )

    data class DecodedTakionMessage(
        val type: Int,
        val bang: BangMessage? = null,
        val streamInfo: StreamInfoMessage? = null,
        val disconnectReason: String? = null,
        val protocolAckVersion: Int? = null,
        val senkushaCommand: Int? = null,
        val senkushaClientMtuId: Int? = null
    )

    fun decodeTakionMessage(data: ByteArray): DecodedTakionMessage {
        val r = Reader(data)
        var type = -1
        var bang: BangMessage? = null
        var streamInfo: StreamInfoMessage? = null
        var disconnectReason: String? = null
        var protocolAckVersion: Int? = null
        var senkushaCmd: Int? = null
        var senkushaClientMtuId: Int? = null

        while (r.hasNext()) {
            val (field, wire) = r.nextTag()
            when (field) {
                1 -> type = r.readVarint().toInt()
                3 -> bang = decodeBang(r.readBytes())
                10 -> disconnectReason = decodeDisconnect(r.readBytes())
                14 -> {
                    val (cmd, id) = decodeSenkusha(r.readBytes())
                    senkushaCmd = cmd
                    senkushaClientMtuId = id
                }
                15 -> streamInfo = decodeStreamInfo(r.readBytes())
                32 -> {
                    val sub = Reader(r.readBytes())
                    while (sub.hasNext()) {
                        val (sf, sw) = sub.nextTag()
                        if (sf == 1) protocolAckVersion = sub.readVarint().toInt() else sub.skip(sw)
                    }
                }
                else -> r.skip(wire)
            }
        }
        return DecodedTakionMessage(
            type = type,
            bang = bang,
            streamInfo = streamInfo,
            disconnectReason = disconnectReason,
            protocolAckVersion = protocolAckVersion,
            senkushaCommand = senkushaCmd,
            senkushaClientMtuId = senkushaClientMtuId
        )
    }

    private fun decodeBang(data: ByteArray): BangMessage {
        val r = Reader(data)
        var serverVersion = 0
        var token = 0
        var encAccepted = false
        var verAccepted = false
        var sessionKey = ""
        var ecdhPub: ByteArray? = null
        var ecdhSig: ByteArray? = null
        while (r.hasNext()) {
            val (field, wire) = r.nextTag()
            when (field) {
                1 -> serverVersion = r.readVarint().toInt()
                2 -> token = r.readVarint().toInt()
                3 -> encAccepted = r.readVarint() != 0L
                4 -> verAccepted = r.readVarint() != 0L
                5 -> sessionKey = r.readString()
                8 -> ecdhPub = r.readBytes()
                9 -> ecdhSig = r.readBytes()
                else -> r.skip(wire)
            }
        }
        return BangMessage(serverVersion, token, encAccepted, verAccepted, sessionKey, ecdhPub, ecdhSig)
    }

    private fun decodeDisconnect(data: ByteArray): String {
        val r = Reader(data)
        var reason = ""
        while (r.hasNext()) {
            val (field, wire) = r.nextTag()
            if (field == 1) reason = r.readString() else r.skip(wire)
        }
        return reason
    }

    private fun decodeSenkusha(data: ByteArray): Pair<Int, Int?> {
        val r = Reader(data)
        var cmd = -1
        var clientMtuId: Int? = null
        while (r.hasNext()) {
            val (field, wire) = r.nextTag()
            when (field) {
                1 -> cmd = r.readVarint().toInt()
                5 -> {
                    val sub = Reader(r.readBytes())
                    while (sub.hasNext()) {
                        val (sf, sw) = sub.nextTag()
                        if (sf == 1) clientMtuId = sub.readVarint().toInt() else sub.skip(sw)
                    }
                }
                else -> r.skip(wire)
            }
        }
        return cmd to clientMtuId
    }

    private fun decodeStreamInfo(data: ByteArray): StreamInfoMessage {
        val r = Reader(data)
        val resolutions = ArrayList<VideoProfileHeader>()
        var audioHeader: AudioStreamHeader? = null
        while (r.hasNext()) {
            val (field, wire) = r.nextTag()
            when (field) {
                1 -> resolutions.add(decodeResolution(r.readBytes()))
                2 -> {
                    val raw = r.readBytes()
                    if (raw.size >= 14) {
                        audioHeader = AudioStreamHeader(
                            channels = raw[0].toInt() and 0xff,
                            bits = raw[1].toInt() and 0xff,
                            rate = getIntBe(raw, 2),
                            frameSize = getIntBe(raw, 6)
                        )
                    }
                }
                else -> r.skip(wire)
            }
        }
        return StreamInfoMessage(resolutions, audioHeader)
    }

    private fun decodeResolution(data: ByteArray): VideoProfileHeader {
        val r = Reader(data)
        var w = 0
        var h = 0
        var hdr = ByteArray(0)
        while (r.hasNext()) {
            val (field, wire) = r.nextTag()
            when (field) {
                1 -> w = r.readVarint().toInt()
                2 -> h = r.readVarint().toInt()
                3 -> hdr = r.readBytes()
                else -> r.skip(wire)
            }
        }
        return VideoProfileHeader(w, h, hdr)
    }

    private fun putIntBe(buf: ByteArray, off: Int, v: Int) {
        buf[off] = ((v ushr 24) and 0xff).toByte()
        buf[off + 1] = ((v ushr 16) and 0xff).toByte()
        buf[off + 2] = ((v ushr 8) and 0xff).toByte()
        buf[off + 3] = (v and 0xff).toByte()
    }

    private fun getIntBe(buf: ByteArray, off: Int): Int =
        ((buf[off].toInt() and 0xff) shl 24) or
            ((buf[off + 1].toInt() and 0xff) shl 16) or
            ((buf[off + 2].toInt() and 0xff) shl 8) or
            (buf[off + 3].toInt() and 0xff)
}
