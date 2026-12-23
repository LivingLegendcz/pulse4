package app.pulse4.sync

import app.pulse4.sharing.CircleAdminPolicy
import app.pulse4.sharing.CircleMerge
import app.pulse4.sharing.CircleSuccession
import app.pulse4.sharing.Group
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Review B-13: the messages of a succession as other devices take them. */
class CircleSuccessionProtocolTest {
    private class SuccessionStore(val inner: MemReceiverStore) : ReceiverStore by inner {
        var heard: Long? = null

        /** Since when the device itself is there without a break (tenth audit, follow-up); `null` = it keeps no such record. */
        var thereSince: Long? = null
        override fun lastHeardFrom(identities: Set<String>): Long? = heard
        override fun lastThereBefore(beforeMs: Long): Long? = thereSince?.takeIf { it < beforeMs }?.let { beforeMs - 1 }
    }

    private class Device(val id: String, contacts: Set<String>) {
        val store = SuccessionStore(MemReceiverStore(contacts))
        private val rx = Receiver(id, store, BuiltInHandlers.all(), AckSink { _, _ -> })

        fun receive(from: String, base: Group, updated: Group, at: Long): Outcome =
            receiveRaw(from, updated, CircleWire.encode(updated, CircleMerge.between(base, updated)), at)

        fun receiveRaw(from: String, g: Group, payload: String, at: Long): Outcome = rx.receive(
            from, Wire.encode(MessageBuilder(from).build(id, Kinds.MEMBERSHIP_UPDATE, "group", g.id, g.version, payload, at)), at,
        )
        val group get() = store.group("c1")!!
    }

    private val day = 24L * 60 * 60 * 1000
    private val t0 = 1_800_000_000_000L
    private val v4 = Group("c1", "Kruh", "alice", "alice", setOf("alice", "bob", "carol"), 4, admins = setOf("alice"))

    private fun carol() = Device("carol", setOf("alice", "bob")).apply { store.putGroup(v4) }

    @Test
    fun `a member's claim reaches the other members and its takeover makes it the admin there`() {
        val carol = carol()
        val claimed = CircleSuccession.claim(v4, "bob", t0 - 31 * day, t0)!!
        assertIs<Outcome.Applied>(carol.receive("bob", v4, claimed, t0 + 1))
        assertEquals(claimed.adminClaim, carol.group.adminClaim)
        val taken = CircleSuccession.takeOver(claimed, "bob", CircleSuccession.takeoverDueAtMs(claimed.adminClaim!!))!!
        assertIs<Outcome.Applied>(carol.receive("bob", claimed, taken, t0 + 15 * day))
        assertEquals(setOf("bob"), carol.group.effectiveAdmins)
        assertTrue("alice" in carol.group.members, "the silent admin stays a member")
        assertNull(carol.group.adminClaim)
        // the new admin's edits are taken from now on, the old admin's are not
        val addDave = CircleAdminPolicy.addMember(taken, "bob", "dave")!!
        assertIs<Outcome.Applied>(carol.receive("bob", taken, addDave, t0 + 16 * day))
        val byAlice = CircleAdminPolicy.addMember(v4, "alice", "erin")!!
        assertEquals(RejectReason.NOT_PERMITTED, assertIs<Outcome.Rejected>(carol.receive("alice", v4, byAlice, t0 + 17 * day)).reason)
    }

    @Test
    fun `an admin who keeps the role stops the takeover`() {
        val carol = carol()
        val claimed = CircleSuccession.claim(v4, "bob", null, t0)!!
        assertIs<Outcome.Applied>(carol.receive("bob", v4, claimed, t0 + 1))
        val kept = CircleSuccession.keep(claimed, "alice")!!
        assertIs<Outcome.Applied>(carol.receive("alice", claimed, kept, t0 + day))
        val taken = CircleSuccession.takeOver(claimed, "bob", t0 + 15 * day)!!
        assertEquals(RejectReason.NOT_PERMITTED, assertIs<Outcome.Rejected>(carol.receive("bob", claimed, taken, t0 + 15 * day)).reason)
        assertEquals(setOf("alice"), carol.group.effectiveAdmins)
    }

