package app.pulse4.android.di

import app.pulse4.android.data.AgeProfileManager
import app.pulse4.android.data.GroupRow
import app.pulse4.android.data.RoomReceiverStore
import app.pulse4.sharing.CircleAdminPolicy
import app.pulse4.sharing.Group
import app.pulse4.sharing.MembershipAction
import app.pulse4.sharing.MembershipPolicy
import app.pulse4.sync.Kinds
import app.pulse4.sync.Outcome
import app.pulse4.sync.Wire
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A circle on a minor's device after the guardian approved it. A change the approval does not cover (a new admin,
 * another name) waits for the guardian, but it must not freeze the circle: removals apply at once, later updates of
 * the new admins are followed, and the guardian can be asked about the newest copy.
 */
class MinorCircleChangeTest : ConsentWorld() {

    @Test
    fun `after a handover the new admin's removal of a member applies at once and the new admin can be approved`() {
        val child = Party("child", 1); val guardian = Party("guardian", 2); val a = Party("adminA", 3)
        val b = Party("adminB", 4); val m = Party("m", 5)
        link(child, guardian); child.knows(a, b, m)
        val v1 = joinApproved(child, guardian, a, setOf(b.id, m.id))
        requestApproval(child, grant(child, "gc", recipients = setOf(a.id, b.id, m.id), groupId = "c1"))
        approveAll(child, guardian, now + 10)

        val v2 = CircleAdminPolicy.initiateHandover(v1, a.id, b.id, now + 20)!!
        assertIs<Outcome.Applied>(membership(a, child, v2, now + 20))
        val v3 = CircleAdminPolicy.acceptHandover(v2, b.id, now + 21, removeInitiator = true)!!
        assertIs<Outcome.Applied>(membership(b, child, v3, now + 21))
        send(b, child, Kinds.ADMIN_HANDOVER_ACCEPT, v3, now + 21)
        val v4 = CircleAdminPolicy.withoutMember(v3, m.id)
        assertIs<Outcome.Applied>(membership(b, child, v4, now + 22))

        val stored = child.group("c1")!!
        assertEquals(setOf(child.id, b.id), stored.members, "the departed admin and the removed member are gone at once")
        assertTrue(stored.effectiveAdmins.isEmpty(), "no admin is stored that the guardian has not approved")
        assertEquals(ConsentUiState.NEEDS_APPROVAL, child.share.consent.circleStates(listOf("c1"), child.id, now + 23)["c1"])
        val recipients = MembershipPolicy.effectiveRecipients(child.share.effectiveGrants(now + 23).single { it.id == "gc" }, stored)
        assertFalse(a.id in recipients || m.id in recipients)

        // the guardian is asked about the newest copy and sees who the new admin is
        val head = child.share.circleInvites().single { it.group.id == "c1" }
        assertEquals(4L, head.group.version)
        val req = child.share.requestCircleMembership(head.group, MembershipAction.JOIN, now + 24).getOrThrow()
        assertEquals(setOf(b.id), req.approvedCircleAdmins)
        assertEquals(setOf(a.id), req.circlePreviousAdminIds)
        approveAll(child, guardian, now + 25)
        assertEquals(v4, child.group("c1"))
        assertEquals(ConsentUiState.APPROVED, child.share.consent.circleStates(listOf("c1"), child.id, now + 30)["c1"])
        assertTrue(child.share.circleInvites().none { it.group.id == "c1" })
        // and the circle keeps working
        val v5 = v4.copy(members = v4.members + m.id, version = 5)
        assertIs<Outcome.Applied>(membership(b, child, v5, now + 31))
        assertEquals(v5, child.group("c1"))
    }

