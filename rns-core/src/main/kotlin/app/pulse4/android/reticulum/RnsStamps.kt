package app.pulse4.android.reticulum

import java.math.BigInteger
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters

/**
 * Síťové stampy Reticula (RNS 1.6+, `RNS/Stamps.py`): proof-of-work na announce, path requestech a link requestech.
 *
 * RNS 1.6.2 je standardně vynucuje (`Transport.STAMPS_ENFORCED`, `LR_STAMPS_ENFORCED`), takže pakety bez stampu
 * transportní uzly i cílové destinace zahazují.
 *
 * - Hodnota stampu je `SHA-256(workblock + stamp)` porovnaná s cílem odvozeným z desetinné ceny
 *   (fixed-point 8 bitů, tabulka mantis [TAB] převzatá 1:1 z RNS, ověřená SHA-256 otiskem v testu).
 * - Workblock se u síťových stampů nerozšiřuje (`expand_rounds = 0`), tj. workblock = materiál.
 * - Announce: materiál `dest16 + pubKey64 + nameHash10`, stamp 14 B, na konec app-data se přidá
 *   ext payload `0xC1 | flags | stamp14 | lrCostFrac | lrCostInt` (podepsaný spolu s announce).
 * - Path request: materiál `dest16 + tag16`, payload `dest16 | requestorId16 | tag16 | 0xC1 | 0x00 | stamp14`.
 * - Link request ("keystamp"): efemérní X25519 klíč se generuje tak dlouho, dokud
 *   `SHA-256(dest16 + ephEd25519Pub32 + x25519Pub32)` nesplní link cost cíle.
 */
object RnsStamps {
    const val STAMP_LENGTH = 14
    const val EXT_MARKER = 0xC1
    const val EXT_HEADER_LENGTH = 2
    const val EXT_PAYLOAD_LENGTH = EXT_HEADER_LENGTH + STAMP_LENGTH + 2

    const val COST_FP_BITS = 8
    const val COST_FP = 1 shl COST_FP_BITS
    const val MANTISSA_BITS = 33
    const val STAMP_COST_CAP = 100

    /** RNS `Transport.DESTINATION_VALUE`: cílová hodnota stampu vlastních announce. */
    const val DESTINATION_VALUE = 25.0
    /** RNS `Transport.DESTINATION_COST`: výchozí minimum, které vyžaduje přijímající rozhraní. */
    const val DESTINATION_COST = 23.5
    /** RNS `Transport.PR_VALUE` / `PR_COST`. */
    const val PR_VALUE = 15.8
    /** RNS `Transport.LR_COST`: link cost, když cíl žádnou cenu neohlásil. */
    const val LR_COST = 12.5

    /** Prahová hodnota, od které ext payload v cizím announce bereme jako stamp (chrání před náhodnou shodou markeru). */
    private const val EXT_DETECT_MIN_VALUE = 8.0

