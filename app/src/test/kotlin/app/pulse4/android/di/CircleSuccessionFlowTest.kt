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

    @Test
    fun `an admin whose phone comes back learns who runs the circle now`() {
        val alice = adult("alice", 3); val bob = adult("bob", 4); val carol = adult("carol", 5)
        circleOf(alice, bob, carol)
        val later = now + 31 * day
        bob.share.succession.claim("c1", bob.id, later).getOrThrow()
        settle(later, bob, carol)
        val due = later + 16 * day
        bob.share.planAndEnqueue(due)
        settle(due, bob, carol)
        settle(due + day, alice, bob, carol)
        assertEquals(setOf(bob.id), alice.group("c1")!!.effectiveAdmins)
        assertTrue(alice.id in alice.group("c1")!!.members)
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
