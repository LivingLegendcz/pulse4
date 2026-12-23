package app.pulse4.android.di

import app.pulse4.android.data.RoomReceiverStore
import app.pulse4.android.ui.KEY_BIRTH_DATE
import app.pulse4.sharing.AgeProfile
import app.pulse4.sharing.AgeState
import app.pulse4.sharing.FamilyLinkStatus
import app.pulse4.sharing.GuardianSuccessionPolicy
import app.pulse4.sharing.SuccessionCheck
import app.pulse4.sharing.SuccessionStatus
import app.pulse4.sync.Ack
import app.pulse4.sync.AckSink
import app.pulse4.sync.BuiltInHandlers
import app.pulse4.sync.Kinds
import app.pulse4.sync.MessageBuilder
import app.pulse4.sync.Outcome
import app.pulse4.sync.Receiver
import app.pulse4.sync.Wire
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
 * Review of batch 2 (child safety): replacing a guardian and ending the supervision by the birth date both take power
 * from a guardian on the word of the child's phone. Each test here is a way around the first version: a notice that
 * never arrived, a guardian's phone too old to show it, a "no" given through the ordinary request, a clock moved ahead,
 * a guardian next to another one replaced by silence.
 */
internal class FamilyContinuityHardeningTest : IdentityWorld() {
    private val day = 24L * 3600 * 1000
    private val hour = 3_600_000L

    /** Both clocks of [phone] move [ms] ahead; returns the new wall time. */
    private fun step(phone: Phone, from: Long, ms: Long): Long {
        phone.realtimeMs += ms
        return from + ms
    }

    private fun run(phone: Phone, at: Long) = phone.family.maintenance(phone.id, at)

    private fun eighteenYearsAgo(at: Long, plusDays: Long = 0) =
        Instant.ofEpochMilli(at).atZone(ZoneId.systemDefault()).toLocalDate().minusYears(18).plusDays(plusDays).toString()

    /** [to] runs a version of the app from before review B-05: it does not know the family-continuity messages. */
    private fun deliverToOldVersion(from: Phone, to: Phone, at: Long): List<Outcome> {
        val old = Receiver(
            selfId = to.id, store = RoomReceiverStore(to.db),
            handlers = BuiltInHandlers.all() + buildGuardianConsentHandlers(to.share),
            ackSink = AckSink { f, ack -> to.outbox.onAck(f, ack) }, builder = MessageBuilder(to.id),
        )
        return from.outbox.due(at).filter { it.recipient == to.id }.map { item ->
            val out = old.receive(from.id, item.wire, at)
            out.ack?.let { ack -> from.outbox.onAck(to.id, Wire.json.decodeFromString(Ack.serializer(), ack.payload)) }
            out
        }
    }

    /** The child starts replacing [old] by [new]; the new phone accepts the link. */
    private fun startAccepted(child: Phone, old: Phone, new: Phone, at: Long): String {
        child.knows(new); new.knows(child)
        val s = child.family.startSuccession(old.id, new.id, at).getOrThrow()
        deliver(child, new, at + 1)
        assertNotNull(new.share.respondFamilyLink(s.newLinkId, true, at + 2))
        deliver(new, child, at + 3)
        return s.id
    }

    private fun reviews(phone: Phone) = phone.notices.count { it.first == FamilyNoticeKind.SUCCESSION_TO_REVIEW }

    // ------------------------------------------------------------------ guardian succession

    @Test
    fun `a guardian whose phone shows the notice has a week from then and is alerted again every day`() {
        val child = Phone("Kid", 1)
        val mom = Phone("Mom", 2)
        val other = Phone("Other", 3)
        link(child, mom, now)
        startAccepted(child, mom, other, now + 100)

        // Mom's phone is out of reach for three days: nothing has started for her yet.
        var t = step(child, now + 200, 3 * day)
        run(child, t)
        assertNull(child.family.successions().single().delivery?.informedAtMs)
        assertEquals(1, child.outbox.due(t).count { it.recipient == mom.id && it.kind == Kinds.GUARDIAN_SUCCESSION_NOTICE }, "only the newest copy waits")
        assertTrue(deliver(child, mom, t).any { it is Outcome.Applied })
        assertEquals(1, reviews(mom))
        run(child, t)
        assertEquals(3 * day, child.family.successions().single().delivery?.informedAtMs, "her week starts when her phone has the notice")

        repeat(6) {
            t = step(child, t, day)
            run(child, t)
            deliver(child, mom, t)
        }
        assertEquals(7, reviews(mom), "every repetition alerts her again")
        assertEquals(SuccessionStatus.WAITING, child.family.successions().single().status, "six days after her phone confirmed")
        // Audit 10 (4): the week is over and her phone answers the last call.
        t = heardAfterPeriod(child, mom, step(child, t, day + hour))
        run(child, t)
        assertEquals(SuccessionStatus.COMPLETED, child.family.successions().single().status)
        assertEquals(setOf(other.id), child.share.verifiedGuardianIds())
    }

