package app.pulse4.android.di

import app.pulse4.android.ui.KEY_BIRTH_DATE
import app.pulse4.sharing.AgeProfile
import app.pulse4.sharing.AgeSource
import app.pulse4.sharing.AgeState
import app.pulse4.sharing.ConsentStatus
import app.pulse4.sharing.ConsentSubject
import app.pulse4.sharing.FamilyLinkStatus
import java.time.Instant
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * A phone becomes ADULT by a release in two ways: a guardian's signed release and the stored birth date (review B-05).
 * Both must leave the same phone behind. Two identical families are released, one each way, and what is left is
 * compared: whatever a guardian's release clears, the release by the birth date has to clear as well.
 *
 * Sixth security audit, finding 1: the released user's own open requests for a guardian must not survive the release.
 * Both kinds of release withdraw them in the shared path (`AgeReleaseEffects.released`), and both tell everybody who
 * still holds a part of such a request: the relative who was asked, and the guardian whose approval for that relative
 * is void now. If a later change makes one release clear something more, this test fails until the shared path does it
 * for both.
 */
internal class AgeReleaseParityTest : IdentityWorld() {
    private val day = 24L * 3600 * 1000

    /** A minor with one guardian and everything that can still wait for a guardian. */
    private inner class Family(seed: Int) {
        val child = Phone("Kid", seed)
        val mom = Phone("Mom", seed + 1)
        val aunt = Phone("Aunt", seed + 2)
        val uncle = Phone("Uncle", seed + 3)
        private val coach = Phone("Coach", seed + 4)
        val granny = Phone("Granny", seed + 5)
        val openRequest: String
        val parkedRequest: String
        val approvedRequest: String

        /** Mom's approval of granny as a further guardian. */
        val approval: String

        init {
            link(child, mom, now)
            // A request for a further guardian that nobody answered yet...
            child.knows(aunt); aunt.knows(child)
            openRequest = child.share.sendChildFamilyLinkRequest(aunt.contact(), now + 10).getOrThrow().id
            deliver(child, aunt, now + 10)
            // ...one that the other side accepted and that waits for mom's approval...
            child.knows(uncle); uncle.knows(child)
            parkedRequest = child.share.sendChildFamilyLinkRequest(uncle.contact(), now + 20).getOrThrow().id
            deliver(child, uncle, now + 20)
            assertNotNull(uncle.share.respondFamilyLink(parkedRequest, true, now + 21))
            deliver(uncle, child, now + 22)
            assertTrue(child.share.consent.isAcceptanceParked(parkedRequest))
            // ...one that mom already approved while the relative has not answered yet...
            child.knows(granny); granny.knows(child)
            approvedRequest = child.share.sendChildFamilyLinkRequest(granny.contact(), now + 23).getOrThrow().id
            deliver(child, granny, now + 23)
            deliver(child, mom, now + 23)
            approval = mom.share.pendingGuardianInboxNow().single { it.subject == ConsentSubject.GUARDIAN_ADD && it.subjectId == granny.id }.requestId
            assertTrue(mom.share.decideConsent(approval, true, now + 24).isSuccess)
            deliver(mom, child, now + 25)
            assertEquals(ConsentStatus.APPROVED, child.share.consent.item(approval)!!.status)
            // ...and a share that waits for her approval.
            child.knows(coach)
            assertTrue(child.share.saveGrantWithPolicy(grant(child, "g-coach", setOf(coach.id))).isFailure)
        }

        /** The relatives the child asked: what the release queued for them reaches their phones. */
        fun tellRelatives(at: Long) = listOf(aunt, uncle, granny).forEach { deliver(child, it, at) }

        fun left() = Left(
            age = child.share.ageState(),
            guardianLinkProfiles = child.share.familyLinks().filter { it.parentId == mom.id }.map { it.childAgeProfile }.toSet(),
            guardianSideProfiles = mom.share.familyLinks().filter { it.childId == child.id }.map { it.childAgeProfile }.toSet(),
            waitingForGuardian = child.share.consent.items(ConsentRole.CHILD_OUT).count { it.status == ConsentStatus.PENDING },
            ownOpenRequests = child.share.familyLinks().count { it.status == FamilyLinkStatus.PENDING && it.initiator == child.id },
            parkedAcceptances = listOf(openRequest, parkedRequest, approvedRequest).count { child.share.consent.isAcceptanceParked(it) },
            relativesStillAsked = listOf(aunt, uncle, granny).flatMap { r -> r.share.familyLinks().filter { it.childId == child.id } }
                .count { it.status == FamilyLinkStatus.PENDING || it.status == FamilyLinkStatus.VERIFIED },
            approvalOnChildPhone = child.share.consent.item(approval)!!.status,
            approvalOnGuardianPhone = mom.share.consent.item(approval)!!.status,
            guardianStillAsked = mom.share.consent.items(ConsentRole.GUARDIAN_IN)
                .count { it.request.childId == child.id && it.status == ConsentStatus.PENDING },
        )
    }

