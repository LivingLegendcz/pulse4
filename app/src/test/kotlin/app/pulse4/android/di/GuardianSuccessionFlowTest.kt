package app.pulse4.android.di

import app.pulse4.android.ui.KEY_BIRTH_DATE
import app.pulse4.sharing.AgeProfile
import app.pulse4.sharing.AgeSource
import app.pulse4.sharing.AgeState
import app.pulse4.sharing.FamilyLinkStatus
import app.pulse4.sharing.GuardianConsentPolicy
import app.pulse4.sharing.GuardianSuccessionPolicy
import app.pulse4.sharing.IdentityChangeKind
import app.pulse4.sharing.MajorityStatus
import app.pulse4.sharing.SuccessionCheck
import app.pulse4.sharing.SuccessionStatus
import app.pulse4.sync.Kinds
import app.pulse4.sync.Outcome
import java.time.Instant
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Review B-05: a guardian who lost the phone no longer freezes the child. The new phone, paired in person, takes over
 * after a week in which the old key and the other guardians can refuse; dead identities stop blocking the guardian
 * cap; and the birth date ends the supervision at 18 unless a guardian objects.
 */
internal class GuardianSuccessionFlowTest : IdentityWorld() {
    private val day = 24L * 3600 * 1000

    /** Both clocks of [phone] move [days] ahead; returns the new wall time. */
    private fun wait(phone: Phone, from: Long, days: Int): Long {
        phone.realtimeMs += days * day
        return from + days * day
    }

    private fun run(phone: Phone, at: Long) = phone.family.maintenance(phone.id, at)

    @Test
    fun `the new phone of the only guardian takes over after the veto period and keeps what the old one approved`() {
        val child = Phone("Kid", 1)
        val mom = Phone("Mom", 2)
        val momNew = Phone("Mom new phone", 3)
        val coach = Phone("Coach", 4)
        link(child, mom, now)
        child.knows(coach)
        assertTrue(child.share.saveGrantWithPolicy(grant(child, "g-coach", setOf(coach.id))).isFailure)
        approveAll(child, mom, now + 10)
        assertEquals(listOf("g-coach"), child.share.effectiveGrants(now + 20).map { it.id })
        val oldMom = mom.id
        val oldKey = mom.keys.publicKeyB64

        // Mom's phone is gone. Her new phone is paired with the child in person.
        child.knows(momNew); momNew.knows(child)
        assertEquals(SuccessionCheck.OK, child.family.checkSuccession(oldMom, momNew.id))
        val s = child.family.startSuccession(oldMom, momNew.id, now + 100).getOrThrow()
        assertEquals(setOf(oldMom), child.share.verifiedGuardianIds())
        assertTrue(deliver(child, momNew, now + 101).all { it is Outcome.Applied })
        assertEquals(SuccessionStatus.WAITING, momNew.family.successionNotices().single().succession.status)
        assertNotNull(momNew.share.respondFamilyLink(s.newLinkId, true, now + 102))
        assertTrue(deliver(momNew, child, now + 103).all { it is Outcome.Applied })
        assertEquals(setOf(oldMom), child.share.verifiedGuardianIds(), "nothing changes before the veto period ends")

        var t = wait(child, now + 200, 3)
        run(child, t)
        assertEquals(SuccessionStatus.WAITING, child.family.successions().single().status)
        t = wait(child, t, 4)
        run(child, t)
        // The lost phone confirms nothing: a week of silence is not enough, the phone waits four weeks.
        val week = child.family.successions().single()
        assertEquals(SuccessionStatus.WAITING, week.status)
        assertNull(week.delivery?.informedAtMs)
        assertEquals(21 * day, GuardianSuccessionPolicy.remainingMs(week))
        t = wait(child, t, 20)
        run(child, t)
        assertEquals(SuccessionStatus.WAITING, child.family.successions().single().status)
        t = wait(child, t, 1)
        run(child, t)

        assertEquals(SuccessionStatus.COMPLETED, child.family.successions().single().status)
        assertEquals(setOf(momNew.id), child.share.verifiedGuardianIds())
        val links = child.share.familyLinks()
        assertEquals(FamilyLinkStatus.REVOKED, links.single { it.parentId == oldMom }.status)
        assertNull(child.db.contacts().get(oldMom), "the old identity moved to the new one")
        assertEquals("Mom", child.db.contacts().get(momNew.id)?.displayName)
        val alias = assertNotNull(child.identity.aliases().aliasOf(oldMom))
        assertEquals(IdentityChangeKind.GUARDIAN_SUCCESSION to oldKey, alias.kind to alias.oldPublicKeyB64)
        assertEquals(listOf("g-coach"), child.share.effectiveGrants(t + 1).map { it.id }, "what the old key approved stays in force")
        assertEquals(oldMom, child.share.consent.verifiedChildRecords(child.id).single { it.decision != null }.decision?.guardianId)

        // The new phone is a full guardian now: it learns the approvals and the next request goes to it.
        assertTrue(deliver(child, momNew, t + 2).any { it is Outcome.Applied })
        assertTrue(momNew.share.consent.items(ConsentRole.GUARDIAN_IN).any { it.status == app.pulse4.sharing.ConsentStatus.APPROVED })
        assertEquals(SuccessionStatus.COMPLETED, momNew.family.successionNotices().single().succession.status)
        child.knows(mom)
        // The request is dated on the test clock, a week ahead: one dated by the wall clock would expire before the answer.
        assertTrue(child.share.consent.requestGuardianConsent(grant(child, "g-coach-2", setOf(coach.id)), t + 3).isSuccess)
        val asked = child.outbox.due(t + 3).filter { it.kind == Kinds.GUARDIAN_CONSENT_REQUEST }
        assertEquals(setOf(momNew.id), asked.map { it.recipient }.toSet())
        approveAll(child, momNew, t + 4)
        assertEquals(setOf("g-coach", "g-coach-2"), child.share.effectiveGrants(t + 10).map { it.id }.toSet())
    }

