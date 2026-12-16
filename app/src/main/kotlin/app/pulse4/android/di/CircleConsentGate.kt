package app.pulse4.android.di

import app.pulse4.android.data.PendingRequestRow
import app.pulse4.android.data.groupJsonAuthor
import app.pulse4.android.data.groupJsonOp
import app.pulse4.android.data.groupRowWithAuthor
import app.pulse4.android.data.groupRowWithOp
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.sharing.AgeState
import app.pulse4.sharing.CircleAdminPolicy
import app.pulse4.sharing.CircleConsentPolicy
import app.pulse4.sharing.CircleMerge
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
) : ReceiverStore by store {
    var group: Group? = null
        private set

    /** True when the handler stored the copy as its peer sent it; false for a copy this device merged. */
    var peerCopy: Boolean = false
        private set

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
) {
    private val json = Wire.json

    private class Incoming(
        val self: String,
        val author: String,
        val group: Group,
        val peerCopy: Boolean,
        val previous: Group?,
        val nowMs: Long,
        /** The circle as its author sent it, when [group] is this device's merge of it. */
        val sent: Group? = null,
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
     * The store view for one incoming circle message. On a non-adult device the message is checked against the
     * newest authentic copy, which may be the parked one: a new admin's later removal of a member then passes the
     * authority check, and an invitation that was taken back or a dissolved circle is recognised (review B-V06).
     */
    fun capture(store: ReceiverStore, circleId: String): CircleCapture {
        if (c.age.state == AgeState.ADULT) return CircleCapture(store, circleId, null)
        val stored = store.group(circleId)
        val base = head(circleId)?.takeIf { stored == null || it.group.version >= stored.version }
        return CircleCapture(store, circleId, base)
    }

    /**
     * Takes [g], an authentic copy of a circle received from [author] (it passed the protocol checks against
     * [capture]). Returns true when [g] itself is now the stored copy, false when it was parked or dropped.
     */
    fun accept(
        self: String, author: String, g: Group, peerCopy: Boolean, store: ReceiverStore, nowMs: Long, payload: String? = null,
    ): Boolean {
        val sent = payload?.takeIf { !peerCopy }?.let { decode(it) }
        val update = Incoming(self, author, g, peerCopy, store.group(g.id), nowMs, sent)
        return when {
            c.age.state == AgeState.ADULT -> storeCopy(update, store)
            g.dissolved || self !in g.members -> takeBack(update, store)
            c.isMembershipAllowed(self, g.id, nowMs, g) -> storeCopy(update, store).also { clearHead(g.id) }
            else -> park(update, store)
        }
    }

    private fun storeCopy(u: Incoming, store: ReceiverStore): Boolean {
        if (u.peerCopy) store.putGroup(u.group, u.author) else store.putGroup(u.group)
        hooks.onGroupReplaced(u.previous, u.group, u.nowMs)
        // Review B-03: a merged copy differs from what any peer sent. An admin sends it on, with what the merge
        // added to the author's copy: the author gets the changes it has not seen, and members on an older
        // release, which cannot merge, end up with the same circle.
        if (!u.peerCopy && CircleAdminPolicy.hasAuthority(u.group, u.self)) {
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
     */
    private fun park(u: Incoming, store: ReceiverStore): Boolean {
        val g = u.group
        val previous = u.previous?.takeIf { u.self in it.members && !it.dissolved }
        val invitation = u.self !in g.effectiveAdmins && g.adminId != u.self && CircleAdminPolicy.hasAuthority(g, u.author)
        if (previous == null && !invitation) return false
        val before = head(g.id)
        val from = listOfNotNull(u.author, before?.from).firstOrNull { CircleAdminPolicy.hasAuthority(g, it) }
            ?: g.effectiveAdmins.filter { it in g.members }.minOrNull() ?: u.author
        val row = if (u.peerCopy) groupRowWithAuthor(g, u.author) else groupRowWithOp(g, CircleMerge.unchanged(g))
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
        return false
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
    fun saveLocal(g: Group, base: Group? = null) {
        val current = stored(g.id)
        if (current == g) return
        val from = (base ?: current)?.takeIf { it.id == g.id } ?: g
        data.grants().upsertGroup(groupRowWithOp(g, CircleMerge.between(from, g)))
    }

    /**
     * Payload of a membership update about [group]: the circle and the change that led to it, plus the member
     * [keys] an admin passes on (review H2-V01).
     */
    fun wirePayload(group: Group, keys: Map<String, MemberKey> = emptyMap()): String {
        val row = data.grants().group(group.id)
        val recorded = row?.takeIf { decode(it.json) == group }?.let { groupJsonOp(it.json) }
        // Without a recorded change the message only says "this is my copy": a device that is behind takes it.
        return CircleWire.encode(group, recorded ?: CircleMerge.unchanged(group), keys)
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
        saveLocal(updated, base)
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
            saveLocal(updated, base)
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
     * moved beyond the approval, the copy the request was made from is stored, narrowed by the parked one, and the
     * rest keeps waiting. An approval that matches neither is void (audit 2026-12).
     */
    private fun joinParked(self: String, item: ConsentItem, parked: ParkedCircle, snapshot: Group?, nowMs: Long): Boolean {
        val req = item.request
        val full = GuardianConsentPolicy.matchesApprovedCircle(req, parked.group)
        val target = when {
            full -> parked.group
            snapshot != null && self in snapshot.members && GuardianConsentPolicy.matchesApprovedCircle(req, snapshot) ->
                CircleConsentPolicy.narrowed(snapshot, parked.group)
            else -> null
        }
        if (target == null) {
            c.setStatus(item.requestId, ConsentStatus.SUPERSEDED)
            return false
        }
        val previous = stored(target.id)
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

    /** Tells the admins of [group] where this member stands. Admins on an older release ignore the message. */
    fun sendResponse(self: String, group: Group, status: MembershipResponseStatus, nowMs: Long) {
        val payload = json.encodeToString(
            MembershipResponse.serializer(), MembershipResponse(group.id, status, group.version, nowMs),
        )
        for (admin in group.effectiveAdmins - self) {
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
        saveLocal(updated, group)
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
        const val MSG_CHANGE_WAITS =
            "V tomto kruhu čeká změna na souhlas rodiče. Dokud ji rodič neschválí, nemůžete kruh upravovat."

        fun proposalId(requestId: String) = "circle-proposal-$requestId"
    }
}
