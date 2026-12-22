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
        override fun lastHeardFrom(identities: Set<String>): Long? = heard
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
}
