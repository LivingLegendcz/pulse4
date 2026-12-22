package app.pulse4.android.di

import app.pulse4.android.data.PendingRequestRow
import app.pulse4.sharing.AdminHandover
import app.pulse4.sharing.AgeState
import app.pulse4.sharing.CircleAdminPolicy
import app.pulse4.sharing.CircleMerge
import app.pulse4.sharing.Group
import app.pulse4.sharing.MembershipAction
import app.pulse4.sharing.MembershipPolicy
import app.pulse4.sync.CircleWire
import app.pulse4.sync.Kinds
import app.pulse4.sync.MessageBuilder
import app.pulse4.sync.Outcome
import app.pulse4.sync.RejectReason
import app.pulse4.sync.Wire
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Eighth audit, findings 1, 2 and 33: a circle changes while a minor's guardian decides.
 *
 * On a minor's phone a circle waits for the guardian twice: the first invitation, and later every change the
 * approval does not cover (a new admin, another name). The audit found that what the admins took away meanwhile
 * (a removed member, an admin that lost the role) was acknowledged and then lost: the approval stored the circle as
 * it was when the child asked, so the removed member was a member again and the former admin could still change the
 * circle on the child's phone. Whatever narrows a circle has to take effect at once, whoever sent it and whatever
 * else waits. Real Room devices, real Ed25519 identities and the production handlers.
 */
class CircleChangeWhileGuardianDecidesTest : ConsentWorld() {
    private val day = 24L * 60 * 60 * 1000

    private fun adult(name: String, seed: Int) = Party(name, seed).also { assertTrue(it.share.declareAge(AgeState.ADULT, now)) }

    private fun everyoneKnows(vararg parties: Party) = parties.forEach { p -> p.knows(*parties.filter { it !== p }.toTypedArray()) }

    private fun assertRefused(o: Outcome) = assertEquals(RejectReason.NOT_PERMITTED, assertIs<Outcome.Rejected>(o).reason)

    /** A membership update as this release sends it: the circle [g] and the change that led to it from [base]. */
    private fun changed(from: Party, to: Party, base: Group, g: Group, at: Long): Outcome {
        val payload = CircleWire.encode(g, CircleMerge.between(base, g))
        return to.receiver.receive(
            from.id, Wire.encode(MessageBuilder(from.id).build(to.id, Kinds.MEMBERSHIP_UPDATE, "group", g.id, g.version, payload, at)), at,
        )
    }

    /** The first invitation to [circle] arrives from [inviter]; the child asks its guardian, whose phone gets the request. */
    private fun invitedAndAsked(child: Party, guardian: Party, inviter: Party, circle: Group, at: Long) {
        assertIs<Outcome.Applied>(membership(inviter, child, circle, at))
        val invite = child.share.circleInvites().single()
        child.share.requestCircleMembership(invite.group, MembershipAction.JOIN, at + 1, inviterId = invite.fromId).getOrThrow()
        deliver(child, guardian, at + 2)
        assertEquals(1, guardian.share.pendingGuardianInboxNow().size)
    }

    /** The child asks about the change that waits for the guardian; the guardian's phone gets the request. */
    private fun askedAboutChange(child: Party, guardian: Party, circleId: String, at: Long) {
        val head = child.share.circleInvites().single { it.group.id == circleId }
        child.share.requestCircleMembership(head.group, MembershipAction.JOIN, at).getOrThrow()
        deliver(child, guardian, at + 1)
        assertEquals(1, guardian.share.pendingGuardianInboxNow().size)
    }

    /** The guardian approves what waits on its phone (requests made before the circle changed); the child gets the answers. */
    private fun guardianApproves(child: Party, guardian: Party, at: Long) {
        val waiting = guardian.share.pendingGuardianInboxNow()
        assertTrue(waiting.isNotEmpty(), "precondition: a request waits for the guardian")
        waiting.forEach { assertTrue(guardian.share.decideConsent(it.requestId, true, at).isSuccess) }
        deliver(guardian, child, at + 1)
    }

    /** [gone] is neither a member nor an admin of the child's circle, and no grant to the circle reaches it. */
    private fun assertOut(child: Party, circleId: String, gone: Party, vararg stay: Party) {
        val stored = assertNotNull(child.group(circleId), "the child is in the circle")
        assertTrue(child.id in stored.members && !stored.dissolved)
        assertFalse(gone.id in stored.members, "${gone.name} was removed and must not be a member")
        assertFalse(gone.id in stored.effectiveAdmins, "${gone.name} must not be listed as an admin")
        assertFalse(CircleAdminPolicy.hasAuthority(stored, gone.id))
        val toAll = grant(child, "probe", recipients = stay.mapTo(HashSet()) { it.id } + gone.id, groupId = circleId)
        assertEquals(stay.mapTo(HashSet()) { it.id }, MembershipPolicy.effectiveRecipients(toAll, stored))
    }

