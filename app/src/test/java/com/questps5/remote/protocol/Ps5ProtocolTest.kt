package com.questps5.remote.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.SecureRandom

class Ps5ProtocolTest {

    @Test
    fun discoveryParsesRealPs5Response() {
        val raw = "HTTP/1.1 200 Ok\r\n" +
            "host-id:001122334455\r\n" +
            "host-type:PS5\r\n" +
            "host-name:PS5-Test\r\n" +
            "host-request-port:997\r\n" +
            "device-discovery-protocol-version:00030010\r\n" +
            "system-version:14420001\r\n"
        val console = Ps5Discovery.parseSearchResponse("192.168.1.100", raw)
        assertNotNull(console)
        assertEquals("PS5-Test", console!!.hostName)
        assertEquals("001122334455", console.hostId)
        assertEquals(ConsoleState.READY, console.state)
        assertEquals("14420001", console.systemVersion)
    }

    @Test
    fun rpCryptPs5RegistrationAndAuthRoundTrip() {
        val amb = ByteArray(16) { (it + 1).toByte() }
        val regCrypt = RpCrypt.forPs5Registration(amb, key0Offset = 1, pin = 12345678)
        val plain = "Client-Type: test\r\nNp-AccountId: AAAAAAAAAAA=\r\n".toByteArray()
        val enc = regCrypt.encrypt(0L, plain)
        assertArrayEquals(plain, regCrypt.decrypt(0L, enc))

        val aero = RpCrypt.computePs5Aeropause(8, amb)
        assertEquals(16, aero.size)

        val nonce = ByteArray(16) { (0x80 + it).toByte() }
        val morning = ByteArray(16) { (0x20 + it * 3).toByte() }
        val authCrypt = RpCrypt.forPs5Auth(nonce, morning)
        val msg = "Hello PS5 Ctrl".toByteArray()
        assertArrayEquals(msg, authCrypt.decrypt(5L, authCrypt.encrypt(5L, msg)))
    }

    @Test
    fun secp256k1EcdhSharedSecretMatchesBothSides() {
        val alice = Secp256k1Ecdh.generate()
        val bob = Secp256k1Ecdh.generate()
        val alicePub = alice.publicKeyUncompressed()
        val bobPub = bob.publicKeyUncompressed()
        assertEquals(65, alicePub.size)
        assertEquals(0x04.toByte(), alicePub[0])

        val s1 = alice.deriveSharedSecret(bobPub)
        val s2 = bob.deriveSharedSecret(alicePub)
        assertEquals(32, s1.size)
        assertArrayEquals(s1, s2)

        val hk = ByteArray(16) { it.toByte() }
        assertEquals(32, alice.signPublicKey(hk).size)
    }

    @Test
    fun gkCryptKeystreamAndGmacAcrossRefreshBoundary() {
        val hk = ByteArray(16) { (0x10 + it).toByte() }
        val secret = ByteArray(32) { (0x50 + it).toByte() }
        val enc = GkCrypt(2, hk, secret)
        val dec = GkCrypt(2, hk, secret)

        val payload = ByteArray(137) { (it * 7).toByte() }
        val buf = payload.copyOf()
        enc.cryptInPlace(37L, buf)
        dec.cryptInPlace(37L, buf)
        assertArrayEquals(payload, buf)

        // Verify GMAC across key refresh boundary (45000)
        val macBefore = enc.computeGmac(1024L, payload)
        val macAfter = enc.computeGmac(90500L, payload)
        val macBeforeCheck = dec.computeGmac(1024L, payload)
        val macAfterCheck = dec.computeGmac(90500L, payload)
        assertEquals(4, macBefore.size)
        assertArrayEquals(macBefore, macBeforeCheck)
        assertArrayEquals(macAfter, macAfterCheck)
    }

    @Test
    fun cauchyFecRecoversThreeErasedUnits() {
        val k = 10
        val m = 3
        val unitSize = 512
        val rnd = SecureRandom()
        val orig = Array(k + m) { i ->
            ByteArray(unitSize).also { if (i < k) rnd.nextBytes(it) }
        }
        CauchyFec.encode(orig, k, m, unitSize)

        val work = Array(k + m) { i -> orig[i].copyOf() }
        val present = BooleanArray(k + m) { true }
        // Erase 3 source units
        for (drop in intArrayOf(0, 4, 9)) {
            work[drop].fill(0)
            present[drop] = false
        }

        assertTrue(CauchyFec.decode(work, present, k, m, unitSize))
        for (i in 0 until k) {
            assertArrayEquals("Unit $i mismatch", orig[i], work[i])
        }
    }

