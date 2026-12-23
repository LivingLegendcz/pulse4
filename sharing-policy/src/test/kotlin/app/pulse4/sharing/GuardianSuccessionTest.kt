package app.pulse4.sharing

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Review B-05 / G-01 / I-01 on the child's phone: a guardian who lost the phone is replaced by the new identity of
 * the same person (paired in person), after a veto period that the phone counts itself.
 */
class GuardianSuccessionTest {
    private val day = 24L * 3600 * 1000
    private val t0 = 1_800_000_000_000L

    private fun succession(
        old: String = Fx.GUARDIAN,
        new: String = "guardian-new-phone",
        newLinkId: String = "fl-new",
        realtime: Long = 1_000L,
    ) = GuardianSuccessionPolicy.start("s1", Fx.CHILD, old, "Mum", new, "Mum (new phone)", newLinkId, t0, realtime)

    /** Samples the clocks once per hour, both clocks moving together, for [days] days (from day [fromDay] on). */
    private fun waitDays(s: GuardianSuccession, days: Int, realtimeStart: Long = 1_000L, fromDay: Int = 0): GuardianSuccession {
        var cur = s
        for (h in fromDay * 24 + 1..(fromDay + days) * 24) cur = GuardianSuccessionPolicy.tick(cur, t0 + h * 3_600_000L, realtimeStart + h * 3_600_000L)
        return cur
    }

    /** A guardian's phone confirmed the notice right at the start. */
    private fun informed(s: GuardianSuccession) = GuardianSuccessionPolicy.noteInformed(s, Fx.GUARDIAN, 0L)

    /**
     * Audit 10 (4): after the veto period the phone looks at the receipts of the guardian who confirmed (nothing
     * new), then that guardian's phone answers the last call, and the settle time passes. [atMs]: the count so far.
     */
    private fun heardAgain(s: GuardianSuccession, atMs: Long, party: String = Fx.GUARDIAN): GuardianSuccession {
        val settle = HearingPolicy.settleMs(s.vetoWindowMs)
        val looked = GuardianSuccessionPolicy.sampleHearing(s) { 0L }
        val later = GuardianSuccessionPolicy.tick(looked, t0 + atMs + 1_000L, 1_000L + atMs + 1_000L)
        val answered = GuardianSuccessionPolicy.sampleHearing(later) { if (it == party) 1L else 0L }
        return GuardianSuccessionPolicy.tick(answered, t0 + atMs + 1_000L + settle, 1_000L + atMs + 1_000L + settle)
    }

    @Test
    fun `a veto period that ran out while the phone heard nothing from the guardian completes nothing`() {
        // Audit 10 (4): the guardian's phone confirmed the notice, then the child kept the phone on and out of reach.
        // The week ran out on the child's phone alone, and the refusal sent in time never arrived.
        val links = listOf(Fx.founderLink)
        val week = GuardianSuccessionPolicy.sampleHearing(waitDays(informed(succession()), 7)) { 0L }
        assertEquals(0L, GuardianSuccessionPolicy.remainingMs(week))
        assertFalse(GuardianSuccessionPolicy.canComplete(week, links, emptyList(), newLinkAccepted = true))
        assertEquals(21 * day, GuardianSuccessionPolicy.waitingToHearMs(week, setOf(Fx.GUARDIAN)), "silence has to last four periods")
        assertTrue(GuardianSuccessionPolicy.reminderDue(GuardianSuccessionPolicy.noteSent(week, Fx.GUARDIAN, "e1").let { it.copy(delivery = it.delivery!!.copy(remindedAtMs = 7 * day - 1)) }), "the last call")
        // What the phone took before the end of the period, or at an unknown moment around it, does not count.
        val around = GuardianSuccessionPolicy.sampleHearing(waitDays(informed(succession()), 7)) { 5L }
        assertFalse(GuardianSuccessionPolicy.canComplete(around, links, emptyList(), newLinkAccepted = true))
        // A guardian who confirmed and then vanished does not block for ever: four periods of silence.
        val silent = GuardianSuccessionPolicy.sampleHearing(waitDays(week, 20, fromDay = 7)) { 0L }
        assertFalse(GuardianSuccessionPolicy.canComplete(silent, links, emptyList(), newLinkAccepted = true))
        val longSilent = GuardianSuccessionPolicy.sampleHearing(waitDays(silent, 1, fromDay = 27)) { 0L }
        assertTrue(GuardianSuccessionPolicy.canComplete(longSilent, links, emptyList(), newLinkAccepted = true))
        // Heard from again after the period: a refusal had its chance to arrive, the replacement completes.
        assertTrue(GuardianSuccessionPolicy.canComplete(heardAgain(week, 7 * day), links, emptyList(), newLinkAccepted = true))
        // Receipts that were pruned lower the mark: a new baseline, not a sign of life.
        val pruned = HearingPolicy.sample(HearingWatch(mark = 9L, heardAtMs = 0L, sampledAfterPeriod = true), 8 * day, 3L, 7 * day)
        assertEquals(3L to null, pruned.mark to pruned.heardAfterPeriodAtMs)
    }

