package app.pulse4.android.di

import app.pulse4.sharing.CircleAdminPolicy
import app.pulse4.sharing.ConsentStatus
import app.pulse4.sharing.ConsentSubject
import app.pulse4.sharing.MembershipAction
import app.pulse4.sync.Outcome
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Ninth audit, finding 28: a guardian's revocation of a circle membership ends the permission, also the newer request
 * for the same circle that was still waiting. The other guardian's late "yes" to that request used to bring the
 * membership back without the revoking guardian hearing of it.
 */
class RevocationVoidsWaitingAudit9Test : ConsentWorld() {

    private fun addSecond(child: Party, first: Party, second: Party, at: Long) {
        child.knows(second); second.knows(child)
        val l = child.share.sendChildFamilyLinkRequest(second.contact(), at).getOrThrow()
        deliver(child, second, at)
        assertNotNull(second.share.respondFamilyLink(l.id, true, at + 1))
        deliver(second, child, at + 1)
        approveAll(child, first, at + 2)
        assertEquals(setOf(first.id, second.id), child.share.verifiedGuardianIds())
    }

    @Test
    fun `a guardian's revocation of a circle also ends the newer request that waited, so a late yes of the other guardian changes nothing`() {
        val child = Party("child", 1); val mom = Party("mom", 2); val dad = Party("dad", 3)
        val admin = Party("admin", 4); val b = Party("b", 5)
        link(child, mom); child.knows(admin, b)
        addSecond(child, mom, dad, now + 1)
        val v1 = joinApproved(child, mom, admin, setOf(b.id))
        deliver(child, dad, now + 5)

        // The circle gets another admin: the child asks its guardians about the new copy (v2 of the permission).
        val v2 = checkNotNull(CircleAdminPolicy.promoteAdmin(v1, admin.id, b.id))
        assertIs<Outcome.Applied>(membership(admin, child, v2, now + 10))
        val head = child.share.circleInvites().single { it.group.id == "c1" }
        val asked = child.share.requestCircleMembership(head.group, MembershipAction.JOIN, now + 11).getOrThrow()
        deliver(child, mom, now + 12); deliver(child, dad, now + 12)
        assertTrue(dad.share.pendingGuardianInboxNow().any { it.requestId == asked.requestId })

        // Mom takes the membership back; dad, who has not heard of it, says yes to the waiting request.
        assertTrue(mom.share.revokeConsent(child.id, circlePermission(mom), now + 20).isSuccess)
        assertTrue(dad.share.decideConsent(asked.requestId, true, now + 21).isSuccess)
        deliver(mom, child, now + 22)
        child.share.drainPendingRevokes(now + 23)
        deliver(dad, child, now + 24)

        val rows = child.share.consent.items(ConsentRole.CHILD_OUT).filter { it.subject == ConsentSubject.CIRCLE_MEMBERSHIP }
        assertTrue(rows.none { it.status == ConsentStatus.APPROVED || it.status == ConsentStatus.PENDING }, "nothing of the circle is approved or waits: ${rows.map { it.status }}")
        assertFalse(child.id in child.group("c1")!!.members)
        assertFalse(child.share.consent.isMembershipAllowed(child.id, "c1", now + 25, v2), "the revocation stands")
        // The admin lists the child again: that is a new invitation, not a membership.
        assertIs<Outcome.Applied>(membership(admin, child, v2.copy(version = v2.version + 1), now + 30))
        assertFalse(child.id in child.group("c1")!!.members)
        // Both guardians hear that the waiting request is void.
        deliver(child, dad, now + 31); deliver(child, mom, now + 31)
        assertTrue(dad.share.pendingGuardianInboxNow().none { it.requestId == asked.requestId })
        assertTrue(mom.share.pendingGuardianInboxNow().none { it.requestId == asked.requestId })
    }
}
