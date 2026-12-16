package app.pulse4.sharing

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Merge of concurrent circle changes: a change is applied as its author made it, and a removal always wins. */
class CircleMergeTest {
    private val v4 = Group(
        "c1", "Kruh", "alice", "alice", setOf("alice", "bob", "carol", "mallory"), 4, admins = setOf("alice", "bob"),
    )
    private val legacy = Group("c2", "Stary", "alice", "alice", setOf("alice", "bob", "carol"), 7)

    private fun op(base: Group, updated: Group) = CircleMerge.between(base, updated)

    @Test
    fun `every admin action survives the round trip through its change`() {
        val offered = CircleAdminPolicy.initiateHandover(v4, "alice", "carol", 1_000)!!
        val steps: List<Pair<Group, Group>> = listOf(
            v4 to CircleAdminPolicy.withoutMember(v4, "mallory"),
            v4 to CircleAdminPolicy.withoutMember(v4, "bob"),
            v4 to CircleAdminPolicy.promoteAdmin(v4, "alice", "carol")!!,
            v4 to CircleAdminPolicy.demoteAdmin(v4, "alice", "bob")!!,
            v4 to CircleAdminPolicy.demoteAdmin(v4, "bob", "alice")!!,
            v4 to offered,
            offered to CircleAdminPolicy.acceptHandover(offered, "carol", 2_000, removeInitiator = true)!!,
            offered to CircleAdminPolicy.acceptHandover(offered, "carol", 2_000, removeInitiator = false)!!,
            v4 to CircleAdminPolicy.leaveCircle(v4, "bob")!!,
            v4 to CircleAdminPolicy.dissolveCircle(v4, "alice")!!,
            v4 to CircleAdminPolicy.addMember(v4, "alice", "dave")!!,
            v4 to CircleAdminPolicy.addMember(v4, "alice", "kid", asInvited = true)!!,
            v4 to v4.copy(name = "Jiny nazev", version = 5),
            legacy to CircleAdminPolicy.withoutMember(legacy, "carol"),
            legacy to CircleAdminPolicy.promoteAdmin(legacy, "alice", "bob")!!,
        )
        for ((base, updated) in steps) {
            val applied = CircleMerge.apply(base, op(base, updated))
            assertEquals(updated.copy(version = base.version), applied, "base=$base updated=$updated")
            // on the author's own base the incoming copy is taken as it is
            val merged = CircleMerge.merge(base, storedFromPeer = true, incoming = updated, op = op(base, updated))
            assertEquals(CircleMerge.Kind.TAKEN, merged.kind)
            assertEquals(updated, merged.group)
        }
    }

    @Test
    fun `a removal by one admin and a promotion by the other give the same circle in either order`() {
        val removal = CircleAdminPolicy.withoutMember(v4, "mallory")
        val promotion = CircleAdminPolicy.promoteAdmin(v4, "bob", "carol")!!
        val first = CircleMerge.merge(removal, false, promotion, op(v4, promotion))
        val second = CircleMerge.merge(promotion, false, removal, op(v4, removal))
        assertEquals(CircleMerge.Kind.MERGED, first.kind)
        assertEquals(CircleMerge.Kind.MERGED, second.kind)
        assertEquals(first.group, second.group)
        assertEquals(setOf("alice", "bob", "carol"), first.group.members)
        assertEquals(setOf("alice", "bob", "carol"), first.group.effectiveAdmins)
        assertEquals(6L, first.group.version, "a merged copy is one step above both sides")
    }

    @Test
    fun `a removed member is not promoted and gets no handover by a concurrent change`() {
        val removal = CircleAdminPolicy.withoutMember(v4, "carol")
        val promotion = CircleAdminPolicy.promoteAdmin(v4, "bob", "carol")!!
        val offer = CircleAdminPolicy.initiateHandover(v4, "bob", "carol", 1_000)!!
        for (other in listOf(promotion, offer)) {
            val onRemover = CircleMerge.merge(removal, false, other, op(v4, other)).group
            val onOther = CircleMerge.merge(other, false, removal, op(v4, removal)).group
            assertTrue(CircleMerge.sameCircle(onRemover, onOther), "$onRemover vs $onOther")
            assertFalse("carol" in onOther.members)
            assertFalse("carol" in onOther.effectiveAdmins)
            assertNull(onOther.pendingAdminHandover)
        }
    }

