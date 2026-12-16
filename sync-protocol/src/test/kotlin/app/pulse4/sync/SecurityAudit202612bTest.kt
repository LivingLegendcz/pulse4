package app.pulse4.sync

import app.pulse4.sharing.AdminHandover
import app.pulse4.sharing.Group
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Second December 2026 audit: version races on circles and parked permanent failures in the outbox. */
class SecurityAudit202612bTest {
    /** A store that keeps the author of each received circle copy, as RoomReceiverStore does. */
    private class AuthorStore(val inner: MemReceiverStore) : ReceiverStore by inner {
        val authors = HashMap<String, String>()
        override fun groupAuthor(groupId: String) = authors[groupId]
        override fun putGroup(group: Group) { inner.putGroup(group); authors.remove(group.id) }
        override fun putGroup(group: Group, author: String) { inner.putGroup(group); authors[group.id] = author }
    }

    private fun send(rx: Receiver, from: String, g: Group, at: Long, kind: String = Kinds.MEMBERSHIP_UPDATE): Outcome =
        rx.receive(from, Wire.encode(MessageBuilder(from).build("carol", kind, "group", g.id, g.version, Wire.json.encodeToString(Group.serializer(), g), at)), at)

    private val base = Group("c1", "Kruh", "alice", "alice", setOf("alice", "bob", "carol"), 5, admins = setOf("alice", "bob"))

    @Test
    fun `a removed admin cannot outrun its removal with a version jump`() {
        val store = AuthorStore(MemReceiverStore(setOf("alice", "bob")))
        val rx = Receiver("carol", store, BuiltInHandlers.all(), AckSink { _, _ -> })
        store.putGroup(base)
        // bob races alice's removal with a large step: carol stores it first
        assertIs<Outcome.Applied>(send(rx, "bob", base.copy(name = "Bobův", version = 50_005), 100))
        // alice's removal of bob (v6) is older but removes the author of the stored copy: it wins
        val removal = base.copy(members = setOf("alice", "carol"), admins = setOf("alice"), version = 6)
        assertIs<Outcome.Applied>(send(rx, "alice", removal, 101))
        // the copy comes from a release that does not count removals: bob's removal is counted here (review B-03)
        assertEquals(removal.copy(removals = mapOf("bob" to 1), demotions = mapOf("bob" to 1)), store.group("c1"))
        // alice's next honest +1 update is no longer stale, and bob has no authority left
        assertIs<Outcome.Applied>(send(rx, "alice", removal.copy(name = "Kruh 2", version = 7), 102))
        assertEquals(RejectReason.NOT_PERMITTED, assertIs<Outcome.Rejected>(send(rx, "bob", base.copy(version = 60_000), 103)).reason)
    }

    @Test
    fun `an older update that does not remove the stored author stays stale`() {
        val store = AuthorStore(MemReceiverStore(setOf("alice", "bob")))
        val rx = Receiver("carol", store, BuiltInHandlers.all(), AckSink { _, _ -> })
        store.putGroup(base)
        assertIs<Outcome.Applied>(send(rx, "bob", base.copy(name = "Nový", version = 7), 100))
        assertIs<Outcome.Stale>(send(rx, "alice", base.copy(name = "Starší", version = 6), 101))
        // and a copy written locally (no recorded author) is never rolled back
        store.putGroup(base.copy(version = 9))
        assertIs<Outcome.Stale>(send(rx, "alice", base.copy(members = setOf("alice", "carol"), admins = setOf("alice"), version = 8), 102))
    }

    @Test
    fun `handover target cannot jump the version when it accepts`() {
        val store = AuthorStore(MemReceiverStore(setOf("alice", "bob")))
        val rx = Receiver("carol", store, BuiltInHandlers.all(), AckSink { _, _ -> })
        val pending = Group(
            "c2", "Kruh", "alice", "alice", setOf("alice", "bob", "carol"), 5, admins = setOf("alice"),
            pendingAdminHandover = AdminHandover(targetMemberId = "bob", initiatedBy = "alice", initiatedAtMs = 0, expiresAtMs = 10_000_000),
        )
        store.putGroup(pending)
        val accepted = pending.copy(admins = setOf("bob"), adminId = "bob", members = setOf("bob", "carol"), pendingAdminHandover = null)
        assertEquals(RejectReason.NOT_PERMITTED, assertIs<Outcome.Rejected>(send(rx, "bob", accepted.copy(version = 90_000), 100)).reason)
        assertIs<Outcome.Applied>(send(rx, "bob", accepted.copy(version = 6), 101))
    }

    @Test
    fun `revoking a grant or removing a contact also cancels parked permanent failures`() {
        val store = InMemoryOutboxStore()
        val ob = OutboxManager(store)
        fun item(id: String, to: String, grant: String) =
            OutboxItem(id, to, Kinds.PROJECTION_UPSERT, "p", id, 1, grant, ByteArray(10), 0, state = DeliveryState.FAILED_PERMANENT)
        store.insert(item("e1", "bob", "g1"))
        store.insert(item("e2", "dave", "g2"))
        store.insert(item("e3", "erin", "g3"))
        ob.cancelForGrant("g1")
        ob.cancelForRecipient("dave")
        assertEquals(1, ob.requeuePermanentFailures(0))
        assertEquals(DeliveryState.CANCELLED, store.find("e1")!!.state)
        assertEquals(DeliveryState.CANCELLED, store.find("e2")!!.state)
        assertTrue(ob.due(1).map { it.eventId } == listOf("e3"))
    }
}
