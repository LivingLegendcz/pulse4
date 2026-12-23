package app.pulse4.sync

import app.pulse4.sharing.AdminClaim
import app.pulse4.sharing.CircleAdminPolicy
import app.pulse4.sharing.CircleMerge
import app.pulse4.sharing.CircleSuccession
import app.pulse4.sharing.Group
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * Tenth audit, findings 6 and 7: a claim rests on the admins' silence. Once a phone took anything from an admin
 * after it began to hold a claim, that claim leads to no takeover there, whichever claim the admin's phone showed.
 */
class CircleAudit10ClaimProtocolTest {
    /** Keeps when each author was last heard from, as the app's store does from its receipts. */
    private class HeardStore(val inner: MemReceiverStore) : ReceiverStore by inner {
        val heardAt = HashMap<String, Long>()

        override fun recordReceipt(eventId: String, contentHash: String, author: String, appliedAtMs: Long) {
            inner.recordReceipt(eventId, contentHash, author, appliedAtMs)
            heardAt[author] = maxOf(heardAt[author] ?: Long.MIN_VALUE, appliedAtMs)
        }

        override fun lastHeardFrom(identities: Set<String>): Long? = identities.mapNotNull { heardAt[it] }.maxOrNull()
    }

    private class Device(val id: String, start: Group, adminsLastHeard: Long?) {
        val store = HeardStore(MemReceiverStore(ALL - id))
        private val rx = Receiver(id, store, BuiltInHandlers.all(), AckSink { _, _ -> })
        private var n = 0

        init {
            store.putGroup(start)
            if (adminsLastHeard != null) start.effectiveAdmins.forEach { store.heardAt[it] = adminsLastHeard }
        }

        fun receive(from: String, base: Group, updated: Group, at: Long): Outcome =
            receiveRaw(from, updated, CircleWire.encode(updated, CircleMerge.between(base, updated)), at)

        fun receiveRaw(from: String, g: Group, payload: String, at: Long): Outcome = rx.receive(
            from, Wire.encode(MessageBuilder(from).build(id, Kinds.MEMBERSHIP_UPDATE, "group", g.id, g.version, payload, at)), at,
        )

        /** An acknowledgement from [from]: its phone is on and took a message of this device. */
        fun receiveAck(from: String, at: Long) {
            val ref = "ref-${n++}"
            val payload = Wire.json.encodeToString(Ack.serializer(), Ack(ref, Ack.Status.ACCEPTED))
            rx.receive(from, Wire.encode(MessageBuilder(from) { "ack-$ref" }.build(id, Kinds.ACK, "ack", ref, 0, payload, at)), at)
            assertEquals(at, store.heardAt[from], "the acknowledgement was taken")
        }

        val group get() = store.group("c1")!!
    }

    private val day = 24L * 60 * 60 * 1000
    private val t0 = 1_800_000_000_000L
    private val silentSince = t0 - 40 * day
    private val v4 = Group("c1", "Kruh", "alice", "alice", setOf("adam", "alice", "bob", "carol", "dave"), 4, admins = setOf("alice"))

    private fun member(id: String) = Device(id, v4, silentSince)

    private fun claimOf(who: String, at: Long) = v4.copy(adminClaim = AdminClaim(who, at, at + CircleSuccession.WAIT_MS), version = v4.version + 1)

    private fun takeover(claimed: Group, at: Long): Pair<Group, String> {
        val taken = assertNotNull(CircleSuccession.takeOver(claimed, claimed.adminClaim!!.claimantId, at))
        return taken to CircleWire.encode(taken, CircleMerge.between(claimed, taken), takeover = claimed.adminClaim)
    }

