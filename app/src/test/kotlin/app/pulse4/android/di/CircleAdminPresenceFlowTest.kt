package app.pulse4.android.di

import app.pulse4.android.data.OwnPresence
import app.pulse4.sharing.AdminClaim
import app.pulse4.sharing.AgeState
import app.pulse4.sharing.CircleMerge
import app.pulse4.sharing.CircleSuccession
import app.pulse4.sharing.Group
import app.pulse4.sync.BuiltInHandlers
import app.pulse4.sync.CircleWire
import app.pulse4.sync.Kinds
import app.pulse4.sync.MessageBuilder
import app.pulse4.sync.Outcome
import app.pulse4.sync.Wire
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Tenth audit, the item the fix of findings 6 and 7 left open: the admin's own phone. The members' phones refuse a
 * takeover once they heard the admin, but her own phone never hears itself: it followed any takeover as soon as it
 * had held the claim for two weeks. A member with a changed app sent its takeover anyway, and the admin's phone and
 * the members' phones disagreed about who runs the circle.
 *
 * Now the phone's own presence is its answer. It follows only a takeover that found it away, two weeks after that;
 * a claim it answered by being there ends by itself, and every phone is told. Real Room devices; "a changed app"
 * sends hand-made messages.
 */
class CircleAdminPresenceFlowTest : ConsentWorld() {
    private val day = 24L * 60 * 60 * 1000
    private val wait = CircleSuccession.WAIT_MS

    private fun adult(name: String, seed: Int) = Party(name, seed).also { assertTrue(it.share.declareAge(AgeState.ADULT, now)) }

    private fun circleOf(admin: Party, vararg others: Party) {
        val all = listOf(admin, *others)
        all.forEach { p -> p.knows(*all.filter { it !== p }.toTypedArray()) }
        val g = Group("c1", "Fotbal", admin.id, admin.id, all.mapTo(LinkedHashSet()) { it.id }, 1L, admins = setOf(admin.id))
        admin.share.saveAndBroadcastGroup(g)
        settle(now, *all.toTypedArray())
    }

    /** [p]'s phone is on and reaches its server every day from [from] to [to]: what the transport notes after an exchange. */
    private fun thereDaily(p: Party, from: Long, to: Long) {
        var at = from
        while (at <= to) {
            OwnPresence.note(p.db, at)
            at += day
        }
    }

    /**
     * What [from] has queued for [to] travels as between real phones: the acknowledgement is a message too, so
     * [from] hears [to]. ([deliver] hands the acknowledgement to the queue only: the answer was lost on the way.)
     */
    private fun exchange(from: Party, to: Party, at: Long): List<Outcome> =
        from.outbox.due(at).filter { it.recipient == to.id }.map { item ->
            val out = to.receiver.receive(from.id, item.wire, at)
            out.ack?.let { from.receiver.receive(to.id, Wire.encode(it), at) }
            out
        }

    /** [exchange] between all [parties] until nothing is queued any more. */
    private fun meet(at: Long, vararg parties: Party) {
        repeat(6) {
            var moved = false
            for (a in parties) for (b in parties) if (a !== b && exchange(a, b, at).isNotEmpty()) moved = true
            if (!moved) return
        }
    }

    private fun raw(from: Party, to: Party, g: Group, payload: String, at: Long): Outcome = to.receiver.receive(
        from.id, Wire.encode(MessageBuilder(from.id).build(to.id, Kinds.MEMBERSHIP_UPDATE, "group", g.id, g.version, payload, at)), at,
    )

    private fun change(from: Party, to: Party, base: Group, updated: Group, at: Long) =
        raw(from, to, updated, CircleWire.encode(updated, CircleMerge.between(base, updated)), at)

    private fun claimOf(base: Group, who: Party, at: Long) =
        base.copy(adminClaim = AdminClaim(who.id, at, at + wait), version = base.version + 1)

    /** The takeover [who]'s changed app sends on [claimed], whatever its own phone would do. */
    private fun forcedTakeover(who: Party, to: Party, claimed: Group, at: Long): Outcome {
        val taken = assertNotNull(CircleSuccession.takeOver(claimed, who.id, at))
        return raw(who, to, taken, CircleWire.encode(taken, CircleMerge.between(claimed, taken), takeover = claimed.adminClaim), at)
    }

    private fun Party.circle() = group("c1")!!
    private fun Party.view(at: Long) = share.succession.view(circle(), id, at)

    private fun assertAliceRuns(alice: Party, at: Long, vararg phones: Party) {
        for (p in phones) {
            assertEquals(setOf(alice.id), p.circle().effectiveAdmins, "${p.name}: alice runs the circle")
            assertNull(CircleSuccession.openClaim(p.circle()), "${p.name}: no claim is open any more")
            assertTrue(p.view(at) !is SuccessionView.Claimed, "${p.name} is shown no claim")
        }
    }

