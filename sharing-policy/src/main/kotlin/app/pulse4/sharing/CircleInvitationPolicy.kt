package app.pulse4.sharing

/**
 * Rules for a circle that waits for an adult's word as an invitation (sixth audit, finding 2), as the eighth audit
 * (findings 1, 4 and 33) asks for them.
 *
 * An invitation is its sender's version of the circle, and the device may hold several to one circle id: nothing
 * can verify any of them, so the user sees who sent each and decides. While an invitation waits, the circle goes on:
 * - a copy from another member continues the invitation only when it is the same circle ([continues]). Whom the
 *   sender lists does not decide that: a sender that names the real admin as its co-admin used to get the real
 *   admin's circle merged into its own version, or dropped as an old copy of it;
 * - what an admin takes away, it takes away from every invitation whose sender names it an admin ([overruled]):
 *   a removed member, an admin that lost the role or left, the invited device itself. A removal used to be
 *   acknowledged and then lost when the invitation it reached was at a higher version;
 * - an invitation always belongs to somebody who is an admin of its copy ([inviter]).
 */
object CircleInvitationPolicy {
    /**
     * Does [sent], a copy of the circle from [author], continue the invitation [invited] that [owner] sent to [self]?
     *
     * - The owner's own copies do.
     * - An admin by the owner's word (the invited copy names [author] an admin): only while its copy still names the
     *   owner an admin, or when it ends the invitation (the circle is dissolved, [self] is no longer in it). A copy
     *   in which the owner has no say is the author's own version of the circle, shown as the author's invitation.
     * - A plain member of the invited copy speaks for itself: it leaves, claims the circle, or reports what it
     *   knows. When its copy names itself an admin, it continues the invitation only as the result of the handover
     *   the invited copy offers to it, or as a takeover ([takeover]: the update names the claim it is based on, and
     *   the device judges it by what it has seen itself); otherwise it is the author's own version as well.
     */
    @Suppress("LongParameterList")
    fun continues(invited: Group, owner: String, self: String, author: String, sent: Group, takeover: Boolean = false): Boolean =
        when {
            sent.id != invited.id || author !in invited.members -> false
            author == owner -> true
            CircleAdminPolicy.hasAuthority(invited, author) ->
                sent.dissolved || self !in sent.members || CircleAdminPolicy.hasAuthority(sent, owner)
            else -> !CircleAdminPolicy.hasAuthority(sent, author) || takeover || isOfferedHandover(invited, author, sent)
        }

    /** Is [sent] what the handover that [invited] offers to [author] leads to (with or without its initiator)? */
    private fun isOfferedHandover(invited: Group, author: String, sent: Group): Boolean {
        val offer = invited.pendingAdminHandover?.takeIf { it.targetMemberId == author } ?: return false
        return listOf(true, false).any { remove ->
            // The time is checked where the message is handled; here only the shape of the result matters.
            val result = CircleAdminPolicy.acceptHandover(invited, author, offer.initiatedAtMs, removeInitiator = remove)
            result != null && CircleHistory.sameExceptHistory(sent, result.copy(version = sent.version))
        }
    }

    /**
     * Who invites to the copy [g]: its [sender] while [g] still names it an admin, otherwise [author], whose change
     * led to [g] (the member that accepted a handover or took the circle over), otherwise the first admin that is
     * left. `null` when nobody who is a member administers [g]: then nobody invites any more.
     */
    fun inviter(g: Group, sender: String, author: String): String? =
        listOf(sender, author).firstOrNull { CircleAdminPolicy.hasAuthority(g, it) }
            ?: g.effectiveAdmins.filter { it in g.members }.minOrNull()

    /**
     * [invited], the copy of an invitation that [owner] sent to [self], after [author] sent or caused the copy [by]
     * of the same circle; `null` when that invitation is over.
     *
     * Only what [by] takes away is applied, and only on somebody's own word:
     * - [author] is an admin of [invited] (its sender names it one): every removal and every loss of the admin role
     *   that [by] knows of and [invited] does not ([CircleHistory.join], without what [by] would add);
     * - anybody may take itself away: a member that left by its own message is gone from [invited] too.
     *
     * The invitation is over when the circle is dissolved, [self] is no longer in it or [owner] no longer
     * administers it. A copy from an older release ([oldRelease]) keeps no history; when it leaves out [owner] or
     * [self], that counts as their removal, as it does for a stored circle ([CircleAdminPolicy.removalSupersedes]).
     */
    @Suppress("LongParameterList")
    fun overruled(invited: Group, owner: String, self: String, author: String, by: Group, oldRelease: Boolean = false): Group? {
        val admin = CircleAdminPolicy.hasAuthority(invited, author)
        val narrowed = when {
            invited.id != by.id || invited.dissolved -> null
            admin -> CircleConsentPolicy.narrowed(invited, CircleHistory.join(invited, by))
            leftByItself(invited, author, by) -> CircleConsentPolicy.narrowed(invited, CircleAdminPolicy.withoutMember(invited, author))
            else -> null
        } ?: return invited
        val dropped = admin && oldRelease && leavesOut(by, owner, self)
        return narrowed.takeUnless { dropped || isOver(it, owner, self) }
    }

    /** [author], a member of [invited], is gone from [by] by a removal that [invited] does not know of yet. */
    private fun leftByItself(invited: Group, author: String, by: Group): Boolean =
        author in invited.members && author !in by.members && by.causalLength(author) > invited.causalLength(author)

    /** [by] goes on without one of [ids]: it lists it neither as a member nor as an admin. */
    private fun leavesOut(by: Group, vararg ids: String): Boolean =
        !by.dissolved && ids.any { it !in by.members && it !in by.effectiveAdmins }

    /** Nothing is left of an invitation of [owner] to [self] in the copy [g]. */
    private fun isOver(g: Group, owner: String, self: String): Boolean =
        g.dissolved || self !in g.members || !CircleAdminPolicy.hasAuthority(g, owner)
}
