package app.pulse4.sharing

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Eighth audit, findings 1, 4 and 33, for a circle that waits for an adult's word ([CircleInvitationPolicy]): which
 * copies continue an invitation, who invites to a copy, and what an admin's change takes from other invitations.
 */
class CircleInvitationPolicyTest {
    private fun circle(admins: Set<String>, members: Set<String>, version: Long = 1, adminId: String = admins.min()) =
        Group("c1", "Fotbal", adminId, adminId, members, version, admins = admins)

    // ------------------------------------------------------------------ continues

    @Test
    fun `the sender's own copies continue its invitation, a stranger's never do`() {
        val invited = circle(setOf("admin"), setOf("admin", "m", "me"))
        assertTrue(CircleInvitationPolicy.continues(invited, "admin", "me", "admin", invited.copy(version = 2)))
        assertTrue(CircleInvitationPolicy.continues(invited, "admin", "me", "admin", invited.copy(members = setOf("admin"), version = 2)))
        assertFalse(CircleInvitationPolicy.continues(invited, "admin", "me", "stranger", circle(setOf("stranger"), setOf("stranger", "me"))))
        assertFalse(CircleInvitationPolicy.continues(invited, "admin", "me", "admin", invited.copy(id = "c2")))
    }

    @Test
    fun `a co-admin's copy continues the invitation only while it still names the sender an admin`() {
        val invited = circle(setOf("admin", "b"), setOf("admin", "b", "m", "me"))
        // the same circle with a change: a member removed, the co-admin gone by its own word
        assertTrue(CircleInvitationPolicy.continues(invited, "admin", "me", "b", CircleAdminPolicy.removeMember(invited, "b", "m")!!))
        assertTrue(CircleInvitationPolicy.continues(invited, "admin", "me", "b", CircleAdminPolicy.leaveCircle(invited, "b")!!))
        // the co-admin removed or demoted the sender: that is the co-admin's circle now, not the sender's invitation
        assertFalse(CircleInvitationPolicy.continues(invited, "admin", "me", "b", CircleAdminPolicy.removeMember(invited, "b", "admin")!!))
        assertFalse(CircleInvitationPolicy.continues(invited, "admin", "me", "b", CircleAdminPolicy.demoteAdmin(invited, "b", "admin")!!))
    }

    @Test
    fun `listing the real admin as a co-admin does not make the real admin's circle a part of the invitation`() {
        // Mallory's version names the real admin her co-admin; in the real circle she is a plain member, or nobody.
        val squat = circle(setOf("mallory", "admin"), setOf("mallory", "admin", "me"), version = 70, adminId = "mallory")
        val real = circle(setOf("admin"), setOf("admin", "mallory", "m", "me"), version = 3)
        assertFalse(CircleInvitationPolicy.continues(squat, "mallory", "me", "admin", real))
        assertFalse(CircleInvitationPolicy.continues(squat, "mallory", "me", "admin", real.copy(members = real.members - "mallory")))
        // and the other way round: Mallory's version does not continue the real admin's invitation
        assertFalse(CircleInvitationPolicy.continues(real, "admin", "me", "mallory", squat))
    }

    @Test
    fun `a copy that ends the invitation is taken from an admin the sender names`() {
        val invited = circle(setOf("admin", "b"), setOf("admin", "b", "m", "me"))
        assertTrue(CircleInvitationPolicy.continues(invited, "admin", "me", "b", CircleAdminPolicy.dissolveCircle(invited, "b")!!))
        assertTrue(CircleInvitationPolicy.continues(invited, "admin", "me", "b", CircleAdminPolicy.removeMember(invited, "b", "me")!!))
        // also when that copy says nothing good about the sender
        val without = CircleAdminPolicy.removeMember(CircleAdminPolicy.removeMember(invited, "b", "admin")!!, "b", "me")!!
        assertTrue(CircleInvitationPolicy.continues(invited, "admin", "me", "b", without))
    }

