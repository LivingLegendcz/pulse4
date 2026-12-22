package app.pulse4.sharing

import kotlinx.serialization.Serializable

private const val DAY_MS: Long = 24L * 60 * 60 * 1000

/**
 * A member's claim to take over a circle whose admins went silent (review B-13). It travels inside the circle
 * ([Group.adminClaim]), so every member sees it and the admins can keep their role; older releases ignore it.
 */
@Serializable
data class AdminClaim(
    val claimantId: String,
    val claimedAtMs: Long,
    /** From this moment the claimant may take over ([CircleSuccession.takeOver]), unless an admin kept the role. */
    val effectiveAtMs: Long,
    /** The admin who kept the role: the claim is over, and no takeover can be based on it. */
    val keptBy: String? = null,
) {
    /** The same claim, whatever happened to it since. */
    fun sameAs(other: AdminClaim?): Boolean =
        other != null && other.claimantId == claimantId && other.claimedAtMs == claimedAtMs
}

/** A change of [Group.adminClaim] inside a [CircleOp]; `claim == null` clears it. */
@Serializable
data class ClaimChange(val claim: AdminClaim? = null)

/**
 * Admin succession (review B-13). A circle used to freeze for good when its only admin was gone (a lost phone, a
 * deleted app): nobody could add or remove members, and members on their own could only leave. Now:
 *
 * 1. When no admin of the circle was heard from for [SILENCE_MS], a confirmed member may claim the circle. The claim
 *    is a normal membership update that the other devices take from a plain member ([acceptClaim]); the admins'
 *    devices show it.
 * 2. Any admin keeps the role with one tap ([keep]); the claim is then over.
 * 3. [WAIT_MS] after the claim the claimant takes over: it becomes the only admin, and the admins it replaces stay
 *    members ([takeOver]).
 *
 * Every other device judges both messages by what it has seen itself ([SuccessionWitness]), never by the
 * claimant's word: it stores a claim only when it has not heard from the admins for [SILENCE_MS] either, and it
 * follows a takeover only once it has itself known the claim for [WAIT_MS] ([CircleSuccessionCheck]). A member's
 * device passes a claim it stored on to the admins, so a claimant cannot keep it from them. A device that does not
 * agree yet does not follow; the new admin names the claim again with its later updates and repeats it for
 * [ANNOUNCE_FOR_MS], so the device follows as soon as it does agree. An admin that kept the role too late for the
 * claimant's phone still gets the circle back ([giveBack]).
 *
 * Older releases refuse both messages (the author is no admin there) and keep the old admin.
 */
object CircleSuccession {
    /** How long none of the admins may have been heard from before a member can claim the circle. */
    const val SILENCE_MS: Long = 30L * DAY_MS

    /** How long the admins have to keep their role after a claim. */
    const val WAIT_MS: Long = 14L * DAY_MS

    /** Clock difference between two phones that is tolerated. */
    const val CLOCK_SLACK_MS: Long = DAY_MS

    /** The claimant's phone takes over this long after [AdminClaim.effectiveAtMs], so that a late "keep" arrives first. */
    const val TAKEOVER_GRACE_MS: Long = DAY_MS

    /** After a takeover the new admin's phone repeats it to the members this often, for [ANNOUNCE_FOR_MS]. */
    const val ANNOUNCE_EVERY_MS: Long = 7L * DAY_MS

    /** How long the new admin's phone repeats the takeover: a device that did not agree at first follows later. */
    const val ANNOUNCE_FOR_MS: Long = 60L * DAY_MS

    /** For this long after a takeover an admin it replaced gets the circle back by keeping the role ([giveBack]). */
    const val GIVE_BACK_MS: Long = 30L * DAY_MS

    /** Admins that are still members. */
    fun admins(g: Group): Set<String> = g.effectiveAdmins intersect g.members