    @Test
    fun `a succession stored by an older version waits the long wait until a guardian is heard from`() {
        // Confirmed, but the record does not say by whom: nobody can be heard from "again".
        val links = listOf(Fx.founderLink)
        val old = waitDays(succession(), 7).let { it.copy(delivery = SuccessionDelivery(informedAtMs = 0L)) }
        val wire = Projector.json.encodeToString(GuardianSuccession.serializer(), old).replace(",\"watch\":{}", "")
        assertEquals(old, Projector.json.decodeFromString(GuardianSuccession.serializer(), wire))
        assertFalse(GuardianSuccessionPolicy.canComplete(old, links, emptyList(), newLinkAccepted = true))
        assertTrue(GuardianSuccessionPolicy.canComplete(waitDays(old, 21, fromDay = 7), links, emptyList(), newLinkAccepted = true))
        // The next confirmation names the guardian, and the ordinary rule applies from then on.
        val named = GuardianSuccessionPolicy.noteInformed(old, Fx.GUARDIAN, 0L)
        assertEquals(0L, named.delivery!!.informedAtMs, "the period still runs from the first confirmation")
        assertFalse(GuardianSuccessionPolicy.canComplete(named, links, emptyList(), newLinkAccepted = true))
        assertTrue(GuardianSuccessionPolicy.canComplete(heardAgain(named, 7 * day), links, emptyList(), newLinkAccepted = true))
    }

    @Test
    fun `a guardian's phone expects a completion only after its whole veto period and no refusal`() {
        val done = succession().copy(status = SuccessionStatus.COMPLETED)
        val week = GuardianSuccessionPolicy.VETO_WINDOW_MS
        fun expects(vetoed: Boolean, heldMs: Long?, self: String = Fx.GUARDIAN, author: String = Fx.CHILD) =
            GuardianSuccessionPolicy.guardianExpectsCompletion(done, author, self, vetoed, heldMs, week)
        assertTrue(expects(vetoed = false, heldMs = week))
        assertFalse(expects(vetoed = true, heldMs = week), "it completed over this phone's refusal")
        assertFalse(expects(vetoed = false, heldMs = day), "this phone had the notice for a day only")
        assertFalse(expects(vetoed = false, heldMs = null), "this phone never had the notice")
        assertFalse(expects(vetoed = false, heldMs = week, author = Fx.STRANGER))
        assertTrue(expects(vetoed = false, heldMs = null, self = "guardian-new-phone"), "the proposed identity only waited to be accepted")
        assertFalse(expects(vetoed = true, heldMs = null, self = "guardian-new-phone"))
    }