    /** Whatever [former] still sends as an "admin" changes nothing on the child's phone. */
    private fun assertNoSay(former: Party, child: Party, circleId: String, onceKnown: Group, at: Long) {
        val before = child.group(circleId)
        val parkedBefore = child.share.circleInvites().map { it.group }
        val others = onceKnown.members - former.id - child.id
        // its own version of the circle, far ahead, without the honest members
        val own = onceKnown.copy(
            members = onceKnown.members - others, admins = setOf(former.id), adminId = former.id, pendingAdminHandover = null,
            version = onceKnown.version + 5_000,
        )
        assertRefused(membership(former, child, own, at))
        assertRefused(changed(former, child, onceKnown, own, at + 1))
        // The handover messages must be exactly one step ahead of the copy they are checked against.
        val next = maxOf(before?.version ?: 0L, parkedBefore.maxOfOrNull { it.version } ?: 0L, onceKnown.version) + 1
        assertRefused(send(former, child, Kinds.ADMIN_HANDOVER_ACCEPT, own.copy(version = next), at + 2))
        val offer = onceKnown.copy(pendingAdminHandover = AdminHandover(child.id, former.id, at, at + day), version = next)
        assertRefused(send(former, child, Kinds.ADMIN_HANDOVER_REQUEST, offer, at + 3))
        assertEquals(before, child.group(circleId), "the stored circle is as it was")
        assertEquals(parkedBefore, child.share.circleInvites().map { it.group }, "and so is what waits for the guardian")
        assertTrue(child.db.pendingRequests().allNow().none { it.kind == "ADMIN_HANDOVER_REQUEST" })
    }

    // ------------------------------------------------------------------ finding 1: the first invitation waits

    @Test
    fun `a member removed while the guardian decides about the invitation is not in the circle the child joins`() {
        val child = Party("child", 1); val guardian = Party("guardian", 2); val admin = Party("admin", 3)
        val x = Party("x", 4); val m = Party("m", 5)
        link(child, guardian); child.knows(admin, x, m)
        val v1 = Group("c1", "Fotbal", admin.id, admin.id, setOf(admin.id, child.id, x.id, m.id), 1L, admins = setOf(admin.id, x.id))
        invitedAndAsked(child, guardian, admin, v1, now)

        // The admin removes X. The child's phone acknowledges the update, so the admin never sends it again.
        val v2 = CircleAdminPolicy.withoutMember(v1, x.id)
        assertIs<Outcome.Applied>(membership(admin, child, v2, now + 5))
        // The guardian approves what it was asked: the circle with X as a member and an admin.
        guardianApproves(child, guardian, now + 10)

        assertEquals(v2, child.group("c1"))
        assertOut(child, "c1", x, admin, m)
        assertTrue(child.share.circleInvites().isEmpty())
        assertNoSay(x, child, "c1", v1, now + 20)
        // and the admin's next update still applies
        val v3 = CircleAdminPolicy.withoutMember(v2, m.id)
        assertIs<Outcome.Applied>(membership(admin, child, v3, now + 30))
        assertEquals(v3, child.group("c1"))
    }

    @Test
    fun `the same between phones on this release - removed while the guardian decides, gone when the child joins`() {
        val admin = adult("admin", 3); val x = adult("x", 4); val m = adult("m", 5)
        val child = Party("child", 1); val guardian = Party("guardian", 2)
        link(child, guardian); everyoneKnows(admin, x, m, child)
        val circle = admin.share.newCircle("Fotbal", setOf(x.id, m.id))
        admin.share.saveAndBroadcastGroup(circle)
        settle(now, admin, x, m)
        admin.share.promoteCircleAdmin(circle.id, x.id).getOrThrow()
        settle(now + 1, admin, x, m)
        admin.share.addMemberToGroup(circle.id, child.id).getOrThrow()
        settle(now + 2, admin, x, m, child)
        val invite = child.share.circleInvites().single()
        child.share.requestCircleMembership(invite.group, MembershipAction.JOIN, now + 10, inviterId = invite.fromId).getOrThrow()
        deliver(child, guardian, now + 11)

        admin.share.removeMemberFromGroup(admin.group(circle.id)!!, x.id).getOrThrow()
        settle(now + 12, admin, x, m, child)
        guardianApproves(child, guardian, now + 20)
        settle(now + 22, admin, x, m, child)

        assertOut(child, circle.id, x, admin, m)
        assertEquals(admin.group(circle.id), child.group(circle.id))
        assertTrue(child.share.circleInvites().isEmpty())
        // X's own phone, changed to ignore its removal, sends the circle with itself back in it.
        val mine = child.group(circle.id)!!
        val back = mine.copy(members = mine.members + x.id, admins = mine.effectiveAdmins + x.id, version = mine.version + 1)
        assertRefused(changed(x, child, mine, back, now + 30))
        assertOut(child, circle.id, x, admin, m)
    }