    @Test
    fun protoWireEncodesAndDecodesBangAndStreamInfo() {
        // Encode synthetic BANG wire message and decode it back
        val pubKey = ByteArray(65) { 0x04 }
        val sig = ByteArray(32) { 0x11 }
        val bangWire = ProtoWire.Writer().apply {
            writeVarint(1, ProtoWire.TYPE_BANG.toLong())
            writeMessage(3) {
                writeVarint(1, 12)
                writeVarint(2, 99)
                writeBool(3, true)
                writeBool(4, true)
                writeString(5, "SESSION_ABC")
                writeBytes(8, pubKey)
                writeBytes(9, sig)
            }
        }.toByteArray()

        val decoded = ProtoWire.decodeTakionMessage(bangWire)
        assertEquals(ProtoWire.TYPE_BANG, decoded.type)
        assertNotNull(decoded.bang)
        assertTrue(decoded.bang!!.versionAccepted)
        assertTrue(decoded.bang!!.encryptedKeyAccepted)
        assertArrayEquals(pubKey, decoded.bang!!.ecdhPubKey)

        // Encode synthetic STREAMINFO and decode
        val hdr = byteArrayOf(0, 0, 0, 1, 0x67, 0x42)
        val audioHdr = ByteArray(14).apply {
            this[0] = 2; this[1] = 16
            putIntBe(this, 2, 48000)
            putIntBe(this, 6, 480)
        }
        val siWire = ProtoWire.Writer().apply {
            writeVarint(1, ProtoWire.TYPE_STREAMINFO.toLong())
            writeMessage(15) {
                writeMessage(1) {
                    writeVarint(1, 1920)
                    writeVarint(2, 1080)
                    writeBytes(3, hdr)
                }
                writeBytes(2, audioHdr)
            }
        }.toByteArray()
        val siDecoded = ProtoWire.decodeTakionMessage(siWire)
        assertEquals(ProtoWire.TYPE_STREAMINFO, siDecoded.type)
        assertEquals(1, siDecoded.streamInfo!!.resolutions.size)
        assertEquals(1920, siDecoded.streamInfo!!.resolutions[0].width)
        assertEquals(48000, siDecoded.streamInfo!!.audioHeader!!.rate)
    }

