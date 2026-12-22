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

    /** Carol's device: when it last heard from alice, and when it first stored the claim that is judged. */
    private fun carol(heard: Long?, seen: Long? = null) = SuccessionWitness("carol", heard, seen)

    /** Alice's own device (the admin). */
    private fun alice(seen: Long? = null) = SuccessionWitness("alice", null, seen)
    private val wait = CircleSuccession.WAIT_MS

    @Test
    fun `other devices take a claim from a plain member and nothing else`() {
        val claim = AdminClaim("bob", t0, t0 + wait)
        val silent = carol(heard = t0 - 31 * day)
        val taken = CircleSuccessionCheck.acceptClaim(circle, claim, "bob", silent, t0 + day)!!
        assertEquals(claim, taken.adminClaim)
        assertEquals(circle.members, taken.members)
        // the same claim again changes nothing
        assertEquals(taken, CircleSuccessionCheck.acceptClaim(taken, claim, "bob", silent, t0 + 2 * day))
        // a shorter wait, a claim from the future, a claim of an admin: refused
        assertNull(CircleSuccessionCheck.acceptClaim(circle, claim.copy(effectiveAtMs = t0 + day), "bob", silent, t0))
        assertNull(CircleSuccessionCheck.acceptClaim(circle, claim, "bob", silent, t0 - 2 * day))
        assertNull(CircleSuccessionCheck.acceptClaim(circle, AdminClaim("alice", t0, t0 + wait), "alice", silent, t0))
        // an op that claims and also changes members is no claim
        val sneaky = CircleOp(4, "x", removedMembers = setOf("carol"), claim = ClaimChange(claim))
        assertNull(CircleSuccessionCheck.claimIn(sneaky, "bob"))
        assertEquals(claim, CircleSuccessionCheck.claimIn(CircleOp(4, "x", claim = ClaimChange(claim)), "bob"))
    }

    @Test
    fun `a device that heard from an admin within the month refuses the claim whatever the claimant says`() {
        val claim = AdminClaim("bob", t0, t0 + wait)
        assertNull(CircleSuccessionCheck.acceptClaim(circle, claim, "bob", carol(heard = t0 - 29 * day), t0))
        assertNotNull(CircleSuccessionCheck.acceptClaim(circle, claim, "bob", carol(heard = t0 - 30 * day), t0))
        // it never took a message from alice: nothing speaks against the claim; alice still gets her time here
        assertNotNull(CircleSuccessionCheck.acceptClaim(circle, claim, "bob", carol(heard = null), t0))
        // a claim that arrives late is stored too: the wait starts on this device when it arrives
        assertNotNull(CircleSuccessionCheck.acceptClaim(circle, claim, "bob", carol(heard = t0 - 31 * day), t0 + 10 * day))
        // the admin's own device shows every claim, also a late one: its user decides
        assertNotNull(CircleSuccessionCheck.acceptClaim(circle, claim, "bob", alice(), t0 + 10 * day))
    }

    @Test
    fun `a member passes a claim on to the admin and to nobody else`() {
        val claim = AdminClaim("bob", t0, t0 + wait)
        val op = CircleOp(4, "x", claim = ClaimChange(claim))
        assertEquals(claim, CircleSuccessionCheck.passedOnClaimIn(op, "carol"))
        assertNull(CircleSuccessionCheck.passedOnClaimIn(op, "bob"), "the claimant's own claim is no passed-on one")
        // carol tells alice that bob claims the circle: alice's device stores it
        assertEquals(claim, CircleSuccessionCheck.acceptClaim(circle, claim, "carol", alice(), t0)!!.adminClaim)
        // nobody takes somebody else's claim from a member on a member's device, or from a stranger
        assertNull(CircleSuccessionCheck.acceptClaim(circle, claim, "carol", SuccessionWitness("bob", null), t0))
        assertNull(CircleSuccessionCheck.acceptClaim(circle, claim, "mallory", alice(), t0))
        assertNull(CircleSuccessionCheck.acceptClaim(circle, claim, "kid", alice(), t0), "an invited member passes nothing on")
    }

    @Test
    fun `of two open claims the earlier one stays and a kept claim can be followed by a new one`() {
        val never = carol(heard = null)
        val bob = AdminClaim("bob", t0, t0 + wait)
        val carol = AdminClaim("carol", t0 + 1, t0 + 1 + wait)
        val withBob = CircleSuccessionCheck.acceptClaim(circle, bob, "bob", never, t0)!!
        assertEquals(withBob, CircleSuccessionCheck.acceptClaim(withBob, carol, "carol", never, t0 + 2))
        val withCarol = CircleSuccessionCheck.acceptClaim(circle, carol, "carol", never, t0)!!
        assertEquals(bob, CircleSuccessionCheck.acceptClaim(withCarol, bob, "bob", never, t0 + 2)!!.adminClaim)
        assertEquals(bob, CircleSuccessionCheck.resolve(carol, ClaimChange(bob)))
        val kept = CircleSuccession.keep(withBob, "alice")!!
        assertEquals("alice", kept.adminClaim!!.keptBy)
        assertNull(CircleSuccession.openClaim(kept))
        val later = AdminClaim("carol", t0 + 40 * day, t0 + 54 * day)
        assertEquals(later, CircleSuccessionCheck.acceptClaim(kept, later, "carol", never, t0 + 40 * day)!!.adminClaim)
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
    fun `another device follows a takeover only after it has known the claim for the whole wait itself`() {
        val claim = AdminClaim("bob", t0, t0 + wait)
        val claimed = circle.copy(adminClaim = claim, version = 5)
        val at = t0 + 15 * day
        // stored when it was made: the wait is over. That alice's phone was heard from meanwhile changes nothing,
        // only her keeping the role does
        assertNotNull(CircleSuccessionCheck.acceptTakeover(claimed, claim, "bob", carol(heard = at - day, seen = t0), at))
        // too early by the claimant's own date, or the claim was kept here
        assertNull(CircleSuccessionCheck.acceptTakeover(claimed, claim, "bob", carol(null, seen = t0), t0 + 12 * day))
        assertNull(CircleSuccessionCheck.acceptTakeover(CircleSuccession.keep(claimed, "alice")!!, claim, "bob", carol(null, seen = t0), at))
        // the claim reached this device five days late: it follows five days later, not before
        assertNull(CircleSuccessionCheck.acceptTakeover(claimed, claim, "bob", carol(null, seen = t0 + 5 * day), at))
        assertNotNull(CircleSuccessionCheck.acceptTakeover(claimed, claim, "bob", carol(null, seen = t0 + 5 * day), t0 + 18 * day))
        // this device never stored the claim: it does not follow, however long alice was silent
        assertNull(CircleSuccessionCheck.acceptTakeover(circle, claim, "bob", carol(heard = t0 - 300 * day), at))
        // another open claim here wins
        val carolFirst = circle.copy(adminClaim = AdminClaim("carol", t0 - 1, t0 - 1 + wait))
        assertNull(CircleSuccessionCheck.acceptTakeover(carolFirst, claim, "bob", carol(null), at))
        // a circle none of whose admins is a member any more is taken at once
        val orphan = circle.copy(members = circle.members - "alice")
        assertNotNull(CircleSuccessionCheck.acceptTakeover(orphan, claim, "bob", carol(null), at))
    }

    @Test
    fun `a claimant that writes an older date into its claim does not shorten the wait for the others`() {
        // bob really claims at t0 but dates the claim eight days back, so that by its dates the wait ends in six days
        val backdated = AdminClaim("bob", t0 - 8 * day, t0 - 8 * day + wait)
        val stored = CircleSuccessionCheck.acceptClaim(circle, backdated, "bob", carol(heard = t0 - 31 * day), t0)!!
        val seen = carol(heard = t0 - 31 * day, seen = t0)
        assertNull(CircleSuccessionCheck.acceptTakeover(stored, backdated, "bob", seen, t0 + 7 * day))
        assertNull(CircleSuccessionCheck.acceptTakeover(stored, backdated, "bob", seen, t0 + 12 * day))
        // one day of clock difference is tolerated, no more
        assertNotNull(CircleSuccessionCheck.acceptTakeover(stored, backdated, "bob", seen, t0 + 13 * day))
        // the admin's own device counts the same way, and never follows a takeover whose claim it was not shown
        val shown = CircleSuccessionCheck.acceptClaim(circle, backdated, "bob", alice(), t0)!!
        assertNull(CircleSuccessionCheck.acceptTakeover(shown, backdated, "bob", alice(seen = t0), t0 + 7 * day))
        assertNull(CircleSuccessionCheck.acceptTakeover(circle, backdated, "bob", alice(), t0 + 7 * day))
        assertNotNull(CircleSuccessionCheck.acceptTakeover(shown, backdated, "bob", alice(seen = t0), t0 + 13 * day))
    }

    @Test
    fun `an admin that kept the role too late for the claimant's phone gets the circle back`() {
        val claimed = CircleSuccession.claim(circle, "bob", null, t0)!!
        val taken = CircleSuccession.takeOver(claimed, "bob", t0 + 15 * day)!!
        val kept = CircleSuccession.keep(claimed, "alice")!!
        assertEquals(kept.adminClaim, CircleSuccessionCheck.keepIn(CircleMerge.between(claimed, kept), "alice"))
        assertNull(CircleSuccessionCheck.keepIn(CircleMerge.between(claimed, kept), "carol"))
        val back = CircleSuccession.giveBack(taken, "bob", setOf("alice"))!!
        assertEquals(setOf("alice"), back.effectiveAdmins)
        assertEquals("alice", back.adminId)
        assertTrue("bob" in back.members)
        assertEquals(taken.version + 1, back.version)
        // the phones that followed bob take it as an admin's change; a copy from before does not undo it
        assertEquals(back.copy(version = taken.version), CircleMerge.apply(taken, CircleMerge.between(taken, back)))
        assertEquals(setOf("alice"), CircleHistory.join(taken, back).effectiveAdmins)
        assertEquals(setOf("alice"), CircleHistory.join(back, kept).effectiveAdmins)
        // only somebody the takeover replaced gets it back, and only from the admin
        assertNull(CircleSuccession.giveBack(taken, "bob", setOf("carol")))
        assertNull(CircleSuccession.giveBack(taken, "carol", setOf("alice")))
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
