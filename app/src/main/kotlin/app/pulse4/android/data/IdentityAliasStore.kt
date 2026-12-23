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

    /** Former identities remembered for one contact (as far as [IdentityAliases] follows a chain). */
    const val MAX_CHAIN_ENTRIES = IdentityAliases.MAX_CHAIN

    private val json = Json { ignoreUnknownKeys = true }
    private val serializer = ListSerializer(IdentityAlias.serializer())

    fun decode(raw: String?): List<IdentityAlias> =
        raw?.takeIf { it.isNotBlank() }
            ?.let { runCatchingCancellable { json.decodeFromString(serializer, it) }.getOrNull() }
            .orEmpty()

    fun encode(entries: List<IdentityAlias>): String = json.encodeToString(serializer, entries)

    fun load(getRaw: (String) -> String?): IdentityAliases = IdentityAliases(decode(getRaw(KEY)))

    /**
     * Records [alias]; an older entry for the same old id is replaced. Returns the stored list.
     *
     * Audit 2026-12-23 (10, finding 22): [linkedIds] are the identities of this phone's family links (guardians and
     * children). A retired key that leads to one of them still verifies approvals and releases, so when the list is
     * full the oldest of the other entries go first, never those.
     */
    fun add(
        getRaw: (String) -> String?,
        put: (String, String) -> Unit,
        alias: IdentityAlias,
        linkedIds: Set<String> = emptySet(),
    ): List<IdentityAlias> {
        val entries = decode(getRaw(KEY)).filterNot { it.oldId == alias.oldId } + alias
        val chained = withoutDeepChain(entries, alias.newId).sortedBy { it.atMs }
        val next = if (chained.size <= MAX_ENTRIES) {
            chained
        } else {
            val byOld = chained.associateBy { it.oldId }
            val pinned = chained.filter { leadsTo(it, byOld, linkedIds) }.takeLast(MAX_ENTRIES).toSet()
            val others = chained.filterNot { it in pinned }.takeLast(MAX_ENTRIES - pinned.size).toSet()
            chained.filter { it in pinned || it in others }
        }
        put(KEY, encode(next))
        return next
    }

    /** Does the chain of [alias] end at (or pass through) one of [ids]? Cycles are cut. */
    private fun leadsTo(alias: IdentityAlias, byOld: Map<String, IdentityAlias>, ids: Set<String>): Boolean {
        if (ids.isEmpty()) return false
        val seen = HashSet<String>()
        var id = alias.newId
        while (seen.add(id)) {
            if (id in ids) return true
            id = byOld[id]?.newId ?: return false
        }
        return false
    }

    /**
     * Only the nearest [MAX_CHAIN_ENTRIES] former ids of [currentId] stay. Without this one contact that changes its
     * key again and again (each change is valid by itself) would fill the bounded list and push out the retired key
     * of somebody else: on a child's phone the key of a former guardian identity, which is what still verifies the
     * approval of a second guardian.
     */
    private fun withoutDeepChain(entries: List<IdentityAlias>, currentId: String): List<IdentityAlias> {
        val byNew = entries.groupBy { it.newId }
        val seen = hashSetOf(currentId)
        val dropped = HashSet<String>()
        var kept = 0
        var frontier = listOf(currentId)
        while (frontier.isNotEmpty()) {
            val level = frontier.flatMap { byNew[it].orEmpty() }.filter { seen.add(it.oldId) }.sortedByDescending { it.atMs }
            for (former in level) if (kept < MAX_CHAIN_ENTRIES) kept++ else dropped += former.oldId
            frontier = level.map { it.oldId }
        }
        return if (dropped.isEmpty()) entries else entries.filterNot { it.oldId in dropped }
    }
}
