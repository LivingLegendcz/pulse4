package app.pulse4.android.di

import app.pulse4.sharing.AdminHandover
import app.pulse4.sharing.AgeState
import app.pulse4.sharing.CircleAdminPolicy
import app.pulse4.sharing.CircleMerge
import app.pulse4.sharing.CircleIds
import app.pulse4.sharing.Group
import app.pulse4.sharing.MembershipAction
import app.pulse4.sharing.MembershipPolicy
import app.pulse4.sync.CircleWire
import app.pulse4.sync.Kinds
import app.pulse4.sync.MessageBuilder
import app.pulse4.sync.Outcome
import app.pulse4.sync.Wire
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Eighth audit, findings 1, 33 and 4, on an adult's phone.
 *
 * A circle nothing can verify (one from a release before the signed history) waits for the user's word as an
 * invitation ([CircleInvitations], sixth audit). While it waits, the circle changes like any other: what its admins
 * take away must be gone when the user joins, as on a minor's phone that waits for the guardian
 * ([CircleChangeWhileGuardianDecidesTest]). And an invitation is its sender's version of the circle: listing
 * somebody as an admin in it does not make that somebody's own circle a part of the sender's invitation, and it
 * never holds up a circle that its signed history proves (the last tests: also on a minor's phone, where the
 * invitation waits for the guardian).
 */
class CircleInvitationChangeTest : ConsentWorld() {
    private val day = 24L * 60 * 60 * 1000

    private fun adult(name: String, seed: Int) = Party(name, seed).also { assertTrue(it.share.declareAge(AgeState.ADULT, now)) }

    private fun everyoneKnows(vararg parties: Party) = parties.forEach { p -> p.knows(*parties.filter { it !== p }.toTypedArray()) }

    /** A membership update as this release sends it: the circle [g] and the change that led to it from [base]. */
    private fun changed(from: Party, to: Party, base: Group, g: Group, at: Long): Outcome {
        val payload = CircleWire.encode(g, CircleMerge.between(base, g))
        return to.receiver.receive(
            from.id, Wire.encode(MessageBuilder(from.id).build(to.id, Kinds.MEMBERSHIP_UPDATE, "group", g.id, g.version, payload, at)), at,
        )
    }

    /** "This is my copy" as this release sends it, written by somebody who makes its own messages. */
    private fun own(from: Party, to: Party, g: Group, at: Long): Outcome = changed(from, to, g, g, at)

    /** [gone] is neither a member nor an admin of the user's circle, and no grant to the circle reaches it. */
    private fun assertOut(user: Party, circleId: String, gone: Party, vararg stay: Party) {
        val stored = assertNotNull(user.group(circleId), "the user is in the circle")
        assertTrue(user.id in stored.members && !stored.dissolved)
        assertFalse(gone.id in stored.members, "${gone.name} must not be a member")
        assertFalse(gone.id in stored.effectiveAdmins, "${gone.name} must not be listed as an admin")
        assertFalse(CircleAdminPolicy.hasAuthority(stored, gone.id))
        val toAll = grant(user, "probe", recipients = stay.mapTo(HashSet()) { it.id } + gone.id, groupId = circleId)
        assertEquals(stay.mapTo(HashSet()) { it.id }, MembershipPolicy.effectiveRecipients(toAll, stored))
    }

    /** The old circle c1 with the admins [admin] and [x]; [admin] invites the user. Returns the invited copy. */
    private fun invited(user: Party, admin: Party, x: Party, vararg others: Party): Group {
        val v1 = Group(
            "c1", "Fotbal", admin.id, admin.id, others.mapTo(HashSet()) { it.id } + admin.id + x.id + user.id, 1L,
            admins = setOf(admin.id, x.id),
        )
        assertIs<Outcome.Applied>(membership(admin, user, v1, now))
        assertNull(user.group("c1"), "nothing is stored before the user decides")
        assertEquals(admin.id, user.share.circleInvitations().single().inviterId)
        return v1
    }

