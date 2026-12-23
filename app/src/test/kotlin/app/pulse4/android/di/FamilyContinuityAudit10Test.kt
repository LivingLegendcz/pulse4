package app.pulse4.android.di

import app.pulse4.android.notify.FamilyNoticeRequests
import app.pulse4.android.ui.KEY_BIRTH_DATE
import app.pulse4.sharing.AgeProfile
import app.pulse4.sharing.AgeState
import app.pulse4.sharing.FamilyLink
import app.pulse4.sharing.FamilyLinkStatus
import app.pulse4.sharing.GuardianSuccession
import app.pulse4.sharing.GuardianSuccessionPolicy
import app.pulse4.sharing.MajorityState
import app.pulse4.sharing.SuccessionStatus
import app.pulse4.sync.DeliveryState
import app.pulse4.sync.Kinds
import app.pulse4.sync.Outcome
import app.pulse4.sync.Wire
import app.pulse4.ui.RequestKind
import java.time.Instant
import java.time.ZoneId
import kotlinx.serialization.builtins.ListSerializer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Tenth security audit, the waiting periods on a child's phone (guardian succession and the end of minority by the
 * birth date): whose word starts a period, and what has to be known before a period may end.
 */
internal class FamilyContinuityAudit10Test : IdentityWorld() {
    private val day = 24L * 3600 * 1000

    /** Both clocks of [phone] move [ms] ahead; returns the new wall time. */
    private fun step(phone: Phone, from: Long, ms: Long): Long {
        phone.realtimeMs += ms
        return from + ms
    }

    private fun run(phone: Phone, at: Long) = phone.family.maintenance(phone.id, at)

    /** A VERIFIED guardian link that no guardian approved, as both phones hold it: [parent] is no guardian of [child]. */
    private fun unapprovedLink(child: Phone, parent: Phone, at: Long) {
        child.knows(parent); parent.knows(child)
        val link = FamilyLink(
            id = "fl-unapproved-${parent.name}", parentId = parent.id, childId = child.id, status = FamilyLinkStatus.VERIFIED,
            childAgeProfile = AgeProfile.MINOR, createdAtMs = at, verifiedAtMs = at, version = 2L, initiatorId = child.id,
        )
        child.share.consent.putLink(link)
        parent.share.consent.putLink(link)
    }

    @Test
    fun `the confirmation of a linked phone that is no guardian does not start the veto period`() {
        // Audit 10 (33): the child's accomplice holds a VERIFIED link but is no guardian (nobody approved it). Its
        // phone confirmed the notice, and that started the one-week veto period in place of four weeks of silence.
        val child = Phone("Kid", 1)
        val mom = Phone("Mom", 2)
        val accomplice = Phone("Accomplice", 3)
        val second = Phone("Second phone", 4)
        link(child, mom, now)
        unapprovedLink(child, accomplice, now + 50)
        assertEquals(setOf(mom.id), child.share.verifiedGuardianIds(), "the accomplice is no guardian")
        child.knows(second); second.knows(child)
        val s = child.family.startSuccession(mom.id, second.id, now + 100).getOrThrow()
        deliver(child, second, now + 101)
        assertNotNull(second.share.respondFamilyLink(s.newLinkId, true, now + 102))
        deliver(second, child, now + 103)

        // The accomplice's phone shows the notice and says so. Mom's phone is out of reach.
        assertTrue(deliver(child, accomplice, now + 104).any { it is Outcome.Applied })
        assertEquals(SuccessionStatus.WAITING, accomplice.family.successionNotices().single().succession.status)
        var t = step(child, now + 200, day)
        run(child, t)
        val waiting = child.family.successions().single()
        assertNull(waiting.delivery?.informedAtMs, "no guardian's phone confirmed anything")
        assertEquals(27 * day, GuardianSuccessionPolicy.remainingMs(waiting), "silence has to last four weeks")

        t = step(child, t, 8 * day)
        run(child, t)
        assertEquals(SuccessionStatus.WAITING, child.family.successions().single().status, "a week is not enough")
        assertEquals(setOf(mom.id), child.share.verifiedGuardianIds())
    }

    private fun eighteenYearsAgo(at: Long) =
        Instant.ofEpochMilli(at).atZone(ZoneId.systemDefault()).toLocalDate().minusYears(18).toString()