    @Test
    fun `a device that missed the claim learns of it from the takeover and follows once the admin had the time there too`() {
        val claimed = CircleSuccession.claim(v4, "bob", null, t0)!!
        val claim = claimed.adminClaim!!
        val taken = CircleSuccession.takeOver(claimed, "bob", t0 + 15 * day)!!
        val late = carol().apply { store.heard = t0 - 40 * day }
        // the takeover is the first this device hears of the claim: it stores the claim, alice stays the admin
        assertIs<Outcome.Applied>(late.receive("bob", claimed, taken, t0 + 15 * day))
        assertEquals(setOf("alice"), late.group.effectiveAdmins)
        assertEquals(claim, late.group.adminClaim)
        // bob runs the circle meanwhile; this device does not take that yet
        val withDave = CircleAdminPolicy.addMember(taken, "bob", "dave")!!
        val add = CircleWire.encode(withDave, CircleMerge.between(taken, withDave), takeover = claim)
        assertIs<Outcome.Rejected>(late.receiveRaw("bob", withDave, add, t0 + 20 * day))
        assertEquals(setOf("alice"), late.group.effectiveAdmins)
        // two weeks after it learned of the claim, bob's repeated update makes it follow and catch up
        val again = CircleWire.encode(withDave, CircleMerge.unchanged(withDave), takeover = claim)
        assertIs<Outcome.Applied>(late.receiveRaw("bob", withDave, again, t0 + 29 * day))
        assertEquals(setOf("bob"), late.group.effectiveAdmins)
        assertTrue("dave" in late.group.members && "alice" in late.group.members)
        assertNull(late.group.adminClaim)

        // a device that still hears alice refuses the takeover and learns no claim from it
        val inTouch = carol().apply { store.heard = t0 + 3 * day }
        assertIs<Outcome.Rejected>(inTouch.receive("bob", claimed, taken, t0 + 15 * day))
        assertIs<Outcome.Rejected>(inTouch.receiveRaw("bob", withDave, again, t0 + 29 * day))
        assertEquals(setOf("alice"), inTouch.group.effectiveAdmins)
        assertNull(inTouch.group.adminClaim)
    }

    @Test
    fun `a takeover without a claim does not take the admin's own phone, it shows the claim there`() {
        // bob's changed app skips the claim and dates it back, so that by its dates the wait is over
        val claimed = CircleSuccession.claim(v4, "bob", null, t0 - 15 * day)!!
        val taken = CircleSuccession.takeOver(claimed, "bob", t0)!!
        val alice = Device("alice", setOf("bob", "carol")).apply { store.putGroup(v4) }
        assertIs<Outcome.Applied>(alice.receive("bob", claimed, taken, t0))
        assertEquals(setOf("alice"), alice.group.effectiveAdmins, "alice is still the admin on her own phone")
        assertEquals(claimed.adminClaim, alice.group.adminClaim, "and is shown the claim, which she can end")
        // repeated at once, or a week later: still no
        val again = CircleWire.encode(taken, CircleMerge.unchanged(taken), takeover = claimed.adminClaim)
        assertIs<Outcome.Rejected>(alice.receiveRaw("bob", taken, again, t0 + 7 * day))
        assertEquals(setOf("alice"), alice.group.effectiveAdmins)
        // a member that has not heard from alice for long does not follow at once either
        val carol = carol().apply { store.heard = t0 - 200 * day }
        assertIs<Outcome.Applied>(carol.receive("bob", claimed, taken, t0))
        assertEquals(setOf("alice"), carol.group.effectiveAdmins)
        // alice keeps the role: the claim is over on carol's phone, whatever bob sends later
        val kept = CircleSuccession.keep(alice.group, "alice")!!
        assertIs<Outcome.Applied>(carol.receive("alice", alice.group, kept, t0 + day))
        assertIs<Outcome.Rejected>(carol.receiveRaw("bob", taken, again, t0 + 20 * day))
        assertEquals(setOf("alice"), carol.group.effectiveAdmins)
    }

    @Test
    fun `a claim dated back does not shorten the time the admin gets on another phone`() {
        val claimed = CircleSuccession.claim(v4, "bob", null, t0 - 8 * day)!!
        val carol = carol().apply { store.heard = t0 - 40 * day }
        assertIs<Outcome.Applied>(carol.receive("bob", v4, claimed, t0))
        // by the dates in the claim the wait ends six days after it arrived
        val taken = CircleSuccession.takeOver(claimed, "bob", t0 + 7 * day)!!
        assertIs<Outcome.Rejected>(carol.receive("bob", claimed, taken, t0 + 7 * day))
        assertEquals(setOf("alice"), carol.group.effectiveAdmins)
        val again = CircleWire.encode(taken, CircleMerge.unchanged(taken), takeover = claimed.adminClaim)
        assertIs<Outcome.Rejected>(carol.receiveRaw("bob", taken, again, t0 + 12 * day))
        assertIs<Outcome.Applied>(carol.receiveRaw("bob", taken, again, t0 + 13 * day + 1))
        assertEquals(setOf("bob"), carol.group.effectiveAdmins)
    }