    private fun join(user: Party, inviter: Party, at: Long): Group {
        val invitation = user.share.circleInvitations().single { it.inviterId == inviter.id }
        return user.share.acceptCircleInvitation(invitation.id, at).getOrThrow()
    }

    // ------------------------------------------------------------------ findings 1 and 33: the invitation follows the circle

    @Test
    fun `a member removed while the invitation waits is not in the circle the user joins`() {
        val user = adult("user", 1); val admin = adult("admin", 3); val x = adult("x", 4); val m = adult("m", 5)
        user.knows(admin, x, m)
        val v1 = invited(user, admin, x, m)

        val v2 = CircleAdminPolicy.withoutMember(v1, x.id)
        assertIs<Outcome.Applied>(membership(admin, user, v2, now + 5))
        assertEquals(v2, join(user, admin, now + 10))
        assertEquals(v2, user.group("c1"))
        assertOut(user, "c1", x, admin, m)

        // X's own version of the circle, far ahead, is at most an offer the user would have to confirm.
        val mine = v1.copy(members = setOf(x.id, user.id), admins = setOf(x.id), adminId = x.id, version = 5_000)
        membership(x, user, mine, now + 20)
        own(x, user, mine.copy(version = 5_001), now + 21)
        assertEquals(v2, user.group("c1"), "the circle the user is in stays as it is")
        assertTrue(user.share.circleInvitations().all { it.inviterId == x.id && it.replaces })
    }

    @Test
    fun `another admin's removal of a member reaches the invitation that waits`() {
        val user = adult("user", 1); val admin = adult("admin", 3); val b = adult("b", 4); val m = adult("m", 5)
        user.knows(admin, b, m)
        val v1 = invited(user, admin, b, m)

        // B, the other admin, removes M: an older release sends the whole circle, this one the change with it.
        val v2 = CircleAdminPolicy.removeMember(v1, b.id, m.id)!!
        assertIs<Outcome.Applied>(membership(b, user, v2, now + 5))
        val v3 = CircleAdminPolicy.addMember(v2, b.id, "newcomer-2")!!
        assertIs<Outcome.Applied>(changed(b, user, v2, v3, now + 6))

        val waiting = user.share.circleInvitations().single()
        assertEquals(admin.id, waiting.inviterId, "it is still the one invitation of the admin that sent it")
        assertEquals(v3, join(user, admin, now + 10))
        assertOut(user, "c1", m, admin, b)
    }

    @Test
    fun `an admin that left by its own update while the invitation waits is gone when the user joins`() {
        val user = adult("user", 1); val admin = adult("admin", 3); val x = adult("x", 4); val m = adult("m", 5)
        user.knows(admin, x, m)
        val v1 = invited(user, admin, x, m)

        val v2 = CircleAdminPolicy.leaveCircle(v1, x.id)!!
        assertIs<Outcome.Applied>(membership(x, user, v2, now + 5))
        assertEquals(v2, join(user, admin, now + 10))
        assertOut(user, "c1", x, admin, m)
    }

    @Test
    fun `a member that left by its own message while the invitation waits is gone when the user joins`() {
        val user = adult("user", 1); val admin = adult("admin", 3); val x = adult("x", 4); val m = adult("m", 5)
        user.knows(admin, x, m)
        val v1 = invited(user, admin, x, m)

        val v2 = CircleAdminPolicy.leaveCircle(v1, m.id)!!
        assertIs<Outcome.Applied>(changed(m, user, v1, v2, now + 5))
        assertEquals(admin.id, user.share.circleInvitations().single().inviterId)
        assertEquals(v2, join(user, admin, now + 10))
        assertOut(user, "c1", m, admin, x)
    }