    @Test
    fun `moving the child's identity to another phone does not shorten the guardian's week`() {
        // A waiting period counts what one phone saw. The count travels with the identity in a backup; the second
        // phone's time since boot and its clock (both a month ahead here) must not be added to it.
        val child = Phone("Kid", 1)
        val mom = Phone("Mom", 2)
        val other = Phone("Other", 3)
        link(child, mom, now)
        startAccepted(child, mom, other, now + 100)
        val t = step(child, now + 200, hour)
        run(child, t)
        assertTrue(deliver(child, mom, t).any { it is Outcome.Applied })
        run(child, t)
        assertEquals(hour, child.family.successions().single().delivery?.informedAtMs)

        child.transfer.freeze(t + 1)
        val blob = child.backups(t + 1).export(BACKUP_PASS.copyOf(), IdentityExport.MOVE)
        val next = Phone("Kid new phone", 21)
        next.realtimeMs = 40 * day
        var u = t + 40 * day
        next.backups(u).restore(java.io.ByteArrayInputStream(blob), BACKUP_PASS.copyOf(), IdentityTakeover.MOVED)
        assertTrue(next.restart(u + 1))
        assertEquals(child.id, next.id)

        run(next, u + 2)
        val moved = next.family.successions().single()
        assertEquals(SuccessionStatus.WAITING, moved.status, "forty days nobody counted are not a week")
        assertEquals(hour, moved.elapsed?.accumulatedMs)
        assertEquals(setOf(mom.id), next.share.verifiedGuardianIds())

        // The week goes on from where the first phone left it, and mom is still alerted every day.
        repeat(6) {
            u = step(next, u, day)
            run(next, u)
            deliver(next, mom, u)
        }
        assertEquals(SuccessionStatus.WAITING, next.family.successions().single().status)
        // Audit 10 (4): the week is over and mom's phone answers the last call of the new phone.
        u = heardAfterPeriod(next, mom, step(next, u, day + hour))
        run(next, u)
        assertEquals(SuccessionStatus.COMPLETED, next.family.successions().single().status)
        assertEquals(setOf(other.id), next.share.verifiedGuardianIds())
    }

    @Test
    fun `a guardian's phone with an older version of the app is a phone in use and not a lost phone`() {
        val child = Phone("Kid", 1)
        val mom = Phone("Mom", 2)
        val other = Phone("Other", 3)
        link(child, mom, now)
        startAccepted(child, mom, other, now + 100)

        // Mom's phone answers every day, but its version cannot show the notice: she has no idea.
        var t = now + 200
        repeat(40) {
            t = step(child, t, day)
            run(child, t)
            assertTrue(deliverToOldVersion(child, mom, t).any { it is Outcome.Rejected })
            run(child, t)
        }
        val waiting = child.family.successions().single()
        assertEquals(SuccessionStatus.WAITING, waiting.status, "forty days of a phone that is clearly in use")
        assertNull(waiting.delivery?.informedAtMs, "an answer that it cannot show the notice is no confirmation")
        assertEquals(28 * day, GuardianSuccessionPolicy.remainingMs(waiting))
        assertEquals(setOf(mom.id), child.share.verifiedGuardianIds())

        // Then the phone falls silent for good: four weeks after its last sign of life the new phone takes over.
        t = step(child, t, 27 * day)
        run(child, t)
        assertEquals(SuccessionStatus.WAITING, child.family.successions().single().status)
        t = step(child, t, day + hour)
        run(child, t)
        assertEquals(SuccessionStatus.COMPLETED, child.family.successions().single().status)
    }

