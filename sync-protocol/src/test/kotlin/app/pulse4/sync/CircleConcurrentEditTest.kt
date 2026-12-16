package app.pulse4.sync

import app.pulse4.sharing.CircleAdminPolicy
import app.pulse4.sharing.CircleMerge
import app.pulse4.sharing.CircleOp
import app.pulse4.sharing.Group
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Two admins edit a circle at the same time. Every update carries its author's change, the receiver merges it into
 * its own copy, and all devices end with the same circle whatever the order of delivery. A removed member is never
 * put back by an edit that was built on a copy from before the removal.
 */
class CircleConcurrentEditTest {
    /** Keeps the author of each received copy, as RoomReceiverStore does (a local save drops it). */
    private class AuthorStore(val inner: MemReceiverStore) : ReceiverStore by inner {
        val authors = HashMap<String, String>()
        override fun groupAuthor(groupId: String) = authors[groupId]
        override fun groupChangedLocally(groupId: String) = authors[groupId] == null
        override fun putGroup(group: Group) { inner.putGroup(group); authors.remove(group.id) }
        override fun putGroup(group: Group, author: String) { inner.putGroup(group); authors[group.id] = author }
    }

    private class Device(val id: String, contacts: Set<String>) {
        val store = AuthorStore(MemReceiverStore(contacts))
        val rx = Receiver(id, store, BuiltInHandlers.all(), AckSink { _, _ -> })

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

    private val v4 = Group("c1", "Kruh", "alice", "alice", setOf("alice", "bob", "carol", "mallory"), 4, admins = setOf("alice", "bob"))

    private fun view(g: Group) = "v${g.version} members=${g.members.sorted()} admins=${g.effectiveAdmins.sorted()} name=${g.name}"

    @Test
    fun `a removal and a concurrent promotion end as the same circle on every device`() {
        val aliceRemoval = CircleAdminPolicy.withoutMember(v4, "mallory") // v5 on alice's phone
        val bobPromotion = CircleAdminPolicy.promoteAdmin(v4, "bob", "carol")!! // v5 on bob's phone
        assertEquals(aliceRemoval.version, bobPromotion.version)

        val alice = Device("alice", setOf("bob", "carol", "mallory")).apply { store.putGroup(aliceRemoval) }
        val bob = Device("bob", setOf("alice", "carol", "mallory")).apply { store.putGroup(bobPromotion) }
        val carol = Device("carol", setOf("alice", "bob", "mallory")).apply { store.putGroup(v4, "alice") }
        val mallory = Device("mallory", setOf("alice", "bob", "carol")).apply { store.putGroup(v4, "alice") }

        assertIs<Outcome.Applied>(alice.receive("bob", v4, bobPromotion, 100))
        assertIs<Outcome.Applied>(bob.receive("alice", v4, aliceRemoval, 100))
        // carol gets the promotion first, mallory the removal first
        assertIs<Outcome.Applied>(carol.receive("bob", v4, bobPromotion, 100))
        assertIs<Outcome.Applied>(carol.receive("alice", v4, aliceRemoval, 101))
        assertIs<Outcome.Applied>(mallory.receive("alice", v4, aliceRemoval, 100))
        assertIs<Outcome.Applied>(mallory.receive("bob", v4, bobPromotion, 101))

        val views = listOf(alice, bob, carol, mallory).associate { it.id to view(it.group) }
        assertEquals(1, views.values.toSet().size, "final copies=$views")
        assertEquals(setOf("alice", "bob", "carol"), alice.group.members)
        assertEquals(setOf("alice", "bob", "carol"), alice.group.effectiveAdmins)
        assertEquals(6L, alice.group.version)
        // a merged copy is the device's own combination, not a peer's copy
        assertEquals(null, carol.store.groupAuthor("c1"))
        // delivering the same updates again changes nothing
        assertIs<Outcome.Stale>(carol.receive("alice", v4, aliceRemoval, 102))
        assertIs<Outcome.Stale>(carol.receive("bob", v4, bobPromotion, 103))
        assertEquals(6L, carol.group.version)
    }