    @Test
    fun `an admin demoted while the invitation waits has no say in the circle the user joins`() {
        val user = adult("user", 1); val admin = adult("admin", 3); val x = adult("x", 4); val m = adult("m", 5)
        user.knows(admin, x, m)
        val v1 = invited(user, admin, x, m)

        val v2 = CircleAdminPolicy.demoteAdmin(v1, admin.id, x.id)!!
        assertIs<Outcome.Applied>(membership(admin, user, v2, now + 5))
        assertEquals(v2, join(user, admin, now + 10))
        val stored = user.group("c1")!!
        assertEquals(setOf(admin.id), stored.effectiveAdmins)
        assertTrue(x.id in stored.members)

        // X, still a member, sends updates built on the copy in which it was an admin: none changes the circle.
        val shrunk = CircleAdminPolicy.withoutMember(v1, m.id).copy(version = 900)
        membership(x, user, shrunk, now + 20)
        changed(x, user, v1, shrunk.copy(version = 901), now + 21)
        val offer = v1.copy(pendingAdminHandover = AdminHandover(user.id, x.id, now + 22, now + 22 + day), version = v2.version + 1)
        send(x, user, Kinds.ADMIN_HANDOVER_REQUEST, offer, now + 22)
        assertEquals(v2, user.group("c1"))
        assertTrue(user.db.pendingRequests().allNow().none { it.kind == "ADMIN_HANDOVER_REQUEST" })
    }

    @Test
    fun `an admin that hands the circle over and leaves while the invitation waits is gone when the user joins`() {
        val user = adult("user", 1); val admin = adult("admin", 3); val x = adult("x", 4); val m = adult("m", 5)
        user.knows(admin, x, m)
        // The inviting admin is the only one.
        val v1 = Group("c1", "Fotbal", admin.id, admin.id, setOf(admin.id, user.id, x.id, m.id), 1L, admins = setOf(admin.id))
        assertIs<Outcome.Applied>(membership(admin, user, v1, now))
        // It offers the circle to M; M takes it and the former admin leaves. M's phone tells every member both ways.
        val v2 = CircleAdminPolicy.initiateHandover(v1, admin.id, m.id, now + 3)!!
        assertIs<Outcome.Applied>(membership(admin, user, v2, now + 3))
        val v3 = CircleAdminPolicy.acceptHandover(v2, m.id, now + 4, removeInitiator = true)!!
        assertIs<Outcome.Applied>(membership(m, user, v3, now + 4))
        send(m, user, Kinds.ADMIN_HANDOVER_ACCEPT, v3, now + 4)

        val waiting = user.share.circleInvitations().single()
        assertEquals(v3, user.share.acceptCircleInvitation(waiting.id, now + 10).getOrThrow())
        assertOut(user, "c1", admin, m, x)
        assertEquals(setOf(m.id), user.group("c1")!!.effectiveAdmins)
    }

    @Test
    fun `a circle dissolved by another admin ends the invitation that waits`() {
        val user = adult("user", 1); val admin = adult("admin", 3); val b = adult("b", 4); val m = adult("m", 5)
        user.knows(admin, b, m)
        val v1 = invited(user, admin, b, m)

        assertIs<Outcome.Applied>(membership(b, user, CircleAdminPolicy.dissolveCircle(v1, b.id)!!, now + 5))
        assertTrue(user.share.circleInvitations().isEmpty(), "nobody can join a circle that is gone")
        assertNull(user.group("c1"))
    }

    @Test
    fun `an invitation taken back by another admin is gone`() {
        val user = adult("user", 1); val admin = adult("admin", 3); val b = adult("b", 4); val m = adult("m", 5)
        user.knows(admin, b, m)
        val v1 = invited(user, admin, b, m)

        assertIs<Outcome.Applied>(membership(b, user, CircleAdminPolicy.removeMember(v1, b.id, user.id)!!, now + 5))
        assertTrue(user.share.circleInvitations().isEmpty())
        assertNull(user.group("c1"))
    }

    // ------------------------------------------------------------------ the inviter itself is removed