    @Test
    fun `a later edit built on a copy that still lists a removed member does not put the member back`() {
        val removal = CircleAdminPolicy.withoutMember(v4, "mallory") // alice, v5
        val rename = v4.copy(name = "Kruh 2", version = 5) // bob, unaware, v5
        val promote = CircleAdminPolicy.promoteAdmin(rename, "bob", "carol")!! // bob, v6, still lists mallory
        // alice's device: her own removal, then bob's two changes
        val afterRename = CircleMerge.merge(removal, false, rename, op(v4, rename))
        val atAlice = CircleMerge.merge(afterRename.group, false, promote, op(rename, promote)).group
        // carol's device: bob's rename, alice's removal, bob's promotion
        val c1 = CircleMerge.merge(v4, true, rename, op(v4, rename)).group
        val c2 = CircleMerge.merge(c1, true, removal, op(v4, removal)).group
        val atCarol = CircleMerge.merge(c2, false, promote, op(rename, promote)).group
        // bob's own device gets alice's removal last. Its copy is already at v6, so the v5 change is not applied
        // (it could be an old one), but the removal it carries is taken at once (causal lengths, review B-03).
        val removalAtBob = CircleMerge.merge(promote, false, removal, op(v4, removal))
        assertEquals(CircleMerge.Kind.MERGED, removalAtBob.kind)
        assertEquals(atAlice, removalAtBob.group)
        // alice's merged copy, sent with what it added to his, gives the same circle
        val atBob = CircleMerge.merge(promote, false, atAlice, op(promote, atAlice)).group
        for (g in listOf(atAlice, atCarol, atBob)) {
            assertFalse("mallory" in g.members, "$g")
            assertEquals("Kruh 2", g.name)
            assertTrue("carol" in g.effectiveAdmins)
        }
        assertEquals(atAlice, atCarol)
        assertEquals(atAlice, atBob)
    }

    @Test
    fun `a device holding the remover's copy does not take a removed member back from a later edit of the other admin`() {
        val removal = CircleAdminPolicy.withoutMember(v4, "mallory") // alice, v5
        val rename = v4.copy(name = "Kruh 2", version = 5) // bob, unaware, v5
        val promote = CircleAdminPolicy.promoteAdmin(rename, "bob", "carol")!! // bob, v6
        val addDave = CircleAdminPolicy.addMember(promote, "bob", "dave")!! // bob, v7, still lists mallory
        // carol holds alice's v5 exactly as alice sent it and gets bob's v7 first: she missed bob's v5 and v6
        val atCarol = CircleMerge.merge(removal, storedFromPeer = true, incoming = addDave, op = op(promote, addDave))
        assertFalse("mallory" in atCarol.group.members, "${atCarol.group}")
        assertTrue("dave" in atCarol.group.members)
        assertEquals("Kruh 2", atCarol.group.name)
        assertEquals(CircleMerge.Kind.MERGED, atCarol.kind, "carol's copy is her own combination now")
        assertEquals(mapOf("mallory" to 1), atCarol.group.removals)
    }

    @Test
    fun `a member removed and added back on purpose stays a member whatever arrives late`() {
        val removed = CircleAdminPolicy.withoutMember(v4, "mallory") // v5, removed once
        val back = CircleAdminPolicy.addMember(removed, "alice", "mallory")!! // v6, added back after the removal
        assertEquals(3, back.causalLength("mallory"))
        // the removal arriving late, or a copy from before it, changes nothing
        assertEquals(CircleMerge.Kind.UNCHANGED, CircleMerge.merge(back, true, removed, op(v4, removed)).kind)
        assertEquals(CircleMerge.Kind.UNCHANGED, CircleMerge.merge(back, true, v4, CircleMerge.unchanged(v4)).kind)
        // and a device that saw only the removal takes the return
        val later = CircleMerge.merge(removed, true, back, op(removed, back)).group
        assertTrue("mallory" in later.members)
    }

