package app.pulse4.android.di

import app.pulse4.android.data.PendingRequestRow
import app.pulse4.android.data.groupJsonAuthor
import app.pulse4.android.data.groupJsonOp
import app.pulse4.android.data.groupRowWithAuthor
import app.pulse4.android.data.groupRowWithOp
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.domain.tr
import app.pulse4.sharing.AdminClaim
import app.pulse4.sharing.AgeState
import app.pulse4.sharing.CharterCrypto
import app.pulse4.sharing.CircleAdminPolicy
import app.pulse4.sharing.CircleAdmissions
import app.pulse4.sharing.CircleCharter
import app.pulse4.sharing.CircleConsentPolicy
import app.pulse4.sharing.CircleMerge
import app.pulse4.sharing.CircleSuccessionCheck
import app.pulse4.sharing.ConsentStatus
import app.pulse4.sharing.Group
import app.pulse4.sharing.GuardianConsentPolicy
import app.pulse4.sharing.MembershipResponse
import app.pulse4.sharing.MembershipResponsePolicy
import app.pulse4.sharing.MembershipResponseStatus
import app.pulse4.sync.CircleWire
import app.pulse4.sync.HandlerResult
import app.pulse4.sync.Kinds
import app.pulse4.sync.MemberKey
import app.pulse4.sync.ReceiverStore
import app.pulse4.sync.RejectReason
import app.pulse4.sync.UncertainCircle
import app.pulse4.sync.Wire
import kotlinx.serialization.Serializable

/** A change of a circle that a minor admin asked its guardian to approve before making it (review B-01). */
@Serializable
internal data class OwnCircleChange(val type: Type, val circleId: String, val targetId: String) {
    @Serializable
    enum class Type { PROMOTE, ACCEPT_HANDOVER }
}

/** The newest authentic copy of a circle that waits for the guardian on a non-adult device. */
internal data class ParkedCircle(
    val group: Group,
    /** The peer whose message brought this copy; shown as the inviter of a first invitation. */
    val from: String,
    /** Set when the copy is exactly what a peer sent (not this device's own merge). */
    val peerAuthor: String?,
    /** True for a copy this device merged itself. */
    val changedLocally: Boolean = false,
)

/** Calls from the circle logic back into [ShareService]. */
internal class CircleHooks(
    /** The cleanup after a stored circle is replaced (queue to and grants of removed members). */
    val onGroupReplaced: (previous: Group?, updated: Group, nowMs: Long) -> Unit,
    val broadcast: (group: Group, nowMs: Long, extraRecipients: Set<String>, self: String) -> Unit,
    /** Runs a circle change of this device that its guardian has just approved. */
    val applyOwnChange: (change: OwnCircleChange, nowMs: Long) -> Unit,
)

/**
 * The store a circle handler works against (see [CircleConsentGate.capture]). Reads of the circle return the copy
 * an update has to be checked against; writes are kept here and [CircleConsentGate.accept] decides what is stored.
 */
internal class CircleCapture(
    private val store: ReceiverStore,
    private val circleId: String,
    private val base: ParkedCircle?,
    /** The adult's invitation that [base] is the copy of ([CircleInvitations]); `null` otherwise. */
    val invitationId: String? = null,
    override val charterCrypto: CharterCrypto? = null,
    /** What this device does with a copy the handler cannot decide about ([CircleConsentGate.uncertain]). */
    private val uncertain: (group: Group, author: String, replacesStored: Boolean) -> UncertainCircle = { _, _, _ -> UncertainCircle.REFUSE },
    /** Tenth audit (35): the signed admin history this device keeps for a circle ([CircleCharterBook.charter]). */
    private val keptCharter: (circleId: String) -> CircleCharter? = { null },
) : ReceiverStore by store {
    override fun storedCharter(circleId: String): CircleCharter? = keptCharter(circleId)

    var group: Group? = null
        private set

    /** The copy the message is checked against, as it was before the handler ran. */
    val before: Group? = base?.group ?: store.group(circleId)

    /** True when the handler stored the copy as its peer sent it; false for a copy this device merged. */
    var peerCopy: Boolean = false
        private set

    /** True when the handler handed the copy over as an invitation the user has to confirm (sixth audit, 2). */
    var asked: Boolean = false
        private set

    /** The copy belongs to an invitation of an adult: a new one, or an update of one that waits. */
    val invitation: Boolean get() = asked || invitationId != null

    override fun group(groupId: String): Group? =
        if (base != null && groupId == circleId) base.group else store.group(groupId)

    override fun groupAuthor(groupId: String): String? =
        if (base != null && groupId == circleId) base.peerAuthor else store.groupAuthor(groupId)

    override fun groupChangedLocally(groupId: String): Boolean =
        if (base != null && groupId == circleId) base.changedLocally else store.groupChangedLocally(groupId)

    override fun putGroup(group: Group) {
        this.group = group
        peerCopy = false
    }

    override fun putGroup(group: Group, author: String) {
        this.group = group
        peerCopy = true
    }

    override fun uncertainCircle(group: Group, author: String, replacesStored: Boolean): UncertainCircle =
        uncertain(group, author, replacesStored)

    override fun putInvitation(group: Group, author: String) {
        this.group = group
        peerCopy = true
        asked = true
    }
}