    @Test
    fun `finding 6 - a keep of the claim the admin was sent ends the other claim the members were sent`() {
        // bob's changed app sends one claim to alice and another one, a second apart, to the members
        val forAlice = claimOf("bob", t0)
        val forMembers = claimOf("bob", t0 + 1000)
        val alice = Device("alice", v4, null)
        val carol = member("carol")
        assertIs<Outcome.Applied>(alice.receive("bob", v4, forAlice, t0 + 1))
        assertIs<Outcome.Applied>(carol.receive("bob", v4, forMembers, t0 + 1001))
        assertEquals(forMembers.adminClaim, carol.group.adminClaim)
        // alice keeps the role against the claim her phone shows
        val kept = assertNotNull(CircleSuccession.keep(alice.group, "alice"))
        assertIs<Outcome.Applied>(carol.receive("alice", alice.group, kept, t0 + day))
        assertEquals("alice", carol.group.adminClaim?.keptBy, "the claim carol holds is over, although the keep names another")
        assertNull(CircleSuccession.openClaim(carol.group))
        // bob takes over on the claim alice never saw
        val (taken, payload) = takeover(forMembers, t0 + 16 * day)
        assertEquals(RejectReason.NOT_PERMITTED, assertIs<Outcome.Rejected>(carol.receiveRaw("bob", taken, payload, t0 + 16 * day)).reason)
        assertEquals(setOf("alice"), carol.group.effectiveAdmins)
        assertEquals(RejectReason.NOT_PERMITTED, assertIs<Outcome.Rejected>(carol.receiveRaw("bob", taken, payload, t0 + 40 * day)).reason)
        assertEquals(setOf("alice"), carol.group.effectiveAdmins)
    }

    @Test
    fun `finding 7 - a claim passed on in another member's name does not shield the real one from the admin's keep`() {
        // bob fills alice's phone with a claim in adam's name (it stays there: adam's id is the smaller one) ...
        val forged = claimOf("adam", t0)
        val real = claimOf("bob", t0 + 1000)
        val alice = Device("alice", v4, null)
        val carol = member("carol")
        assertIs<Outcome.Applied>(alice.receive("bob", v4, forged, t0 + 1))
        assertEquals("adam", alice.group.adminClaim?.claimantId)
        // ... and sends its own claim to the members; carol passes it on, alice's phone keeps showing adam's
        assertIs<Outcome.Applied>(carol.receive("bob", v4, real, t0 + 1001))
        alice.receive("carol", v4, real, t0 + 1002)
        alice.receive("bob", v4, real, t0 + 1003)
        assertEquals("adam", alice.group.adminClaim?.claimantId)
        // alice keeps the role against what she is shown
        val kept = assertNotNull(CircleSuccession.keep(alice.group, "alice"))
        assertIs<Outcome.Applied>(carol.receive("alice", alice.group, kept, t0 + day))
        assertNull(CircleSuccession.openClaim(carol.group), "bob's claim is over on carol's phone too")
        val (taken, payload) = takeover(real, t0 + 16 * day)
        assertIs<Outcome.Rejected>(carol.receiveRaw("bob", taken, payload, t0 + 16 * day))
        assertEquals(setOf("alice"), carol.group.effectiveAdmins)
        // alice's own phone does not follow a takeover on a claim it never held either
        alice.store.putGroup(kept)
        alice.receiveRaw("bob", taken, payload, t0 + 16 * day)
        assertEquals(setOf("alice"), alice.group.effectiveAdmins)
    }

    @Test
    fun `any change of an admin ends the open claim, also one that names no claim`() {
        val claimed = claimOf("bob", t0)
        val carol = member("carol")
        assertIs<Outcome.Applied>(carol.receive("bob", v4, claimed, t0 + 1))
        // alice's phone never got the claim; she adds a member
        val withErin = assertNotNull(CircleAdminPolicy.addMember(v4, "alice", "erin"))
        assertIs<Outcome.Applied>(carol.receive("alice", v4, withErin, t0 + 2 * day))
        assertEquals("alice", carol.group.adminClaim?.keptBy)
        assertEquals(true, "erin" in carol.group.members)
        val (taken, payload) = takeover(claimed, t0 + 16 * day)
        assertIs<Outcome.Rejected>(carol.receiveRaw("bob", taken, payload, t0 + 16 * day))
        assertEquals(setOf("alice"), carol.group.effectiveAdmins)
    }