    @Test
    fun `an admin that left while the guardian decided is no admin of the circle the child joins`() {
        val child = Party("child", 1); val guardian = Party("guardian", 2); val admin = Party("admin", 3)
        val x = Party("x", 4); val m = Party("m", 5)
        link(child, guardian); child.knows(admin, x, m)
        val v1 = Group("c1", "Fotbal", admin.id, admin.id, setOf(admin.id, child.id, x.id, m.id), 1L, admins = setOf(admin.id, x.id))
        invitedAndAsked(child, guardian, admin, v1, now)

        // X leaves by its own update. Nobody else sends this change: the other admin just takes it.
        val v2 = CircleAdminPolicy.leaveCircle(v1, x.id)!!
        assertIs<Outcome.Applied>(membership(x, child, v2, now + 5))
        assertEquals(v2, child.share.circleInvites().single().group, "the invitation that waits is the circle without X")
        guardianApproves(child, guardian, now + 10)

        assertEquals(v2, child.group("c1"))
        assertOut(child, "c1", x, admin, m)
        assertNoSay(x, child, "c1", v1, now + 20)
    }

    @Test
    fun `the same between phones on this release - an admin left while the guardian decided`() {
        val admin = adult("admin", 3); val x = adult("x", 4); val m = adult("m", 5)
        val child = Party("child", 1); val guardian = Party("guardian", 2)
        link(child, guardian); everyoneKnows(admin, x, m, child)
        val circle = admin.share.newCircle("Fotbal", setOf(x.id, m.id))
        admin.share.saveAndBroadcastGroup(circle)
        settle(now, admin, x, m)
        admin.share.promoteCircleAdmin(circle.id, x.id).getOrThrow()
        admin.share.addMemberToGroup(circle.id, child.id).getOrThrow()
        settle(now + 2, admin, x, m, child)
        val invite = child.share.circleInvites().single()
        child.share.requestCircleMembership(invite.group, MembershipAction.JOIN, now + 10, inviterId = invite.fromId).getOrThrow()
        deliver(child, guardian, now + 11)

        // X leaves; its update reaches the child, but the other admin's phone is off for now.
        x.share.leaveCircle(circle.id).getOrThrow()
        assertTrue(deliver(x, child, now + 12).isNotEmpty())
        guardianApproves(child, guardian, now + 20)

        assertOut(child, circle.id, x, admin, m)
        val mine = child.group(circle.id)!!
        val back = mine.copy(members = mine.members + x.id, admins = mine.effectiveAdmins + x.id, version = mine.version + 1)
        assertRefused(changed(x, child, mine, back, now + 30))
        assertOut(child, circle.id, x, admin, m)
        // once the admin's phone is back, everybody has the same circle
        settle(now + 40, admin, x, m, child)
        assertEquals(admin.group(circle.id), child.group(circle.id))
    }

    @Test
    fun `a member that left while the guardian decided is not in the circle the child joins`() {
        val admin = adult("admin", 3); val x = adult("x", 4); val m = adult("m", 5)
        val child = Party("child", 1); val guardian = Party("guardian", 2)
        link(child, guardian); everyoneKnows(admin, x, m, child)
        val circle = admin.share.newCircle("Fotbal", setOf(x.id, m.id))
        admin.share.saveAndBroadcastGroup(circle)
        settle(now, admin, x, m)
        admin.share.addMemberToGroup(circle.id, child.id).getOrThrow()
        settle(now + 2, admin, x, m, child)
        val invite = child.share.circleInvites().single()
        child.share.requestCircleMembership(invite.group, MembershipAction.JOIN, now + 10, inviterId = invite.fromId).getOrThrow()
        deliver(child, guardian, now + 11)

        // A plain member leaves by its own message (review B-08); the admin's phone is off for now.
        x.share.leaveCircle(circle.id).getOrThrow()
        assertTrue(deliver(x, child, now + 12).isNotEmpty())
        guardianApproves(child, guardian, now + 20)

        assertOut(child, circle.id, x, admin, m)
        assertEquals(admin.id, child.group(circle.id)!!.effectiveAdmins.single())
    }

    @Test
    fun `an admin that gave the role up while the guardian decided has no say in the circle the child joins`() {
        val child = Party("child", 1); val guardian = Party("guardian", 2); val admin = Party("admin", 3)
        val x = Party("x", 4); val m = Party("m", 5)
        link(child, guardian); child.knows(admin, x, m)
        val v1 = Group("c1", "Fotbal", admin.id, admin.id, setOf(admin.id, child.id, x.id, m.id), 1L, admins = setOf(admin.id, x.id))
        invitedAndAsked(child, guardian, admin, v1, now)

        // X gives the admin role up by its own update and stays a member.
        val v2 = CircleAdminPolicy.demoteAdmin(v1, x.id, x.id)!!
        assertIs<Outcome.Applied>(membership(x, child, v2, now + 5))
        guardianApproves(child, guardian, now + 10)

        val stored = child.group("c1")!!
        assertEquals(setOf(admin.id), stored.effectiveAdmins)
        assertTrue(x.id in stored.members, "X is still a member")
        assertNoSay(x, child, "c1", v1, now + 20)
    }

