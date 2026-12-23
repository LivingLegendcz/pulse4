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
 *
 * ### The one rule (ninth audit, findings 1, 4 to 8 and 23)
 *
 * A claim and a takeover are the word of a plain member, and stay that whoever carries them. So:
 *
 * 1. **Where an open claim comes from.** An open claim enters a stored copy only through
 *    [CircleSuccessionCheck.acceptClaim], judged as its claimant's: from the claimant's own message, from its
 *    takeover that names a claim this device does not hold (taken as that claim arriving now), or passed on by a
 *    member to an admin's device, whose user is shown it. A member's device stores it only when it has not heard
 *    from any admin for [SILENCE_MS] itself. Nothing else brings, reopens or replaces an open claim: not an admin's
 *    change ([CircleSuccessionCheck.resolve], which only takes a "keep"), not a copy taken as a whole
 *    ([CircleSuccessionCheck.wholeCopy]). An admin's device never sends an open claim on and does not repeat the
 *    circle because of one ([CircleSuccessionCheck.outgoing]): a claim that was relayed would arrive as an admin's
 *    word and skip the silence check of every device behind it.
 * 2. **How a claim ends.** By an admin being there, by its claimant's takeover, or when its claimant is no longer
 *    a plain member. A claim rests on the admins' silence and on nothing else (tenth audit, findings 6 and 7): every
 *    change a device takes from an admin with authority ends the claim that is open on it, whichever claim the
 *    change names and also when it names none ([CircleSuccessionCheck.resolve]), and a device that took any message
 *    from an admin since it began to hold a claim does not follow a takeover on it
 *    ([CircleSuccessionCheck.heardSince]); the next claim needs [SILENCE_MS] of silence counted from that message.
 *    An admin's phone shows one claim, and a member could send it another claim than the one it sent to the
 *    members, or one in somebody else's name; what the admin's phone showed no longer matters. A keep is taken from
 *    an admin at any time, also from an update that is older than the stored copy; a claim that was kept does not
 *    open again.
 * 3. **The time the admins get.** A device follows a takeover only when it holds that very claim, open, and has
 *    held it open without a break for [WAIT_MS] by its own clock ([SuccessionWitness.claimSeenAtMs]). The moment is
 *    noted again whenever the claim becomes open on the device (after another claim, after a kept one), and a
 *    device that does not know the moment has not waited.
 *
 *    **An admin's own device** is where that admin is, so it treats its own presence the way the other devices
 *    treat a message from an admin (tenth audit, follow-up to 6 and 7). A claim it holds while it is there is
 *    answered: it follows no takeover on it, however long it has held it, and when the wait is over the claim ends
 *    there ([CircleSuccessionCheck.onAdminsDevice]). The wait used to be all that counted on that device, which
 *    never hears itself: a member with a changed app sent its takeover anyway, the members refused it (they had
 *    heard the admin), and the admin's own phone followed. It follows only the takeover of the ninth audit's case,
 *    one that finds it away: the device was not there for the time every device waits before the takeover
 *    reached it ([CircleSuccessionCheck.wasAway]). Then the admin is shown the claim and has the wait, counted
 *    from that moment, to keep the role; after it the device follows like the others.
 * 4. **Two claims.** The claim a device holds stays. Another one replaces it only within [CROSSING_MS] of its
 *    arrival, and then the claim of the member with the smaller id stays on every device (two members that claim
 *    at the same time end up with one claim everywhere), or once it has stood for [STANDS_FOR_MS] without its
 *    claimant taking over, or once an admin was heard from while it was held. The dates a claimant writes into its claim decide nothing.
 * 5. **Giving back.** The device that takes over notes which admins its takeover replaced. A late "keep" counts only
 *    from one of them and only for that claim, and only they get the role back ([giveBack]).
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

    /**
     * Two members that claim at about the same time do not know of each other's claim. For this long after a device
     * stored one claim it still takes the other one instead, when that is the claim of the member with the smaller
     * id; so both claims end up as the same one on every device, whatever order they arrived in. Later the stored
     * claim stays (ninth audit, finding 23: the earlier date used to win at any time, and the date is whatever the
     * claimant writes).
     */
    const val CROSSING_MS: Long = 3L * DAY_MS

    /**
     * A claim that a device has held open for this long, without its claimant taking the circle over, no longer
     * stands in the way of another member's claim (its claimant gave it up for another claim, or is gone itself).
     * An honest claimant takes over [WAIT_MS] and [TAKEOVER_GRACE_MS] after its claim.
     */
    const val STANDS_FOR_MS: Long = 2L * WAIT_MS

    /** Admins that are still members. */
    fun admins(g: Group): Set<String> = g.effectiveAdmins intersect g.members

    /** The claim of [g] that is still open: not kept by an admin, and its claimant a confirmed member and no admin. */
    fun openClaim(g: Group): AdminClaim? = g.adminClaim?.takeIf { it.keptBy == null && eligible(g, it.claimantId) }

    /**
     * May [self] claim [g] at [nowMs]? It is a confirmed member and no admin, nobody claims the circle already, and
     * none of the admins was heard from for [SILENCE_MS] ([lastHeardFromAdminsMs]; `null` = never).
     */
    fun mayClaim(g: Group, self: String, lastHeardFromAdminsMs: Long?, nowMs: Long): Boolean =
        eligible(g, self) && openClaim(g) == null &&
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
        !g.dissolved && identity in g.activeMembers && identity !in g.effectiveAdmins && CircleAdminPolicy.mayBeAdmin(g, identity)

    /** The admins that a takeover of [base] replaces: the ones that are members when it is made. */
    fun replacedBy(base: Group, claimantId: String): Set<String> = admins(base) - claimantId

    /**
     * On the phone of [taker], which took [g] over: the circle given back to the admins in [keptBy], who kept the
     * role but whose word reached this phone only after the takeover. They are admins again and [taker] is a
     * member; these are ordinary changes of an admin, so every device that followed the takeover takes them. `null`
     * when [taker] is no admin, or nobody in [keptBy] is a member that lost the role.
     *
     * Only an admin that this very takeover replaced gets the role back ([replaced], noted by [taker]'s phone when it
     * took over). It used to be anybody who had ever lost the role: a member the admins had demoted on purpose long
     * before could send a "keep" after somebody else's takeover and was made the only admin (ninth audit, 1 and 6).
     */
    fun giveBack(g: Group, taker: String, keptBy: Set<String>, replaced: Set<String>): Group? {
        val back = (keptBy intersect replaced).filter { it != taker && it in g.activeMembers && it !in g.effectiveAdmins }.sorted()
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
    /**
     * Since when this device has held the claim that is judged, open and without a break; `null` = it does not hold
     * it, or does not know since when. A claim that was kept or replaced and then came back counts from its return.
     */
    val claimSeenAtMs: Long? = null,
    /**
     * Since when this device has held the open claim of its stored copy, whichever claim that is (it decides whether
     * that claim makes way for another one); `null` = there is none, or the device does not know since when.
     */
    val heldSinceMs: Long? = null,
    /**
     * On the device of an admin: when the claimant's takeover on the claim that is judged reached it and found it
     * away ([CircleSuccessionCheck.wasAway]); `null` = none did. It counts for the time the claim is held now, so
     * not when it is older than [claimSeenAtMs].
     */
    val takeoverCrossedAtMs: Long? = null,
)

