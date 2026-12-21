package com.questps5.remote.protocol

/**
 * Fast Pure-Kotlin GF(2^8) Original Cauchy Reed-Solomon erasure codec (matching PS5/Jerasure w=8).
 * Uses an O(e^3) erasure-only subsystem solver (only inverts the tiny e x e missing-unit matrix
 * instead of k x k) and a flat 64 KB GF(2^8) multiply lookup table for 1080p60 real-time recovery.
 */
object CauchyFec {
    private const val POLY = 0x11d // x^8 + x^4 + x^3 + x^2 + 1

    private val expTable = IntArray(512)
    private val logTable = IntArray(256)
    private val mulTable = ByteArray(256 * 256)

    init {
        var x = 1
        for (i in 0 until 255) {
            expTable[i] = x
            logTable[x] = i
            x = x shl 1
            if ((x and 0x100) != 0) x = x xor POLY
        }
        for (i in 255 until 512) {
            expTable[i] = expTable[i - 255]
        }
        for (a in 1 until 256) {
            val base = a shl 8
            val logA = logTable[a]
            for (b in 1 until 256) {
                mulTable[base or b] = expTable[logA + logTable[b]].toByte()
            }
        }
    }

    internal fun gfMul(a: Int, b: Int): Int =
        mulTable[((a and 0xff) shl 8) or (b and 0xff)].toInt() and 0xff

    internal fun gfInv(a: Int): Int {
        require(a != 0) { "Division by zero in GF(2^8)" }
        return expTable[255 - logTable[a and 0xff]]
    }

    /**
     * Original Cauchy matrix (m x k): entry (i, j) = 1 / (i ^ (m + j)).
     */
    internal fun cauchyMatrix(k: Int, m: Int): IntArray {
        val mat = IntArray(m * k)
        for (i in 0 until m) {
            for (j in 0 until k) {
                mat[i * k + j] = gfInv(i xor (m + j))
            }
        }
        return mat
    }

    private fun xorScaled(dst: ByteArray, src: ByteArray, coeff: Int, len: Int) {
        if (coeff == 0) return
        if (coeff == 1) {
            for (b in 0 until len) {
                dst[b] = (dst[b].toInt() xor src[b].toInt()).toByte()
            }
            return
        }
        val base = (coeff and 0xff) shl 8
        val tbl = mulTable
        for (b in 0 until len) {
            dst[b] = (dst[b].toInt() xor (tbl[base or (src[b].toInt() and 0xff)].toInt())).toByte()
        }
    }

    /**
     * Encodes [k] data units into [m] parity units.
     */
    fun encode(units: Array<ByteArray>, k: Int, m: Int, unitSize: Int) {
        val mat = cauchyMatrix(k, m)
        for (i in 0 until m) {
            val parity = units[k + i]
            parity.fill(0, 0, unitSize)
            val rowOff = i * k
            for (j in 0 until k) {
                xorScaled(parity, units[j], mat[rowOff + j], unitSize)
            }
        }
    }

    /**
     * Recovers missing data units in [units] (length >= k + m) where [present][idx] indicates received units.
     * Solves only the e x e erasure subsystem (where e = number of missing source units <= m).
     */
    fun decode(units: Array<ByteArray>, present: BooleanArray, k: Int, m: Int, unitSize: Int): Boolean {
        val missingSource = IntArray(m)
        var e = 0
        for (i in 0 until k) {
            if (!present[i]) {
                if (e >= m) return false // more missing source units than total parity units
                missingSource[e++] = i
            }
        }
        if (e == 0) return true

        val chosenParity = IntArray(e)
        var pCount = 0
        for (i in 0 until m) {
            if (present[k + i]) {
                chosenParity[pCount++] = i
                if (pCount == e) break
            }
        }
        if (pCount < e) return false

        val codingMat = cauchyMatrix(k, m)

        // Build RHS equations: rhs[r] = parity[p_r] XOR sum_{present j}(mat[p_r, j] * data[j])
        val rhs = Array(e) { r ->
            val pRow = chosenParity[r]
            val out = units[k + pRow].copyOf(unitSize)
            val rowOff = pRow * k
            for (j in 0 until k) {
                if (present[j]) {
                    xorScaled(out, units[j], codingMat[rowOff + j], unitSize)
                }
            }
            out
        }

        // Build tiny e x e matrix for the e erased columns
        val sub = Array(e) { r ->
            val rowOff = chosenParity[r] * k
            IntArray(e) { c -> codingMat[rowOff + missingSource[c]] }
        }

        val inv = invertMatrix(sub) ?: return false

        // Reconstruct each erased source unit: data[missing[c]] = sum_r(inv[c, r] * rhs[r])
        for (c in 0 until e) {
            val dst = units[missingSource[c]]
            dst.fill(0, 0, unitSize)
            val invRow = inv[c]
            for (r in 0 until e) {
                xorScaled(dst, rhs[r], invRow[r], unitSize)
            }
            present[missingSource[c]] = true
        }
        return true
    }

    private fun invertMatrix(matrix: Array<IntArray>): Array<IntArray>? {
        val n = matrix.size
        val a = Array(n) { r -> matrix[r].copyOf() }
        val inv = Array(n) { r -> IntArray(n) { c -> if (r == c) 1 else 0 } }

        for (col in 0 until n) {
            var pivot = col
            while (pivot < n && a[pivot][col] == 0) pivot++
            if (pivot == n) return null
            if (pivot != col) {
                val tmpA = a[col]; a[col] = a[pivot]; a[pivot] = tmpA
                val tmpI = inv[col]; inv[col] = inv[pivot]; inv[pivot] = tmpI
            }
            val pivotInv = gfInv(a[col][col])
            for (c in 0 until n) {
                a[col][c] = gfMul(a[col][c], pivotInv)
                inv[col][c] = gfMul(inv[col][c], pivotInv)
            }
            for (row in 0 until n) {
                if (row == col) continue
                val factor = a[row][col]
                if (factor == 0) continue
                for (c in 0 until n) {
                    a[row][c] = a[row][c] xor gfMul(factor, a[col][c])
                    inv[row][c] = inv[row][c] xor gfMul(factor, inv[col][c])
                }
            }
        }
        return inv
    }
}
