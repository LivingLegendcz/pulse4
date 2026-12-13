package app.pulse4.sync

import app.pulse4.sharing.CircleAdminPolicy
import app.pulse4.sharing.Group
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** December 2026 audit: membership updates need a member-admin and a bounded version step. */
class SecurityAudit202612ReceiverTest {
    private fun send(rx: Receiver, from: String, g: Group, at: Long): Outcome =
        rx.receive(from, Wire.encode(MessageBuilder(from).build("carol", Kinds.MEMBERSHIP_UPDATE, "group", g.id, g.version, Wire.json.encodeToString(Group.serializer(), g), at)), at)

    @Test
    fun `admin removed from members can no longer update the circle`() {
        val store = MemReceiverStore(setOf("alice", "bob"))
        val rx = Receiver("carol", store, BuiltInHandlers.all(), AckSink { _, _ -> })
        // what carol stored after alice deleted bob with the old code: bob still in admins, not in members
        store.putGroup(Group("c1", "Kruh", "alice", "alice", setOf("alice", "carol"), 5, admins = setOf("alice", "bob")))
        val readd = Group("c1", "Kruh", "alice", "alice", setOf("alice", "bob", "carol"), 6, admins = setOf("alice", "bob"))
        assertEquals(RejectReason.NOT_PERMITTED, assertIs<Outcome.Rejected>(send(rx, "bob", readd, 100)).reason)
        // the remaining member-admin still can
        assertIs<Outcome.Applied>(send(rx, "alice", readd.copy(members = setOf("alice", "carol"), admins = setOf("alice")), 101))
    }

    @Test
    fun `a new circle needs an author who is a member and a sane version`() {
        val store = MemReceiverStore(setOf("alice", "bob"))
        val rx = Receiver("carol", store, BuiltInHandlers.all(), AckSink { _, _ -> })
        val ghostAdmin = Group("c2", "Kruh", "bob", "bob", setOf("alice", "carol"), 1, admins = setOf("bob"))
        assertEquals(RejectReason.NOT_PERMITTED, assertIs<Outcome.Rejected>(send(rx, "bob", ghostAdmin, 100)).reason)
        val huge = Group("c3", "Kruh", "bob", "bob", setOf("bob", "carol"), CircleAdminPolicy.MAX_VERSION_STEP + 1)
        assertEquals(RejectReason.INVALID_PAYLOAD, assertIs<Outcome.Rejected>(send(rx, "bob", huge, 101)).reason)
    }

    @Test
    fun `a co-admin cannot jump the version to block later updates`() {
        val store = MemReceiverStore(setOf("alice", "bob"))
        val rx = Receiver("carol", store, BuiltInHandlers.all(), AckSink { _, _ -> })
        store.putGroup(Group("c4", "Kruh", "alice", "alice", setOf("alice", "bob", "carol"), 5, admins = setOf("alice", "bob")))
        val jump = Group("c4", "Kruh", "alice", "alice", setOf("alice", "bob", "carol"), Long.MAX_VALUE - 1, admins = setOf("alice", "bob"))
        assertEquals(RejectReason.INVALID_PAYLOAD, assertIs<Outcome.Rejected>(send(rx, "bob", jump, 100)).reason)
    }
}