    /** The claim of [g] that is still open: not kept by an admin, and its claimant a confirmed member and no admin. */
    fun openClaim(g: Group): AdminClaim? = g.adminClaim?.takeIf { it.keptBy == null && eligible(g, it.claimantId) }

    /**
     * May [self] claim [g] at [nowMs]? It is a confirmed member and no admin, nobody claims the circle already, and
     * none of the admins was heard from for [SILENCE_MS] ([lastHeardFromAdminsMs]; `null` = never).
     */
    fun mayClaim(g: Group, self: String, lastHeardFromAdminsMs: Long?, nowMs: Long): Boolean =
        !g.dissolved && self in g.activeMembers && self !in g.effectiveAdmins && openClaim(g) == null &&
            (lastHeardFromAdminsMs == null || nowMs - lastHeardFromAdminsMs >= SILENCE_MS || admins(g).isEmpty())

    /** [g] with [self]'s claim; `null` when [mayClaim] says no. */
    fun claim(g: Group, self: String, lastHeardFromAdminsMs: Long?, nowMs: Long): Group? =
        if (!mayClaim(g, self, lastHeardFromAdminsMs, nowMs)) {
            null
        } else {
            g.copy(adminClaim = AdminClaim(self, nowMs, nowMs + WAIT_MS), version = g.version + 1)
        }

    /** The admin [adminId] keeps the role: the open claim is over. */
    fun keep(g: Group, adminId: String): Group? {
        val open = openClaim(g)?.takeIf { CircleAdminPolicy.hasAuthority(g, adminId) } ?: return null
        return g.copy(adminClaim = open.copy(keptBy = adminId), version = g.version + 1)
    }

    /** When the claimant's phone takes over, if nothing changes: [AdminClaim.effectiveAtMs] plus a grace period. */
    fun takeoverDueAtMs(claim: AdminClaim): Long = claim.effectiveAtMs + TAKEOVER_GRACE_MS

    /** On the claimant's phone: [g] after [claimantId] took over, or `null` when it may not (yet). */
    fun takeOver(g: Group, claimantId: String, nowMs: Long): Group? {
        val open = openClaim(g)?.takeIf { it.claimantId == claimantId && nowMs >= it.effectiveAtMs } ?: return null
        return if (eligible(g, open.claimantId)) takenOver(g, open.claimantId) else null
    }

    /** The claimant becomes the only admin; the admins it replaces lose the role and stay members. */
    internal fun takenOver(g: Group, claimantId: String): Group = g.copy(
        adminId = claimantId,
        admins = setOf(claimantId),
        pendingAdminHandover = null,
        adminClaim = null,
        invited = g.invited - claimantId,
        version = g.version + 1,
        demotions = g.demotionsAfterLosing(g.effectiveAdmins),
    )

    internal fun eligible(g: Group, identity: String): Boolean =
        !g.dissolved && identity in g.activeMembers && identity !in g.effectiveAdmins

    /**
     * On the phone of [taker], which took [g] over: the circle given back to the admins in [keptBy], who kept the
     * role but whose word reached this phone only after the takeover. They are admins again and [taker] is a
     * member; these are ordinary changes of an admin, so every device that followed the takeover takes them. `null`
     * when [taker] is no admin, or nobody in [keptBy] is a member that lost the role.
     */
    fun giveBack(g: Group, taker: String, keptBy: Set<String>): Group? {
        val back = keptBy.filter { it != taker && it in g.activeMembers && it !in g.effectiveAdmins && (g.demotions[it] ?: 0) > 0 }.sorted()
        if (back.isEmpty() || !CircleAdminPolicy.hasAuthority(g, taker)) return null
        val restored = back.fold(g) { acc, id -> CircleAdminPolicy.promoteAdmin(acc, taker, id) ?: acc }
        return CircleAdminPolicy.demoteAdmin(restored, taker, taker)?.copy(version = g.version + 1)
    }
}