    @Test
    fun `the inviter removed by another admin is not an admin of that admin's invitation, whatever version it claims`() {
        val user = adult("user", 1); val x = adult("x", 3); val b = adult("b", 4); val m = adult("m", 5)
        user.knows(x, b, m)
        // X invites with a version far ahead, so that everything the other admin sends looks old.
        val vx = Group("c1", "Fotbal", x.id, x.id, setOf(x.id, b.id, user.id, m.id), 5_000L, admins = setOf(x.id, b.id))
        assertIs<Outcome.Applied>(membership(x, user, vx, now))
        // B removed X long ago; its circle is at version 12.
        val vb = Group("c1", "Fotbal", b.id, b.id, setOf(b.id, user.id, m.id), 12L, admins = setOf(b.id))
        assertIs<Outcome.Applied>(membership(b, user, vb, now + 5))

        // X's own version names B an admin, and B's circle has no X in it: X's invitation is over, whatever its
        // version says. B's circle is not lost.
        assertEquals(listOf(b.id), user.share.circleInvitations().map { it.inviterId })
        // X sends its version again, even further ahead: that is X's own offer next to B's and changes nothing of B's.
        assertIs<Outcome.Applied>(membership(x, user, vx.copy(version = 6_000), now + 6))
        assertEquals(setOf(x.id, b.id), user.share.circleInvitations().mapTo(HashSet()) { it.inviterId })

        assertEquals(vb, join(user, b, now + 10))
        assertOut(user, "c1", x, b, m)
        // B's next update applies; X's version stays an offer and changes nothing.
        val vb2 = CircleAdminPolicy.removeMember(vb, b.id, m.id)!!
        assertIs<Outcome.Applied>(membership(b, user, vb2, now + 20))
        membership(x, user, vx.copy(version = 7_000), now + 21)
        assertEquals(vb2, user.group("c1"))
    }

    @Test
    fun `the same with this release's updates - the inviter removed by another admin`() {
        val user = adult("user", 1); val x = adult("x", 3); val b = adult("b", 4); val m = adult("m", 5)
        user.knows(x, b, m)
        val vx = Group("c1", "Fotbal", x.id, x.id, setOf(x.id, b.id, user.id, m.id), 5_000L, admins = setOf(x.id, b.id))
        assertIs<Outcome.Applied>(own(x, user, vx, now))
        val before = Group("c1", "Fotbal", b.id, b.id, setOf(b.id, x.id, user.id, m.id), 11L, admins = setOf(b.id, x.id))
        val vb = CircleAdminPolicy.removeMember(before, b.id, x.id)!!
        assertIs<Outcome.Applied>(changed(b, user, before, vb, now + 5))

        // The one invitation left is B's: the circle without X.
        val fromB = user.share.circleInvitations().single()
        assertEquals(b.id, fromB.inviterId)
        val joined = user.share.acceptCircleInvitation(fromB.id, now + 10).getOrThrow()
        assertEquals(vb, joined)
        assertOut(user, "c1", x, b, m)
    }

    // ------------------------------------------------------------------ finding 4: an invitation is its sender's version only

    @Test
    fun `a squatter that names the real admin as its co-admin does not swallow the real admin's invitation`() {
        val user = adult("user", 1); val admin = adult("admin", 3); val mallory = adult("mallory", 4); val m = adult("m", 5)
        everyoneKnows(user, admin, mallory, m)
        // Mallory, a plain member of the old circle, knows its id and gets in first. Her version lists the real
        // admin as an admin next to herself.
        val squat = Group("c1", "Fotbal", mallory.id, mallory.id, setOf(mallory.id, admin.id, user.id), 70, admins = setOf(mallory.id, admin.id))
        assertIs<Outcome.Applied>(own(mallory, user, squat, now))
        // The real admin adds the user.
        admin.share.saveAndBroadcastGroup(Group("c1", "Fotbal", admin.id, admin.id, setOf(admin.id, mallory.id, m.id, user.id), 1L, admins = setOf(admin.id)))
        assertTrue(deliver(admin, user, now + 1).isNotEmpty())

        val invitations = user.share.circleInvitations()
        assertEquals(setOf(mallory.id, admin.id), invitations.mapTo(HashSet()) { it.inviterId }, "the real admin is shown next to the squatter")
        assertEquals(3, invitations.single { it.inviterId == mallory.id }.memberCount, "Mallory's version did not take in the real circle")
        val joined = join(user, admin, now + 5)
        assertEquals(setOf(admin.id), joined.effectiveAdmins)
        assertFalse(CircleAdminPolicy.hasAuthority(user.group("c1")!!, mallory.id))
        assertEquals(admin.group("c1")!!.members, joined.members)
    }

