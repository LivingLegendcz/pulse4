package app.pulse4.sharing

import kotlinx.serialization.Serializable

/** A change of the pending admin handover inside a [CircleOp]; `offer == null` clears it. */
@Serializable
data class HandoverChange(val offer: AdminHandover? = null)

/**
 * One circle change as its author made it: the difference between the author's copy before the change
 * ([baseVersion], [baseDigest]) and after it. It travels next to the full circle. Older peers ignore it and keep
 * taking the full circle by version; newer peers apply the difference to their own copy, so two admins who edit at
 * the same time no longer undo each other (a removal by one is not re-added by the other's full copy).
 */
@Serializable
data class CircleOp(
    val baseVersion: Long,
    val baseDigest: String,
    val addedMembers: Set<String> = emptySet(),
    val removedMembers: Set<String> = emptySet(),
    val promoted: Set<String> = emptySet(),
    val demoted: Set<String> = emptySet(),
    /** Members newly marked as [Group.invited]. */
    val invited: Set<String> = emptySet(),
    /** Invited members that confirmed (left [Group.invited] and stayed members). */
    val confirmed: Set<String> = emptySet(),
    val name: String? = null,
    /** New legacy [Group.adminId], set only when the author's change replaced it. */
    val adminId: String? = null,
    /** `null` = the handover offer was not touched. */
    val handover: HandoverChange? = null,
    val dissolved: Boolean = false,
    /** `null` = the succession claim was not touched (review B-13). */
    val claim: ClaimChange? = null,
    /** The claim on which its claimant took the circle over (review B-13). */
    val takeover: AdminClaim? = null,
) {
    /** A change that changes nothing (sent with a re-broadcast of an unchanged copy). */
    val isEmpty: Boolean
        get() = addedMembers.isEmpty() && removedMembers.isEmpty() && promoted.isEmpty() && demoted.isEmpty() &&
            invited.isEmpty() && confirmed.isEmpty() && name == null && adminId == null && handover == null && !dissolved &&
            claim == null && takeover == null

    /**
     * The change of a member that leaves by itself: its own departure and nothing else (a handover offer to it ends
     * with it). Other devices take it from a plain member too (review B-08, rest).
     */
    fun isLeaveOf(identity: String): Boolean =
        removedMembers == setOf(identity) && addedMembers.isEmpty() && promoted.isEmpty() && demoted.isEmpty() &&
            invited.isEmpty() && confirmed.isEmpty() && name == null && adminId == null && !dissolved && handover?.offer == null &&
            claim?.claim == null && takeover == null

    /** Size limits of an op taken from the wire. */
    val wellFormed: Boolean
        get() = baseVersion >= 0L && baseDigest.length <= MAX_DIGEST_LEN &&
            listOf(addedMembers, removedMembers, promoted, demoted, invited, confirmed).all { it.size <= MAX_IDS } &&
            (name?.length ?: 0) <= MAX_NAME_LEN
}

private const val MAX_DIGEST_LEN = 128
internal const val MAX_IDS = 4096
private const val MAX_NAME_LEN = 512
/**
 * Merge of circle changes (review B-03). A circle used to be one last-writer-wins object: each edit carried the
 * author's whole member list, so an edit built on an older copy silently put a removed member back, and two edits
 * with the same version number left the devices different for good.
 *
 * Members and admins are merged by causal length ([CircleHistory.join]): every copy counts how many times each identity was
 * removed ([Group.removals]) and lost the admin role ([Group.demotions]), and merging two copies keeps, for every
 * identity, the longer history. So whatever a copy knows is never lost: a member removed on one device is not
 * brought back by an edit built on a copy from before the removal, a promotion is not undone by a copy from before
 * it, and the result does not depend on the order in which the copies arrive.
 *
 * What has no history of its own (the invited mark within one membership, the handover offer, the name) follows the
 * author's change ([CircleOp]):
 * - the stored copy equals the author's base ([digest]) -> take the incoming circle as it is;
 * - the stored copy came from a peer and is older than the author's base -> this device missed something and
 *   takes the incoming circle as it is;
 * - the update has a lower version than the stored copy -> its change is not applied (it may be an old one arriving
 *   late), only what it knows about members and admins;
 * - otherwise both sides changed something: apply only the author's difference to the stored copy.
 * A circle taken as a whole is joined with the stored copy as well, so it never forgets a removal or demotion.
 *
 * The succession claim ([Group.adminClaim], review B-13) is no part of this: every device keeps the claim it judged
 * itself, and an admin's change can only end it ([CircleSuccessionCheck.resolve]).
 */