    @Test
    fun `a phone that took an acknowledgement from the admin since the claim does not follow the takeover`() {
        val claimed = claimOf("bob", t0)
        val carol = member("carol")
        val dave = member("dave")
        assertIs<Outcome.Applied>(carol.receive("bob", v4, claimed, t0 + 1))
        assertIs<Outcome.Applied>(dave.receive("bob", v4, claimed, t0 + 1))
        // alice's phone is back on day three and acknowledges a message of carol's; she never taps "keep"
        carol.receiveAck("alice", t0 + 3 * day)
        val (taken, payload) = takeover(claimed, t0 + 16 * day)
        assertEquals(RejectReason.NOT_PERMITTED, assertIs<Outcome.Rejected>(carol.receiveRaw("bob", taken, payload, t0 + 16 * day)).reason)
        assertEquals(setOf("alice"), carol.group.effectiveAdmins)
        // dave heard nothing from alice in the whole wait: the honest takeover after a real silence still works
        assertIs<Outcome.Applied>(dave.receiveRaw("bob", taken, payload, t0 + 16 * day))
        assertEquals(setOf("bob"), dave.group.effectiveAdmins)
        assertNull(dave.group.adminClaim)
    }

    @Test
    fun `an answered claim does not stand in the way of the next one after a new month of silence`() {
        val claimed = claimOf("bob", t0)
        val carol = member("carol")
        assertIs<Outcome.Applied>(carol.receive("bob", v4, claimed, t0 + 1))
        carol.receiveAck("alice", t0 + 3 * day)
        // ten days later dave claims: alice was heard from a week ago, so no
        val early = claimOf("dave", t0 + 10 * day)
        assertIs<Outcome.Rejected>(carol.receive("dave", v4, early, t0 + 10 * day))
        assertEquals("bob", carol.group.adminClaim?.claimantId)
        // a month after alice's last word (bob's claim has not stood for its four weeks here yet): yes
        val later = claimOf("dave", t0 + 24 * day)
        assertIs<Outcome.Rejected>(carol.receive("dave", v4, later, t0 + 24 * day))
        val due = claimOf("dave", t0 + 27 * day).let { it.copy(adminClaim = it.adminClaim!!.copy(claimedAtMs = t0 + 27 * day)) }
        carol.store.heardAt["alice"] = t0 - 4 * day + 1
        // (the same phone, had alice's acknowledgement come before the claim: bob's claim stays in the way)
        assertIs<Outcome.Stale>(carol.receive("dave", v4, due, t0 + 27 * day))
        carol.store.heardAt["alice"] = t0 + 2
        assertIs<Outcome.Rejected>(carol.receive("dave", v4, due, t0 + 27 * day))
        assertIs<Outcome.Applied>(carol.receive("dave", v4, due, t0 + 33 * day))
        assertEquals("dave", carol.group.adminClaim?.claimantId)
        assertNull(carol.group.adminClaim?.keptBy)
    }

    @Test
    fun `the member a circle is handed to ends the open claim by accepting`() {
        val claimed = claimOf("bob", t0)
        val dave = member("dave")
        assertIs<Outcome.Applied>(dave.receive("bob", v4, claimed, t0 + 1))
        // alice hands the circle to carol (an older release: the offer comes without a change and ends the claim)
        val offered = assertNotNull(CircleAdminPolicy.initiateHandover(dave.group.copy(adminClaim = null), "alice", "carol", nowMs = t0 + day))
        assertIs<Outcome.Applied>(dave.receiveRaw("alice", offered, Wire.json.encodeToString(Group.serializer(), offered), t0 + day))
        assertEquals("alice", dave.group.adminClaim?.keptBy)
        val (taken, payload) = takeover(claimed, t0 + 16 * day)
        assertIs<Outcome.Rejected>(dave.receiveRaw("bob", taken, payload, t0 + 16 * day))
        assertEquals(setOf("alice"), dave.group.effectiveAdmins)
    }

    private companion object {
        val ALL = setOf("adam", "alice", "bob", "carol", "dave", "erin")
    }
}