    @Test
    fun `the old key refuses within the week and nothing changes`() {
        val child = Phone("Kid", 1)
        val mom = Phone("Mom", 2)
        val stranger = Phone("Stranger", 3)
        link(child, mom, now)
        child.knows(stranger); stranger.knows(child)
        val s = child.family.startSuccession(mom.id, stranger.id, now + 100).getOrThrow()
        deliver(child, stranger, now + 101)
        assertNotNull(stranger.share.respondFamilyLink(s.newLinkId, true, now + 102))
        deliver(stranger, child, now + 103)

        // Mom's phone was not lost: she sees the notice and refuses.
        assertTrue(deliver(child, mom, now + 104).any { it is Outcome.Applied })
        val notice = mom.family.successionNotices().single()
        assertEquals(stranger.id, notice.succession.newGuardianId)
        assertEquals(listOf(FamilyNoticeKind.SUCCESSION_TO_REVIEW to child.id), mom.notices, "the old phone is told at once")
        assertTrue(stranger.notices.isEmpty(), "the new identity has nothing to refuse")
        assertTrue(mom.family.vetoSuccession(s.childId, s.id, now + 105).isSuccess)
        assertTrue(deliver(mom, child, now + 106).all { it is Outcome.Applied })
        assertEquals(listOf(FamilyNoticeKind.SUCCESSION_REFUSED to mom.id), child.notices)

        val ended = child.family.successions().single()
        assertEquals(SuccessionStatus.VETOED to mom.id, ended.status to ended.vetoedBy)
        assertEquals(FamilyLinkStatus.REVOKED, child.share.familyLinks().single { it.parentId == stranger.id }.status)
        run(child, wait(child, now + 200, 8))
        assertEquals(setOf(mom.id), child.share.verifiedGuardianIds())
        assertNotNull(child.db.contacts().get(mom.id))
        assertEquals(FamilyLinkStatus.VERIFIED, child.share.familyLinks().single { it.parentId == mom.id }.status)
    }

