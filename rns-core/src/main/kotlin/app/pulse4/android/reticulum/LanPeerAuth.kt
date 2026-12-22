package app.pulse4.android.reticulum

import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import org.bouncycastle.crypto.agreement.X25519Agreement
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PublicKeyParameters

/**
 * Autentizace přímých peerů v místní Wi-Fi (bezpečnostní audit M2/M3).
 *
 * - Služba mDNS se ohlašuje pod náhodným jménem bez trvalé adresy, takže kolemjdoucí v síti nevidí identitu.
 * - Kontakt se pozná challenge-response: klient pošle náhodný nonce a server vrátí HMAC tagy pro každý svůj kontakt.
 *   Tag umí spočítat jen ten, kdo zná jeden z privátních X25519 klíčů dvojice, takže útočník se nemůže vydávat
 *   za kontakt, ani když zná jeho veřejnou adresu.
 * - Doručení po LAN se počítá jen s ACK tagem nad hashem těla, jinak klient pokračuje přes bránu.
 *
 * Párový klíč je symetrický: `pairKey(a, B) == pairKey(b, A)`.
 */
object LanPeerAuth {
    const val SERVICE_PREFIX = "Pulse4-"
    const val NONCE_HEX_LEN = 32
    const val TAG_HEX_LEN = 32
    const val MAX_TAGS = 128

    private const val PAIR_SALT = "pulse4-lan-pair-v1"
    private const val WHO_LABEL = "pulse4-lan-who-v1:"
    private const val WHO_BOUND_LABEL = "pulse4-lan-who-v2:"
    private const val ACK_LABEL = "pulse4-lan-ack-v1:"
    private const val NEARBY_LABEL = "pulse4-nearby-v1:"
    private const val DECOY_SALT = "pulse4-lan-decoy-v1"
    private const val DECOY_LABEL = "pulse4-lan-who-decoy-v1:"
    private const val TAG_BYTES = TAG_HEX_LEN / 2

    private val random = SecureRandom()
    private val HEX_RE = Regex("^[0-9a-f]+$")

    /** Náhodné jméno služby pro jednu relaci; neobsahuje identitu zařízení. */
    fun randomServiceName(): String = SERVICE_PREFIX + randomHex(8)

    fun newNonceHex(): String = randomHex(NONCE_HEX_LEN / 2)

    fun isValidNonceHex(nonce: String): Boolean = nonce.length == NONCE_HEX_LEN && HEX_RE.matches(nonce)

    /** Symetrický párový klíč `HMAC-SHA256(salt, X25519(self, peer))`; odmítá nulový sdílený klíč. */
    fun pairKey(selfXPriv: X25519PrivateKeyParameters, peerXPub32: ByteArray): ByteArray {
        require(peerXPub32.size == 32) { "X25519 public key must be 32 bytes" }
        val agreement = X25519Agreement()
        agreement.init(selfXPriv)
        val shared = ByteArray(agreement.agreementSize)
        agreement.calculateAgreement(X25519PublicKeyParameters(peerXPub32, 0), shared, 0)
        var acc = 0
        for (b in shared) acc = acc or (b.toInt() and 0xFF)
        check(acc != 0) { "All-zero X25519 shared secret" }
        return try {
            hmac(PAIR_SALT.toByteArray(Charsets.UTF_8), shared)
        } finally {
            shared.fill(0)
        }
    }

    /** Tag, kterým server prokazuje, že je kontaktem klienta, pro konkrétní [nonceHex]. */
    fun whoTag(pairKey: ByteArray, nonceHex: String): String =
        tagHex(pairKey, (WHO_LABEL + nonceHex).toByteArray(Charsets.UTF_8))

    /**
     * Audit 2026-12 (4): tag svázaný s koncovým bodem, na kterém server odpověděl ([endpointKey] jeho lokální adresy
     * a portu). Klient ho ověřuje proti adrese, na kterou se připojil, takže jiný kontakt nemůže odpověď skutečného
     * kontaktu přeposlat ze své adresy a převzít jeho LAN trasu.
     */
    fun whoTagBound(pairKey: ByteArray, nonceHex: String, endpointKey: String): String =
        tagHex(pairKey, (WHO_BOUND_LABEL + nonceHex + ":" + endpointKey).toByteArray(Charsets.UTF_8))

    /** Kanonický klíč koncového bodu: adresa bez scope (IPv4-mapped IPv6 jako IPv4) a port. */
    fun endpointKey(address: ByteArray, port: Int): String {
        val mappedPrefix = ByteArray(10) + byteArrayOf(0xFF.toByte(), 0xFF.toByte())
        val canonical = if (address.size == 16 && address.copyOfRange(0, 12).contentEquals(mappedPrefix)) {
            address.copyOfRange(12, 16)
        } else {
            address
        }
        return canonical.toHex() + ":" + port
    }

