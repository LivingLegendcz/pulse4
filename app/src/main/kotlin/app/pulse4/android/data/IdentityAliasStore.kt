package app.pulse4.android.data

import app.pulse4.domain.runCatchingCancellable
import app.pulse4.sharing.IdentityAlias
import app.pulse4.sharing.IdentityAliases
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/**
 * Review I-01 / B-05: identities this device knew under an older id ([IdentityAlias]), in the settings key [KEY]. The
 * old public key stays here after the contact row moved to the new id, so that guardian approvals, revocations and
 * releases the old key signed keep verifying. Written only by a verified rotation, an in-person confirmation, a
 * completed guardian succession or this device's own rotation.
 */
object IdentityAliasStore {
    const val KEY = "identity.aliases"

    /** Bound so a hostile peer cannot grow the list without end (each entry needs a verified change anyway). */
    const val MAX_ENTRIES = 512

    private val json = Json { ignoreUnknownKeys = true }
    private val serializer = ListSerializer(IdentityAlias.serializer())

    fun decode(raw: String?): List<IdentityAlias> =
        raw?.takeIf { it.isNotBlank() }
            ?.let { runCatchingCancellable { json.decodeFromString(serializer, it) }.getOrNull() }
            .orEmpty()

    fun encode(entries: List<IdentityAlias>): String = json.encodeToString(serializer, entries)

    fun load(getRaw: (String) -> String?): IdentityAliases = IdentityAliases(decode(getRaw(KEY)))

    /** Records [alias]; an older entry for the same old id is replaced. Returns the stored list. */
    fun add(getRaw: (String) -> String?, put: (String, String) -> Unit, alias: IdentityAlias): List<IdentityAlias> {
        val next = (decode(getRaw(KEY)).filterNot { it.oldId == alias.oldId } + alias)
            .sortedBy { it.atMs }
            .takeLast(MAX_ENTRIES)
        put(KEY, encode(next))
        return next
    }
}
