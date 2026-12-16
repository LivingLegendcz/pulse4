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
 *    members ([takeOver]). The other devices check the claim they stored, or, if this device never saw it, that it
 *    did not hear from the admins since the claim either ([acceptTakeover]).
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

    /** A claim older than this when it arrives is refused: the admins would have less time than promised. */
    const val MAX_CLAIM_AGE_MS: Long = 7L * DAY_MS

    /** The claimant's phone takes over this long after [AdminClaim.effectiveAtMs], so that a late "keep" arrives first. */
    const val TAKEOVER_GRACE_MS: Long = DAY_MS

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
}

/**
 * What other devices take of a succession (review B-13): a claim and a takeover come from a plain member, so they are
 * checked here against the stored copy and this device's own view, and an admin's change of the claim is merged.
 */
object CircleSuccessionCheck {
    /** A claim as it may come from the wire: the promised waiting time, and not from the future or long ago. */
    private fun wellTimed(claim: AdminClaim, nowMs: Long): Boolean =
        claim.effectiveAtMs == claim.claimedAtMs + CircleSuccession.WAIT_MS && claim.claimedAtMs <= nowMs + CircleSuccession.CLOCK_SLACK_MS

    /** The claim in [op] from the plain member [author], when the op does nothing else. */
    fun claimIn(op: CircleOp, author: String): AdminClaim? {
        val claim = op.claim?.claim ?: return null
        val nothingElse = op.copy(claim = null).isEmpty
        return claim.takeIf { nothingElse && it.claimantId == author && it.keptBy == null }
    }

    /**
     * On another device: [stored] with [author]'s [claim]; [stored] itself when an earlier claim (or this one) is
     * already there; `null` when the claim is not valid here.
     */
    @Suppress("ReturnCount")
    fun acceptClaim(stored: Group, claim: AdminClaim, author: String, nowMs: Long): Group? {
        val fresh = claim.claimedAtMs >= nowMs - CircleSuccession.MAX_CLAIM_AGE_MS
        if (claim.claimantId != author || !wellTimed(claim, nowMs) || !fresh) return null
        if (!CircleSuccession.eligible(stored, author)) return null
        val current = stored.adminClaim
        if (claim.sameAs(current)) return stored
        if (current != null && current.keptBy == null && CLAIM_ORDER.compare(current, claim) <= 0) return stored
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
     * On another device: [stored] after [author] took over on the basis of [claim], or `null` when it may not. The
     * claim stored here must still be open; a device that never saw the claim agrees only when it did not hear from
     * the admins since the claim was made either ([lastHeardFromAdminsMs]).
     */
    @Suppress("ReturnCount")
    fun acceptTakeover(stored: Group, claim: AdminClaim, author: String, lastHeardFromAdminsMs: Long?, nowMs: Long): Group? {
        val due = nowMs + CircleSuccession.CLOCK_SLACK_MS >= claim.effectiveAtMs
        if (claim.claimantId != author || !wellTimed(claim, nowMs) || !due) return null
        if (!CircleSuccession.eligible(stored, author)) return null
        val known = stored.adminClaim
        val agreed = when {
            claim.sameAs(known) -> known?.keptBy == null
            known != null && known.keptBy == null -> false
            else -> CircleSuccession.admins(stored).isEmpty() || lastHeardFromAdminsMs == null || lastHeardFromAdminsMs <= claim.claimedAtMs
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