    /**
     * Klíč pro výplňové tagy odpovědi `/pulse4/who` ([whoResponseBody]). Odvozuje se od dlouhodobého klíče telefonu,
     * aby výplň pro stejný dotaz vyšla stejně i po restartu aplikace.
     */
    fun decoyKey(selfXPriv: X25519PrivateKeyParameters): ByteArray {
        val raw = selfXPriv.encoded
        return try {
            hmac(DECOY_SALT.toByteArray(Charsets.UTF_8), raw)
        } finally {
            raw.fill(0)
        }
    }

    /**
     * Tělo odpovědi `/pulse4/who`: vždy přesně [MAX_TAGS] tagů v náhodném pořadí (šestý audit 2026-12-16, nález 10).
     * Dřív mělo tolik řádků, kolik má telefon kontaktů, takže kdokoli ve stejné Wi-Fi z délky odpovědi poznal
     * počet kontaktů a mohl podle něj telefon poznávat i přes náhodné jméno služby.
     *
     * Skutečné tagy [realTags] se doplní výplňovými. Výplň je HMAC pod [decoyKey] nad stejným dotazem a pořadovým
     * číslem, takže ji bez klíče nejde odlišit od skutečného tagu a na opakovaný stejný dotaz vyjde stejně: kdyby byla
     * pokaždé náhodná, zůstaly by při opakování stejné jen skutečné tagy a daly by se spočítat.
     */
    fun whoResponseBody(realTags: List<String>, decoyKey: ByteArray, nonceHex: String, endpointKey: String): String {
        val tags = realTags.take(MAX_TAGS).toMutableList()
        var index = 0
        while (tags.size < MAX_TAGS) {
            tags += tagHex(decoyKey, (DECOY_LABEL + nonceHex + ":" + endpointKey + ":" + index++).toByteArray(Charsets.UTF_8))
        }
        tags.shuffle(random)
        return tags.joinToString("\n")
    }

    /** ACK tag nad SHA-256 těla, který server vrací po přijetí zprávy od kontaktu. */
    fun ackTag(pairKey: ByteArray, body: ByteArray): String {
        val bodyHash = MessageDigest.getInstance("SHA-256").digest(body)
        return tagHex(pairKey, ACK_LABEL.toByteArray(Charsets.UTF_8) + bodyHash)
    }

    /**
     * Přímé předání přes Bluetooth: tag dokazuje znalost párového klíče pro jedno konkrétní spojení. [transcript]
     * jsou úvodní zprávy obou stran (s jejich náhodnými čísly), takže starý tag nejde přehrát; [role] odlišuje
     * strany, takže nejde vrátit ani tag, který protistrana sama poslala.
     */
    fun nearbyTag(pairKey: ByteArray, role: String, transcript: ByteArray): String {
        val hash = MessageDigest.getInstance("SHA-256").digest(transcript)
        return tagHex(pairKey, (NEARBY_LABEL + role + ":").toByteArray(Charsets.UTF_8) + hash)
    }

    /**
     * Náhodná výplň ve tvaru tagu pro předání přes Bluetooth. Na rozdíl od [whoResponseBody] nemusí vyjít při opakování
     * stejně: do [nearbyTag] vstupuje i čerstvé náhodné číslo odpovídajícího, takže se neopakují ani skutečné tagy.
     */
    fun decoyTag(): String = randomHex(TAG_BYTES)

    /** Porovnání tagů v konstantním čase. */
    fun tagsEqual(expected: String, actual: String?): Boolean {
        if (actual == null || actual.length != expected.length) return false
        return MessageDigest.isEqual(expected.toByteArray(Charsets.US_ASCII), actual.toByteArray(Charsets.US_ASCII))
    }

    /** Rozparsuje odpověď `/pulse4/who` (jeden hex tag na řádek), s pevnými limity. */
    fun parseTags(body: String): List<String> =
        body.lineSequence()
            .map { it.trim() }
            .filter { it.length == TAG_HEX_LEN && HEX_RE.matches(it) }
            .take(MAX_TAGS)
            .toList()

    private fun tagHex(key: ByteArray, data: ByteArray): String = hmac(key, data).copyOf(TAG_BYTES).toHex()

    private fun hmac(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    private fun randomHex(bytes: Int): String = ByteArray(bytes).also { random.nextBytes(it) }.toHex()

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
}
