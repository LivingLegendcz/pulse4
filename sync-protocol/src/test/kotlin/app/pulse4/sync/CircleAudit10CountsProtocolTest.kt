package app.pulse4.sync

import app.pulse4.sharing.CircleAdminPolicy
import app.pulse4.sharing.CircleHistory
import app.pulse4.sharing.CircleMerge
import app.pulse4.sharing.Group
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Tenth audit, findings 5 and 32, as the devices of a circle see them: an admin (or the member a circle is being
 * handed to) wrote the cap of the history counts next to its own name, and from then on its removal or demotion was a
 * message that every device refused as malformed.
 */
class CircleAudit10CountsProtocolTest {
    /** Keeps the author of each received copy, as RoomReceiverStore does (a local save drops it). */
    private class AuthorStore(val inner: MemReceiverStore) : ReceiverStore by inner {
        val authors = HashMap<String, String>()
        override fun groupAuthor(groupId: String) = authors[groupId]
        override fun groupChangedLocally(groupId: String) = authors[groupId] == null
        override fun putGroup(group: Group) { inner.putGroup(group); authors.remove(group.id) }
        override fun putGroup(group: Group, author: String) { inner.putGroup(group); authors[group.id] = author }
    }

    private class Device(val id: String) {
        val store = AuthorStore(MemReceiverStore(setOf("alice", "bob", "carol", "dave", "mallory") - id))
        private val rx = Receiver(id, store, BuiltInHandlers.all(), AckSink { _, _ -> })

        /** An update as the current release sends it: the whole circle plus the author's change. */
        fun receive(from: String, base: Group, updated: Group, at: Long): Outcome =
            receiveRaw(from, updated, CircleWire.encode(updated, CircleMerge.between(base, updated)), at)

        /** An update as 0.2.15 and older send it: the whole circle only. */
        fun receiveLegacy(from: String, g: Group, at: Long): Outcome =
            receiveRaw(from, g, Wire.json.encodeToString(Group.serializer(), g), at)

        fun receiveRaw(from: String, g: Group, payload: String, at: Long): Outcome = rx.receive(
            from, Wire.encode(MessageBuilder(from).build(id, Kinds.MEMBERSHIP_UPDATE, "group", g.id, g.version, payload, at)), at,
        )
        val group get() = store.group("c1")!!
    }

    private val oldCap = 1_000_000
    private val v4 = Group(
        "c1", "Kruh", "alice", "alice", setOf("alice", "bob", "carol", "dave", "mallory"), 4, admins = setOf("alice", "bob", "mallory"),
    )

    private fun device(id: String, from: String? = "alice") = Device(id).apply { if (from == null) store.putGroup(v4) else store.putGroup(v4, from) }

    private fun malformed(o: Outcome) = assertEquals(RejectReason.INVALID_PAYLOAD, assertIs<Outcome.Rejected>(o).reason)

    @Test
    fun `an admin that wrote the cap next to its own name is removed on every device`() {
        val alice = device("alice", from = null)
        val bob = device("bob")
        val carol = device("carol")
        val dave = device("dave")
        // mallory's changed app: the cap of both counts next to its own name. Dave's phone never gets that copy
        val inflated = v4.copy(removals = mapOf("mallory" to oldCap), demotions = mapOf("mallory" to oldCap), version = 5)
        for (d in listOf(alice, bob, carol)) assertIs<Outcome.Applied>(d.receive("mallory", v4, inflated, 100))
        assertEquals(oldCap, alice.group.removals["mallory"], "precondition: alice's copy holds the count")

        // alice removes mallory. The update carries 1 000 001: every device used to refuse it as malformed
        val before = alice.group
        val removed = assertNotNull(CircleAdminPolicy.removeMember(before, "alice", "mallory"))
        for (d in listOf(bob, carol, dave)) {
            assertIs<Outcome.Applied>(d.receive("alice", before, removed, 101), d.id)
            assertFalse("mallory" in d.group.members, d.id)
            assertFalse("mallory" in d.group.effectiveAdmins, d.id)
        }
        // and alice's later updates are taken too: her copy is not frozen
        val renamed = removed.copy(name = "Kruh 2", version = removed.version + 1)
        for (d in listOf(bob, carol, dave)) {
            assertIs<Outcome.Applied>(d.receive("alice", removed, renamed, 102), d.id)
            assertEquals("Kruh 2", d.group.name)
        }
        // what mallory's phone still sends changes nothing any more
        val again = inflated.copy(name = "Mallory", version = 99)
        for (d in listOf(bob, carol, dave)) {
            assertIs<Outcome.Rejected>(d.receive("mallory", inflated, again, 103))
            assertFalse("mallory" in d.group.members, d.id)
        }
    }

    @Test
    fun `an admin that wrote the cap next to its own name is demoted on every device`() {
        val alice = device("alice", from = null)
        val carol = device("carol")
        val dave = device("dave")
        val inflated = v4.copy(demotions = mapOf("mallory" to oldCap), version = 5)
        for (d in listOf(alice, carol)) assertIs<Outcome.Applied>(d.receive("mallory", v4, inflated, 100))
        val before = alice.group
        val demoted = assertNotNull(CircleAdminPolicy.demoteAdmin(before, "alice", "mallory"))
        for (d in listOf(carol, dave)) {
            assertIs<Outcome.Applied>(d.receive("alice", before, demoted, 101), d.id)
            assertEquals(setOf("alice", "bob"), d.group.effectiveAdmins, d.id)
            // mallory is a plain member now: its changes are refused
            val edit = inflated.copy(name = "Mallory", version = 99)
            assertEquals(RejectReason.NOT_PERMITTED, assertIs<Outcome.Rejected>(d.receive("mallory", inflated, edit, 102)).reason)
        }
    }

