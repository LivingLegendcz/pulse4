package app.pulse4.android.di

import app.pulse4.android.ui.KEY_BIRTH_DATE
import app.pulse4.sharing.AgeState
import app.pulse4.sharing.SuccessionStatus
import app.pulse4.sync.DeliveryState
import app.pulse4.sync.Kinds
import app.pulse4.sync.Outcome
import java.time.Instant
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Tenth security audit, follow-up to findings 4 and 27: a guardian's refusal travels as fast as the notice it answers.
 *
 * After every message a phone takes, it looks whether its queue holds a message of one of the kinds in
 * [ServiceLocator.URGENT_GUARDIAN_KINDS] and, if so, exchanges at once instead of waiting for the next periodic
 * exchange ([ServiceLocator.hasUrgentQueued]). The refusal of a succession and the objection to the end of the
 * supervision were not among them. Both are queued by the handler of a received message: a guardian's phone that
 * refused sends the refusal again whenever the child's phone repeats its notice (the last time when the period is
 * over, and then the child's phone waits an hour at most), and the phone of a minor that was proposed as a guardian
 * declines by itself.
 */
internal class UrgentGuardianRefusalAudit10Test : IdentityWorld() {
    private val day = 24L * 3600 * 1000

    /** Both clocks of [phone] move [ms] ahead; returns the new wall time. */
    private fun step(phone: Phone, from: Long, ms: Long): Long {
        phone.realtimeMs += ms
        return from + ms
    }

    private fun run(phone: Phone, at: Long) = phone.family.maintenance(phone.id, at)

    /** [days] days pass on [phone], one run of the maintenance a day, nothing delivered; returns the new wall time. */
    private fun daysAlone(phone: Phone, from: Long, days: Int): Long {
        var t = from
        repeat(days) {
            t = step(phone, t, day)
            run(phone, t)
        }
        return t
    }

    private fun eighteenYearsAgo(at: Long) =
        Instant.ofEpochMilli(at).atZone(ZoneId.systemDefault()).toLocalDate().minusYears(18).toString()

    /** The kinds of the messages in [phone]'s queue that make it exchange at once after a message it took. */
    private fun leavesAtOnce(phone: Phone): List<String> =
        phone.db.outbox().heads().filter { it.state == DeliveryState.QUEUED.name }.map { it.kind }
            .filter { ServiceLocator.hasUrgentQueued(listOf(it)) }

    /** What [phone] queued of [kind] is lost on the way: it left the queue and never arrived. */
    private fun lose(phone: Phone, kind: String, at: Long) {
        val lost = phone.outbox.due(at).filter { it.kind == kind }
        assertTrue(lost.isNotEmpty(), "nothing of $kind was queued")
        lost.forEach { item ->
            phone.db.outbox().find(item.eventId)?.let { phone.db.outbox().update(it.copy(state = DeliveryState.CANCELLED.name)) }
        }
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
        return s.id
    }

    @Test
    fun `the refusal that a repeated notice asks for again leaves at once`() {
        val child = Phone("Kid", 1)
        val mom = Phone("Mom", 2)
        val second = Phone("Second phone", 3)
        val id = confirmedSuccession(child, mom, second, now)
        assertTrue(mom.family.vetoSuccession(child.id, id, now + 150).isSuccess)
        lose(mom, Kinds.GUARDIAN_SUCCESSION_VETO, now + 151)
        assertEquals(emptyList(), leavesAtOnce(mom), "nothing waits on mom's phone")

        // The child's phone still waits and repeats its notice. Mom's phone takes it and queues the refusal again:
        // this is the message that has to leave now, not with the next periodic exchange.
        val t = daysAlone(child, now + 200, 1)
        assertTrue(exchange(child, mom, t + 1).any { it is Outcome.Applied }, "the repeated notice")
        assertEquals(listOf(Kinds.GUARDIAN_SUCCESSION_VETO), leavesAtOnce(mom))

        assertTrue(exchange(mom, child, t + 2).any { it is Outcome.Applied }, "the refusal again")
        assertEquals(SuccessionStatus.VETOED, child.family.successions().single().status)
        assertEquals(emptyList(), leavesAtOnce(mom), "delivered: nothing is left that has to hurry")
    }

    @Test
    fun `the decline of a minor's phone that was proposed as a guardian leaves at once`() {
        val child = Phone("Kid", 1)
        val mom = Phone("Mom", 2)
        val friend = Phone("Friend", 3)
        link(child, mom, now)
        child.knows(friend); friend.knows(child)
        assertTrue(friend.share.declareAge(AgeState.MINOR, now))
        child.family.startSuccession(mom.id, friend.id, now + 100).getOrThrow()
        assertEquals(emptyList(), leavesAtOnce(friend))

        // The friend's phone declines by itself while it takes the notice; nobody taps anything that would send it.
        deliver(child, friend, now + 101)
        assertNotNull(friend.family.successionNotices().single().vetoedAtMs)
        assertTrue(Kinds.GUARDIAN_SUCCESSION_VETO in leavesAtOnce(friend), "the decline waits for the next periodic exchange")
    }

    @Test
    fun `the objection that a repeated claim asks for again leaves at once`() {
        val child = Phone("Kid", 1)
        val mom = Phone("Mom", 2)
        link(child, mom, now)
        child.settings.put(KEY_BIRTH_DATE, eighteenYearsAgo(now))
        run(child, now + 1)
        assertTrue(exchange(child, mom, now + 2).any { it is Outcome.Applied })
        run(child, now + 3)
        assertTrue(mom.family.objectToMajority(child.id, now + 4).isSuccess)
        lose(mom, Kinds.GUARDIAN_AGE_MAJORITY_OBJECTION, now + 5)
        assertEquals(emptyList(), leavesAtOnce(mom))

        // The child's phone repeats the claim; mom's phone answers the repetition with the objection again.
        val t = daysAlone(child, now + 3, 8)
        assertTrue(exchange(child, mom, t + 1).any { it is Outcome.Applied }, "the repeated claim")
        assertEquals(listOf(Kinds.GUARDIAN_AGE_MAJORITY_OBJECTION), leavesAtOnce(mom))

        assertTrue(exchange(mom, child, t + 2).any { it is Outcome.Applied }, "the objection again")
        assertEquals(mom.id, child.family.majority()?.objectedBy)
        assertEquals(AgeState.MINOR, child.share.ageState())
    }

    @Test
    fun `a notice that waits for a lost phone does not make the child's phone exchange after every message`() {
        // The other direction is left as it was, on purpose. The notice and the claim (also their last repetition
        // after the period) are queued by the share run, and the exchange of that run sends them at once. For a
        // guardian's phone that is lost they then wait in the queue for weeks: as a kind that has to hurry, they
        // would start an exchange after every message the child's phone takes for all that time.
        val child = Phone("Kid", 1)
        val mom = Phone("Mom", 2)
        link(child, mom, now)
        child.settings.put(KEY_BIRTH_DATE, eighteenYearsAgo(now))
        run(child, now + 1)
        daysAlone(child, now + 1, 8)
        val waiting = child.db.outbox().all().filter { it.state == DeliveryState.QUEUED.name }.map { it.kind }
        assertEquals(listOf(Kinds.GUARDIAN_AGE_MAJORITY), waiting, "the claim waits for mom's phone")
        assertEquals(emptyList(), leavesAtOnce(child))
    }
}
