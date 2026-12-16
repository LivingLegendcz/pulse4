package app.pulse4.android.di

import app.pulse4.sharing.AgeState
import app.pulse4.sharing.Group
import app.pulse4.sharing.MembershipAction
import app.pulse4.sharing.MembershipPolicy
import app.pulse4.sync.Kinds
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Circle membership between devices: an invited minor is a member only after its guardian agreed, a refusal reaches
 * the admin, only admins change the member list, and two admins who edit at the same time end with the same circle.
 */
class CircleMembershipProtocolTest : ConsentWorld() {
    private fun adult(name: String, seed: Int) = Party(name, seed).also { assertTrue(it.share.declareAge(AgeState.ADULT, now)) }

    private fun everyoneKnows(vararg parties: Party) = parties.forEach { p -> p.knows(*parties.filter { it !== p }.toTypedArray()) }

    @Test
    fun `an invited minor is listed as invited until the guardian approves and then joins by its own answer`() {
        val admin = adult("admin", 3); val member = adult("member", 4)
        val child = Party("child", 1); val guardian = Party("guardian", 2)
        link(child, guardian); everyoneKnows(admin, member, child)
        admin.share.saveAndBroadcastGroup(Group("c1", "Fotbal", admin.id, admin.id, setOf(admin.id, member.id), 1L, admins = setOf(admin.id)))
        settle(now, admin, member)
        admin.share.addMemberToGroup("c1", child.id).getOrThrow()
        settle(now + 10, admin, member, child)

        // the child's device parked the invitation and said so; every adult device now lists the child as invited
        assertEquals(1, child.share.circleInvites().size)
        assertEquals(setOf(child.id), admin.group("c1")!!.invited)
        assertEquals(setOf(child.id), member.group("c1")!!.invited)
        val memberGrant = grant(member, "gm", recipients = setOf(admin.id, child.id), groupId = "c1")
        assertEquals(setOf(admin.id), MembershipPolicy.effectiveRecipients(memberGrant, member.group("c1")))

        val invite = child.share.circleInvites().single()
        child.share.requestCircleMembership(invite.group, MembershipAction.JOIN, now + 20, inviterId = invite.fromId).getOrThrow()
        approveAll(child, guardian, now + 21)
        settle(now + 30, admin, member, child)
        assertTrue(admin.group("c1")!!.invited.isEmpty())
        assertTrue(member.group("c1")!!.invited.isEmpty())
        assertEquals(admin.group("c1"), child.group("c1"))
        assertEquals(setOf(admin.id, child.id), MembershipPolicy.effectiveRecipients(memberGrant, member.group("c1")))
    }

    @Test
    fun `a guardian's refusal reaches the admin, whose device drops the child for everyone`() {
        val admin = adult("admin", 3); val member = adult("member", 4)
        val child = Party("child", 1); val guardian = Party("guardian", 2)
        link(child, guardian); everyoneKnows(admin, member, child)
        admin.share.saveAndBroadcastGroup(Group("c1", "Fotbal", admin.id, admin.id, setOf(admin.id, member.id), 1L, admins = setOf(admin.id)))
        admin.share.addMemberToGroup("c1", child.id).getOrThrow()
        settle(now + 10, admin, member, child)
        val invite = child.share.circleInvites().single()
        val req = child.share.requestCircleMembership(invite.group, MembershipAction.JOIN, now + 20, inviterId = invite.fromId).getOrThrow()
        deliver(child, guardian, now + 21)
        assertTrue(guardian.share.decideConsent(req.requestId, false, now + 22).isSuccess)
        deliver(guardian, child, now + 23)
        settle(now + 30, admin, member, child)
        assertFalse(child.id in admin.group("c1")!!.members)
        assertFalse(child.id in member.group("c1")!!.members)
        assertTrue(child.share.circleInvites().isEmpty(), "the admin's removal took the invitation back")
    }

