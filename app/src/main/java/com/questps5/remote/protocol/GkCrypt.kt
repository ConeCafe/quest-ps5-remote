package com.questps5.remote.protocol

import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * High-throughput Gaikai/Takion stream cipher (batched AES-128-ECB keystream cache)
 * and cached AES-128-GMAC authenticator (zero per-packet Cipher.getInstance lookups).
 */
class GkCrypt(
    val index: Int,
    handshakeKey: ByteArray,
    ecdhSecret: ByteArray
) {
    val keyBase: ByteArray
    val iv: ByteArray
    private val keyGmacBase: ByteArray
    private var keyGmacCurrent: ByteArray
    private var keyGmacCurrentSpec: SecretKeySpec
    private var keyGmacIndexCurrent: Long = 0

    private val ecbLock = Any()
    private val gmacLock = Any()
    private val ecbCipher: Cipher
    private val gcmCipher: Cipher

    // Batched keystream ring/window (256 KB generated in 16 KB AES-ECB batches)
    private val ksBuf = ByteArray(KS_WINDOW_SIZE)
    private var ksBasePos: Long = -1L
    private var ksValidLen: Int = 0
    private val ksCounterScratch = ByteArray(KS_CHUNK_SIZE)

    // Reusable GMAC scratch buffers (guarded by gmacLock)
    private val gmacIvScratch = ByteArray(BLOCK_SIZE)
    private val gmacLastIv = ByteArray(BLOCK_SIZE)
    private var gmacHasLastIv = false
    private var gmacLastKeyIndex = -1L
    private val gmacTagScratch = ByteArray(BLOCK_SIZE)

    init {
        require(handshakeKey.size == 16) { "handshakeKey must be 16 bytes" }
        require(ecdhSecret.size == 32) { "ecdhSecret must be 32 bytes" }

        val data = ByteArray(3 + 16 + 2)
        data[0] = 1
        data[1] = index.toByte()
        data[2] = 0
        System.arraycopy(handshakeKey, 0, data, 3, 16)
        data[19] = 1
        data[20] = 0

        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(ecdhSecret, "HmacSHA256"))
        val digest = mac.doFinal(data)

        keyBase = digest.copyOfRange(0, BLOCK_SIZE)
        iv = digest.copyOfRange(BLOCK_SIZE, BLOCK_SIZE * 2)
        keyGmacBase = deriveGmacKey(0L, keyBase, iv)
        keyGmacCurrent = keyGmacBase.copyOf()
        keyGmacCurrentSpec = SecretKeySpec(keyGmacCurrent, "AES")

        ecbCipher = Cipher.getInstance("AES/ECB/NoPadding")
        ecbCipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyBase, "AES"))

        gcmCipher = Cipher.getInstance("AES/GCM/NoPadding")
    }

    /**
     * Encrypts or decrypts [buf] in-place starting at [offset] for [length] bytes at stream [keyPos].
     */
    fun cryptInPlace(keyPos: Long, buf: ByteArray, offset: Int = 0, length: Int = buf.size - offset) {
        if (length <= 0) return
        synchronized(ecbLock) {
            if (length <= KS_WINDOW_SIZE / 2) {
                ensureKeystreamCachedLocked(keyPos, length)
                val rel = (keyPos - ksBasePos).toInt()
                if (rel >= 0 && rel + length <= ksValidLen) {
                    for (i in 0 until length) {
                        buf[offset + i] = (buf[offset + i].toInt() xor ksBuf[rel + i].toInt()).toByte()
                    }
                    return
                }
            }
            // Fallback for out-of-window or huge buffer
            cryptDirectLocked(keyPos, buf, offset, length)
        }
    }

    private fun ensureKeystreamCachedLocked(keyPos: Long, length: Int) {
        val endPos = keyPos + length
        if (ksBasePos < 0L || keyPos < ksBasePos || endPos > ksBasePos + KS_WINDOW_SIZE) {
            // Reset window aligned to 16-byte block slightly behind keyPos to absorb minor out-of-order packets
            val alignedStart = ((keyPos - 4096L).coerceAtLeast(0L)) and (-16L)
            ksBasePos = alignedStart
            ksValidLen = 0
        }
        while (ksBasePos + ksValidLen < endPos) {
            val fillStart = ksBasePos + ksValidLen
            val chunkLen = minOf(KS_CHUNK_SIZE, KS_WINDOW_SIZE - ksValidLen)
            if (chunkLen <= 0) break
            var counterOffset = fillStart ushr 4
            val blocks = chunkLen / BLOCK_SIZE
            for (b in 0 until blocks) {
                counterAddLe(ksCounterScratch, b * BLOCK_SIZE, iv, counterOffset++)
            }
            ecbCipher.update(ksCounterScratch, 0, chunkLen, ksBuf, ksValidLen)
            ksValidLen += chunkLen
        }
    }

    private fun cryptDirectLocked(keyPos: Long, buf: ByteArray, offset: Int, length: Int) {
        val paddingPre = (keyPos and 0x0fL).toInt()
        val alignedKeyPos = keyPos - paddingPre
        val fullSize = ((paddingPre + length + BLOCK_SIZE - 1) / BLOCK_SIZE) * BLOCK_SIZE
        val counters = ByteArray(fullSize)
        var counterOffset = alignedKeyPos ushr 4
        val blockCount = fullSize / BLOCK_SIZE
        for (b in 0 until blockCount) {
            counterAddLe(counters, b * BLOCK_SIZE, iv, counterOffset++)
        }
        val keyStream = ecbCipher.doFinal(counters)
        for (i in 0 until length) {
            buf[offset + i] = (buf[offset + i].toInt() xor keyStream[paddingPre + i].toInt()).toByte()
        }
    }

    /**
     * Computes the 4-byte Takion GMAC tag over [buf][0 until length] at [keyPos].
     */
    fun computeGmac(keyPos: Long, buf: ByteArray, length: Int = buf.size): ByteArray {
        synchronized(gmacLock) {
            counterAddLe(gmacIvScratch, 0, iv, keyPos ushr 4)
            val keyIndex = (if (keyPos > 0L) keyPos - 1L else 0L) / GMAC_KEY_REFRESH_KEY_POS
            val keySpec = when {
                keyIndex > keyGmacIndexCurrent -> {
                    keyGmacCurrent = deriveGmacKey(keyIndex, keyGmacBase, iv)
                    keyGmacCurrentSpec = SecretKeySpec(keyGmacCurrent, "AES")
                    keyGmacIndexCurrent = keyIndex
                    keyGmacCurrentSpec
                }
                keyIndex < keyGmacIndexCurrent -> {
                    val tmpKey = if (keyIndex > 0L) deriveGmacKey(keyIndex, keyGmacBase, iv) else keyGmacBase
                    SecretKeySpec(tmpKey, "AES")
                }
                else -> keyGmacCurrentSpec
            }

            // Java/Conscrypt forbids re-initializing a reused GCM Cipher with identical key+IV.
            val sameKeyAndIv = gmacHasLastIv && keyIndex == gmacLastKeyIndex && gmacIvScratch.contentEquals(gmacLastIv)
            val cipher = if (sameKeyAndIv) Cipher.getInstance("AES/GCM/NoPadding") else gcmCipher
            cipher.init(Cipher.ENCRYPT_MODE, keySpec, GCMParameterSpec(128, gmacIvScratch))
            cipher.updateAAD(buf, 0, length)
            cipher.doFinal(gmacTagScratch, 0)
            if (!sameKeyAndIv) {
                System.arraycopy(gmacIvScratch, 0, gmacLastIv, 0, BLOCK_SIZE)
                gmacLastKeyIndex = keyIndex
                gmacHasLastIv = true
            }
            return byteArrayOf(gmacTagScratch[0], gmacTagScratch[1], gmacTagScratch[2], gmacTagScratch[3])
        }
    }

    companion object {
        const val BLOCK_SIZE = 16
        const val GMAC_SIZE = 4
        const val GMAC_KEY_REFRESH_KEY_POS = 45000L
        const val GMAC_KEY_REFRESH_IV_OFFSET = 44910L
        private const val KS_CHUNK_SIZE = 16 * 1024
        private const val KS_WINDOW_SIZE = 256 * 1024

        internal fun counterAddLe(out: ByteArray, outOffset: Int, base: ByteArray, add: Long) {
            var carry = add
            var i = 0
            while (i < BLOCK_SIZE && carry != 0L) {
                val sum = (base[i].toInt() and 0xff).toLong() + (carry and 0xffL)
                out[outOffset + i] = (sum and 0xffL).toByte()
                carry = (carry ushr 8) + (sum ushr 8)
                i++
            }
            if (i < BLOCK_SIZE) {
                System.arraycopy(base, i, out, outOffset + i, BLOCK_SIZE - i)
            }
        }

        internal fun deriveGmacKey(index: Long, baseKey: ByteArray, iv: ByteArray): ByteArray {
            val data = ByteArray(32)
            System.arraycopy(baseKey, 0, data, 0, 16)
            counterAddLe(data, 16, iv, index * GMAC_KEY_REFRESH_IV_OFFSET)
            val md = MessageDigest.getInstance("SHA-256").digest(data)
            val out = ByteArray(16)
            for (i in 0 until 16) {
                out[i] = (md[i].toInt() xor md[i + 16].toInt()).toByte()
            }
            return out
        }
    }
}

/**
 * Expands 32-bit wrapping key_pos values from incoming Takion packets into monotonic 64-bit positions.
 */
class KeyPosState {
    private var prev: Long = 0L

    @Synchronized
    fun requestPos(low32: Long, commit: Boolean): Long {
        val low = low32 and 0xffffffffL
        val prevLow = prev and 0xffffffffL
        var high = prev ushr 32

        val diff = (low - prevLow).toInt()
        if (diff > 0 && low < prevLow) {
            high++
        } else if (diff < 0 && low > prevLow && high > 0L) {
            high--
        }

        val result = (high shl 32) or low
        if (commit) {
            prev = result
        }
        return result
    }

    @Synchronized
    fun commit(pos: Long) {
        prev = pos
    }
}