    @Test
    fun `a guardian's no to the ordinary request to add the new identity ends the replacement`() {
        val child = Phone("Kid", 1)
        val mom = Phone("Mom", 2)
        val other = Phone("Other", 3)
        link(child, mom, now)
        val id = startAccepted(child, mom, other, now + 100)

        // Mom's phone cannot show the notice (older version), but it shows the ordinary request, and she says no.
        deliverToOldVersion(child, mom, now + 104)
        val request = mom.share.pendingGuardianInboxNow().single()
        assertEquals(other.id, request.subjectId)
        assertTrue(mom.share.decideConsent(request.requestId, false, now + 105).isSuccess)
        deliver(mom, child, now + 106)
        run(child, now + 107)

        val ended = child.family.successions().single { it.id == id }
        assertEquals(SuccessionStatus.VETOED to mom.id, ended.status to ended.vetoedBy)
        assertEquals(FamilyLinkStatus.REVOKED, child.share.familyLinks().single { it.parentId == other.id }.status)
        assertEquals(SuccessionCheck.RECENTLY_REFUSED, child.family.checkSuccession(mom.id, other.id))

        // The first version verified the new identity after the wait all the same.
        val t = step(child, now + 200, 40 * day)
        run(child, t)
        assertEquals(setOf(mom.id), child.share.verifiedGuardianIds())
        assertNotNull(child.db.contacts().get(mom.id))
        assertEquals(SuccessionCheck.REFUSED_AS_GUARDIAN, child.family.checkSuccession(mom.id, other.id), "also after the pause")
    }

    @Test
    fun `the proposed phone can decline and a phone of a minor declines by itself`() {
        val child = Phone("Kid", 1)
        val mom = Phone("Mom", 2)
        val friend = Phone("Friend", 3)
        val adult = Phone("Neighbour", 4)
        link(child, mom, now)

        child.knows(friend); friend.knows(child)
        assertTrue(friend.share.declareAge(AgeState.MINOR, now))
        child.family.startSuccession(mom.id, friend.id, now + 100).getOrThrow()
        deliver(child, friend, now + 101)
        assertNotNull(friend.family.successionNotices().single().vetoedAtMs, "a minor is nobody's guardian")
        deliver(friend, child, now + 102)
        val first = child.family.successions().single()
        assertEquals(SuccessionStatus.VETOED to friend.id, first.status to first.vetoedBy)

        // A decline of the proposed phone is no refusal of a guardian: the right phone can be picked at once.
        child.knows(adult); adult.knows(child)
        assertEquals(SuccessionCheck.OK, child.family.checkSuccession(mom.id, adult.id))
        val second = child.family.startSuccession(mom.id, adult.id, now + 104).getOrThrow()
        deliver(child, adult, now + 105)
        assertTrue(adult.notices.isEmpty(), "the proposed identity is not asked to review itself")
        assertTrue(adult.family.vetoSuccession(second.childId, second.id, now + 106).isSuccess, "not my child, not me")
        assertFalse(adult.family.vetoSuccession(second.childId, second.id, now + 107).isSuccess, "once is enough")
        deliver(adult, child, now + 108)
        val declined = child.family.successions().single { it.id == second.id }
        assertEquals(SuccessionStatus.VETOED to adult.id, declined.status to declined.vetoedBy)
        assertEquals(setOf(mom.id), child.share.verifiedGuardianIds())
    }