    @Test
    fun `a notifier that fails does not undo a guardian's refusal`() {
        // The hook for system notifications runs inside the receive transaction. An exception from it rolled the
        // refusal back and answered it with a rejection, which the guardian's phone never sends again: the
        // replacement then went through as if nobody had refused.
        val child = Phone("Kid", 1)
        val mom = Phone("Mom", 2)
        val stranger = Phone("Stranger", 3)
        link(child, mom, now)
        child.knows(stranger); stranger.knows(child)
        val s = child.family.startSuccession(mom.id, stranger.id, now + 100).getOrThrow()
        deliver(child, stranger, now + 101)
        assertNotNull(stranger.share.respondFamilyLink(s.newLinkId, true, now + 102))
        deliver(stranger, child, now + 103)
        deliver(child, mom, now + 104)
        assertTrue(mom.family.vetoSuccession(s.childId, s.id, now + 105).isSuccess)

        child.noticeFailure = IllegalStateException("the notifier is broken")
        assertTrue(deliver(mom, child, now + 106).all { it is Outcome.Applied })

        assertEquals(listOf(FamilyNoticeKind.SUCCESSION_REFUSED to mom.id), child.notices, "the hook was called")
        val ended = child.family.successions().single()
        assertEquals(SuccessionStatus.VETOED to mom.id, ended.status to ended.vetoedBy)
        run(child, wait(child, now + 200, 8))
        assertEquals(setOf(mom.id), child.share.verifiedGuardianIds())
    }

    @Test
    fun `a dead guardian at the cap is replaced and its slot goes to the new phone`() {
        val child = Phone("Kid", 1)
        val mom = Phone("Mom", 2)
        val others = (3..5).map { Phone("Guardian $it", it) }
        val momNew = Phone("Mom new phone", 6)
        val aunt = Phone("Aunt", 7)
        link(child, mom, now)
        others.forEachIndexed { i, g -> addGuardian(child, g, approver = mom, at = now + 10L * (i + 1)) }
        assertEquals(GuardianConsentPolicy.MAX_GUARDIANS, child.share.verifiedGuardianIds().size)
        child.knows(aunt)
        assertTrue(child.share.sendChildFamilyLinkRequest(aunt.contact(), now + 100).isFailure, "the cap holds for an ordinary request")

        child.knows(momNew); momNew.knows(child)
        val s = child.family.startSuccession(mom.id, momNew.id, now + 200).getOrThrow()
        deliver(child, momNew, now + 201)
        assertNotNull(momNew.share.respondFamilyLink(s.newLinkId, true, now + 202))
        assertTrue(deliver(momNew, child, now + 203).all { it is Outcome.Applied }, "the successor's acceptance waits at the cap")
        assertTrue(child.share.consent.isAcceptanceParked(s.newLinkId))
        // Another guardian's phone shows the notice: the veto period runs from that confirmation.
        assertTrue(deliver(child, others.first(), now + 204).any { it is Outcome.Applied })
        run(child, now + 205)
        assertEquals(0L, child.family.successions().single().delivery?.informedAtMs)

        // Audit 10 (4): the week is over and the guardian whose phone confirmed is heard from once more.
        val t = heardAfterPeriod(child, others.first(), wait(child, now + 300, 7))
        run(child, t)
        assertEquals(SuccessionStatus.COMPLETED, child.family.successions().single().status)
        assertEquals(others.map { it.id }.toSet(), child.share.verifiedGuardianIds(), "next to other guardians the new phone needs their approval")
        // The ordinary approval of a remaining guardian completes it.
        child.share.consent.maintenance(child.id, t + 1)
        // Audit 9 (24): the requests to add the other guardians, which Mom approved weeks ago, still wait on this
        // guardian's phone: it never paired with Mom, so "Mom approved" is only the child's word and no longer
        // makes a request disappear. They are long expired, and the phone drops them as it does at every start.
        others.first().share.expireStaleConsents(t + 2)
        approveAll(child, others.first(), t + 2)
        assertEquals(others.map { it.id }.toSet() + momNew.id, child.share.verifiedGuardianIds())
        assertTrue(child.share.familyLinks().none { it.parentId == mom.id && it.status == FamilyLinkStatus.VERIFIED })
    }

    @Test
    fun `a co-guardian can refuse and a removed guardian never comes back by succession`() {
        val child = Phone("Kid", 1)
        val mom = Phone("Mom", 2)
        val dad = Phone("Dad", 3)
        val momNew = Phone("Mom new phone", 4)
        link(child, mom, now)
        addGuardian(child, dad, approver = mom, at = now + 10)
        child.knows(momNew); momNew.knows(child)
        val s = child.family.startSuccession(mom.id, momNew.id, now + 100).getOrThrow()
        assertTrue(deliver(child, dad, now + 101).any { it is Outcome.Applied })
        assertTrue(dad.family.vetoSuccession(s.childId, s.id, now + 102).isSuccess)
        deliver(dad, child, now + 103)
        assertEquals(SuccessionStatus.VETOED to dad.id, child.family.successions().single().let { it.status to it.vetoedBy })

        // Dad leaves; a later succession cannot bring him back in Mom's place.
        assertTrue(dad.share.revokeFamilyLink(dad.share.familyLinks().single().id, now + 200).isSuccess)
        deliver(dad, child, now + 201)
        assertEquals(SuccessionCheck.PREVIOUSLY_REMOVED, child.family.checkSuccession(mom.id, dad.id))
        assertIs<SuccessionRefusedException>(child.family.startSuccession(mom.id, dad.id, now + 202).exceptionOrNull())
    }

