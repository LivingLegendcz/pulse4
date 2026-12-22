package app.pulse4.android.di

import app.pulse4.android.data.CircleMemberKey
import app.pulse4.android.data.CircleMemberKeys
import app.pulse4.android.data.PendingContactRemovals
import app.pulse4.android.reticulum.ReticulumBridge
import app.pulse4.domain.PLog
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.sharing.CircleAdminPolicy
import app.pulse4.sharing.ConsentCanonical
import app.pulse4.sharing.Group
import app.pulse4.sync.CircleWire
import app.pulse4.sync.MemberKey
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

/**
 * Review H2-V01: circles that work without everyone pairing with everyone.
 *
 * Before, a member could exchange data only with the members it had scanned a QR code with, so in a circle of
 * people who knew only the admin, sharing "to the circle" reached nobody but the admin, without a word.
 *
 * Now an admin's signed membership update carries the public key of every member the admin can vouch for (its
 * contacts, and keys another admin passed on to it), under [CircleWire.KEYS_KEY]. A member keeps the keys of the
 * other members of its circles here ([CircleMemberKeys]): the transport can then encrypt to them and read their
 * messages, the receiver takes circle traffic from them, and the planner shares the circle's data with them. The
 * identity is derived from each key before it is stored, so a key cannot be passed off as another member's; what
 * the admin vouches for is only that the identity is a member, which its signed circle says anyway.
 *
 * An entry is kept while the member shares a circle with this device and [CircleMemberKeys.KEEP_UNUSED_MS] after,
 * so that the removal of what was shared with it can still be sent. Then the key and what the member shared here
 * are dropped.
 */
