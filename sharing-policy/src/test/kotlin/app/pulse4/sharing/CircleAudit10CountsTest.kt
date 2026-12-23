package app.pulse4.sharing

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Tenth audit, findings 5 and 32: the counts of a circle's history ([Group.removals], [Group.demotions]).
 *
 * An admin wrote the cap of the counts (1 000 000) next to its own name. Removing or demoting it then gave
 * 1 000 001, which no device took from the wire, so it could not be removed or demoted anywhere; a copy taken by
 * version counted the same way and froze the device that took it. The counts now have one arithmetic
 * ([CircleHistory]), and its last count means "ended for good".
 */
class CircleAudit10CountsTest {
    private val oldCap = 1_000_000
    private val top = CircleHistory.MAX_COUNT
    private val v4 = Group(
        "c1", "Kruh", "alice", "alice", setOf("alice", "bob", "carol", "mallory"), 4, admins = setOf("alice", "mallory"),
    )

    /** mallory, a member and an admin, with [count] written next to its name in both histories. */
    private fun inflated(count: Int) = v4.copy(removals = mapOf("mallory" to count), demotions = mapOf("mallory" to count), version = 5)

    private fun joinedBothWays(a: Group, b: Group): List<Group> = listOf(CircleHistory.join(a, b), CircleHistory.join(b, a))

    @Test
    fun `a member that wrote the old cap next to its name is removed and demoted like any other`() {
        val stored = inflated(oldCap)
        assertTrue(CircleHistory.wellFormed(stored), "a copy stored before the fix stays a valid one")

        val removed = assertNotNull(CircleAdminPolicy.removeMember(stored, "alice", "mallory"))
        assertTrue(CircleHistory.wellFormed(removed), "the removal is a history every device takes: ${removed.removals}")
        val demoted = assertNotNull(CircleAdminPolicy.demoteAdmin(stored, "alice", "mallory"))
        assertTrue(CircleHistory.wellFormed(demoted), "and so is the demotion: ${demoted.demotions}")

        // and neither is undone by the copy from before, in any order
        for (g in joinedBothWays(removed, stored)) {
            assertFalse("mallory" in g.members, "removed: ${g.members}")
            assertFalse("mallory" in g.effectiveAdmins)
        }
        for (g in joinedBothWays(demoted, stored)) {
            assertTrue("mallory" in g.members)
            assertEquals(setOf("alice"), g.effectiveAdmins, "demoted")
        }
        // a device that never saw the inflated count takes the removal too
        for (g in joinedBothWays(removed, v4)) assertFalse("mallory" in g.members)
    }

    @Test
    fun `no count stands in the way of a removal or a demotion, up to the last one`() {
        for (count in listOf(0, 1, oldCap - 1, oldCap, oldCap + 1, top - 2, top - 1)) {
            val stored = if (count == 0) v4 else inflated(count)
            assertTrue(CircleHistory.wellFormed(stored), "count $count")
            val changes = listOf(
                CircleAdminPolicy.removeMember(stored, "alice", "mallory"),
                CircleAdminPolicy.demoteAdmin(stored, "alice", "mallory"),
                CircleAdminPolicy.leaveCircle(stored, "mallory"),
                MembershipResponsePolicy.apply(stored.copy(admins = setOf("alice")), "alice", "mallory", MembershipResponseStatus.DECLINED),
            )
            for (changed in changes) {
                assertNotNull(changed, "count $count")
                assertTrue(CircleHistory.wellFormed(changed), "count $count: ${changed.removals} ${changed.demotions}")
                assertTrue(changed.roleLength("mallory") % 2 == 0, "count $count: the role ended")
                for (g in joinedBothWays(changed, stored)) {
                    assertFalse("mallory" in g.effectiveAdmins, "count $count: no join brings the role back")
                    assertEquals("mallory" in changed.members, "mallory" in g.members, "count $count: nor the membership")
                }
            }
        }
    }

    @Test
    fun `the last count ends a membership for good`() {
        val removed = assertNotNull(CircleAdminPolicy.removeMember(inflated(top - 1), "alice", "mallory"))
        assertEquals(top, removed.removals["mallory"])
        assertEquals(top, removed.demotions["mallory"])
        assertTrue(CircleHistory.wellFormed(removed))
        // nobody adds or promotes it again: the add would lose every join
        assertNull(CircleAdminPolicy.addMember(removed, "alice", "mallory"))
        val demoted = assertNotNull(CircleAdminPolicy.demoteAdmin(inflated(top - 1), "alice", "mallory"))
        assertNull(CircleAdminPolicy.promoteAdmin(demoted, "alice", "mallory"))
        assertNull(CircleAdminPolicy.initiateHandover(demoted, "alice", "mallory", nowMs = 1_000))
        assertNull(CircleAdminPolicy.leaveWithSuccessor(demoted, "alice", "mallory"))
        assertFalse(CircleSuccession.mayClaim(demoted, "mallory", null, nowMs = 1_000), "nor does it claim the circle")
        // a copy that lists it all the same is not taken from the wire, and loses every join
        val back = removed.copy(members = removed.members + "mallory", admins = removed.admins + "mallory")
        assertFalse(CircleHistory.wellFormed(back))
        for (g in joinedBothWays(back, removed)) {
            assertFalse("mallory" in g.members)
            assertFalse("mallory" in g.effectiveAdmins)
        }
        // counting it once more changes nothing and never overflows
        assertEquals(top, CircleHistory.ended(top))
        assertEquals(2 * top, back.causalLength("mallory"))
        assertEquals(removed.removals, CircleAdminPolicy.withoutMember(back, "mallory").removals)
    }