    @Test
    fun `a present admin who ignores the prompt keeps the role on every phone, and the claim ends everywhere`() {
        val alice = adult("alice", 3); val bob = adult("bob", 4); val carol = adult("carol", 5)
        circleOf(alice, bob, carol)
        // alice's phone is on all the time; it just had nothing to say to bob and carol for a month
        thereDaily(alice, now, now + 90 * day)
        val later = now + 31 * day
        bob.share.succession.claim("c1", bob.id, later).getOrThrow()
        meet(later, alice, bob, carol)
        // alice is shown the claim, and told that she stays admin without doing anything
        val shown = alice.view(later + day)
        assertTrue(shown is SuccessionView.Claimed && shown.canKeep && shown.followsAtMs == null, "$shown")
        // her phone answered: bob's and carol's phones heard it, and expect no takeover
        for (p in listOf(bob, carol)) assertTrue(p.view(later + day) !is SuccessionView.Claimed, "${p.name} is told of no takeover")

        // alice does nothing. Her phone shows the claim for the two weeks ...
        alice.share.planAndEnqueue(later + 13 * day)
        assertNotNull(CircleSuccession.openClaim(alice.circle()), "the claim is shown for the wait")
        assertIs<SuccessionView.Claimed>(alice.view(later + 13 * day))
        // ... and then it is over there too. The prompt used to stay for good, and so did the claim.
        val over = later + wait + 1
        assertTrue(alice.view(over) !is SuccessionView.Claimed, "the prompt goes away when the wait is over")
        alice.share.planAndEnqueue(over)
        assertEquals(alice.id, alice.circle().adminClaim?.keptBy, "her phone says for her that she keeps the role")
        meet(over, alice, bob, carol)
        // bob's phone does not take over when its date comes
        val due = later + 16 * day
        bob.share.planAndEnqueue(due)
        carol.share.planAndEnqueue(due)
        meet(due, alice, bob, carol)
        assertAliceRuns(alice, due, alice, bob, carol)
        assertNull(bob.share.succession.takeoverBasis(bob.circle(), bob.id))
    }

    @Test
    fun `a takeover that a changed app sends anyway does not take the present admin's own phone`() {
        val alice = adult("alice", 3); val bob = adult("bob", 4); val carol = adult("carol", 5)
        circleOf(alice, bob, carol)
        thereDaily(alice, now, now + 120 * day)
        val later = now + 31 * day
        val base = carol.circle()
        val claimed = claimOf(base, bob, later)
        // bob's changed app claims the circle. Alice's phone is there and takes the claim; carol's passes it on to
        // alice's and hears the answer.
        assertIs<Outcome.Applied>(change(bob, carol, base, claimed, later))
        assertIs<Outcome.Applied>(change(bob, alice, base, claimed, later))
        exchange(carol, alice, later + 1)
        // it takes over when the wait is over, whatever it heard, and tells everybody
        val due = later + 16 * day
        assertIs<Outcome.Rejected>(forcedTakeover(bob, carol, claimed, due), "carol heard alice's phone")
        assertIs<Outcome.Rejected>(forcedTakeover(bob, alice, claimed, due))
        assertEquals(setOf(alice.id), alice.circle().effectiveAdmins, "it used to follow: her phone had waited, and it never hears itself")
        assertNull(alice.db.inbox().tombstoneVersion(bob.id, BuiltInHandlers.TAKEOVER_CROSSED_TYPE, BuiltInHandlers.claimKey("c1", claimed.adminClaim!!)))
        // alice's phone ends the claim for everybody with its next share run, and no repeat changes that
        alice.share.planAndEnqueue(due + 1)
        meet(due + 1, alice, carol)
        for (after in listOf(7L, 20L, 45L)) {
            for (p in listOf(alice, carol)) assertIs<Outcome.Rejected>(forcedTakeover(bob, p, claimed, due + after * day), "${p.name}, day $after")
        }
        assertAliceRuns(alice, due + 45 * day, alice, carol)
    }

