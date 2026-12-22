package app.pulse4.android.data

import app.pulse4.domain.runCatchingCancellable
import app.pulse4.sharing.Group
import app.pulse4.sync.Kinds
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/**
 * Review H2-V01: the public key of a circle member that this device never paired with, as an admin of a circle
 * both belong to passed it on. It is not a contact: it is never offered for family links, new circles or direct
 * sharing, and only circle traffic is taken from it ([Kinds.circleScoped]). The identity is derived from the key
 * before it is stored, so the entry can only ever belong to that one member.
 */
@Serializable
data class CircleMemberKey(
    val identity: String,
    val publicKeyB64: String,
    /** The name under which the member paired with the admin; shown with a note that the admin passed it on. */
    val name: String = "",
    /** The admin whose signed membership update carried the key. */
    val vouchedBy: String = "",
    val circleId: String = "",
    val learnedAtMs: Long = 0,
    /** Since when no circle of this device lists the identity next to this device; `null` while one does. */
    val unusedSinceMs: Long? = null,
)

object CircleMemberKeys {
    /** Key in the settings table; the value is a JSON list of [CircleMemberKey]. */
    const val KEY = "circles.memberKeys"

    /**
     * How long a key is kept after the member left the last circle shared with this device: removals of what was
     * shared with it still have to be encrypted, and its acknowledgements and removals still have to be taken.
     */
    const val KEEP_UNUSED_MS: Long = 14L * 24 * 3600 * 1000

    private val json = Json { ignoreUnknownKeys = true }
    private val serializer = ListSerializer(CircleMemberKey.serializer())

    fun decode(raw: String?): List<CircleMemberKey> =
        raw?.takeIf { it.isNotBlank() }?.let { runCatchingCancellable { json.decodeFromString(serializer, it) }.getOrNull() }.orEmpty()

    fun encode(keys: List<CircleMemberKey>): String = json.encodeToString(serializer, keys.sortedBy { it.identity })

    /** Do [a] and [b] both belong to [group] as members that take part (not only invited)? */
    fun shareCircle(group: Group, a: String, b: String): Boolean =
        !group.dissolved && a in group.activeMembers && b in group.activeMembers

    /**
     * What this device takes from [identity] when it is not a contact (see `ReceiverStore.kindsFromCircleMember`).
     * [groups] is read only when [identity] has a key here.
     */
    fun kindsFrom(identity: String, selfId: String, raw: String?, groups: () -> List<Group>): Set<String> {
        if (decode(raw).none { it.identity == identity }) return emptySet()
        return if (groups().any { shareCircle(it, identity, selfId) }) Kinds.circleScoped else Kinds.circleCleanup
    }
}