    @Test
    fun `an update that would make the invited child an admin still takes away whom it removed`() {
        val child = Party("child", 1); val guardian = Party("guardian", 2); val admin = Party("admin", 3)
        val x = Party("x", 4); val m = Party("m", 5)
        link(child, guardian); child.knows(admin, x, m)
        val v1 = Group("c1", "Fotbal", admin.id, admin.id, setOf(admin.id, child.id, x.id, m.id), 1L, admins = setOf(admin.id, x.id))
        invitedAndAsked(child, guardian, admin, v1, now)

        // One update removes X and names the child, who has not even joined, as an admin. A child never becomes an
        // admin by an invitation, so that part is not taken; the removal is.
        val v2 = CircleAdminPolicy.withoutMember(v1, x.id).let { it.copy(admins = it.effectiveAdmins + child.id) }
        assertIs<Outcome.Applied>(membership(admin, child, v2, now + 5))
        val waiting = child.share.circleInvites().single().group
        assertFalse(x.id in waiting.members || x.id in waiting.effectiveAdmins, "X is gone from the invitation that waits")
        assertFalse(child.id in waiting.effectiveAdmins, "the invitation still does not make the child an admin")
        guardianApproves(child, guardian, now + 10)

        assertOut(child, "c1", x, admin, m)
        assertFalse(child.id in child.group("c1")!!.effectiveAdmins)
        assertNoSay(x, child, "c1", v1, now + 20)

        // The admin's next update still names the child as an admin. The child is a member now, so the role waits
        // for the guardian like any other new admin, and what the update removes applies at once.
        val v3 = CircleAdminPolicy.withoutMember(v2, m.id)
        assertIs<Outcome.Applied>(membership(admin, child, v3, now + 30))
        assertFalse(child.id in child.group("c1")!!.effectiveAdmins, "no admin role without the guardian")
        assertFalse(m.id in child.group("c1")!!.members)
        assertEquals(setOf(admin.id), child.group("c1")!!.effectiveAdmins)
        assertEquals(v3, child.share.circleInvites().single().group, "the role waits with the newest copy")
    }

    @Test
    fun `an invitation ends when its only admin hands the circle to the invited child and leaves`() {
        val child = Party("child", 1); val guardian = Party("guardian", 2); val admin = Party("admin", 3)
        link(child, guardian); child.knows(admin)
        val v1 = Group("c1", "Fotbal", admin.id, admin.id, setOf(admin.id, child.id), 1L)
        invitedAndAsked(child, guardian, admin, v1, now)

        // The admin erases its data: the circle goes to the only other member, the child that has not joined.
        val v2 = CircleAdminPolicy.leaveWithSuccessor(v1, admin.id, child.id)!!
        assertEquals(setOf(child.id), v2.effectiveAdmins)
        assertIs<Outcome.Applied>(membership(admin, child, v2, now + 5))
        assertTrue(child.share.circleInvites().isEmpty(), "nobody invites any more")
        assertNull(child.group("c1"))

        // The guardian's answer to the request made before comes late: it brings nothing back.
        guardianApproves(child, guardian, now + 10)
        assertNull(child.group("c1"), "the child is not in the circle of an admin that left")
        assertTrue(child.share.circleInvites().isEmpty())
        assertFalse(child.share.consent.isMembershipAllowed(child.id, "c1", now + 20))
        // Whatever the former admin sends as the handover it once could offer is refused.
        val offer = v1.copy(pendingAdminHandover = AdminHandover(child.id, admin.id, now + 20, now + 20 + day), version = 2L)
        assertRefused(send(admin, child, Kinds.ADMIN_HANDOVER_REQUEST, offer, now + 21))
        assertRefused(send(admin, child, Kinds.ADMIN_HANDOVER_ACCEPT, v2.copy(version = 3L), now + 22))
        assertNull(child.group("c1"))
    }

    @Test
    fun `an invitation parked by an older version of the app follows the circle too`() {
        val child = Party("child", 1); val guardian = Party("guardian", 2); val admin = Party("admin", 3)
        val x = Party("x", 4); val m = Party("m", 5)
        link(child, guardian); child.knows(admin, x, m)
        val v1 = Group("c1", "Fotbal", admin.id, admin.id, setOf(admin.id, child.id, x.id, m.id), 1L, admins = setOf(admin.id, x.id))
        // As 0.2.x parked it: the payload of the update as it came, nothing recorded next to the circle.
        child.db.pendingRequests().upsert(
            PendingRequestRow(
                id = "circle-invite-c1", kind = "CIRCLE_INVITE", fromId = admin.id, toId = child.id, status = "PENDING",
                createdAtMs = now, json = Wire.json.encodeToString(Group.serializer(), v1),
            ),
        )
        val invite = child.share.circleInvites().single()
        child.share.requestCircleMembership(invite.group, MembershipAction.JOIN, now + 1, inviterId = invite.fromId).getOrThrow()
        deliver(child, guardian, now + 2)

        val v2 = CircleAdminPolicy.leaveCircle(v1, x.id)!!
        assertIs<Outcome.Applied>(membership(x, child, v2, now + 5))
        val v3 = CircleAdminPolicy.leaveCircle(v2, m.id)!!
        assertIs<Outcome.Applied>(changed(m, child, v2, v3, now + 6))
        guardianApproves(child, guardian, now + 10)

        assertEquals(v3, child.group("c1"))
        assertOut(child, "c1", x, admin)
        assertFalse(m.id in child.group("c1")!!.members)
        assertNoSay(x, child, "c1", v1, now + 20)
    }