    // RNS/Stamps.py TAB: normalizované mantisy 2^(f/256) * 2^33, TAB_DIGEST 55ba3ce1…4f48.
    internal val TAB = longArrayOf(
        0x200000000L, 0x201635f4bL, 0x202c7b53fL, 0x2042d0287L, 0x2059347ceL, 0x206fa85c2L,
        0x20862bd0dL, 0x209cbee5eL, 0x20b361a62L, 0x20ca141c7L, 0x20e0d653bL, 0x20f7a856eL,
        0x210e8a30eL, 0x21257beccL, 0x213c7d958L, 0x21538f363L, 0x216ab0d9fL, 0x2181e28bcL,
        0x21992456eL, 0x21b076467L, 0x21c7d865aL, 0x21df4abfbL, 0x21f6cd5ffL, 0x220e6051aL,
        0x222603a02L, 0x223db756bL, 0x22557b80dL, 0x226d5029eL, 0x2285355d5L, 0x229d2b269L,
        0x22b531914L, 0x22cd48a8eL, 0x22e57078fL, 0x22fda90d2L, 0x2315f2711L, 0x232e4cb06L,
        0x2346b7d6dL, 0x235f33f02L, 0x2377c1080L, 0x23905f2a5L, 0x23a90e62dL, 0x23c1cebd6L,
        0x23daa045fL, 0x23f383087L, 0x240c7710cL, 0x24257c6afL, 0x243e9322fL, 0x2457bb44fL,
        0x2470f4dceL, 0x248a3ff70L, 0x24a39c9f6L, 0x24bd0ae23L, 0x24d68acbcL, 0x24f01c683L,
        0x2509bfc3eL, 0x252374eb2L, 0x253d3bea3L, 0x255714cdaL, 0x2570ffa1bL, 0x258afc72eL,
        0x25a50b4dcL, 0x25bf2c3ecL, 0x25d95f527L, 0x25f3a4957L, 0x260dfc146L, 0x262865dbdL,
        0x2642e1f89L, 0x265d70775L, 0x26781164cL, 0x2692c4cdcL, 0x26ad8abf2L, 0x26c86345bL,
        0x26e34e6e7L, 0x26fe4c463L, 0x27195cda0L, 0x27348036eL, 0x274fb669cL, 0x276aff7fdL,
        0x27865b862L, 0x27a1ca89dL, 0x27bd4c982L, 0x27d8e1be3L, 0x27f48a095L, 0x28104586cL,
        0x282c1443eL, 0x2847f64e1L, 0x2863ebb2aL, 0x287ff47f0L, 0x289c10c0cL, 0x28b840854L,
        0x28d483da3L, 0x28f0dacd1L, 0x290d456b8L, 0x2929c3c32L, 0x294655e1aL, 0x2962fbd4dL,
        0x297fb5aa6L, 0x299c83702L, 0x29b96533fL, 0x29d65b03bL, 0x29f364ed3L, 0x2a1082fe8L,
        0x2a2db5459L, 0x2a4afbd07L, 0x2a6856ad3L, 0x2a85c5e9eL, 0x2aa34994bL, 0x2ac0e1bbdL,
        0x2ade8e6d6L, 0x2afc4fb7cL, 0x2b1a25a92L, 0x2b38104ffL, 0x2b560fba9L, 0x2b7423f75L,
        0x2b924d14bL, 0x2bb08b213L, 0x2bcede2b5L, 0x2bed4641bL, 0x2c0bc372eL, 0x2c2a55cd9L,
        0x2c48fd607L, 0x2c67ba3a3L, 0x2c868c699L, 0x2ca573fd7L, 0x2cc47104aL, 0x2ce3838e1L,
        0x2d02aba89L, 0x2d21e9633L, 0x2d413cccfL, 0x2d60a5f4eL, 0x2d8024ea1L, 0x2d9fb9bbaL,
        0x2dbf6478cL, 0x2ddf2530bL, 0x2dfefbf2aL, 0x2e1ee8cdeL, 0x2e3eebd1dL, 0x2e5f050ddL,
        0x2e7f34914L, 0x2e9f7a6baL, 0x2ebfd6ac8L, 0x2ee049635L, 0x2f00d29fbL, 0x2f2172715L,
        0x2f4228e7dL, 0x2f62f612eL, 0x2f83da026L, 0x2fa4d4c5fL, 0x2fc5e66d9L, 0x2fe70f092L,
        0x30084ea87L, 0x3029a55baL, 0x304b13329L, 0x306c983d7L, 0x308e348c4L, 0x30afe82f3L,
        0x30d1b3368L, 0x30f395b26L, 0x31158fb31L, 0x3137a148fL, 0x3159ca845L, 0x317c0b75aL,
        0x319e642d6L, 0x31c0d4bc1L, 0x31e35d322L, 0x3205fda05L, 0x3228b6172L, 0x324b86a75L,
        0x326e6f619L, 0x32917056bL, 0x32b489979L, 0x32d7bb34eL, 0x32fb053fbL, 0x331e67c8fL,
        0x3341e2e19L, 0x3365769aaL, 0x338923054L, 0x33ace8329L, 0x33d0c633cL, 0x33f4bd1a0L,
        0x3418ccf6bL, 0x343cf5db1L, 0x346137d89L, 0x348593008L, 0x34aa07647L, 0x34ce9515eL,
        0x34f33c266L, 0x3517fca78L, 0x353cd6aafL, 0x3561ca426L, 0x3586d77faL, 0x35abfe747L,
        0x35d13f32bL, 0x35f699cc4L, 0x361c0e531L, 0x36419cd93L, 0x366745709L, 0x368d082b6L,
        0x36b2e51bcL, 0x36d8dc53eL, 0x36feede5fL, 0x372519e44L, 0x374b60614L, 0x3771c16f3L,
        0x37983d209L, 0x37bed387eL, 0x37e584b7aL, 0x380c50c28L, 0x383337bb0L, 0x385a39b3fL,
        0x388156bffL, 0x38a88ef1fL, 0x38cfe25caL, 0x38f751131L, 0x391edb280L, 0x394680aeaL,
        0x396e41b9dL, 0x39961e5cdL, 0x39be16aabL, 0x39e62ab6bL, 0x3a0e5a940L, 0x3a36a6561L,
        0x3a5f0e101L, 0x3a8791d59L, 0x3ab031b9fL, 0x3ad8edd0cL, 0x3b01c62d9L, 0x3b2abae3fL,
        0x3b53cc07bL, 0x3b7cf9ac7L, 0x3ba643e60L, 0x3bcfaac83L, 0x3bf92e66fL, 0x3c22ced63L,
        0x3c4c8c29eL, 0x3c7666762L, 0x3ca05dcf1L, 0x3cca7248cL, 0x3cf4a3f78L, 0x3d1ef2ef9L,
        0x3d495f454L, 0x3d73e90cfL, 0x3d9e905b1L, 0x3dc955443L, 0x3df437dccL, 0x3e1f38396L,
        0x3e4a566edL, 0x3e759291bL, 0x3ea0ecb6dL, 0x3ecc64f31L, 0x3ef7fb5b3L, 0x3f23b0044L,
        0x3f4f83033L, 0x3f7b746d2L, 0x3fa784571L, 0x3fd3b2d65L,
    )

