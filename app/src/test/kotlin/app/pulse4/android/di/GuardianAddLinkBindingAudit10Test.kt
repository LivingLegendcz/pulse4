package app.pulse4.android.di

import app.pulse4.sharing.AgeProfile
import app.pulse4.sharing.ConsentStatus
import app.pulse4.sharing.ConsentSubject
import app.pulse4.sharing.FamilyLinkStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Audit 10, finding 12: a guardian's approval of a further guardian belongs to the link it was asked for. It ends
 * with that link, and no other link of the same person is verified by it.
 */
internal class GuardianAddLinkBindingAudit10Test : IdentityWorld() {

    private fun adds(child: Phone, parent: Phone) =
        child.share.consent.items(ConsentRole.CHILD_OUT).filter { it.subject == ConsentSubject.GUARDIAN_ADD && it.subjectId == parent.id }

    /** The proposed guardian's own, unsolicited request to the child; returns the link id. */
    private fun unsolicited(parent: Phone, child: Phone, at: Long): String {
        val l = parent.share.sendFamilyLinkRequest(child.id, AgeProfile.MINOR, at)
        deliver(parent, child, at + 1)
        assertEquals(FamilyLinkStatus.PENDING, child.share.familyLinks().single { it.id == l.id }.status)
        return l.id
    }

    @Test
    fun `an approval does not outlive its link because the proposed guardian keeps a request of its own`() {
        val kid = Phone("Kid", 1)
        val mom = Phone("Mom", 2)
        val other = Phone("Other", 3)
        link(kid, mom, now)
        kid.knows(other); other.knows(kid)
        // The proposed guardian sends a request of its own, which the child does not answer.
        val own = unsolicited(other, kid, now + 10)
        // The child asks for the same person itself; mom approves the addition for that link.
        val asked = kid.share.sendChildFamilyLinkRequest(other.contact(), now + 20).getOrThrow()
        approveAll(kid, mom, now + 21)
        val approved = adds(kid, other).single()
        assertEquals(ConsentStatus.APPROVED to asked.id, approved.status to approved.linkId)

        // The child's link ends before anybody accepted it: the approval asked for it ends with it.
        assertTrue(kid.share.revokeFamilyLink(asked.id, now + 30).isSuccess)
        assertTrue(adds(kid, other).none { it.status == ConsentStatus.APPROVED }, "the approval is retired with its link")

        // Later the child accepts the other request. The old approval does not verify it: mom is asked again.
        assertNotNull(kid.share.respondFamilyLink(own, true, now + 40))
        assertEquals(setOf(mom.id), kid.share.verifiedGuardianIds(), "nobody becomes a guardian on an approval for another link")
        assertEquals(FamilyLinkStatus.PENDING, kid.share.familyLinks().single { it.id == own }.status)
        val again = adds(kid, other).single { it.status == ConsentStatus.PENDING }
        assertEquals(own, again.linkId)
        approveAll(kid, mom, now + 41)
        assertEquals(setOf(mom.id, other.id), kid.share.verifiedGuardianIds(), "with mom's new approval it goes through")
    }

    @Test
    fun `an approval asked for one link does not verify another link of the same person`() {
        val kid = Phone("Kid", 1)
        val mom = Phone("Mom", 2)
        val other = Phone("Other", 3)
        link(kid, mom, now)
        kid.knows(other); other.knows(kid)
        val own = unsolicited(other, kid, now + 10)
        val asked = kid.share.sendChildFamilyLinkRequest(other.contact(), now + 20).getOrThrow()
        approveAll(kid, mom, now + 21)
        assertEquals(asked.id, adds(kid, other).single { it.status == ConsentStatus.APPROVED }.linkId)

        // The child's own link still waits for the other phone; the child now accepts that phone's request instead.
        assertNotNull(kid.share.respondFamilyLink(own, true, now + 30))
        assertEquals(FamilyLinkStatus.PENDING, kid.share.familyLinks().single { it.id == own }.status, "this link was never approved")
        assertEquals(setOf(mom.id), kid.share.verifiedGuardianIds())
    }

    @Test
    fun `a request stored before the binding keeps working for the link whose acceptance waits for it`() {
        val kid = Phone("Kid", 1)
        val mom = Phone("Mom", 2)
        val dad = Phone("Dad", 3)
        link(kid, mom, now)
        kid.knows(dad); dad.knows(kid)
        val l = kid.share.sendChildFamilyLinkRequest(dad.contact(), now + 10).getOrThrow()
        // As the version before stored it: the request of the addition names no link.
        val row = kid.db.guardianConsents().get(adds(kid, dad).single().requestId)!!
        kid.db.guardianConsents().upsert(row.copy(linkId = null))
        assertNull(adds(kid, dad).single().linkId)
        deliver(kid, dad, now + 11)
        assertNotNull(dad.share.respondFamilyLink(l.id, true, now + 12))
        deliver(dad, kid, now + 13)
        approveAll(kid, mom, now + 14)
        assertEquals(setOf(mom.id, dad.id), kid.share.verifiedGuardianIds())

        // And an unbound approval still ends with the only link it could have been asked for.
        val aunt = Phone("Aunt", 4)
        kid.knows(aunt); aunt.knows(kid)
        val own = unsolicited(aunt, kid, now + 20)
        val asked = kid.share.sendChildFamilyLinkRequest(aunt.contact(), now + 30).getOrThrow()
        approveAll(kid, mom, now + 31)
        val old = kid.db.guardianConsents().get(adds(kid, aunt).single().requestId)!!
        kid.db.guardianConsents().upsert(old.copy(linkId = null))
        assertTrue(kid.share.revokeFamilyLink(asked.id, now + 40).isSuccess)
        assertTrue(adds(kid, aunt).none { it.status == ConsentStatus.APPROVED }, "the aunt's own unanswered request keeps nothing alive")
        assertNotNull(kid.share.respondFamilyLink(own, true, now + 50))
        assertEquals(setOf(mom.id, dad.id), kid.share.verifiedGuardianIds())
    }
}
