package app.pulse4.android.di

import app.pulse4.android.data.PendingRequestRow
import app.pulse4.android.data.groupRowWithAuthor
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.sharing.CircleAdminPolicy
import app.pulse4.sharing.CircleAdmissions
import app.pulse4.sharing.CircleCharter
import app.pulse4.sharing.CircleDoubt
import app.pulse4.sharing.Group
import app.pulse4.sharing.MembershipResponseStatus
import app.pulse4.sync.MemberKey
import app.pulse4.sync.Wire
import kotlinx.serialization.Serializable

/** A copy of a circle that waits for the user's word, as it is kept in a `pending_request` row. */
@Serializable
internal data class ParkedInvitation(
    val group: Group,
    /** The signed admin history that came with the copy. */
    val charter: CircleCharter? = null,
    /** The member keys [keysFrom] passed on with the copy (review H2-V01); they are taken when the user joins. */
    val keys: Map<String, MemberKey> = emptyMap(),
    val keysFrom: String = "",
)

/** What an update that becomes an invitation carried next to the circle itself. */
internal class InvitationExtras(val charter: CircleCharter? = null, val keys: Map<String, MemberKey> = emptyMap())

/** The invitation the user answered is no longer there (taken back, answered elsewhere, or the circle is gone). */
class CircleInvitationGoneException : IllegalStateException("circle invitation is gone")

/** An invitation to a circle as the circles screen shows it. */
data class CircleInvitation(
    val id: String,
    val circleId: String,
    val circleName: String,
    /** The contact that sent the copy and calls itself an admin of the circle. */
    val inviterId: String,
    val memberCount: Int,
    /** This phone is in a circle with this id that somebody else administers; accepting replaces it. */
    val replaces: Boolean,
    /** Why the phone cannot verify the circle. */
    val doubt: CircleDoubt,
    val createdAtMs: Long,
)

/**
 * Invitations to circles that an adult has to confirm (sixth audit, findings 2 and 30).
 *
 * A circle used to appear on the phone as soon as any contact sent one in which it called itself admin. The first
 * copy won: whoever knew the id of a circle could send its own version before the real admin did, and the phone
 * then refused the real admin for good, without telling anybody. Now a circle is taken without a question only when
 * its signed history proves the sender an admin ([CircleAdmissions]). A copy nothing proves (the circle is older
 * than the history, its admin took it over after the admins went silent, or the sender has no history to show)
 * waits here:
 * - the user sees who invites and decides ([accept], [decline]); the sender's admins learn it as with a minor that
 *   waits for a guardian (`membership.response`);
 * - each sender has its own invitation, so the real admin's invitation is shown next to a squatter's instead of
 *   being refused;
 * - a proven copy is never held up: it is stored as it comes, and the invitations to that circle end ([settle]);
 * - when the phone already keeps an unproven circle and somebody else sends another version of it, that is an
 *   invitation too ([CircleInvitation.replaces]): the user can switch to it.
 *
 * A minor's invitations wait for the guardian as before ([CircleConsentGate]); this class is for adults.
 */