    @Test
    fun `a minor admin's promotion of a co-admin waits for the guardian and the co-admin's later edit is then stored`() {
        val child = Party("child", 1); val guardian = Party("guardian", 2); val f1 = Party("f1", 3); val f2 = Party("f2", 4)
        link(child, guardian); child.knows(f1, f2)
        val mine = Group("mine", "Moje parta", child.id, child.id, setOf(child.id, f1.id, f2.id), 1L)
        child.share.saveAndBroadcastGroup(mine)
        child.share.requestCircleMembership(mine, MembershipAction.CREATE, now + 1).getOrThrow()
        approveAll(child, guardian, now + 2)

        val asked = child.share.promoteCircleAdmin("mine", f1.id)
        assertIs<CircleChangePendingException>(asked.exceptionOrNull(), "the promotion is not made before the guardian agrees")
        assertEquals(1L, child.group("mine")!!.version)
        assertEquals(ConsentUiState.APPROVED, child.share.consent.circleStates(listOf("mine"), child.id, now + 5)["mine"])
        approveAll(child, guardian, now + 10)
        val v2 = child.group("mine")!!
        assertEquals(setOf(child.id, f1.id), v2.effectiveAdmins)
        assertTrue(child.outbox.due(now + 20).any { it.kind == Kinds.MEMBERSHIP_UPDATE && it.recipient == f1.id && it.objectVersion == 2L })

        val v3 = CircleAdminPolicy.withoutMember(v2, f2.id)
        assertIs<Outcome.Applied>(membership(f1, child, v3, now + 30))
        assertEquals(v3, child.group("mine"))
        assertEquals(ConsentUiState.APPROVED, child.share.consent.circleStates(listOf("mine"), child.id, now + 31)["mine"])
    }

    @Test
    fun `a promotion the guardian rejects is not made`() {
        val child = Party("child", 1); val guardian = Party("guardian", 2); val f1 = Party("f1", 3)
        link(child, guardian); child.knows(f1)
        val mine = Group("mine", "Moje parta", child.id, child.id, setOf(child.id, f1.id), 1L)
        child.share.saveAndBroadcastGroup(mine)
        child.share.requestCircleMembership(mine, MembershipAction.CREATE, now + 1).getOrThrow()
        approveAll(child, guardian, now + 2)
        assertTrue(child.share.promoteCircleAdmin("mine", f1.id).isFailure)
        deliver(child, guardian, now + 5)
        guardian.share.pendingGuardianInboxNow().forEach { assertTrue(guardian.share.decideConsent(it.requestId, false, now + 6).isSuccess) }
        deliver(guardian, child, now + 7)
        assertEquals(mine, child.group("mine"))
        assertEquals(ConsentUiState.APPROVED, child.share.consent.circleStates(listOf("mine"), child.id, now + 8)["mine"])
    }

    @Test
    fun `while a change waits for the guardian the minor cannot edit the circle from its older copy`() {
        val child = Party("child", 1); val guardian = Party("guardian", 2); val f1 = Party("f1", 3); val f2 = Party("f2", 4)
        link(child, guardian); child.knows(f1, f2)
        val mine = Group("mine", "Moje parta", child.id, child.id, setOf(child.id, f1.id, f2.id), 1L, admins = setOf(child.id, f1.id))
        child.share.saveAndBroadcastGroup(mine)
        child.share.requestCircleMembership(mine, MembershipAction.CREATE, now + 1).getOrThrow()
        approveAll(child, guardian, now + 2)
        // the co-admin renames the circle: parked
        assertIs<Outcome.Applied>(membership(f1, child, mine.copy(name = "Jiná parta", version = 2), now + 5))
        val r = child.share.removeMemberFromGroup(mine, f2.id)
        assertEquals(CircleConsentGate.MSG_CHANGE_WAITS, r.exceptionOrNull()?.message)
        assertEquals(mine, child.group("mine"))
    }