    @Test
    fun `the same when the real admin is on an older release`() {
        val user = adult("user", 1); val admin = adult("admin", 3); val mallory = adult("mallory", 4); val m = adult("m", 5)
        everyoneKnows(user, admin, mallory, m)
        val squat = Group("c1", "Fotbal", mallory.id, mallory.id, setOf(mallory.id, admin.id, user.id), 70, admins = setOf(mallory.id, admin.id))
        assertIs<Outcome.Applied>(membership(mallory, user, squat, now))
        val real = Group("c1", "Fotbal", admin.id, admin.id, setOf(admin.id, mallory.id, m.id, user.id), 3L, admins = setOf(admin.id))
        assertIs<Outcome.Applied>(membership(admin, user, real, now + 1))

        assertEquals(setOf(mallory.id, admin.id), user.share.circleInvitations().mapTo(HashSet()) { it.inviterId })
        assertEquals(real, join(user, admin, now + 5))
        assertFalse(CircleAdminPolicy.hasAuthority(user.group("c1")!!, mallory.id))
    }

    @Test
    fun `the same when the squatter's version is the older one`() {
        val user = adult("user", 1); val admin = adult("admin", 3); val mallory = adult("mallory", 4); val m = adult("m", 5)
        everyoneKnows(user, admin, mallory, m)
        val squat = Group("c1", "Fotbal", mallory.id, mallory.id, setOf(mallory.id, admin.id, user.id), 1L, admins = setOf(mallory.id, admin.id))
        assertIs<Outcome.Applied>(own(mallory, user, squat, now))
        val before = Group("c1", "Fotbal", admin.id, admin.id, setOf(admin.id, mallory.id, m.id), 8L, admins = setOf(admin.id))
        val real = CircleAdminPolicy.addMember(before, admin.id, user.id)!!
        assertIs<Outcome.Applied>(changed(admin, user, before, real, now + 1))

        assertEquals(setOf(mallory.id, admin.id), user.share.circleInvitations().mapTo(HashSet()) { it.inviterId })
        val joined = join(user, admin, now + 5)
        assertEquals(setOf(admin.id), joined.effectiveAdmins, "Mallory is no admin of the real admin's circle")
        assertEquals(real.members, joined.members)
    }

    @Test
    fun `a squatter that offers the real admin a handover does not get the real admin's circle refused`() {
        val user = adult("user", 1); val admin = adult("admin", 3); val mallory = adult("mallory", 4); val m = adult("m", 5)
        everyoneKnows(user, admin, mallory, m)
        val squat = Group(
            "c1", "Fotbal", mallory.id, mallory.id, setOf(mallory.id, admin.id, user.id), 70, admins = setOf(mallory.id),
            pendingAdminHandover = AdminHandover(admin.id, mallory.id, now, now + day),
        )
        assertIs<Outcome.Applied>(own(mallory, user, squat, now))
        val real = Group("c1", "Fotbal", admin.id, admin.id, setOf(admin.id, mallory.id, m.id, user.id), 3L, admins = setOf(admin.id))
        assertIs<Outcome.Applied>(own(admin, user, real, now + 1))

        assertEquals(setOf(mallory.id, admin.id), user.share.circleInvitations().mapTo(HashSet()) { it.inviterId })
        assertEquals(real, join(user, admin, now + 5))
    }