    private data class Left(
        val age: AgeState,
        val guardianLinkProfiles: Set<AgeProfile>,
        val guardianSideProfiles: Set<AgeProfile>,
        val waitingForGuardian: Int,
        val ownOpenRequests: Int,
        val parkedAcceptances: Int,
        /** Links with the child that a relative's phone still shows as asked for or as verified. */
        val relativesStillAsked: Int,
        val approvalOnChildPhone: ConsentStatus,
        val approvalOnGuardianPhone: ConsentStatus,
        val guardianStillAsked: Int,
    )

    private fun releasedByGuardian(f: Family): Left {
        assertTrue(f.mom.share.releaseAge(f.child.id, now + 30).isSuccess)
        deliver(f.mom, f.child, now + 31)
        deliver(f.child, f.mom, now + 32)
        f.tellRelatives(now + 32)
        assertEquals(AgeSource.GUARDIAN_RELEASE, f.child.share.consent.age.current().source)
        return f.left()
    }

    private fun releasedByBirthDate(f: Family): Left {
        val birth = Instant.ofEpochMilli(now).atZone(ZoneId.systemDefault()).toLocalDate().minusYears(18)
        f.child.settings.put(KEY_BIRTH_DATE, birth.toString())
        f.child.family.maintenance(f.child.id, now + 30)
        deliver(f.child, f.mom, now + 31)
        f.child.family.maintenance(f.child.id, now + 31)
        f.child.realtimeMs += 30 * day
        // Audit 10 (27): the period is over and the guardian's phone is heard from once more.
        val t = heardAfterPeriod(f.child, f.mom, now + 31 + 30 * day)
        f.child.family.maintenance(f.child.id, t)
        deliver(f.child, f.mom, t + 1)
        f.tellRelatives(t + 1)
        assertEquals(AgeSource.BIRTH_DATE_MAJORITY, f.child.share.consent.age.current().source)
        return f.left()
    }

    @Test
    fun `a release by the birth date leaves nothing behind that a guardian's release clears`() {
        val byGuardian = releasedByGuardian(Family(10))
        val byDate = releasedByBirthDate(Family(30))

        assertEquals(AgeState.ADULT, byGuardian.age)
        assertEquals(byGuardian.age, byDate.age)
        assertEquals(setOf(AgeProfile.ADULT), byGuardian.guardianLinkProfiles, "the guardian link becomes a link between adults")
        assertEquals(byGuardian.guardianLinkProfiles, byDate.guardianLinkProfiles)
        assertEquals(setOf(AgeProfile.ADULT), byGuardian.guardianSideProfiles, "the former guardian's phone follows")
        assertEquals(byGuardian.guardianSideProfiles, byDate.guardianSideProfiles)
        assertEquals(0, byGuardian.waitingForGuardian, "nothing waits for a guardian any more")
        assertEquals(byGuardian.waitingForGuardian, byDate.waitingForGuardian)
        // Sixth security audit, finding 1, fixed in the shared path: both releases withdraw the adult's own requests.
        assertEquals(0, byGuardian.ownOpenRequests, "the adult's own requests for a guardian are withdrawn")
        assertEquals(byGuardian.ownOpenRequests, byDate.ownOpenRequests)
        assertEquals(0, byGuardian.parkedAcceptances)
        assertEquals(byGuardian.parkedAcceptances, byDate.parkedAcceptances)
        assertEquals(byGuardian, byDate, "the two releases leave different phones behind")
    }

    @Test
    fun `a release by the birth date withdraws the adult's own requests for a guardian and tells everybody, like a guardian's release`() {
        for ((how, left) in listOf("guardian" to releasedByGuardian(Family(70)), "birth date" to releasedByBirthDate(Family(90)))) {
            assertEquals(0, left.ownOpenRequests, "release by $how: a request for a guardian is still open on the adult's phone")
            assertEquals(0, left.parkedAcceptances, "release by $how")
            // The relatives: the one who never answered, the one who accepted and waited for mom, the one mom approved.
            assertEquals(0, left.relativesStillAsked, "release by $how: a relative's phone still shows the request or a verified link")
            // The guardian: her approval of a further guardian is void, on the adult's phone and on hers (she was told
            // while she still was a guardian), and nothing waits for her decision.
            assertEquals(ConsentStatus.SUPERSEDED, left.approvalOnChildPhone, "release by $how")
            assertEquals(
                ConsentStatus.SUPERSEDED, left.approvalOnGuardianPhone,
                "release by $how: the guardian still sees her approval of a guardian the adult no longer asks for",
            )
            assertEquals(0, left.guardianStillAsked, "release by $how")
        }
    }

    @Test
    fun `after a release by the birth date a late acceptance does not put the adult under a guardian`() {
        val f = Family(50)
        releasedByBirthDate(f)
        // The aunt still has the request on her phone and accepts it now.
        f.aunt.share.respondFamilyLink(f.openRequest, true, now + 40 * day)
        deliver(f.aunt, f.child, now + 40 * day + 1)
        f.child.share.consent.finalizeAwaitingLinks(f.child.id, now + 40 * day + 2)
        assertEquals(AgeState.ADULT, f.child.share.ageState())
        assertTrue(
            f.child.share.familyLinks().none { it.status == FamilyLinkStatus.VERIFIED && it.childAgeProfile == AgeProfile.MINOR },
            "no guardian link comes back",
        )
    }
}