    @Test
    fun `a member passes the claim on to the admin's phone, which takes it from nobody but a member`() {
        val claimed = CircleSuccession.claim(v4, "bob", null, t0)!!
        val alice = Device("alice", setOf("bob", "carol")).apply { store.putGroup(v4) }
        // carol stored bob's claim and tells alice, whom bob left out
        assertIs<Outcome.Applied>(alice.receive("carol", v4, claimed, t0 + 1))
        assertEquals(claimed.adminClaim, alice.group.adminClaim)
        // another member's phone takes a claim only from the claimant itself
        val dave = Device("dave", setOf("alice", "bob", "carol")).apply { store.putGroup(v4.copy(members = v4.members + "dave")) }
        assertIs<Outcome.Rejected>(dave.receive("carol", v4, claimed, t0 + 1))
        assertNull(dave.group.adminClaim)
    }

    @Test
    fun `a keep that reaches the claimant's phone after it took over is marked there and refused elsewhere`() {
        val claimed = CircleSuccession.claim(v4, "bob", null, t0)!!
        val taken = CircleSuccession.takeOver(claimed, "bob", t0 + 15 * day)!!
        val kept = CircleSuccession.keep(claimed, "alice")!!
        val bob = Device("bob", setOf("alice", "carol")).apply { store.putGroup(taken) }
        // bob's phone noted whom its takeover replaced when it took over (the app does that)
        val key = BuiltInHandlers.claimKey("c1", claimed.adminClaim!!)
        bob.store.removeObject("alice", BuiltInHandlers.TAKEOVER_REPLACED_TYPE, key, t0 + 15 * day)
        assertIs<Outcome.Stale>(bob.receive("alice", claimed, kept, t0 + 16 * day))
        val mark = bob.store.objectVersion("alice", BuiltInHandlers.KEPT_LATE_TYPE, BuiltInHandlers.claimKey("c1", claimed.adminClaim!!))
        assertEquals(t0 + 16 * day, mark, "the app gives the circle back when it sees the mark")
        assertEquals(setOf("bob"), bob.group.effectiveAdmins, "the handler itself changes nothing")
        // a member that followed bob does not take alice's word any more; it hears of the change from bob
        val carol = carol().apply { store.putGroup(taken) }
        assertIs<Outcome.Rejected>(carol.receive("alice", claimed, kept, t0 + 16 * day))
        // carol cannot make bob give the circle to her: she was no admin
        val fake = claimed.copy(adminClaim = claimed.adminClaim!!.copy(keptBy = "carol"), version = claimed.version + 1)
        assertIs<Outcome.Rejected>(bob.receive("carol", claimed, fake, t0 + 16 * day))
    }

    @Test
    fun `a claim that also changes the circle, or comes without its change, is refused`() {
        val claimed = CircleSuccession.claim(v4, "bob", null, t0)!!
        val sneaky = claimed.copy(members = claimed.members - "carol")
        assertIs<Outcome.Rejected>(Device("alice", setOf("bob", "carol")).apply { store.putGroup(v4) }.receive("bob", v4, sneaky, t0))
        // a full copy without the change (as an older release sends it) from a plain member is refused as before
        val legacy = Wire.json.encodeToString(Group.serializer(), claimed)
        assertEquals(RejectReason.NOT_PERMITTED, assertIs<Outcome.Rejected>(carol().receiveRaw("bob", claimed, legacy, t0)).reason)
    }

    private fun alice() = Device("alice", setOf("bob", "carol")).apply { store.putGroup(v4) }
    private fun seen(d: Device, claim: app.pulse4.sharing.AdminClaim) =
        d.store.objectVersion(claim.claimantId, BuiltInHandlers.CLAIM_SEEN_TYPE, BuiltInHandlers.claimKey("c1", claim))