    @Test
    fun `an admin's update goes to its own invitation, and whom it removes has no invitation of that circle left`() {
        val user = adult("user", 1); val admin = adult("admin", 3); val mallory = adult("mallory", 4); val m = adult("m", 5)
        everyoneKnows(user, admin, mallory, m)
        // The real admin invites first; Mallory's version, which lists the admin as her co-admin, comes later.
        val real = Group("c1", "Fotbal", admin.id, admin.id, setOf(admin.id, mallory.id, m.id, user.id), 3L, admins = setOf(admin.id))
        assertIs<Outcome.Applied>(own(admin, user, real, now))
        val squat = Group("c1", "Fotbal", mallory.id, mallory.id, setOf(mallory.id, admin.id, user.id), 70, admins = setOf(mallory.id, admin.id))
        assertIs<Outcome.Applied>(own(mallory, user, squat, now + 1))
        assertEquals(setOf(mallory.id, admin.id), user.share.circleInvitations().mapTo(HashSet()) { it.inviterId })

        // The admin removes M: its own invitation changes, Mallory's version is not a part of it.
        val v4 = CircleAdminPolicy.removeMember(real, admin.id, m.id)!!
        assertIs<Outcome.Applied>(changed(admin, user, real, v4, now + 2))
        val both = user.share.circleInvitations()
        assertEquals(3, both.single { it.inviterId == mallory.id }.memberCount, "Mallory's invitation is her version")
        assertEquals(3, both.single { it.inviterId == admin.id }.memberCount, "the admin's is the circle without M")

        // The admin removes Mallory. Her version names the admin an admin, so by her own word she is out of it too.
        val v5 = CircleAdminPolicy.removeMember(v4, admin.id, mallory.id)!!
        assertIs<Outcome.Applied>(membership(admin, user, v5, now + 3))
        assertEquals(listOf(admin.id), user.share.circleInvitations().map { it.inviterId })
        assertEquals(v5, join(user, admin, now + 5))
        assertOut(user, "c1", mallory, admin)
        assertFalse(m.id in user.group("c1")!!.members)
    }

    // ------------------------------------------------------------------ what is taken away reaches every invitation

    @Test
    fun `what a co-admin removed in a change built on an older copy is gone from the invitation the user joins`() {
        val user = adult("user", 1); val s = adult("s", 3); val a = adult("a", 4); val c = adult("c", 5); val z = adult("z", 6)
        user.knows(s, a, c, z)
        // A and C run the circle. C made S an admin; S invites the user. A has not heard of S's role yet.
        val v5 = Group("c1", "Fotbal", a.id, a.id, setOf(a.id, c.id, s.id, z.id), 5L, admins = setOf(a.id, c.id))
        val v6 = CircleAdminPolicy.promoteAdmin(v5, c.id, s.id)!!
        val v7 = CircleAdminPolicy.addMember(v6, s.id, user.id)!!
        assertIs<Outcome.Applied>(changed(s, user, v6, v7, now))
        assertEquals(s.id, user.share.circleInvitations().single().inviterId)

        // A removes Z and adds the user, in a change built on the copy from before S was an admin.
        val byA = CircleAdminPolicy.addMember(CircleAdminPolicy.removeMember(v5, a.id, z.id)!!, a.id, user.id)!!
        assertIs<Outcome.Applied>(changed(a, user, v5, byA, now + 1))

        // Whichever invitation the user takes, Z is not in it: S's own version names A an admin.
        val waiting = user.share.circleInvitations()
        assertTrue(waiting.any { it.inviterId == s.id }, "S's invitation still waits")
        val joined = join(user, s, now + 5)
        assertFalse(z.id in joined.members, "Z was removed by an admin of this very version")
        assertEquals(setOf(a.id, c.id, s.id), joined.effectiveAdmins, "nobody lost a role by A's older copy")
        assertOut(user, "c1", z, a, c, s)
    }