    @Test
    fun registrationAccountIdParsingAndPayloadLayout() {
        val fromHex = Ps5Registration.parseAccountId("0102030405060708")
        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8), fromHex)

        val fromDec = Ps5Registration.parseAccountId("578437695752307201") // 0x0807060504030201 LE
        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8), fromDec)

        val (body, crypt) = Ps5Registration.buildRegistrationPayload(fromHex, 87654321)
        assertTrue(body.size > 0x1e0)
        val innerDec = String(crypt.decrypt(0L, body.copyOfRange(0x1e0, body.size)))
        assertTrue(innerDec.contains("Np-AccountId:"))
    }

    @Test
    fun feedbackV12AndButtonHistoryEncoding() {
        val st = ControllerState(leftX = 12345, rightY = -12345)
        val bytes = FeedbackCodec.encodeStateV12(st)
        assertEquals(FeedbackCodec.STATE_V12_SIZE, bytes.size)
        assertEquals(0xa0.toByte(), bytes[0])
        assertEquals(0x01.toByte(), bytes[0x1b])

        val crossDown = FeedbackCodec.encodeButtonEvent(ControllerState.BTN_CROSS, 0xff)!!
        assertArrayEquals(byteArrayOf(0x80.toByte(), 0x88.toByte(), 0xff.toByte()), crossDown)

        val psDown = FeedbackCodec.encodeButtonEvent(ControllerState.BTN_PS, 0xff)!!
        assertArrayEquals(byteArrayOf(0x80.toByte(), 0xae.toByte()), psDown)
    }

    @Test
    fun videoFrameAssemblerRecoversLostUnitViaFec() {
        var delivered: ByteArray? = null
        val assembler = VideoFrameAssembler(
            onProfileSelected = { _, _, _ -> },
            onVideoFrame = { data, _ -> delivered = data },
            onCorruptFrames = { _, _ -> },
            onRequestIdr = {}
        )
        assembler.setProfiles(listOf(ProtoWire.VideoProfileHeader(1920, 1080, byteArrayOf(0, 0, 0, 1))))

        val k = 3
        val m = 1
        val unitSize = 20
        val units = Array(k + m) { ByteArray(unitSize) }
        // Each source unit has 2-byte big-endian padding (=0) followed by 18 bytes of video data
        for (i in 0 until k) {
            units[i][0] = 0
            units[i][1] = 0
            for (b in 2 until unitSize) units[i][b] = (i * 20 + b).toByte()
        }
        CauchyFec.encode(units, k, m, unitSize)

        // Deliver unit 0, skip unit 1, deliver unit 2 and parity unit 3
        for (idx in intArrayOf(0, 2, 3)) {
            assembler.onPacket(
                TakionAvPacket(
                    isVideo = true,
                    isHaptics = false,
                    usesNaluInfoStructs = false,
                    packetIndex = idx,
                    frameIndex = 1,
                    unitIndex = idx,
                    unitsInFrameTotal = k + m,
                    unitsInFrameFec = m,
                    codec = 1,
                    adaptiveStreamIndex = 0,
                    keyPos = 0L,
                    data = units[idx].copyOf()
                )
            )
        }
        assertNotNull(delivered)
        assertEquals(3 * 18, delivered!!.size)
        // Verify recovered middle unit (unit 1) bytes are exact
        for (b in 2 until unitSize) {
            assertEquals((20 + b).toByte(), delivered!![18 + (b - 2)])
        }
    }

    @Test
    fun videoFrameAssemblerCountsTrailingFecPacketsWithoutFakeLoss() {
        val assembler = VideoFrameAssembler(
            onProfileSelected = { _, _, _ -> },
            onVideoFrame = { _, _ -> },
            onCorruptFrames = { _, _ -> },
            onRequestIdr = {}
        )
        assembler.setProfiles(listOf(ProtoWire.VideoProfileHeader(1920, 1080, byteArrayOf(0, 0, 0, 1))))

        val k = 3
        val m = 2
        val unitData = ByteArray(20)
        // Frame 1: send all k source units (triggers early flush), then send m trailing FEC units
        for (idx in 0 until k + m) {
            assembler.onPacket(
                TakionAvPacket(
                    isVideo = true, isHaptics = false, usesNaluInfoStructs = false,
                    packetIndex = idx, frameIndex = 1, unitIndex = idx,
                    unitsInFrameTotal = k + m, unitsInFrameFec = m,
                    codec = 1, adaptiveStreamIndex = 0, keyPos = 0L, data = unitData.copyOf()
                )
            )
        }
        // Start frame 2 so frame 1 reports its stats
        assembler.onPacket(
            TakionAvPacket(
                isVideo = true, isHaptics = false, usesNaluInfoStructs = false,
                packetIndex = k + m, frameIndex = 2, unitIndex = 0,
                unitsInFrameTotal = k + m, unitsInFrameFec = m,
                codec = 1, adaptiveStreamIndex = 0, keyPos = 0L, data = unitData.copyOf()
            )
        )
        val (rx, lost) = assembler.drainPacketStats()
        assertEquals(k + m, rx)
        assertEquals(0, lost)

        // Verify a 19-digit unsigned 64-bit decimal PSN Account ID parses to 8 bytes cleanly
        assertEquals(8, Ps5Registration.parseAccountId("1234567890123456789").size)
    }

    @Test
    fun performance1080pFecAndGkCryptThroughputAndRepeatedIvSafety() {
        // 1. 1080p-scale Cauchy FEC (k=100, m=16, 1400B units, 4 erasures)
        val k = 100
        val m = 16
        val unitSize = 1400
        val rnd = SecureRandom()
        val orig = Array(k + m) { i ->
            ByteArray(unitSize).also { if (i < k) rnd.nextBytes(it) }
        }
        CauchyFec.encode(orig, k, m, unitSize)
        val work = Array(k + m) { i -> orig[i].copyOf() }
        val present = BooleanArray(k + m) { true }
        for (drop in intArrayOf(0, 17, 53, 99)) {
            work[drop].fill(0)
            present[drop] = false
        }
        val t0 = System.nanoTime()
        assertTrue(CauchyFec.decode(work, present, k, m, unitSize))
        val fecMs = (System.nanoTime() - t0) / 1_000_000L
        for (i in 0 until k) assertArrayEquals(orig[i], work[i])
        assertTrue("1080p FEC took too long: ${fecMs}ms", fecMs < 200)

        // 2. GkCrypt 3,000 packets + repeated-IV GMAC safety
        val hk = ByteArray(16) { it.toByte() }
        val secret = ByteArray(32) { (it + 33).toByte() }
        val c1 = GkCrypt(3, hk, secret)
        val c2 = GkCrypt(3, hk, secret)
        val pkt = ByteArray(1400) { (it * 13).toByte() }
        val repeatMac1 = c1.computeGmac(128L, pkt)
        val repeatMac2 = c1.computeGmac(128L, pkt) // same keyPos back-to-back must not throw
        assertArrayEquals(repeatMac1, repeatMac2)

        var kp = 0L
        for (i in 0 until 3000) {
            val copy = pkt.copyOf()
            c1.cryptInPlace(kp, copy)
            c2.cryptInPlace(kp, copy)
            if (i % 500 == 0) assertArrayEquals(pkt, copy)
            val m1 = c1.computeGmac(kp, pkt)
            val m2 = c2.computeGmac(kp, pkt)
            if (i % 500 == 0) assertArrayEquals(m1, m2)
            kp += 1408L
        }
    }

    @Test
    fun touchpadWireEncodingAndQuestTouchMapper() {
        val down = FeedbackCodec.encodeTouchpadEvent(true, 5, 960, 471)
        assertEquals(5, down.size)
        assertEquals(0xd0.toByte(), down[0])
        assertEquals(5.toByte(), down[1])
        assertEquals((960 ushr 4).toByte(), down[2])

        val up = FeedbackCodec.encodeTouchpadEvent(false, 5, 960, 471)
        assertEquals(0xc0.toByte(), up[0])

        var lastState: ControllerState? = null
        var hudToggles = 0
        val mapper = com.questps5.remote.xr.QuestTouchToPs5Mapper(
            onAdjustCinema = { _, _, _ -> },
            onRecenter = {},
            onToggleHud = { hudToggles++ },
            onPsButton = {},
            onDisconnect = {},
            onStateChanged = { lastState = it }
        )

        // Press A (Cross), X (Square), L2=200, R2=128, L1 (left grip), Menu + Left stick up (D-Pad Up)
        val mask = (1 shl 0) or (1 shl 2) or (1 shl 4) or (200 shl 16) or (128 shl 24)
        mapper.update(mask, 0f, -0.9f, 0f, 0f, leftGripDown = true, rightGripDown = false, suppressGameplay = false)
        assertNotNull(lastState)
        assertTrue((lastState!!.buttons and ControllerState.BTN_CROSS) != 0)
        assertTrue((lastState!!.buttons and ControllerState.BTN_SQUARE) != 0)
        assertTrue((lastState!!.buttons and ControllerState.BTN_L1) != 0)
        assertTrue((lastState!!.buttons and ControllerState.BTN_DPAD_UP) != 0)
        assertEquals(0, lastState!!.buttons and ControllerState.BTN_OPTIONS)
        assertEquals(200, lastState!!.l2)
        assertEquals(128, lastState!!.r2)

        // Release Menu after D-Pad use must not fire Touchpad
        mapper.update(0, 0f, 0f, 0f, 0f, leftGripDown = false, rightGripDown = false, suppressGameplay = false)
        assertEquals(0, lastState!!.buttons and ControllerState.BTN_TOUCHPAD)

        // L1 + R1 + Menu toggles HUD
        mapper.update((1 shl 4), 0f, 0f, 0f, 0f, leftGripDown = true, rightGripDown = true, suppressGameplay = false)
        assertEquals(1, hudToggles)
    }
}