    @Test
    fun `a member removed by one admin is not put back by the other admin's later edits`() {
        // alice removes mallory (v5); bob, unaware, renames the circle on his copy (also v5) and then promotes carol (v6)
        val aliceRemoval = CircleAdminPolicy.withoutMember(v4, "mallory")
        val bobRename = v4.copy(name = "Kruh 2", version = 5)
        val bobPromote = CircleAdminPolicy.promoteAdmin(bobRename, "bob", "carol")!!
        assertTrue("mallory" in bobPromote.members)

        val carol = Device("carol", setOf("alice", "bob")).apply { store.putGroup(v4, "alice") }
        assertIs<Outcome.Applied>(carol.receive("bob", v4, bobRename, 100))
        assertIs<Outcome.Applied>(carol.receive("alice", v4, aliceRemoval, 101))
        assertIs<Outcome.Applied>(carol.receive("bob", bobRename, bobPromote, 102))

        // alice's own device (the remover): her removal is a local save
        val alice = Device("alice", setOf("bob", "carol")).apply { store.putGroup(aliceRemoval) }
        assertIs<Outcome.Applied>(alice.receive("bob", v4, bobRename, 100))
        assertIs<Outcome.Applied>(alice.receive("bob", bobRename, bobPromote, 102))

        // bob's device learns of the removal last: his copy is already past v5, so he gets it with alice's merged copy
        val bob = Device("bob", setOf("alice", "carol")).apply { store.putGroup(bobPromote) }
        assertIs<Outcome.Stale>(bob.receive("alice", v4, aliceRemoval, 103))
        assertIs<Outcome.Applied>(bob.receive("alice", bobPromote, alice.group, 104))

        for (d in listOf(alice, bob, carol)) {
            assertFalse("mallory" in d.group.members, "${d.id}: ${view(d.group)}")
            assertEquals("Kruh 2", d.group.name, "${d.id} keeps the rename")
            assertTrue("carol" in d.group.effectiveAdmins, "${d.id} keeps the promotion")
        }
        assertEquals(view(alice.group), view(carol.group))
        assertEquals(view(alice.group), view(bob.group))
    }

    @Test
    fun `an old update that arrives late does not put a removed member back`() {
        // bob adds dave (v5), alice removes dave again (v6). carol gets alice's update first.
        val added = CircleAdminPolicy.addMember(v4, "bob", "dave")!!
        val removed = CircleAdminPolicy.removeMember(added, "alice", "dave")!!
        val carol = Device("carol", setOf("alice", "bob", "dave")).apply { store.putGroup(v4, "alice") }
        assertIs<Outcome.Applied>(carol.receive("alice", added, removed, 100))
        assertIs<Outcome.Stale>(carol.receive("bob", v4, added, 101))
        assertFalse("dave" in carol.group.members)
        assertEquals(removed, carol.group)
    }

    @Test
    fun `a concurrent change with a lower version is brought back by its author's merged copy`() {
        // alice removes mallory (v5) and adds dave (v6); bob, on v4, promotes carol (v5)
        val a1 = CircleAdminPolicy.withoutMember(v4, "mallory")
        val a2 = CircleAdminPolicy.addMember(a1, "alice", "dave")!!
        val b1 = CircleAdminPolicy.promoteAdmin(v4, "bob", "carol")!!
        val alice = Device("alice", setOf("bob", "carol", "dave")).apply { store.putGroup(a2) }
        val bob = Device("bob", setOf("alice", "carol", "dave", "mallory")).apply { store.putGroup(b1) }
        // alice's copy is already at v6: bob's v5 is not applied there
        assertIs<Outcome.Stale>(alice.receive("bob", v4, b1, 100))
        // bob merges alice's two updates and, as an admin, sends each merged copy on with what it added to hers
        assertIs<Outcome.Applied>(bob.receive("alice", v4, a1, 101))
        val merged1 = bob.group
        assertIs<Outcome.Applied>(bob.receive("alice", a1, a2, 102))
        val merged2 = bob.group
        alice.receive("bob", a1, merged1, 103)
        alice.receive("bob", a2, merged2, 104)
        assertEquals(view(bob.group).substringAfter(' '), view(alice.group).substringAfter(' '))
        assertEquals(setOf("alice", "bob", "carol", "dave"), alice.group.members)
        assertTrue("carol" in alice.group.effectiveAdmins)
    }

    @Test
    fun `a device that missed updates and holds only a peer copy catches up with the next one`() {
        val v5 = CircleAdminPolicy.withoutMember(v4, "mallory")
        val v6 = CircleAdminPolicy.promoteAdmin(v5, "alice", "carol")!!
        val v7 = CircleAdminPolicy.addMember(v6, "alice", "dave")!!
        val carol = Device("carol", setOf("alice", "bob")).apply { store.putGroup(v4, "alice") }
        assertIs<Outcome.Applied>(carol.receive("alice", v6, v7, 100))
        assertEquals(v7, carol.group)
        assertEquals("alice", carol.store.groupAuthor("c1"))
    }