    @Test
    fun `a member that left by its own message is gone from every invitation that lists it`() {
        val user = adult("user", 1); val admin = adult("admin", 3); val other = adult("other", 4); val m = adult("m", 5)
        user.knows(admin, other, m)
        // Two versions of an old circle wait, each from somebody who calls itself its admin; both list M.
        val one = Group("c1", "Fotbal", admin.id, admin.id, setOf(admin.id, m.id, user.id), 3L, admins = setOf(admin.id))
        val two = Group("c1", "Fotbal", other.id, other.id, setOf(other.id, m.id, user.id), 9L, admins = setOf(other.id))
        assertIs<Outcome.Applied>(membership(admin, user, one, now))
        assertIs<Outcome.Applied>(membership(other, user, two, now + 1))
        assertEquals(listOf(3, 3), user.share.circleInvitations().map { it.memberCount })

        // M leaves. Its phone sends that once; whichever version the user joins later, M is not in it.
        assertIs<Outcome.Applied>(changed(m, user, one, CircleAdminPolicy.leaveCircle(one, m.id)!!, now + 2))
        assertEquals(listOf(2, 2), user.share.circleInvitations().map { it.memberCount })
        assertFalse(m.id in join(user, admin, now + 5).members)
        val second = user.share.circleInvitations().single { it.inviterId == other.id }
        assertFalse(m.id in user.share.acceptCircleInvitation(second.id, now + 6).getOrThrow().members)
    }

    // ------------------------------------------------------------------ finding 4: a proven circle is never held up

    /** Mallory, a member of the founder's new circle, sends [target] her own version of it before the founder adds [target]. */
    private fun squatBeforeTheFounder(target: Party, admin: Party, mallory: Party, squat: (circleId: String) -> Group): String {
        val founded = admin.share.newCircle("Fotbal", setOf(mallory.id))
        assertTrue(CircleIds.isFounderBound(founded.id))
        admin.share.saveAndBroadcastGroup(founded)
        settle(now, admin, mallory)
        assertNotNull(mallory.group(founded.id), "precondition: Mallory is a member of the real circle")
        assertIs<Outcome.Applied>(own(mallory, target, squat(founded.id), now + 1))
        return founded.id
    }

    private fun assertFoundersCircleIsTakenAtOnce(squat: (circleId: String, user: Party, admin: Party, mallory: Party) -> Group) {
        val user = adult("user", 1); val admin = adult("admin", 3); val mallory = adult("mallory", 4)
        everyoneKnows(user, admin, mallory)
        val circleId = squatBeforeTheFounder(user, admin, mallory) { squat(it, user, admin, mallory) }
        assertEquals(mallory.id, user.share.circleInvitations().single().inviterId)
        assertNull(user.group(circleId))

        // The founder adds the user. Its signed history proves the circle: no question, and no part of Mallory's version.
        admin.share.addMemberToGroup(circleId, user.id).getOrThrow()
        assertTrue(deliver(admin, user, now + 2).all { it is Outcome.Applied })
        val stored = assertNotNull(user.group(circleId), "the founder's circle is on the phone without a question")
        assertEquals(setOf(admin.id), stored.effectiveAdmins)
        assertEquals(setOf(admin.id, mallory.id, user.id), stored.members)
        assertFalse(CircleAdminPolicy.hasAuthority(stored, mallory.id))
        assertTrue(user.share.circleInvitations().isEmpty(), "and Mallory's invitation is gone")
    }

    @Test
    fun `a proven circle is not held up by an invitation that lists its founder as a member`() =
        assertFoundersCircleIsTakenAtOnce { id, user, admin, mallory ->
            Group(id, "Fotbal", mallory.id, mallory.id, setOf(mallory.id, admin.id, user.id), 70, admins = setOf(mallory.id))
        }