    @Test
    fun `a count above the last one or below one is not taken from the wire`() {
        assertTrue(CircleHistory.wellFormed(v4.copy(removals = mapOf("dave" to top))), "somebody that was removed for good")
        assertFalse(CircleHistory.wellFormed(v4.copy(removals = mapOf("dave" to top + 1))))
        assertFalse(CircleHistory.wellFormed(v4.copy(demotions = mapOf("dave" to 0))))
        assertFalse(CircleHistory.wellFormed(v4.copy(demotions = mapOf("dave" to -1))))
        assertFalse(CircleHistory.wellFormed(v4.copy(removals = mapOf("bob" to top))), "a member cannot hold the last count")
        assertFalse(CircleHistory.wellFormed(v4.copy(demotions = mapOf("alice" to top))), "nor can an admin")
        assertTrue(CircleHistory.wellFormed(v4.copy(demotions = mapOf("bob" to top))), "a member that can never be an admin again")
    }

    /** Finding 32: the third place that counted, with a bare `+ 1`. */
    @Test
    fun `a copy taken by version counts the member it drops with the same step`() {
        val stored = inflated(oldCap)
        // an admin on a release without changes or history removes mallory and sends its whole copy
        val byVersion = Group("c1", "Kruh", "alice", "alice", setOf("alice", "bob", "carol"), 6, admins = setOf("alice"))
        for (kept in listOf(CircleHistory.carry(byVersion, stored), CircleHistory.carryKnown(byVersion, stored))) {
            assertEquals(oldCap + 1, kept.removals["mallory"])
            assertEquals(oldCap + 1, kept.demotions["mallory"])
            assertTrue(CircleHistory.wellFormed(kept), "what this device stores and sends on is a history the others take")
            for (g in joinedBothWays(kept, stored)) assertFalse("mallory" in g.members)
        }
        // at the last count that a member can hold the step ends at the last count, not beyond it
        val atTop = CircleHistory.carryKnown(byVersion, inflated(top - 1))
        assertEquals(top, atTop.removals["mallory"])
        assertTrue(CircleHistory.wellFormed(atTop))
    }

    @Test
    fun `a copy that carries no change adds nothing to the history but the step the device counts itself`() {
        val stored = v4.copy(removals = mapOf("dave" to 2), version = 5)
        // the copy drops mallory and comes with counts of its sender's own making
        val sent = Group(
            "c1", "Kruh", "alice", "alice", setOf("alice", "bob", "carol"), 6, admins = setOf("alice"),
            removals = mapOf("bob" to oldCap, "dave" to 7, "erin" to top), demotions = mapOf("alice" to top - 1, "carol" to top),
        )
        val kept = CircleHistory.carryKnown(sent, stored)
        assertEquals(mapOf("dave" to 2, "mallory" to 1), kept.removals, "what this device knew, and the member the copy drops")
        assertEquals(mapOf("mallory" to 1), kept.demotions)
        assertEquals(sent.members, kept.members)
        // a first copy has nothing to go by: it is taken with its history, which the wire check bounds
        assertEquals(sent, CircleHistory.carryKnown(sent, null))
        // where the sender does have a say in the history (a proven admin adds this device back), the larger count stays
        assertEquals(7, CircleHistory.carry(sent, stored).removals["dave"])
    }

    @Test
    fun `a copy taken as a whole does not bring back somebody whose membership ended for good`() {
        val stored = Group(
            "c1", "Kruh", "alice", "alice", setOf("alice", "bob"), 5, admins = setOf("alice"),
            removals = mapOf("mallory" to top), demotions = mapOf("carol" to top),
        )
        // an older release lists mallory again and names carol, who can never be an admin again, as one
        val byVersion = Group("c1", "Kruh", "alice", "alice", setOf("alice", "bob", "carol", "mallory"), 6, admins = setOf("alice", "carol"))
        val kept = CircleHistory.carryKnown(byVersion, stored)
        assertEquals(setOf("alice", "bob", "carol"), kept.members)
        assertEquals(setOf("alice"), kept.effectiveAdmins)
        assertTrue(CircleHistory.wellFormed(kept))
        // and a change applied without its author's copy adds or promotes no such identity either
        val op = CircleOp(baseVersion = 5, baseDigest = "x", addedMembers = setOf("mallory", "dave", "carol"), promoted = setOf("carol", "dave"))
        val applied = CircleMerge.apply(stored, op)
        assertEquals(setOf("alice", "bob", "carol", "dave"), applied.members)
        assertEquals(setOf("alice", "dave"), applied.effectiveAdmins)
        assertTrue(CircleHistory.wellFormed(applied))
    }

    @Test
    fun `the signed history can say that an admin at the old cap lost the role`() {
        val id = "0123456789abcdef0123456789abcdef"
        val other = "fedcba9876543210fedcba9876543210"
        // the role of an admin with the old cap written next to its name is step 2 000 001; its end is the next step
        val lost = CharterRecord(CircleCharters.ROLE, id, 2 * oldCap + 2, other, 1, sig = "x")
        assertTrue(CircleCharters.wellFormed(lost))
        assertTrue(CircleCharters.wellFormed(lost.copy(step = 2 * top)), "up to the role that ended for good")
        assertFalse(CircleCharters.wellFormed(lost.copy(step = 2 * top + 1)), "which no record outbids")
        // and an admin signs it: nothing is left out of what its copy says
        val stored = inflated(oldCap)
        val demoted = assertNotNull(CircleAdminPolicy.demoteAdmin(stored, "alice", "mallory"))
        assertEquals(2 * oldCap + 2, demoted.roleLength("mallory"))
    }
}
