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

        // bob's device learns of the removal last: his copy is already past v5, so the change of alice's v5 is not
        // applied, but the removal it carries is (causal lengths); alice's merged copy then changes nothing
        val bob = Device("bob", setOf("alice", "carol")).apply { store.putGroup(bobPromote) }
        assertIs<Outcome.Applied>(bob.receive("alice", v4, aliceRemoval, 103))
        assertFalse("mallory" in bob.group.members)
        bob.receive("alice", bobPromote, alice.group, 104)

        for (d in listOf(alice, bob, carol)) {
            assertFalse("mallory" in d.group.members, "${d.id}: ${view(d.group)}")
            assertEquals("Kruh 2", d.group.name, "${d.id} keeps the rename")
            assertTrue("carol" in d.group.effectiveAdmins, "${d.id} keeps the promotion")
        }
        assertEquals(view(alice.group), view(carol.group))
        assertEquals(view(alice.group), view(bob.group))
    }

    /**
     * Review B-03 (rest): admins send every merged copy on, as the app does. Whatever the order in which the
     * network delivers the updates, every device ends with the same circle: the removed member never comes back, the
     * demoted admin stays demoted and the promoted one stays promoted.
     */
    @Test
    fun `in any order of delivery the circle converges and a removed member stays out`() {
        val base = v4.copy(admins = setOf("alice", "bob", "carol"))
        val aliceRemoval = CircleAdminPolicy.withoutMember(base, "mallory") // alice v5
        val aliceAddErin = CircleAdminPolicy.addMember(aliceRemoval, "alice", "erin")!! // alice v6
        val alicePromoteErin = CircleAdminPolicy.promoteAdmin(aliceAddErin, "alice", "erin")!! // alice v7
        val bobDemoteCarol = CircleAdminPolicy.demoteAdmin(base, "bob", "carol")!! // bob v5, unaware of the removal
        val bobAddDave = CircleAdminPolicy.addMember(bobDemoteCarol, "bob", "dave")!! // bob v6, still lists mallory
        val everyone = listOf("alice", "bob", "carol", "dave", "erin", "mallory")
        repeat(SEEDS) { seed ->
            val random = kotlin.random.Random(seed)
            val devices = everyone.associateWith { id -> Device(id, everyone.toSet() - id) }
            devices.getValue("alice").store.putGroup(alicePromoteErin)
            devices.getValue("bob").store.putGroup(bobAddDave)
            for (id in listOf("carol", "mallory")) devices.getValue(id).store.putGroup(base, "alice")
            // dave and erin are not in the base copy: they learn of the circle from the admins
            data class Msg(val from: String, val to: String, val base: Group, val updated: Group)
            val queue = mutableListOf<Msg>()
            fun send(from: String, base: Group, updated: Group) { for (to in everyone - from) queue += Msg(from, to, base, updated) }
            send("alice", base, aliceRemoval)
            send("alice", aliceRemoval, aliceAddErin)
            send("alice", aliceAddErin, alicePromoteErin)
            send("bob", base, bobDemoteCarol)
            send("bob", bobDemoteCarol, bobAddDave)
            var steps = 0
            while (queue.isNotEmpty() && steps++ < MAX_STEPS) {
                val m = queue.removeAt(random.nextInt(queue.size))
                val device = devices.getValue(m.to)
                val before = device.store.group("c1")
                val out = device.receive(m.from, m.base, m.updated, 100L + steps)
                val after = device.store.group("c1") ?: continue
                // a merged copy is stored without an author; an admin sends it on with what it added to the author's
                val merged = out is Outcome.Applied && device.store.groupAuthor("c1") == null && after != before
                if (merged && CircleAdminPolicy.hasAuthority(after, m.to)) send(m.to, m.updated, after)
            }
            assertTrue(queue.isEmpty(), "seed $seed: the admins stop sending once they agree")
            val circles = everyone.filter { it != "mallory" }.associateWith { content(devices.getValue(it).group) }
            assertEquals(1, circles.values.toSet().size, "seed $seed: $circles")
            val final = devices.getValue("alice").group
            assertEquals(setOf("alice", "bob", "carol", "dave", "erin"), final.members, "seed $seed")
            assertEquals(setOf("alice", "bob", "erin"), final.effectiveAdmins, "seed $seed")
        }
    }

    /** Everything that makes the circle, without the version (each device counts its own merges). */
    private fun content(g: Group) =
        "members=${g.members.sorted()} admins=${g.effectiveAdmins.sorted()} adminId=${g.adminId} invited=${g.invited.sorted()} " +
            "removals=${g.removals.toSortedMap()} demotions=${g.demotions.toSortedMap()} name=${g.name}"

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
    fun `a concurrent change with a lower version still reaches the device that is ahead`() {
        // alice removes mallory (v5) and adds dave (v6); bob, on v4, promotes carol (v5)
        val a1 = CircleAdminPolicy.withoutMember(v4, "mallory")
        val a2 = CircleAdminPolicy.addMember(a1, "alice", "dave")!!
        val b1 = CircleAdminPolicy.promoteAdmin(v4, "bob", "carol")!!
        val alice = Device("alice", setOf("bob", "carol", "dave")).apply { store.putGroup(a2) }
        val bob = Device("bob", setOf("alice", "carol", "dave", "mallory")).apply { store.putGroup(b1) }
        // alice's copy is already at v6: bob's v5 change is not applied as such, but the promotion it carries is
        // joined at once (review B-03), and bob's merged copies below change nothing more
        assertIs<Outcome.Applied>(alice.receive("bob", v4, b1, 100))
        assertTrue("carol" in alice.group.effectiveAdmins)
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
    fun `a plain member that leaves is dropped on every device and nothing else of its copy is taken`() {
        val carol = Device("carol", setOf("alice", "bob", "mallory")).apply { store.putGroup(v4, "alice") }
        // mallory's copy is older than carol's in one respect: she never saw bob become admin
        val malloryBase = v4.copy(admins = setOf("alice"))
        val left = CircleAdminPolicy.leaveCircle(malloryBase, "mallory")!!
        assertIs<Outcome.Applied>(carol.receive("mallory", malloryBase, left, 100))
        assertFalse("mallory" in carol.group.members)
        assertEquals(setOf("alice", "bob"), carol.group.effectiveAdmins, "only the departure is taken")
        assertEquals(mapOf("mallory" to 1), carol.group.removals)
        assertEquals(5L, carol.group.version)
        assertEquals(null, carol.store.groupAuthor("c1"), "the result is carol's own combination, an admin sends it on")
        // the same leave again, or one that also changes something else, is not taken
        assertIs<Outcome.Stale>(carol.receive("mallory", malloryBase, left, 101))
        val sneaky = left.copy(members = left.members - "carol")
        val out = Device("bob", setOf("alice", "carol", "mallory")).apply { store.putGroup(v4, "alice") }
            .receive("mallory", malloryBase, sneaky, 102)
        assertEquals(RejectReason.NOT_PERMITTED, assertIs<Outcome.Rejected>(out).reason)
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

    private companion object {
        const val SEEDS = 300
        const val MAX_STEPS = 5_000
    }
}