    /** [days] days pass on [phone], one run of the maintenance a day, nothing delivered; returns the new wall time. */
    private fun daysAlone(phone: Phone, from: Long, days: Int): Long {
        var t = from
        repeat(days) {
            t = step(phone, t, day)
            run(phone, t)
        }
        return t
    }

    /** The child replaces its only guardian by a second identity; the guardian's phone shows the notice and says so. */
    private fun confirmedSuccession(child: Phone, mom: Phone, second: Phone, at: Long): String {
        link(child, mom, at)
        child.knows(second); second.knows(child)
        val s = child.family.startSuccession(mom.id, second.id, at + 100).getOrThrow()
        deliver(child, second, at + 101)
        assertNotNull(second.share.respondFamilyLink(s.newLinkId, true, at + 102))
        deliver(second, child, at + 103)
        assertTrue(exchange(child, mom, at + 104).any { it is Outcome.Applied })
        run(child, at + 105)
        assertEquals(0L, child.family.successions().single().delivery?.informedAtMs, "mom's phone confirmed: her week runs")
        return s.id
    }

    @Test
    fun `a refusal sent in time counts although the child kept its phone out of reach until the week was over`() {
        // Audit 10 (4): the guardian's phone confirmed the notice and she refused the next day. The child's phone
        // stayed on but out of her reach; the week ran out on it alone, the replacement completed, and her refusal
        // came back as out of date.
        val child = Phone("Kid", 1)
        val mom = Phone("Mom", 2)
        val second = Phone("Second phone", 3)
        val id = confirmedSuccession(child, mom, second, now)
        assertTrue(mom.family.vetoSuccession(child.id, id, now + day).isSuccess)

        var t = daysAlone(child, now + 200, 9)
        val waiting = child.family.successions().single()
        assertEquals(SuccessionStatus.WAITING, waiting.status, "the week is over, but nothing was heard from mom's phone since")
        assertEquals(0L, GuardianSuccessionPolicy.remainingMs(waiting))
        assertEquals(setOf(mom.id), child.share.verifiedGuardianIds())
        t = daysAlone(child, t, 12)
        assertEquals(SuccessionStatus.WAITING, child.family.successions().single().status, "three weeks out of reach")

        // The phone is reachable again: what mom's phone sent arrives, the refusal with it.
        assertTrue(exchange(mom, child, t + 1).any { it is Outcome.Applied })
        val ended = child.family.successions().single()
        assertEquals(SuccessionStatus.VETOED to mom.id, ended.status to ended.vetoedBy)
        run(child, step(child, t, day))
        assertEquals(setOf(mom.id), child.share.verifiedGuardianIds())
        assertTrue(mom.notices.none { it.first == FamilyNoticeKind.SUCCESSION_COMPLETED_UNEXPECTED })
    }

    @Test
    fun `a refusal whose answer got lost goes out again with the next repetition of the notice`() {
        val child = Phone("Kid", 1)
        val mom = Phone("Mom", 2)
        val second = Phone("Second phone", 3)
        val id = confirmedSuccession(child, mom, second, now)
        assertTrue(mom.family.vetoSuccession(child.id, id, now + 150).isSuccess)
        // The refusal is lost on the way (it left mom's queue and never arrived).
        mom.outbox.due(now + 151).filter { it.kind == Kinds.GUARDIAN_SUCCESSION_VETO }.forEach { item ->
            mom.db.outbox().find(item.eventId)?.let { mom.db.outbox().update(it.copy(state = DeliveryState.CANCELLED.name)) }
        }
        val t = daysAlone(child, now + 200, 1)
        assertTrue(exchange(child, mom, t + 1).any { it is Outcome.Applied }, "the repeated notice")
        assertTrue(exchange(mom, child, t + 2).any { it is Outcome.Applied }, "the refusal again")
        assertEquals(SuccessionStatus.VETOED, child.family.successions().single().status)
    }