    @Test
    fun `every order of the same copies gives the same members and admins`() {
        val removal = CircleAdminPolicy.withoutMember(v4, "mallory")
        val promote = CircleAdminPolicy.promoteAdmin(v4, "bob", "carol")!!
        val addDave = CircleAdminPolicy.addMember(promote, "bob", "dave")!!
        val daveOut = CircleAdminPolicy.withoutMember(addDave, "dave")
        val back = CircleAdminPolicy.addMember(removal, "alice", "mallory")!!
        val demoteBob = CircleAdminPolicy.demoteAdmin(removal, "alice", "bob")!!
        val copies = listOf(removal, promote, addDave, daveOut, back, demoteBob)
        val results = permutations(copies).map { order -> order.drop(1).fold(order.first()) { acc, g -> CircleHistory.join(acc, g) } }
        assertEquals(1, results.map { listOf(it.members, it.removals, it.effectiveAdmins, it.demotions, it.adminId) }.toSet().size)
        val joined = results.first()
        assertEquals(setOf("alice", "bob", "carol", "mallory"), joined.members)
        assertEquals(mapOf("mallory" to 1, "dave" to 1), joined.removals)
        assertEquals(setOf("alice", "carol"), joined.effectiveAdmins, "the demotion and the concurrent promotion both stay")
        assertEquals(mapOf("bob" to 1), joined.demotions)
    }

    @Test
    fun `a promotion or demotion is not undone by a copy from before it`() {
        val promoted = CircleAdminPolicy.promoteAdmin(v4, "alice", "carol")!! // v5
        val demoted = CircleAdminPolicy.demoteAdmin(promoted, "alice", "carol")!! // v6
        // the promotion arriving late, or a copy from before both, changes nothing
        assertEquals(CircleMerge.Kind.UNCHANGED, CircleMerge.merge(demoted, true, promoted, op(v4, promoted)).kind)
        assertEquals(CircleMerge.Kind.UNCHANGED, CircleMerge.merge(demoted, true, v4, CircleMerge.unchanged(v4)).kind)
        // a concurrent edit by bob, built on v5, keeps carol demoted on every device
        val bobAdds = CircleAdminPolicy.addMember(promoted, "bob", "dave")!! // v6 at bob
        val atAlice = CircleMerge.merge(demoted, false, bobAdds, op(promoted, bobAdds)).group
        val atBob = CircleMerge.merge(bobAdds, false, demoted, op(promoted, demoted)).group
        assertTrue(CircleMerge.sameCircle(atAlice, atBob), "$atAlice vs $atBob")
        assertFalse("carol" in atAlice.effectiveAdmins)
        assertTrue("dave" in atAlice.members)
        // promoted again later on purpose: an admin once more
        val again = CircleAdminPolicy.promoteAdmin(atAlice, "alice", "carol")!!
        assertEquals(3, again.roleLength("carol"))
        assertTrue("carol" in CircleHistory.join(again, demoted).effectiveAdmins)
    }

    @Test
    fun `two admins who demote each other at the same time both stay admins`() {
        val base = v4.copy(admins = setOf("alice", "bob"))
        val byAlice = CircleAdminPolicy.demoteAdmin(base, "alice", "bob")!!
        val byBob = CircleAdminPolicy.demoteAdmin(base, "bob", "alice")!!
        val joined = CircleHistory.join(byAlice, byBob)
        assertEquals(setOf("alice", "bob"), joined.effectiveAdmins, "a join never leaves the circle without an admin")
        assertTrue(CircleMerge.sameCircle(joined, CircleHistory.join(byBob, byAlice)))
    }

    private fun <T> permutations(items: List<T>): List<List<T>> =
        if (items.size <= 1) listOf(items) else items.flatMap { first -> permutations(items - first).map { listOf(first) + it } }