@Suppress("TooManyFunctions") // one class on purpose: every write of the passed-on keys goes through here
internal class CircleKeyring(
    private val data: PulseDataAccess,
    private val settings: ShareSettingsAccess,
    /** The delivery identity of a public key, as the transport derives it. */
    private val deriveIdentity: (publicKeyB64: String) -> String = ReticulumBridge::derivePrimaryDeliveryHash,
    /** Removes a dropped key from the transport (not called for contacts or contacts still being cleaned up). */
    private val dropTransportKey: (identity: String) -> Unit = {},
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val sentSerializer = MapSerializer(String.serializer(), String.serializer())

    fun entries(): List<CircleMemberKey> = CircleMemberKeys.decode(settings.getRaw(CircleMemberKeys.KEY))

    fun byIdentity(): Map<String, CircleMemberKey> = entries().associateBy { it.identity }

    private fun save(before: List<CircleMemberKey>, after: List<CircleMemberKey>) {
        if (before.sortedBy { it.identity } == after.sortedBy { it.identity }) return
        settings.put(CircleMemberKeys.KEY, CircleMemberKeys.encode(after))
    }

    /**
     * The keys an admin passes on with [group]: every member that takes part, except this device, whose key it
     * knows. A member that is only invited (a minor waiting for its guardian) is left out until it joins.
     */
    fun vouchable(group: Group, self: String): Map<String, MemberKey> {
        val wanted = if (group.dissolved || !CircleAdminPolicy.hasAuthority(group, self)) emptySet() else group.activeMembers - self
        if (wanted.isEmpty()) return emptyMap()
        val contacts = data.contacts().allNow().filter { it.identity in wanted }.associateBy { it.identity }
        val passedOn = entries().filter { it.identity in wanted && it.identity !in contacts }.associateBy { it.identity }
        return wanted.sorted().mapNotNull { id ->
            contacts[id]?.let { id to MemberKey(it.publicKeyB64, it.displayName) }
                ?: passedOn[id]?.let { id to MemberKey(it.publicKeyB64, it.name.ifBlank { null }) }
        }.take(CircleWire.MAX_KEYS).toMap()
    }

    /**
     * Takes the member keys of a membership update that [author] sent about [stored] (the copy this device keeps
     * after the update was handled). Only an admin of that copy vouches; only members that take part in it next to
     * this device are taken; a contact keeps its own key and name. Runs inside the receive transaction.
     */
    fun importFrom(self: String, author: String, stored: Group?, payload: String, nowMs: Long): Int =
        importKeys(self, author, stored, CircleWire.readKeys(payload), nowMs)

    /** [importFrom] for [keys] that were read from [author]'s update before ([CircleInvitations] keeps them). */
    @Suppress("ReturnCount")
    fun importKeys(self: String, author: String, stored: Group?, keys: Map<String, MemberKey>, nowMs: Long): Int {
        if (keys.isEmpty() || stored == null) return 0
        if (stored.dissolved || self !in stored.activeMembers || !CircleAdminPolicy.hasAuthority(stored, author)) return 0
        val contacts = data.contacts().allNow().mapTo(HashSet()) { it.identity }
        val offered = keys.filterKeys { it != self && it in stored.activeMembers && it !in contacts }
        val before = entries()
        val current = before.associateByTo(LinkedHashMap()) { it.identity }
        var taken = 0
        for ((id, key) in offered) {
            current[id] = entryFor(id, key, current[id], author, stored.id, nowMs) ?: continue
            taken++
        }
        save(before, current.values.toList())
        return taken
    }

    /** The entry for [id] after [author] vouched for [key], or `null` when the key does not belong to [id]. */
    private fun entryFor(id: String, key: MemberKey, known: CircleMemberKey?, author: String, circleId: String, nowMs: Long): CircleMemberKey? {
        val derived = runCatchingCancellable { deriveIdentity(key.pub) }.getOrNull()
        val belongs = id.equals(derived, ignoreCase = true) && (known == null || known.publicKeyB64 == key.pub)
        if (!belongs) {
            PLog.w("Circles") { "member key of ${id.take(LOG_ID_CHARS)} does not belong to it; ignored" }
            return null
        }
        return CircleMemberKey(
            identity = id,
            publicKeyB64 = key.pub,
            name = key.name ?: known?.name.orEmpty(),
            vouchedBy = author,
            circleId = circleId,
            learnedAtMs = known?.learnedAtMs ?: nowMs,
            unusedSinceMs = null,
        )
    }

    /**
     * Housekeeping of a share run: a key of a member that no longer shares a circle with this device starts its
     * grace period, one past it is dropped together with what the member shared here, and a key that became a
     * contact's is handed over to the contact. Then every circle this device administers is sent again where the
     * set of keys it can vouch for changed since it last sent them (a new contact, an upgrade from a release
     * without keys), so that members who never paired still get each other's keys.
     */
    fun maintain(self: String, groups: Map<String, Group>, nowMs: Long, broadcast: (Group) -> Boolean) {
        ageEntries(self, groups, nowMs)
        resendChangedKeys(self, groups, broadcast)
    }

    /**
     * The list is read and written in one database transaction: the receive path adds keys in its own
     * ([importKeys]), and a key that arrived between the read and the write here used to be written over. The
     * admin sends keys again only when they change, so the member stayed unreachable for this device.
     */
    private fun ageEntries(self: String, groups: Map<String, Group>, nowMs: Long) {
        val dropped = data.inTransaction {
            val contacts = data.contacts().allNow().mapTo(HashSet()) { it.identity }
            val before = entries()
            val aged = before.filter { it.identity !in contacts }.map { e ->
                val inUse = groups.values.any { CircleMemberKeys.shareCircle(it, e.identity, self) }
                e.copy(unusedSinceMs = if (inUse) null else e.unusedSinceMs ?: nowMs)
            }
            val (gone, kept) = aged.partition { e -> e.unusedSinceMs?.let { nowMs - it > CircleMemberKeys.KEEP_UNUSED_MS } == true }
            save(before, kept)
            // What a former member shared here goes with its key; its removals could not arrive any more.
            gone.forEach { data.inbox().removeAllFrom(it.identity) }
            gone
        }
        if (dropped.isEmpty()) return
        val cleaningUp = PendingContactRemovals.decode(settings.getRaw(PendingContactRemovals.KEY)).mapTo(HashSet()) { it.identity }
        for (e in dropped) if (e.identity !in cleaningUp) runCatchingCancellable { dropTransportKey(e.identity) }
    }

    private fun resendChangedKeys(self: String, groups: Map<String, Group>, broadcast: (Group) -> Boolean) {
        val sent = sentDigests()
        val updated = sent.filterKeys { id -> groups[id]?.let { !it.dissolved } == true }.toMutableMap()
        for (g in groups.values.sortedBy { it.id }) {
            val digest = vouchable(g, self).takeIf { it.isNotEmpty() }?.let { digestOf(it) }
            if (digest != null && sent[g.id] != digest && broadcast(g)) updated[g.id] = digest
        }
        if (updated != sent) settings.put(KEYS_SENT_KEY, json.encodeToString(sentSerializer, updated))
    }

    /** A membership update with [keys] went to every member of [circleId]: [maintain] need not send it again. */
    fun noteSent(circleId: String, keys: Map<String, MemberKey>) {
        if (keys.isEmpty()) return
        val sent = sentDigests()
        val digest = digestOf(keys)
        if (sent[circleId] != digest) settings.put(KEYS_SENT_KEY, json.encodeToString(sentSerializer, sent + (circleId to digest)))
    }

    private fun sentDigests(): Map<String, String> =
        settings.getRaw(KEYS_SENT_KEY)?.let { runCatchingCancellable { json.decodeFromString(sentSerializer, it) }.getOrNull() }.orEmpty()

    companion object {
        /** Settings key: circle id -> digest of the member keys last sent to all its members (no identities). */
        const val KEYS_SENT_KEY = "circles.keysSent"
        private const val LOG_ID_CHARS = 8

        private fun digestOf(keys: Map<String, MemberKey>): String =
            ConsentCanonical.sha256Hex(keys.toSortedMap().entries.joinToString("\n") { (id, k) -> "$id=${k.pub}=${k.name.orEmpty()}" }.toByteArray())
    }
}