    @Test
    fun `a guardian who confirmed and then vanished is replaced after four weeks of silence and told at the old address`() {
        val child = Phone("Kid", 1)
        val mom = Phone("Mom", 2)
        val second = Phone("Second phone", 3)
        confirmedSuccession(child, mom, second, now)
        // Mom's phone is gone for good after it confirmed. Nothing is heard from it again.
        var t = daysAlone(child, now + 200, 27)
        assertEquals(SuccessionStatus.WAITING, child.family.successions().single().status, "not before four weeks of silence")
        t = daysAlone(child, t, 2)
        assertEquals(SuccessionStatus.COMPLETED, child.family.successions().single().status)
        assertEquals(setOf(second.id), child.share.verifiedGuardianIds())

        // The replaced identity is told as well. Here the old phone turns up after all: it learns what happened.
        val farewell = child.outbox.due(t + 1).filter { it.recipient == mom.id && it.kind == Kinds.GUARDIAN_SUCCESSION_NOTICE }
        assertEquals(1, farewell.size, "the notice of the end goes to the replaced identity too")
        assertNull(child.db.contacts().get(mom.id))
        assertTrue(exchange(child, mom, t + 1).any { it is Outcome.Applied })
        val notice = mom.family.successionNotices().single()
        assertEquals(SuccessionStatus.COMPLETED to false, notice.succession.status to notice.unexpected)
        assertTrue(child.outbox.due(t + 2).none { it.recipient == mom.id }, "its ACK was taken although it is no contact any more")
    }

    @Test
    fun `a guardian whose phone answers after the week is replaced without the long wait`() {
        val child = Phone("Kid", 1)
        val mom = Phone("Mom", 2)
        val second = Phone("Second phone", 3)
        confirmedSuccession(child, mom, second, now)
        // Mom's phone is in use; she saw the notice and let the week pass (the new phone really is hers).
        var t = now + 200
        repeat(7) {
            t = step(child, t, day)
            run(child, t)
            exchange(child, mom, t + 1)
        }
        run(child, t + 2)
        assertEquals(SuccessionStatus.WAITING, child.family.successions().single().status, "the last call has just gone out")
        exchange(child, mom, t + 3)
        t = step(child, t, 2 * 3_600_000L)
        run(child, t)
        assertEquals(SuccessionStatus.COMPLETED, child.family.successions().single().status)
        exchange(child, mom, t + 1)
        assertEquals(false, mom.family.successionNotices().single().unexpected, "she had her week and did not refuse")
    }

    @Test
    fun `a guardian replaced over a refusal is told so`() {
        // The refusal never arrives (the child's phone stays out of reach of mom's phone for good), and after four
        // weeks of silence the replacement completes. Mom's phone gets the notice of the end by another way
        // (a mailbox the child's phone can reach): she is told that it happened although she refused.
        val child = Phone("Kid", 1)
        val mom = Phone("Mom", 2)
        val second = Phone("Second phone", 3)
        val id = confirmedSuccession(child, mom, second, now)
        assertTrue(mom.family.vetoSuccession(child.id, id, now + day).isSuccess)
        val t = daysAlone(child, now + 200, 29)
        assertEquals(SuccessionStatus.COMPLETED, child.family.successions().single().status)
        mom.notices.clear()
        assertTrue(deliver(child, mom, t + 1).any { it is Outcome.Applied })
        val notice = mom.family.successionNotices().single()
        assertTrue(notice.unexpected)
        assertEquals(listOf(FamilyNoticeKind.SUCCESSION_COMPLETED_UNEXPECTED to child.id), mom.notices)
        val told = FamilyNoticeRequests.guardianSide(mom.id, mom.family.successionNotices(), emptyList(), { "Kid" }, t + 2)
        assertEquals(listOf(RequestKind.GUARDIAN_SUCCESSION_UNEXPECTED to "Kid"), told.map { it.kind to it.from })
        // Her late refusal is not answered: on the child's phone she is no contact any more.
        assertTrue(deliver(mom, child, t + 3).all { it is Outcome.Rejected })
    }