    @Test
    fun `a takeover as the first news of a claim does not take the phone of an admin that was there`() {
        val alice = adult("alice", 3); val bob = adult("bob", 4); val carol = adult("carol", 5)
        circleOf(alice, bob, carol)
        thereDaily(alice, now, now + 120 * day)
        val later = now + 31 * day
        // bob's changed app dates its claim back and sends alice's phone the takeover at once: what a phone that
        // comes back to a finished takeover gets, except that this phone knows it was there
        val claimed = claimOf(alice.circle(), bob, later - 20 * day)
        assertIs<Outcome.Applied>(forcedTakeover(bob, alice, claimed, later))
        assertEquals(setOf(alice.id), alice.circle().effectiveAdmins)
        val shown = alice.view(later + day)
        assertTrue(shown is SuccessionView.Claimed && shown.canKeep && shown.followsAtMs == null, "she is shown the claim as one her phone answered: $shown")
        for (after in listOf(1L, 7L, 13L)) assertIs<Outcome.Rejected>(forcedTakeover(bob, alice, claimed, later + after * day), "day $after")
        // two weeks later the phone used to follow the next repeat. Now the claim is over, also before a share run
        val over = later + wait + 1
        assertTrue(alice.view(over) !is SuccessionView.Claimed)
        assertIs<Outcome.Rejected>(forcedTakeover(bob, alice, claimed, over))
        alice.share.planAndEnqueue(over)
        assertEquals(alice.id, alice.circle().adminClaim?.keptBy)
        assertIs<Outcome.Rejected>(forcedTakeover(bob, alice, claimed, over + 30 * day))
        assertAliceRuns(alice, over + 30 * day, alice)
    }

    @Test
    fun `a claimant that took over without hearing the present admin gives the circle back when her phone says she stays`() {
        val alice = adult("alice", 3); val bob = adult("bob", 4); val carol = adult("carol", 5)
        circleOf(alice, bob, carol)
        thereDaily(alice, now, now + 120 * day)
        val later = now + 31 * day
        // bob's claim does not get through to alice's phone. Carol's phone passes it on, which takes five days, and
        // the answer is lost on the way back.
        bob.share.succession.claim("c1", bob.id, later).getOrThrow()
        settle(later, bob, carol)
        val seen = later + 5 * day
        assertTrue(deliver(carol, alice, seen).isNotEmpty(), "precondition: carol's phone passes the claim on")
        assertNotNull(CircleSuccession.openClaim(alice.circle()))
        // bob's phone heard nothing and takes over when its wait is over; carol's, which heard nothing either, follows
        val due = later + 16 * day
        bob.share.planAndEnqueue(due)
        settle(due, bob, carol)
        for (p in listOf(bob, carol)) assertEquals(setOf(bob.id), p.circle().effectiveAdmins, "precondition: ${p.name} follows bob")
        // the takeover reaches alice's phone, which was there all the time
        deliver(bob, alice, due)
        assertEquals(setOf(alice.id), alice.circle().effectiveAdmins)
        // a week later it used to follow bob's repeat. Now its wait ends first, and it says that alice keeps the role:
        // bob's phone gives the circle back, as it does for an admin that tapped "keep" too late
        val over = seen + wait + 1
        alice.share.planAndEnqueue(over)
        deliver(alice, bob, over)
        deliver(alice, carol, over)
        bob.share.planAndEnqueue(over + day)
        settle(over + day, alice, bob, carol)
        assertAliceRuns(alice, over + day, alice, bob, carol)
        for (p in listOf(alice, bob, carol)) assertTrue(bob.id in p.circle().members, "${p.name}: bob stays a member")
        // and alice runs the circle: everybody takes her changes
        alice.share.removeMemberFromGroup(alice.circle(), carol.id).getOrThrow()
        settle(over + 2 * day, alice, bob, carol)
        assertEquals(setOf(alice.id, bob.id), bob.circle().members)
    }

    /** Bob claims the circle a month after it was made and takes it over sixteen days later; carol follows. */
    private fun takenOverByBob(bob: Party, carol: Party): Long {
        val later = now + 31 * day
        bob.share.succession.claim("c1", bob.id, later).getOrThrow()
        settle(later, bob, carol)
        val due = later + 16 * day
        bob.share.planAndEnqueue(due)
        settle(due, bob, carol)
        for (p in listOf(bob, carol)) assertEquals(setOf(bob.id), p.circle().effectiveAdmins, "precondition: ${p.name} follows bob")
        return due
    }

    @Test
    fun `a vanished admin is replaced, and her phone follows two weeks after it comes back`() {
        val alice = adult("alice", 3); val bob = adult("bob", 4); val carol = adult("carol", 5)
        circleOf(alice, bob, carol)
        // her phone was there until the day after the circle was made; then it is gone
        thereDaily(alice, now - 30 * day, now + day)
        val due = takenOverByBob(bob, carol)
        // it comes back five days after the takeover: bob's claim and his takeover are waiting for it
        val back = due + 5 * day
        thereDaily(alice, back, back + 30 * day)
        meet(back, alice, bob, carol)
        assertEquals(setOf(alice.id), alice.circle().effectiveAdmins, "her own phone does not take bob's word for it at once")
        val shown = alice.view(back + day)
        assertTrue(shown is SuccessionView.Claimed && shown.canKeep, "she is shown the claim: $shown")
        assertEquals(back + wait, (shown as SuccessionView.Claimed).followsAtMs, "and the day her phone follows unless she keeps the role")
        // she lets the time pass. Her own share runs change nothing, a week later is too early ...
        alice.share.planAndEnqueue(back + 6 * day)
        bob.share.planAndEnqueue(back + 7 * day)
        meet(back + 7 * day, alice, bob, carol)
        alice.share.planAndEnqueue(back + 13 * day)
        assertEquals(setOf(alice.id), alice.circle().effectiveAdmins)
        assertNotNull(CircleSuccession.openClaim(alice.circle()), "the claim stays while the takeover waits")
        // ... and two weeks after her phone came back it follows, like the others did
        bob.share.planAndEnqueue(back + wait)
        meet(back + wait, alice, bob, carol)
        for (p in listOf(alice, bob, carol)) assertEquals(setOf(bob.id), p.circle().effectiveAdmins, p.name)
        assertTrue(alice.id in alice.circle().members, "she stays a member")
        assertTrue(alice.view(back + wait) !is SuccessionView.Claimed)
    }

