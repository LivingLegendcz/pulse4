package app.pulse4.android.reticulum

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters

/**
 * Ratchety ve stylu Reticulum (`RNS.Destination` s `enable_ratchets`), bezpečnostní audit M5.
 *
 * - Vlastní doručovací destinace drží kruh X25519 klíčů. Při announce se klíč otočí, pokud od posledního uplynul
 *   [ROTATION_INTERVAL_SEC] (RNS `RATCHET_INTERVAL`), a ponechá se nejvýš [MAX_RETAINED] posledních (RNS `RATCHET_COUNT`).
 * - Announce nese veřejný klíč aktuálního ratchetu (context flag + 32 B před podpisem), takže LXMF klienti i Pulse4
 *   šifrují na něj a ne na statický klíč identity. Po smazání starého ratchetu už zaznamenané zprávy nejdou dešifrovat.
 * - ID ratchetu = `SHA-256(pub)[:10]`, stejně jako `RNS.Identity._get_ratchet_id`.
 */
object RnsRatchets {
    const val ROTATION_INTERVAL_SEC = 30L * 60L
    const val MAX_RETAINED = 512

    /** Jak dlouho odesílatel věří ratchetu z announce. Kratší než doba držení u příjemce (512 × 30 min ≈ 10,6 dne). */
    const val PEER_RATCHET_MAX_AGE_SEC = 7L * 24L * 3600L
    const val RATCHET_ID_BYTES = 10

    private const val FORMAT_VERSION = 1
    private val random = SecureRandom()

    class Key(val priv32: ByteArray, val createdSec: Long) {
        init {
            require(priv32.size == 32) { "Ratchet private key must be 32 bytes" }
        }

        val privateKey: X25519PrivateKeyParameters get() = X25519PrivateKeyParameters(priv32, 0)
        val pub32: ByteArray by lazy { privateKey.generatePublicKey().encoded }
        val id: ByteArray by lazy { ratchetId(pub32) }
    }

    fun ratchetId(pub32: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(pub32).copyOf(RATCHET_ID_BYTES)

    fun newKey(nowSec: Long): Key = Key(ByteArray(32).also { random.nextBytes(it) }, nowSec)

    /**
     * Vrátí kruh po případném otočení: nový klíč je první, nejstarší nad limit [maxRetained] se zahodí a vynulují.
     * Druhá hodnota říká, zda došlo ke změně (je potřeba uložit).
     */
    fun rotateIfDue(
        ring: List<Key>,
        nowSec: Long,
        intervalSec: Long = ROTATION_INTERVAL_SEC,
        maxRetained: Int = MAX_RETAINED,
    ): Pair<List<Key>, Boolean> {
        val newest = ring.firstOrNull()
        if (newest != null && nowSec - newest.createdSec < intervalSec && nowSec >= newest.createdSec) {
            return ring to false
        }
        val rotated = listOf(newKey(nowSec)) + ring
        rotated.drop(maxRetained).forEach { it.priv32.fill(0) }
        return rotated.take(maxRetained) to true
    }

    fun findById(ring: List<Key>, id: ByteArray): Key? = ring.firstOrNull { MessageDigest.isEqual(it.id, id) }

    /** Binární formát pro zapečetěné uložení: `ver(1) | count(4) | { created(8) | priv(32) }*`. */
    fun encode(ring: List<Key>): ByteArray {
        val bos = ByteArrayOutputStream(5 + ring.size * 40)
        DataOutputStream(bos).use { out ->
            out.writeByte(FORMAT_VERSION)
            out.writeInt(ring.size)
            ring.forEach {
                out.writeLong(it.createdSec)
                out.write(it.priv32)
            }
        }
        return bos.toByteArray()
    }

    fun decode(bytes: ByteArray): List<Key>? = runCatching {
        DataInputStream(bytes.inputStream()).use { input ->
            if (input.readUnsignedByte() != FORMAT_VERSION) return null
            val count = input.readInt()
            if (count < 0 || count > MAX_RETAINED || bytes.size != 5 + count * 40) return null
            List(count) {
                val created = input.readLong()
                val priv = ByteArray(32).also { input.readFully(it) }
                Key(priv, created)
            }
        }
    }.getOrNull()

    /**
     * Audit 2026-12 (5): rozhodne, zda ratchet z ověřeného announce kontaktu nahradí uložený. Vrací čas, od kterého
     * se počítá jeho stáří (čas announce, nejvýš teď), nebo null, když se announce ignoruje: je starší nebo stejně
     * starý jako announce uloženého ratchetu, nebo nemá časovou značku, ačkoli uložený ji má. Přehraný starý announce
     * tak nepřepíše aktuální ratchet a ani se nezačne počítat jako čerstvý.
     */
    fun peerRatchetUpdate(
        prevPub32: ByteArray?,
        prevAnnounceSec: Long,
        newPub32: ByteArray,
        newAnnounceSec: Long,
        nowSec: Long,
    ): Long? {
        val hasPrev = prevPub32 != null
        val olderOrDuplicateTimed = hasPrev && prevAnnounceSec > 0L && newAnnounceSec <= prevAnnounceSec
        val bothUnstamped = hasPrev && prevAnnounceSec <= 0L && newAnnounceSec <= 0L
        val sameUnstamped = bothUnstamped && prevPub32.contentEquals(newPub32)
        return when {
            olderOrDuplicateTimed || sameUnstamped -> null
            newAnnounceSec > 0L -> minOf(nowSec, newAnnounceSec)
            else -> nowSec
        }
    }
}