    @Test
    fun `an objection sent in time counts although the child kept its phone out of reach until the period was over`() {
        // Audit 10 (27): the same hole in the end of minority by the birth date. Mom's phone confirmed the claim, she
        // objected, and the child's phone stayed on but out of reach for thirty days: it made itself an adult.
        val child = Phone("Kid", 1)
        val mom = Phone("Mom", 2)
        link(child, mom, now)
        child.settings.put(KEY_BIRTH_DATE, eighteenYearsAgo(now))
        run(child, now + 1)
        assertTrue(exchange(child, mom, now + 2).any { it is Outcome.Applied })
        run(child, now + 3)
        assertEquals(mapOf(mom.id to 0L), child.family.majority()?.heard)
        assertTrue(mom.family.objectToMajority(child.id, now + day).isSuccess)

        var t = daysAlone(child, now + 3, 31)
        assertEquals(AgeState.MINOR, child.share.ageState(), "the period is over, but nothing was heard from mom's phone since")
        t = daysAlone(child, t, 60)
        assertEquals(AgeState.MINOR, child.share.ageState(), "three months out of reach")

        assertTrue(exchange(mom, child, t + 1).any { it is Outcome.Applied })
        assertEquals(mom.id, child.family.majority()?.objectedBy)
        t = daysAlone(child, t, 200)
        assertEquals(AgeState.MINOR, child.share.ageState(), "an objection is final")
        assertNull(mom.family.majorityNotices().single().releasedAtMs)
    }

    @Test
    fun `the supervision ends by the birth date once the guardian's phone was heard from after the period`() {
        val child = Phone("Kid", 1)
        val mom = Phone("Mom", 2)
        link(child, mom, now)
        child.settings.put(KEY_BIRTH_DATE, eighteenYearsAgo(now))
        run(child, now + 1)
        exchange(child, mom, now + 2)
        run(child, now + 3)
        var t = now + 3
        repeat(30) {
            t = step(child, t, day)
            run(child, t)
            exchange(child, mom, t + 1)
        }
        run(child, t + 2)
        assertEquals(AgeState.MINOR, child.share.ageState(), "the last call has just gone out")
        exchange(child, mom, t + 3)
        t = step(child, t, 2 * 3_600_000L)
        run(child, t)
        assertEquals(AgeState.ADULT, child.share.ageState())
        exchange(child, mom, t + 1)
        assertEquals(false, mom.family.majorityNotices().single().unexpected)
    }

    @Test
    fun `a guardian who confirmed the claim and then vanished holds the end back for four periods only`() {
        val child = Phone("Kid", 1)
        val mom = Phone("Mom", 2)
        link(child, mom, now)
        child.settings.put(KEY_BIRTH_DATE, eighteenYearsAgo(now))
        run(child, now + 1)
        exchange(child, mom, now + 2)
        run(child, now + 3)
        var t = daysAlone(child, now + 3, 119)
        assertEquals(AgeState.MINOR, child.share.ageState())
        t = daysAlone(child, t, 2)
        assertEquals(AgeState.ADULT, child.share.ageState(), "four periods of silence")
        assertTrue(t > now)
    }

    @Test
    fun `a claim and a succession stored by the version before keep waiting and end by the new rule`() {
        val child = Phone("Kid", 1)
        val mom = Phone("Mom", 2)
        val second = Phone("Second phone", 3)
        confirmedSuccession(child, mom, second, now)
        child.settings.put(KEY_BIRTH_DATE, eighteenYearsAgo(now))
        run(child, now + 110)
        exchange(child, mom, now + 111)
        run(child, now + 112)
        // What the version before stored: who confirmed is not recorded anywhere.
        val json = Wire.json
        val s = child.family.successions().single()
        child.settings.put(
            FamilyContinuityService.KEY_SUCCESSIONS,
            json.encodeToString(ListSerializer(GuardianSuccession.serializer()), listOf(s.copy(delivery = s.delivery?.copy(watch = emptyMap())))),
        )
        val m = checkNotNull(child.family.majority())
        child.settings.put(FamilyContinuityService.KEY_MAJORITY, json.encodeToString(MajorityState.serializer(), m.copy(watch = emptyMap())))

        var t = daysAlone(child, now + 200, 31)
        assertEquals(SuccessionStatus.COMPLETED, child.family.successions().single().status, "four weeks, as for a phone that never confirmed")
        assertEquals(AgeState.MINOR, child.share.ageState(), "the claim waits to hear from a guardian's phone")
        assertTrue(checkNotNull(child.family.majority()).watch.isNotEmpty(), "the guardians are watched from the first run on")
        t = daysAlone(child, t, 1)
        assertEquals(AgeState.MINOR, child.share.ageState())
    }
}