    @Test
    fun `the birth date ends the supervision after thirty days unless a guardian objects`() {
        val child = Phone("Kid", 1)
        val mom = Phone("Mom", 2)
        link(child, mom, now)
        val birthday = Instant.ofEpochMilli(now).atZone(ZoneId.systemDefault()).toLocalDate().minusYears(18)
        child.settings.put(KEY_BIRTH_DATE, birthday.toString())
        run(child, now + 1)
        val claim = child.outbox.due(now + 2).single { it.kind == Kinds.GUARDIAN_AGE_MAJORITY }
        assertFalse(birthday.year.toString() in claim.wire.toString(Charsets.UTF_8), "the birth date never leaves the phone")
        assertTrue(deliver(child, mom, now + 2).all { it is Outcome.Applied })
        assertEquals(MajorityStatus.CLAIMED, mom.family.majorityNotices().single().claim.status)
        assertEquals(listOf(FamilyNoticeKind.MAJORITY_TO_REVIEW to child.id), mom.notices)
        // Mom's phone confirmed the claim: her thirty days run from now.
        run(child, now + 3)
        assertEquals(mapOf(mom.id to 0L), child.family.majority()?.heard)

        run(child, wait(child, now + 3, 29))
        assertEquals(AgeState.MINOR, child.share.ageState())
        // Audit 10 (27): the thirty days are over and mom's phone answers the last call.
        val t = heardAfterPeriod(child, mom, wait(child, now + 3, 30))
        run(child, t)
        assertEquals(AgeState.ADULT, child.share.ageState())
        assertEquals(AgeSource.BIRTH_DATE_MAJORITY, child.share.consent.age.current().source)
        assertEquals(AgeProfile.ADULT, child.share.familyLinks().single().childAgeProfile)
        assertTrue(deliver(child, mom, t + 1).all { it is Outcome.Applied })
        assertEquals(AgeProfile.ADULT, mom.share.familyLinks().single().childAgeProfile, "the guardian's phone follows")
        assertNotNull(mom.family.majorityNotices().single().releasedAtMs)
        assertFalse(mom.family.majorityNotices().single().unexpected, "mom's phone had the claim for the whole period")
        assertEquals(FamilyNoticeKind.MAJORITY_RELEASED to child.id, mom.notices.last())
    }

    @Test
    fun `an objection keeps the supervision and the child's phone cannot be ended by anybody else`() {
        val child = Phone("Kid", 1)
        val mom = Phone("Mom", 2)
        link(child, mom, now)
        child.settings.put(KEY_BIRTH_DATE, Instant.ofEpochMilli(now).atZone(ZoneId.systemDefault()).toLocalDate().minusYears(19).toString())
        run(child, now + 1)
        deliver(child, mom, now + 2)
        assertTrue(mom.family.objectToMajority(child.id, now + 3).isSuccess)
        assertTrue(deliver(mom, child, now + 4).all { it is Outcome.Applied })
        assertEquals(mom.id, child.family.majority()?.objectedBy)
        assertEquals(listOf(FamilyNoticeKind.MAJORITY_OBJECTED to mom.id), child.notices)
        run(child, wait(child, now + 5, 40))
        assertEquals(AgeState.MINOR, child.share.ageState())
        // A guardian can still release with the ordinary signed release.
        assertTrue(mom.share.releaseAge(child.id, now + 50).isSuccess)
        deliver(mom, child, now + 51)
        assertEquals(AgeState.ADULT, child.share.ageState())
    }