    @Test
    fun `the replaced guardian's phone ends its link only with the completion of a succession it saw waiting`() {
        // Tenth audit, follow-up: the phone of the replaced guardian kept showing its link after the child's phone had
        // completed the replacement. It ends there now, but a notice alone must never end a live supervision.
        val waiting = succession()
        val done = waiting.copy(status = SuccessionStatus.COMPLETED, finishedAtMs = t0 + 8 * day)
        // The link as the guardian's phone holds it: made and verified long before the succession started.
        val mine = Fx.link(id = "fl-mine").copy(createdAtMs = t0 - 100 * day, verifiedAtMs = t0 - 99 * day)
        val seenAt = t0 + 1_000L
        fun ended(
            notice: GuardianSuccession = done,
            known: GuardianSuccession? = waiting,
            since: Long? = seenAt,
            self: String = Fx.GUARDIAN,
            links: List<FamilyLink> = listOf(mine),
        ) = GuardianSuccessionPolicy.linksEndedForReplaced(notice, known, since, self, links)

        assertEquals(listOf(mine), ended())
        // A succession this phone never saw waiting, or one it already knows as over: nothing ends.
        assertEquals(emptyList(), ended(known = null, since = null))
        assertEquals(emptyList(), ended(since = null))
        assertEquals(emptyList(), ended(known = done))
        assertEquals(emptyList(), ended(known = waiting.copy(status = SuccessionStatus.VETOED)))
        // Not the same succession: another id, another child, another replaced guardian, another start.
        assertEquals(emptyList(), ended(known = waiting.copy(id = "s2")))
        assertEquals(emptyList(), ended(known = waiting.copy(childId = Fx.STRANGER)))
        assertEquals(emptyList(), ended(known = waiting.copy(oldGuardianId = Fx.GUARDIAN2)))
        assertEquals(emptyList(), ended(known = waiting.copy(startedAtMs = t0 - day)))
        // Only a completion, and only on the phone of the guardian it replaced.
        assertEquals(emptyList(), ended(notice = waiting.copy(reminder = 3)))
        assertEquals(emptyList(), ended(notice = done.copy(status = SuccessionStatus.CANCELLED)))
        assertEquals(emptyList(), ended(self = Fx.GUARDIAN2, links = listOf(mine.copy(parentId = Fx.GUARDIAN2))), "a co-guardian keeps its link")
        // Only this phone's verified link to that child.
        assertEquals(emptyList(), ended(links = listOf(mine.copy(childId = "another-child"))))
        assertEquals(emptyList(), ended(links = listOf(mine.copy(parentId = Fx.GUARDIAN2))))
        assertEquals(emptyList(), ended(links = listOf(mine.copy(status = FamilyLinkStatus.PENDING))))
        assertEquals(emptyList(), ended(links = listOf(mine.copy(status = FamilyLinkStatus.REVOKED))))
    }

    @Test
    fun `a completion that turns up late does not end a link the guardian got afterwards`() {
        // The phone took the waiting notice, the completion never arrived, and later the same phone became the child's
        // guardian again. The old completion, delivered late or sent again by somebody on the way, is not about that link.
        val waiting = succession()
        val done = waiting.copy(status = SuccessionStatus.COMPLETED, finishedAtMs = t0 + 8 * day)
        val seenAt = t0 + 1_000L
        val old = Fx.link(id = "fl-old").copy(createdAtMs = t0 - 100 * day, verifiedAtMs = t0 - 99 * day)
        val anew = Fx.link(id = "fl-anew").copy(createdAtMs = t0 + 40 * day, verifiedAtMs = t0 + 40 * day)
        fun ended(links: List<FamilyLink>, since: Long = seenAt) =
            GuardianSuccessionPolicy.linksEndedForReplaced(done, waiting, since, Fx.GUARDIAN, links)
        assertEquals(listOf(old), ended(listOf(old, anew)), "only the link the succession was about")
        assertEquals(emptyList(), ended(listOf(anew)))
        // Both notices sent again after the new link exists: the phone "first sees" the waiting one now. The start of
        // the succession, written by the child's phone, is still older than the link.
        assertEquals(emptyList(), ended(listOf(anew), since = t0 + 50 * day))
        // A link whose verification this phone stamped after it had the waiting notice is not the replaced one either.
        assertEquals(emptyList(), ended(listOf(old.copy(verifiedAtMs = seenAt + 1))))
        // A row from before the verification time was stored counts by its creation.
        assertEquals(listOf(old.copy(verifiedAtMs = null)), ended(listOf(old.copy(verifiedAtMs = null))))
    }

    @Test
    fun `a child gets its only guardian back after the guardian changed phones`() {
        // The ported review case: the old guardian identity is gone with the phone; the child pairs the new phone in
        // person and starts the succession; the new phone accepted the child's link request.
        val lost = Fx.link(id = "fl-old", parent = Fx.GUARDIAN)
        val newLink = Fx.link(id = "fl-new", parent = "guardian-new-phone", status = FamilyLinkStatus.PENDING, verifiedAtMs = 9L)
        val links = listOf(lost, newLink)
        assertEquals(
            SuccessionCheck.OK,
            GuardianSuccessionPolicy.canStart(AgeState.MINOR, Fx.CHILD, Fx.GUARDIAN, "guardian-new-phone", links, emptyList()),
        )
        val started = succession()
        assertFalse(GuardianSuccessionPolicy.canComplete(started, links, emptyList(), newLinkAccepted = true), "not before the veto period")
        // The lost phone never confirms the notice: silence alone takes four times the veto period.
        val week = waitDays(started, 7)
        assertFalse(GuardianSuccessionPolicy.canComplete(week, links, emptyList(), newLinkAccepted = true), "a week of silence is not enough")
        assertEquals(21 * day, GuardianSuccessionPolicy.remainingMs(week))
        val waited = waitDays(week, 21, fromDay = 7)
        assertTrue(GuardianSuccessionPolicy.canComplete(waited, links, emptyList(), newLinkAccepted = true))
        assertFalse(GuardianSuccessionPolicy.canComplete(waited, links, emptyList(), newLinkAccepted = false), "the new phone has to accept the link")

        val after = GuardianSuccessionPolicy.retireOld(waited, links)
        val verified = newLink.copy(status = FamilyLinkStatus.VERIFIED)
        assertEquals(ConsentCheck.OK, GuardianConsentPolicy.canVerifyGuardianLink(verified, Fx.CHILD, after, emptyList()))
        val final = after.map { if (it.id == verified.id) verified else it }
        assertEquals(setOf("guardian-new-phone"), GuardianConsentPolicy.verifiedGuardians(Fx.CHILD, final, emptyList()))
    }

