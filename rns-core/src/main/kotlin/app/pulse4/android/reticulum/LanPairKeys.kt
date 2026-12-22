package app.pulse4.android.reticulum

import java.util.concurrent.ConcurrentHashMap

/**
 * Párový klíč pro Wi-Fi s jedním kontaktem tak, jak ho dostane volající: umí s ním jen spočítat tag.
 *
 * Osmý audit, nález 36: mezipaměť dřív vydávala přímo pole s klíčem a `addContact` ho při každém volání (každý pump
 * a každá přijatá zpráva) vynuloval na místě. Vlákno, které s tím polem zrovna počítalo tag, tak mohlo počítat
 * s nulovým klíčem, a tag pod nulovým klíčem si spočítá kdokoli ve stejné síti: cizí telefon mohl projít jako
 * kontakt (`/pulse4/who`) nebo potvrdit doručení, které nepřijal (`X-Pulse4-Ack`).
 *
 * Klíč je proto po vydání neměnný: objekt drží vlastní kopii bajtů, nikomu ji nevydá a nikdy ji nenuluje. Když
 * přestane platit, mezipaměť ho jen přestane vydávat a paměť uvolní garbage collector.
 */
class LanPairKey internal constructor(key: ByteArray, private val contactKeyB64: String, private val self: Any) {
    private val key: ByteArray = key.copyOf()

    /** Platí pro kontakt registrovaný pod [contactKeyB64] a vlastní identitu [self]? */
    internal fun isFor(contactKeyB64: String, self: Any): Boolean = this.contactKeyB64 == contactKeyB64 && this.self === self

    /** [LanPeerAuth.whoTagBound] pod tímto klíčem. */
    fun whoTagBound(nonceHex: String, endpointKey: String): String = LanPeerAuth.whoTagBound(key, nonceHex, endpointKey)

    /** [LanPeerAuth.ackTag] pod tímto klíčem. */
    fun ackTag(body: ByteArray): String = LanPeerAuth.ackTag(key, body)

    /** [LanPeerAuth.nearbyTag] pod tímto klíčem (předání přes Bluetooth). */
    fun nearbyTag(role: String, transcript: ByteArray): String = LanPeerAuth.nearbyTag(key, role, transcript)
}

/**
 * Mezipaměť párových klíčů pro Wi-Fi (osmý audit, nález 36).
 *
 * - Co jednou vydá, to už nikdo nezmění ([LanPairKey]); nulují se jen bajty, které mezipaměť neopustily.
 * - Záznam patří k veřejnému klíči, pod kterým je kontakt právě registrovaný, a k vlastní identitě. Opakovaná
 *   registrace stejného kontaktu ho nechá být; po změně klíče, po odebrání kontaktu nebo po výměně identity se už
 *   nevydá, ani kdyby ho souběžné čtení stihlo do mezipaměti vrátit.
 */
class LanPairKeyCache {
    private val keys = ConcurrentHashMap<String, LanPairKey>()

    /**
     * Klíč pro kontakt [contactId], nebo `null`, když to kontakt není nebo klíč nejde odvodit.
     *
     * [self] je vlastní privátní klíč (`null` = identita ještě není načtená), [registeredKey] vrací veřejný klíč,
     * pod kterým je kontakt registrovaný právě teď (`null` = není kontakt), [derive] z něj spočítá párový klíč.
     * Pole, které [derive] vrátí, si mezipaměť zkopíruje a vynuluje.
     */
    fun get(contactId: String, self: Any?, registeredKey: () -> String?, derive: (contactKeyB64: String) -> ByteArray?): LanPairKey? {
        val contactKey = registeredKey()
        if (contactKey == null || self == null) {
            keys.remove(contactId)
            return null
        }
        return keys[contactId]?.takeIf { it.isFor(contactKey, self) } ?: derived(contactId, contactKey, self, registeredKey, derive)
    }

    /** Odvodí klíč pro kontakt registrovaný pod [contactKey], uloží ho a vydá, pokud se registrace mezitím nezměnila. */
    private fun derived(
        contactId: String, contactKey: String, self: Any, registeredKey: () -> String?, derive: (contactKeyB64: String) -> ByteArray?,
    ): LanPairKey? {
        val raw = derive(contactKey) ?: return null
        val fresh = try {
            LanPairKey(raw, contactKey, self)
        } finally {
            raw.fill(0)
        }
        keys[contactId] = fresh
        // Kontakt mezitím zmizel nebo má jiný klíč: nic po něm v mezipaměti nezůstane a tenhle klíč se nevydá.
        val current = registeredKey() == contactKey
        if (!current) keys.remove(contactId, fresh)
        return fresh.takeIf { current }
    }

    /** Kontakt [contactId] zmizel nebo má jiný klíč. Vydaný klíč se nemění, jen se přestane vydávat. */
    fun forget(contactId: String) {
        keys.remove(contactId)
    }

    fun clear() = keys.clear()

    /** Počet záznamů (pro testy). */
    val size: Int get() = keys.size
}