    @Test
    fun `a removal that came with a new admin is applied although the approval no longer covers the circle`() {
        val child = Party("child", 1); val guardian = Party("guardian", 2); val admin = Party("admin", 3)
        val x = Party("x", 4); val m = Party("m", 5)
        link(child, guardian); child.knows(admin, x, m)
        val v1 = Group("c1", "Fotbal", admin.id, admin.id, setOf(admin.id, child.id, x.id, m.id), 1L, admins = setOf(admin.id, x.id))
        invitedAndAsked(child, guardian, admin, v1, now)

        val v2 = CircleAdminPolicy.withoutMember(v1, x.id)
        assertIs<Outcome.Applied>(membership(admin, child, v2, now + 5))
        val v3 = CircleAdminPolicy.promoteAdmin(v2, admin.id, m.id)!!
        assertIs<Outcome.Applied>(membership(admin, child, v3, now + 6))
        guardianApproves(child, guardian, now + 10)

        // The guardian was not shown M as an admin: the child joins the circle it approved, without X, and M waits.
        assertOut(child, "c1", x, admin, m)
        assertEquals(setOf(admin.id), child.group("c1")!!.effectiveAdmins)
        assertEquals(v3, child.share.circleInvites().single().group)
        assertNoSay(x, child, "c1", v1, now + 20)
    }

    @Test
    fun `an admin that handed the circle over and left while the guardian decided is gone when the child joins`() {
        val child = Party("child", 1); val guardian = Party("guardian", 2); val admin = Party("admin", 3)
        val x = Party("x", 4); val m = Party("m", 5)
        link(child, guardian); child.knows(admin, x, m)
        val v1 = Group("c1", "Fotbal", x.id, x.id, setOf(admin.id, child.id, x.id, m.id), 1L, admins = setOf(admin.id, x.id))
        invitedAndAsked(child, guardian, admin, v1, now)

        // X offers its role to M and leaves when M takes it.
        val v2 = CircleAdminPolicy.initiateHandover(v1, x.id, m.id, now + 3)!!
        assertIs<Outcome.Applied>(membership(x, child, v2, now + 3))
        val v3 = CircleAdminPolicy.acceptHandover(v2, m.id, now + 4, removeInitiator = true)!!
        assertIs<Outcome.Applied>(membership(m, child, v3, now + 4))
        send(m, child, Kinds.ADMIN_HANDOVER_ACCEPT, v3, now + 4)
        guardianApproves(child, guardian, now + 10)

        // M is an admin the guardian was not shown: it waits. X is gone at once.
        assertOut(child, "c1", x, admin, m)
        assertEquals(setOf(admin.id), child.group("c1")!!.effectiveAdmins)
        assertNoSay(x, child, "c1", v1, now + 20)
    }

    // ------------------------------------------------------------------ finding 2: a change of a stored circle waits

    /** The child is an approved member of c1 with the admins [admin] and [x]; returns the approved copy. */
    private fun joinedWithTwoAdmins(child: Party, guardian: Party, admin: Party, x: Party, vararg others: Party): Group {
        val v1 = Group(
            "c1", "Fotbal", admin.id, admin.id, others.mapTo(HashSet()) { it.id } + admin.id + x.id + child.id, 1L,
            admins = setOf(admin.id, x.id),
        )
        assertIs<Outcome.Applied>(membership(admin, child, v1, now))
        val invite = child.share.circleInvites().single()
        child.share.requestCircleMembership(invite.group, MembershipAction.JOIN, now + 1, inviterId = admin.id).getOrThrow()
        approveAll(child, guardian, now + 2)
        assertEquals(v1, child.group("c1"))
        return v1
    }

    @Test
    fun `a member removed while the guardian decides about a new admin does not come back with the approval`() {
        val child = Party("child", 1); val guardian = Party("guardian", 2); val admin = Party("admin", 3)
        val x = Party("x", 4); val y = Party("y", 5); val m = Party("m", 6)
        link(child, guardian); child.knows(admin, x, y, m)
        val v1 = joinedWithTwoAdmins(child, guardian, admin, x, y, m)
        requestApproval(child, grant(child, "gc", recipients = setOf(admin.id, x.id, y.id, m.id), groupId = "c1"))
        approveAll(child, guardian, now + 5)

        // A new admin: the guardian has not seen Y, the change waits and the child asks.
        val v2 = CircleAdminPolicy.promoteAdmin(v1, admin.id, y.id)!!
        assertIs<Outcome.Applied>(membership(admin, child, v2, now + 10))
        askedAboutChange(child, guardian, "c1", now + 11)
        // Meanwhile the admin removes X; the removal is applied to the stored circle and acknowledged.
        val v3 = CircleAdminPolicy.withoutMember(v2, x.id)
        assertIs<Outcome.Applied>(membership(admin, child, v3, now + 15))
        assertFalse(x.id in child.group("c1")!!.members)
        assertFalse(x.id in child.share.grants().single { it.id == "gc" }.recipients, "the child's sharing with X ended with the removal")

        // The guardian approves the circle as it was asked about: with X in it.
        guardianApproves(child, guardian, now + 20)
        assertEquals(v3, child.group("c1"))
        assertOut(child, "c1", x, admin, y, m)
        assertTrue(child.share.circleInvites().isEmpty())
        assertNoSay(x, child, "c1", v1, now + 30)
        // A grant the child makes or widens later does not reach X either.
        assertFalse(x.id in MembershipPolicy.effectiveRecipients(child.share.grants().single { it.id == "gc" }, child.group("c1")))
    }