    @Test
    fun `a plain member speaks for itself - it leaves, but its own version of the circle is not the invitation`() {
        val invited = circle(setOf("admin"), setOf("admin", "m", "me"))
        assertTrue(CircleInvitationPolicy.continues(invited, "admin", "me", "m", CircleAdminPolicy.leaveCircle(invited, "m")!!))
        // what it knows of the circle, sent on as it is
        assertTrue(CircleInvitationPolicy.continues(invited, "admin", "me", "m", invited))
        // a version in which the plain member calls itself an admin
        val own = circle(setOf("m"), setOf("m", "admin", "me"), version = 50)
        assertFalse(CircleInvitationPolicy.continues(invited, "admin", "me", "m", own))
        // unless that is a takeover the update names (the device then judges it by what it has seen itself)
        assertTrue(CircleInvitationPolicy.continues(invited, "admin", "me", "m", own, takeover = true))
    }

    @Test
    fun `a handover offered to a member is continued only by its result`() {
        val base = circle(setOf("admin"), setOf("admin", "m", "me"))
        val invited = CircleAdminPolicy.initiateHandover(base, "admin", "m", 1_000)!!
        val leaves = CircleAdminPolicy.acceptHandover(invited, "m", 2_000, removeInitiator = true)!!
        val stays = CircleAdminPolicy.acceptHandover(invited, "m", 2_000, removeInitiator = false)!!
        assertTrue(CircleInvitationPolicy.continues(invited, "admin", "me", "m", leaves))
        assertTrue(CircleInvitationPolicy.continues(invited, "admin", "me", "m", stays))
        // also from a release that keeps no history
        assertTrue(CircleInvitationPolicy.continues(invited, "admin", "me", "m", leaves.copy(removals = emptyMap(), demotions = emptyMap())))
        // The member's own circle is not the result of that handover: an offer must not get it refused as "old".
        val own = circle(setOf("m"), setOf("m", "admin", "x", "me"), version = 3)
        assertFalse(CircleInvitationPolicy.continues(invited, "admin", "me", "m", own))
        assertFalse(CircleInvitationPolicy.continues(invited, "admin", "me", "m", leaves.copy(members = leaves.members + "x")))
    }

    // ------------------------------------------------------------------ inviter

    @Test
    fun `an invitation belongs to somebody who administers its copy`() {
        val g = circle(setOf("admin", "b"), setOf("admin", "b", "m", "me"))
        assertEquals("admin", CircleInvitationPolicy.inviter(g, "admin", "b"), "the sender while it is an admin")
        val left = CircleAdminPolicy.leaveCircle(g, "admin")!!
        assertEquals("b", CircleInvitationPolicy.inviter(left, "admin", "admin"), "then the admin that is left")
        val handed = CircleAdminPolicy.acceptHandover(
            CircleAdminPolicy.initiateHandover(circle(setOf("admin"), setOf("admin", "m", "z", "me")), "admin", "z", 1_000)!!, "z", 2_000,
        )!!
        assertEquals("z", CircleInvitationPolicy.inviter(handed, "admin", "z"), "the member that took the circle over")
        // an admin that is listed but is no member has no say (audit 2026-12)
        val ghost = g.copy(members = setOf("m", "me"))
        assertNull(CircleInvitationPolicy.inviter(ghost, "admin", "b"), "nobody invites to a circle nobody administers")
    }

    // ------------------------------------------------------------------ overruled

    @Test
    fun `what an admin took away is gone from an invitation whose sender names it an admin`() {
        // S invited with a newer copy; A, its co-admin, removes Z in a change built on a copy from before S was an admin.
        val before = circle(setOf("a"), setOf("a", "s", "z", "m", "me"), version = 5)
        val invited = CircleAdminPolicy.promoteAdmin(before, "a", "s")!!.copy(members = before.members + "new", version = 7)
        val byA = CircleAdminPolicy.removeMember(before, "a", "z")!!
        val narrowed = assertNotNull(CircleInvitationPolicy.overruled(invited, "s", "me", "a", byA))
        assertEquals(invited.members - "z", narrowed.members, "Z is gone, and nobody the admin's older copy does not know is")
        assertEquals(invited.effectiveAdmins, narrowed.effectiveAdmins)
        assertEquals(invited.version, narrowed.version)
        assertEquals(1, narrowed.removals["z"], "the removal is remembered, so an older copy does not bring Z back")
    }