    @Test
    fun `a guardian revocation leaves a copy the admin's next update still applies to, and a new approval joins again`() {
        val child = Party("child", 1); val guardian = Party("guardian", 2); val admin = Party("admin", 3); val x = Party("x", 4)
        link(child, guardian); child.knows(admin, x)
        val v1 = joinApproved(child, guardian, admin, emptySet())

        assertTrue(guardian.share.revokeConsent(child.id, circlePermission(guardian), now + 20).isSuccess)
        deliver(guardian, child, now + 21)
        child.share.drainPendingRevokes(now + 22)
        val left = child.group("c1")!!
        assertFalse(child.id in left.members)
        assertEquals(1L, left.version, "the copy keeps its version, so the admin's next update is not stale")
        assertEquals(ConsentUiState.REVOKED, child.share.consent.circleStates(listOf("c1"), child.id, now + 23)["c1"])
        // a circle the child is no longer in cannot be asked about: only a new invitation brings it back
        assertTrue(child.share.requestCircleMembership(left, MembershipAction.JOIN, now + 24).isFailure)

        // the admin still lists the child and edits the circle: for the child this is a new invitation
        val v2 = v1.copy(members = v1.members + x.id, version = 2)
        assertIs<Outcome.Applied>(membership(admin, child, v2, now + 40))
        val invite = child.share.circleInvites().single()
        assertEquals(2L, invite.group.version)
        child.share.requestCircleMembership(invite.group, MembershipAction.JOIN, now + 41, inviterId = invite.fromId).getOrThrow()
        approveAll(child, guardian, now + 42)
        // the child's own leave stays counted; the admin's full copy (an older release) lists it again, which counts
        // as added back (review B-03)
        assertEquals(v2.copy(removals = mapOf(child.id to 1)), child.group("c1"))
        assertEquals(ConsentUiState.APPROVED, child.share.consent.circleStates(listOf("c1"), child.id, now + 50)["c1"])
    }

    @Test
    fun `a revocation while a change waited does not bind the next approval to the old copy`() {
        val child = Party("child", 1); val guardian = Party("guardian", 2); val admin = Party("admin", 3)
        val coach = Party("coach", 4); val m = Party("m", 5)
        link(child, guardian); child.knows(admin, coach, m)
        val v1 = joinApproved(child, guardian, admin, setOf(coach.id, m.id))
        val v2 = CircleAdminPolicy.promoteAdmin(v1, admin.id, coach.id)!!
        assertIs<Outcome.Applied>(membership(admin, child, v2, now + 10))
        assertTrue(guardian.share.revokeConsent(child.id, circlePermission(guardian), now + 20).isSuccess)
        deliver(guardian, child, now + 21)
        child.share.drainPendingRevokes(now + 22)
        assertTrue(child.share.circleInvites().isEmpty())

        val v3 = CircleAdminPolicy.withoutMember(v2, m.id)
        assertIs<Outcome.Applied>(membership(admin, child, v3, now + 40))
        val invite = child.share.circleInvites().single()
        val req = child.share.requestCircleMembership(invite.group, MembershipAction.JOIN, now + 41, inviterId = invite.fromId).getOrThrow()
        assertEquals(setOf(admin.id, coach.id), req.approvedCircleAdmins)
        approveAll(child, guardian, now + 42)
        assertEquals(v3.copy(removals = v3.removals + (child.id to 1)), child.group("c1"))
        assertEquals(ConsentUiState.APPROVED, child.share.consent.circleStates(listOf("c1"), child.id, now + 50)["c1"])
    }

    @Test
    fun `changes made while the guardian decides are in the circle the child joins`() {
        val child = Party("child", 1); val guardian = Party("guardian", 2); val admin = Party("admin", 3)
        val x = Party("x", 4); val y = Party("y", 5)
        link(child, guardian); child.knows(admin, x, y)
        val v1 = Group("c1", "Fotbal", admin.id, admin.id, setOf(admin.id, child.id, x.id), 1L, admins = setOf(admin.id))
        assertIs<Outcome.Applied>(membership(admin, child, v1, now))
        val invite = child.share.circleInvites().single()
        child.share.requestCircleMembership(invite.group, MembershipAction.JOIN, now + 1, inviterId = admin.id).getOrThrow()
        val v2 = CircleAdminPolicy.withoutMember(v1, x.id)
        val v3 = v2.copy(members = v2.members + y.id, version = v2.version + 1)
        membership(admin, child, v2, now + 5)
        membership(admin, child, v3, now + 6)
        approveAll(child, guardian, now + 10)
        assertEquals(v3, child.group("c1"))
        assertEquals(admin.id, RoomReceiverStore(child.db).groupAuthor("c1"))
    }