    @Test
    fun `after a guardian refused, the same guardian cannot be put up for replacement again for thirty days`() {
        val child = Phone("Kid", 1)
        val mom = Phone("Mom", 2)
        val first = Phone("First", 3)
        val second = Phone("Second", 4)
        link(child, mom, now)
        child.knows(first, second); first.knows(child); second.knows(child)
        val s = child.family.startSuccession(mom.id, first.id, now + 100).getOrThrow()
        deliver(child, mom, now + 101)
        assertTrue(mom.family.vetoSuccession(s.childId, s.id, now + 102).isSuccess)
        deliver(mom, child, now + 103)

        assertEquals(SuccessionCheck.RECENTLY_REFUSED, child.family.checkSuccession(mom.id, second.id))
        val refused = child.family.startSuccession(mom.id, second.id, now + 105).exceptionOrNull()
        assertEquals(SuccessionCheck.RECENTLY_REFUSED, assertIs<SuccessionRefusedException>(refused).check)

        // Ninth audit (25): the date moved a month ahead ends nothing; the pause counts time the phone saw passing.
        run(child, now + 106)
        run(child, now + 40 * day)
        assertEquals(SuccessionCheck.RECENTLY_REFUSED, child.family.checkSuccession(mom.id, second.id), "only the date moved")
        var t = step(child, now + 40 * day, 29 * day)
        run(child, t)
        assertEquals(SuccessionCheck.RECENTLY_REFUSED, child.family.checkSuccession(mom.id, second.id))
        t = step(child, t, 2 * day)
        run(child, t)
        assertEquals(SuccessionCheck.OK, child.family.checkSuccession(mom.id, second.id))
    }

    @Test
    fun `next to a guardian who can answer the replacement waits for that guardian's approval of the new identity`() {
        val child = Phone("Kid", 1)
        val mom = Phone("Mom", 2)
        val dad = Phone("Dad", 3)
        val momNew = Phone("Mom new phone", 4)
        link(child, mom, now)
        addGuardian(child, dad, approver = mom, at = now + 10)
        startAccepted(child, mom, momNew, now + 100)

        // Dad's phone shows the notice and the ordinary request; he does nothing.
        assertTrue(deliver(child, dad, now + 104).any { it is Outcome.Applied })
        run(child, now + 104)
        assertEquals(0L, child.family.successions().single().delivery?.informedAtMs)
        var t = step(child, now + 104, 8 * day)
        run(child, t)
        // The first version moved everything of mom's to the new identity after a week of dad's silence.
        assertEquals(SuccessionStatus.WAITING, child.family.successions().single().status)
        assertEquals(0L, GuardianSuccessionPolicy.remainingMs(child.family.successions().single()))
        assertEquals(setOf(mom.id, dad.id), child.share.verifiedGuardianIds())
        assertNotNull(child.db.contacts().get(mom.id))

        // Dad approves the new phone the ordinary way: now the replacement goes through.
        child.share.consent.maintenance(child.id, t)
        approveAll(child, dad, t + 1)
        assertEquals(setOf(mom.id, dad.id, momNew.id), child.share.verifiedGuardianIds())
        // Audit 10 (4): his approval is also what the phone heard from him after the week; the short settle time passes.
        t = step(child, t, hour)
        run(child, t)
        t = step(child, t, 2 * hour)
        run(child, t)
        assertEquals(SuccessionStatus.COMPLETED, child.family.successions().single().status)
        assertEquals(setOf(dad.id, momNew.id), child.share.verifiedGuardianIds())
        assertNull(child.db.contacts().get(mom.id))
    }

    @Test
    fun `a child who came of age replaces nobody and a late acceptance does not put the adult under a guardian`() {
        val child = Phone("Kid", 1)
        val mom = Phone("Mom", 2)
        val other = Phone("Other", 3)
        link(child, mom, now)
        child.knows(other); other.knows(child)
        val s = child.family.startSuccession(mom.id, other.id, now + 100).getOrThrow()
        deliver(child, other, now + 101)

        // Mom's phone was not lost after all: she releases the child, who is of age.
        assertTrue(mom.share.releaseAge(child.id, now + 102).isSuccess)
        deliver(mom, child, now + 103)
        assertEquals(AgeState.ADULT, child.share.ageState())
        run(child, now + 104)
        assertEquals(SuccessionStatus.CANCELLED, child.family.successions().single().status)
        assertEquals(FamilyLinkStatus.REVOKED, child.share.familyLinks().single { it.parentId == other.id }.status)

        // The proposed phone accepts the request it still has.
        other.share.respondFamilyLink(s.newLinkId, true, now + 105)
        deliver(other, child, now + 106)
        run(child, step(child, now + 106, 40 * day))
        assertEquals(AgeState.ADULT, child.share.ageState())
        assertTrue(child.share.familyLinks().none { it.parentId == other.id && it.status == FamilyLinkStatus.VERIFIED })
    }