@Suppress("TooManyFunctions") // one class on purpose: every write of an invitation row goes through here
internal class CircleInvitations(
    private val data: PulseDataAccess,
    private val charters: CircleCharterBook?,
    private val onGroupReplaced: (previous: Group?, updated: Group, nowMs: Long) -> Unit,
    /** Tells the admins of `group`, except the listed ones, where this member stands (`membership.response`). */
    private val respond: (self: String, group: Group, status: MembershipResponseStatus, nowMs: Long, except: Set<String>) -> Unit,
) {
    private fun open(id: String): PendingRequestRow? = data.pendingRequests().get(id)?.takeIf { it.kind == KIND && it.status == PENDING }

    private fun openFor(circleId: String): List<Pair<PendingRequestRow, ParkedInvitation>> =
        data.pendingRequests().pendingNow().filter { it.kind == KIND && it.id.startsWith(prefix(circleId)) }
            .mapNotNull { row -> decode(row.json)?.takeIf { it.group.id == circleId }?.let { row to it } }

    private fun stored(circleId: String): Group? =
        data.grants().group(circleId)?.let { row -> runCatchingCancellable { json.decodeFromString(Group.serializer(), row.json) }.getOrNull() }

    /** Is this device in the stored copy [g]? Then an invitation to another version of the circle replaces it. */
    private fun memberOf(g: Group?, self: String): Boolean = g != null && !g.dissolved && self in g.members

    /**
     * The admins of the invited copy [other] that also administer the copy of the circle this device is in. They
     * keep this device as a member whatever it answers about [other]: "has not joined yet" or "declined" would
     * make them drop it from the circle it stays in.
     */
    private fun adminsOfKept(self: String, other: Group): Set<String> =
        stored(other.id)?.takeIf { memberOf(it, self) }
            ?.let { kept -> other.effectiveAdmins.filterTo(HashSet()) { CircleAdminPolicy.hasAuthority(kept, it) } }.orEmpty()

    /**
     * The invitation an update from [author] about [circleId] continues, when this device stores no copy of the
     * circle: the one in which [author] is a member, an admin first. Its copy is what the update is checked against.
     */
    fun base(circleId: String, author: String): Pair<String, ParkedCircle>? =
        openFor(circleId).filter { (_, parked) -> author in parked.group.members }
            .maxByOrNull { (_, parked) -> CircleAdminPolicy.hasAuthority(parked.group, author) }
            ?.let { (row, parked) -> row.id to ParkedCircle(parked.group, row.fromId, row.fromId) }

    /**
     * Did the user already say no to [author]'s invitation to this circle? A new one is shown only after the
     * admins dropped this device and added it again ([Group.causalLength]); the same invitation sent again is not.
     */
    fun declinedBefore(self: String, g: Group, author: String): Boolean {
        val declined = data.pendingRequests().get(rowId(g.id, author))?.takeIf { it.kind == KIND && it.status == REJECTED }
            ?.let { decode(it.json) }
        return declined != null && g.causalLength(self) <= declined.group.causalLength(self)
    }

    /**
     * Keeps [g] from [author] as an invitation ([invitationId]: the invitation this copy continues, `null` for the
     * sender's own one), with what came next to it ([extras]). A copy that no longer lists this device ends the
     * invitation; an older copy than the one that waits changes nothing. The admins are told once that this member
     * has not joined yet.
     */
    @Suppress("LongParameterList")
    fun park(self: String, author: String, g: Group, extras: InvitationExtras, invitationId: String?, nowMs: Long) {
        val id = invitationId ?: rowId(g.id, author)
        val before = open(id)
        if (g.dissolved || self !in g.members) {
            before?.let { data.pendingRequests().upsert(it.copy(status = CANCELLED)) }
            return
        }
        val previous = before?.let { decode(it.json) }
        if (previous != null && g.version < previous.group.version) return
        val keys = extras.keys.isNotEmpty()
        val parked = ParkedInvitation(
            group = g, charter = extras.charter ?: previous?.charter,
            keys = if (keys) extras.keys else previous?.keys.orEmpty(), keysFrom = if (keys) author else previous?.keysFrom.orEmpty(),
        )
        data.pendingRequests().upsert(
            PendingRequestRow(
                id = id, kind = KIND, fromId = before?.fromId ?: author, toId = self, status = PENDING,
                createdAtMs = before?.createdAtMs ?: nowMs, json = json.encodeToString(ParkedInvitation.serializer(), parked),
            ),
        )
        if (before == null) respond(self, g, MembershipResponseStatus.PENDING, nowMs, adminsOfKept(self, g))
    }

    /** The invitations that wait for the user, oldest first. */
    fun pending(self: String): List<CircleInvitation> =
        data.pendingRequests().pendingNow().filter { it.kind == KIND }.sortedBy { it.createdAtMs }.mapNotNull { row ->
            decode(row.json)?.let { parked ->
                val g = parked.group
                CircleInvitation(
                    id = row.id, circleId = g.id, circleName = g.name, inviterId = row.fromId, memberCount = g.members.size,
                    replaces = memberOf(stored(g.id), self),
                    doubt = CircleAdmissions.doubt(g.id, row.fromId, parked.charter, charters?.crypto),
                    createdAtMs = row.createdAtMs,
                )
            }
        }

    /**
     * The stored copy of a circle changed to [stored]. When its history proves one of its admins and this device
     * is in it, the phone has the real circle: whoever else invited to a circle with that id gets no say, and the
     * question to the user is gone. Runs inside the receive transaction.
     */
    fun settle(self: String, stored: Group?) {
        if (stored == null || !memberOf(stored, self) || charters?.verified(stored) != true) return
        openFor(stored.id).forEach { (row, _) -> data.pendingRequests().upsert(row.copy(status = CANCELLED)) }
    }

    /**
     * The user joins: the invited copy becomes the stored one (and replaces another version of the circle the
     * device kept), and the admins are told. Invitations of others to the same circle stay: nothing proves this
     * copy either, so the user can still switch to another one ([CircleInvitation.replaces]) or decline it.
     */
    fun accept(self: String, id: String, nowMs: Long): Result<Group> = data.inTransaction {
        val row = open(id) ?: return@inTransaction Result.failure(CircleInvitationGoneException())
        val parked = decode(row.json)?.takeIf { self in it.group.members && !it.group.dissolved }
            ?: return@inTransaction Result.failure(CircleInvitationGoneException())
        val g = parked.group
        val previous = stored(g.id)
        // A proven circle is never given up for a copy nothing proves ([settle] ended such invitations already).
        if (memberOf(previous, self) && previous != null && charters?.verified(previous) == true) {
            data.pendingRequests().upsert(row.copy(status = CANCELLED))
            return@inTransaction Result.failure(CircleInvitationGoneException())
        }
        data.grants().upsertGroup(groupRowWithAuthor(g, row.fromId))
        charters?.absorb(g, parked.charter)
        data.pendingRequests().upsert(row.copy(status = ACCEPTED))
        onGroupReplaced(previous, g, nowMs)
        // The version of the circle this device leaves behind: its admins drop this member. Not an admin of the
        // new version too: there the member stays, and "declined" would remove it from the circle it has just joined.
        if (previous != null && memberOf(previous, self)) {
            val stay = previous.effectiveAdmins.filterTo(HashSet()) { CircleAdminPolicy.hasAuthority(g, it) }
            respond(self, previous, MembershipResponseStatus.DECLINED, nowMs, stay)
        }
        respond(self, g, MembershipResponseStatus.ACCEPTED, nowMs, emptySet())
        Result.success(g)
    }

    /** The member keys that wait with the invitation [id] and who passed them on ([ParkedInvitation.keys]). */
    fun vouchedKeys(id: String): Pair<String, Map<String, MemberKey>>? =
        open(id)?.let { decode(it.json) }?.takeIf { it.keys.isNotEmpty() }?.let { it.keysFrom to it.keys }

    /** The user does not join: the admins of that copy are told and drop this member. */
    fun decline(self: String, id: String, nowMs: Long): Boolean = data.inTransaction {
        val row = open(id) ?: return@inTransaction false
        data.pendingRequests().upsert(row.copy(status = REJECTED))
        decode(row.json)?.let { respond(self, it.group, MembershipResponseStatus.DECLINED, nowMs, adminsOfKept(self, it.group)) }
        true
    }

    /** [identity] is no contact any more: its invitations are gone with it. */
    fun forgetFrom(identity: String) {
        data.pendingRequests().pendingNow().filter { it.kind == KIND && it.fromId == identity }
            .forEach { data.pendingRequests().upsert(it.copy(status = CANCELLED)) }
    }

    companion object {
        const val KIND = "CIRCLE_JOIN"
        private const val PENDING = "PENDING"
        private const val ACCEPTED = "ACCEPTED"
        private const val REJECTED = "REJECTED"
        private const val CANCELLED = "CANCELLED"
        private val json = Wire.json

        private fun prefix(circleId: String) = "circle-join-$circleId|"

        fun rowId(circleId: String, author: String) = prefix(circleId) + author

        /**
         * The id of an invitation row after the inviter [oldId] became [newId] (review I-01): the id names the
         * inviter, and [declinedBefore] and a later copy from the new identity look the row up by it.
         */
        fun rowIdAfter(id: String, oldId: String, newId: String): String =
            if (id.startsWith("circle-join-") && id.endsWith("|$oldId")) id.dropLast(oldId.length) + newId else id

        private fun decode(raw: String): ParkedInvitation? =
            runCatchingCancellable { json.decodeFromString(ParkedInvitation.serializer(), raw) }.getOrNull()
    }
}