    @Test
    fun `a proven circle is not merged into an invitation that lists its founder as a co-admin`() =
        assertFoundersCircleIsTakenAtOnce { id, user, admin, mallory ->
            Group(id, "Fotbal", mallory.id, mallory.id, setOf(mallory.id, admin.id, user.id, "eve"), 70, admins = setOf(mallory.id, admin.id))
        }

    @Test
    fun `a proven circle is not refused as old because an invitation offers its founder a handover`() =
        assertFoundersCircleIsTakenAtOnce { id, user, admin, mallory ->
            Group(
                id, "Fotbal", mallory.id, mallory.id, setOf(mallory.id, admin.id, user.id), 70, admins = setOf(mallory.id),
                pendingAdminHandover = AdminHandover(admin.id, mallory.id, now, now + day),
            )
        }

    private fun assertFoundersCircleReplacesWhatWaitsForTheGuardian(coAdmin: Boolean) {
        val child = Party("child", 1); val guardian = Party("guardian", 2); val admin = adult("admin", 3); val mallory = adult("mallory", 4)
        link(child, guardian); everyoneKnows(child, admin, mallory)
        val circleId = squatBeforeTheFounder(child, admin, mallory) { id ->
            val admins = if (coAdmin) setOf(mallory.id, admin.id) else setOf(mallory.id)
            Group(id, "Fotbal", mallory.id, mallory.id, setOf(mallory.id, admin.id, child.id, "eve"), 70, admins = admins)
        }
        // The child asks its guardian about Mallory's invitation; the request waits on the guardian's phone.
        val first = child.share.circleInvites().single()
        assertEquals(mallory.id, first.fromId)
        child.share.requestCircleMembership(first.group, MembershipAction.JOIN, now + 2, inviterId = first.fromId).getOrThrow()
        deliver(child, guardian, now + 3)
        assertEquals(1, guardian.share.pendingGuardianInboxNow().size)

        // The founder adds the child. The proven circle is neither refused nor mixed with Mallory's version: it is
        // what waits for the guardian now.
        admin.share.addMemberToGroup(circleId, child.id).getOrThrow()
        assertTrue(deliver(admin, child, now + 4).all { it is Outcome.Applied }, "the founder's circle is not refused")
        val waiting = child.share.circleInvites().single()
        assertEquals(admin.id, waiting.fromId)
        assertEquals(setOf(admin.id), waiting.group.effectiveAdmins)
        assertEquals(setOf(admin.id, mallory.id, child.id), waiting.group.members, "nobody from Mallory's version came along")
        assertNull(child.group(circleId))

        // The request about Mallory's version is void: a guardian that still approves it puts the child nowhere.
        deliver(child, guardian, now + 5)
        guardian.share.pendingGuardianInboxNow().forEach { guardian.share.decideConsent(it.requestId, true, now + 6) }
        deliver(guardian, child, now + 7)
        assertNull(child.group(circleId), "an approval of Mallory's version does not join the founder's circle")

        // Asked about the founder's circle, the guardian approves and the child is in it.
        val real = child.share.circleInvites().single()
        child.share.requestCircleMembership(real.group, MembershipAction.JOIN, now + 10, inviterId = real.fromId).getOrThrow()
        approveAll(child, guardian, now + 11)
        val stored = assertNotNull(child.group(circleId))
        assertEquals(setOf(admin.id), stored.effectiveAdmins)
        assertFalse("eve" in stored.members)
        assertFalse(CircleAdminPolicy.hasAuthority(stored, mallory.id))
    }

    @Test
    fun `on a minor's phone a proven circle takes the place of an invitation that lists its founder`() =
        assertFoundersCircleReplacesWhatWaitsForTheGuardian(coAdmin = false)

    @Test
    fun `on a minor's phone a proven circle is not merged into an invitation that names its founder a co-admin`() =
        assertFoundersCircleReplacesWhatWaitsForTheGuardian(coAdmin = true)
}
