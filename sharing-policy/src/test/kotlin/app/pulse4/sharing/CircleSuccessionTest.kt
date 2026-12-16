package app.pulse4.sharing

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Review B-13: a circle whose only admin is gone is taken over by a member, unless the admin keeps the role. */
class CircleSuccessionTest {
    private val day = 24L * 60 * 60 * 1000
    private val t0 = 1_800_000_000_000L
    private val circle = Group("c1", "Kruh", "alice", "alice", setOf("alice", "bob", "carol", "kid"), 4, admins = setOf("alice"), invited = setOf("kid"))

    @Test
    fun `a member can claim a circle only after its admins were silent for a month`() {
        assertFalse(CircleSuccession.mayClaim(circle, "bob", lastHeardFromAdminsMs = t0 - 29 * day, nowMs = t0))
        assertTrue(CircleSuccession.mayClaim(circle, "bob", lastHeardFromAdminsMs = t0 - 30 * day, nowMs = t0))
        // nobody who is an admin, invited, or not a member
        assertFalse(CircleSuccession.mayClaim(circle, "alice", null, t0))
        assertFalse(CircleSuccession.mayClaim(circle, "kid", null, t0))
        assertFalse(CircleSuccession.mayClaim(circle, "mallory", null, t0))
        val claimed = CircleSuccession.claim(circle, "bob", t0 - 40 * day, t0)!!
        assertEquals(AdminClaim("bob", t0, t0 + 14 * day), claimed.adminClaim)
        assertEquals(5L, claimed.version)
        // one open claim at a time
        assertFalse(CircleSuccession.mayClaim(claimed, "carol", null, t0))
    }

    @Test
    fun `other devices take a fresh claim from a plain member and nothing else`() {
        val claim = AdminClaim("bob", t0, t0 + CircleSuccession.WAIT_MS)
        val taken = CircleSuccessionCheck.acceptClaim(circle, claim, "bob", t0 + day)!!
        assertEquals(claim, taken.adminClaim)
        assertEquals(circle.members, taken.members)
        // the same claim again changes nothing
        assertEquals(taken, CircleSuccessionCheck.acceptClaim(taken, claim, "bob", t0 + 2 * day))
        // somebody else's name, a shorter wait, a claim from the future or from long ago: refused
        assertNull(CircleSuccessionCheck.acceptClaim(circle, claim, "carol", t0))
        assertNull(CircleSuccessionCheck.acceptClaim(circle, claim.copy(effectiveAtMs = t0 + day), "bob", t0))
        assertNull(CircleSuccessionCheck.acceptClaim(circle, claim, "bob", t0 - 2 * day))
        assertNull(CircleSuccessionCheck.acceptClaim(circle, claim, "bob", t0 + 8 * day))
        assertNull(CircleSuccessionCheck.acceptClaim(circle, AdminClaim("alice", t0, t0 + CircleSuccession.WAIT_MS), "alice", t0))
        // an op that claims and also changes members is no claim
        val sneaky = CircleOp(4, "x", removedMembers = setOf("carol"), claim = ClaimChange(claim))
        assertNull(CircleSuccessionCheck.claimIn(sneaky, "bob"))
        assertEquals(claim, CircleSuccessionCheck.claimIn(CircleOp(4, "x", claim = ClaimChange(claim)), "bob"))
    }

    @Test
    fun `of two open claims the earlier one stays and a kept claim can be followed by a new one`() {
        val bob = AdminClaim("bob", t0, t0 + CircleSuccession.WAIT_MS)
        val carol = AdminClaim("carol", t0 + 1, t0 + 1 + CircleSuccession.WAIT_MS)
        val withBob = CircleSuccessionCheck.acceptClaim(circle, bob, "bob", t0)!!
        assertEquals(withBob, CircleSuccessionCheck.acceptClaim(withBob, carol, "carol", t0 + 2))
        val withCarol = CircleSuccessionCheck.acceptClaim(circle, carol, "carol", t0)!!
        assertEquals(bob, CircleSuccessionCheck.acceptClaim(withCarol, bob, "bob", t0 + 2)!!.adminClaim)
        assertEquals(bob, CircleSuccessionCheck.resolve(carol, ClaimChange(bob)))
        val kept = CircleSuccession.keep(withBob, "alice")!!
        assertEquals("alice", kept.adminClaim!!.keptBy)
        assertNull(CircleSuccession.openClaim(kept))
        val later = AdminClaim("carol", t0 + 40 * day, t0 + 54 * day)
        assertEquals(later, CircleSuccessionCheck.acceptClaim(kept, later, "carol", t0 + 40 * day)!!.adminClaim)
        // a plain member cannot keep anything
        assertNull(CircleSuccession.keep(withBob, "carol"))
    }

