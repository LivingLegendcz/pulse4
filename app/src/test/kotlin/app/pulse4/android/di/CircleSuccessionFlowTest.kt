package app.pulse4.android.di

import app.pulse4.sharing.AgeState
import app.pulse4.sharing.Group
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Review B-13: a circle survives losing its admin; a sole admin is asked to name a co-admin. Real Room devices. */
class CircleSuccessionFlowTest : ConsentWorld() {
    private val day = 24L * 60 * 60 * 1000

    private fun adult(name: String, seed: Int) = Party(name, seed).also { assertTrue(it.share.declareAge(AgeState.ADULT, now)) }

    private fun everyoneKnows(vararg parties: Party) = parties.forEach { p -> p.knows(*parties.filter { it !== p }.toTypedArray()) }

    private fun circleOf(admin: Party, vararg others: Party): Group {
        everyoneKnows(admin, *others)
        val g = Group("c1", "Fotbal", admin.id, admin.id, setOf(admin.id) + others.map { it.id }, 1L, admins = setOf(admin.id))
        admin.share.saveAndBroadcastGroup(g)
        settle(now, admin, *others)
        return g
    }

    @Test
    fun `a circle whose admin lost the phone is taken over by a member after the wait`() {
        val alice = adult("alice", 3); val bob = adult("bob", 4); val carol = adult("carol", 5)
        circleOf(alice, bob, carol)
        assertEquals(SuccessionView.None, bob.share.succession.view(bob.group("c1")!!, bob.id, now + 10 * day))

        // a month without a word from alice: bob may claim the circle, and carol sees the claim
        val later = now + 31 * day
        assertIs<SuccessionView.MayClaim>(bob.share.succession.view(bob.group("c1")!!, bob.id, later))
        bob.share.succession.claim("c1", bob.id, later).getOrThrow()
        settle(later, bob, carol)
        assertEquals(bob.id, carol.group("c1")!!.adminClaim?.claimantId)
        assertIs<SuccessionView.Claimed>(carol.share.succession.view(carol.group("c1")!!, carol.id, later))

        // nothing happens before the wait is over; then bob's phone takes over by itself
        bob.share.planAndEnqueue(later + 10 * day)
        assertEquals(setOf(alice.id), bob.group("c1")!!.effectiveAdmins)
        val due = later + 16 * day
        bob.share.planAndEnqueue(due)
        settle(due, bob, carol)
        for (p in listOf(bob, carol)) {
            val g = p.group("c1")!!
            assertEquals(setOf(bob.id), g.effectiveAdmins, p.id)
            assertTrue(alice.id in g.members, "the silent admin stays a member")
            assertNull(g.adminClaim)
        }
        // the new admin runs the circle: carol takes its edits
        bob.share.removeMemberFromGroup(bob.group("c1")!!, alice.id).getOrThrow()
        settle(due + 1, bob, carol)
        assertEquals(setOf(bob.id, carol.id), carol.group("c1")!!.members)
    }

    /** Bob claimed the circle a month after alice went silent and took it over 16 days later; carol follows. */
    private fun takenOverByBob(alice: Party, bob: Party, carol: Party): Long {
        circleOf(alice, bob, carol)
        val later = now + 31 * day
        bob.share.succession.claim("c1", bob.id, later).getOrThrow()
        settle(later, bob, carol)
        val due = later + 16 * day
        bob.share.planAndEnqueue(due)
        settle(due, bob, carol)
        assertEquals(setOf(bob.id), carol.group("c1")!!.effectiveAdmins, "precondition: carol follows bob")
        return due
    }

    @Test
    fun `an admin whose phone comes back is shown the claim and follows the takeover when it lets the time pass`() {
        val alice = adult("alice", 3); val bob = adult("bob", 4); val carol = adult("carol", 5)
        val due = takenOverByBob(alice, bob, carol)
        // alice's phone comes back a day after the takeover. It used to drop her admin role at once, on bob's word
        // alone; a member with a changed app could do that to any admin with a single message.
        settle(due + day, alice, bob, carol)
        assertEquals(setOf(alice.id), alice.group("c1")!!.effectiveAdmins, "alice's own phone does not take bob's word for it")
        val seen = alice.share.succession.view(alice.group("c1")!!, alice.id, due + day)
        assertTrue(seen is SuccessionView.Claimed && seen.canKeep, "she is shown the claim: $seen")

        // bob's phone repeats the circle every week; a week after she saw the claim is too early
        bob.share.planAndEnqueue(due + 8 * day)
        settle(due + 8 * day, alice, bob, carol)
        assertEquals(setOf(alice.id), alice.group("c1")!!.effectiveAdmins)
        // two weeks after: she did not keep the role, so her phone follows like the others did
        bob.share.planAndEnqueue(due + 15 * day)
        settle(due + 15 * day, alice, bob, carol)
        for (p in listOf(alice, bob, carol)) assertEquals(setOf(bob.id), p.group("c1")!!.effectiveAdmins, p.name)
        assertTrue(alice.id in alice.group("c1")!!.members)
    }