/**
 * Circles on this device: what is stored, what is sent, and what waits for a guardian.
 *
 * An adult's device stores every authentic copy. A minor's device may hold two copies of one circle:
 * - the stored copy: what the guardian's approval covers. Sharing, the UI and outgoing messages use only this one;
 * - the parked copy ([head]): the newest authentic copy, when it contains something the approval does not cover (an
 *   admin the guardian has not seen, another name) or when the device is only invited so far.
 *
 * Review B-01: a parked change used to freeze the circle. Updates were checked against the stored copy, which could
 * never catch up, so a later removal of a member was not applied and no new approval could be asked for. Now updates
 * are checked against the newest authentic copy, the part of a change that only narrows (removed members and
 * admins, a cleared handover) is applied to the stored copy at once, and only the widening part waits.
 */
@Suppress("TooManyFunctions") // one class on purpose: every path that writes a circle row goes through here
internal class CircleConsentGate(
    private val c: GuardianConsentService,
    private val data: PulseDataAccess,
    private val hooks: CircleHooks,
    /** The signed admin histories of the circles (sixth audit, finding 2); `null` = this device keeps none. */
    private val charters: CircleCharterBook? = null,
) {
    private val json = Wire.json

    /** Invitations an adult has to confirm, because nothing can verify the circle (sixth audit, finding 2). */
    val invitations = CircleInvitations(data, charters, hooks.onGroupReplaced, isAdult = { c.age.state == AgeState.ADULT }) { self, group, status, nowMs, except ->
        sendResponse(self, group, status, nowMs, except)
    }

    private class Incoming(
        val self: String,
        val author: String,
        val group: Group,
        val peerCopy: Boolean,
        val previous: Group?,
        val nowMs: Long,
        /** The circle as its author sent it, when [group] is this device's merge of it. */
        val sent: Group? = null,
        /** The copy was checked against nothing: this device took it as the first copy of its circle. */
        val first: Boolean = false,
    )

    private fun decode(raw: String): Group? =
        runCatchingCancellable { json.decodeFromString(Group.serializer(), raw) }.getOrNull()

    // ------------------------------------------------------------------ copies

    fun stored(circleId: String): Group? = data.grants().group(circleId)?.let { decode(it.json) }

    /** The parked copy of [circleId], when an invitation or a change waits for the guardian. */
    fun head(circleId: String): ParkedCircle? {
        val row = data.pendingRequests().get(c.inviteId(circleId))?.takeIf { it.kind == KIND_INVITE && it.status == PENDING }
        val group = row?.let { decode(it.json) } ?: return null
        return ParkedCircle(group, row.fromId, groupJsonAuthor(row.json), groupJsonOp(row.json) != null)
    }

    /** The copy an own action (leave, dissolve) starts from: the newest authentic one. */
    fun editBase(circleId: String): Group? {
        val stored = stored(circleId)
        if (c.age.state == AgeState.ADULT) return stored
        return head(circleId)?.group?.takeIf { stored == null || it.version >= stored.version } ?: stored
    }

    private fun clearHead(circleId: String, status: String = CANCELLED): Boolean {
        val row = data.pendingRequests().get(c.inviteId(circleId))?.takeIf { it.kind == KIND_INVITE && it.status == PENDING }
            ?: return false
        data.pendingRequests().upsert(row.copy(status = status))
        return true
    }

    // ------------------------------------------------------------------ receiving

    /**
     * The store view for one incoming circle message ([payload]: the circle it carries). On a non-adult device the
     * message is checked against the newest authentic copy, which may be the parked one: a new admin's later
     * removal of a member then passes the authority check, and an invitation that was taken back or a dissolved
     * circle is recognised (review B-V06).
     */
    fun capture(store: ReceiverStore, circleId: String, author: String, self: String, payload: String): CircleCapture {
        val uncertain = { g: Group, from: String, replaces: Boolean -> uncertain(self, g, from, replaces) }
        val kept = { id: String -> charters?.charter(id) }
        if (c.age.state == AgeState.ADULT) {
            // Sixth audit (2): an update of a circle that still waits for the user is checked against the invited copy.
            // Eighth audit (4): against the copy of the invitation it continues, not of any that lists its author.
            val invited = if (store.group(circleId) == null) invitations.base(circleId, author, self, payload) else null
            return CircleCapture(store, circleId, invited?.second, invited?.first, charters?.crypto, uncertain, kept)
        }
        val stored = store.group(circleId)
        val base = head(circleId)?.takeIf { stored == null || it.group.version >= stored.version }
            // Eighth audit (4): a proven circle is not merged into, or refused for, another version that only waits.
            ?.takeUnless { stored == null && invitations.provenOther(it.group, it.from, author, self, payload) }
        return CircleCapture(store, circleId, base, null, charters?.crypto, uncertain, kept)
    }

    /**
     * Sixth audit (2): what this device does with a copy of a circle from [author] that the handler cannot decide
     * about ([app.pulse4.sync.ReceiverStore.uncertainCircle]).
     * - A minor's first copy goes the usual way: it is parked until the guardian, who sees who invites, approves.
     *   Another version of a circle the minor is in or is invited to, stored or parked, is refused (finding 28). A
     *   circle the minor left or was removed from counts as a first copy again: its admins may have changed since.
     * - An adult is asked ([CircleInvitations]): about a first copy always; about another version of a circle the
     *   phone keeps only when that circle is not proven either and the user does not administer it. An invitation
     *   the user already declined is refused.
     */
    @Suppress("ReturnCount")
    fun uncertain(self: String, g: Group, author: String, replacesStored: Boolean): UncertainCircle {
        if (c.age.state != AgeState.ADULT) {
            val current = head(g.id)?.group ?: stored(g.id)
            val inIt = current != null && !current.dissolved && self in current.members
            return if (replacesStored && inIt) UncertainCircle.REFUSE else UncertainCircle.TAKE
        }
        if (invitations.declinedBefore(self, g, author)) return UncertainCircle.REFUSE
        if (!replacesStored) return UncertainCircle.ASK
        val kept = stored(g.id) ?: return UncertainCircle.ASK
        val mayAsk = !CircleAdminPolicy.hasAuthority(kept, self) && charters?.verified(kept) != true
        return if (mayAsk) UncertainCircle.ASK else UncertainCircle.REFUSE
    }

    /**
     * Takes [g], an authentic copy of a circle received from [author] (it passed the protocol checks against
     * [capture]). Returns true when [g] itself is now the stored copy, false when it was parked or dropped.
     */
    @Suppress("LongParameterList")
    fun accept(
        self: String, author: String, g: Group, peerCopy: Boolean, store: ReceiverStore, nowMs: Long, payload: String? = null,
        capture: CircleCapture? = null,
    ): Boolean {
        val sent = payload?.takeIf { !peerCopy }?.let { decode(it) }
        val update = Incoming(self, author, g, peerCopy, store.group(g.id), nowMs, sent, first = capture != null && capture.before == null)
        return when {
            // Sixth audit (2): a copy nothing can verify, or an update of one, waits for the user's word.
            c.age.state == AgeState.ADULT && capture?.invitation == true -> invite(update, capture, payload)
            c.age.state == AgeState.ADULT -> storeCopy(update, store)
            g.dissolved || self !in g.members -> takeBack(update, store)
            c.isMembershipAllowed(self, g.id, nowMs, g) -> storeCopy(update, store).also { clearHead(g.id) }
            else -> park(update, store)
        }
    }

    /**
     * After a membership update of [author] about [circleId] was handled: what its signed history adds is kept (also
     * for a copy that waits for the guardian), and invitations to a circle that is now proven end
     * ([CircleInvitations.settle]). Not for a copy that only waits for the user's word: its history stays with the
     * invitation.
     *
     * The history is kept only from somebody who is an admin of the copy this device keeps, or was one until this
     * very update (an admin that hands the circle over and leaves). A former admin can still sign records with the
     * role it once had; sent with a message that every member takes (its own leaving), they would make the kept
     * history say that the real admins lost the role.
     */
    fun afterUpdate(self: String, circleId: String, author: String, payload: String, capture: CircleCapture) {
        if (capture.invitation || charters == null) return
        val kept = stored(circleId)
        val parked = head(circleId)?.group
        val current = kept ?: parked
        val hasSay = listOfNotNull(capture.before, current).any { CircleAdminPolicy.hasAuthority(it, author) }
        if (current != null && hasSay) charters.absorb(current, CircleWire.readCharter(payload), parked)
        if (c.age.state == AgeState.ADULT) invitations.settle(self, kept)
    }

    /**
     * [u] waits for the user's word: as the sender's own invitation when the handler just asked about it, otherwise
     * as the newest copy of the invitation it was checked against.
     */
    private fun invite(u: Incoming, capture: CircleCapture, payload: String?): Boolean {
        val extras = InvitationExtras(
            payload?.let { CircleWire.readCharter(it) }, payload?.let { CircleWire.readKeys(it) }.orEmpty(),
            oldRelease = payload != null && CircleWire.readOp(payload) == CircleWire.OpRead.None,
        )
        invitations.park(u.self, u.author, u.group, extras, capture.invitationId.takeIf { !capture.asked }, u.nowMs)
        return false
    }

    private fun storeCopy(u: Incoming, store: ReceiverStore): Boolean {
        if (u.peerCopy) store.putGroup(u.group, u.author) else store.putGroup(u.group)
        hooks.onGroupReplaced(u.previous, u.group, u.nowMs)
        // Review B-03: a merged copy differs from what any peer sent. An admin sends it on, with what the merge
        // added to the author's copy: the author gets the changes it has not seen, and members on an older
        // release, which cannot merge, end up with the same circle.
        // Ninth audit (4, 8): not when nothing but the succession claim changed. A member sends its claim to an
        // admin's phone, which shows every claim; repeated to the members from there it arrived as the admin's
        // word, and their own check (no admin heard from for a month) never ran.
        val onlyClaim = CircleSuccessionCheck.onlyClaimDiffers(u.previous, u.group)
        if (!u.peerCopy && !onlyClaim && CircleAdminPolicy.hasAuthority(u.group, u.self)) {
            u.sent?.let { data.grants().upsertGroup(groupRowWithOp(u.group, CircleMerge.between(it, u.group))) }
            hooks.broadcast(u.group, u.nowMs, emptySet(), u.self)
        }
        // Review B-08: this device is a member for real, yet the admins still list it as invited: answer again.
        if (u.self in u.group.invited) sendResponse(u.self, u.group, MembershipResponseStatus.ACCEPTED, u.nowMs)
        return true
    }

    /** The circle dropped this device or is gone: nothing of it waits for the guardian any more (review B-V06). */
    private fun takeBack(u: Incoming, store: ReceiverStore): Boolean {
        val known = u.previous != null
        if (known) {
            if (u.peerCopy) store.putGroup(u.group, u.author) else store.putGroup(u.group)
            hooks.onGroupReplaced(u.previous, u.group, u.nowMs)
        }
        clearHead(u.group.id)
        c.withdrawCircleRequests(u.self, u.group.id, u.nowMs)
        return known
    }

    /**
     * [u] is not covered by a guardian approval. It becomes the parked copy; what it removes is applied to the
     * stored copy at once. A first invitation must come from a member-admin and must not name this device as an
     * admin (audit 2026-12: a stranger's circle would look like the child's own one to the guardian).
     *
     * Eighth audit (1, 33): once an invitation waits, every authentic update of it is kept, whoever sent it. An
     * update whose author has no say in its result (an admin or a member that left by its own message, an admin
     * that gave the role up) and one that names this device as an admin used to be acknowledged and dropped. The
     * guardian's approval then stored the circle as it was before: with the one that left still a member, and with
     * the former admin still able to change the circle on this device.
     */
    private fun park(u: Incoming, store: ReceiverStore): Boolean {
        val previous = u.previous?.takeIf { u.self in it.members && !it.dissolved }
        val waiting = head(u.group.id)
        // Eighth audit (4): a proven circle that was taken as a first copy while another version waited for the
        // guardian ([capture]) takes its place. The request about that version is void; the guardian is asked anew.
        val other = waiting != null && previous == null && u.first && firstInvitation(u.group, u.self, u.author)
        if (other) endInvitation(u)
        val before = waiting.takeUnless { other }
        val g = when {
            previous != null -> u.group
            before == null -> u.group.takeIf { firstInvitation(it, u.self, u.author) }
            else -> CircleConsentPolicy.asInvitation(u.group, u.self)
        }
        when {
            g != null -> keepParked(u, g, previous, before, store)
            // Only an invitation that waits can end here: a member's copy is always kept, a first copy just dropped.
            before != null -> endInvitation(u)
        }
        return false
    }

    /** [g], which is [u] as this device may keep it, becomes the parked copy of its circle. */
    private fun keepParked(u: Incoming, g: Group, previous: Group?, before: ParkedCircle?, store: ReceiverStore) {
        val from = listOfNotNull(u.author, before?.from).firstOrNull { CircleAdminPolicy.hasAuthority(g, it) }
            ?: g.effectiveAdmins.filter { it in g.members }.minOrNull() ?: u.author
        // A copy kept without the admin role for this device is no longer what its peer sent.
        val row = if (u.peerCopy && g == u.group) groupRowWithAuthor(g, u.author) else groupRowWithOp(g, CircleMerge.unchanged(g))
        data.pendingRequests().upsert(
            PendingRequestRow(
                id = c.inviteId(g.id), kind = KIND_INVITE, fromId = from, toId = u.self, status = PENDING,
                createdAtMs = u.nowMs, json = row.json,
            ),
        )
        if (previous != null) {
            narrowStored(previous, g, store, u.nowMs)
        } else if (before == null) {
            // Review B-08: the admins learn that this member cannot join by itself yet.
            sendResponse(u.self, g, MembershipResponseStatus.PENDING, u.nowMs)
        }
    }

    /** May [g] from [author] start an invitation of this device: sent by a member-admin, and no admin role for [self]? */
    private fun firstInvitation(g: Group, self: String, author: String): Boolean =
        self !in g.effectiveAdmins && g.adminId != self && CircleAdminPolicy.hasAuthority(g, author)

    /**
     * Eighth audit (1): after [u] nobody who is a member administers the circle this device is only invited to
     * (the last admin left, or handed the circle to the invited child itself). Nobody invites any more: the
     * invitation and the request to the guardian end, so a late approval cannot bring the circle back as it was.
     */
    private fun endInvitation(u: Incoming) {
        clearHead(u.group.id)
        c.withdrawCircleRequests(u.self, u.group.id, u.nowMs)
    }

    private fun narrowStored(previous: Group, head: Group, store: ReceiverStore, nowMs: Long) {
        val narrowed = CircleConsentPolicy.narrowed(previous, head)
        if (narrowed == previous) return
        val author = store.groupAuthor(previous.id)
        if (author.isNullOrBlank()) store.putGroup(narrowed) else store.putGroup(narrowed, author)
        hooks.onGroupReplaced(previous, narrowed, nowMs)
    }

    // ------------------------------------------------------------------ own changes

    /**
     * Stores a circle this device changed itself, with the change against [base] next to it, so that the membership
     * update carries the change and not only the full state (review B-03). An unchanged circle is not rewritten.
     */
    fun saveLocal(self: String, g: Group, base: Group? = null) {
        val current = stored(g.id)
        if (current == g) return
        val from = (base ?: current)?.takeIf { it.id == g.id } ?: g
        data.grants().upsertGroup(groupRowWithOp(g, CircleMerge.between(from, g)))
        // Sixth audit (2): what this device changes about the admins as an admin, it signs.
        charters?.cover(self, from.takeIf { it !== g }, g, System.currentTimeMillis())
    }

    /**
     * Payload of a membership update about [group]: the circle and the change that led to it, plus the member
     * [keys] an admin passes on (review H2-V01), the signed admin history of the circle (sixth audit, 2) and the
     * claim on which this device took the circle over, when it did ([takeover], review B-13).
     */
    fun wirePayload(self: String, group: Group, keys: Map<String, MemberKey> = emptyMap(), takeover: AdminClaim? = null): String {
        val row = data.grants().group(group.id)
        val recorded = row?.takeIf { decode(it.json) == group }?.let { groupJsonOp(it.json) }
        // Without a recorded change the message only says "this is my copy": a device that is behind takes it.
        // Ninth audit (4, 8): an open succession claim leaves this device only when it is its own.
        val (sent, change) = CircleSuccessionCheck.outgoing(group, recorded ?: CircleMerge.unchanged(group), self)
        return CircleWire.encode(sent, change, keys, charters?.charter(group.id), takeover)
    }

    /**
     * Review B-01: may this device change [current] into [updated] now? `null` means yes. While a newer copy waits
     * for the guardian the circle cannot be edited here. A [change] that brings an admin the guardian has not
     * approved is not made: the guardian is asked, and the change is applied when the approval arrives.
     */
    fun ownChangeBlock(self: String, current: Group, updated: Group, change: OwnCircleChange?, nowMs: Long): Throwable? = when {
        c.age.state == AgeState.ADULT -> null
        head(current.id) != null -> IllegalStateException(MSG_CHANGE_WAITS)
        change == null || c.isMembershipAllowed(self, updated.id, nowMs, updated) -> null
        else -> c.requestOwnCircleChange(self, current, updated, nowMs).fold(
            onSuccess = { req ->
                data.pendingRequests().upsert(
                    PendingRequestRow(
                        id = proposalId(req.requestId), kind = KIND_PROPOSAL, fromId = self, toId = current.id, status = PENDING,
                        createdAtMs = nowMs, json = json.encodeToString(OwnCircleChange.serializer(), change),
                    ),
                )
                CircleChangePendingException(req)
            },
            onFailure = { it },
        )
    }

    /** This device leaves or dissolves a circle by its own action; nothing of it waits for the guardian afterwards. */
    fun saveOwnExit(self: String, base: Group, updated: Group, nowMs: Long) {
        saveLocal(self, updated, base)
        if (c.age.state != AgeState.ADULT) {
            clearHead(base.id)
            c.withdrawCircleRequests(self, base.id, nowMs)
        }
        // A plain member cannot change the circle for the others; it tells the admins, who drop it (review B-08).
        if (!updated.dissolved && !CircleAdminPolicy.hasAuthority(base, self)) {
            sendResponse(self, base, MembershipResponseStatus.DECLINED, nowMs)
        }
    }

    /**
     * The guardian took the membership back. A plain member keeps the circle without itself, at the same version, so
     * that the admin's next update still applies (review B-V03), and tells the admins. An admin leaves by its own
     * update; a sole admin hands the circle to a successor instead of dissolving it for everybody (review B-10).
     */
    @Suppress("ReturnCount")
    fun leaveForced(self: String, circleId: String, nowMs: Long) {
        val parked = head(circleId)?.group
        val stored = stored(circleId)
        clearHead(circleId, REJECTED)
        cancelProposals(circleId)
        val base = parked ?: stored
        if (base == null || base.dissolved || self !in base.members) return
        val member = stored != null && self in stored.members
        if (member && CircleAdminPolicy.hasAuthority(base, self)) {
            val updated = CircleAdminPolicy.forcedLeave(base, self) ?: return
            saveLocal(self, updated, base)
            hooks.broadcast(updated, nowMs, base.members - self - updated.members, self)
            return
        }
        if (stored != null && member) {
            val left = CircleAdminPolicy.withoutMember(stored, self).copy(version = stored.version)
            val author = data.grants().group(circleId)?.let { groupJsonAuthor(it.json) }
            data.grants().upsertGroup(if (author.isNullOrBlank()) groupRowWithOp(left, null) else groupRowWithAuthor(left, author))
        }
        sendResponse(self, base, MembershipResponseStatus.DECLINED, nowMs)
    }

    // ------------------------------------------------------------------ approvals

    /** A CIRCLE_MEMBERSHIP approval arrived for [item]: do what the guardian approved. */
    fun onApproved(self: String, item: ConsentItem, nowMs: Long) {
        val snapshot = data.pendingRequests().get(c.circleSnapshotId(item.requestId))
        val proposal = data.pendingRequests().get(proposalId(item.requestId))?.takeIf { it.kind == KIND_PROPOSAL && it.status == PENDING }
        val parked = head(item.subjectId)
        var applied = true
        when {
            proposal != null -> {
                data.pendingRequests().upsert(proposal.copy(status = ACCEPTED))
                runCatchingCancellable { json.decodeFromString(OwnCircleChange.serializer(), proposal.json) }.getOrNull()
                    ?.let { hooks.applyOwnChange(it, nowMs) }
            }
            parked != null -> applied = joinParked(self, item, parked, snapshot?.let { decode(it.json) }, nowMs)
            else -> announce(self, item.subjectId, nowMs)
        }
        snapshot?.let { data.pendingRequests().upsert(it.copy(status = if (applied) ACCEPTED else CANCELLED)) }
    }

    /**
     * Stores what the approval covers. When the parked copy still matches it (same name, no admin the guardian was
     * not shown), that newest copy is stored, with every member change made while the guardian decided. When it
     * moved beyond the approval, the copy the request was made from is stored, narrowed by the parked one and with
     * the members the device already keeps ([CircleConsentPolicy.approvedPart]), and the rest keeps waiting. An
     * approval that matches neither is void (audit 2026-12).
     */
    private fun joinParked(self: String, item: ConsentItem, parked: ParkedCircle, snapshot: Group?, nowMs: Long): Boolean {
        val req = item.request
        val full = GuardianConsentPolicy.matchesApprovedCircle(req, parked.group)
        val previous = stored(parked.group.id)
        val target = when {
            full -> parked.group
            snapshot != null && self in snapshot.members && GuardianConsentPolicy.matchesApprovedCircle(req, snapshot) ->
                // Eighth audit (2): what the device already keeps of the circle is not lost with the answer to an
                // older request (a member that joined meanwhile under the approval before stays).
                CircleConsentPolicy.approvedPart(snapshot, previous?.takeIf { self in it.members && !it.dissolved }, parked.group)
            else -> null
        }
        if (target == null) {
            c.setStatus(item.requestId, ConsentStatus.SUPERSEDED)
            return false
        }
        val author = parked.peerAuthor
        data.grants().upsertGroup(if (author.isNullOrBlank()) groupRowWithOp(target, null) else groupRowWithAuthor(target, author))
        hooks.onGroupReplaced(previous, target, nowMs)
        if (full) clearHead(target.id, ACCEPTED)
        val wasMember = previous != null && self in previous.members && !previous.dissolved
        if (!wasMember) sendResponse(self, parked.group, MembershipResponseStatus.ACCEPTED, nowMs)
        return true
    }

    /**
     * The guardian said no. A first invitation is declined towards the admins, who drop this member (review B-08);
     * a member that asked about a change stays in the circle as it was approved before.
     */
    fun onRejected(self: String, item: ConsentItem, nowMs: Long) {
        data.pendingRequests().get(proposalId(item.requestId))?.takeIf { it.kind == KIND_PROPOSAL && it.status == PENDING }
            ?.let { data.pendingRequests().upsert(it.copy(status = CANCELLED)) }
        val parked = head(item.subjectId) ?: return
        val stored = stored(item.subjectId)
        if (stored != null && self in stored.members && !stored.dissolved) return
        sendResponse(self, parked.group, MembershipResponseStatus.DECLINED, nowMs)
    }

    /** An approved circle that is already stored (own new circle, or a re-approval): tell the others. */
    private fun announce(self: String, circleId: String, nowMs: Long) {
        val g = stored(circleId)?.takeIf { self in it.members && !it.dissolved } ?: return
        if (CircleAdminPolicy.hasAuthority(g, self)) {
            hooks.broadcast(g, nowMs, emptySet(), self)
        } else {
            sendResponse(self, g, MembershipResponseStatus.ACCEPTED, nowMs)
        }
    }

    /** The age lock is gone: parked copies of circles this device is in are simply stored (review B-02). */
    fun releaseParked(self: String, nowMs: Long) {
        data.pendingRequests().pendingNow().filter { it.kind == KIND_INVITE }.forEach { row ->
            val g = decode(row.json)
            if (g == null || g.dissolved || self !in g.members) {
                data.pendingRequests().upsert(row.copy(status = CANCELLED))
                return@forEach
            }
            val previous = stored(g.id)
            val author = groupJsonAuthor(row.json)
            val first = previous == null || previous.dissolved || self !in previous.members
            // Sixth audit (2): the guardian who would have judged an invitation nothing proves is gone, so the
            // user, now an adult, confirms it like any other adult ([CircleInvitations]).
            if (first && charters != null && !CircleAdmissions.proves(g.id, row.fromId, charters.charter(g.id), charters.crypto)) {
                data.pendingRequests().upsert(row.copy(status = CANCELLED))
                if (data.contacts().get(row.fromId) != null) {
                    invitations.park(self, row.fromId, g, InvitationExtras(charters.charter(g.id)), null, nowMs)
                }
                return@forEach
            }
            data.grants().upsertGroup(if (author.isNullOrBlank()) groupRowWithOp(g, null) else groupRowWithAuthor(g, author))
            hooks.onGroupReplaced(previous, g, nowMs)
            data.pendingRequests().upsert(row.copy(status = ACCEPTED))
            if (previous == null || self !in previous.members) sendResponse(self, g, MembershipResponseStatus.ACCEPTED, nowMs)
        }
    }

    fun cancelProposals(circleId: String) {
        data.pendingRequests().pendingNow()
            .filter { it.kind == KIND_PROPOSAL && it.toId == circleId }
            .forEach { data.pendingRequests().upsert(it.copy(status = CANCELLED)) }
    }

    // ------------------------------------------------------------------ member answers (review B-08)

    /**
     * Tells the admins of [group], [except] some, where this member stands. Admins on an older release ignore the
     * message.
     */
    fun sendResponse(self: String, group: Group, status: MembershipResponseStatus, nowMs: Long, except: Set<String> = emptySet()) {
        val payload = json.encodeToString(
            MembershipResponse.serializer(), MembershipResponse(group.id, status, group.version, nowMs),
        )
        for (admin in group.effectiveAdmins - self - except) {
            if (admin in group.members) c.emit(self, admin, Kinds.MEMBERSHIP_RESPONSE, RESPONSE_TYPE, group.id, nowMs, payload, nowMs)
        }
    }

    /**
     * Admin side: [author] answers for its own membership (the envelope authenticates it, nobody answers for another
     * member). PENDING marks it as invited, ACCEPTED confirms it, DECLINED removes it. The answer is applied by every
     * admin that gets it; equal results merge ([CircleMerge]).
     */
    @Suppress("ReturnCount")
    fun onResponse(self: String, author: String, payload: String, store: ReceiverStore, nowMs: Long): HandlerResult {
        val answer = runCatchingCancellable { json.decodeFromString(MembershipResponse.serializer(), payload) }.getOrNull()
            ?.takeIf { it.circleId.isNotBlank() && it.sentAtMs > 0L }
            ?: return HandlerResult.Rejected(RejectReason.INVALID_PAYLOAD)
        // An older answer of the same member must not undo a newer one that arrived first.
        val last = store.objectVersion(author, RESPONSE_TYPE, answer.circleId)
        val group = store.group(answer.circleId)
        val old = last != null && answer.sentAtMs <= last
        if (old || group == null || head(answer.circleId) != null) return HandlerResult.Stale
        store.removeObject(author, RESPONSE_TYPE, answer.circleId, answer.sentAtMs)
        val updated = MembershipResponsePolicy.apply(group, self, author, answer.status) ?: return HandlerResult.Stale
        saveLocal(self, updated, group)
        hooks.onGroupReplaced(group, updated, nowMs)
        val gone = if (answer.status == MembershipResponseStatus.DECLINED) setOf(author) else emptySet()
        hooks.broadcast(updated, nowMs, gone, self)
        return HandlerResult.Applied
    }

    companion object {
        const val KIND_INVITE = "CIRCLE_INVITE"
        const val KIND_PROPOSAL = "CIRCLE_OWN_PROPOSAL"
        const val RESPONSE_TYPE = "circle_response"
        private const val PENDING = "PENDING"
        private const val ACCEPTED = "ACCEPTED"
        private const val CANCELLED = "CANCELLED"
        private const val REJECTED = "REJECTED"
        val MSG_CHANGE_WAITS get() = tr(
            "V tomto kruhu čeká změna na souhlas rodiče. Dokud ji rodič neschválí, nemůžete kruh upravovat.",
            "A change in this circle is waiting for a parent's consent. You cannot edit the circle until the parent approves it.",
        )

        fun proposalId(requestId: String) = "circle-proposal-$requestId"
    }
}
