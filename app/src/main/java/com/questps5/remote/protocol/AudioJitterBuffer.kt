package com.questps5.remote.protocol

/**
 * Unpacks PS5 Takion v12 Opus audio packets (including bundled FEC frames) and reorders
 * them through a compact 8-slot jitter buffer before passing frames to the Opus decoder.
 */
class AudioJitterBuffer(
    private val onOpusFrame: (ByteArray) -> Unit
) {
    private data class Slot(var frameIndex: Int = 0, var data: ByteArray? = null, var occupied: Boolean = false)

    private val slots = Array(BUFFER_SIZE) { Slot() }
    private var slotCount = 0
    private var nextFrameIndex = 0
    private var nextFrameIndexValid = false
    private var playbackStarted = false
    private var startup = true

    @Synchronized
    fun reset() {
        for (s in slots) {
            s.occupied = false
            s.data = null
        }
        slotCount = 0
        nextFrameIndex = 0
        nextFrameIndexValid = false
        playbackStarted = false
        startup = true
    }

    @Synchronized
    fun onPacket(pkt: TakionAvPacket) {
        if (pkt.isHaptics) return
        if (pkt.codec != OPUS_CODEC_ID) return

        val srcCount = pkt.audioSourceUnitsCount
        val fecCount = pkt.audioFecUnitsCount
        val unitSize = pkt.audioUnitSize
        if (unitSize <= 0 || srcCount + fecCount != pkt.unitsInFrameTotal) return
        if (pkt.data.size != unitSize * pkt.unitsInFrameTotal) return

        if (pkt.frameIndex > 0x8000) startup = false

        for (i in 0 until srcCount + fecCount) {
            val frameIdx = if (i < srcCount) {
                (pkt.frameIndex + i) and 0xffff
            } else {
                val fecIdx = i - srcCount
                if (startup && pkt.frameIndex + fecIdx < fecCount + 1) continue
                (pkt.frameIndex - fecCount + fecIdx) and 0xffff
            }
            val unit = pkt.data.copyOfRange(i * unitSize, (i + 1) * unitSize)
            pushAndDrain(frameIdx, unit)
        }
    }

    private fun pushAndDrain(frameIdx: Int, data: ByteArray) {
        if (nextFrameIndexValid && seq16Lt(frameIdx, nextFrameIndex)) return
        if (findSlot(frameIdx) >= 0) return

        var freeIdx = slots.indexOfFirst { !it.occupied }
        if (freeIdx < 0) {
            val newest = findNewestSlot()
            if (newest < 0 || !seq16Lt(frameIdx, slots[newest].frameIndex)) return
            freeIdx = newest
            slotCount--
        }

        slots[freeIdx].frameIndex = frameIdx
        slots[freeIdx].data = data
        slots[freeIdx].occupied = true
        slotCount++

        if (!playbackStarted && slotCount >= PREFILL_FRAMES) {
            val oldest = findOldestSlot()
            if (oldest >= 0) {
                nextFrameIndex = slots[oldest].frameIndex
                nextFrameIndexValid = true
                playbackStarted = true
            }
        }

        while (playbackStarted && nextFrameIndexValid) {
            val idx = findSlot(nextFrameIndex)
            if (idx >= 0) {
                val payload = slots[idx].data
                slots[idx].occupied = false
                slots[idx].data = null
                slotCount--
                nextFrameIndex = (nextFrameIndex + 1) and 0xffff
                if (payload != null) onOpusFrame(payload)
            } else if (slotCount >= PREFILL_FRAMES) {
                // Skip missing frame to prevent stalling audio
                val oldest = findOldestSlot()
                if (oldest >= 0 && seq16Gt(slots[oldest].frameIndex, nextFrameIndex)) {
                    nextFrameIndex = slots[oldest].frameIndex
                } else {
                    break
                }
            } else {
                break
            }
        }
    }

    private fun findSlot(frameIdx: Int): Int {
        for (i in slots.indices) {
            if (slots[i].occupied && slots[i].frameIndex == frameIdx) return i
        }
        return -1
    }

    private fun findOldestSlot(): Int {
        var best = -1
        for (i in slots.indices) {
            if (!slots[i].occupied) continue
            if (best < 0 || seq16Lt(slots[i].frameIndex, slots[best].frameIndex)) best = i
        }
        return best
    }

    private fun findNewestSlot(): Int {
        var best = -1
        for (i in slots.indices) {
            if (!slots[i].occupied) continue
            if (best < 0 || seq16Gt(slots[i].frameIndex, slots[best].frameIndex)) best = i
        }
        return best
    }

    private fun seq16Gt(a: Int, b: Int): Boolean = ((a - b).toShort().toInt()) > 0
    private fun seq16Lt(a: Int, b: Int): Boolean = ((a - b).toShort().toInt()) < 0

    companion object {
        private const val OPUS_CODEC_ID = 5
        private const val PREFILL_FRAMES = 3
        private const val BUFFER_SIZE = 8
    }
}
