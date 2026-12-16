package app.pulse4.android.di

import app.pulse4.sharing.AgeState
import app.pulse4.sharing.FamilyLinkStatus
import app.pulse4.sharing.Group
import app.pulse4.sync.Kinds
import app.pulse4.sync.Outcome
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Úklid po odebrání kontaktu (a-sync) ruší, co na kontakt ještě čeká ve frontě, a nechává jen zprávy, které musí
 * odejít. Zprávy z b-consent, kterými se něco končí (propuštění z dohledu, oznámení o propuštění, odpověď člena
 * správci kruhu), mezi nimi být musí: zrušení rodinné vazby odchází vždy a bez nich by ho protistrana buď odmítla,
 * nebo vyložila jako zrušení dohledu nad nezletilým.
 */
class ContactRemovalEndingNoticesTest : ConsentWorld() {

    private fun adult(name: String, seed: Int) = Party(name, seed).also { assertTrue(it.share.declareAge(AgeState.ADULT, now)) }

    @Test
    fun `a released adult who deletes the former guardian right away still ends the supervision on the guardian's phone`() {
        val child = Party("child", 1); val guardian = Party("guardian", 2)
        val l = link(child, guardian)
        assertTrue(guardian.share.releaseAge(child.id, now + 20).isSuccess)
        deliver(guardian, child, now + 21)
        assertEquals(AgeState.ADULT, child.share.ageState())

        // Telefon bývalého zástupce je zrovna nedostupný; oznámení o propuštění na něj ještě čeká ve frontě.
        assertTrue(child.share.deleteContact(guardian.id, now + 30).isSuccess)

        val waiting = child.outbox.due(now + 31).filter { it.recipient == guardian.id }.map { it.kind }
        assertTrue(Kinds.GUARDIAN_AGE_RELEASED in waiting, "the notice must survive the contact clean-up: $waiting")
        val outs = deliver(child, guardian, now + 31)
        assertTrue(outs.all { it is Outcome.Applied }, "$outs")
        assertEquals(FamilyLinkStatus.REVOKED, guardian.share.familyLinks().single { it.id == l.id }.status)
        assertTrue(guardian.share.pendingGuardianInboxNow().isEmpty())
    }

    @Test
    fun `a guardian who releases the child and deletes the contact right away releases it instead of stripping its sharing`() {
        val child = Party("child", 1); val guardian = Party("guardian", 2)
        link(child, guardian)
        requestApproval(child, grant(child, "g1"))
        approveAll(child, guardian, now + 10)
        assertTrue(guardian.share.releaseAge(child.id, now + 20).isSuccess)

        // Propuštění ještě neodešlo a rodič si dítě hned odebere z kontaktů.
        assertTrue(guardian.share.deleteContact(child.id, now + 21).isSuccess)

        deliver(guardian, child, now + 22)
        child.share.drainPendingRevokes(now + 23)
        assertEquals(AgeState.ADULT, child.share.ageState(), "the release must arrive before the end of the link")
        assertTrue(child.share.grants().single { it.id == "g1" }.active, "an adult keeps its sharing when the old link ends")
        assertEquals(listOf("g1"), child.share.effectiveGrants(now + 30).map { it.id })
    }

    @Test
    fun `a member who leaves a circle and deletes its admin is still removed by the admin`() {
        val admin = adult("admin", 3); val member = adult("member", 4); val other = adult("other", 5)
        listOf(admin, member, other).forEach { p -> p.knows(*listOf(admin, member, other).filter { it !== p }.toTypedArray()) }
        admin.share.saveAndBroadcastGroup(
            Group("c1", "Fotbal", admin.id, admin.id, setOf(admin.id, member.id, other.id), 1L, admins = setOf(admin.id)),
        )
        settle(now, admin, member, other)

        member.share.leaveCircle("c1").getOrThrow()
        assertTrue(member.share.deleteContact(admin.id, now + 5).isSuccess)

        settle(now + 10, admin, member, other)
        assertEquals(setOf(admin.id, other.id), admin.group("c1")!!.members)
        assertEquals(setOf(admin.id, other.id), other.group("c1")!!.members)
    }
}