    fun costToFp(cost: Double): Int {
        val v = kotlin.math.floor(cost * COST_FP + 0.5).toLong()
        return v.coerceIn(0L, (STAMP_COST_CAP * COST_FP).toLong()).toInt()
    }

    fun quantizeCost(cost: Double): Double = costToFp(cost).toDouble() / COST_FP

    /** Dvoubajtová reprezentace ceny `(int, frac)` dle `fp_to_bytes`. */
    fun costToBytes(cost: Double): ByteArray {
        val fp = costToFp(cost)
        return byteArrayOf(((fp shr COST_FP_BITS) and 0xFF).toByte(), (fp and 0xFF).toByte())
    }

    fun costFromBytes(intPart: Int, fracPart: Int): Double =
        (((intPart and 0xFF) shl COST_FP_BITS) or (fracPart and 0xFF)).toDouble() / COST_FP

    /** Číselný cíl: SHA-256 produkt (big-endian) musí být ≤ cíl. `null` = libovolný stamp vyhoví. */
    fun target(cost: Double): BigInteger? {
        val fp = costToFp(cost)
        val rem = 256 * COST_FP - fp
        val i = rem / COST_FP
        val f = rem % COST_FP
        val t = BigInteger.valueOf(TAB[f]).shiftLeft(i).shiftRight(MANTISSA_BITS)
        return if (t.bitLength() > 256) null else t
    }

    /** Cíl jako 32 B big-endian pole pro rychlé porovnání. */
    private fun targetBytes(cost: Double): ByteArray? {
        val t = target(cost) ?: return null
        val raw = t.toByteArray()
        val out = ByteArray(32)
        val src = if (raw.size > 32) raw.copyOfRange(raw.size - 32, raw.size) else raw
        System.arraycopy(src, 0, out, 32 - src.size, src.size)
        return out
    }

    private fun leq(hash: ByteArray, target: ByteArray): Boolean {
        for (i in 0 until 32) {
            val a = hash[i].toInt() and 0xFF
            val b = target[i].toInt() and 0xFF
            if (a != b) return a < b
        }
        return true
    }

    private fun sha256(vararg parts: ByteArray): ByteArray {
        val md = MessageDigest.getInstance("SHA-256")
        parts.forEach { md.update(it) }
        return md.digest()
    }