    @Test
    fun `the old key or a co-guardian can veto and the proposed identity can decline, nobody else`() {
        val links = listOf(Fx.founderLink, Fx.secondLink)
        val s = succession()
        assertTrue(GuardianSuccessionPolicy.mayVeto(s, Fx.GUARDIAN, links), "the old phone is not lost after all")
        assertTrue(GuardianSuccessionPolicy.mayVeto(s, Fx.GUARDIAN2, links), "a co-guardian knows the new phone is not the parent's")
        assertTrue(GuardianSuccessionPolicy.mayVeto(s, "guardian-new-phone", links), "a stranger put up as the new guardian says no")
        assertFalse(GuardianSuccessionPolicy.mayVeto(s, Fx.STRANGER, links))
        assertFalse(GuardianSuccessionPolicy.mayVeto(s, Fx.CHILD, links))
        assertFalse(GuardianSuccessionPolicy.mayVeto(s.copy(status = SuccessionStatus.COMPLETED), Fx.GUARDIAN, links))
    }

    @Test
    fun `the veto period runs from the first confirmation of a guardian's phone`() {
        val links = listOf(Fx.founderLink, Fx.secondLink)
        assertEquals(setOf(Fx.GUARDIAN, Fx.GUARDIAN2), GuardianSuccessionPolicy.informers(succession(), links, listOf(Fx.addApproved)), "the new identity's own answer does not count")
        // Nobody confirmed for three days; then the co-guardian's phone shows the notice.
        val quiet = waitDays(succession(), 3)
        assertEquals(25 * day, GuardianSuccessionPolicy.remainingMs(quiet))
        val told = GuardianSuccessionPolicy.noteInformed(quiet, Fx.GUARDIAN2, 0L)
        assertEquals(3 * day, told.delivery!!.informedAtMs)
        assertEquals(7 * day, GuardianSuccessionPolicy.remainingMs(told), "the whole veto period from the confirmation")
        val records = listOf(Fx.addApproved)
        val sixDays = waitDays(told, 6, fromDay = 3)
        assertFalse(GuardianSuccessionPolicy.canComplete(sixDays, links, records, newLinkAccepted = true))
        // A later confirmation of another phone does not move the start.
        assertEquals(3 * day, GuardianSuccessionPolicy.noteInformed(sixDays, Fx.GUARDIAN, 0L).delivery!!.informedAtMs)
        // Audit 10 (4): the period is over, and the guardian who confirmed is heard from once more.
        val over = heardAgain(waitDays(sixDays, 1, fromDay = 9), 10 * day, Fx.GUARDIAN2)
        assertTrue(GuardianSuccessionPolicy.canComplete(over, links, records, newLinkAccepted = true))
    }

    @Test
    fun `a verified link without the guardians' approval does not start the veto period`() {
        // Audit 10 (33): guardian2 holds a VERIFIED link, but no guardian approved it (or the approval was refused
        // later): it is no guardian, and what its phone confirms says nothing about what the guardians know.
        val links = listOf(Fx.founderLink, Fx.secondLink)
        assertEquals(setOf(Fx.GUARDIAN), GuardianSuccessionPolicy.informers(succession(), links, emptyList()))
        val newer = Fx.guardianAdd(requestId = "a2", version = 2L)
        val refused = ConsentRecord(newer, ConsentStatus.REJECTED, Fx.decide(newer, ConsentVerdict.REJECTED))
        assertEquals(setOf(Fx.GUARDIAN), GuardianSuccessionPolicy.informers(succession(), links, listOf(Fx.addApproved, refused)))
        // The replaced guardian always counts, qualified or not; the proposed identity never does.
        assertEquals(
            setOf(Fx.GUARDIAN2),
            GuardianSuccessionPolicy.informers(succession(old = Fx.GUARDIAN2, new = Fx.GUARDIAN), links, emptyList()),
        )
        // Such a phone may still refuse: a refusal only keeps things as they are.
        assertTrue(GuardianSuccessionPolicy.mayVeto(succession(), Fx.GUARDIAN2, links))
    }