    @Test
    fun `the same between phones on this release - removed while a new admin waited for the guardian`() {
        val admin = adult("admin", 3); val x = adult("x", 4); val y = adult("y", 5); val m = adult("m", 6)
        val child = Party("child", 1); val guardian = Party("guardian", 2)
        link(child, guardian); everyoneKnows(admin, x, y, m, child)
        val circle = admin.share.newCircle("Fotbal", setOf(x.id, y.id, m.id))
        admin.share.saveAndBroadcastGroup(circle)
        settle(now, admin, x, y, m)
        admin.share.promoteCircleAdmin(circle.id, x.id).getOrThrow()
        admin.share.addMemberToGroup(circle.id, child.id).getOrThrow()
        settle(now + 2, admin, x, y, m, child)
        val invite = child.share.circleInvites().single()
        child.share.requestCircleMembership(invite.group, MembershipAction.JOIN, now + 3, inviterId = invite.fromId).getOrThrow()
        approveAll(child, guardian, now + 4)
        settle(now + 8, admin, x, y, m, child)
        assertEquals(admin.group(circle.id), child.group(circle.id), "precondition: the child joined")

        admin.share.promoteCircleAdmin(circle.id, y.id).getOrThrow()
        settle(now + 10, admin, x, y, m, child)
        askedAboutChange(child, guardian, circle.id, now + 20)
        admin.share.removeMemberFromGroup(admin.group(circle.id)!!, x.id).getOrThrow()
        settle(now + 25, admin, x, y, m, child)
        assertFalse(x.id in child.group(circle.id)!!.members, "the removal is applied before the guardian answers")

        guardianApproves(child, guardian, now + 30)
        settle(now + 35, admin, x, y, m, child)
        assertOut(child, circle.id, x, admin, y, m)
        assertEquals(admin.group(circle.id), child.group(circle.id))
        val mine = child.group(circle.id)!!
        val back = mine.copy(members = mine.members + x.id, admins = mine.effectiveAdmins + x.id, version = mine.version + 1)
        assertRefused(changed(x, child, mine, back, now + 40))
        assertOut(child, circle.id, x, admin, y, m)
    }

    @Test
    fun `a member removed while the guardian decided stays out when the circle moved beyond the approval`() {
        val child = Party("child", 1); val guardian = Party("guardian", 2); val admin = Party("admin", 3)
        val x = Party("x", 4); val y = Party("y", 5); val m = Party("m", 6)
        link(child, guardian); child.knows(admin, x, y, m)
        val v1 = joinedWithTwoAdmins(child, guardian, admin, x, y, m)

        val v2 = CircleAdminPolicy.promoteAdmin(v1, admin.id, y.id)!!
        assertIs<Outcome.Applied>(membership(admin, child, v2, now + 10))
        askedAboutChange(child, guardian, "c1", now + 11)
        // X is removed, and the circle gets another name, which the guardian was not asked about.
        val v3 = CircleAdminPolicy.withoutMember(v2, x.id).copy(name = "Fotbal U12")
        assertIs<Outcome.Applied>(membership(admin, child, v3, now + 15))

        guardianApproves(child, guardian, now + 20)
        val stored = child.group("c1")!!
        assertEquals("Fotbal", stored.name, "the name the guardian approved")
        assertEquals(setOf(admin.id, y.id), stored.effectiveAdmins, "the new admin is approved")
        assertOut(child, "c1", x, admin, y, m)
        assertEquals(v3, child.share.circleInvites().single().group, "the new name still waits")
        assertNoSay(x, child, "c1", v1, now + 30)
    }

