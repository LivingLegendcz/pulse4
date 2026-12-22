package app.pulse4.android.data

import app.pulse4.domain.runCatchingCancellable
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/**
 * Odebraný kontakt, po kterém se ještě uklízí: jeho řádek v kontaktech už neexistuje, ale veřejný klíč se drží,
 * dokud neodejdou (a nepotvrdí se) žádosti o odebrání dat, zrušení rodinné vazby a změny členství, které odebrání
 * samo zařadilo. Bez klíče by je nešlo zašifrovat a potvrzení od odebraného kontaktu by se zahodilo.
 */
@Serializable
data class PendingContactRemoval(
    val identity: String,
    val publicKeyB64: String,
    val displayName: String = "",
    val removedAtMs: Long,
    /** Po tomto čase se klíč zahodí, i kdyby se kontakt neozval. */
    val expiresAtMs: Long,
)

object PendingContactRemovals {
    /** Klíč v tabulce nastavení; hodnota je JSON seznam [PendingContactRemoval]. */
    const val KEY = "share.pendingContactRemovals"

    /** Jak dlouho se po odebrání kontaktu čeká na doručení úklidových zpráv. */
    const val KEEP_KEY_MS: Long = 14L * 24 * 3600 * 1000

    private val json = Json { ignoreUnknownKeys = true }
    private val serializer = ListSerializer(PendingContactRemoval.serializer())

    fun decode(raw: String?): List<PendingContactRemoval> =
        raw?.takeIf { it.isNotBlank() }?.let { runCatchingCancellable { json.decodeFromString(serializer, it) }.getOrNull() }.orEmpty()

    fun encode(removals: List<PendingContactRemoval>): String = json.encodeToString(serializer, removals)

    fun contains(raw: String?, identity: String): Boolean = decode(raw).any { it.identity == identity }
}
