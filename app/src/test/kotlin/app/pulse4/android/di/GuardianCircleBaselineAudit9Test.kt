package app.pulse4.android.di

import app.pulse4.android.ui.ownApprovedCircleAdmins
import app.pulse4.sharing.CircleAdminPolicy
import app.pulse4.sharing.MembershipAction
import app.pulse4.sync.Outcome
import app.pulse4.ui.ConsentDiff
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Ninth audit, finding 44: the guardian's phone says which circle admin is new by what the guardian itself approved,
 * not by the "previous admins" the child's phone wrote into the request.
 */
class GuardianCircleBaselineAudit9Test : ConsentWorld() {

    @Test
    fun `the guardian's own approval of the circle is the baseline for a later change`() {
        val child = Party("child", 1); val guardian = Party("guardian", 2); val admin = Party("admin", 3); val b = Party("b", 4)
        link(child, guardian); child.knows(admin, b)
        val v1 = joinApproved(child, guardian, admin, setOf(b.id))
        val first = guardian.share.consent.items(ConsentRole.GUARDIAN_IN).single()
        assertNull(ownApprovedCircleAdmins(listOf(first), first, guardian.id), "a request is no baseline for itself")

        val v2 = checkNotNull(CircleAdminPolicy.promoteAdmin(v1, admin.id, b.id))
        assertIs<Outcome.Applied>(membership(admin, child, v2, now + 10))
        val head = child.share.circleInvites().single { it.group.id == "c1" }
        child.share.requestCircleMembership(head.group, MembershipAction.JOIN, now + 11).getOrThrow()
        deliver(child, guardian, now + 12)

        val all = guardian.share.consent.items(ConsentRole.GUARDIAN_IN)
        val asked = guardian.share.pendingGuardianInboxNow().single()
        val own = ownApprovedCircleAdmins(all, asked, guardian.id)
        assertEquals(setOf(admin.id), own)
        // Whatever the request says about the admins so far, the new one is shown as new.
        val forged = asked.request.copy(circlePreviousAdminIds = setOf(admin.id, b.id))
        val d = ConsentDiff.describeForGuardian(forged, approvedBaseline = null, ownKeyDigest = null, nameOf = { it }, ownCircleAdmins = own)
        assertEquals(b.id, d.lines.single { it.kind == ConsentDiff.Kind.ADDED && it.label == "Nový správce" }.text)
        assertTrue(d.lines.any { it.label == "Upozornění" })
        // Another guardian's phone, which approved nothing of the circle, has no baseline.
        assertNull(ownApprovedCircleAdmins(all, asked, "somebody-else"))
    }
}