    @Test
    fun `a sign of life of the replaced phone starts the long wait again`() {
        val links = listOf(Fx.founderLink)
        // The guardian's phone runs an older version: it answers, but it cannot show the notice.
        val alive = GuardianSuccessionPolicy.noteOldAlive(waitDays(GuardianSuccessionPolicy.withReceiptMark(succession(), 41L), 20), receiptMark = 57L)
        assertEquals(20 * day, alive.delivery!!.oldAliveAtMs)
        assertEquals(57L, alive.delivery.oldReceiptMark)
        assertEquals(28 * day, GuardianSuccessionPolicy.remainingMs(alive), "a phone in use is not a lost phone")
        val later = waitDays(alive, 27, fromDay = 20)
        assertFalse(GuardianSuccessionPolicy.canComplete(later, links, emptyList(), newLinkAccepted = true))
        assertTrue(GuardianSuccessionPolicy.canComplete(waitDays(later, 1, fromDay = 47), links, emptyList(), newLinkAccepted = true))
    }

    @Test
    fun `the notice is repeated every day while the succession waits`() {
        val sent = GuardianSuccessionPolicy.noteSent(succession(), Fx.GUARDIAN, "e1")
        assertFalse(GuardianSuccessionPolicy.reminderDue(sent))
        assertFalse(GuardianSuccessionPolicy.reminderDue(sent.copy(elapsed = ElapsedTally(day - 1, t0, 0L))))
        val nextDay = waitDays(sent, 1)
        assertTrue(GuardianSuccessionPolicy.reminderDue(nextDay))
        val again = GuardianSuccessionPolicy.noteSent(nextDay.copy(reminder = 1), Fx.GUARDIAN, "e2")
        assertEquals(listOf("e1", "e2"), again.delivery!!.sent[Fx.GUARDIAN])
        assertFalse(GuardianSuccessionPolicy.reminderDue(again), "not again before another day passed")
        assertFalse(GuardianSuccessionPolicy.reminderDue(nextDay.copy(status = SuccessionStatus.VETOED)), "a finished succession is not repeated")
        // Only the last few ids per phone are kept.
        var many = sent
        for (i in 2..9) many = GuardianSuccessionPolicy.noteSent(many, Fx.GUARDIAN, "e$i")
        assertEquals(listOf("e6", "e7", "e8", "e9"), many.delivery!!.sent[Fx.GUARDIAN])
    }

    @Test
    fun `after a guardian refused, the same guardian cannot be put up for replacement for thirty days`() {
        val links = listOf(Fx.founderLink)
        val refused = GuardianSuccessionPolicy.ended(succession(), SuccessionStatus.VETOED, Fx.GUARDIAN, t0, 1_000L)
        fun check(past: GuardianSuccession = refused) =
            GuardianSuccessionPolicy.canStart(AgeState.MINOR, Fx.CHILD, Fx.GUARDIAN, "another-phone", links, listOf(past))
        fun after(ms: Long, from: GuardianSuccession = refused) = GuardianSuccessionPolicy.tick(from, t0 + ms, 1_000L + ms)
        assertEquals(SuccessionCheck.RECENTLY_REFUSED, check())
        assertEquals(SuccessionCheck.RECENTLY_REFUSED, check(after(day)))
        assertEquals(SuccessionCheck.RECENTLY_REFUSED, check(after(30 * day - 1)))
        assertEquals(SuccessionCheck.OK, check(after(30 * day)))
        // The proposed phone that only declined, or the child's own cancellation, starts no pause.
        val declined = GuardianSuccessionPolicy.ended(succession(), SuccessionStatus.VETOED, "guardian-new-phone", t0, 1_000L)
        assertEquals(SuccessionCheck.OK, check(declined))
        assertNull(declined.sinceRefusal)
        assertEquals(SuccessionCheck.OK, check(GuardianSuccessionPolicy.ended(succession(), SuccessionStatus.CANCELLED, null, t0, 1_000L)))
    }