    @Test
    fun `the approval of an older request neither brings back a removed member nor drops one that joined meanwhile`() {
        val child = Party("child", 1); val guardian = Party("guardian", 2); val admin = Party("admin", 3)
        val x = Party("x", 4); val y = Party("y", 5); val z = Party("z", 6); val n = Party("n", 7)
        link(child, guardian); child.knows(admin, x, y, z, n)
        val v1 = joinedWithTwoAdmins(child, guardian, admin, x, y, z)
        requestApproval(child, grant(child, "gc", recipients = setOf(admin.id, x.id, y.id, z.id), groupId = "c1"))
        approveAll(child, guardian, now + 5)

        val v2 = CircleAdminPolicy.promoteAdmin(v1, admin.id, y.id)!!
        assertIs<Outcome.Applied>(membership(admin, child, v2, now + 10))
        askedAboutChange(child, guardian, "c1", now + 11)
        // The admin takes Y's role back (nothing waits any more), removes X and adds N: all covered by the first approval.
        val v3 = CircleAdminPolicy.demoteAdmin(v2, admin.id, y.id)!!
        assertIs<Outcome.Applied>(membership(admin, child, v3, now + 12))
        val v4 = CircleAdminPolicy.withoutMember(v3, x.id)
        assertIs<Outcome.Applied>(membership(admin, child, v4, now + 13))
        val v5 = CircleAdminPolicy.addMember(v4, admin.id, n.id)!!
        assertIs<Outcome.Applied>(membership(admin, child, v5, now + 14))
        assertEquals(v5, child.group("c1"))
        // Then another admin the guardian has not seen.
        val v6 = CircleAdminPolicy.promoteAdmin(v5, admin.id, z.id)!!
        assertIs<Outcome.Applied>(membership(admin, child, v6, now + 15))

        // The guardian answers the request about Y only now.
        guardianApproves(child, guardian, now + 20)
        val stored = child.group("c1")!!
        assertOut(child, "c1", x, admin, y, z, n)
        assertTrue(n.id in stored.members, "a member that joined under the old approval is not dropped by the new one")
        assertEquals(setOf(admin.id), stored.effectiveAdmins)
        assertEquals(v6, child.share.circleInvites().single().group, "Z still waits for the guardian")
        assertNoSay(x, child, "c1", v1, now + 30)
    }

    // ------------------------------------------------------------------ finding 33: an admin loses the role

    @Test
    fun `an admin demoted while a new admin waits for the guardian has no say on the child's phone`() {
        val child = Party("child", 1); val guardian = Party("guardian", 2); val admin = Party("admin", 3)
        val x = Party("x", 4); val y = Party("y", 5); val m = Party("m", 6)
        link(child, guardian); child.knows(admin, x, y, m)
        val v1 = joinedWithTwoAdmins(child, guardian, admin, x, y, m)
        requestApproval(child, grant(child, "gc", recipients = setOf(admin.id, x.id, y.id, m.id), groupId = "c1"))
        approveAll(child, guardian, now + 5)

        // The honest admin promotes Y (the guardian has not seen Y: the change waits) and demotes X.
        val v2 = CircleAdminPolicy.promoteAdmin(v1, admin.id, y.id)!!
        assertIs<Outcome.Applied>(membership(admin, child, v2, now + 10))
        val v3 = CircleAdminPolicy.demoteAdmin(v2, admin.id, x.id)!!
        assertIs<Outcome.Applied>(membership(admin, child, v3, now + 11))

        val stored = child.group("c1")!!
        assertEquals(setOf(admin.id), stored.effectiveAdmins, "the demotion is applied at once; Y waits for the guardian")
        assertTrue(x.id in stored.members)
        assertEquals(v3, child.share.circleInvites().single().group)

        // X, still a member, sends its own updates built on the copy in which it was an admin.
        assertNoSay(x, child, "c1", v1, now + 20)
        val shrunk = CircleAdminPolicy.withoutMember(v1, m.id)
        assertRefused(membership(x, child, shrunk, now + 25))
        assertRefused(changed(x, child, v1, shrunk, now + 26))
        assertTrue(m.id in child.group("c1")!!.members)
        assertTrue(m.id in child.share.grants().single { it.id == "gc" }.recipients, "the child's sharing was not narrowed by X")

        // The honest admin's next update is not stale, and the guardian's approval of Y stores the circle as it is.
        val v4 = CircleAdminPolicy.withoutMember(v3, m.id)
        assertIs<Outcome.Applied>(membership(admin, child, v4, now + 30))
        askedAboutChange(child, guardian, "c1", now + 31)
        guardianApproves(child, guardian, now + 35)
        assertEquals(v4, child.group("c1"))
        assertEquals(setOf(admin.id, y.id), child.group("c1")!!.effectiveAdmins)
        assertNoSay(x, child, "c1", v1, now + 40)
    }

    @Test
    fun `an admin that gave the role up while a new admin waits for the guardian has no say on the child's phone`() {
        val child = Party("child", 1); val guardian = Party("guardian", 2); val admin = Party("admin", 3)
        val x = Party("x", 4); val y = Party("y", 5); val m = Party("m", 6)
        link(child, guardian); child.knows(admin, x, y, m)
        val v1 = joinedWithTwoAdmins(child, guardian, admin, x, y, m)

        val v2 = CircleAdminPolicy.promoteAdmin(v1, admin.id, y.id)!!
        assertIs<Outcome.Applied>(membership(admin, child, v2, now + 10))
        // X gives the role up by its own update; nobody else sends this change.
        val v3 = CircleAdminPolicy.demoteAdmin(v2, x.id, x.id)!!
        assertIs<Outcome.Applied>(membership(x, child, v3, now + 11))

        assertEquals(setOf(admin.id), child.group("c1")!!.effectiveAdmins)
        assertEquals(v3, child.share.circleInvites().single().group)
        assertNoSay(x, child, "c1", v1, now + 20)
        askedAboutChange(child, guardian, "c1", now + 30)
        guardianApproves(child, guardian, now + 35)
        assertEquals(v3, child.group("c1"))
        assertNoSay(x, child, "c1", v1, now + 40)
    }

