package app.pulse4.sync

import app.pulse4.sharing.AdminClaim
import app.pulse4.sharing.CircleMerge
import app.pulse4.sharing.CircleSuccession
import app.pulse4.sharing.Group
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * Tenth audit, follow-up to findings 6 and 7: the admin's own phone. It used to follow a takeover as soon as it had
 * held the claim for the wait, whatever the members did; a member with a changed app sent its takeover anyway, the
 * members refused it (they had heard the admin) and the admin's phone followed alone. Now its own presence answers
 * a claim the way a message from an admin answers it on the members' phones, and it follows only a takeover that
 * finds it away, after the wait its user gets from that moment.
 */
class CircleAdminPresenceProtocolTest {
    /** Keeps when the device itself was there, as the app's store does: every message it took, and every exchange. */
    private class PresenceStore(val inner: MemReceiverStore) : ReceiverStore by inner {
        val there = ArrayList<Long>()

        override fun recordReceipt(eventId: String, contentHash: String, author: String, appliedAtMs: Long) {
            inner.recordReceipt(eventId, contentHash, author, appliedAtMs)
            there += appliedAtMs
        }

        override fun lastThereBefore(beforeMs: Long): Long? = there.filter { it < beforeMs }.maxOrNull()
    }

    private class Device(val id: String, start: Group) {
        val store = PresenceStore(MemReceiverStore(start.members - id))
        private val rx = Receiver(id, store, BuiltInHandlers.all(), AckSink { _, _ -> })

        init {
            store.putGroup(start)
        }

        /** The phone was on and exchanging every day from [from] to [to]. */
        fun thereDaily(from: Long, to: Long) {
            var at = from
            while (at <= to) {
                store.there += at
                at += DAY
            }
        }

        fun receive(from: String, base: Group, updated: Group, at: Long): Outcome =
            receiveRaw(from, updated, CircleWire.encode(updated, CircleMerge.between(base, updated)), at)

        fun receiveRaw(from: String, g: Group, payload: String, at: Long): Outcome = rx.receive(
            from, Wire.encode(MessageBuilder(from).build(id, Kinds.MEMBERSHIP_UPDATE, "group", g.id, g.version, payload, at)), at,
        )

        fun mark(type: String, claim: AdminClaim) = store.objectVersion(claim.claimantId, type, BuiltInHandlers.claimKey("c1", claim))
        val group get() = store.group("c1")!!
    }

    private val day = DAY
    private val t0 = 1_800_000_000_000L
    private val v4 = Group("c1", "Kruh", "alice", "alice", setOf("alice", "bob", "carol"), 4, admins = setOf("alice"))

    /** Alice's phone, which was on every day of the last two months. */
    private fun aliceThere() = Device("alice", v4).apply { thereDaily(t0 - 60 * day, t0 - 1) }

    /** Alice's phone, last on forty days ago. */
    private fun aliceAway() = Device("alice", v4).apply { thereDaily(t0 - 60 * day, t0 - 40 * day) }

    private fun claimBy(who: String, at: Long) = v4.copy(adminClaim = AdminClaim(who, at, at + CircleSuccession.WAIT_MS), version = v4.version + 1)

    /** The takeover on [claimed], and the update that repeats it. */
    private fun takeover(claimed: Group, at: Long): Pair<Group, String> {
        val taken = assertNotNull(CircleSuccession.takeOver(claimed, claimed.adminClaim!!.claimantId, at))
        return taken to CircleWire.encode(taken, CircleMerge.unchanged(taken), takeover = claimed.adminClaim)
    }

    @Test
    fun `an admin's phone that was there does not follow a takeover when its wait ran out`() {
        val alice = aliceThere()
        val claimed = claimBy("bob", t0)
        assertIs<Outcome.Applied>(alice.receive("bob", v4, claimed, t0))
        assertEquals(claimed.adminClaim, alice.group.adminClaim, "precondition: alice is shown the claim")
        alice.thereDaily(t0 + day, t0 + 40 * day)
        // bob's changed app takes over when the wait is over, and keeps repeating it
        val (taken, repeat) = takeover(claimed, t0 + 15 * day)
        assertIs<Outcome.Rejected>(alice.receive("bob", claimed, taken, t0 + 15 * day))
        for (after in listOf(16L, 22L, 40L)) assertIs<Outcome.Rejected>(alice.receiveRaw("bob", taken, repeat, t0 + after * day), "day $after")
        assertEquals(setOf("alice"), alice.group.effectiveAdmins, "it used to follow on day 15: her phone had waited, and never hears itself")
        assertNull(alice.mark(BuiltInHandlers.TAKEOVER_CROSSED_TYPE, claimed.adminClaim!!))
    }