    @Test
    fun `the pause after a refusal counts time the phone saw passing, not the date (ninth audit, 25)`() {
        val links = listOf(Fx.founderLink)
        val refused = GuardianSuccessionPolicy.ended(succession(), SuccessionStatus.VETOED, Fx.GUARDIAN, t0, 1_000L)
        fun check(past: GuardianSuccession) =
            GuardianSuccessionPolicy.canStart(AgeState.MINOR, Fx.CHILD, Fx.GUARDIAN, "another-phone", links, listOf(past))
        // The date set two months ahead a minute later: one minute passed.
        val jumped = GuardianSuccessionPolicy.tick(refused, t0 + 60 * day, 61_000L)
        assertEquals(SuccessionCheck.RECENTLY_REFUSED, check(jumped))
        assertEquals(60_000L, jumped.sinceRefusal!!.accumulatedMs)
        // Set back and forth, restarted: still only what both clocks agree on.
        val back = GuardianSuccessionPolicy.tick(jumped, t0 - 5 * day, 62_000L)
        assertEquals(SuccessionCheck.RECENTLY_REFUSED, check(back), "a clock set back does not end the pause")
        val rebooted = GuardianSuccessionPolicy.tick(back, t0 + 90 * day, 5_000L)
        assertEquals(SuccessionCheck.RECENTLY_REFUSED, check(rebooted))
        // A refusal stored by an older version has no count: it is recent, and the count starts at the next sample.
        val legacy = succession().copy(status = SuccessionStatus.VETOED, vetoedBy = Fx.GUARDIAN, finishedAtMs = t0 - 90 * day)
        assertEquals(SuccessionCheck.RECENTLY_REFUSED, check(legacy))
        val started = GuardianSuccessionPolicy.tick(legacy, t0, 1_000L)
        assertEquals(0L, started.sinceRefusal!!.accumulatedMs)
        assertEquals(SuccessionCheck.OK, check(GuardianSuccessionPolicy.tick(started, t0 + 30 * day, 1_000L + 30 * day)))
        // Once the pause is over the record is left alone.
        val over = GuardianSuccessionPolicy.tick(started, t0 + 30 * day, 1_000L + 30 * day)
        assertEquals(over, GuardianSuccessionPolicy.tick(over, t0 + 31 * day, 1_000L + 31 * day))
    }

    @Test
    fun `a shorter veto period passed for a manual test is the one the phone counts`() {
        val links = listOf(Fx.founderLink)
        assertEquals(GuardianSuccessionPolicy.VETO_WINDOW_MS, succession().vetoWindowMs, "the policy value by default")
        val short = GuardianSuccessionPolicy.start(
            "s2", Fx.CHILD, Fx.GUARDIAN, "Mum", "guardian-new-phone", "Mum (new phone)", "fl-new", t0, 1_000L,
            vetoWindowMs = 120_000L,
        )
        assertEquals(t0 + 120_000L, short.vetoUntilEstimateMs)
        val early = GuardianSuccessionPolicy.tick(informed(short), t0 + 60_000L, 61_000L)
        assertFalse(GuardianSuccessionPolicy.canComplete(early, links, emptyList(), newLinkAccepted = true))
        val done = GuardianSuccessionPolicy.tick(early, t0 + 120_000L, 121_000L)
        assertEquals(0L, GuardianSuccessionPolicy.remainingMs(done))
        assertTrue(GuardianSuccessionPolicy.canComplete(heardAgain(done, 120_000L), links, emptyList(), newLinkAccepted = true))
        // Without a confirmation the short period is multiplied as well.
        val silent = GuardianSuccessionPolicy.tick(short, t0 + 120_000L, 121_000L)
        assertEquals(360_000L, GuardianSuccessionPolicy.remainingMs(silent))
        assertFailsWith<IllegalArgumentException> {
            GuardianSuccessionPolicy.start("s3", Fx.CHILD, Fx.GUARDIAN, "", "n", "", "fl", t0, 0L, vetoWindowMs = 0L)
        }
    }

    @Test
    fun `moving the phone's clock ahead does not shorten the veto period`() {
        val s = succession(realtime = 5_000L)
        // The child moves the date a week ahead; only one minute really passed.
        val jumped = GuardianSuccessionPolicy.tick(s, t0 + 8 * day, 5_000L + 60_000L)
        assertEquals(60_000L, jumped.elapsed!!.accumulatedMs)
        assertFalse(GuardianSuccessionPolicy.canComplete(jumped, listOf(Fx.founderLink), emptyList(), newLinkAccepted = true))
    }

    @Test
    fun `a reboot counts only the time since boot`() {
        val t = ElapsedTallyPolicy.start(t0, 50_000_000L)
        // Rebooted (monotonic clock restarted at 0, now 10 minutes since boot) with the wall clock 5 days later.
        val after = ElapsedTallyPolicy.advance(t, t0 + 5 * day, 600_000L)
        assertEquals(600_000L, after.accumulatedMs, "how long the phone was off is unknown: no credit for it")
        // A clock set back never counts negative time.
        assertEquals(after.accumulatedMs, ElapsedTallyPolicy.advance(after, t0, 700_000L).accumulatedMs)
    }