@Suppress("TooManyFunctions") // one object on purpose: every way two copies of a circle meet is decided here
object CircleMerge {
    enum class Kind {
        /** Nothing to store. */
        UNCHANGED,

        /** The incoming circle replaces the stored one as it is. */
        TAKEN,

        /** Both sides changed something; [Result.group] differs from the incoming circle. */
        MERGED,
    }

    data class Result(val group: Group, val kind: Kind)

    /**
     * SHA-256 over everything of [g] except its version and its succession claim. A claim is what each device
     * knows by its own judgement ([CircleSuccession]): an admin's device is shown a claim that the members' devices
     * refuse, and no device sends on an open claim that is not its own. Two such copies are still the same base for
     * a change; what becomes of the claim is decided by [CircleSuccessionCheck.resolve] alone.
     */
    fun digest(g: Group): String {
        val h = g.pendingAdminHandover
        val parts = listOf(
            "pulse4-circle-v1",
            ConsentCanonical.esc(g.id),
            ConsentCanonical.esc(g.name),
            ConsentCanonical.esc(g.ownerId),
            ConsentCanonical.esc(g.adminId),
            g.members.sorted().joinToString(",") { ConsentCanonical.esc(it) },
            g.admins.sorted().joinToString(",") { ConsentCanonical.esc(it) },
            g.invited.sorted().joinToString(",") { ConsentCanonical.esc(it) },
            if (h == null) "-" else listOf(h.targetMemberId, h.initiatedBy).joinToString(",") { ConsentCanonical.esc(it) } +
                ",${h.initiatedAtMs},${h.expiresAtMs}",
            g.dissolved.toString(),
        )
        // A copy without a history keeps the digest it had before the history was counted.
        val history = listOfNotNull(counts("removed=", g.removals), counts("demoted=", g.demotions))
        return ConsentCanonical.sha256Hex((parts + history).joinToString("\n").toByteArray(Charsets.UTF_8))
    }

    private fun counts(label: String, m: Map<String, Int>): String? =
        if (m.isEmpty()) null else label + m.toSortedMap().entries.joinToString(",") { (id, n) -> "${ConsentCanonical.esc(id)}:$n" }

    /**
     * Same circle for every purpose that matters: members, admins (however they are written down), the legacy admin
     * id, invited, name, handover, dissolution and the history. The version is not compared; two dissolved copies are
     * the same circle whatever they still say.
     */
    fun sameCircle(a: Group, b: Group): Boolean =
        a.id == b.id && a.dissolved == b.dissolved && (
            a.dissolved || a.name == b.name && a.members == b.members && a.effectiveAdmins == b.effectiveAdmins &&
                a.adminId == b.adminId && a.invited == b.invited && a.pendingAdminHandover == b.pendingAdminHandover &&
                a.removals == b.removals && a.demotions == b.demotions && a.adminClaim == b.adminClaim
            )

    /** "This is my copy, nothing changed": sent with a copy that is only repeated. A device that is behind takes it. */
    fun unchanged(g: Group): CircleOp = CircleOp(baseVersion = g.version, baseDigest = digest(g))