    @Test
    fun `a member that left by its own message while a new admin waits for the guardian is gone at once`() {
        val child = Party("child", 1); val guardian = Party("guardian", 2); val admin = Party("admin", 3)
        val x = Party("x", 4); val y = Party("y", 5); val m = Party("m", 6)
        link(child, guardian); child.knows(admin, x, y, m)
        val v1 = joinedWithTwoAdmins(child, guardian, admin, x, y, m)
        requestApproval(child, grant(child, "gc", recipients = setOf(admin.id, x.id, y.id, m.id), groupId = "c1"))
        approveAll(child, guardian, now + 5)

        val v2 = CircleAdminPolicy.promoteAdmin(v1, admin.id, y.id)!!
        assertIs<Outcome.Applied>(membership(admin, child, v2, now + 10))
        askedAboutChange(child, guardian, "c1", now + 11)
        // M, a plain member, leaves by its own message (review B-08).
        val v3 = CircleAdminPolicy.leaveCircle(v2, m.id)!!
        assertIs<Outcome.Applied>(changed(m, child, v2, v3, now + 15))
        assertFalse(m.id in child.group("c1")!!.members, "gone before the guardian answers")
        assertFalse(m.id in child.share.grants().single { it.id == "gc" }.recipients)

        guardianApproves(child, guardian, now + 20)
        assertEquals(v3, child.group("c1"))
        assertOut(child, "c1", m, admin, x, y)
        // M's phone, changed to ignore that it left, sends the circle with itself back in it.
        val back = v3.copy(members = v3.members + m.id, version = v3.version + 1)
        assertRefused(changed(m, child, v3, back, now + 30))
        assertRefused(membership(m, child, back, now + 31))
        assertOut(child, "c1", m, admin, x, y)
    }

    @Test
    fun `the same between phones on this release - demoted while a new admin waited for the guardian`() {
        val admin = adult("admin", 3); val x = adult("x", 4); val y = adult("y", 5); val m = adult("m", 6)
        val child = Party("child", 1); val guardian = Party("guardian", 2)
        link(child, guardian); everyoneKnows(admin, x, y, m, child)
        val circle = admin.share.newCircle("Fotbal", setOf(x.id, y.id, m.id))
        admin.share.saveAndBroadcastGroup(circle)
        settle(now, admin, x, y, m)
        admin.share.promoteCircleAdmin(circle.id, x.id).getOrThrow()
        admin.share.addMemberToGroup(circle.id, child.id).getOrThrow()
        settle(now + 2, admin, x, y, m, child)
        val invite = child.share.circleInvites().single()
        child.share.requestCircleMembership(invite.group, MembershipAction.JOIN, now + 3, inviterId = invite.fromId).getOrThrow()
        approveAll(child, guardian, now + 4)
        settle(now + 8, admin, x, y, m, child)
        val known = x.group(circle.id)!!
        assertTrue(CircleAdminPolicy.hasAuthority(child.group(circle.id)!!, x.id), "precondition: X is an admin on the child's phone")

        admin.share.promoteCircleAdmin(circle.id, y.id).getOrThrow()
        admin.share.demoteCircleAdmin(circle.id, x.id).getOrThrow()
        // X's phone is off (or ignores its demotion); the child's phone gets both changes.
        settle(now + 10, admin, y, m, child)
        assertEquals(setOf(admin.id), child.group(circle.id)!!.effectiveAdmins)

        val shrunk = CircleAdminPolicy.withoutMember(known, m.id).let { it.copy(version = it.version + 900) }
        assertRefused(changed(x, child, known, shrunk, now + 20))
        assertRefused(membership(x, child, shrunk, now + 21))
        assertTrue(m.id in child.group(circle.id)!!.members)
        // the honest admin still gets through
        admin.share.removeMemberFromGroup(admin.group(circle.id)!!, m.id).getOrThrow()
        settle(now + 30, admin, y, child)
        assertFalse(m.id in child.group(circle.id)!!.members)
    }

    @Test
    fun `an admin demoted while the guardian decides about the invitation is no admin of the circle the child joins`() {
        val child = Party("child", 1); val guardian = Party("guardian", 2); val admin = Party("admin", 3)
        val x = Party("x", 4); val m = Party("m", 5)
        link(child, guardian); child.knows(admin, x, m)
        val v1 = Group("c1", "Fotbal", admin.id, admin.id, setOf(admin.id, child.id, x.id, m.id), 1L, admins = setOf(admin.id, x.id))
        invitedAndAsked(child, guardian, admin, v1, now)

        val v2 = CircleAdminPolicy.demoteAdmin(v1, admin.id, x.id)!!
        assertIs<Outcome.Applied>(membership(admin, child, v2, now + 5))
        // before the guardian answers, X cannot change the invitation that waits either
        assertNoSay(x, child, "c1", v1, now + 6)
        guardianApproves(child, guardian, now + 10)

        assertEquals(v2, child.group("c1"))
        assertEquals(setOf(admin.id), child.group("c1")!!.effectiveAdmins)
        assertNoSay(x, child, "c1", v1, now + 20)
    }
}
