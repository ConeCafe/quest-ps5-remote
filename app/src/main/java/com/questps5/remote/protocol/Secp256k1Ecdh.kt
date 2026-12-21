package com.questps5.remote.protocol

import java.math.BigInteger
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Pure-Kotlin secp256k1 ECDH implementation for PS5 Takion stream key exchange.
 * Self-contained (zero external crypto dependencies; works identically on Android and JVM 17).
 */
class Secp256k1Ecdh private constructor(
    private val privateKey: BigInteger,
    private val publicPoint: Point
) {
    /**
     * Returns 65-byte SEC1 uncompressed public key (0x04 || X[32] || Y[32]).
     */
    fun publicKeyUncompressed(): ByteArray {
        val out = ByteArray(65)
        out[0] = 0x04
        val xBytes = toFixed32(publicPoint.x)
        val yBytes = toFixed32(publicPoint.y)
        System.arraycopy(xBytes, 0, out, 1, 32)
        System.arraycopy(yBytes, 0, out, 33, 32)
        return out
    }

    /**
     * Computes 32-byte HMAC-SHA256(handshakeKey, publicKeyUncompressed).
     */
    fun signPublicKey(handshakeKey: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(handshakeKey, "HmacSHA256"))
        return mac.doFinal(publicKeyUncompressed())
    }

    /**
     * Derives the 32-byte ECDH shared secret (X coordinate of privateKey * remotePublicPoint).
     */
    fun deriveSharedSecret(remotePubKeyUncompressed: ByteArray): ByteArray {
        require(remotePubKeyUncompressed.size == 65 && remotePubKeyUncompressed[0] == 0x04.toByte()) {
            "Expected 65-byte uncompressed secp256k1 point"
        }
        val rx = BigInteger(1, remotePubKeyUncompressed.copyOfRange(1, 33))
        val ry = BigInteger(1, remotePubKeyUncompressed.copyOfRange(33, 65))
        val remotePoint = Point(rx, ry)
        require(isOnCurve(remotePoint)) { "Remote public key is not on secp256k1 curve" }
        val shared = scalarMul(privateKey, remotePoint)
        require(!shared.infinity) { "Derived point at infinity" }
        return toFixed32(shared.x)
    }

    private data class Point(val x: BigInteger, val y: BigInteger, val infinity: Boolean = false)

    companion object {
        const val SECRET_SIZE = 32

        private val P = BigInteger("FFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFEFFFFFC2F", 16)
        private val N = BigInteger("FFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFEBAAEDCE6AF48A03BBFD25E8CD0364141", 16)
        private val B = BigInteger.valueOf(7)
        private val GX = BigInteger("79BE667EF9DCBBAC55A06295CE870B07029BFCDB2DCE28D959F2815B16F81798", 16)
        private val GY = BigInteger("483ADA7726A3C4655DA4FBFC0E1108A8FD17B448A68554199C47D08FFB10D4B8", 16)
        private val G = Point(GX, GY)
        private val INFINITY = Point(BigInteger.ZERO, BigInteger.ZERO, true)
        private val THREE = BigInteger.valueOf(3)
        private val TWO = BigInteger.valueOf(2)

        fun generate(random: SecureRandom = SecureRandom()): Secp256k1Ecdh {
            var d: BigInteger
            do {
                val bytes = ByteArray(32)
                random.nextBytes(bytes)
                d = BigInteger(1, bytes)
            } while (d <= BigInteger.ZERO || d >= N)
            return fromPrivateKey(d)
        }

        fun fromPrivateKey(d: BigInteger): Secp256k1Ecdh {
            require(d > BigInteger.ZERO && d < N) { "Private key out of curve order" }
            return Secp256k1Ecdh(d, scalarMul(d, G))
        }

        private fun isOnCurve(pt: Point): Boolean {
            if (pt.infinity) return false
            if (pt.x < BigInteger.ZERO || pt.x >= P || pt.y < BigInteger.ZERO || pt.y >= P) return false
            val lhs = pt.y.multiply(pt.y).mod(P)
            val rhs = pt.x.modPow(THREE, P).add(B).mod(P)
            return lhs == rhs
        }

        private fun pointDouble(p: Point): Point {
            if (p.infinity || p.y == BigInteger.ZERO) return INFINITY
            val num = THREE.multiply(p.x).multiply(p.x).mod(P)
            val den = TWO.multiply(p.y).mod(P).modInverse(P)
            val lambda = num.multiply(den).mod(P)
            val xr = lambda.multiply(lambda).subtract(TWO.multiply(p.x)).mod(P)
            val yr = lambda.multiply(p.x.subtract(xr)).subtract(p.y).mod(P)
            return Point(xr, yr)
        }

        private fun pointAdd(p: Point, q: Point): Point {
            if (p.infinity) return q
            if (q.infinity) return p
            if (p.x == q.x) {
                return if (p.y == q.y) pointDouble(p) else INFINITY
            }
            val num = q.y.subtract(p.y).mod(P)
            val den = q.x.subtract(p.x).mod(P).modInverse(P)
            val lambda = num.multiply(den).mod(P)
            val xr = lambda.multiply(lambda).subtract(p.x).subtract(q.x).mod(P)
            val yr = lambda.multiply(p.x.subtract(xr)).subtract(p.y).mod(P)
            return Point(xr, yr)
        }

        private fun scalarMul(k: BigInteger, point: Point): Point {
            var result = INFINITY
            var addend = point
            for (bit in 0 until k.bitLength()) {
                if (k.testBit(bit)) {
                    result = pointAdd(result, addend)
                }
                addend = pointDouble(addend)
            }
            return result
        }

        private fun toFixed32(value: BigInteger): ByteArray {
            val raw = value.toByteArray()
            val out = ByteArray(32)
            if (raw.size >= 32) {
                System.arraycopy(raw, raw.size - 32, out, 0, 32)
            } else {
                System.arraycopy(raw, 0, out, 32 - raw.size, raw.size)
            }
            return out
        }
    }
}
