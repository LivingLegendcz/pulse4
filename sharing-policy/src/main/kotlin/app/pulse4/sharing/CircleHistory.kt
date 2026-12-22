package app.pulse4.sharing

private const val MAX_COUNT = 1_000_000

/**
 * The history of a circle (review B-03): how many times each identity was removed ([Group.removals]) and lost the
 * admin role ([Group.demotions]). With membership and the admin role it gives every identity two causal lengths
 * ([Group.causalLength], [Group.roleLength]): odd while it is a member (an admin), even after it was removed
 * (demoted), and growing with every change. Joining two copies keeps the longer length for every identity, so no
 * device loses what another one knows, and every order of joining gives the same members and admins.
 */
object CircleHistory {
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
        val admins = (roles intersect members).ifEmpty { (a.effectiveAdmins + b.effectiveAdmins) intersect members }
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
     * [incoming], a full copy taken by version (from a release without changes or history, or one of the handover
     * messages), with the history [stored] knows: a member or admin [stored] lists and [incoming] leaves out counts
     * as removed or demoted once more, and one [incoming] lists after [stored] removed it counts as added back, as
     * taking by version always did.
     */
    fun carry(incoming: Group, stored: Group?): Group {
        if (stored == null || stored.id != incoming.id || incoming.dissolved) return incoming
        return incoming.copy(
            removals = carried(stored.removals, incoming.removals, stored.members - incoming.members),
            demotions = carried(stored.demotions, incoming.demotions, stored.effectiveAdmins - incoming.effectiveAdmins),
        )
    }

    private fun carried(known: Map<String, Int>, sent: Map<String, Int>, dropped: Set<String>): Map<String, Int> {
        val ids = known.keys + sent.keys + dropped
        if (ids.isEmpty()) return sent
        return ids.sorted().associateWith { id ->
            val k = known[id] ?: 0
            val s = sent[id] ?: 0
            if (id in dropped && s <= k) k + 1 else maxOf(k, s)
        }.filterValues { it > 0 }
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

    /** The history as it may come from the wire: a bounded number of identities, each counted a bounded number of times. */
    fun wellFormed(g: Group): Boolean =
        listOf(g.removals, g.demotions).all { m -> m.size <= MAX_IDS && m.all { (id, n) -> id.isNotBlank() && n in 1..MAX_COUNT } }
}