    @Test
    fun `the count a member can hold leaves room for its removal, and the last count is never a member's`() {
        val top = CircleHistory.MAX_COUNT
        val carol = device("carol")
        // a member or an admin with the last count next to its name: no such copy is taken
        malformed(carol.receive("mallory", v4, v4.copy(removals = mapOf("mallory" to top), version = 5), 100))
        malformed(carol.receive("mallory", v4, v4.copy(demotions = mapOf("mallory" to top), version = 5), 100))
        malformed(carol.receive("mallory", v4, v4.copy(removals = mapOf("erin" to top + 1), version = 5), 100))
        // the largest count it can write is one below; its removal then is the last count, and that is for good
        val inflated = v4.copy(removals = mapOf("mallory" to top - 1), demotions = mapOf("mallory" to top - 1), version = 5)
        assertIs<Outcome.Applied>(carol.receive("mallory", v4, inflated, 101))
        val removed = assertNotNull(CircleAdminPolicy.removeMember(inflated, "alice", "mallory"))
        assertIs<Outcome.Applied>(carol.receive("alice", inflated, removed, 102))
        assertFalse("mallory" in carol.group.members)
        assertEquals(top, carol.group.removals["mallory"])
        assertNull(CircleAdminPolicy.addMember(carol.group, "alice", "mallory"), "nobody adds it again")
        // an admin whose changed app lists it again all the same is not taken either
        val back = removed.copy(members = removed.members + "mallory", version = removed.version + 1)
        malformed(carol.receive("bob", removed, back, 103))
        assertFalse("mallory" in carol.group.members)
    }

    @Test
    fun `the member a circle is handed to writes nothing into its history but the handover`() {
        val offered = assertNotNull(CircleAdminPolicy.initiateHandover(v4.copy(admins = setOf("alice")), "alice", "carol", nowMs = 1_000))
        val accepted = assertNotNull(CircleAdminPolicy.acceptHandover(offered, "carol", 2_000, removeInitiator = true))
        assertEquals(mapOf("alice" to 1), accepted.removals)
        // carol's changed app accepts the offer and writes counts of its own making next to other names
        val forged = accepted.copy(
            removals = accepted.removals + mapOf("mallory" to oldCap, "bob" to 7, "erin" to CircleHistory.MAX_COUNT),
            demotions = accepted.demotions + mapOf("mallory" to oldCap, "bob" to CircleHistory.MAX_COUNT),
        )
        assertTrue(CircleHistory.wellFormed(forged), "precondition: nothing in it is malformed")
        val withChange = Device("bob").apply { store.putGroup(offered, "alice") }
        assertIs<Outcome.Applied>(withChange.receive("carol", offered, forged, 2_000))
        val asOldRelease = Device("dave").apply { store.putGroup(offered, "alice") }
        assertIs<Outcome.Applied>(asOldRelease.receiveLegacy("carol", forged, 2_000))
        for (d in listOf(withChange, asOldRelease)) {
            assertEquals(setOf("carol"), d.group.effectiveAdmins, "the handover itself is taken")
            assertFalse("alice" in d.group.members)
            assertEquals(accepted.removals, d.group.removals, "${d.id}: the history is the one this device counts itself")
            assertEquals(accepted.demotions, d.group.demotions, d.id)
        }
    }

    /** Finding 32: an admin on a release without changes or history removes the member with the inflated count. */
    @Test
    fun `a removal taken by version leaves a copy whose next update every device takes`() {
        val bob = device("bob")
        val carol = device("carol")
        val inflated = v4.copy(removals = mapOf("mallory" to oldCap), demotions = mapOf("mallory" to oldCap), version = 5)
        for (d in listOf(bob, carol)) assertIs<Outcome.Applied>(d.receive("mallory", v4, inflated, 100))
        val byVersion = Group("c1", "Kruh", "alice", "alice", setOf("alice", "bob", "carol", "dave"), 6, admins = setOf("alice", "bob"))
        for (d in listOf(bob, carol)) {
            assertIs<Outcome.Applied>(d.receiveLegacy("alice", byVersion, 101))
            assertFalse("mallory" in d.group.members)
            assertEquals(oldCap + 1, d.group.removals["mallory"])
            assertTrue(CircleHistory.wellFormed(d.group), "${d.id} stores a history the others take: ${d.group.removals}")
        }
        // bob, an admin, changes the circle next: carol used to refuse that update, and every later one, as malformed
        val before = bob.group
        val renamed = before.copy(name = "Kruh 2", version = before.version + 1)
        assertIs<Outcome.Applied>(carol.receive("bob", before, renamed, 102))
        assertEquals("Kruh 2", carol.group.name)
    }

    @Test
    fun `a copy without a change brings no counts of its sender's making`() {
        val carol = device("carol")
        // bob's changed app sends its whole copy the way an older release does, with a history written by hand
        val forged = v4.copy(
            version = 5, removals = mapOf("dave" to oldCap, "erin" to CircleHistory.MAX_COUNT), demotions = mapOf("alice" to oldCap),
        )
        assertIs<Outcome.Applied>(carol.receiveLegacy("bob", forged, 100))
        assertEquals(5L, carol.group.version, "the copy is taken by version, as before")
        assertEquals(emptyMap(), carol.group.removals, "its history is not")
        assertEquals(emptyMap(), carol.group.demotions)
    }
}