    @Test
    fun `an admin that lost the role or the membership by a co-admin's change loses its invitation`() {
        val invited = circle(setOf("x", "b"), setOf("x", "b", "m", "me"), version = 5_000, adminId = "x")
        val lower = circle(setOf("x", "b"), setOf("x", "b", "m", "me"), version = 11, adminId = "b")
        assertNull(CircleInvitationPolicy.overruled(invited, "x", "me", "b", CircleAdminPolicy.removeMember(lower, "b", "x")!!), "removed")
        assertNull(CircleInvitationPolicy.overruled(invited, "x", "me", "b", CircleAdminPolicy.demoteAdmin(lower, "b", "x")!!), "demoted")
        // An older release keeps no history: its copy without the sender is the sender's removal.
        val old = circle(setOf("b"), setOf("b", "m", "me"), version = 12)
        assertNull(CircleInvitationPolicy.overruled(invited, "x", "me", "b", old, oldRelease = true))
        // With the history at hand, a copy that never knew the sender takes nothing away.
        assertEquals(invited, CircleInvitationPolicy.overruled(invited, "x", "me", "b", old))
    }

    @Test
    fun `the invitation ends when an admin it names dissolved the circle or removed the invited device`() {
        val invited = circle(setOf("admin", "b"), setOf("admin", "b", "m", "me"))
        assertNull(CircleInvitationPolicy.overruled(invited, "admin", "me", "b", CircleAdminPolicy.dissolveCircle(invited, "b")!!))
        assertNull(CircleInvitationPolicy.overruled(invited, "admin", "me", "b", CircleAdminPolicy.removeMember(invited, "b", "me")!!))
        val old = circle(setOf("admin", "b"), setOf("admin", "b", "m"), version = 2)
        assertNull(CircleInvitationPolicy.overruled(invited, "admin", "me", "b", old, oldRelease = true))
    }

    @Test
    fun `somebody the sender does not name an admin takes nothing away but itself`() {
        // Mallory, a plain member of the real admin's invitation, sends a version of her own without half the circle.
        val invited = circle(setOf("admin"), setOf("admin", "mallory", "m", "me"), version = 3)
        val squat = CircleAdminPolicy.removeMember(
            circle(setOf("mallory", "admin"), setOf("mallory", "admin", "m", "me"), version = 70, adminId = "mallory"), "mallory", "m",
        )!!
        assertEquals(invited, CircleInvitationPolicy.overruled(invited, "admin", "me", "mallory", squat))
        assertEquals(invited, CircleInvitationPolicy.overruled(invited, "admin", "me", "mallory", CircleAdminPolicy.dissolveCircle(squat, "mallory")!!))
        // She can leave: then she is gone from this invitation too, and nothing else changes.
        val left = CircleAdminPolicy.withoutMember(invited, "mallory")
        val narrowed = assertNotNull(CircleInvitationPolicy.overruled(invited, "admin", "me", "mallory", left))
        assertEquals(invited.members - "mallory", narrowed.members)
        assertEquals(invited.effectiveAdmins, narrowed.effectiveAdmins)
    }

    @Test
    fun `the real admin's changes do not widen a version that names it an admin`() {
        // Mallory's version names the real admin; the real circle has more members and no admin role for Mallory.
        val squat = circle(setOf("mallory", "admin"), setOf("mallory", "admin", "me"), version = 70, adminId = "mallory")
        val real = CircleAdminPolicy.removeMember(circle(setOf("admin"), setOf("admin", "mallory", "m", "x", "me"), version = 3), "admin", "x")!!
        val kept = assertNotNull(CircleInvitationPolicy.overruled(squat, "mallory", "me", "admin", real))
        assertEquals(squat.members, kept.members, "nobody of the real circle is added to Mallory's version")
        assertEquals(squat.effectiveAdmins, kept.effectiveAdmins)
        // When the real admin removes Mallory, her version is over by her own word.
        assertNull(CircleInvitationPolicy.overruled(squat, "mallory", "me", "admin", CircleAdminPolicy.removeMember(real, "admin", "mallory")!!))
    }
}