    fun isValid(workblock: ByteArray, stamp: ByteArray, cost: Double): Boolean {
        val t = targetBytes(cost) ?: return true
        return leq(sha256(workblock, stamp), t)
    }

    /** Desetinná hodnota stampu dle RNS `stamp_value` (zaokrouhlená dolů na mřížku 1/256). */
    fun value(workblock: ByteArray, stamp: ByteArray): Double {
        val hn = BigInteger(1, sha256(workblock, stamp))
        if (hn.signum() == 0) return 256.0
        val nb = MANTISSA_BITS + 1
        val bl = hn.bitLength()
        val lz = 256 - bl
        val mn = if (bl > nb) hn.shiftRight(bl - nb).toLong() else hn.shiftLeft(nb - bl).toLong()
        var count = 0
        while (count < TAB.size && TAB[count] <= mn) count++
        val valueFp = ((lz + 1) shl COST_FP_BITS) - count
        return valueFp.toDouble() / COST_FP
    }

    private fun defaultThreads(): Int = Runtime.getRuntime().availableProcessors().coerceIn(1, 4)

    /**
     * Najde stamp délky [size] s hodnotou ≥ [cost] nad [workblock]. Paralelně ve [threads] vláknech,
     * s časovým stropem a kooperativním zrušením. Vrací `null` při vypršení nebo zrušení.
     */
    fun generate(
        workblock: ByteArray,
        cost: Double,
        size: Int = STAMP_LENGTH,
        threads: Int = defaultThreads(),
        maxDurationMs: Long = 120_000L,
        isCancelled: () -> Boolean = { false },
    ): ByteArray? {
        require(size in 1..64)
        val rng = SecureRandom()
        val tgt = targetBytes(cost) ?: return ByteArray(size).also { rng.nextBytes(it) }
        val base = MessageDigest.getInstance("SHA-256").apply { update(workblock) }
        val found = AtomicReference<ByteArray?>(null)
        val stop = AtomicBoolean(false)
        val deadlineNs = if (maxDurationMs > 0) System.nanoTime() + maxDurationMs * 1_000_000L else Long.MAX_VALUE
        val n = threads.coerceAtLeast(1)
        val seeds = List(n) { ByteArray(size).also { rng.nextBytes(it) } }
        val work = { idx: Int ->
            val candidate = seeds[idx]
            var attempt = 0L
            while (!stop.get()) {
                if ((attempt and 0x3FFL) == 0L && (isCancelled() || System.nanoTime() >= deadlineNs)) {
                    stop.set(true)
                    break
                }
                val md = base.clone() as MessageDigest
                md.update(candidate)
                if (leq(md.digest(), tgt)) {
                    if (found.compareAndSet(null, candidate.copyOf())) stop.set(true)
                    break
                }
                // little-endian inkrement kandidáta
                var k = 0
                while (k < size) {
                    val b = (candidate[k] + 1).toByte()
                    candidate[k] = b
                    if (b.toInt() != 0) break
                    k++
                }
                attempt++
            }
        }
        if (n == 1) {
            work(0)
        } else {
            val ts = List(n) { idx -> Thread({ work(idx) }, "rns-stamp-$idx").apply { isDaemon = true; priority = Thread.MIN_PRIORITY } }
            ts.forEach { it.start() }
            ts.forEach { it.join() }
        }
        return found.get()
    }

    // ---- Announce -----------------------------------------------------------------------------------------------

    fun announceMaterial(dest16: ByteArray, pubKey64: ByteArray, nameHash10: ByteArray): ByteArray =
        dest16 + pubKey64 + nameHash10

    /** Ext payload na konec app-data announce: `0xC1 | flags | stamp14 | lrCostFrac | lrCostInt`. */
    fun announceExtPayload(stamp: ByteArray, linkCost: Double = 0.0, flags: Int = 0x00): ByteArray {
        require(stamp.size == STAMP_LENGTH)
        val cb = costToBytes(linkCost)
        return byteArrayOf(EXT_MARKER.toByte(), flags.toByte()) + stamp + byteArrayOf(cb[1], cb[0])
    }

    data class AnnounceExt(
        val stamp: ByteArray,
        val stampValue: Double,
        val linkCost: Double,
        /** App-data bez ext payloadu (tak, jak je vidí aplikace v RNS). */
        val appData: ByteArray,
    )