    @Test
    fun `after the wait the claimant becomes the admin and the silent admin stays a member`() {
        val claimed = CircleSuccession.claim(circle, "bob", null, t0)!!
        assertNull(CircleSuccession.takeOver(claimed, "bob", t0 + 13 * day))
        val taken = CircleSuccession.takeOver(claimed, "bob", t0 + 14 * day)!!
        assertEquals(setOf("bob"), taken.effectiveAdmins)
        assertEquals("bob", taken.adminId)
        assertTrue("alice" in taken.members)
        assertEquals(mapOf("alice" to 1), taken.demotions)
        assertNull(taken.adminClaim)
        // a copy from before the takeover does not give the role back (review B-03)
        assertEquals(setOf("bob"), CircleHistory.join(circle, taken).effectiveAdmins)
        assertEquals(setOf("bob"), CircleHistory.join(taken, circle).effectiveAdmins)
    }

    @Test
    fun `another device takes the takeover only on the claim it knows or when the admins were silent there too`() {
        val claim = AdminClaim("bob", t0, t0 + CircleSuccession.WAIT_MS)
        val claimed = circle.copy(adminClaim = claim, version = 5)
        val at = t0 + 15 * day
        assertNotNull(CircleSuccessionCheck.acceptTakeover(claimed, claim, "bob", lastHeardFromAdminsMs = at - day, nowMs = at))
        // too early, or the claim was kept here
        assertNull(CircleSuccessionCheck.acceptTakeover(claimed, claim, "bob", null, t0 + 12 * day))
        assertNull(CircleSuccessionCheck.acceptTakeover(CircleSuccession.keep(claimed, "alice")!!, claim, "bob", null, at))
        // this device never saw the claim: it agrees only when it did not hear from alice since the claim either
        assertNotNull(CircleSuccessionCheck.acceptTakeover(circle, claim, "bob", lastHeardFromAdminsMs = t0 - 31 * day, nowMs = at))
        assertNull(CircleSuccessionCheck.acceptTakeover(circle, claim, "bob", lastHeardFromAdminsMs = t0 + day, nowMs = at))
        // another open claim here wins
        val carolFirst = circle.copy(adminClaim = AdminClaim("carol", t0 - 1, t0 - 1 + CircleSuccession.WAIT_MS))
        assertNull(CircleSuccessionCheck.acceptTakeover(carolFirst, claim, "bob", null, at))
    }

    @Test
    fun `claim, keep and takeover travel as changes and merge like any other`() {
        val claimed = CircleSuccession.claim(circle, "bob", null, t0)!!
        val kept = CircleSuccession.keep(claimed, "alice")!!
        val reclaimed = claimed.copy(adminClaim = AdminClaim("bob", t0 + 40 * day, t0 + 54 * day))
        val taken = CircleSuccession.takeOver(reclaimed, "bob", t0 + 55 * day)!!
        for ((base, updated) in listOf(circle to claimed, claimed to kept, reclaimed to taken)) {
            val op = CircleMerge.between(base, updated)
            assertEquals(updated.copy(version = base.version), CircleMerge.apply(base, op), "$base -> $updated")
        }
        val op = CircleMerge.between(reclaimed, taken)
        assertEquals(reclaimed.adminClaim, CircleSuccessionCheck.takeoverIn(op, "bob"))
        assertNull(CircleSuccessionCheck.takeoverIn(op, "carol"))
        assertNull(CircleSuccessionCheck.takeoverIn(CircleMerge.between(circle, claimed), "bob"))
        // an admin's later edit built on a copy from before the claim keeps the claim on a device that has it
        val addDave = CircleAdminPolicy.addMember(circle, "alice", "dave")!!
        val merged = CircleMerge.merge(claimed, false, addDave, CircleMerge.between(circle, addDave)).group
        assertEquals(claimed.adminClaim, merged.adminClaim)
        assertTrue("dave" in merged.members)
    }
}