    @Test
    fun `a full copy from a release without a history keeps the history this device knows`() {
        val removed = CircleAdminPolicy.withoutMember(v4, "mallory")
        // an older release drops carol and bob's admin role and lists everybody else, without counting anything
        val legacyCopy = removed.copy(
            members = removed.members - "carol", admins = setOf("alice"), removals = emptyMap(), version = 6,
        )
        val carried = CircleHistory.carry(legacyCopy, removed)
        assertEquals(mapOf("mallory" to 1, "carol" to 1), carried.removals)
        assertEquals(mapOf("bob" to 1), carried.demotions)
        // a handover joined with a copy from before it gives the circle to the new admin
        val single = v4.copy(admins = setOf("alice"))
        val adminGone = CircleAdminPolicy.acceptHandover(CircleAdminPolicy.initiateHandover(single, "alice", "bob", 1)!!, "bob", 2)!!
        val joined = CircleHistory.join(single, adminGone)
        assertFalse("alice" in joined.members)
        assertEquals(setOf("bob"), joined.effectiveAdmins)
        assertEquals("bob", joined.adminId)
    }

    @Test
    fun `an update below the stored version is never applied`() {
        val added = CircleAdminPolicy.addMember(v4, "bob", "dave")!! // v5
        val removed = CircleAdminPolicy.removeMember(added, "alice", "dave")!! // v6, contains v5
        val late = CircleMerge.merge(removed, true, added, op(v4, added))
        assertEquals(CircleMerge.Kind.UNCHANGED, late.kind)
        assertEquals(removed, late.group)
    }

    @Test
    fun `a change that is already contained changes nothing`() {
        val removal = CircleAdminPolicy.withoutMember(v4, "mallory")
        val again = CircleMerge.merge(removal, true, removal, op(v4, removal))
        assertEquals(CircleMerge.Kind.UNCHANGED, again.kind)
        // a re-sent older change on a copy that moved on
        val promoted = CircleAdminPolicy.promoteAdmin(removal, "alice", "carol")!!
        assertEquals(CircleMerge.Kind.UNCHANGED, CircleMerge.merge(promoted, true, removal, op(v4, removal)).kind)
    }

    @Test
    fun `a device that only holds a peer copy and missed changes takes the newer circle as it is`() {
        val v5 = CircleAdminPolicy.withoutMember(v4, "mallory")
        val v6 = CircleAdminPolicy.promoteAdmin(v5, "alice", "carol")!!
        val v7 = CircleAdminPolicy.addMember(v6, "alice", "dave")!!
        val behind = CircleMerge.merge(v4, storedFromPeer = true, incoming = v7, op = op(v6, v7))
        assertEquals(CircleMerge.Kind.TAKEN, behind.kind)
        assertEquals(v7, behind.group)
        // a device with its own unseen change never drops it that way
        val ownRemoval = CircleAdminPolicy.withoutMember(v4, "bob")
        val own = CircleMerge.merge(ownRemoval, storedFromPeer = false, incoming = v7, op = op(v6, v7))
        assertEquals(CircleMerge.Kind.MERGED, own.kind)
        assertFalse("bob" in own.group.members)
        assertTrue("dave" in own.group.members)
    }

    @Test
    fun `two admins who each replace the legacy admin id end with the same one`() {
        val base = Group("c3", "K", "x", "x", setOf("x", "y", "z", "w"), 3, admins = setOf("x", "y", "z"))
        val a = CircleAdminPolicy.demoteAdmin(base, "y", "x")!!.copy(adminId = "y")
        val b = CircleAdminPolicy.demoteAdmin(base, "z", "x")!!.copy(adminId = "z")
        val onA = CircleMerge.merge(a, false, b, op(base, b)).group
        val onB = CircleMerge.merge(b, false, a, op(base, a)).group
        assertEquals(onA.adminId, onB.adminId)
        assertTrue(onA.adminId in onA.effectiveAdmins)
    }