    @Test
    fun `a plain member can neither remove nor add anybody`() {
        val admin = adult("admin", 3); val member = adult("member", 4); val other = adult("other", 5); val x = adult("x", 6)
        everyoneKnows(admin, member, other, x)
        admin.share.saveAndBroadcastGroup(
            Group("c1", "Fotbal", admin.id, admin.id, setOf(admin.id, member.id, other.id), 1L, admins = setOf(admin.id)),
        )
        settle(now, admin, member, other)
        val before = member.group("c1")!!
        val queued = member.db.outbox().all().size
        assertTrue(member.share.removeMemberFromGroup(before, other.id).isFailure)
        assertTrue(member.share.addMemberToGroup("c1", x.id).isFailure)
        assertEquals(before, member.group("c1"))
        assertEquals(queued, member.db.outbox().all().size, "nothing is sent")
        // the admin's next update still applies on the member's device
        admin.share.addMemberToGroup("c1", x.id).getOrThrow()
        settle(now + 10, admin, member, other)
        assertEquals(admin.group("c1"), member.group("c1"))
    }

    @Test
    fun `two admins who edit at the same time end with the same circle and the removed member stays out`() {
        val alice = adult("alice", 3); val bob = adult("bob", 4); val carol = adult("carol", 5); val mallory = adult("mallory", 6)
        everyoneKnows(alice, bob, carol, mallory)
        alice.share.saveAndBroadcastGroup(
            Group("c1", "Kruh", alice.id, alice.id, setOf(alice.id, bob.id, carol.id, mallory.id), 1L, admins = setOf(alice.id, bob.id)),
        )
        settle(now, alice, bob, carol, mallory)
        // before either hears of the other: alice removes mallory, bob promotes carol and then adds nobody else
        alice.share.removeMemberFromGroup(alice.group("c1")!!, mallory.id).getOrThrow()
        bob.share.promoteCircleAdmin("c1", carol.id).getOrThrow()
        settle(now + 10, alice, bob, carol, mallory)

        val copies = listOf(alice, bob, carol).map { it.group("c1")!! }
        for (g in copies) {
            assertEquals(setOf(alice.id, bob.id, carol.id), g.members)
            assertEquals(setOf(alice.id, bob.id, carol.id), g.effectiveAdmins)
        }
        assertEquals(1, copies.map { it.version }.toSet().size, "versions=${copies.map { it.version }}")
        assertFalse(mallory.id in mallory.group("c1")!!.members)
        assertTrue(alice.outbox.due(now + 50).none { it.kind == Kinds.MEMBERSHIP_UPDATE }, "nothing keeps bouncing")
    }

    @Test
    fun `a member who leaves tells the admin, who removes it for everyone`() {
        val admin = adult("admin", 3); val member = adult("member", 4); val other = adult("other", 5)
        everyoneKnows(admin, member, other)
        admin.share.saveAndBroadcastGroup(
            Group("c1", "Fotbal", admin.id, admin.id, setOf(admin.id, member.id, other.id), 1L, admins = setOf(admin.id)),
        )
        settle(now, admin, member, other)
        member.share.leaveCircle("c1").getOrThrow()
        settle(now + 10, admin, member, other)
        assertEquals(setOf(admin.id, other.id), admin.group("c1")!!.members)
        assertEquals(setOf(admin.id, other.id), other.group("c1")!!.members)
    }

    @Test
    fun `a member who leaves is dropped by the other members even while the admin is away`() {
        val admin = adult("admin", 3); val member = adult("member", 4); val other = adult("other", 5)
        everyoneKnows(admin, member, other)
        admin.share.saveAndBroadcastGroup(
            Group("c1", "Fotbal", admin.id, admin.id, setOf(admin.id, member.id, other.id), 1L, admins = setOf(admin.id)),
        )
        settle(now, admin, member, other)
        member.share.leaveCircle("c1").getOrThrow()
        // the admin's phone is off: the other member takes the leave from the member itself (review B-08, rest)
        settle(now + 10, member, other)
        assertEquals(setOf(admin.id, other.id), other.group("c1")!!.members)
        // the admin comes back: one circle everywhere, and nothing keeps bouncing
        settle(now + 20, admin, member, other)
        assertEquals(setOf(admin.id, other.id), admin.group("c1")!!.members)
        assertTrue(app.pulse4.sharing.CircleMerge.sameCircle(admin.group("c1")!!, other.group("c1")!!))
        for (p in listOf(admin, member, other)) {
            assertTrue(p.outbox.due(now + 60).none { it.kind == Kinds.MEMBERSHIP_UPDATE }, "${p.id} keeps sending")
        }
    }
}