    /** Ninth audit, findings 1 and 6. */
    @Test
    fun `a keep from a member the takeover did not replace is refused on the claimant's phone`() {
        // carol lost the admin role long before bob's claim
        val demoted = CircleAdminPolicy.demoteAdmin(CircleAdminPolicy.promoteAdmin(v4, "alice", "carol")!!, "alice", "carol")!!
        val claimed = CircleSuccession.claim(demoted, "bob", null, t0)!!
        val claim = claimed.adminClaim!!
        val taken = CircleSuccession.takeOver(claimed, "bob", t0 + 15 * day)!!
        val bob = Device("bob", setOf("alice", "carol")).apply { store.putGroup(taken) }
        val key = BuiltInHandlers.claimKey("c1", claim)
        bob.store.removeObject("alice", BuiltInHandlers.TAKEOVER_REPLACED_TYPE, key, t0 + 15 * day)
        val fake = claimed.copy(adminClaim = claim.copy(keptBy = "carol"), version = claimed.version + 1)
        assertIs<Outcome.Rejected>(bob.receive("carol", claimed, fake, t0 + 16 * day))
        assertNull(bob.store.objectVersion("carol", BuiltInHandlers.KEPT_LATE_TYPE, key), "no mark, so nothing is given to carol")
        // alice, whom the takeover replaced, is heard; but not for another claim than the one bob took over on
        val other = claimed.copy(adminClaim = claim.copy(claimedAtMs = t0 - day, effectiveAtMs = t0 - day + CircleSuccession.WAIT_MS, keptBy = "alice"))
        assertIs<Outcome.Rejected>(bob.receive("alice", claimed, other, t0 + 16 * day))
        assertIs<Outcome.Stale>(bob.receive("alice", claimed, CircleSuccession.keep(claimed, "alice")!!, t0 + 16 * day))
        assertEquals(t0 + 16 * day, bob.store.objectVersion("alice", BuiltInHandlers.KEPT_LATE_TYPE, key))
    }

    /** Ninth audit, findings 4 and 8. */
    @Test
    fun `a claim the admin's phone shows does not reach a member with the admin's update`() {
        val alice = alice()
        val claimed = CircleSuccession.claim(v4, "bob", null, t0)!!
        assertIs<Outcome.Applied>(alice.receive("bob", v4, claimed, t0))
        assertEquals(claimed.adminClaim, alice.group.adminClaim, "precondition: alice's phone shows the claim")
        // carol still hears alice. Alice's phone repeats its copy, with the claim in it, as its own change
        val carol = carol().apply { store.heard = t0 - day }
        assertIs<Outcome.Rejected>(carol.receive("bob", v4, claimed, t0), "carol's own check refuses the claim")
        carol.receive("alice", v4, alice.group, t0 + 1)
        assertNull(carol.group.adminClaim, "and alice's phone cannot bring it as an admin's word")
        carol.receiveRaw("alice", alice.group, CircleWire.encode(alice.group, CircleMerge.unchanged(alice.group)), t0 + 2)
        val renamed = alice.group.copy(name = "Kruh B", version = alice.group.version + 1)
        assertIs<Outcome.Applied>(carol.receive("alice", alice.group, renamed, t0 + 3))
        assertEquals("Kruh B", carol.group.name)
        assertNull(carol.group.adminClaim)
        assertNull(seen(carol, claimed.adminClaim!!), "no wait started on carol's phone")
        // so bob's takeover finds no claim there, now or after the wait
        val taken = CircleSuccession.takeOver(claimed, "bob", t0 + 15 * day)!!
        carol.store.heard = t0 + 14 * day
        assertIs<Outcome.Rejected>(carol.receive("bob", claimed, taken, t0 + 15 * day))
        assertEquals(setOf("alice"), carol.group.effectiveAdmins)

        // finding 8: the same through an update that only names a takeover, sent to the admin alone
        val alice2 = alice()
        val tagged = CircleWire.encode(taken, CircleMerge.unchanged(taken), takeover = claimed.adminClaim)
        assertIs<Outcome.Applied>(alice2.receiveRaw("bob", taken, tagged, t0))
        assertEquals(claimed.adminClaim, alice2.group.adminClaim)
        val carol2 = carol().apply { store.heard = t0 - day }
        carol2.receive("alice", v4, alice2.group, t0 + 1)
        assertNull(carol2.group.adminClaim)
        // a copy without a change (as an older release sends it) and a first copy bring no open claim either
        val legacy = alice2.group.copy(version = 9)
        carol2.receiveRaw("alice", legacy, Wire.json.encodeToString(Group.serializer(), legacy), t0 + 2)
        assertEquals(9L, carol2.group.version)
        assertNull(carol2.group.adminClaim)
        val fresh = Device("carol", setOf("alice", "bob"))
        fresh.receive("alice", v4, alice2.group, t0 + 3)
        assertNull(fresh.store.group("c1")?.adminClaim)
    }

