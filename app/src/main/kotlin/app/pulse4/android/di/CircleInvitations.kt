package app.pulse4.android.di

import app.pulse4.android.data.PendingRequestRow
import app.pulse4.android.data.groupRowWithAuthor
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.sharing.CircleAdminPolicy
import app.pulse4.sharing.CircleAdmission
import app.pulse4.sharing.CircleAdmissions
import app.pulse4.sharing.CircleCharter
import app.pulse4.sharing.CircleDoubt
import app.pulse4.sharing.CircleInvitationPolicy
import app.pulse4.sharing.Group
import app.pulse4.sharing.MembershipResponseStatus
import app.pulse4.sync.CircleWire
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
internal class InvitationExtras(
    val charter: CircleCharter? = null,
    val keys: Map<String, MemberKey> = emptyMap(),
    /** The update came from a release that sends the whole circle without the change that led to it, and keeps no history. */
    val oldRelease: Boolean = false,
)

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
 * Eighth audit (1, 4, 33): an invitation is its sender's version of the circle, and it follows that circle while it
 * waits ([CircleInvitationPolicy]). An update of another member continues it only when it is the same circle
 * ([base]): a sender that listed the real admin as its co-admin used to get the real admin's circle merged into its
 * own version or dropped as an old copy of it. What an admin takes away is gone from every invitation whose sender
 * names it an admin ([overrule]), whatever the versions say, and an invitation whose sender left or lost the role
 * goes on as the invitation of an admin that is still there ([park]).
 *
 * A minor's invitations wait for the guardian as before ([CircleConsentGate]); this class is for adults.
 */