    @Test
    fun `an admin that keeps the role after the claimant took over gets the circle back`() {
        val alice = adult("alice", 3); val bob = adult("bob", 4); val carol = adult("carol", 5)
        val due = takenOverByBob(alice, bob, carol)
        settle(due + day, alice, bob, carol)
        // alice is back and keeps the role. Bob's and carol's phones follow bob already, so her word alone would
        // change nothing there: bob's phone gives the circle back.
        alice.share.succession.keep("c1", alice.id, due + 2 * day).getOrThrow()
        deliver(alice, bob, due + 2 * day)
        deliver(alice, carol, due + 2 * day)
        assertEquals(setOf(bob.id), carol.group("c1")!!.effectiveAdmins, "carol takes it from bob, not from alice")
        // The circle of this test is older than the signed history. Carol's phone followed the takeover itself, so
        // it does not ask her to switch to "another version" when alice's phone still sends the circle as admin:
        // saying yes used to make bob's phone drop carol from the circle.
        assertEquals(emptyList(), carol.share.circleInvitations())
        assertTrue(carol.id in carol.group("c1")!!.members && carol.id in bob.group("c1")!!.members)
        bob.share.planAndEnqueue(due + 3 * day)
        deliver(bob, carol, due + 3 * day)
        deliver(bob, alice, due + 3 * day)
        settle(due + 3 * day, alice, bob, carol)
        for (p in listOf(alice, bob, carol)) {
            assertEquals(setOf(alice.id), p.group("c1")!!.effectiveAdmins, p.name)
            assertTrue(bob.id in p.group("c1")!!.members, "bob stays a member")
        }
        // alice runs the circle again and everybody takes her changes
        alice.share.removeMemberFromGroup(alice.group("c1")!!, carol.id).getOrThrow()
        settle(due + 4 * day, alice, bob, carol)
        assertEquals(setOf(alice.id, bob.id), bob.group("c1")!!.members)
        // bob's phone has nothing left to repeat
        assertNull(bob.share.succession.takeoverBasis(bob.group("c1")!!, bob.id))
    }

    @Test
    fun `a member's phone passes the claim on to the admin the claimant left out`() {
        val alice = adult("alice", 3); val bob = adult("bob", 4); val carol = adult("carol", 5)
        circleOf(alice, bob, carol)
        val later = now + 31 * day
        bob.share.succession.claim("c1", bob.id, later).getOrThrow()
        // bob's claim reaches carol only (a changed app could send it to the members alone)
        deliver(bob, carol, later)
        assertEquals(bob.id, carol.group("c1")!!.adminClaim?.claimantId, "precondition: carol stored the claim")
        deliver(carol, alice, later + 1)
        val seen = alice.share.succession.view(alice.group("c1")!!, alice.id, later + 1)
        assertTrue(seen is SuccessionView.Claimed && seen.canKeep, "alice hears of the claim from carol: $seen")
        // she keeps the role, and bob's takeover is refused by carol
        alice.share.succession.keep("c1", alice.id, later + day).getOrThrow()
        settle(later + day, alice, carol)
        bob.share.planAndEnqueue(later + 16 * day)
        deliver(bob, carol, later + 16 * day)
        assertEquals(setOf(alice.id), carol.group("c1")!!.effectiveAdmins)
    }