    // ------------------------------------------------------------------ end of minority by birth date

    @Test
    fun `the objection period does not run until the guardian's phone confirmed the claim and the claim is repeated`() {
        val child = Phone("Kid", 1)
        val mom = Phone("Mom", 2)
        link(child, mom, now)
        child.settings.put(KEY_BIRTH_DATE, eighteenYearsAgo(now))
        run(child, now + 1)

        // Eight weeks in which the claim never reaches mom's phone. The first version ended the supervision after thirty days.
        var t = now + 1
        repeat(8) {
            t = step(child, t, 7 * day)
            run(child, t)
        }
        assertEquals(AgeState.MINOR, child.share.ageState())
        val silent = assertNotNull(child.family.majority())
        assertTrue(silent.heard.isEmpty())
        assertEquals(8, silent.claim.reminder, "sent again every week")
        assertEquals(1, child.outbox.due(t).count { it.kind == Kinds.GUARDIAN_AGE_MAJORITY }, "only the newest copy waits")

        // Her phone is back: it takes the claim, alerts her, and her thirty days start now.
        assertTrue(deliver(child, mom, t).all { it is Outcome.Applied })
        assertEquals(listOf(FamilyNoticeKind.MAJORITY_TO_REVIEW to child.id), mom.notices)
        run(child, t)
        assertEquals(mapOf(mom.id to 56 * day), child.family.majority()?.heard)
        t = step(child, t, 29 * day)
        run(child, t)
        assertEquals(AgeState.MINOR, child.share.ageState())
        assertTrue(deliver(child, mom, t).any { it is Outcome.Applied })
        assertEquals(2, mom.notices.size, "the repeated claim alerts her again")
        // Audit 10 (27): the period is over and her phone answers the last call.
        t = heardAfterPeriod(child, mom, step(child, t, day))
        run(child, t)
        assertEquals(AgeState.ADULT, child.share.ageState())
        assertTrue(deliver(child, mom, t).any { it is Outcome.Applied })
        assertFalse(mom.family.majorityNotices().single().unexpected)
    }

    @Test
    fun `a guardian's phone with an older version never lets the period run and the guardian can still release`() {
        val child = Phone("Kid", 1)
        val mom = Phone("Mom", 2)
        link(child, mom, now)
        child.settings.put(KEY_BIRTH_DATE, eighteenYearsAgo(now))
        run(child, now + 1)
        var t = now + 1
        repeat(10) {
            t = step(child, t, 7 * day)
            run(child, t)
            deliverToOldVersion(child, mom, t)
            run(child, t)
        }
        assertEquals(AgeState.MINOR, child.share.ageState(), "seventy days next to a phone that cannot show the claim")
        assertTrue(assertNotNull(child.family.majority()).heard.isEmpty())
        assertTrue(mom.family.majorityNotices().isEmpty())

        assertTrue(mom.share.releaseAge(child.id, t + 1).isSuccess)
        deliver(mom, child, t + 2)
        assertEquals(AgeState.ADULT, child.share.ageState())
    }

    @Test
    fun `a claim made with the clock moved ahead is refused by the guardian's phone and taken back`() {
        val child = Phone("Kid", 1)
        val mom = Phone("Mom", 2)
        link(child, mom, now)
        // Eighteen in ten days.
        child.settings.put(KEY_BIRTH_DATE, eighteenYearsAgo(now, plusDays = 10))
        run(child, now + 1)
        assertNull(child.family.majority())

        // The child moves the date eleven days ahead; mom's phone has the right time.
        val ahead = now + 11 * day
        run(child, ahead)
        assertNotNull(child.family.majority())
        val claims = child.outbox.due(ahead + 1).filter { it.recipient == mom.id && it.kind == Kinds.GUARDIAN_AGE_MAJORITY }
        val answers = claims.map { item ->
            mom.receiver.receive(child.id, item.wire, now + 2).also { out ->
                out.ack?.let { ack -> child.outbox.onAck(mom.id, Wire.json.decodeFromString(Ack.serializer(), ack.payload)) }
            }
        }
        assertTrue(answers.isNotEmpty() && answers.all { it is Outcome.Rejected }, "a claim from the future is not taken")
        assertTrue(mom.family.majorityNotices().isEmpty())
        run(child, ahead + 1)
        assertTrue(assertNotNull(child.family.majority()).heard.isEmpty(), "a refused claim never counts as heard")

        // The clock is right again: by today's date the child is not of age, the claim goes away.
        run(child, now + 3)
        assertNull(child.family.majority())
        child.realtimeMs += 60 * day
        run(child, now + 4)
        assertEquals(AgeState.MINOR, child.share.ageState())
    }

