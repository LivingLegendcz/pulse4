@file:Suppress("MagicNumber") // posuny a rotace dané normou SHA-256 (FIPS 180-4)

package app.pulse4.android.reticulum

import java.security.SecureRandom

/**
 * Finds a 32-byte stamp for which `SHA-256(workblock + stamp)` is below the target of [cost] (fractional, as LXMF 1.3.2
 * counts it). The usual mailbox asks for about 750 000 attempts, so every step of an attempt matters on a phone:
 * the state after the workblock is computed once, only the last two words of the stamp change, the rounds before them
 * are shared by all attempts, and nothing is allocated or passed to a native library.
 */
internal class StampSearch(workblock: ByteArray, cost: Double) {
    private val target: Long = target(cost)
    private val state = IntArray(STATE_WORDS)

    /** Rounds computed in advance: all those before the first changing word. */
    private val shared = IntArray(STATE_WORDS)

    /** Block with the stamp; `block[counterAt]` and the word after it hold the counter. */
    private val block = IntArray(ROUNDS)
    private val counterAt: Int

    /** Schedule of the last block when the stamp doesn't fit into it: padding only, the same for every attempt. */
    private val padding: IntArray?
    private val out = IntArray(STATE_WORDS)
    private val scratch = IntArray(STATE_WORDS)

    init {
        val tail = workblock.size % BLOCK_BYTES
        require(tail == 0 || tail == BLOCK_BYTES - LxmfStamper.STAMP_SIZE) { "Unsupported workblock size ${workblock.size}" }
        INITIAL.copyInto(state)
        val w = IntArray(ROUNDS)
        for (offset in 0 until workblock.size - tail step BLOCK_BYTES) {
            for (i in 0 until BLOCK_WORDS) w[i] = wordAt(workblock, offset + i * WORD_BYTES)
            expand(w, BLOCK_WORDS)
            compress(state, w)
        }

        val start = ByteArray(LxmfStamper.STAMP_SIZE).also { SecureRandom().nextBytes(it) }
        val tailWords = tail / WORD_BYTES
        for (i in 0 until tailWords) block[i] = wordAt(workblock, workblock.size - tail + i * WORD_BYTES)
        for (i in 0 until STAMP_WORDS) block[tailWords + i] = wordAt(start, i * WORD_BYTES)
        val end = tailWords + STAMP_WORDS
        counterAt = end - 2
        val bits = (workblock.size + LxmfStamper.STAMP_SIZE) * Byte.SIZE_BITS.toLong()
        val last = if (end < BLOCK_WORDS) block else IntArray(ROUNDS)
        last[if (end < BLOCK_WORDS) end else 0] = Int.MIN_VALUE
        last[BLOCK_WORDS - 2] = (bits ushr Int.SIZE_BITS).toInt()
        last[BLOCK_WORDS - 1] = bits.toInt()
        padding = last.takeIf { it !== block }?.also { expand(it, BLOCK_WORDS) }
        state.copyInto(shared)
        rounds(shared, block, 0, counterAt)
    }

    /** Tries [attempts] stamps; the search goes on from there in the next call. */
    fun next(attempts: Int): ByteArray? {
        repeat(attempts) {
            if (++block[counterAt + 1] == 0) {
                block[counterAt]++
            }
            expand(block, BLOCK_WORDS)
            shared.copyInto(out)
            rounds(out, block, counterAt, ROUNDS)
            for (i in 0 until STATE_WORDS) out[i] += state[i]
            padding?.let { compress(out, it) }
            val head = (out[0].toLong() shl Int.SIZE_BITS) or (out[1].toLong() and WORD_MASK)
            if (java.lang.Long.compareUnsigned(head, target) < 0) return stamp()
        }
        return null
    }

    private fun stamp(): ByteArray {
        val first = counterAt + 2 - STAMP_WORDS
        return ByteArray(LxmfStamper.STAMP_SIZE) { i ->
            (block[first + i / WORD_BYTES] ushr (Int.SIZE_BITS - Byte.SIZE_BITS * (i % WORD_BYTES + 1))).toByte()
        }
    }

    private fun compress(s: IntArray, w: IntArray) {
        s.copyInto(scratch)
        rounds(scratch, w, 0, ROUNDS)
        for (i in 0 until STATE_WORDS) s[i] += scratch[i]
    }

    companion object {
        private const val STATE_WORDS = 8
        private const val STAMP_WORDS = 8
        private const val BLOCK_WORDS = 16
        private const val WORD_BYTES = 4
        private const val BLOCK_BYTES = 64
        private const val ROUNDS = 64
        private const val WORD_MASK = 0xFFFFFFFFL
        private const val HASH_BITS = 256
        private const val HEAD_BITS = 64

        /** Upper bound (exclusive, unsigned) for the first 64 bits of the hash. */
        private fun target(cost: Double): Long = RnsStamps.target(cost)?.shiftRight(HASH_BITS - HEAD_BITS)?.toLong() ?: -1L

        private fun wordAt(b: ByteArray, at: Int): Int =
            (b[at].toInt() shl 24) or ((b[at + 1].toInt() and 0xFF) shl 16) or
                ((b[at + 2].toInt() and 0xFF) shl 8) or (b[at + 3].toInt() and 0xFF)

        private fun expand(w: IntArray, from: Int) {
            for (i in from until ROUNDS) {
                val a = w[i - 15]
                val b = w[i - 2]
                w[i] = w[i - 16] + w[i - 7] +
                    (a.rotateRight(7) xor a.rotateRight(18) xor (a ushr 3)) +
                    (b.rotateRight(17) xor b.rotateRight(19) xor (b ushr 10))
            }
        }

        private fun rounds(s: IntArray, w: IntArray, from: Int, to: Int) {
            var a = s[0]
            var b = s[1]
            var c = s[2]
            var d = s[3]
            var e = s[4]
            var f = s[5]
            var g = s[6]
            var h = s[7]
            val k = K
            for (i in from until to) {
                val t1 = h + (e.rotateRight(6) xor e.rotateRight(11) xor e.rotateRight(25)) + ((e and f) xor (e.inv() and g)) + k[i] + w[i]
                val t2 = (a.rotateRight(2) xor a.rotateRight(13) xor a.rotateRight(22)) + ((a and b) xor (a and c) xor (b and c))
                h = g
                g = f
                f = e
                e = d + t1
                d = c
                c = b
                b = a
                a = t1 + t2
            }
            s[0] = a
            s[1] = b
            s[2] = c
            s[3] = d
            s[4] = e
            s[5] = f
            s[6] = g
            s[7] = h
        }

        private val PRIMES = generateSequence(2) { it + 1 }.filter { n -> (2 until n).none { n % it == 0 } }.take(ROUNDS).toList()

        /** First 32 bits of the fractional part of the [root]-th root of [n] (FIPS 180-4), in exact integer arithmetic. */
        private fun rootFraction(n: Int, root: Int): Int {
            val scaled = java.math.BigInteger.valueOf(n.toLong()).shiftLeft(Int.SIZE_BITS * root)
            var low = java.math.BigInteger.ZERO
            var high = java.math.BigInteger.ONE.shiftLeft(Int.SIZE_BITS + Byte.SIZE_BITS)
            while (high - low > java.math.BigInteger.ONE) {
                val middle = (low + high).shiftRight(1)
                if (middle.pow(root) <= scaled) low = middle else high = middle
            }
            return low.toInt()
        }

        private val INITIAL = IntArray(STATE_WORDS) { rootFraction(PRIMES[it], 2) }
        private val K = IntArray(ROUNDS) { rootFraction(PRIMES[it], 3) }
    }
}