    @Test
    fun `only a debug build shortens the waiting periods`() {
        val raw = mapOf(FamilyWindows.DEBUG_KEY to "180000")
        assertEquals(FamilyWindows(), FamilyWindows.of(debug = false, getRaw = raw::get), "a release build ignores the key")
        assertEquals(FamilyWindows(vetoMs = 180_000L, objectionMs = 180_000L), FamilyWindows.of(debug = true, getRaw = raw::get))
        listOf(null, "", " ", "0", "-5", "abc").forEach { v ->
            assertEquals(FamilyWindows(), FamilyWindows.of(debug = true) { v }, "value '$v'")
        }
    }

    @Test
    fun `with debug periods of three minutes a succession and the end of minority finish on real phones within minutes`() {
        val minute = 60_000L
        val child = Phone("Kid", 1)
        val mom = Phone("Mom", 2)
        val momNew = Phone("Mom new phone", 3)
        link(child, mom, now)
        child.knows(momNew); momNew.knows(child)
        child.windows = FamilyWindows.of(debug = true) { if (it == FamilyWindows.DEBUG_KEY) "${3 * minute}" else null }

        val s = child.family.startSuccession(mom.id, momNew.id, now + 200).getOrThrow()
        assertEquals(3 * minute, s.vetoWindowMs)
        deliver(child, momNew, now + 201)
        assertEquals(3 * minute, momNew.family.successionNotices().single().succession.vetoWindowMs, "the notice shows the period that applies")
        assertNotNull(momNew.share.respondFamilyLink(s.newLinkId, true, now + 202))
        assertTrue(deliver(momNew, child, now + 203).all { it is Outcome.Applied })
        // In the manual test the "lost" phone is a third phone that is switched on: it shows the notice and nobody refuses.
        assertTrue(deliver(child, mom, now + 204).any { it is Outcome.Applied })
        run(child, now + 205)
        child.realtimeMs += 2 * minute
        run(child, now + 205 + 2 * minute)
        assertEquals(SuccessionStatus.WAITING, child.family.successions().single().status)
        child.realtimeMs += minute
        // Audit 10 (4): the period is over; the third phone answers the last call, and a few seconds later it is done.
        var t = heardAfterPeriod(child, mom, now + 205 + 3 * minute, settleMs = minute)
        run(child, t)
        assertEquals(SuccessionStatus.COMPLETED, child.family.successions().single().status)
        assertEquals(setOf(momNew.id), child.share.verifiedGuardianIds())

        child.settings.put(KEY_BIRTH_DATE, Instant.ofEpochMilli(t).atZone(ZoneId.systemDefault()).toLocalDate().minusYears(18).toString())
        momNew.windows = child.windows
        run(child, t + 1)
        assertEquals(3 * minute, child.family.majority()?.claim?.objectionWindowMs)
        assertTrue(deliver(child, momNew, t + 2).any { it is Outcome.Applied })
        assertEquals(3 * minute, momNew.family.majorityNotices().single().claim.objectionWindowMs, "the guardian sees the right deadline")
        run(child, t + 3)
        child.realtimeMs += 3 * minute
        t = heardAfterPeriod(child, momNew, t + 3 * minute + 3, settleMs = minute)
        run(child, t)
        assertEquals(AgeState.ADULT, child.share.ageState())
        assertTrue(deliver(child, momNew, t + 1).any { it is Outcome.Applied })
        assertFalse(momNew.family.majorityNotices().single().unexpected)
    }

    @Test
    fun `with no guardian the birth date alone ends minority and a minor is reminded to add a second guardian`() {
        val lonely = Phone("Lonely", 1)
        assertTrue(lonely.share.declareAge(AgeState.MINOR, now))
        lonely.settings.put(KEY_BIRTH_DATE, Instant.ofEpochMilli(now).atZone(ZoneId.systemDefault()).toLocalDate().minusYears(18).toString())
        run(lonely, now + 1)
        assertEquals(AgeState.ADULT, lonely.share.ageState())

        val child = Phone("Kid", 2)
        val mom = Phone("Mom", 3)
        link(child, mom, now)
        assertTrue(child.family.secondGuardianPromptVisible(now + 1))
        child.family.snoozeSecondGuardianPrompt(now + 1)
        assertFalse(child.family.secondGuardianPromptVisible(now + 2))
        assertTrue(child.family.secondGuardianPromptVisible(now + 31 * day))
        child.family.dismissSecondGuardianPrompt()
        assertFalse(child.family.secondGuardianPromptVisible(now + 32 * day))
    }
}