    @Test
    fun `an objection is final and answers a later claim of the same child by itself`() {
        val child = Phone("Kid", 1)
        val mom = Phone("Mom", 2)
        link(child, mom, now)
        child.settings.put(KEY_BIRTH_DATE, eighteenYearsAgo(now))
        run(child, now + 1)
        deliver(child, mom, now + 2)
        assertTrue(mom.family.objectToMajority(child.id, now + 3).isSuccess)
        assertFalse(mom.family.objectToMajority(child.id, now + 4).isSuccess, "once is enough")

        // The child's phone lost its record of the claim before the objection arrived, and claims again.
        child.settings.put(FamilyContinuityService.KEY_MAJORITY, "")
        run(child, now + 5)
        assertNull(assertNotNull(child.family.majority()).objectedBy)
        deliver(child, mom, now + 6)
        assertEquals(1, mom.notices.size, "mom is not asked the same question again")
        deliver(mom, child, now + 7)
        assertEquals(mom.id, child.family.majority()?.objectedBy)
        run(child, step(child, now + 7, 90 * day))
        assertEquals(AgeState.MINOR, child.share.ageState())
    }

    @Test
    fun `a release that comes although the guardian objected is followed and shown as unexpected`() {
        val child = Phone("Kid", 1)
        val mom = Phone("Mom", 2)
        link(child, mom, now)
        child.settings.put(KEY_BIRTH_DATE, eighteenYearsAgo(now))
        run(child, now + 1)
        deliver(child, mom, now + 2)
        run(child, now + 2)
        var t = step(child, now + 2, 30 * day)
        // Mom objects on the last day; her phone is offline and the objection does not get through in time.
        assertTrue(mom.family.objectToMajority(child.id, t - 1).isSuccess)
        run(child, t)
        // Audit 10 (27): this used to be the end of the supervision. The period ran out on the child's phone, but
        // nothing was heard from mom's phone since, so her objection may still be on its way: the phone waits.
        assertEquals(AgeState.MINOR, child.share.ageState())
        // Her phone never comes back. After four periods of silence the supervision ends, and when the notice of
        // it reaches her phone after all, she is told that it ended against her objection.
        t = step(child, t, 90 * day)
        run(child, t)
        assertEquals(AgeState.ADULT, child.share.ageState())

        assertTrue(deliver(child, mom, t + 1).any { it is Outcome.Applied })
        val notice = mom.family.majorityNotices().single()
        assertNotNull(notice.releasedAtMs)
        assertTrue(notice.unexpected, "she is told that it ended against her objection")
        // Her phone does not go on showing a supervision that is over on the child's phone.
        assertEquals(AgeProfile.ADULT, mom.share.familyLinks().single().childAgeProfile)
    }

    @Test
    fun `a minor whose guardian left does not become an adult the moment the date says so`() {
        val child = Phone("Kid", 1)
        val mom = Phone("Mom", 2)
        link(child, mom, now)
        assertTrue(mom.share.revokeFamilyLink(mom.share.familyLinks().single().id, now + 10).isSuccess)
        deliver(mom, child, now + 11)
        assertTrue(child.share.verifiedGuardianIds().isEmpty())
        child.settings.put(KEY_BIRTH_DATE, eighteenYearsAgo(now))

        // The first version ended minority at once here: with no guardian a changed clock was all it took.
        run(child, now + 12)
        assertEquals(AgeState.MINOR, child.share.ageState())
        assertNotNull(child.family.majority())
        run(child, now + 12 + 40 * day)
        assertEquals(AgeState.MINOR, child.share.ageState(), "the date moved ahead counts for nothing")
        val t = step(child, now + 12 + 40 * day, 30 * day)
        run(child, t)
        assertEquals(AgeState.ADULT, child.share.ageState(), "thirty days the phone really saw")
    }
}
