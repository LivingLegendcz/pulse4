package app.pulse4.android.security

import android.os.Build
import android.security.keystore.KeyPermanentlyInvalidatedException
import androidx.annotation.RequiresApi
import javax.crypto.AEADBadTagException

/** Hlavní klíč v Keystore chybí, přestože existují soubory jím zapečetěné: žádný z nich už nejde dešifrovat. */
class MasterKeyMissingException(message: String) : IllegalStateException(message)

/**
 * Android Keystore právě neodpovídá spolehlivě: hlavní klíč nevrátil a neprošla ani zkouška se zkušebním klíčem
 * ([MasterKeyGuard]). Je to přechodná chyba, ne důkaz ztráty klíče; schválně nenese příčinu, aby ji
 * [classifyKeystoreFailure] nikdy nezařadil jako poškození.
 */
class KeystoreUnavailableException(message: String) : IllegalStateException(message)

/** Zapečetěný klíčový soubor (například `db.key`) chybí, přestože data, která odemyká, existují; hlavní klíč je v pořádku. */
class SealedKeyFileMissingException(message: String) : IllegalStateException(message)

/** Zapečetěný soubor je kratší, než dovoluje formát (useknutý nebo přepsaný). */
class DamagedSealedBlobException(message: String) : IllegalArgumentException(message)

/** Co selhání Keystore říká o tom, jestli má smysl zkoušet to znovu (G-05). */
internal enum class KeystoreFailureKind {
    /** Dočasná nedostupnost nebo chyba, kterou neumíme zařadit: nejdřív se vždy zkouší znovu. */
    TRANSIENT,

    /** Soubor tímto klíčem nejde ověřit, nebo klíč nenávratně chybí. Ani to ale není důvod hned něco mazat. */
    DAMAGED,
}

/** Co o chybě říká sama platforma: `android.security.KeyStoreException` (veřejná od API 33) v řetězu příčin. */
internal data class PlatformKeystoreVerdict(val transient: Boolean, val keyUnusable: Boolean)

internal fun interface PlatformKeystoreReader {
    /** `null`, když [cause] není chyba hlášená Keystore2 nebo ji tato verze Androidu neumí popsat. */
    fun read(cause: Throwable): PlatformKeystoreVerdict?
}

internal object AndroidKeystoreReader : PlatformKeystoreReader {
    override fun read(cause: Throwable): PlatformKeystoreVerdict? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) Api33.read(cause) else null

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private object Api33 {
        fun read(cause: Throwable): PlatformKeystoreVerdict? = (cause as? android.security.KeyStoreException)?.let { e ->
            val code = e.numericErrorCode
            PlatformKeystoreVerdict(
                // Zaneprázdněný nebo nedostupný hardware, vypršelá operace, potřeba odemknout zařízení.
                transient = e.isTransientFailure || e.requiresUserAuthentication() ||
                    e.retryPolicy != android.security.KeyStoreException.RETRY_NEVER,
                keyUnusable = code == android.security.KeyStoreException.ERROR_KEY_CORRUPTED ||
                    code == android.security.KeyStoreException.ERROR_KEY_DOES_NOT_EXIST,
            )
        }
    }
}

private const val MAX_CAUSE_DEPTH = 12

private fun isDamageEvidence(cause: Throwable): Boolean =
    cause is AEADBadTagException || cause is KeyPermanentlyInvalidatedException ||
        cause is MasterKeyMissingException || cause is DamagedSealedBlobException || cause is SealedKeyFileMissingException

/**
 * Zařadí selhání podle celého řetězu příčin. Keystore2 (API 31+) hlásí své chyby jako
 * `InvalidKeyException("Keystore operation failed", cause)` z `Cipher.init`, jako `IllegalBlockSizeException` s příčinou
 * z `doFinal` a jako `UnrecoverableKeyException` s příčinou z `KeyStore.getKey`; příčinou je
 * `android.security.KeyStoreException`, která sama říká, jestli je chyba přechodná. Dřívější seznam povolených tříd
 * výjimek všechny tyto tvary označil za poškození a obrazovka pak nabízela jen mazání.
 *
 * Pravidla: co platforma označí za přechodné, je přechodné. Poškození znamená jen výslovný důkaz (nesouhlasí značka
 * AEAD, klíč je zneplatněný nebo chybí, soubor je useknutý). Všechno ostatní, i na Androidu bez popisu chyby, se
 * bere jako přechodné: „Zkusit znovu“ je k dispozici vždy a o mazání rozhoduje až opakování ([RecoveryPolicy]).
 */
internal fun classifyKeystoreFailure(
    error: Throwable,
    platform: PlatformKeystoreReader = AndroidKeystoreReader,
): KeystoreFailureKind {
    var damaged = false
    var cause: Throwable? = error
    var depth = 0
    while (cause != null && depth < MAX_CAUSE_DEPTH) {
        val verdict = platform.read(cause)
        if (verdict?.transient == true) return KeystoreFailureKind.TRANSIENT
        if (verdict?.keyUnusable == true || isDamageEvidence(cause)) damaged = true
        cause = cause.cause
        depth++
    }
    return if (damaged) KeystoreFailureKind.DAMAGED else KeystoreFailureKind.TRANSIENT
}