    @Test
    fun `a takeover sent with the claim, or as the first news of it, does not take an admin's phone that was there`() {
        // bob's changed app dates its claim back and sends the takeover at once: to the phone it looks like the
        // takeover of an admin that was gone, except that the phone knows it was not
        val claimed = claimBy("bob", t0 - 15 * day)
        val (taken, repeat) = takeover(claimed, t0)
        val first = aliceThere()
        assertIs<Outcome.Applied>(first.receive("bob", claimed, taken, t0))
        assertEquals(claimed.adminClaim, first.group.adminClaim, "alice is shown the claim")
        val both = aliceThere()
        assertIs<Outcome.Applied>(both.receive("bob", v4, claimed, t0))
        assertIs<Outcome.Rejected>(both.receive("bob", claimed, taken, t0 + 1))
        for (alice in listOf(first, both)) {
            alice.thereDaily(t0 + day, t0 + 40 * day)
            assertNull(alice.mark(BuiltInHandlers.TAKEOVER_CROSSED_TYPE, claimed.adminClaim!!), "the takeover did not find it away")
            for (after in listOf(7L, 14L, 15L, 40L)) assertIs<Outcome.Rejected>(alice.receiveRaw("bob", taken, repeat, t0 + after * day), "day $after")
            assertEquals(setOf("alice"), alice.group.effectiveAdmins)
        }
    }

    @Test
    fun `an admin's phone that comes back to a takeover shows the claim and follows after the wait from its return`() {
        val claimed = claimBy("bob", t0 - 15 * day)
        val claim = claimed.adminClaim!!
        val (taken, repeat) = takeover(claimed, t0)
        // the takeover is the first the phone hears of the claim ...
        val first = aliceAway()
        assertIs<Outcome.Applied>(first.receive("bob", claimed, taken, t0))
        // ... or the claim was still waiting for it, and the takeover comes right behind
        val both = aliceAway()
        assertIs<Outcome.Applied>(both.receive("bob", v4, claimed, t0))
        assertIs<Outcome.Stale>(both.receive("bob", claimed, taken, t0 + 1), "noted, not followed")
        for (alice in listOf(first, both)) {
            assertEquals(setOf("alice"), alice.group.effectiveAdmins, "she is still the admin on her own phone")
            assertEquals(claim, alice.group.adminClaim, "and is shown the claim")
            assertNotNull(alice.mark(BuiltInHandlers.TAKEOVER_CROSSED_TYPE, claim))
            alice.thereDaily(t0 + day, t0 + 14 * day)
            for (after in listOf(7L, 13L)) assertIs<Outcome.Rejected>(alice.receiveRaw("bob", taken, repeat, t0 + after * day), "day $after")
            assertEquals(setOf("alice"), alice.group.effectiveAdmins)
            assertIs<Outcome.Applied>(alice.receiveRaw("bob", taken, repeat, t0 + 14 * day + 1))
            assertEquals(setOf("bob"), alice.group.effectiveAdmins, "she did not keep the role in two weeks: her phone follows like the others")
            assertNull(alice.group.adminClaim)
        }
    }

    @Test
    fun `an admin's phone that came back while the claim was still waiting has answered it`() {
        // alice was away for forty days; bob claimed five days ago, and her phone is back before his wait is over
        val alice = aliceAway()
        val claimed = claimBy("bob", t0 - 5 * day)
        assertIs<Outcome.Applied>(alice.receive("carol", v4, claimed, t0))
        alice.thereDaily(t0 + day, t0 + 40 * day)
        // the takeover comes ten days later: it was made after her phone had answered, whoever heard the answer
        val (taken, repeat) = takeover(claimed, t0 + 10 * day)
        assertIs<Outcome.Rejected>(alice.receive("bob", claimed, taken, t0 + 10 * day))
        for (after in listOf(14L, 17L, 40L)) assertIs<Outcome.Rejected>(alice.receiveRaw("bob", taken, repeat, t0 + after * day), "day $after")
        assertEquals(setOf("alice"), alice.group.effectiveAdmins)
        assertNull(alice.mark(BuiltInHandlers.TAKEOVER_CROSSED_TYPE, claimed.adminClaim!!))
    }

