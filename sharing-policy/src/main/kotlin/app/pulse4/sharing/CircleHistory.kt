package app.pulse4.sharing

/**
 * The history of a circle (review B-03): how many times each identity was removed ([Group.removals]) and lost the
 * admin role ([Group.demotions]). With membership and the admin role it gives every identity two causal lengths
 * ([Group.causalLength], [Group.roleLength]): odd while it is a member (an admin), even after it was removed
 * (demoted), and growing with every change. Joining two copies keeps the longer length for every identity, so no
 * device loses what another one knows, and every order of joining gives the same members and admins.
 *
 * ### The counts (tenth audit, findings 5 and 32)
 *
 * A removal works only because it makes the length longer than the membership it ends. A count that stopped at a
 * cap would turn the removal of a member at the cap into nothing (the same count, and the member's odd length still
 * the longer one), and a count that went past what the wire takes made every device refuse the remover's update.
 * Both let an admin that wrote the cap next to its own name stay for good. So:
 *
 * 1. **One arithmetic.** Every length and every step is computed here ([length], [ended], [afterEnding]); the
 *    policies, the joins, [carry] and [wellFormed] use nothing else, so what one device computes another one takes.
 * 2. **The last count means "ended for good".** [MAX_COUNT] is held only by an identity that is no member (no
 *    admin): its length is the longest there is, so nothing can bring it back ([mayReturn]). A member or admin
 *    holds a smaller count, which leaves room for its removal or demotion. No copy is taken from the wire
 *    otherwise, and no policy adds or promotes such an identity.
 * 3. **Older data.** The cap used to be 1 000 000 and is far above that now, so a count a copy already holds
 *    (also one somebody inflated to the old cap) is still a valid one, and the member can be removed or demoted
 *    like any other.
 * 4. **Whose word a count is.** An admin's change is joined: the longer length wins, as the merge needs it. A copy
 *    that carries no change (an older release, both handover messages) and the result of a handover, whose sender
 *    is no admin yet, add nothing to the history but the step this device counts itself ([carryKnown]).
 */
@Suppress("TooManyFunctions") // one object on purpose: every count of a circle's history is made and checked here
object CircleHistory {
    /**
     * The largest count, and the count of a membership (a role) that ended for good. Twice the count still fits an
     * [Int] ([length]), and it is far above the cap of 1 000 000 that copies stored by earlier builds kept to.
     */
    const val MAX_COUNT: Int = (1 shl 30) - 1

    /**
     * The causal length of a membership (a role) that ended [count] times and is [present] now: odd while it lasts,
     * even after it ended. At [MAX_COUNT] it has ended for good, whatever a copy lists.
     */
    fun length(count: Int, present: Boolean): Int {
        val n = count.coerceIn(0, MAX_COUNT)
        return if (present && n < MAX_COUNT) 2 * n + 1 else 2 * n
    }

    /** [count] after the membership (the role) it counts ended once more; the last count stays. */
    fun ended(count: Int): Int = if (count >= MAX_COUNT) MAX_COUNT else maxOf(count, 0) + 1

    /** May an identity whose membership (role) ended [count] times get it again? Not after the last count. */
    fun mayReturn(count: Int): Boolean = count < MAX_COUNT

    /** [counts] after the memberships (the roles) of [ids] ended once more. */
    fun afterEnding(counts: Map<String, Int>, ids: Set<String>): Map<String, Int> =
        if (ids.isEmpty()) counts else counts + ids.associateWith { ended(counts[it] ?: 0) }

    /**
     * [a] with what [b] knows about members and admins: for every identity the longer causal length of its
     * membership and of its admin role wins. A removal or demotion that either copy knows of is applied, and nothing
     * [b] still lists after [a] removed or demoted it comes back. Members and admins come out the same in any order of
     * joining. What has no history is kept from [a] (the handover offer, the name, the invited mark of a member both
     * copies know in the same membership); a member that [b] knows in a later membership has [b]'s mark. A dissolved
     * copy wins.
     *
     * A join never leaves the circle without an admin: when concurrent changes took the role from every admin, the
     * admins of either copy that are still members keep it.
     */
    fun join(a: Group, b: Group): Group = when {
        a.id != b.id || a.dissolved -> a
        b.dissolved -> a.copy(
            members = emptySet(), admins = emptySet(), pendingAdminHandover = null, dissolved = true, invited = emptySet(), adminClaim = null,
        )
        else -> joinLive(a, b)
    }