    @Test
    fun `a dissolved circle stays dissolved`() {
        val dissolved = CircleAdminPolicy.dissolveCircle(v4, "alice")!!
        val promotion = CircleAdminPolicy.promoteAdmin(v4, "bob", "carol")!!
        assertEquals(CircleMerge.Kind.UNCHANGED, CircleMerge.merge(dissolved, false, promotion, op(v4, promotion)).kind)
        val onOther = CircleMerge.merge(promotion, false, dissolved, op(v4, dissolved)).group
        assertTrue(onOther.dissolved)
        assertTrue(onOther.members.isEmpty())
    }

    @Test
    fun `a full copy from a peer that does not know invited members keeps them invited`() {
        val stored = v4.copy(members = v4.members + "kid", invited = setOf("kid"), version = 5)
        val fromOldPeer = stored.copy(invited = emptySet(), members = stored.members - "mallory", version = 6)
        assertEquals(setOf("kid"), CircleMerge.carryInvited(fromOldPeer, stored).invited)
        // a removed member does not stay invited, and a copy that says who is invited is taken literally
        assertTrue(CircleMerge.carryInvited(fromOldPeer.copy(members = fromOldPeer.members - "kid"), stored).invited.isEmpty())
        val explicit = fromOldPeer.copy(members = fromOldPeer.members + "kid2", invited = setOf("kid2"))
        assertEquals(setOf("kid2"), CircleMerge.carryInvited(explicit, stored).invited)
    }

    @Test
    fun `an invited member gets nothing through the circle until it accepts`() {
        val invited = MembershipResponsePolicy.apply(v4, "alice", "carol", MembershipResponseStatus.PENDING)!!
        assertEquals(setOf("carol"), invited.invited)
        assertEquals(5L, invited.version)
        val grant = ShareGrant(
            id = "g", ownerId = "bob", recipients = setOf("alice", "carol"), fields = setOf(Field.SLEEP_DURATION),
            scope = TimeScope.from(Fx.day), groupId = "c1", createdAtMs = 1,
        )
        assertEquals(setOf("alice"), MembershipPolicy.effectiveRecipients(grant, invited))
        assertFalse("carol" in MembershipPolicy.awaitingConsent(grant.copy(recipients = setOf("alice")), invited))
        assertNull(CircleAdminPolicy.promoteAdmin(invited, "alice", "carol"), "an invited member is not made an admin")
        assertNull(MembershipResponsePolicy.apply(invited, "alice", "carol", MembershipResponseStatus.PENDING), "already invited")

        val accepted = MembershipResponsePolicy.apply(invited, "alice", "carol", MembershipResponseStatus.ACCEPTED)!!
        assertTrue(accepted.invited.isEmpty())
        assertEquals(setOf("alice", "carol"), MembershipPolicy.effectiveRecipients(grant, accepted))

        val declined = MembershipResponsePolicy.apply(invited, "alice", "carol", MembershipResponseStatus.DECLINED)!!
        assertFalse("carol" in declined.members)
        assertTrue(declined.invited.isEmpty())
    }

    @Test
    fun `only an admin acts on a member's answer and an admin never leaves through one`() {
        assertNull(MembershipResponsePolicy.apply(v4, "carol", "mallory", MembershipResponseStatus.DECLINED), "carol is no admin")
        assertNull(MembershipResponsePolicy.apply(v4, "alice", "bob", MembershipResponseStatus.DECLINED), "bob is an admin")
        assertNull(MembershipResponsePolicy.apply(v4, "alice", "stranger", MembershipResponseStatus.ACCEPTED), "not a member")
        assertNull(MembershipResponsePolicy.apply(v4, "alice", "carol", MembershipResponseStatus.ACCEPTED), "nothing to confirm")
        assertNotNull(MembershipResponsePolicy.apply(v4, "alice", "carol", MembershipResponseStatus.DECLINED))
    }