    @Test
    fun `a member that still hears the admin refuses a claim and a minor cannot claim at all`() {
        val alice = adult("alice", 3); val bob = adult("bob", 4); val carol = adult("carol", 5)
        circleOf(alice, bob, carol)
        // carol heard from alice ten days ago; bob's changed app claims anyway
        settle(now + 21 * day, alice, carol)
        alice.share.saveAndBroadcastGroup(alice.group("c1")!!.let { it.copy(name = "Fotbal B", version = it.version + 1) })
        deliver(alice, carol, now + 21 * day)
        val later = now + 31 * day
        bob.share.succession.claim("c1", bob.id, later).getOrThrow()
        deliver(bob, carol, later)
        assertNull(carol.group("c1")!!.adminClaim, "carol's phone heard alice within the month")
        // a minor's phone offers no claim and makes none
        val kid = Party("kid", 9).also { assertTrue(it.share.declareAge(AgeState.MINOR, now)) }
        val refused = kid.share.succession.claim("c1", kid.id, later).exceptionOrNull()
        assertEquals(SuccessionRefusal.NOT_ADULT, (refused as? SuccessionRefused)?.reason)
    }

    @Test
    fun `an admin that erases its data hands the circle to a member it paired with, and the others take it`() {
        val alice = adult("alice", 3); val bob = adult("bob", 4); val carol = adult("carol", 5)
        circleOf(alice, bob, carol)
        // alice never paired with carol: an admin that left meanwhile added her, and alice only has the key it passed on
        alice.db.contacts().delete(carol.id)
        assertEquals(bob.id, alice.share.succession.successorFor(alice.group("c1")!!, alice.id), "the member alice knows in person")
        alice.knows(carol)
        val after = alice.share.leaveCircle("c1", handOver = true).getOrThrow()
        val heir = after.effectiveAdmins.single()
        settle(now + 1, alice, bob, carol)
        for (p in listOf(bob, carol)) {
            assertEquals(setOf(heir), p.group("c1")!!.effectiveAdmins, p.name)
            assertEquals(setOf(bob.id, carol.id), p.group("c1")!!.members, p.name)
        }
    }

    @Test
    fun `an admin that erases its data does not leave the circle to a child`() {
        val alice = adult("alice", 3); val kid = Party("kid", 9)
        link(kid, alice)
        val g = Group("c1", "Rodina", alice.id, alice.id, setOf(alice.id, kid.id), 1L, admins = setOf(alice.id))
        alice.share.saveAndBroadcastGroup(g)
        assertNull(alice.share.succession.successorFor(g, alice.id))
        val after = alice.share.leaveCircle("c1", handOver = true).getOrThrow()
        assertTrue(after.dissolved, "nobody is left to run it: $after")
    }

    @Test
    fun `an admin who is still there keeps the role and the claim ends`() {
        val alice = adult("alice", 3); val bob = adult("bob", 4); val carol = adult("carol", 5)
        circleOf(alice, bob, carol)
        val later = now + 31 * day
        bob.share.succession.claim("c1", bob.id, later).getOrThrow()
        settle(later, alice, bob, carol)
        val seen = alice.share.succession.view(alice.group("c1")!!, alice.id, later)
        assertTrue(seen is SuccessionView.Claimed && seen.canKeep, "$seen")
        alice.share.succession.keep("c1", alice.id, later + day).getOrThrow()
        settle(later + day, alice, bob, carol)
        bob.share.planAndEnqueue(later + 20 * day)
        settle(later + 20 * day, alice, bob, carol)
        for (p in listOf(alice, bob, carol)) assertEquals(setOf(alice.id), p.group("c1")!!.effectiveAdmins, p.id)
        // alice was heard from just now: bob cannot claim again
        assertEquals(SuccessionView.None, bob.share.succession.view(bob.group("c1")!!, bob.id, later + 20 * day))
    }

    @Test
    fun `a sole admin is asked to name a co-admin until it does or says not now`() {
        val alice = adult("alice", 3); val bob = adult("bob", 4); val carol = adult("carol", 5)
        circleOf(alice, bob, carol)
        assertEquals(SuccessionView.NameCoAdmin, alice.share.succession.view(alice.group("c1")!!, alice.id, now))
        alice.share.promoteCircleAdmin("c1", bob.id).getOrThrow()
        assertEquals(SuccessionView.None, alice.share.succession.view(alice.group("c1")!!, alice.id, now))
        alice.share.demoteCircleAdmin("c1", bob.id).getOrThrow()
        assertEquals(SuccessionView.NameCoAdmin, alice.share.succession.view(alice.group("c1")!!, alice.id, now))
        alice.share.succession.dismissCoAdminPrompt("c1")
        assertEquals(SuccessionView.None, alice.share.succession.view(alice.group("c1")!!, alice.id, now))
    }
}