@Suppress("TooManyFunctions") // one class on purpose: every write of an invitation row goes through here
internal class CircleInvitations(
    private val data: PulseDataAccess,
    private val charters: CircleCharterBook?,
    private val onGroupReplaced: (previous: Group?, updated: Group, nowMs: Long) -> Unit,
    /**
     * Audit 2026-12-23 (10, finding 23): is this device an adult's now? An invitation parked while it was can not be
     * taken once it is a minor's: a circle on a minor's device goes through the guardian's approval.
     */
    private val isAdult: () -> Boolean = { true },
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
     * The invitation that the update [payload] from [author] about [circleId] continues, when this device stores no
     * copy of the circle; the copy of that invitation is what the update is checked against. `null` when the update
     * is a copy of its own: it then goes the way of a first copy (taken at once when its signed history proves it,
     * otherwise its sender's own invitation).
     *
     * The sender's own invitation comes first; otherwise the invitation of somebody else, when the update is the
     * same circle ([CircleInvitationPolicy.continues]), an invitation in which [author] is an admin before others.
     */
    fun base(circleId: String, author: String, self: String, payload: String): Pair<String, ParkedCircle>? {
        val listed = openFor(circleId).filter { (_, parked) -> author in parked.group.members }
        val sent = (if (listed.isEmpty()) null else sentGroup(payload)) ?: return null
        val takeover = takeover(payload, author)
        val found = listed.firstOrNull { (row, _) -> row.fromId == author } ?: listed
            .filter { (row, parked) -> CircleInvitationPolicy.continues(parked.group, row.fromId, self, author, sent, takeover) }
            .maxByOrNull { (_, parked) -> CircleAdminPolicy.hasAuthority(parked.group, author) }
        return found?.let { (row, parked) -> row.id to ParkedCircle(parked.group, row.fromId, row.fromId) }
    }

    /**
     * On a minor's phone: is the update [payload] of [author] a circle its signed history proves, and another one
     * than the copy [waiting] that [owner] sent and nothing proves? Such a copy is not checked against [waiting]
     * (it would be merged into it or refused for it, eighth audit, finding 4); it takes its place.
     */
    fun provenOther(waiting: Group, owner: String, author: String, self: String, payload: String): Boolean {
        val sent = sentGroup(payload)
        if (sent == null || charters == null) return false
        val proven = CircleAdmissions.firstCopy(sent, author, self, CircleWire.readCharter(payload), charters.crypto, authorIsContact = false)
        return proven == CircleAdmission.VERIFIED &&
            !CircleAdmissions.proves(waiting.id, owner, charters.charter(waiting.id), charters.crypto) &&
            !CircleInvitationPolicy.continues(waiting, owner, self, author, sent, takeover(payload, author))
    }

    private fun sentGroup(payload: String): Group? =
        runCatchingCancellable { json.decodeFromString(Group.serializer(), payload) }.getOrNull()

    /** Does the update say that [author] took the circle over after its admins went silent (review B-13)? */
    private fun takeover(payload: String, author: String): Boolean =
        CircleWire.readTakeover(payload)?.claimantId == author ||
            (CircleWire.readOp(payload) as? CircleWire.OpRead.Present)?.op?.takeover?.claimantId == author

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
     * invitation. The admins are told once that this member has not joined yet.
     *
     * Eighth audit (1): only the sender's own copy is compared by version here (an older one than the copy that
     * waits changes nothing). A copy that continues an invitation passed the protocol's checks against it; a
     * removal that the protocol takes at a lower version used to be acknowledged and then dropped at this point.
     */
    @Suppress("LongParameterList")
    fun park(self: String, author: String, g: Group, extras: InvitationExtras, invitationId: String?, nowMs: Long) {
        val before = open(invitationId ?: rowId(g.id, author))
        val previous = before?.let { decode(it.json) }
        val gone = g.dissolved || self !in g.members
        val older = invitationId == null && previous != null && g.version < previous.group.version
        if (older && !gone) return
        if (gone) before?.let { cancel(it) }
        val written = if (gone) null else keep(self, author, g, extras, before, nowMs)
        overrule(self, author, g, extras.oldRelease, written)
    }

    private fun cancel(row: PendingRequestRow) = data.pendingRequests().upsert(row.copy(status = CANCELLED))

    /**
     * Writes [g] as the copy of the invitation [before] (`null`: a new invitation of [author]). Eighth audit
     * (1, 33): the invitation belongs to somebody who administers [g] ([CircleInvitationPolicy.inviter]). When its
     * sender left the circle or lost the role, it goes on as the invitation of the admin that is there now, unless
     * that admin has an invitation of its own or the user already declined one; when no admin is left, it ends.
     * Returns the id of the invitation that holds [g] now.
     */
    @Suppress("LongParameterList")
    private fun keep(self: String, author: String, g: Group, extras: InvitationExtras, before: PendingRequestRow?, nowMs: Long): String? {
        val sender = before?.fromId ?: author
        val inviter = CircleInvitationPolicy.inviter(g, sender, author)
        if (inviter != sender) before?.let { cancel(it) }
        val id = inviter?.let { rowOf(self, g, sender, it, before) }
        if (inviter == null || id == null) return null
        val parked = copyToKeep(author, g, extras, before?.let { decode(it.json) })
        data.pendingRequests().upsert(
            PendingRequestRow(
                id = id, kind = KIND, fromId = inviter, toId = self, status = PENDING,
                createdAtMs = before?.createdAtMs ?: nowMs, json = json.encodeToString(ParkedInvitation.serializer(), parked),
            ),
        )
        if (before == null) respond(self, g, MembershipResponseStatus.PENDING, nowMs, adminsOfKept(self, g))
        return id
    }

    /**
     * The row for the invitation of [inviter] to [g], a copy that came to the invitation [before] of [sender]: that
     * row while the sender still invites; otherwise the new inviter's row, `null` when that admin has an invitation
     * of its own or the user already said no to one.
     */
    private fun rowOf(self: String, g: Group, sender: String, inviter: String, before: PendingRequestRow?): String? =
        if (inviter == sender) {
            before?.id ?: rowId(g.id, sender)
        } else {
            rowId(g.id, inviter).takeIf { open(it) == null && !declinedBefore(self, g, inviter) }
        }

    /** [g] with what came next to it; the history and the member keys of the copy it replaces stay when [extras] bring none. */
    private fun copyToKeep(author: String, g: Group, extras: InvitationExtras, previous: ParkedInvitation?): ParkedInvitation {
        val keys = extras.keys.isNotEmpty()
        return ParkedInvitation(
            group = g, charter = extras.charter ?: previous?.charter,
            keys = if (keys) extras.keys else previous?.keys.orEmpty(), keysFrom = if (keys) author else previous?.keysFrom.orEmpty(),
        )
    }

    /**
     * Eighth audit (1, 33): [author] sent or caused the copy [g]. What it takes away is taken from the other
     * invitations to this circle as well ([CircleInvitationPolicy.overruled]): the user must not be able to join a
     * version with a member that an admin of that very version removed, or under an admin that lost the role.
     */
    private fun overrule(self: String, author: String, g: Group, oldRelease: Boolean, written: String?) {
        openFor(g.id).filter { (row, _) -> row.id != written }.forEach { (row, parked) ->
            val narrowed = CircleInvitationPolicy.overruled(parked.group, row.fromId, self, author, g, oldRelease)
            when {
                narrowed == null -> cancel(row)
                narrowed != parked.group ->
                    data.pendingRequests().upsert(row.copy(json = json.encodeToString(ParkedInvitation.serializer(), parked.copy(group = narrowed))))
            }
        }
    }

    /** The invitations that wait for the user, oldest first. */
    fun pending(self: String): List<CircleInvitation> =
        if (!isAdult()) emptyList() else data.pendingRequests().pendingNow().filter { it.kind == KIND }.sortedBy { it.createdAtMs }.mapNotNull { row ->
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
        if (!isAdult()) {
            data.pendingRequests().upsert(row.copy(status = CANCELLED))
            return@inTransaction Result.failure(CircleInvitationGoneException())
        }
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