    @Test
    fun `only an admin adds or removes members`() {
        assertNull(CircleAdminPolicy.addMember(v4, "carol", "dave"), "a plain member adds nobody")
        assertNull(CircleAdminPolicy.removeMember(v4, "carol", "mallory"), "a plain member removes nobody")
        assertNull(CircleAdminPolicy.removeMember(v4, "alice", "alice"), "leaving is a separate action")
        assertNull(CircleAdminPolicy.addMember(v4, "alice", "bob"), "already a member")
        assertEquals(setOf("alice", "bob", "carol"), CircleAdminPolicy.removeMember(v4, "bob", "mallory")!!.members)
    }

    @Test
    fun `a forced leave of the only admin hands the circle over instead of dissolving it`() {
        val mine = Group("m", "Moje parta", "kid", "kid", setOf("f1", "f2", "kid"), 3)
        val left = CircleAdminPolicy.forcedLeave(mine, "kid")!!
        assertFalse(left.dissolved, "the friends keep their circle")
        assertEquals(setOf("f1", "f2"), left.members)
        assertEquals(setOf("f1"), left.effectiveAdmins)
        assertEquals(4L, left.version)
        // with a co-admin the child simply leaves; alone, the circle ends
        val withCoAdmin = mine.copy(admins = setOf("kid", "f2"))
        assertEquals(setOf("f2"), CircleAdminPolicy.forcedLeave(withCoAdmin, "kid")!!.effectiveAdmins)
        assertTrue(CircleAdminPolicy.forcedLeave(mine.copy(members = setOf("kid")), "kid")!!.dissolved)
        // a member that has not accepted yet is not picked while a confirmed one exists
        val invitedFirst = mine.copy(invited = setOf("f1"))
        assertEquals(setOf("f2"), CircleAdminPolicy.forcedLeave(invitedFirst, "kid")!!.effectiveAdmins)
    }

    @Test
    fun `a member that came back after a removal is told apart from one that never left`() {
        val removed = CircleAdminPolicy.removeMember(v4, "alice", "carol")!!
        val back = CircleAdminPolicy.addMember(removed, "alice", "carol")!!
        // The device saw the removal, then the return; or only the copy after the return.
        assertEquals(setOf("carol"), MembershipPolicy.returnedMembers(removed, back, "bob"))
        assertEquals(setOf("carol"), MembershipPolicy.returnedMembers(v4, back, "bob"))
        // Nothing to send again: the removal itself, a new member, a copy that changes nothing for carol.
        assertEquals(emptySet(), MembershipPolicy.returnedMembers(v4, removed, "bob"))
        assertEquals(emptySet(), MembershipPolicy.returnedMembers(v4, CircleAdminPolicy.addMember(v4, "alice", "dave")!!, "bob"))
        assertEquals(emptySet(), MembershipPolicy.returnedMembers(back, back.copy(name = "Kruh 2", version = back.version + 1), "bob"))
        // An invited member counts once it takes part.
        val invited = CircleAdminPolicy.addMember(removed, "alice", "carol", asInvited = true)!!
        assertEquals(emptySet(), MembershipPolicy.returnedMembers(removed, invited, "bob"))
        assertEquals(setOf("carol"), MembershipPolicy.returnedMembers(invited, invited.copy(invited = emptySet()), "bob"))
        // The member that came back sends everything again to every other member.
        assertEquals(setOf("alice", "bob", "mallory"), MembershipPolicy.returnedMembers(removed, back, "carol"))
    }

    @Test
    fun `an expired handover offer is not open any more`() {
        val offered = CircleAdminPolicy.initiateHandover(v4, "alice", "carol", 1_000, ttlMs = 500)!!
        assertNotNull(CircleAdminPolicy.openHandoverFor(offered, "carol", 1_500))
        assertNull(CircleAdminPolicy.openHandoverFor(offered, "carol", 1_501), "after the expiry nothing can be accepted")
        assertNull(CircleAdminPolicy.openHandoverFor(offered, "bob", 1_200), "only the target sees the offer")
        assertFalse(CircleAdminPolicy.isHandoverExpired(offered, 1_500))
        assertTrue(CircleAdminPolicy.isHandoverExpired(offered, 1_501))
        assertNull(CircleAdminPolicy.acceptHandover(offered, "carol", 1_501))
    }
}