    /** The change that turns [base] into [updated]. */
    fun between(base: Group, updated: Group): CircleOp {
        val removed = base.members - updated.members
        return CircleOp(
            baseVersion = base.version,
            baseDigest = digest(base),
            addedMembers = updated.members - base.members,
            removedMembers = removed,
            promoted = updated.effectiveAdmins - base.effectiveAdmins,
            demoted = base.effectiveAdmins - updated.effectiveAdmins - removed,
            invited = updated.invited - base.invited,
            confirmed = (base.invited - updated.invited) intersect updated.members,
            name = updated.name.takeIf { it != base.name },
            adminId = updated.adminId.takeIf { it != base.adminId },
            handover = if (updated.pendingAdminHandover != base.pendingAdminHandover) {
                HandoverChange(updated.pendingAdminHandover)
            } else {
                null
            },
            dissolved = updated.dissolved && !base.dissolved,
            claim = if (updated.adminClaim != base.adminClaim) ClaimChange(updated.adminClaim) else null,
            takeover = base.adminClaim?.takeIf { c ->
                c.keptBy == null && updated.adminClaim == null && c.claimantId !in base.effectiveAdmins &&
                    c.claimantId in updated.effectiveAdmins
            },
        )
    }

    /**
     * [stored] with [op] applied (the version is left alone). With the author's copy [incoming] at hand, members and
     * admins are the [CircleHistory.join] of both copies, and the change adds only what has no history: invited marks, the
     * handover offer and the name. The result is the same on every device that gets the same copies in any order,
     * except for two admins who offer a handover at the same moment (then the later offer, by time and id, stays).
     */
    @Suppress("CyclomaticComplexMethod", "ReturnCount")
    fun apply(stored: Group, op: CircleOp, incoming: Group? = null): Group {
        if (stored.dissolved) return stored
        if (op.dissolved) return asDissolved(stored)
        val author = incoming?.takeIf { it.id == stored.id && !it.dissolved }
        val roles = if (author != null) CircleHistory.join(stored, author) else byChange(stored, op)
        val members = roles.members
        val after = roles.effectiveAdmins
        // The change speaks about a membership only where the author's copy knows the current one (not a member it
        // saw before a later removal and add).
        val current = { id: String -> author == null || author.causalLength(id) == roles.causalLength(id) }
        val invited = (roles.invited + op.invited.filter(current) - op.confirmed.filter(current).toSet()) intersect members
        val offered = op.handover
        val kept = stored.pendingAdminHandover
        val candidate = when {
            offered == null -> kept
            offered.offer == null -> null
            kept == null || kept == offered.offer -> offered.offer
            else -> maxOf(kept, offered.offer, HANDOVER_ORDER)
        }
        val handover = candidate?.takeIf { it.initiatedBy in after && it.targetMemberId in members && it.targetMemberId !in invited }
        // Review B-13: a claim lasts while its claimant is a member and no admin; an admin's change only ends one.
        val claim = CircleSuccessionCheck.resolve(stored.adminClaim, op.claim)?.takeIf { it.claimantId in members && it.claimantId !in after }
        return roles.copy(
            name = op.name ?: stored.name,
            pendingAdminHandover = handover,
            invited = invited - after,
            adminClaim = claim,
        )
    }