    @Test
    fun `an admin whose phone took the claim and then vanished still has two weeks to keep the role when it comes back`() {
        val alice = adult("alice", 3); val bob = adult("bob", 4); val carol = adult("carol", 5)
        circleOf(alice, bob, carol)
        // alice's phone takes bob's claim and is switched off the next day; its answer never reached anybody
        thereDaily(alice, now - 30 * day, now + 32 * day)
        val later = now + 31 * day
        bob.share.succession.claim("c1", bob.id, later).getOrThrow()
        settle(later, bob, carol)
        deliver(bob, alice, later)
        deliver(carol, alice, later)
        assertNotNull(CircleSuccession.openClaim(alice.circle()), "precondition: her phone holds the claim")
        val due = later + 16 * day
        bob.share.planAndEnqueue(due)
        settle(due, bob, carol)
        for (p in listOf(bob, carol)) assertEquals(setOf(bob.id), p.circle().effectiveAdmins, "precondition: ${p.name} follows bob")
        // her phone comes back five days after the takeover. It has held the claim for three weeks, and used to make
        // bob the admin with the first message: alice never had a chance to keep the role.
        val back = due + 5 * day
        thereDaily(alice, back, back + 30 * day)
        // (a share run plans before it exchanges: the claim's two weeks are long over, but a phone that has only just
        // come back does not call it answered before it has taken what is waiting for it)
        alice.share.planAndEnqueue(back)
        assertNotNull(CircleSuccession.openClaim(alice.circle()), "the claim is not ended by a phone that was away")
        meet(back, alice, bob, carol)
        assertEquals(setOf(alice.id), alice.circle().effectiveAdmins, "the takeover found her phone away: she has the wait from now")
        val shown = alice.view(back + day)
        assertEquals(back + wait, (shown as? SuccessionView.Claimed)?.followsAtMs, "$shown")
        // she keeps the role two days later, inside the time bob's phone gives a circle back
        alice.share.succession.keep("c1", alice.id, back + 2 * day).getOrThrow()
        meet(back + 2 * day, alice, bob, carol)
        bob.share.planAndEnqueue(back + 3 * day)
        settle(back + 3 * day, alice, bob, carol)
        assertAliceRuns(alice, back + 3 * day, alice, bob, carol)
        assertTrue(bob.id in alice.circle().members, "bob stays a member")
        assertNull(bob.share.succession.takeoverBasis(bob.circle(), bob.id), "bob's phone has nothing left to repeat")
    }

    @Test
    fun `a claim that came from a backup without its date is shown for the wait from now and then ends`() {
        val alice = adult("alice", 3); val bob = adult("bob", 4); val carol = adult("carol", 5)
        circleOf(alice, bob, carol)
        thereDaily(alice, now, now + 90 * day)
        val later = now + 31 * day
        assertIs<Outcome.Applied>(change(bob, alice, alice.circle(), claimOf(alice.circle(), bob, later), later))
        val claim = assertNotNull(CircleSuccession.openClaim(alice.circle()))
        // the copy of the circle travels in a backup, the note of when the phone took the claim may not
        alice.db.inbox().deleteTombstone(bob.id, BuiltInHandlers.CLAIM_SEEN_TYPE, BuiltInHandlers.claimKey("c1", claim))
        val restored = later + 20 * day
        assertIs<SuccessionView.Claimed>(alice.view(restored))
        alice.share.planAndEnqueue(restored)
        assertNotNull(CircleSuccession.openClaim(alice.circle()), "a phone that does not know since when it holds the claim has not waited")
        alice.share.planAndEnqueue(restored + wait - day)
        assertNotNull(CircleSuccession.openClaim(alice.circle()))
        alice.share.planAndEnqueue(restored + wait)
        assertEquals(alice.id, alice.circle().adminClaim?.keptBy)
    }
}