    private fun joinLive(a: Group, b: Group): Group {
        val (members, removals) = joined(a, b, ofMembers = true)
        val (roles, demotions) = joined(a, b, ofMembers = false)
        // Never somebody whose role ended for good: such a circle is left to its members ([CircleSuccession]).
        val admins = (roles intersect members).ifEmpty {
            ((a.effectiveAdmins + b.effectiveAdmins) intersect members).filterTo(LinkedHashSet()) { mayReturn(demotions[it] ?: 0) }
        }
        val adminId = joinedAdminId(a.adminId, b.adminId, admins)
        // A circle written down the legacy way (adminId only) stays so while that is enough.
        val legacy = a.admins.isEmpty() && b.admins.isEmpty() && admins == setOf(adminId)
        val invited = members.filterTo(LinkedHashSet()) { id ->
            if (b.causalLength(id) > a.causalLength(id)) id in b.invited else id in a.invited
        } - admins
        return a.copy(
            members = members,
            admins = if (legacy) emptySet() else admins,
            adminId = adminId,
            invited = invited,
            pendingAdminHandover = a.pendingAdminHandover?.takeIf {
                it.initiatedBy in admins && it.targetMemberId in members && it.targetMemberId !in invited
            },
            removals = removals,
            demotions = demotions,
            adminClaim = a.adminClaim?.takeIf { it.claimantId in members && it.claimantId !in admins },
        )
    }

    /** The legacy admin id after a join: kept while its holder is an admin; two different ones: the smaller id. */
    private fun joinedAdminId(a: String, b: String, admins: Set<String>): String = when {
        a in admins && (b == a || b !in admins) -> a
        b in admins && a !in admins -> b
        a in admins -> minOf(a, b)
        else -> admins.minOrNull().orEmpty()
    }

    /**
     * Membership ([ofMembers] = true) or the admin role of every identity [a] or [b] knows: in the set while the
     * longer causal length is odd, and how many times it ended.
     */
    private fun joined(a: Group, b: Group, ofMembers: Boolean): Pair<Set<String>, Map<String, Int>> {
        val length = if (ofMembers) Group::causalLength else Group::roleLength
        val ids = if (ofMembers) {
            a.members + b.members + a.removals.keys + b.removals.keys
        } else {
            a.effectiveAdmins + b.effectiveAdmins + a.demotions.keys + b.demotions.keys
        }
        val set = LinkedHashSet<String>()
        val counts = LinkedHashMap<String, Int>()
        for (id in ids.sorted()) {
            val n = maxOf(length(a, id), length(b, id))
            if (n % 2 == 1) set += id
            if (n / 2 > 0) counts[id] = n / 2
        }
        return set to counts
    }

    /**
     * [incoming], a full copy that replaces [stored] as a whole and whose sender has a say in the history (a proven
     * admin that adds this device back, the newer copy a guardian's approval is cut down to), with the history
     * [stored] knows: for every identity the larger count stays, a member or admin [stored] lists and [incoming]
     * leaves out counts as removed or demoted once more, and one [incoming] lists after [stored] removed it counts as
     * added back, as taking by version always did.
     */
    fun carry(incoming: Group, stored: Group?): Group = carried(incoming, stored, sendersHistory = true)

    /**
     * [incoming], a full copy that says nothing about the history, with the history [stored] knows: a copy taken by
     * version from a release without changes or history, one of the handover messages, or the result of a handover
     * (its sender is no admin of [stored] yet). What [stored] lists and [incoming] leaves out counts as removed or
     * demoted once more, as in [carry]; the counts [incoming] carries are not taken.
     *
     * Tenth audit (5): they used to be, the larger of both. Such a copy is compared with what the receiver expects
     * without its history, so a member the circle was being handed to could write any count next to any name.
     */
    fun carryKnown(incoming: Group, stored: Group?): Group = carried(incoming, stored, sendersHistory = false)