    @Test
    fun `an update from a release without changes is still taken by version`() {
        val carol = Device("carol", setOf("alice", "bob")).apply { store.putGroup(v4, "alice") }
        val v5 = CircleAdminPolicy.withoutMember(v4, "mallory")
        assertIs<Outcome.Applied>(carol.receiveLegacy("alice", v5, 100))
        assertEquals(v5, carol.group)
        // same version from the other admin: the first one stays, as before
        assertIs<Outcome.Stale>(carol.receiveLegacy("bob", CircleAdminPolicy.promoteAdmin(v4, "bob", "carol")!!, 101))
        assertEquals(v5, carol.group)
        // and a newer peer's change merges into a copy that came from an older peer
        val promotion = CircleAdminPolicy.promoteAdmin(v4, "bob", "carol")!!
        assertIs<Outcome.Applied>(carol.receive("bob", v4, promotion, 102))
        assertEquals(setOf("alice", "bob", "carol"), carol.group.members)
        assertTrue("carol" in carol.group.effectiveAdmins)
    }

    @Test
    fun `a full copy from an older release does not confirm an invited member`() {
        val withKid = v4.copy(members = v4.members + "kid", invited = setOf("kid"), version = 5)
        val carol = Device("carol", setOf("alice", "bob")).apply { store.putGroup(withKid, "alice") }
        val fromOldBob = CircleAdminPolicy.withoutMember(withKid, "mallory").copy(invited = emptySet())
        assertIs<Outcome.Applied>(carol.receiveLegacy("bob", fromOldBob, 100))
        assertEquals(setOf("kid"), carol.group.invited)
        assertFalse("mallory" in carol.group.members)
        // an admin's explicit confirmation does
        val confirmed = carol.group.copy(invited = emptySet(), version = carol.group.version + 1)
        assertIs<Outcome.Applied>(carol.receive("alice", carol.group, confirmed, 101))
        assertTrue(carol.group.invited.isEmpty())
    }

    @Test
    fun `a change that cannot be read or an invited id outside the members is refused`() {
        val carol = Device("carol", setOf("alice", "bob")).apply { store.putGroup(v4, "alice") }
        val v5 = CircleAdminPolicy.withoutMember(v4, "mallory")
        val broken = Wire.json.encodeToString(Group.serializer(), v5).dropLast(1) + ""","op":{"baseVersion":"x"}}"""
        val out = carol.receiveRaw("alice", v5, broken, 100)
        assertIs<Outcome.Rejected>(out)
        assertEquals(RejectReason.INVALID_PAYLOAD, out.reason)
        val ghost = v5.copy(invited = setOf("nobody"))
        val out2 = carol.receive("alice", v4, ghost, 101)
        assertIs<Outcome.Rejected>(out2)
        assertEquals(v4, carol.group)
    }

    @Test
    fun `the change travels next to the whole circle and an older decoder still reads the circle`() {
        val v5 = CircleAdminPolicy.withoutMember(v4, "mallory")
        val payload = CircleWire.encode(v5, CircleMerge.between(v4, v5))
        assertEquals(v5, Wire.json.decodeFromString(Group.serializer(), payload))
        val read = CircleWire.readOp(payload)
        assertIs<CircleWire.OpRead.Present>(read)
        assertEquals(CircleOp(baseVersion = 4, baseDigest = CircleMerge.digest(v4), removedMembers = setOf("mallory")), read.op)
        assertIs<CircleWire.OpRead.None>(CircleWire.readOp(Wire.json.encodeToString(Group.serializer(), v5)))
    }

    @Test
    fun `an author without authority on the stored copy is refused whatever change it sends`() {
        val carol = Device("carol", setOf("alice", "bob", "mallory")).apply { store.putGroup(v4, "alice") }
        val byMember = v4.copy(members = v4.members - "carol", version = 5)
        val out = carol.receive("mallory", v4, byMember, 100)
        assertIs<Outcome.Rejected>(out)
        assertEquals(RejectReason.NOT_PERMITTED, out.reason)
        assertEquals(v4, carol.group)
    }
}
