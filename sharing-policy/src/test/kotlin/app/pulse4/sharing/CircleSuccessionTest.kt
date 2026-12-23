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

    /**
     * Carol's device: when it last heard from alice, since when it holds the claim that is judged, and since when it
     * holds the open claim of its stored copy.
     */
    private fun carol(heard: Long?, seen: Long? = null, held: Long? = null) = SuccessionWitness("carol", heard, seen, held)

    /** Alice's own device (the admin); [crossed]: when bob's takeover reached it and found it away. */
    private fun alice(seen: Long? = null, crossed: Long? = null) = SuccessionWitness("alice", null, seen, takeoverCrossedAtMs = crossed)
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
    fun `of two claims that cross the same one stays everywhere and a kept claim can be followed by a new one`() {
        val never = carol(heard = null)
        val bob = AdminClaim("bob", t0, t0 + wait)
        val carol = AdminClaim("carol", t0 + 1, t0 + 1 + wait)
        val withBob = CircleSuccessionCheck.acceptClaim(circle, bob, "bob", never, t0)!!
        // carol's claim arrives a moment after bob's was stored: bob's stays (the smaller id)
        assertEquals(withBob, CircleSuccessionCheck.acceptClaim(withBob, carol, "carol", carol(null, held = t0), t0 + 2))
        // the other way round on another phone: bob's claim arrives second and replaces carol's there
        val withCarol = CircleSuccessionCheck.acceptClaim(circle, carol, "carol", never, t0)!!
        assertEquals(bob, CircleSuccessionCheck.acceptClaim(withCarol, bob, "bob", carol(null, held = t0), t0 + 2)!!.adminClaim)
        val kept = CircleSuccession.keep(withBob, "alice")!!
        assertEquals("alice", kept.adminClaim!!.keptBy)
        assertNull(CircleSuccession.openClaim(kept))
        val later = AdminClaim("carol", t0 + 40 * day, t0 + 54 * day)
        assertEquals(later, CircleSuccessionCheck.acceptClaim(kept, later, "carol", never, t0 + 40 * day)!!.adminClaim)
        // a plain member cannot keep anything
        assertNull(CircleSuccession.keep(withBob, "carol"))
    }

    /** Erin's device, a member that only watches: since when it holds the judged claim and the claim of its copy. */
    private fun erin(seen: Long? = null, held: Long? = null) = SuccessionWitness("erin", null, seen, held)
    private val five = circle.copy(members = circle.members + "dave" + "erin")

    /** Ninth audit, finding 23: the date a claimant writes into its claim does not decide between two claims. */
    @Test
    fun `a claim dated back does not push out the claim a device already holds`() {
        val honest = AdminClaim("dave", t0, t0 + wait)
        val held = CircleSuccessionCheck.acceptClaim(five, honest, "dave", erin(), t0)!!
        // carol's changed app sees dave's claim and dates its own a week before it
        val backdated = AdminClaim("carol", t0 - 7 * day, t0 - 7 * day + wait)
        // after the crossing time the claim this phone holds stays, whoever claims and whatever date it names.
        // The earlier date used to win at any time, and dave's takeover was then refused
        val after = t0 + CircleSuccession.CROSSING_MS
        assertEquals(held, CircleSuccessionCheck.acceptClaim(held, backdated, "carol", erin(held = t0), after))
        assertNotNull(CircleSuccessionCheck.acceptTakeover(held, honest, "dave", erin(seen = t0, held = t0), t0 + 14 * day))
        // while dave's claim is new here, two claims may have crossed. Then the same one has to stay on every
        // phone: the one of the member with the smaller id, here carol, whatever date either claim names
        val crossing = erin(held = t0)
        assertEquals(backdated, CircleSuccessionCheck.acceptClaim(held, backdated, "carol", crossing, t0 + day)!!.adminClaim)
        val plain = AdminClaim("carol", t0 + day, t0 + day + wait)
        assertEquals(plain, CircleSuccessionCheck.acceptClaim(held, plain, "carol", crossing, t0 + day)!!.adminClaim)
        // dave's id is the larger one: his claim never replaces carol's, however far back he dates it
        val withCarol = CircleSuccessionCheck.acceptClaim(five, plain, "carol", erin(), t0 + day)!!
        val daveBack = AdminClaim("dave", t0 - 30 * day, t0 - 30 * day + wait)
        assertEquals(withCarol, CircleSuccessionCheck.acceptClaim(withCarol, daveBack, "dave", erin(held = t0 + day), t0 + 2 * day))
        // a phone that does not know since when it holds the claim keeps it
        assertEquals(held, CircleSuccessionCheck.acceptClaim(held, backdated, "carol", erin(), t0 + day))
    }

    @Test
    fun `a claim nobody acted on for four weeks stops standing in another member's way`() {
        val first = AdminClaim("carol", t0, t0 + wait)
        val held = CircleSuccessionCheck.acceptClaim(five, first, "carol", erin(), t0)!!
        val second = AdminClaim("dave", t0 + 20 * day, t0 + 20 * day + wait)
        val since = erin(held = t0)
        assertEquals(held, CircleSuccessionCheck.acceptClaim(held, second, "dave", since, t0 + 27 * day), "carol may still take over")
        assertEquals(second, CircleSuccessionCheck.acceptClaim(held, second, "dave", since, t0 + 28 * day)!!.adminClaim)
        // a claim of somebody who is no plain member any more stands in nobody's way at all
        val gone = held.copy(members = held.members - "carol")
        assertEquals(second, CircleSuccessionCheck.acceptClaim(gone, second, "dave", since, t0 + 20 * day)!!.adminClaim)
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
        // stored when it was made: the wait is over, and alice was last heard from before the claim
        assertNotNull(CircleSuccessionCheck.acceptTakeover(claimed, claim, "bob", carol(heard = t0 - day, seen = t0), at))
        // tenth audit (6, 7): alice's phone was heard from meanwhile, so the claim leads nowhere here, keep or not
        assertNull(CircleSuccessionCheck.acceptTakeover(claimed, claim, "bob", carol(heard = at - day, seen = t0), at))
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
        // Tenth audit, follow-up: on the admin's own device the wait counts only after a takeover that found it away,
        // and from that moment. (This line used to expect it to follow thirteen days after it stored the claim,
        // also when it was there all along; see the next test.)
        assertNull(CircleSuccessionCheck.acceptTakeover(shown, backdated, "bob", alice(seen = t0), t0 + 13 * day))
        assertNull(CircleSuccessionCheck.acceptTakeover(shown, backdated, "bob", alice(seen = t0, crossed = t0), t0 + 7 * day))
        assertNotNull(CircleSuccessionCheck.acceptTakeover(shown, backdated, "bob", alice(seen = t0, crossed = t0), t0 + 14 * day))
    }

    /** Tenth audit, follow-up to 6 and 7: the admin's own device. */
    @Test
    fun `the admin's own device does not follow a takeover because its wait ran out, only one that found it away`() {
        val claim = AdminClaim("bob", t0, t0 + wait)
        val shown = CircleSuccessionCheck.acceptClaim(circle, claim, "bob", alice(), t0)!!
        // alice's phone was there when the claim came and holds it ever since: that is her answer, however long it lasts
        for (after in listOf(13L, 15L, 16L, 30L, 200L)) {
            assertNull(CircleSuccessionCheck.acceptTakeover(shown, claim, "bob", alice(seen = t0), t0 + after * day), "after $after days")
        }
        // a member's device that heard nothing of alice in that time follows, as before
        assertNotNull(CircleSuccessionCheck.acceptTakeover(shown, claim, "bob", carol(heard = t0 - 40 * day, seen = t0), t0 + 15 * day))
        // her phone came back to a takeover that was already made: she has the wait to keep the role, then it follows
        val back = alice(seen = t0 + 20 * day, crossed = t0 + 20 * day)
        assertNull(CircleSuccessionCheck.acceptTakeover(shown, claim, "bob", back, t0 + 27 * day))
        assertNull(CircleSuccessionCheck.acceptTakeover(shown, claim, "bob", back, t0 + 34 * day - 1), "her own clock: the whole wait")
        assertEquals(setOf("bob"), CircleSuccessionCheck.acceptTakeover(shown, claim, "bob", back, t0 + 34 * day)?.effectiveAdmins)
        // it held the claim before it went away: the wait still counts from the takeover that found it away
        val wentAway = alice(seen = t0, crossed = t0 + 20 * day)
        assertNull(CircleSuccessionCheck.acceptTakeover(shown, claim, "bob", wentAway, t0 + 27 * day), "not from when it stored the claim")
        assertNotNull(CircleSuccessionCheck.acceptTakeover(shown, claim, "bob", wentAway, t0 + 34 * day))
        // a takeover that found it away at an earlier time says nothing about the time the claim is held now
        assertNull(CircleSuccessionCheck.acceptTakeover(shown, claim, "bob", alice(seen = t0 + 20 * day, crossed = t0 + 19 * day), t0 + 40 * day))
        // and a co-admin that was heard from meanwhile ends it there too
        val two = shown.copy(admins = setOf("alice", "carol"))
        val heardCarol = SuccessionWitness("alice", t0 + 25 * day, t0 + 20 * day, takeoverCrossedAtMs = t0 + 20 * day)
        assertNull(CircleSuccessionCheck.acceptTakeover(two, claim, "bob", heardCarol, t0 + 34 * day))
    }

    @Test
    fun `a takeover finds an admin's device away only when it was not there for the wait before it came`() {
        val never: (Long) -> Long? = { null }
        fun thereAt(vararg at: Long): (Long) -> Long? = { before -> at.filter { it < before }.maxOrNull() }
        assertTrue(CircleSuccessionCheck.wasAway(t0, never), "a device that knows of no time it was there")
        assertTrue(CircleSuccessionCheck.wasAway(t0, thereAt(t0 - 40 * day)))
        assertTrue(CircleSuccessionCheck.wasAway(t0, thereAt(t0 - wait)))
        // the device was there within the time every device waits: the members would have told it, and heard it
        assertFalse(CircleSuccessionCheck.wasAway(t0, thereAt(t0 - wait + 1)))
        assertFalse(CircleSuccessionCheck.wasAway(t0, thereAt(t0 - 40 * day, t0 - 4 * day)))
        assertFalse(CircleSuccessionCheck.wasAway(t0, thereAt(t0 - 3 * day - 1)))
        // what it did in the last three days is the return itself
        assertTrue(CircleSuccessionCheck.wasAway(t0, thereAt(t0 - 40 * day, t0 - 3 * day, t0 - day, t0 - 1)))
        assertFalse(CircleSuccessionCheck.wasAway(t0, thereAt(t0 - 5 * day, t0 - day)))
    }

    @Test
    fun `on an admin's own device a claim is shown for the wait and then over, unless a takeover found the device away`() {
        fun thereDaily(from: Long, to: Long): (Long) -> Long? = { before -> generateSequence(from) { it + day }.takeWhile { it <= to && it < before }.lastOrNull() }
        val there = thereDaily(t0 - 60 * day, t0 + 400 * day)
        fun at(seen: Long?, crossed: Long?, now: Long, th: (Long) -> Long? = there) = CircleSuccessionCheck.onAdminsDevice(seen, crossed, now, th)
        assertEquals(ClaimOnAdminsDevice.ANSWERED, at(t0, null, t0))
        assertEquals(ClaimOnAdminsDevice.ANSWERED, at(t0, null, t0 + wait - 1))
        assertEquals(ClaimOnAdminsDevice.OVER, at(t0, null, t0 + wait))
        assertEquals(ClaimOnAdminsDevice.TAKEOVER_WAITS, at(t0, t0, t0 + 300 * day))
        assertEquals(t0 + wait, CircleSuccessionCheck.followsAtMs(t0, t0))
        assertEquals(t0 + 5 * day + wait, CircleSuccessionCheck.followsAtMs(t0, t0 + 5 * day), "the wait counts from the takeover that found it away")
        // a mark from an earlier time the claim was held does not count; a device that knows no time has not waited
        assertEquals(ClaimOnAdminsDevice.OVER, at(t0, t0 - 1, t0 + wait))
        assertNull(CircleSuccessionCheck.followsAtMs(t0, t0 - 1))
        assertEquals(ClaimOnAdminsDevice.ANSWERED, at(null, t0, t0 + 300 * day))
        assertNull(CircleSuccessionCheck.followsAtMs(null, t0))
        // the device stored the claim, was switched off for a month and is back: a takeover may be on its way to it,
        // so the claim is not over before the device has been back for three days
        val back = t0 + 30 * day
        val goneThenBack: (Long) -> Long? = { before -> thereDaily(back, t0 + 400 * day)(before) ?: thereDaily(t0 - 60 * day, t0 + day)(before) }
        assertEquals(ClaimOnAdminsDevice.ANSWERED, at(t0, null, back, goneThenBack))
        assertEquals(ClaimOnAdminsDevice.ANSWERED, at(t0, null, back + 3 * day, goneThenBack))
        assertEquals(ClaimOnAdminsDevice.OVER, at(t0, null, back + 3 * day + 1, goneThenBack))
        assertEquals(ClaimOnAdminsDevice.ANSWERED, at(t0, null, t0 + 300 * day, thereDaily(t0 - 60 * day, t0 + day)), "it never came back")
    }

    @Test
    fun `an admin that kept the role too late for the claimant's phone gets the circle back`() {
        val claimed = CircleSuccession.claim(circle, "bob", null, t0)!!
        val replaced = CircleSuccession.replacedBy(claimed, "bob")
        assertEquals(setOf("alice"), replaced)
        val taken = CircleSuccession.takeOver(claimed, "bob", t0 + 15 * day)!!
        val kept = CircleSuccession.keep(claimed, "alice")!!
        assertEquals(kept.adminClaim, CircleSuccessionCheck.keepIn(CircleMerge.between(claimed, kept), "alice"))
        assertNull(CircleSuccessionCheck.keepIn(CircleMerge.between(claimed, kept), "carol"))
        val back = CircleSuccession.giveBack(taken, "bob", setOf("alice"), replaced)!!
        assertEquals(setOf("alice"), back.effectiveAdmins)
        assertEquals("alice", back.adminId)
        assertTrue("bob" in back.members)
        assertEquals(taken.version + 1, back.version)
        // the phones that followed bob take it as an admin's change; a copy from before does not undo it
        assertEquals(back.copy(version = taken.version), CircleMerge.apply(taken, CircleMerge.between(taken, back)))
        assertEquals(setOf("alice"), CircleHistory.join(taken, back).effectiveAdmins)
        assertEquals(setOf("alice"), CircleHistory.join(back, kept).effectiveAdmins)
        // only somebody the takeover replaced gets it back, and only from the admin
        assertNull(CircleSuccession.giveBack(taken, "bob", setOf("carol"), replaced))
        assertNull(CircleSuccession.giveBack(taken, "carol", setOf("alice"), replaced))
    }

    /** Ninth audit, findings 1 and 6. */
    @Test
    fun `a member the admins demoted long ago gets nothing back from somebody else's takeover`() {
        // carol was an admin once; alice took the role from her on purpose, long before bob's claim
        val withCarol = CircleAdminPolicy.promoteAdmin(circle, "alice", "carol")!!
        val demoted = CircleAdminPolicy.demoteAdmin(withCarol, "alice", "carol")!!
        assertEquals(1, demoted.demotions["carol"])
        val claimed = CircleSuccession.claim(demoted, "bob", null, t0)!!
        val replaced = CircleSuccession.replacedBy(claimed, "bob")
        assertEquals(setOf("alice"), replaced, "bob's takeover replaces alice and nobody else")
        val taken = CircleSuccession.takeOver(claimed, "bob", t0 + 15 * day)!!
        // carol says she "kept" the role: she lost it before, so she used to be made the only admin
        assertNull(CircleSuccession.giveBack(taken, "bob", setOf("carol"), replaced))
        // with alice's real keep next to it, only alice gets the role back
        val back = CircleSuccession.giveBack(taken, "bob", setOf("alice", "carol"), replaced)!!
        assertEquals(setOf("alice"), back.effectiveAdmins)
        // a phone that noted nobody (a takeover from before the note was kept) gives nothing back
        assertNull(CircleSuccession.giveBack(taken, "bob", setOf("alice", "carol"), emptySet()))
    }

    @Test
    fun `keep and takeover travel as changes and merge like any other, a claim does not`() {
        val claimed = CircleSuccession.claim(circle, "bob", null, t0)!!
        val kept = CircleSuccession.keep(claimed, "alice")!!
        val reclaimed = claimed.copy(adminClaim = AdminClaim("bob", t0 + 40 * day, t0 + 54 * day))
        val taken = CircleSuccession.takeOver(reclaimed, "bob", t0 + 55 * day)!!
        for ((base, updated) in listOf(claimed to kept, reclaimed to taken)) {
            val op = CircleMerge.between(base, updated)
            assertEquals(updated.copy(version = base.version), CircleMerge.apply(base, op), "$base -> $updated")
        }
        // a claim is its claimant's word, judged by acceptClaim on every device: applied as a change it does nothing
        assertEquals(circle, CircleMerge.apply(circle, CircleMerge.between(circle, claimed)))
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

    /** Ninth audit, findings 4 and 8: a claim that an admin's phone merely shows does not reach the members with its updates. */
    @Test
    fun `an open claim never comes with an admin's update, however the update is taken`() {
        val claim = AdminClaim("bob", t0, t0 + wait)
        // alice's phone shows bob's claim; a member's phone that still hears alice refused it and holds none
        val shown = CircleSuccessionCheck.acceptClaim(circle, claim, "bob", alice(), t0)!!
        assertEquals(claim, shown.adminClaim)
        // the same base for a change, with or without the claim
        assertEquals(CircleMerge.digest(circle), CircleMerge.digest(shown))
        // 1. taken as it is (the member's copy is the base of alice's change)
        val renamed = shown.copy(name = "Kruh B", version = shown.version + 1)
        val taken = CircleMerge.merge(circle, true, renamed, CircleMerge.between(shown, renamed))
        assertEquals(CircleMerge.Kind.TAKEN, taken.kind)
        assertEquals("Kruh B", taken.group.name)
        assertNull(taken.group.adminClaim, "the claim alice's phone shows is not the member's")
        // 2. taken because the member is behind, 3. merged, 4. a change that names the claim, 5. a repeated copy
        val behind = circle.copy(version = 2)
        assertNull(CircleMerge.merge(behind, true, renamed, CircleMerge.between(shown, renamed)).group.adminClaim)
        val local = CircleAdminPolicy.withoutMember(circle, "kid")
        assertNull(CircleMerge.merge(local, false, renamed, CircleMerge.between(shown, renamed)).group.adminClaim)
        val relayed = CircleMerge.merge(circle, true, shown, CircleMerge.between(circle, shown))
        assertNull(relayed.group.adminClaim, "alice's phone repeating the claim as its own change")
        assertNull(CircleMerge.merge(circle, true, shown, CircleMerge.unchanged(shown)).group.adminClaim)
        assertNull(CircleSuccessionCheck.resolve(null, ClaimChange(claim)))
        // and the phone that shows the claim does not send it: neither in the circle nor in the change
        val (sent, change) = CircleSuccessionCheck.outgoing(renamed, CircleMerge.between(circle, renamed), "alice")
        assertNull(sent.adminClaim)
        assertNull(change.claim)
        assertEquals("Kruh B", change.name)
        // the claimant itself sends its claim, and everybody sends a keep
        val claimed = CircleSuccession.claim(circle, "bob", null, t0)!!
        val (own, ownChange) = CircleSuccessionCheck.outgoing(claimed, CircleMerge.between(circle, claimed), "bob")
        assertEquals(claimed.adminClaim, own.adminClaim)
        assertEquals(claimed.adminClaim, ownChange.claim?.claim)
        val kept = CircleSuccession.keep(shown, "alice")!!
        val (keptSent, keptChange) = CircleSuccessionCheck.outgoing(kept, CircleMerge.between(shown, kept), "alice")
        assertEquals("alice", keptSent.adminClaim?.keptBy)
        assertEquals("alice", keptChange.claim?.claim?.keptBy)
        // a phone knows when nothing but the claim changed (it then has nothing to repeat to the members)
        assertTrue(CircleSuccessionCheck.onlyClaimDiffers(circle, shown))
        assertFalse(CircleSuccessionCheck.onlyClaimDiffers(circle, renamed))
        assertFalse(CircleSuccessionCheck.onlyClaimDiffers(null, shown))
    }

    /** Ninth audit, finding 5. */
    @Test
    fun `a claim that an admin kept does not open again through a later update`() {
        val x = AdminClaim("bob", t0, t0 + wait)
        val held = CircleSuccessionCheck.acceptClaim(circle, x, "bob", carol(heard = null), t0)!!
        val kept = CircleSuccession.keep(held, "alice")!!
        val member = CircleMerge.merge(held, false, kept, CircleMerge.between(held, kept)).group
        assertEquals("alice", member.adminClaim?.keptBy, "precondition: the member took alice's keep")
        // bob sends a newer claim z to alice's phone, which shows it; alice's next update does not bring it
        val z = AdminClaim("bob", t0 + 20 * day, t0 + 20 * day + wait)
        val shownZ = CircleSuccessionCheck.acceptClaim(kept, z, "bob", alice(), t0 + 20 * day)!!
        assertEquals(z, shownZ.adminClaim)
        val afterZ = CircleMerge.merge(member, false, shownZ, CircleMerge.between(kept, shownZ)).group
        assertEquals(kept.adminClaim, afterZ.adminClaim, "the kept claim is not replaced by an open one")
        // nor does the old claim x, sent again as open, come back
        val shownX = shownZ.copy(adminClaim = x, version = shownZ.version + 1)
        val afterX = CircleMerge.merge(afterZ, false, shownX, CircleMerge.between(shownZ, shownX)).group
        assertEquals(kept.adminClaim, afterX.adminClaim)
        assertEquals(kept.adminClaim, CircleSuccessionCheck.resolve(kept.adminClaim, ClaimChange(x)))
        assertEquals(kept.adminClaim, CircleSuccessionCheck.resolve(kept.adminClaim, ClaimChange(z)))
        assertEquals(kept.adminClaim, CircleSuccessionCheck.resolve(kept.adminClaim, ClaimChange(null)))
        assertEquals(x, CircleSuccessionCheck.resolve(x, ClaimChange(z)), "an open claim is not replaced by another one either")
        assertEquals(x, CircleSuccessionCheck.resolve(x, ClaimChange(null)), "and is not ended by a change that only leaves it out")
        // from the claimant itself the kept claim does not open again either
        assertEquals(member, CircleSuccessionCheck.acceptClaim(member, x, "bob", carol(heard = null), t0 + 50 * day))
        // so bob's takeover on x is refused, however long ago the phone first saw x
        assertNull(CircleSuccessionCheck.acceptTakeover(afterX, x, "bob", carol(null, seen = t0), t0 + 50 * day))
    }

    @Test
    fun `a keep is taken from an update that is older than the stored copy and ends only the claim it names`() {
        val x = AdminClaim("bob", t0, t0 + wait)
        val held = CircleSuccessionCheck.acceptClaim(circle, x, "bob", carol(heard = null), t0)!!
        val kept = CircleSuccession.keep(held, "alice")!!
        // this phone's copy got ahead of alice's by merging something else
        val ahead = held.copy(version = held.version + 5)
        val late = CircleMerge.merge(ahead, false, kept, CircleMerge.between(held, kept))
        assertEquals("alice", late.group.adminClaim?.keptBy, "alice kept the role: the claim is over here too")
        assertEquals(CircleMerge.Kind.MERGED, late.kind)
        // a keep of another claim does not end the one that is open here
        val other = AdminClaim("carol", t0 + 40 * day, t0 + 40 * day + wait)
        val withOther = circle.copy(adminClaim = other, version = 9)
        assertEquals(other, CircleMerge.merge(withOther, false, kept, CircleMerge.between(held, kept)).group.adminClaim)
        // a keep that arrives before the claim it ends is noted, and the claim then stays kept
        val early = CircleMerge.merge(circle, true, kept, CircleMerge.between(held, kept)).group
        assertEquals("alice", early.adminClaim?.keptBy)
        assertEquals(early, CircleSuccessionCheck.acceptClaim(early, x, "bob", carol(heard = null), t0 + day))
    }

    /** Ninth audit, findings 5 and 7. */
    @Test
    fun `a device that does not know since when it holds a claim has not waited`() {
        // the claim names a date long ago; by its dates the wait is over
        val old = AdminClaim("bob", t0 - 60 * day, t0 - 60 * day + wait)
        val stored = circle.copy(adminClaim = old, version = 5)
        assertNull(CircleSuccessionCheck.acceptTakeover(stored, old, "bob", carol(heard = null, seen = null), t0))
        assertNull(CircleSuccessionCheck.acceptTakeover(stored, old, "bob", alice(seen = null), t0))
        // it counts from the moment the device itself noted, and only from there
        assertNull(CircleSuccessionCheck.acceptTakeover(stored, old, "bob", carol(null, seen = t0 - 12 * day), t0))
        assertNotNull(CircleSuccessionCheck.acceptTakeover(stored, old, "bob", carol(null, seen = t0 - 13 * day), t0))
    }

    @Test
    fun `a copy taken as a whole neither brings a claim nor ends the one a device holds`() {
        val claim = AdminClaim("bob", t0, t0 + wait)
        val withClaim = circle.copy(adminClaim = claim, version = 9)
        // a first copy, or a copy of an older release: no open claim comes with it
        assertNull(CircleSuccessionCheck.wholeCopy(withClaim, null).adminClaim)
        assertNull(CircleSuccessionCheck.wholeCopy(withClaim, circle).adminClaim)
        // a kept claim is only a note that a claim is over: it may come with a first copy
        val kept = withClaim.copy(adminClaim = claim.copy(keptBy = "alice"))
        assertEquals("alice", CircleSuccessionCheck.wholeCopy(kept, null).adminClaim?.keptBy)
        // the claim this device holds stays (a handover message says nothing about it) ...
        val plain = circle.copy(version = 9)
        assertEquals(claim, CircleSuccessionCheck.wholeCopy(plain, withClaim).adminClaim)
        // ... unless its claimant is no plain member of the new copy
        assertNull(CircleSuccessionCheck.wholeCopy(CircleAdminPolicy.withoutMember(plain, "bob"), withClaim).adminClaim)
        assertNull(CircleSuccessionCheck.wholeCopy(CircleAdminPolicy.promoteAdmin(plain, "alice", "bob")!!, withClaim).adminClaim)
        // an admin on an older release cannot tap "keep": its change of the circle ends the claim
        assertEquals("alice", CircleSuccessionCheck.wholeCopy(plain, withClaim, keptBy = "alice").adminClaim?.keptBy)
        // the handover messages are compared without the claim: two honest copies differ in it
        assertTrue(CircleHistory.sameExceptHistory(plain, withClaim))
    }
}