/**
 * What a device knows by itself when it judges a claim or a takeover (review B-13). Nothing in it comes from the
 * claimant, whose clock and word prove nothing.
 */
data class SuccessionWitness(
    /** This device. */
    val self: String,
    /** When this device last took a message from any admin of its stored copy; `null` = never. */
    val lastHeardFromAdminsMs: Long?,
    /** When this device first stored the claim that is judged; `null` = it never did, or does not know any more. */
    val claimSeenAtMs: Long? = null,
)

/**
 * What other devices take of a succession (review B-13): a claim and a takeover come from a plain member, so they are
 * checked here against the stored copy and this device's own view, and an admin's change of the claim is merged.
 *
 * Every device enforces the rules by itself:
 * - it stores a claim only when it has not heard from any admin for [CircleSuccession.SILENCE_MS] either (an admin's
 *   own device stores every claim: its user is shown it and decides);
 * - it follows a takeover only when it has itself known the claim, still open, for [CircleSuccession.WAIT_MS] (less
 *   the clock difference that is tolerated). The dates the claimant wrote into the claim cannot make that sooner;
 * - a takeover that names a claim this device does not know is taken as that claim arriving now: the wait starts.
 */
object CircleSuccessionCheck {
    /** A claim as it may come from the wire: the promised waiting time, and not from the future. */
    private fun wellTimed(claim: AdminClaim, nowMs: Long): Boolean =
        claim.effectiveAtMs == claim.claimedAtMs + CircleSuccession.WAIT_MS && claim.claimedAtMs <= nowMs + CircleSuccession.CLOCK_SLACK_MS

    /**
     * Has this device not heard from any admin of [stored] for [CircleSuccession.SILENCE_MS]? A device that never
     * took a message from any of them has seen nothing that speaks against the claim; the admins still get their
     * time by its clock before it follows a takeover.
     */
    private fun silentHere(stored: Group, w: SuccessionWitness, nowMs: Long): Boolean =
        CircleSuccession.admins(stored).isEmpty() || w.lastHeardFromAdminsMs?.let { nowMs - it >= CircleSuccession.SILENCE_MS } ?: true

    /**
     * The admins had their time on this device: it has known [claim] for [CircleSuccession.WAIT_MS], less the clock
     * difference that is tolerated. The claimant's own dates count only where this device does not know any more
     * when it first saw the claim.
     */
    private fun waitedHere(claim: AdminClaim, w: SuccessionWitness, nowMs: Long): Boolean =
        w.claimSeenAtMs?.let { nowMs - it >= CircleSuccession.WAIT_MS - CircleSuccession.CLOCK_SLACK_MS } ?: (nowMs >= claim.effectiveAtMs)

    /** The open claim [op] carries, when the op does nothing else. */
    private fun openClaimIn(op: CircleOp): AdminClaim? = op.claim?.claim?.takeIf { it.keptBy == null && op.copy(claim = null).isEmpty }

    /** The claim in [op] from the plain member [author], when the op does nothing else. */
    fun claimIn(op: CircleOp, author: String): AdminClaim? = openClaimIn(op)?.takeIf { it.claimantId == author }

    /** Another member's claim that the plain member [author] passes on to an admin, when [op] does nothing else. */
    fun passedOnClaimIn(op: CircleOp, author: String): AdminClaim? = openClaimIn(op)?.takeIf { it.claimantId != author }

    /** The claim that [author] says it kept, when [op] does nothing else (an admin's keep that arrives too late). */
    fun keepIn(op: CircleOp, author: String): AdminClaim? =
        op.claim?.claim?.takeIf { it.keptBy == author && it.claimantId != author && op.copy(claim = null).isEmpty }