    /** Members and admins of [stored] after the change alone (no author's copy to join with). */
    private fun byChange(stored: Group, op: CircleOp): Group {
        // Tenth audit (5): nobody comes back whose membership or role ended for good ([CircleHistory.mayReturn]).
        val added = op.addedMembers.filter { CircleHistory.mayReturn(stored.removals[it] ?: 0) }
        val members = stored.members - op.removedMembers + added
        val before = stored.effectiveAdmins
        val promoted = op.promoted.filterTo(HashSet()) { it in members && CircleAdminPolicy.mayBeAdmin(stored, it) }
        val after = (before - op.demoted - op.removedMembers + promoted) intersect members
        // The legacy adminId is replaced only when its holder lost the role. Two concurrent replacements: the smaller id.
        val adminId = when {
            stored.adminId in after ->
                if (op.adminId != null && op.adminId in after) minOf(stored.adminId, op.adminId) else stored.adminId
            op.adminId != null && op.adminId in after -> op.adminId
            else -> after.minOrNull().orEmpty()
        }
        // The stored way of writing admins (only adminId, or the explicit set) is kept while nothing about them changes.
        val admins = when {
            after == before -> stored.admins
            stored.admins.isEmpty() && op.promoted.isEmpty() && op.demoted.isEmpty() -> stored.admins
            else -> after
        }
        return stored.copy(
            members = members,
            admins = admins,
            adminId = adminId,
            invited = stored.invited - op.removedMembers,
            removals = stored.removalsAfterRemoving(op.removedMembers),
            demotions = stored.demotionsAfterLosing(before - after),
        )
    }

    private fun asDissolved(g: Group) = g.copy(
        members = emptySet(), admins = emptySet(), pendingAdminHandover = null, dissolved = true, invited = emptySet(), adminClaim = null,
    )

    /**
     * What a device that stores [stored] keeps after an authentic update [incoming] with its change [op].
     * [storedFromPeer] is true when the stored copy is exactly what a peer sent (no local edit or merge since).
     */
    fun merge(stored: Group, storedFromPeer: Boolean, incoming: Group, op: CircleOp, author: String? = null): Result = merge(
        stored, storedFromPeer, incoming,
        // Tenth audit (6, 7): [author], an admin of [stored], is there. Whatever its change is, the claim that is
        // open on this device is over ([CircleSuccessionCheck.resolve]).
        op.copy(claim = CircleSuccessionCheck.resolve(stored.adminClaim, op.claim, author)?.takeIf { it.keptBy != null }?.let(::ClaimChange) ?: op.claim),
    )

    private fun merge(stored: Group, storedFromPeer: Boolean, incoming: Group, op: CircleOp): Result =
        // Ninth audit (4, 5, 8): the claim of the author's copy is never taken, in none of the cases. This device
        // keeps the claim it holds, and the author's change can only end it ([claimAfter]). A copy "taken as it is"
        // used to bring the claim an admin's phone merely shows, as if every device had judged it itself.
        mergeJudged(stored, storedFromPeer, incoming.copy(adminClaim = claimAfter(stored, op, incoming)), op)

    /** [merge] of [incoming], the author's copy with the claim this device holds after the change. */
    @Suppress("ReturnCount")
    private fun mergeJudged(stored: Group, storedFromPeer: Boolean, incoming: Group, op: CircleOp): Result {
        // A copy that already contains an update always has a higher version than that update. So an update below
        // the stored version may be an old one that arrives late, and applying its change again could, for example,
        // mark a confirmed member as invited again. Its change is not applied; what it knows about members and admins
        // is joined at once, which never undoes anything. Neither does a keep: it is taken from such an update too,
        // or an admin that kept the role would lose it on a device whose copy got ahead by merging.
        if (incoming.version < stored.version) {
            val joined = CircleHistory.join(stored, incoming).let { it.copy(adminClaim = claimAfter(stored, op, it)) }
            return if (sameCircle(joined, stored)) Result(stored, Kind.UNCHANGED) else Result(joined.copy(version = stored.version + 1), Kind.MERGED)
        }
        val top = maxOf(stored.version, incoming.version)
        val result = when {
            digest(stored) == op.baseDigest ->
                if (incoming.version > stored.version || !sameCircle(stored, incoming)) {
                    Result(incoming.copy(version = top), Kind.TAKEN)
                } else {
                    Result(stored, Kind.UNCHANGED)
                }
            storedFromPeer && op.baseVersion > stored.version -> Result(incoming, Kind.TAKEN)
            else -> both(stored, incoming, op, top)
        }
        if (result.kind != Kind.TAKEN) return result
        // A copy taken as a whole keeps what this device knows about members and admins: a device that holds the
        // remover's copy does not take the removed member back from a later edit of an admin who never saw the removal.
        val kept = CircleHistory.join(result.group, stored)
        return if (sameCircle(kept, result.group)) result else Result(kept.copy(version = top + 1), Kind.MERGED)
    }

