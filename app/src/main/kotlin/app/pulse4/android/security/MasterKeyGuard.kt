package app.pulse4.android.security

import app.pulse4.domain.PLog
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.domain.tr

/**
 * Co hledání hlavního klíče potřebuje od Android Keystore; v testech model. [K] je klíč (v aplikaci `SecretKey`).
 */
internal interface KeystoreAccess<K : Any> {
    /**
     * Klíč pod [alias], nebo `null`, když ho Keystore nevrátil. `null` není důkaz, že klíč neexistuje: na Androidu
     * 9 až 11 ho `KeyStore.getKey` vrací i při jakékoli chybě služby (spadlý nebo restartující démon keystore,
     * chyba spojení), protože `android.security.KeyStore.contains` tyto chyby polyká.
     */
    fun find(alias: String): K?

    /** Vytvoří nový klíč pod [alias]. */
    fun create(alias: String): K

    /**
     * Zkouška, že Keystore právě teď funguje: vytvoří zkušební klíč pod [alias], najde ho, zašifruje a rozšifruje
     * jím krátký blok a zase ho smaže. Selhání ohlásí výjimkou.
     */
    fun probe(alias: String)
}

/**
 * Najde, nebo vytvoří hlavní klíč. Rozhoduje, kdy se smí říct „hlavní klíč je ztracený“
 * ([MasterKeyMissingException]): tenhle verdikt vede k obnově, která smaže databázi, identitu i všechny zapečetěné
 * soubory, takže za ním musí být důkaz, ne jedno `null` z Keystore.
 *
 * Ztráta se ohlásí jen tehdy, když Keystore prokazatelně funguje ([KeystoreAccess.probe] projde) a klíč v něm není
 * ani při druhém čtení po zkoušce. Když zkouška selže, je Keystore jen nedostupný
 * ([KeystoreUnavailableException], přechodná chyba: nabízí se jen „Zkusit znovu“). Když výpadek skončil mezi prvním
 * čtením a zkouškou, druhé čtení klíč vrátí a nic se nehlásí.
 *
 * Verdikt se krátce pamatuje, aby každé čtení tajemství při ztraceném klíči nevytvářelo nový zkušební klíč
 * (desítky až stovky ms). [provablyLost] před mazáním paměť obchází.
 */
internal class MasterKeyGuard<K : Any>(
    private val keystore: KeystoreAccess<K>,
    private val alias: String,
    private val probeAlias: String,
    private val hasSealedFiles: () -> Boolean,
    private val elapsedMs: () -> Long,
) {
    private enum class Verdict { LOST, UNAVAILABLE }

    private var lastVerdict: Verdict? = null
    private var lastVerdictAtMs = 0L

    /** Hlavní klíč; nový vznikne jen tehdy, když nic zapečetěného neexistuje. */
    @Synchronized
    fun key(): K {
        val key = keystore.find(alias) ?: if (hasSealedFiles()) afterProbe() else keystore.create(alias)
        lastVerdict = null
        return key
    }

    /** Klíč, který Keystore vrátil až při druhém čtení po zkoušce; jinak výjimka podle verdiktu. */
    private fun afterProbe(): K {
        val now = elapsedMs()
        val remembered = lastVerdict?.takeIf { now - lastVerdictAtMs in 0 until ttlMs(it) }
        val examined = if (remembered == null) examine(now) else null
        return when (remembered ?: examined?.verdict) {
            Verdict.LOST -> throw MasterKeyMissingException(tr(
                "Hlavní klíč v Keystore chybí, ale existují zapečetěné soubory",
                "The main key is missing from the Keystore but sealed files exist",
            ))
            Verdict.UNAVAILABLE -> throw KeystoreUnavailableException(tr(
                "Android Keystore právě neodpovídá; hlavní klíč nejde ověřit",
                "The Android Keystore is not responding right now; the main key cannot be verified",
            ))
            null -> checkNotNull(examined?.key) { tr("Keystore vrátil hlavní klíč, ale ztratil se cestou", "The Keystore returned the main key but it was lost on the way") }
        }
    }

    /**
     * Čerstvé ověření těsně před mazáním: `true` jen tehdy, když Keystore teď funguje a hlavní klíč v něm není.
     * Klíč, který se mezitím objevil, i Keystore, který zrovna neodpovídá, znamenají `false` (nic se nemaže).
     */
    @Synchronized
    fun provablyLost(): Boolean = runCatchingCancellable { examine(elapsedMs()).verdict == Verdict.LOST }
        .onFailure { e -> PLog.w(TAG) { "Master key check before recovery failed (${e.javaClass.simpleName}); nothing is deleted" } }
        .getOrDefault(false)

    /** Výsledek zkoušky: verdikt, nebo klíč nalezený druhým čtením (výpadek skončil během zkoušky). */
    private inner class Examined(val verdict: Verdict?, val key: K?)

    /** Zkouška Keystore a druhé čtení klíče. */
    private fun examine(now: Long): Examined {
        val probeFailure = runCatchingCancellable { keystore.probe(probeAlias) }.exceptionOrNull()
        if (probeFailure != null) {
            PLog.w(TAG) { "Keystore probe failed (${probeFailure.javaClass.simpleName}); the master key is not declared lost" }
        }
        // Klíč se čte znovu i po nepovedené zkoušce: vrátí-li ho Keystore teď, výpadek skončil.
        val found = if (probeFailure == null) keystore.find(alias) else runCatchingCancellable { keystore.find(alias) }.getOrNull()
        val verdict = when {
            found != null -> null
            probeFailure != null -> Verdict.UNAVAILABLE
            else -> Verdict.LOST
        }
        lastVerdict = verdict
        lastVerdictAtMs = now
        return Examined(verdict, found)
    }

    private fun ttlMs(verdict: Verdict): Long = if (verdict == Verdict.LOST) LOST_TTL_MS else UNAVAILABLE_TTL_MS

    private companion object {
        const val TAG = "KeyVault"

        /** Ztracený klíč se sám nevrátí; krátká paměť jen šetří zkušební klíče při sérii čtení. */
        const val LOST_TTL_MS = 30_000L

        /** Nedostupný Keystore se může vzpamatovat kdykoli, proto se ptáme skoro pokaždé. */
        const val UNAVAILABLE_TTL_MS = 2_000L
    }
}