    /** Ninth audit, finding 7 (and 5 on a member's phone). */
    @Test
    fun `a kept claim that is sent again has to wait again, also on the admin's own phone`() {
        val alice = alice()
        val x = CircleSuccession.claim(v4, "bob", null, t0)!!
        assertIs<Outcome.Applied>(alice.receive("bob", v4, x, t0))
        assertEquals(t0, seen(alice, x.adminClaim!!))
        alice.store.putGroup(CircleSuccession.keep(alice.group, "alice")!!)
        // twenty days later carol's phone claims (z), which alice's phone shows; bob's changed app then sends its old
        // claim x again as open. Two claims that cross: bob's, the smaller id, takes the place of carol's
        val at = t0 + 20 * day
        val z = alice.group.copy(adminClaim = app.pulse4.sharing.AdminClaim("carol", at, at + CircleSuccession.WAIT_MS), version = 9)
        assertIs<Outcome.Applied>(alice.receive("carol", alice.group, z, at))
        assertEquals(z.adminClaim, alice.group.adminClaim, "a new claim after a kept one is shown")
        val again = z.copy(adminClaim = x.adminClaim, version = 10)
        // Tenth audit, follow-up: the store now says whether the device itself was there. Alice's phone was, all
        // these days (the same story for a phone that was away is told in CircleAdminPresenceProtocolTest).
        alice.store.thereSince = at - 20 * day
        assertIs<Outcome.Applied>(alice.receive("bob", z, again, at + 1))
        assertEquals(x.adminClaim, alice.group.adminClaim, "precondition: x is open again on alice's phone")
        assertEquals(at + 1, seen(alice, x.adminClaim!!), "and counts from its return, not from twenty days ago")
        // so a takeover on x is not followed: alice has her two weeks again
        val taken = CircleSuccession.takeOver(again, "bob", at + 2)!!
        assertIs<Outcome.Rejected>(alice.receive("bob", again, taken, at + 2))
        assertEquals(setOf("alice"), alice.group.effectiveAdmins, "it used to make bob the admin on alice's own phone at once")
        val repeat = CircleWire.encode(taken, CircleMerge.unchanged(taken), takeover = x.adminClaim)
        assertIs<Outcome.Rejected>(alice.receiveRaw("bob", taken, repeat, at + 12 * day))
        assertEquals(setOf("alice"), alice.group.effectiveAdmins)
    }

    /** Ninth audit, findings 5 and 7: a copy that holds a claim nobody noted the time of. */
    @Test
    fun `a claim stored without a note of its time counts from the moment a takeover brings it up`() {
        val old = CircleSuccession.claim(v4, "bob", null, t0 - 60 * day)!!
        val carol = Device("carol", setOf("alice", "bob")).apply { store.putGroup(old) }
        val taken = CircleSuccession.takeOver(old, "bob", t0)!!
        assertIs<Outcome.Stale>(carol.receive("bob", old, taken, t0))
        assertEquals(setOf("alice"), carol.group.effectiveAdmins, "by the claim's own dates the wait was over; it used to be followed")
        assertEquals(t0, seen(carol, old.adminClaim!!))
        val again = CircleWire.encode(taken, CircleMerge.unchanged(taken), takeover = old.adminClaim)
        assertIs<Outcome.Rejected>(carol.receiveRaw("bob", taken, again, t0 + 7 * day))
        assertIs<Outcome.Applied>(carol.receiveRaw("bob", taken, again, t0 + 13 * day))
        assertEquals(setOf("bob"), carol.group.effectiveAdmins)
    }

    @Test
    fun `an admin on an older release ends a claim by changing the circle`() {
        val carol = carol().apply { store.heard = t0 - 40 * day }
        val claimed = CircleSuccession.claim(v4, "bob", null, t0)!!
        assertIs<Outcome.Applied>(carol.receive("bob", v4, claimed, t0))
        val legacy = v4.copy(name = "Kruh B", version = 9)
        assertIs<Outcome.Applied>(carol.receiveRaw("alice", legacy, Wire.json.encodeToString(Group.serializer(), legacy), t0 + day))
        assertEquals("alice", carol.group.adminClaim?.keptBy)
        val taken = CircleSuccession.takeOver(claimed, "bob", t0 + 15 * day)!!
        assertIs<Outcome.Rejected>(carol.receive("bob", claimed, taken, t0 + 15 * day))
    }
}