    /** The claim this device holds after [op] met [stored], as far as it still fits the members and admins of [on]. */
    private fun claimAfter(stored: Group, op: CircleOp, on: Group): AdminClaim? =
        CircleSuccessionCheck.resolve(stored.adminClaim, op.claim)
            ?.takeIf { !on.dissolved && it.claimantId in on.members && it.claimantId !in on.effectiveAdmins }

    /** Both sides changed something: the author's change applied to the stored copy. */
    private fun both(stored: Group, incoming: Group, op: CircleOp, top: Long): Result {
        val merged = apply(stored, op, incoming)
        return when {
            sameCircle(merged, incoming) ->
                if (sameCircle(stored, incoming) && top == stored.version) {
                    Result(stored, Kind.UNCHANGED)
                } else {
                    Result(incoming.copy(version = top), Kind.TAKEN)
                }
            sameCircle(merged, stored) -> Result(stored, Kind.UNCHANGED)
            else -> Result(merged.copy(version = top + 1), Kind.MERGED)
        }
    }

    /**
     * A full circle from a peer that does not know [Group.invited] (an older release, or the separate handover
     * messages) must not confirm a waiting member by leaving the field out: the stored marks are kept.
     */
    @Suppress("ComplexCondition")
    fun carryInvited(incoming: Group, stored: Group?): Group =
        if (stored == null || incoming.invited.isNotEmpty() || stored.invited.isEmpty() || incoming.dissolved) {
            incoming
        } else {
            incoming.copy(invited = stored.invited intersect incoming.members - incoming.effectiveAdmins)
        }

    private val HANDOVER_ORDER: Comparator<AdminHandover> =
        compareBy<AdminHandover> { it.initiatedAtMs }.thenBy { it.initiatedBy }.thenBy { it.targetMemberId }
}

/** What an invited member tells the admins about its membership (review B-08). */
@Serializable
enum class MembershipResponseStatus {
    /** The invitation waits for the member's guardian: list the member as invited, share nothing with it yet. */
    PENDING,

    /** The member joins (for a minor: after the guardian approved). */
    ACCEPTED,

    /** The member does not join, or leaves: drop it from the circle. */
    DECLINED,
}

/**
 * Member -> admins of a circle. Authenticated by the envelope (the author is the member itself), so nobody can
 * answer for another member. [sentAtMs] orders the answers of one member.
 */
@Serializable
data class MembershipResponse(
    val circleId: String,
    val status: MembershipResponseStatus,
    val circleVersion: Long,
    val sentAtMs: Long,
)

/** Admin side of [MembershipResponse]. */
object MembershipResponsePolicy {
    /**
     * The circle after the admin [adminId] took [memberId]'s answer into account, or `null` when nothing changes
     * (no authority, not a member, already in that state). An admin never leaves through an answer: it leaves by
     * its own membership update.
     */
    @Suppress("ReturnCount")
    fun apply(group: Group, adminId: String, memberId: String, status: MembershipResponseStatus): Group? {
        if (group.dissolved || !CircleAdminPolicy.hasAuthority(group, adminId)) return null
        if (memberId == adminId || memberId !in group.members || memberId in group.effectiveAdmins) return null
        return when (status) {
            MembershipResponseStatus.PENDING ->
                if (memberId in group.invited) null else group.copy(invited = group.invited + memberId, version = group.version + 1)
            MembershipResponseStatus.ACCEPTED ->
                if (memberId !in group.invited) null else group.copy(invited = group.invited - memberId, version = group.version + 1)
            MembershipResponseStatus.DECLINED -> CircleAdminPolicy.withoutMember(group, memberId)
        }
    }
}
