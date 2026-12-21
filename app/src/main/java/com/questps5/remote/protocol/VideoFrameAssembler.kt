package com.questps5.remote.protocol

import java.util.concurrent.atomic.AtomicLong

/**
 * Reassembles Takion v12 video packets into Annex-B H.265/H.264 frames,
 * performs Cauchy Reed-Solomon FEC recovery on missing units, and tracks packet stats.
 */
class VideoFrameAssembler(
    private val onProfileSelected: (width: Int, height: Int, codecHeader: ByteArray) -> Unit,
    private val onVideoFrame: (frameData: ByteArray, isKeyFrameHint: Boolean) -> Unit,
    private val onCorruptFrames: (startFrame: Int, endFrame: Int) -> Unit,
    private val onRequestIdr: () -> Unit,
    private val onLog: (String) -> Unit = {}
) {
    private var profiles: List<ProtoWire.VideoProfileHeader> = emptyList()
    private var activeProfileIndex = -1

    private var currentFrameIndex = -1
    private var lastFlushedFrameIndex = -1
    private var lastCompleteFrameIndex = 0

    private var sourceExpected = 0
    private var fecExpected = 0
    private var actualFecUnitsInFrame = 0
    private var sourceReceived = 0
    private var fecReceived = 0
    private var unitMaxSize = 0
    private var unitBuffers: Array<ByteArray> = emptyArray()
    private var unitSizes: IntArray = IntArray(0)
    private var unitPresent: BooleanArray = BooleanArray(0)
    private var flushed = true

    private val statsReceived = AtomicLong(0)
    private val statsLost = AtomicLong(0)
    val totalFramesDelivered = AtomicLong(0)
    val totalBytesDelivered = AtomicLong(0)
    val totalFecRecovered = AtomicLong(0)
    val totalFramesDropped = AtomicLong(0)

    private var lastIdrRequestMs = 0L

    fun setProfiles(newProfiles: List<ProtoWire.VideoProfileHeader>) {
        profiles = newProfiles
        activeProfileIndex = -1
        onLog("Video profiles loaded: ${newProfiles.joinToString { "${it.width}x${it.height}" }}")
    }

    fun drainPacketStats(): Pair<Int, Int> {
        val r = statsReceived.getAndSet(0).toInt()
        val l = statsLost.getAndSet(0).toInt()
        return r to l
    }

    fun onPacket(pkt: TakionAvPacket) {
        val frameIdx = pkt.frameIndex and 0xffff
        if (currentFrameIndex >= 0 && seq16Lt(frameIdx, currentFrameIndex)) {
            return
        }

        // Handle adaptive profile switch
        if (activeProfileIndex < 0 || activeProfileIndex != pkt.adaptiveStreamIndex) {
            if (pkt.adaptiveStreamIndex in profiles.indices) {
                activeProfileIndex = pkt.adaptiveStreamIndex
                val p = profiles[activeProfileIndex]
                onLog("Switched video profile #$activeProfileIndex: ${p.width}x${p.height} (hdr=${p.header.size}B)")
                onProfileSelected(p.width, p.height, p.header)
            } else {
                return
            }
        }

        // New frame started?
        if (currentFrameIndex < 0 || seq16Gt(frameIdx, currentFrameIndex)) {
            if (currentFrameIndex >= 0) {
                reportFrameStats()
                if (lastFlushedFrameIndex != currentFrameIndex) {
                    flushCurrentFrame()
                }
            }
            val expectedNext = (lastCompleteFrameIndex + 1) and 0xffff
            if (seq16Gt(frameIdx, expectedNext) && !(frameIdx == 1 && currentFrameIndex < 0)) {
                onCorruptFrames(expectedNext, (frameIdx - 1) and 0xffff)
            }
            currentFrameIndex = frameIdx
            allocateFrame(pkt)
        }

        putUnit(pkt)

        if (currentFrameIndex != lastFlushedFrameIndex) {
            val totalReceived = sourceReceived + fecReceived
            val enoughUnits = totalReceived >= sourceExpected
            val isLastPacket = pkt.unitIndex == pkt.unitsInFrameTotal - 1
            if (enoughUnits || isLastPacket) {
                flushCurrentFrame()
            }
        }
    }

    private fun allocateFrame(pkt: TakionAvPacket) {
        val total = pkt.unitsInFrameTotal
        val fec = pkt.unitsInFrameFec
        if (total < fec || total <= 0 || total > 512) {
            flushed = true
            return
        }
        sourceExpected = total - fec
        actualFecUnitsInFrame = fec
        fecExpected = maxOf(fec, 1)
        val slots = sourceExpected + fecExpected
        if (slots > 512 || pkt.data.isEmpty()) {
            flushed = true
            return
        }

        var perUnit = pkt.data.size
        if (pkt.unitIndex < sourceExpected && pkt.data.size >= 2) {
            perUnit += getShortBe(pkt.data, 0)
        }
        unitMaxSize = perUnit
        sourceReceived = 0
        fecReceived = 0
        flushed = false

        // Reuse existing unit buffers across frames to avoid GC spikes at 1080p60
        if (unitBuffers.size < slots) {
            val old = unitBuffers
            unitBuffers = Array(slots) { i ->
                if (i < old.size && old[i].size >= unitMaxSize) old[i] else ByteArray(maxOf(unitMaxSize, 1500))
            }
            unitSizes = IntArray(slots)
            unitPresent = BooleanArray(slots)
        } else {
            for (i in 0 until slots) {
                if (unitBuffers[i].size < unitMaxSize) {
                    unitBuffers[i] = ByteArray(maxOf(unitMaxSize, 1500))
                }
                unitSizes[i] = 0
                unitPresent[i] = false
            }
        }
    }

    private fun putUnit(pkt: TakionAvPacket) {
        val idx = pkt.unitIndex
        val activeSlots = sourceExpected + fecExpected
        if (idx < 0 || idx >= activeSlots) return
        if (unitPresent[idx]) return
        if (pkt.data.isEmpty() || pkt.data.size > unitMaxSize) return

        unitPresent[idx] = true
        unitSizes[idx] = pkt.data.size

        // Only copy payload if frame not yet flushed; ALWAYS count received units so
        // trailing FEC packets are not misreported as packet loss to the PS5.
        if (!flushed) {
            val dst = unitBuffers[idx]
            System.arraycopy(pkt.data, 0, dst, 0, pkt.data.size)
            if (pkt.data.size < unitMaxSize) {
                dst.fill(0, pkt.data.size, unitMaxSize)
            }
        }

        if (idx < sourceExpected) sourceReceived++ else fecReceived++
    }

    private fun flushCurrentFrame() {
        if (flushed || sourceExpected <= 0) return
        flushed = true
        lastFlushedFrameIndex = currentFrameIndex

        var ok = true
        if (sourceReceived < sourceExpected) {
            val recovered = CauchyFec.decode(unitBuffers, unitPresent, sourceExpected, fecExpected, unitMaxSize)
            if (recovered) {
                totalFecRecovered.incrementAndGet()
                for (i in 0 until sourceExpected) {
                    if (unitSizes[i] == 0) {
                        val padding = getShortBe(unitBuffers[i], 0)
                        if (padding < unitMaxSize) {
                            unitSizes[i] = unitMaxSize - padding
                        }
                    }
                }
            } else {
                ok = false
                totalFramesDropped.incrementAndGet()
                val nextExpected = (lastCompleteFrameIndex + 1) and 0xffff
                onCorruptFrames(nextExpected, currentFrameIndex)
                val now = System.currentTimeMillis()
                if (now - lastIdrRequestMs >= 1000L) {
                    lastIdrRequestMs = now
                    onRequestIdr()
                }
            }
        }

        if (!ok) return

        var totalBytes = 0
        for (i in 0 until sourceExpected) {
            val sz = unitSizes[i]
            if (sz >= 2) totalBytes += (sz - 2)
        }
        if (totalBytes <= 0) return

        val frame = ByteArray(totalBytes)
        var off = 0
        for (i in 0 until sourceExpected) {
            val sz = unitSizes[i]
            if (sz >= 2) {
                val part = sz - 2
                System.arraycopy(unitBuffers[i], 2, frame, off, part)
                off += part
            }
        }

        lastCompleteFrameIndex = currentFrameIndex
        totalFramesDelivered.incrementAndGet()
        totalBytesDelivered.addAndGet(frame.size.toLong())
        onVideoFrame(frame, detectKeyFrame(frame))
    }

    private fun reportFrameStats() {
        val received = sourceReceived + fecReceived
        val expected = sourceExpected + actualFecUnitsInFrame
        if (expected > 0) {
            statsReceived.addAndGet(received.toLong())
            statsLost.addAndGet((expected - received).coerceAtLeast(0).toLong())
        }
    }

    private fun detectKeyFrame(frame: ByteArray): Boolean {
        if (frame.size < 6) return false
        var i = 0
        val limit = minOf(frame.size - 5, 64)
        while (i < limit) {
            val startLen = when {
                frame[i] == 0.toByte() && frame[i + 1] == 0.toByte() && frame[i + 2] == 1.toByte() -> 3
                frame[i] == 0.toByte() && frame[i + 1] == 0.toByte() && frame[i + 2] == 0.toByte() && frame[i + 3] == 1.toByte() -> 4
                else -> 0
            }
            if (startLen > 0) {
                val nal = frame[i + startLen].toInt() and 0xff
                val avcType = nal and 0x1f
                val hevcType = (nal ushr 1) and 0x3f
                if (avcType == 5 || avcType == 7 || hevcType in 19..21 || hevcType == 32) return true
                i += startLen + 1
            } else {
                i++
            }
        }
        return false
    }

    private fun seq16Gt(a: Int, b: Int): Boolean = ((a - b).toShort().toInt()) > 0
    private fun seq16Lt(a: Int, b: Int): Boolean = ((a - b).toShort().toInt()) < 0
}