/** Where an open claim stands on the device of an admin of the circle ([CircleSuccessionCheck.onAdminsDevice]). */
enum class ClaimOnAdminsDevice {
    /** The admin is shown the claim. The device is there, which answers it: no takeover on it is followed. */
    ANSWERED,

    /** The claimant's takeover found the device away: it is followed after the wait unless the admin keeps the role. */
    TAKEOVER_WAITS,

    /** The device was there and the wait is over without a takeover that found it away: the claim is over. */
    OVER,
}

/**
 * What other devices take of a succession (review B-13): a claim and a takeover come from a plain member, so they are
 * checked here against the stored copy and this device's own view. The whole rule is written down at
 * [CircleSuccession].
 *
 * Every device enforces the rules by itself:
 * - it stores a claim only when it has not heard from any admin for [CircleSuccession.SILENCE_MS] either (an admin's
 *   own device stores every claim: its user is shown it and decides);
 * - it follows a takeover only when it has itself held the claim, open, for [CircleSuccession.WAIT_MS] (less the
 *   clock difference that is tolerated). The dates the claimant wrote into the claim cannot make that sooner;
 * - a takeover that names a claim this device does not know is taken as that claim arriving now: the wait starts;
 * - an admin's change ends a claim (a keep) and does nothing else to it ([resolve]); a copy that is taken as a whole
 *   says nothing about a claim ([wholeCopy]); and no device sends on an open claim that is not its own ([outgoing]).
 */
