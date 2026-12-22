package app.pulse4.android.di

import app.pulse4.android.ui.KEY_BIRTH_DATE
import app.pulse4.sharing.AgeProfile
import app.pulse4.sharing.AgeSource
import app.pulse4.sharing.AgeState
import app.pulse4.sharing.ConsentStatus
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
 * The release by the birth date withdraws them itself; the guardian's path is fixed by the security thread. Once that
 * fix is in, both columns are equal. If a later change makes a guardian's release clear something more, this test
 * fails until the shared path (`AgeReleaseEffects.released`) does it for both.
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
        val openRequest: String
        val parkedRequest: String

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
            // ...and a share that waits for her approval.
            child.knows(coach)
            assertTrue(child.share.saveGrantWithPolicy(grant(child, "g-coach", setOf(coach.id))).isFailure)
        }

        fun left() = Left(
            age = child.share.ageState(),
            guardianLinkProfiles = child.share.familyLinks().filter { it.parentId == mom.id }.map { it.childAgeProfile }.toSet(),
            guardianSideProfiles = mom.share.familyLinks().filter { it.childId == child.id }.map { it.childAgeProfile }.toSet(),
            waitingForGuardian = child.share.consent.items(ConsentRole.CHILD_OUT).count { it.status == ConsentStatus.PENDING },
            ownOpenRequests = child.share.familyLinks().count { it.status == FamilyLinkStatus.PENDING && it.initiator == child.id },
            parkedAcceptances = listOf(openRequest, parkedRequest).count { child.share.consent.isAcceptanceParked(it) },
        )
    }

    private data class Left(
        val age: AgeState,
        val guardianLinkProfiles: Set<AgeProfile>,
        val guardianSideProfiles: Set<AgeProfile>,
        val waitingForGuardian: Int,
        val ownOpenRequests: Int,
        val parkedAcceptances: Int,
    )

    private fun releasedByGuardian(f: Family): Left {
        assertTrue(f.mom.share.releaseAge(f.child.id, now + 30).isSuccess)
        deliver(f.mom, f.child, now + 31)
        deliver(f.child, f.mom, now + 32)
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
        f.child.family.maintenance(f.child.id, now + 31 + 30 * day)
        deliver(f.child, f.mom, now + 32 + 30 * day)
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
        // Never more left behind than after a guardian's release (equal once audit finding 1 is fixed in that path).
        assertTrue(byDate.ownOpenRequests <= byGuardian.ownOpenRequests, "$byDate against $byGuardian")
        assertTrue(byDate.parkedAcceptances <= byGuardian.parkedAcceptances, "$byDate against $byGuardian")
        assertEquals(0, byDate.ownOpenRequests, "the adult's own requests for a guardian are withdrawn")
        assertEquals(0, byDate.parkedAcceptances)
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
