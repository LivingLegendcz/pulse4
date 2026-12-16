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
    fun `a device that missed the claim takes the takeover only when the admin was silent there too`() {
        val claimed = CircleSuccession.claim(v4, "bob", null, t0)!!
        val taken = CircleSuccession.takeOver(claimed, "bob", t0 + 15 * day)!!
        val silent = carol().apply { store.heard = t0 - 40 * day }
        assertIs<Outcome.Applied>(silent.receive("bob", claimed, taken, t0 + 15 * day))
        assertEquals(setOf("bob"), silent.group.effectiveAdmins)
        val inTouch = carol().apply { store.heard = t0 + 3 * day }
        assertIs<Outcome.Rejected>(inTouch.receive("bob", claimed, taken, t0 + 15 * day))
        assertEquals(setOf("alice"), inTouch.group.effectiveAdmins)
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
