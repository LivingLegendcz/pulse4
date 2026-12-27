@file:Suppress("MagicNumber") // posuny a rotace dané normou SHA-256 (FIPS 180-4)

package app.pulse4.android.reticulum

import java.nio.ByteBuffer
import java.security.SecureRandom

/**
 * Finds a stamp of [size] bytes (32 in a mailbox, 14 in network packets) for which `SHA-256(workblock + stamp)` is below the target of [cost] (fractional, as LXMF 1.3.2
 * counts it). The usual mailbox asks for about 750 000 attempts and an own announce for about 33 million, so every step
 * of an attempt matters on a phone: the state after the workblock is computed once, only the last two whole words of the
 * stamp change, the rounds before them are shared by all attempts, and nothing is allocated or passed to a native library.
 */
internal class StampSearch(workblock: ByteArray, cost: Double, size: Int = LxmfStamper.STAMP_SIZE) {
    private val target: Long = target(cost)
    private val state = IntArray(STATE_WORDS)

    /** Rounds computed in advance: all those before the first changing word. */
    private val shared = IntArray(STATE_WORDS)

    /** Random stamp the search starts from; the counter replaces its bytes from [counterOffset]. */
    private val start = ByteArray(size).also { SecureRandom().nextBytes(it) }
    private val counterOffset: Int

    /** Block with the counter; `block[counterAt]` and the word after it hold the counter. */
    private val block = IntArray(ROUNDS)
    private val counterAt: Int

    /** Schedule of the block after the counter, if there is one: the same for every attempt. */
    private val padding: IntArray?
    private val out = IntArray(STATE_WORDS)
    private val scratch = IntArray(STATE_WORDS)

    init {
        // The whole message with SHA-256 padding: 0x80, zeros and the length in bits.
        val end = workblock.size + size
        val message = (workblock + start).copyOf((end + PADDING_BYTES + BLOCK_BYTES - 1) / BLOCK_BYTES * BLOCK_BYTES)
        message[end] = Byte.MIN_VALUE
        ByteBuffer.wrap(message).putLong(message.size - Long.SIZE_BYTES, end * Byte.SIZE_BITS.toLong())

        val counterWord = end / WORD_BYTES - 2
        counterOffset = counterWord * WORD_BYTES - workblock.size
        counterAt = counterWord % BLOCK_WORDS
        val counterBlock = counterWord / BLOCK_WORDS
        val blocks = message.size / BLOCK_BYTES
        require(counterOffset >= 0 && counterAt < BLOCK_WORDS - 1 && blocks - counterBlock <= 2) {
            "Unsupported sizes: workblock ${workblock.size}, stamp $size"
        }
        INITIAL.copyInto(state)
        repeat(counterBlock) { compress(state, IntArray(ROUNDS).also { w -> load(w, message, it) }) }
        load(block, message, counterBlock)
        padding = if (counterBlock + 1 < blocks) IntArray(ROUNDS).also { load(it, message, counterBlock + 1) } else null
        state.copyInto(shared)
        rounds(shared, block, 0, counterAt)
    }

    /** Tries [attempts] stamps; the search goes on from there in the next call. */
    fun next(attempts: Int): ByteArray? {
        repeat(attempts) {
            if (++block[counterAt + 1] == 0) {
                block[counterAt]++
            }
            expand(block)
            shared.copyInto(out)
            rounds(out, block, counterAt, ROUNDS)
            for (i in 0 until STATE_WORDS) out[i] += state[i]
            padding?.let { compress(out, it) }
            val head = (out[0].toLong() shl Int.SIZE_BITS) or (out[1].toLong() and WORD_MASK)
            if (java.lang.Long.compareUnsigned(head, target) < 0) return stamp()
        }
        return null
    }

    private fun stamp(): ByteArray = start.copyOf().also {
        ByteBuffer.wrap(it).putInt(counterOffset, block[counterAt]).putInt(counterOffset + WORD_BYTES, block[counterAt + 1])
    }

    private fun compress(s: IntArray, w: IntArray) {
        s.copyInto(scratch)
        rounds(scratch, w, 0, ROUNDS)
        for (i in 0 until STATE_WORDS) s[i] += scratch[i]
    }

    companion object {
        private const val STATE_WORDS = 8
        private const val BLOCK_WORDS = 16
        private const val WORD_BYTES = 4
        private const val BLOCK_BYTES = 64
        private const val PADDING_BYTES = 1 + Long.SIZE_BYTES
        private const val ROUNDS = 64
        private const val WORD_MASK = 0xFFFFFFFFL
        private const val HASH_BITS = 256
        private const val HEAD_BITS = 64

        /** Upper bound (exclusive, unsigned) for the first 64 bits of the hash. */
        private fun target(cost: Double): Long = RnsStamps.target(cost)?.shiftRight(HASH_BITS - HEAD_BITS)?.toLong() ?: -1L

        /** Schedule of the [index]-th block of [message]. */
        private fun load(w: IntArray, message: ByteArray, index: Int) {
            ByteBuffer.wrap(message, index * BLOCK_BYTES, BLOCK_BYTES).asIntBuffer().get(w, 0, BLOCK_WORDS)
            expand(w)
        }

        private fun expand(w: IntArray) {
            for (i in BLOCK_WORDS until ROUNDS) {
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
