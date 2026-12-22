package app.pulse4.android.di

import app.pulse4.sharing.AgeProfile
import app.pulse4.sharing.ConsentStatus
import app.pulse4.sharing.ConsentSubject
import app.pulse4.sharing.FamilyLinkStatus
import app.pulse4.sync.Kinds
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Opravy z auditu 2026-12 (kola 5 a 8) ruší žádosti, které už nemohou platit: žádost o sdílení se smazaným kontaktem
 * a žádost o přidání rodiče, jehož propojení skončilo. Podle nálezu B-11 z revize se o takové žádosti musí dozvědět
 * i zástupci, kteří ji mají u sebe, jinak ji dál vidí mezi čekajícími (nebo jako schválenou).
 */
class VoidRequestsToldToGuardiansTest : ConsentWorld() {
    private fun Party.addRequests() = share.pendingGuardianInboxNow().filter { it.subject == ConsentSubject.GUARDIAN_ADD }

    @Test
    fun `deleting a contact tells the guardian that the request to share with it is void`() {
        val child = Party("child", 1); val guardian = Party("guardian", 2); val coach = Party("coach", 3)
        link(child, guardian)
        child.knows(coach)
        requestApproval(child, grant(child, "g1", recipients = setOf(coach.id)))
        deliver(child, guardian, now + 1)
        val asked = guardian.share.pendingGuardianInboxNow().single { it.subject == ConsentSubject.SHARE_GRANT }

        child.share.deleteContact(coach.id, now + 5).getOrThrow()
        assertEquals(ConsentStatus.SUPERSEDED, child.share.consent.item(asked.requestId)!!.status)
        // The removal sweeps the contact's relations twice (before and after the contact row is deleted); the
        // guardian is told once.
        assertEquals(
            1,
            child.db.outbox().all().count { it.kind == Kinds.GUARDIAN_CONSENT_SYNC && it.objectId == asked.requestId && it.recipient == guardian.id },
            "the guardian is told about the void request more than once",
        )
        deliver(child, guardian, now + 6)

        assertTrue(
            guardian.share.pendingGuardianInboxNow().isEmpty(),
            "the guardian is still asked to approve sharing with a contact the child deleted",
        )
        assertEquals(ConsentStatus.SUPERSEDED, guardian.share.consent.item(asked.requestId)!!.status)
        assertTrue(guardian.share.decideConsent(asked.requestId, true, now + 7).isFailure)
    }

    @Test
    fun `cancelling the link to a second parent tells the guardian that its approval is void`() {
        val child = Party("child", 1); val g1 = Party("g1", 2); val g2 = Party("g2", 3)
        link(child, g1)
        child.knows(g2); g2.knows(child)
        val l = child.share.sendChildFamilyLinkRequest(g2.contact(), now + 100).getOrThrow()
        deliver(child, g1, now + 100)
        val add = g1.addRequests().single()
        assertTrue(g1.share.decideConsent(add.requestId, true, now + 110).isSuccess)
        deliver(g1, child, now + 111)
        assertEquals(ConsentStatus.APPROVED, child.share.consent.item(add.requestId)!!.status)

        // The second parent never answered and the child cancels the link.
        assertTrue(child.share.revokeFamilyLink(l.id, now + 120).isSuccess)
        assertEquals(ConsentStatus.SUPERSEDED, child.share.consent.item(add.requestId)!!.status)
        deliver(child, g1, now + 121)

        assertEquals(
            ConsentStatus.SUPERSEDED, g1.share.consent.item(add.requestId)!!.status,
            "the guardian's list still shows an approval the child can no longer use",
        )
    }

    @Test
    fun `a second parent's refusal takes the request to add it out of the guardian's inbox`() {
        val child = Party("child", 1); val g1 = Party("g1", 2); val g2 = Party("g2", 3)
        link(child, g1)
        child.knows(g2); g2.knows(child)
        val l = child.share.sendChildFamilyLinkRequest(g2.contact(), now + 100).getOrThrow()
        deliver(child, g1, now + 100); deliver(child, g2, now + 100)
        val add = g1.addRequests().single()

        assertNotNull(g2.share.respondFamilyLink(l.id, false, now + 110))
        deliver(g2, child, now + 111)
        assertEquals(FamilyLinkStatus.REJECTED, child.share.familyLinks().single { it.id == l.id }.status)
        assertEquals(ConsentStatus.SUPERSEDED, child.share.consent.item(add.requestId)!!.status)
        deliver(child, g1, now + 112)

        assertTrue(g1.addRequests().isEmpty(), "the guardian is still asked to approve a parent who refused")
        assertEquals(ConsentStatus.SUPERSEDED, g1.share.consent.item(add.requestId)!!.status)
        assertTrue(g1.share.decideConsent(add.requestId, true, now + 113).isFailure)
    }

    @Test
    fun `refusing a parent's link that waited for approval takes the request out of the guardian's inbox`() {
        val child = Party("child", 1); val g1 = Party("g1", 2); val g2 = Party("g2", 3)
        link(child, g1)
        child.knows(g2); g2.knows(child)
        // The second parent asks; the child accepts, and the link waits for the first guardian's approval.
        val l = g2.share.sendFamilyLinkRequest(child.id, AgeProfile.MINOR, now + 100)
        deliver(g2, child, now + 100)
        assertNotNull(child.share.respondFamilyLink(l.id, accept = true, now + 105))
        deliver(child, g1, now + 106)
        val add = g1.addRequests().single()

        // The child changes its mind.
        assertNotNull(child.share.respondFamilyLink(l.id, accept = false, now + 110))
        assertEquals(ConsentStatus.SUPERSEDED, child.share.consent.item(add.requestId)!!.status)
        deliver(child, g1, now + 111)

        assertTrue(g1.addRequests().isEmpty(), "the guardian is still asked to approve a parent the child refused")
        assertEquals(ConsentStatus.SUPERSEDED, g1.share.consent.item(add.requestId)!!.status)
    }

    @Test
    fun `a refused newer request to add a parent also voids the older approval on the guardian's phone`() {
        val child = Party("child", 1); val g1 = Party("g1", 2); val g2 = Party("g2", 3)
        link(child, g1)
        child.knows(g2); g2.knows(child)
        child.share.sendChildFamilyLinkRequest(g2.contact(), now + 100).getOrThrow()
        deliver(child, g1, now + 100)
        val first = g1.addRequests().single()
        assertTrue(g1.share.decideConsent(first.requestId, true, now + 110).isSuccess)
        deliver(g1, child, now + 111)

        // The child asks again and this time the guardian says no.
        val second = child.share.requestGuardianAdd(g2.contact(), now + 200).getOrThrow()
        assertTrue(second.permissionVersion > first.permissionVersion)
        deliver(child, g1, now + 201)
        assertTrue(g1.share.decideConsent(second.requestId, false, now + 210).isSuccess)
        deliver(g1, child, now + 211)
        assertEquals(ConsentStatus.SUPERSEDED, child.share.consent.item(first.requestId)!!.status)
        assertEquals(ConsentStatus.REJECTED, child.share.consent.item(second.requestId)!!.status)
        deliver(child, g1, now + 212)

        assertEquals(
            ConsentStatus.SUPERSEDED, g1.share.consent.item(first.requestId)!!.status,
            "the guardian's list still shows the older request as approved",
        )
        assertEquals(ConsentStatus.REJECTED, g1.share.consent.item(second.requestId)!!.status)
    }
}