    @Test
    fun `restarting the phone again and again with the clock moved ahead gains nothing`() {
        // The review's attack on the first version: every restart was worth an hour, so 168 restarts with the date
        // moved ahead made a week. Each restart here takes one minute of real time.
        var t = ElapsedTallyPolicy.start(t0, 1_000L)
        var s = succession().let(::informed)
        for (i in 1..200) {
            // Sampled one and two minutes after each restart, the date moved a day ahead every time.
            t = ElapsedTallyPolicy.advance(t, t0 + i * day, 60_000L)
            t = ElapsedTallyPolicy.advance(t, t0 + i * day + 60_000L, 120_000L)
            s = GuardianSuccessionPolicy.tick(s, t0 + i * day, 60_000L)
            s = GuardianSuccessionPolicy.tick(s, t0 + i * day + 60_000L, 120_000L)
        }
        assertTrue(t.accumulatedMs <= 200 * 120_000L, "never more than the time the phone was really on")
        assertFalse(GuardianSuccessionPolicy.canComplete(s, listOf(Fx.founderLink), emptyList(), newLinkAccepted = true))
    }

    @Test
    fun `a clock that was ahead for a moment does not stop the count`() {
        // The date was a month ahead for one sample (a wrong network time, or the child trying). Once it is right
        // again, real time counts as before; the first version waited until the real date caught up with the wrong one.
        val wrong = ElapsedTallyPolicy.advance(ElapsedTallyPolicy.start(t0, 1_000L), t0 + 30 * day, 61_000L)
        assertEquals(60_000L, wrong.accumulatedMs)
        val back = ElapsedTallyPolicy.advance(wrong, t0 + 120_000L, 121_000L)
        assertEquals(60_000L, back.accumulatedMs, "the sample at which the clock went back counts nothing")
        val hourLater = ElapsedTallyPolicy.advance(back, t0 + 120_000L + 3_600_000L, 121_000L + 3_600_000L)
        assertEquals(60_000L + 3_600_000L, hourLater.accumulatedMs)
    }

    @Test
    fun `a count carried to another phone gains nothing from that phone's clocks`() {
        // The identity moved with a backup after one day of waiting. The second phone has been on for 40 days and its
        // clock is 40 days ahead: taken as they are, the two clocks agree on 40 days that this count never saw.
        val onFirst = ElapsedTallyPolicy.advance(ElapsedTallyPolicy.start(t0, 1_000L), t0 + day, 1_000L + day)
        assertEquals(day, onFirst.accumulatedMs)

        val moved = ElapsedTallyPolicy.movedToAnotherPhone(onFirst)
        val firstSample = ElapsedTallyPolicy.advance(moved, t0 + 41 * day, 40 * day)
        assertEquals(day, firstSample.accumulatedMs, "the first sample on the new phone adds nothing")
        // From there the count goes on as on any phone.
        assertEquals(day + 3_600_000L, ElapsedTallyPolicy.advance(firstSample, t0 + 41 * day + 3_600_000L, 40 * day + 3_600_000L).accumulatedMs)
        // Without the move the same clocks were worth the whole difference.
        assertEquals(40 * day - 1_000L, ElapsedTallyPolicy.advance(onFirst, t0 + 41 * day, 40 * day).accumulatedMs)
    }