@Suppress("TooManyFunctions") // one object on purpose: every judgement about a claim is made here, by one rule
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
     * The admins had their time on this device: it has held the claim open for [CircleSuccession.WAIT_MS], less the
     * clock difference that is tolerated. A device that does not know since when it holds the claim has not waited
     * (ninth audit, 5 and 7): the claimant's own dates used to count then, and they are whatever the claimant writes.
     */
    private fun waitedHere(w: SuccessionWitness, nowMs: Long): Boolean =
        w.claimSeenAtMs?.let { nowMs - it >= CircleSuccession.WAIT_MS - CircleSuccession.CLOCK_SLACK_MS } ?: false

    /**
     * Did this device take a message from an admin since it began to hold the claim that is judged? Then an admin
     * was there after the claim was made, and the claim leads to no takeover here. A device that does not know
     * either moment has seen nothing of the kind.
     */
    fun heardSince(w: SuccessionWitness): Boolean = heardSince(w.lastHeardFromAdminsMs, w.claimSeenAtMs)

    private fun heardSince(heardMs: Long?, sinceMs: Long?): Boolean = heardMs != null && sinceMs != null && heardMs >= sinceMs

    /**
     * Tenth audit, follow-up: was an admin's own device away for the time every device waits when a takeover reaches
     * it at [nowMs]? Only then was the takeover made without the device having been there to answer the claim, and
     * only then does the device follow it, after the wait its user gets from that moment ([followsAtMs]).
     * [lastThereBefore]: when the device was last there (it took a message, or its exchange reached its server or
     * a peer) before the given moment; `null` = not, as far as it knows.
     *
     * The device was away when it was not there between [CircleSuccession.WAIT_MS] and
     * [CircleSuccession.CROSSING_MS] before [nowMs]. A claimant's device takes over [CircleSuccession.WAIT_MS] and
     * [CircleSuccession.TAKEOVER_GRACE_MS] after its claim at the earliest, and only when it heard from no admin in
     * that time; a device that was there would have been told of the claim by the members that stored it, and
     * they would have heard its answer. The last [CircleSuccession.CROSSING_MS] are the return itself and do not
     * count: a device that comes back takes the takeover among its first messages, not before them. A claimant
     * with a changed app does not choose when the admin's device is there.
     */
    fun wasAway(nowMs: Long, lastThereBefore: (Long) -> Long?): Boolean {
        val there = lastThereBefore(nowMs - CircleSuccession.CROSSING_MS) ?: return true
        return nowMs - there >= CircleSuccession.WAIT_MS
    }

    /**
     * Tenth audit, follow-up: where the open claim that the device of an admin holds since [claimSeenAtMs] stands
     * at [nowMs] ([takeoverCrossedAtMs]: [SuccessionWitness.takeoverCrossedAtMs]). The device is there, and that
     * answers the claim as a message from an admin answers it on the members' devices. It is shown for the wait, so
     * that the admin can end it for everybody at once, and then it is over; but not while the device has only just
     * come back and a takeover may still be on its way to it ([wasAway]). After a takeover that found the device
     * away the claim stays until the admin keeps the role or the device follows ([followsAtMs]). A device that
     * does not know since when it holds the claim has not waited.
     */
    fun onAdminsDevice(
        claimSeenAtMs: Long?, takeoverCrossedAtMs: Long?, nowMs: Long, lastThereBefore: (Long) -> Long?,
    ): ClaimOnAdminsDevice = when {
        followsAtMs(claimSeenAtMs, takeoverCrossedAtMs) != null -> ClaimOnAdminsDevice.TAKEOVER_WAITS
        claimSeenAtMs != null && nowMs - claimSeenAtMs >= CircleSuccession.WAIT_MS && !wasAway(nowMs, lastThereBefore) ->
            ClaimOnAdminsDevice.OVER
        else -> ClaimOnAdminsDevice.ANSWERED
    }

    /**
     * Tenth audit, follow-up: from when the device of an admin follows the claimant's takeover on the claim it holds
     * since [claimSeenAtMs]: [CircleSuccession.WAIT_MS] after a takeover found it away ([takeoverCrossedAtMs],
     * [wasAway]), by its own clock both times, so nothing is taken off for a clock difference. `null` = never: no
     * takeover found it away while it holds the claim as it does now.
     */
    fun followsAtMs(claimSeenAtMs: Long?, takeoverCrossedAtMs: Long?): Long? =
        takeoverCrossedAtMs?.takeIf { claimSeenAtMs != null && it >= claimSeenAtMs }?.let { it + CircleSuccession.WAIT_MS }

    /** Is [w] the device of an admin of [stored] that does not follow a takeover on the judged claim at [nowMs]? */
    private fun staysAdmin(stored: Group, w: SuccessionWitness, nowMs: Long): Boolean =
        w.self in CircleSuccession.admins(stored) && followsAtMs(w.claimSeenAtMs, w.takeoverCrossedAtMs)?.let { nowMs < it } ?: true

    /**
     * Does the open claim [held] of the stored copy make way for [other]? Only while it is new here
     * ([CircleSuccession.CROSSING_MS]) and [other] is the claim of the member with the smaller id, or once it has
     * stood for [CircleSuccession.STANDS_FOR_MS] without a takeover, or once this device heard from an admin while
     * it held it. A device that does not know since when it holds [held] keeps it.
     */
    private fun makesWay(held: AdminClaim, other: AdminClaim, w: SuccessionWitness, nowMs: Long): Boolean {
        val heldFor = w.heldSinceMs?.let { nowMs - it } ?: return false
        // Tenth audit (6, 7): a claim an admin answered by being there leads nowhere and stands in nobody's way.
        val answered = heardSince(w.lastHeardFromAdminsMs, w.heldSinceMs)
        val crossing = heldFor < CircleSuccession.CROSSING_MS && other.claimantId < held.claimantId
        return answered || crossing || heldFor >= CircleSuccession.STANDS_FOR_MS
    }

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
     * On another device: [stored] with the [claim] that [sender] sent; [stored] itself when it already holds this
     * claim (open or kept) or another open claim that does not make way; `null` when the claim is not valid here.
     *
     * Only the claimant claims. A member's device stores the claim only when it has not heard from any admin for
     * [CircleSuccession.SILENCE_MS] itself ([witness]): a member with a changed app could otherwise claim a circle
     * whose admins are there. An admin's own device stores every claim, however old, and also one that another
     * member passes on (a claimant could keep its claim from the admins): its user is shown it and decides, and the
     * device does not send it on ([outgoing]). The age of a claim does not matter, because the time the admins get
     * is counted on each device from when it stored the claim ([acceptTakeover]), not from the date the claimant
     * wrote into it; for the same reason that date does not decide between two claims (see [CircleSuccession]).
     */
    @Suppress("ReturnCount")
    fun acceptClaim(stored: Group, claim: AdminClaim, sender: String, witness: SuccessionWitness, nowMs: Long): Group? {
        val toAdmin = witness.self in CircleSuccession.admins(stored)
        val passedOn = claim.claimantId != sender
        if (passedOn && !(toAdmin && sender in stored.activeMembers)) return null
        if (!wellTimed(claim, nowMs) || !CircleSuccession.eligible(stored, claim.claimantId)) return null
        // This very claim again, open or kept: nothing new. A claim that an admin kept does not open again.
        if (claim.sameAs(stored.adminClaim)) return stored
        val held = CircleSuccession.openClaim(stored)
        if (held != null && !makesWay(held, claim, witness, nowMs)) return stored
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
     * not agree (yet). It agrees when it stores this very claim, still open, and has held it for the waiting time
     * by its own clock ([witness]) without taking a message from an admin in that time ([heardSince]). An admin's
     * own device agrees only to a takeover that found it away, and only once its user had the wait to keep the role
     * ([wasAway], [followsAtMs]). A claim that an admin kept, another member's open claim, or a claim this device
     * does not store: no. The dates in [claim] are the claimant's: they can make a takeover later (it
     * is never taken before the date it names), not sooner. A circle none of whose admins is a member any more is
     * taken at once.
     */
    @Suppress("ReturnCount")
    fun acceptTakeover(stored: Group, claim: AdminClaim, author: String, witness: SuccessionWitness, nowMs: Long): Group? {
        val due = nowMs + CircleSuccession.CLOCK_SLACK_MS >= claim.effectiveAtMs
        if (claim.claimantId != author || !wellTimed(claim, nowMs) || !due) return null
        if (!CircleSuccession.eligible(stored, author)) return null
        val known = stored.adminClaim
        val agreed = when {
            // Tenth audit (6, 7): and no admin was heard from since. A claim rests on the admins' silence; a
            // message this device took from one of them after it began to hold the claim ends that, whether or not
            // the message was a keep, and whatever claim the admin's own phone showed.
            claim.sameAs(known) -> known?.keptBy == null && waitedHere(witness, nowMs) && !heardSince(witness) && !staysAdmin(stored, witness, nowMs)
            else -> CircleSuccession.openClaim(stored) == null && CircleSuccession.admins(stored).isEmpty()
        }
        return if (agreed) CircleSuccession.takenOver(stored, author) else null
    }

    /**
     * The claim a device holds after an admin's change [change] met the stored one. An admin's change ends a claim
     * and does nothing else to it: a keep of the stored claim is taken, and a keep is noted where no claim is open
     * (the claim it ends may still arrive, and then stays kept). An open claim in a change is never taken, whatever
     * the stored one is, and neither is a change that says "no claim".
     *
     * Ninth audit, findings 4, 5 and 8: an open claim used to travel in an admin's change like a name. A member sent
     * its claim to an admin's phone only, which shows every claim; that phone repeated the circle, and every member
     * took the claim as the admin's word, without the silence check and with the wait already running. A claim that
     * was kept came back the same way, and the earlier of two claims replaced the later one whoever sent it.
     */
    fun resolve(stored: AdminClaim?, change: ClaimChange?, by: String? = null): AdminClaim? {
        val kept = change?.claim?.takeIf { it.keptBy != null }
        return when {
            // Tenth audit (6, 7): the admin [by] is there, so the claim that is open here is over, whichever claim
            // its change names and also when it names none. A keep used to end only the very claim it named, and
            // that is the one the admin's phone happens to show: a member sent one claim to the admin and another
            // to the members, or filled the admin's phone with a claim in somebody else's name.
            stored != null && stored.keptBy == null && by != null -> if (kept != null && kept.sameAs(stored)) kept else stored.copy(keptBy = by)
            kept == null -> stored
            stored == null -> kept
            kept.sameAs(stored) -> if (stored.keptBy != null) stored else kept
            stored.keptBy != null -> kept
            // a keep of another claim from nobody this device can name: it does not end the one that is open here
            else -> stored
        }
    }

    /**
     * [incoming], a copy of a circle that is taken as a whole and without its author's change (from an older release,
     * the first copy of a circle, one of the handover messages), with the claim this device holds. Such a copy says
     * nothing about a claim: it never brings an open one (nobody judged it here and no wait started), and the claim
     * of [stored] stays while its claimant is a plain member of [incoming]. [keptBy]: the admin whose change the
     * copy is, when it comes from a release that cannot keep the role with a tap; its change then is its word, and
     * an open claim is over.
     */
    fun wholeCopy(incoming: Group, stored: Group?, keptBy: String? = null): Group {
        if (incoming.dissolved) return incoming.copy(adminClaim = null)
        val own = (if (stored != null && stored.id == incoming.id) stored.adminClaim else incoming.adminClaim?.takeIf { it.keptBy != null })
            ?.takeIf { it.claimantId in incoming.members && it.claimantId !in incoming.effectiveAdmins }
        val claim = if (own != null && own.keptBy == null && keptBy != null) own.copy(keptBy = keptBy) else own
        return if (claim == incoming.adminClaim) incoming else incoming.copy(adminClaim = claim)
    }

    /**
     * What the device of [self] sends of the circle [g] and of its change [op]: an open claim travels only from its
     * claimant (and from the member that passes it on to the admins, which sends that one message itself). An admin's
     * device holds every claim for its user to see; sent with the admin's updates, the claim would reach the members
     * as an admin's word (ninth audit, findings 4 and 8).
     */
    fun outgoing(g: Group, op: CircleOp, self: String): Pair<Group, CircleOp> {
        val foreign = { c: AdminClaim? -> c != null && c.keptBy == null && c.claimantId != self }
        val group = if (foreign(g.adminClaim)) g.copy(adminClaim = null) else g
        val change = if (foreign(op.claim?.claim)) op.copy(claim = null) else op
        return group to change
    }

    /** Is the difference between [before] and [after] nothing but the claim (and the version that goes with it)? */
    fun onlyClaimDiffers(before: Group?, after: Group): Boolean =
        before != null && before != after && before.copy(adminClaim = null, version = 0L) == after.copy(adminClaim = null, version = 0L)
}
