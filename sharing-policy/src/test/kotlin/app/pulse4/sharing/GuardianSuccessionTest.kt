package app.pulse4.sharing

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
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

    /** Samples the clocks once per hour, both clocks moving together, for [days] days. */
    private fun waitDays(s: GuardianSuccession, days: Int, realtimeStart: Long = 1_000L): GuardianSuccession {
        var cur = s
        val hours = days * 24
        for (h in 1..hours) cur = GuardianSuccessionPolicy.tick(cur, t0 + h * 3_600_000L, realtimeStart + h * 3_600_000L)
        return cur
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
        assertFalse(GuardianSuccessionPolicy.canComplete(started, links, newLinkAccepted = true), "not before the veto period")
        val waited = waitDays(started, 7)
        assertTrue(GuardianSuccessionPolicy.canComplete(waited, links, newLinkAccepted = true))
        assertFalse(GuardianSuccessionPolicy.canComplete(waited, links, newLinkAccepted = false), "the new phone has to accept the link")

        val after = GuardianSuccessionPolicy.retireOld(waited, links)
        val verified = newLink.copy(status = FamilyLinkStatus.VERIFIED)
        assertEquals(ConsentCheck.OK, GuardianConsentPolicy.canVerifyGuardianLink(verified, Fx.CHILD, after, emptyList()))
        val final = after.map { if (it.id == verified.id) verified else it }
        assertEquals(setOf("guardian-new-phone"), GuardianConsentPolicy.verifiedGuardians(Fx.CHILD, final, emptyList()))
    }

    @Test
    fun `the old key or a co-guardian can veto, the child and the new identity cannot`() {
        val links = listOf(Fx.founderLink, Fx.secondLink)
        val s = succession()
        assertTrue(GuardianSuccessionPolicy.mayVeto(s, Fx.GUARDIAN, links), "the old phone is not lost after all")
        assertTrue(GuardianSuccessionPolicy.mayVeto(s, Fx.GUARDIAN2, links), "a co-guardian knows the new phone is not the parent's")
        assertFalse(GuardianSuccessionPolicy.mayVeto(s, "guardian-new-phone", links))
        assertFalse(GuardianSuccessionPolicy.mayVeto(s, Fx.STRANGER, links))
        assertFalse(GuardianSuccessionPolicy.mayVeto(s.copy(status = SuccessionStatus.COMPLETED), Fx.GUARDIAN, links))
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
        val early = GuardianSuccessionPolicy.tick(short, t0 + 60_000L, 61_000L)
        assertFalse(GuardianSuccessionPolicy.canComplete(early, links, newLinkAccepted = true))
        val done = GuardianSuccessionPolicy.tick(early, t0 + 120_000L, 121_000L)
        assertEquals(0L, GuardianSuccessionPolicy.remainingMs(done))
        assertTrue(GuardianSuccessionPolicy.canComplete(done, links, newLinkAccepted = true))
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
        assertFalse(GuardianSuccessionPolicy.canComplete(jumped, listOf(Fx.founderLink), newLinkAccepted = true))
    }

    @Test
    fun `a reboot counts the time since boot plus at most an hour`() {
        val t = ElapsedTallyPolicy.start(t0, 50_000_000L)
        // Rebooted (monotonic clock restarted at 0, now 10 minutes since boot) with the wall clock 5 days later.
        val after = ElapsedTallyPolicy.advance(t, t0 + 5 * day, 600_000L)
        assertEquals(600_000L + ElapsedTallyPolicy.REBOOT_GAP_CREDIT_MS, after.accumulatedMs)
        // A clock set back never counts negative time.
        assertEquals(after.accumulatedMs, ElapsedTallyPolicy.advance(after, t0, 700_000L).accumulatedMs)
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