    @Test
    fun `an invitation the admin took back or a dissolved circle is not offered and cannot be joined`() {
        val child = Party("child", 1); val guardian = Party("guardian", 2); val admin = Party("admin", 3); val other = Party("other", 4)
        link(child, guardian); child.knows(admin, other)
        val c1 = Group("c1", "Fotbal", admin.id, admin.id, setOf(admin.id, child.id, other.id), 1L, admins = setOf(admin.id))
        membership(admin, child, c1, now)
        val c2 = Group("c2", "Stara parta", admin.id, admin.id, setOf(admin.id, child.id, other.id), 1L, admins = setOf(admin.id))
        membership(admin, child, c2, now)
        // the child already asked its guardian about both
        child.share.circleInvites().forEach {
            child.share.requestCircleMembership(it.group, MembershipAction.JOIN, now + 1, inviterId = it.fromId).getOrThrow()
        }
        deliver(child, guardian, now + 2)
        assertEquals(2, guardian.share.pendingGuardianInboxNow().size)

        membership(admin, child, CircleAdminPolicy.withoutMember(c1, child.id), now + 3)
        membership(admin, child, CircleAdminPolicy.dissolveCircle(c2, admin.id)!!, now + 3)
        assertTrue(child.share.circleInvites().isEmpty())
        // the guardian's phone learns that there is nothing to decide any more
        deliver(child, guardian, now + 4)
        assertTrue(guardian.share.pendingGuardianInboxNow().isEmpty())
        // a decision that was already on its way changes nothing
        assertTrue(child.share.groups().values.none { child.id in it.members && !it.dissolved })
        assertNull(child.group("c1"))
    }

    @Test
    fun `a circle approved before admins were part of the approval keeps working after the upgrade`() {
        val child = Party("child", 1); val guardian = Party("guardian", 2); val admin = Party("admin", 3)
        val coach = Party("coach", 4); val m = Party("m", 5); val z = Party("z", 6)
        link(child, guardian); child.knows(admin, coach, m, z)
        val v1 = joinApproved(child, guardian, admin, setOf(coach.id, m.id))
        // 0.2.15 stored a co-admin and a new name without asking: the approval says neither
        val old = v1.copy(name = "Fotbal U12", admins = setOf(admin.id, coach.id), version = 2)
        child.db.grants().upsertGroup(GroupRow(old.id, old.version, Wire.json.encodeToString(Group.serializer(), old)))
        child.settings.put(AgeProfileManager.KEY_LEGACY_CIRCLE_BINDINGS, "")

        assertEquals(ConsentUiState.APPROVED, child.share.consent.circleStates(listOf("c1"), child.id, now + 10)["c1"])
        val v3 = CircleAdminPolicy.withoutMember(old, m.id)
        assertIs<Outcome.Applied>(membership(coach, child, v3, now + 11))
        assertEquals(v3, child.group("c1"))
        assertTrue(child.share.circleInvites().isEmpty())
        // an admin the device has never stored still needs the guardian
        val v4 = v3.copy(members = v3.members + z.id, admins = v3.admins + z.id, version = 4)
        assertIs<Outcome.Applied>(membership(coach, child, v4, now + 12))
        assertEquals(v3, child.group("c1"))
        assertEquals(4L, child.share.circleInvites().single().group.version)
    }

    @Test
    fun `a sole minor admin made to leave by the guardian hands the circle on instead of dissolving it`() {
        val child = Party("child", 1); val guardian = Party("guardian", 2); val f1 = Party("f1", 3); val f2 = Party("f2", 4)
        link(child, guardian); child.knows(f1, f2)
        val mine = Group("mine", "Moje parta", child.id, child.id, setOf(child.id, f1.id, f2.id), 1L)
        child.share.saveAndBroadcastGroup(mine)
        child.share.requestCircleMembership(mine, MembershipAction.CREATE, now + 1).getOrThrow()
        approveAll(child, guardian, now + 2)
        assertTrue(guardian.share.revokeConsent(child.id, circlePermission(guardian), now + 20).isSuccess)
        deliver(guardian, child, now + 21)
        child.share.drainPendingRevokes(now + 22)
        val after = child.group("mine")!!
        assertFalse(after.dissolved)
        assertEquals(setOf(f1.id, f2.id), after.members)
        assertEquals(1, after.effectiveAdmins.size)
        assertTrue(after.effectiveAdmins.single() in after.members)
        val sent = child.outbox.due(now + 30).filter { it.kind == Kinds.MEMBERSHIP_UPDATE && it.objectVersion == after.version }
        assertEquals(setOf(f1.id, f2.id), sent.map { it.recipient }.toSet())
    }
}