    @Test
    fun `an admin's phone that stored the claim and was then away for the wait gets the wait from its return`() {
        // alice's phone took bob's claim, and was switched off the next day for a month; nobody heard its answer
        val alice = Device("alice", v4).apply { thereDaily(t0 - 60 * day, t0 + day) }
        val claimed = claimBy("bob", t0)
        assertIs<Outcome.Applied>(alice.receive("bob", v4, claimed, t0))
        val (taken, repeat) = takeover(claimed, t0 + 15 * day)
        // it is back a month later, and bob's takeover is among the first messages it takes
        val back = t0 + 30 * day
        assertIs<Outcome.Stale>(alice.receive("bob", claimed, taken, back), "noted, not followed")
        assertEquals(setOf("alice"), alice.group.effectiveAdmins, "it held the claim for a month, but its user had no chance to keep the role")
        assertEquals(back, alice.mark(BuiltInHandlers.TAKEOVER_CROSSED_TYPE, claimed.adminClaim!!))
        alice.thereDaily(back + day, back + 14 * day)
        for (after in listOf(1L, 7L, 13L)) assertIs<Outcome.Rejected>(alice.receiveRaw("bob", taken, repeat, back + after * day), "day $after")
        assertEquals(setOf("alice"), alice.group.effectiveAdmins)
        assertIs<Outcome.Applied>(alice.receiveRaw("bob", taken, repeat, back + 14 * day))
        assertEquals(setOf("bob"), alice.group.effectiveAdmins)
    }

    @Test
    fun `a short absence is no absence - the phone that was off for a week has answered`() {
        val alice = Device("alice", v4).apply { thereDaily(t0 - 60 * day, t0 + day) }
        val claimed = claimBy("bob", t0)
        assertIs<Outcome.Applied>(alice.receive("bob", v4, claimed, t0))
        // off from the second day to the eleventh: less than the time every device waits
        alice.thereDaily(t0 + 11 * day, t0 + 40 * day)
        val (taken, repeat) = takeover(claimed, t0 + 15 * day)
        assertIs<Outcome.Rejected>(alice.receive("bob", claimed, taken, t0 + 15 * day))
        for (after in listOf(16L, 22L, 40L)) assertIs<Outcome.Rejected>(alice.receiveRaw("bob", taken, repeat, t0 + after * day), "day $after")
        assertEquals(setOf("alice"), alice.group.effectiveAdmins)
        assertNull(alice.mark(BuiltInHandlers.TAKEOVER_CROSSED_TYPE, claimed.adminClaim!!))
    }

    /** The story of `a kept claim that is sent again has to wait again` (ninth audit, 7), for a phone that was away. */
    @Test
    fun `a claim that opens again on a phone that was away is noted with the takeover, and waits from then`() {
        val alice = Device("alice", v4)
        val x = claimBy("bob", t0)
        assertIs<Outcome.Applied>(alice.receive("bob", v4, x, t0))
        alice.store.putGroup(CircleSuccession.keep(alice.group, "alice")!!)
        // twenty days later, and nothing in between: carol claims, and bob's changed app sends its old claim again
        val at = t0 + 20 * day
        val z = alice.group.copy(adminClaim = AdminClaim("carol", at, at + CircleSuccession.WAIT_MS), version = 9)
        assertIs<Outcome.Applied>(alice.receive("carol", alice.group, z, at))
        val again = z.copy(adminClaim = x.adminClaim, version = 10)
        assertIs<Outcome.Applied>(alice.receive("bob", z, again, at + 1))
        assertEquals(x.adminClaim, alice.group.adminClaim, "precondition: x is open again on alice's phone")
        val taken = assertNotNull(CircleSuccession.takeOver(again, "bob", at + 2))
        assertIs<Outcome.Stale>(alice.receive("bob", again, taken, at + 2), "the takeover is noted")
        assertEquals(setOf("alice"), alice.group.effectiveAdmins, "it used to make bob the admin on alice's own phone at once")
        val repeat = CircleWire.encode(taken, CircleMerge.unchanged(taken), takeover = x.adminClaim)
        assertIs<Outcome.Rejected>(alice.receiveRaw("bob", taken, repeat, at + 12 * day))
        assertEquals(setOf("alice"), alice.group.effectiveAdmins, "alice has her two weeks again")
        assertIs<Outcome.Applied>(alice.receiveRaw("bob", taken, repeat, at + 14 * day + 2))
        assertEquals(setOf("bob"), alice.group.effectiveAdmins)
    }

    @Test
    fun `a member's phone is judged as before, whatever it knows of its own presence`() {
        val claimed = claimBy("bob", t0)
        val carol = Device("carol", v4).apply { thereDaily(t0 - 60 * day, t0 - 1) }
        assertIs<Outcome.Applied>(carol.receive("bob", v4, claimed, t0))
        carol.thereDaily(t0 + day, t0 + 15 * day)
        val (taken, _) = takeover(claimed, t0 + 15 * day)
        assertIs<Outcome.Applied>(carol.receive("bob", claimed, taken, t0 + 15 * day))
        assertEquals(setOf("bob"), carol.group.effectiveAdmins, "carol heard nothing from alice: she follows after her wait")
        assertNull(carol.mark(BuiltInHandlers.TAKEOVER_CROSSED_TYPE, claimed.adminClaim!!))
    }

    private companion object {
        const val DAY = 24L * 60 * 60 * 1000
    }
}