    /**
     * Rozpozná ext payload na konci app-data ověřeného announce (stejná pravidla jako `Identity.validate_announce`).
     * Vrací `null`, pokud announce stamp nenese.
     */
    fun parseAnnounceExt(appData: ByteArray, material: ByteArray): AnnounceExt? {
        if (appData.size < EXT_PAYLOAD_LENGTH) return null
        val ext = appData.copyOfRange(appData.size - EXT_PAYLOAD_LENGTH, appData.size)
        if ((ext[0].toInt() and 0xFF) != EXT_MARKER) return null
        val anchor = ext[EXT_PAYLOAD_LENGTH - 1].toInt() and 0xFF
        if ((anchor and 0x80) != 0) return null
        val linkCost = costFromBytes(anchor and 0x7F, ext[EXT_PAYLOAD_LENGTH - 2].toInt())
        if (linkCost > STAMP_COST_CAP) return null
        val stamp = ext.copyOfRange(EXT_HEADER_LENGTH, EXT_HEADER_LENGTH + STAMP_LENGTH)
        val v = value(material, stamp)
        if (v < EXT_DETECT_MIN_VALUE) return null
        return AnnounceExt(stamp, v, linkCost, appData.copyOfRange(0, appData.size - EXT_PAYLOAD_LENGTH))
    }

    // ---- Path request -------------------------------------------------------------------------------------------

    fun pathRequestMaterial(dest16: ByteArray, tag16: ByteArray): ByteArray = dest16 + tag16

    /** Data path requestu ve formátu RNS 1.6+: `dest16 | requestorId16 | tag16 | 0xC1 | 0x00 | stamp14`. */
    fun stampedPathRequestData(
        dest16: ByteArray,
        requestorId16: ByteArray,
        tag16: ByteArray,
        cost: Double = PR_VALUE,
        maxDurationMs: Long = 15_000L,
    ): ByteArray? {
        require(dest16.size == 16 && requestorId16.size == 16 && tag16.size == 16)
        val stamp = generate(pathRequestMaterial(dest16, tag16), cost, threads = 1, maxDurationMs = maxDurationMs)
            ?: return null
        return dest16 + requestorId16 + tag16 + byteArrayOf(EXT_MARKER.toByte(), 0x00) + stamp
    }

    // ---- Link request keystamp ----------------------------------------------------------------------------------

    fun linkRequestMaterial(dest16: ByteArray, ephEdPub32: ByteArray): ByteArray = dest16 + ephEdPub32

    fun keystampValid(dest16: ByteArray, ephEdPub32: ByteArray, xPub32: ByteArray, cost: Double): Boolean =
        isValid(linkRequestMaterial(dest16, ephEdPub32), xPub32, cost)

    /**
     * Vygeneruje efemérní X25519 klíč, jehož veřejná část splní link cost [cost] (RNS `generate_stamped_key`).
     * Pro cost 0 vrátí obyčejný náhodný klíč. `null` při vypršení nebo zrušení.
     */
    fun generateStampedX25519(
        dest16: ByteArray,
        ephEdPub32: ByteArray,
        cost: Double,
        maxDurationMs: Long = 30_000L,
        isCancelled: () -> Boolean = { false },
    ): X25519PrivateKeyParameters? {
        val rng = SecureRandom()
        val tgt = targetBytes(cost)
        val base = MessageDigest.getInstance("SHA-256").apply { update(linkRequestMaterial(dest16, ephEdPub32)) }
        val deadlineNs = System.nanoTime() + maxDurationMs * 1_000_000L
        val seed = ByteArray(32)
        var attempt = 0L
        try {
            while (true) {
                if ((attempt and 0x3FL) == 0L && attempt > 0 && (isCancelled() || System.nanoTime() >= deadlineNs)) return null
                rng.nextBytes(seed)
                val priv = X25519PrivateKeyParameters(seed, 0)
                if (tgt == null) return priv
                val md = base.clone() as MessageDigest
                md.update(priv.generatePublicKey().encoded)
                if (leq(md.digest(), tgt)) return priv
                attempt++
            }
        } finally {
            seed.fill(0)
        }
    }
}
