package com.questps5.remote.protocol

import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Symmetric cipher layer for PS5 Remote Play registration and TCP control channel.
 * Uses AES-128-CFB128 with per-counter IV derived via HMAC-SHA256(hmacKeyPs5, ambassador || counterBE64).
 */
class RpCrypt(
    val bright: ByteArray,
    val ambassador: ByteArray
) {
    init {
        require(bright.size == KEY_SIZE) { "bright must be $KEY_SIZE bytes" }
        require(ambassador.size == KEY_SIZE) { "ambassador must be $KEY_SIZE bytes" }
    }

    fun generateIv(counter: Long): ByteArray {
        val input = ByteArray(KEY_SIZE + 8)
        System.arraycopy(ambassador, 0, input, 0, KEY_SIZE)
        for (i in 0 until 8) {
            input[KEY_SIZE + i] = ((counter ushr (56 - i * 8)) and 0xff).toByte()
        }
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(Ps5KeyTables.hmacKeyPs5, "HmacSHA256"))
        return mac.doFinal(input).copyOf(KEY_SIZE)
    }

    fun encrypt(counter: Long, plaintext: ByteArray): ByteArray =
        crypt(Cipher.ENCRYPT_MODE, counter, plaintext)

    fun decrypt(counter: Long, ciphertext: ByteArray): ByteArray =
        crypt(Cipher.DECRYPT_MODE, counter, ciphertext)

    private fun crypt(mode: Int, counter: Long, data: ByteArray): ByteArray {
        if (data.isEmpty()) return ByteArray(0)
        val iv = generateIv(counter)
        val cipher = Cipher.getInstance("AES/CFB/NoPadding")
        cipher.init(mode, SecretKeySpec(bright, "AES"), IvParameterSpec(iv))
        return cipher.doFinal(data)
    }

    companion object {
        const val KEY_SIZE = 16

        /**
         * Derives registration cipher state for PS5 local PIN pairing.
         */
        fun forPs5Registration(ambassador: ByteArray, key0Offset: Int, pin: Int): RpCrypt {
            require(ambassador.size == KEY_SIZE) { "ambassador must be $KEY_SIZE bytes" }
            require(key0Offset in 0 until 0x20) { "key0Offset out of range: $key0Offset" }
            val keys0 = Ps5KeyTables.registKeys0Ps5
            val bright = ByteArray(KEY_SIZE)
            for (i in 0 until KEY_SIZE) {
                bright[i] = keys0[i * 0x20 + key0Offset]
            }
            bright[0x0c] = (bright[0x0c].toInt() xor ((pin ushr 24) and 0xff)).toByte()
            bright[0x0d] = (bright[0x0d].toInt() xor ((pin ushr 16) and 0xff)).toByte()
            bright[0x0e] = (bright[0x0e].toInt() xor ((pin ushr 8) and 0xff)).toByte()
            bright[0x0f] = (bright[0x0f].toInt() xor (pin and 0xff)).toByte()
            return RpCrypt(bright, ambassador.copyOf())
        }

        /**
         * Obfuscates registration ambassador into the 16-byte aeropause block placed in POST body.
         */
        fun computePs5Aeropause(key1Offset: Int, ambassador: ByteArray): ByteArray {
            require(ambassador.size == KEY_SIZE) { "ambassador must be $KEY_SIZE bytes" }
            require(key1Offset in 0 until 0x20) { "key1Offset out of range: $key1Offset" }
            val keys1 = Ps5KeyTables.registKeys1Ps5
            val out = ByteArray(KEY_SIZE)
            val offsetConst = -0x2d
            for (i in 0 until KEY_SIZE) {
                val k = keys1[i * 0x20 + key1Offset].toInt() and 0xff
                val a = ambassador[i].toInt() and 0xff
                out[i] = (((a xor k) + offsetConst + i) and 0xff).toByte()
            }
            return out
        }

        /**
         * Derives session authentication cipher state from console RP-Nonce and registered RP-Key (morning).
         */
        fun forPs5Auth(nonce: ByteArray, morning: ByteArray): RpCrypt {
            require(nonce.size == KEY_SIZE) { "nonce must be $KEY_SIZE bytes" }
            require(morning.size == KEY_SIZE) { "morning must be $KEY_SIZE bytes" }

            val keysA = Ps5KeyTables.keysAPs5
            val keysB = Ps5KeyTables.keysBPs5

            val aBase = ((nonce[0].toInt() and 0xff) ushr 3) * 0x70
            val ambassador = ByteArray(KEY_SIZE)
            for (i in 0 until KEY_SIZE) {
                var v = (nonce[i].toInt() and 0xff)
                v = (v - 0x2d - i) and 0xff
                v = v xor (keysA[aBase + i].toInt() and 0xff)
                ambassador[i] = v.toByte()
            }

            val bBase = ((nonce[7].toInt() and 0xff) ushr 3) * 0x70
            val bright = ByteArray(KEY_SIZE)
            for (i in 0 until KEY_SIZE) {
                var v = (morning[i].toInt() and 0xff)
                v = (v + 0x18 + i) and 0xff
                v = v xor (nonce[i].toInt() and 0xff)
                v = v xor (keysB[bBase + i].toInt() and 0xff)
                bright[i] = v.toByte()
            }

            return RpCrypt(bright, ambassador)
        }
    }
}