    private fun carried(incoming: Group, stored: Group?, sendersHistory: Boolean): Group {
        if (stored == null || stored.id != incoming.id || incoming.dissolved) return incoming
        val none = emptyMap<String, Int>()
        return sealed(
            incoming.copy(
                removals = counted(stored.removals, if (sendersHistory) incoming.removals else none, stored.members - incoming.members),
                demotions = counted(
                    stored.demotions, if (sendersHistory) incoming.demotions else none, stored.effectiveAdmins - incoming.effectiveAdmins,
                ),
            ),
        )
    }

    private fun counted(known: Map<String, Int>, sent: Map<String, Int>, dropped: Set<String>): Map<String, Int> {
        val ids = known.keys + sent.keys + dropped
        if (ids.isEmpty()) return sent
        return ids.sorted().associateWith { id ->
            val k = known[id] ?: 0
            val s = sent[id] ?: 0
            // Tenth audit (32): the step is the same one as everywhere else; it used to be a bare `k + 1`.
            if (id in dropped && s <= k) ended(k) else maxOf(k, s)
        }.filterValues { it > 0 }
    }

    /**
     * [g] without what its counts rule out: a member whose membership ended for good and an admin whose role did
     * ([mayReturn]). A copy taken as a whole may still list one; the count this device knows is the longer word.
     */
    private fun sealed(g: Group): Group {
        val gone = g.members.filterTo(HashSet()) { !mayReturn(g.removals[it] ?: 0) }
        val lost = g.effectiveAdmins.filterTo(HashSet()) { it in gone || !mayReturn(g.demotions[it] ?: 0) }
        if (gone.isEmpty() && lost.isEmpty()) return g
        val members = g.members - gone
        val admins = g.effectiveAdmins - lost
        return g.copy(
            members = members,
            admins = if (lost.isEmpty()) g.admins else admins,
            adminId = if (g.adminId in admins) g.adminId else admins.minOrNull().orEmpty(),
            invited = g.invited intersect members,
            pendingAdminHandover = g.pendingAdminHandover?.takeIf {
                it.initiatedBy in admins && it.targetMemberId in members && mayReturn(g.demotions[it.targetMemberId] ?: 0)
            },
            adminClaim = g.adminClaim?.takeIf { it.claimantId in members },
        )
    }

    /** For every identity the larger of both counts. */
    fun maxCounts(a: Map<String, Int>, b: Map<String, Int>): Map<String, Int> =
        if (b.isEmpty()) a else (a.keys + b.keys).sorted().associateWith { maxOf(a[it] ?: 0, b[it] ?: 0) }

    /**
     * Equal in everything but the history and the succession claim. The handover messages are checked against the
     * copy the receiver computes itself; a sender that knows less history (or none, an older release) is not
     * refused for that, and neither is one whose copy holds another claim: a claim is what each device judged by
     * itself ([CircleSuccession]), so two honest copies differ in it.
     */
    fun sameExceptHistory(a: Group, b: Group): Boolean = withoutHistory(a) == withoutHistory(b)

    private fun withoutHistory(g: Group) = g.copy(removals = emptyMap(), demotions = emptyMap(), adminClaim = null)

    /**
     * The history as it may come from the wire: a bounded number of identities, each counted a bounded number of
     * times, and nobody a member or an admin whose count says that it ended for good ([mayReturn]). Every count a
     * device computes with [ended] from a copy that passes passes too, so an honest removal or demotion is never
     * refused here.
     */
    fun wellFormed(g: Group): Boolean =
        listOf(g.removals, g.demotions).all { m -> m.size <= MAX_IDS && m.all { (id, n) -> id.isNotBlank() && n in 1..MAX_COUNT } } &&
            g.members.all { mayReturn(g.removals[it] ?: 0) } && g.effectiveAdmins.all { mayReturn(g.demotions[it] ?: 0) }
}