    @Test
    fun `phones replaced through succession do not exhaust the guardian cap`() {
        // The ported review case: both parents replaced their phones once. With the succession the old links are
        // retired instead of staying VERIFIED for ever.
        val oldMom = Fx.link(id = "m0", parent = "mom-old", verifiedAtMs = 2L)
        val oldDad = Fx.link(id = "d0", parent = "dad-old", verifiedAtMs = 3L)
        val mom1 = Fx.link(id = "m1", parent = "mom-1", verifiedAtMs = 4L)
        val dad1 = Fx.link(id = "d1", parent = "dad-1", verifiedAtMs = 5L)
        fun add(newGuardian: String, existing: Set<String>, approver: String, n: Int): ConsentRecord {
            val req = Fx.guardianAdd(newGuardian = newGuardian, existing = existing, requestId = "a$n", nonce = Fx.nonce(n))
            return Fx.approved(req, Fx.decide(req, guardianId = approver))
        }
        val adds = listOf(
            add("dad-old", setOf("mom-old"), "mom-old", 10),
            add("mom-1", setOf("mom-old", "dad-old"), "dad-old", 11),
            add("dad-1", setOf("mom-old", "dad-old", "mom-1"), "mom-1", 12),
        )
        var links = listOf(oldMom, oldDad, mom1, dad1)
        assertEquals(4, GuardianConsentPolicy.verifiedGuardians(Fx.CHILD, links, adds).size)
        assertEquals(0, GuardianSuccessionPolicy.slotsLeft(Fx.CHILD, links, adds, emptyList()))

        val momSucceeded = waitDays(succession(old = "mom-old", new = "mom-1", newLinkId = "m1"), 7)
        // While mom's succession waits, the slot of the replaced identity is not counted against her successor.
        assertEquals(1, GuardianSuccessionPolicy.slotsLeft(Fx.CHILD, links, adds, listOf(momSucceeded)))
        links = GuardianSuccessionPolicy.retireOld(momSucceeded, links)
        val dadSucceeded = waitDays(succession(old = "dad-old", new = "dad-1", newLinkId = "d1"), 7)
        links = GuardianSuccessionPolicy.retireOld(dadSucceeded, links)
        assertEquals(setOf("mom-1", "dad-1"), GuardianConsentPolicy.verifiedGuardians(Fx.CHILD, links, adds))

        // Mum replaces her phone a second time: the cap does not block, the ordinary approval of dad is needed.
        val mom2 = Fx.link(id = "m2", parent = "mom-2", verifiedAtMs = 6L)
        assertEquals(ConsentCheck.GUARDIAN_ADD_MISSING, GuardianConsentPolicy.canVerifyGuardianLink(mom2, Fx.CHILD, links + mom2, adds))
    }

    @Test
    fun `only a guardian can be replaced and never by a guardian removed before`() {
        val removed = Fx.link(id = "gone", parent = "removed-guardian", status = FamilyLinkStatus.REVOKED, verifiedAtMs = 1L)
        val links = listOf(Fx.founderLink, Fx.secondLink, removed)
        fun check(old: String, new: String, age: AgeState = AgeState.MINOR, waiting: List<GuardianSuccession> = emptyList()) =
            GuardianSuccessionPolicy.canStart(age, Fx.CHILD, old, new, links, waiting)
        assertEquals(SuccessionCheck.NOT_A_GUARDIAN, check(Fx.STRANGER, "x"))
        assertEquals(SuccessionCheck.OK, check(Fx.GUARDIAN, Fx.GUARDIAN2), "a dead identity can be retired into a guardian added earlier")
        assertEquals(SuccessionCheck.INVALID_SUCCESSOR, check(Fx.GUARDIAN, Fx.CHILD))
        assertEquals(SuccessionCheck.INVALID_SUCCESSOR, check(Fx.GUARDIAN, Fx.GUARDIAN))
        assertEquals(SuccessionCheck.PREVIOUSLY_REMOVED, check(Fx.GUARDIAN, "removed-guardian"), "the ordinary path decides about a removed guardian")
        assertEquals(SuccessionCheck.NOT_A_GUARDIAN, check("removed-guardian", "x"))
        assertEquals(SuccessionCheck.NOT_A_MINOR, check(Fx.GUARDIAN, "x", AgeState.ADULT))
        assertEquals(SuccessionCheck.ALREADY_WAITING, check(Fx.GUARDIAN, "y", waiting = listOf(succession())))
        assertEquals(SuccessionCheck.OK, check(Fx.GUARDIAN, "y"))
    }

    @Test
    fun `a minor with a single guardian is asked to add a second one until it snoozes or dismisses the hint`() {
        fun show(links: List<FamilyLink>, records: List<ConsentRecord> = emptyList(), dismissed: Boolean = false, snooze: Long? = null) =
            SecondGuardianPrompt.shouldShow(AgeState.MINOR, Fx.CHILD, links, records, dismissed, snooze, t0)
        assertTrue(show(listOf(Fx.founderLink)))
        assertFalse(show(listOf(Fx.founderLink, Fx.secondLink), listOf(Fx.addApproved)))
        assertFalse(show(listOf(Fx.founderLink), dismissed = true))
        assertFalse(show(listOf(Fx.founderLink), snooze = t0 + day))
        assertTrue(show(listOf(Fx.founderLink), snooze = t0 - 1))
        assertFalse(SecondGuardianPrompt.shouldShow(AgeState.ADULT, Fx.CHILD, listOf(Fx.founderLink), emptyList(), false, null, t0))
    }
}