    /**
     * On another device: [stored] with the [claim] that [sender] sent; [stored] itself when an earlier claim (or this
     * one) is already there; `null` when the claim is not valid here.
     *
     * Only the claimant claims. A member's device stores the claim only when it has not heard from any admin for
     * [CircleSuccession.SILENCE_MS] itself ([witness]): a member with a changed app could otherwise claim a circle
     * whose admins are there. An admin's own device stores every claim, however old, and also one that another
     * member passes on (a claimant could keep its claim from the admins): its user is shown it and decides. The age
     * of a claim does not matter, because the time the admins get is counted on each device from when it stored
     * the claim ([acceptTakeover]), not from the date the claimant wrote into it.
     */
    @Suppress("ReturnCount")
    fun acceptClaim(stored: Group, claim: AdminClaim, sender: String, witness: SuccessionWitness, nowMs: Long): Group? {
        val toAdmin = witness.self in CircleSuccession.admins(stored)
        val passedOn = claim.claimantId != sender
        if (passedOn && !(toAdmin && sender in stored.activeMembers)) return null
        if (!wellTimed(claim, nowMs) || !CircleSuccession.eligible(stored, claim.claimantId)) return null
        val current = stored.adminClaim
        if (claim.sameAs(current)) return stored
        if (current != null && current.keptBy == null && CLAIM_ORDER.compare(current, claim) <= 0) return stored
        if (!toAdmin && !silentHere(stored, witness, nowMs)) return null
        return stored.copy(adminClaim = claim, version = stored.version + 1)
    }

    /** The claim a takeover by [author] is based on, when [op] is such a takeover and nothing else. */
    fun takeoverIn(op: CircleOp, author: String): AdminClaim? {
        val basis = op.takeover?.takeIf { it.claimantId == author } ?: return null
        val shape = op.promoted == setOf(author) && op.addedMembers.isEmpty() && op.removedMembers.isEmpty() &&
            op.invited.isEmpty() && op.name == null && !op.dissolved
        return basis.takeIf { shape }
    }

    /**
     * On another device: [stored] after [author] took over on the basis of [claim], or `null` when this device does
     * not agree (yet). It agrees when it stores this very claim, still open, and has known it for the waiting time
     * by its own clock ([witness]); an admin's own device too, whose user then had that time to keep the role. A
     * claim that an admin kept, another member's open claim, or a claim this device does not store: no. The dates in
     * [claim] are the claimant's: they can make a takeover later (it is never taken before the date it names), not
     * sooner. A circle none of whose admins is a member any more is taken at once.
     */
    @Suppress("ReturnCount")
    fun acceptTakeover(stored: Group, claim: AdminClaim, author: String, witness: SuccessionWitness, nowMs: Long): Group? {
        val due = nowMs + CircleSuccession.CLOCK_SLACK_MS >= claim.effectiveAtMs
        if (claim.claimantId != author || !wellTimed(claim, nowMs) || !due) return null
        if (!CircleSuccession.eligible(stored, author)) return null
        val known = stored.adminClaim
        val agreed = when {
            claim.sameAs(known) -> known?.keptBy == null && waitedHere(claim, witness, nowMs)
            else -> known?.takeIf { it.keptBy == null } == null && CircleSuccession.admins(stored).isEmpty()
        }
        return if (agreed) CircleSuccession.takenOver(stored, author) else null
    }

    /**
     * The claim after an admin's change [change] met the stored one: a kept claim stays kept, a new claim replaces a
     * kept one, and of two open claims the earlier one stays.
     */
    fun resolve(stored: AdminClaim?, change: ClaimChange?): AdminClaim? {
        val incoming = change?.claim
        return when {
            change == null -> stored
            incoming == null || stored == null -> incoming
            incoming.sameAs(stored) -> if (stored.keptBy != null) stored else incoming
            stored.keptBy != null -> incoming
            incoming.keptBy != null -> stored
            else -> minOf(stored, incoming, CLAIM_ORDER)
        }
    }

    private val CLAIM_ORDER: Comparator<AdminClaim> = compareBy<AdminClaim> { it.claimedAtMs }.thenBy { it.claimantId }
}
