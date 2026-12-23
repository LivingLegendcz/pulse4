package app.pulse4.sharing

import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Review B-05: nothing used to end minority; the birth date entered on the phone now does, unless a guardian objects. */
class MinorityEndTest {
    private val birth = LocalDate.of(2008, 3, 15)
    private val birthday18 = LocalDate.of(2026, 3, 15)
    private val t0 = 1_800_000_000_000L
    private val day = 24L * 3600 * 1000
    private val guardians = setOf(Fx.GUARDIAN)

    private fun claimed(realtime: Long = 0L) = MinorityEndPolicy.claim(Fx.CHILD, birth, birthday18, t0, realtime)

    private fun waited(state: MajorityState, days: Int, fromDay: Int = 0): MajorityState {
        var s = state
        for (h in fromDay * 24 + 1..(fromDay + days) * 24) s = MinorityEndPolicy.tick(s, t0 + h * 3_600_000L, h * 3_600_000L)
        return s
    }

    @Test
    fun `majority is announced from the eighteenth birthday on and only once`() {
        assertFalse(MinorityEndPolicy.canClaim(AgeState.MINOR, birth, birthday18.minusDays(1), null))
        assertTrue(MinorityEndPolicy.canClaim(AgeState.MINOR, birth, birthday18, null))
        assertFalse(MinorityEndPolicy.canClaim(AgeState.MINOR, null, birthday18, null), "no birth date, no claim")
        assertFalse(MinorityEndPolicy.canClaim(AgeState.ADULT, birth, birthday18, null))
        assertFalse(MinorityEndPolicy.canClaim(AgeState.MINOR, birth, birthday18, claimed()))
        assertTrue(MinorityEndPolicy.canClaim(AgeState.MINOR, birth, birthday18, null, AgeSource.DECLARED))
        assertFalse(
            MinorityEndPolicy.canClaim(AgeState.MINOR, birth, birthday18, null, AgeSource.LINK_ACCEPTED),
            "an adult who accepted a guardian link chose the supervision",
        )
        assertEquals(LocalDate.of(2026, 3, 15), MinorityEndPolicy.majorityDate(birth))
    }

    @Test
    fun `the claim sent to the guardians carries no date`() {
        val wire = Projector.json.encodeToString(MajorityClaim.serializer(), claimed().claim)
        assertFalse("2008" in wire || "03-15" in wire, wire)
        assertFailsWith<IllegalArgumentException> { MinorityEndPolicy.claim(Fx.CHILD, birth, birthday18.minusDays(1), t0, 0L) }
    }

    /** The guardian's phone confirmed the claim at the phone's count [atMs]. */
    private fun heard(state: MajorityState, guardian: String = Fx.GUARDIAN, atMs: Long? = null): MajorityState =
        if (atMs == null) MinorityEndPolicy.noteHeard(state, guardian, 0L) else state.copy(heard = state.heard + (guardian to atMs))

    /**
     * Audit 10 (27): after the period the phone looks at the guardians' receipts (nothing new), then every guardian's
     * phone answers the last call, and the settle time passes. [atMs] is the phone's count so far.
     */
    private fun heardAgain(state: MajorityState, atMs: Long): MajorityState {
        val settle = HearingPolicy.settleMs(state.claim.objectionWindowMs)
        val looked = MinorityEndPolicy.sampleHearing(state) { 0L }
        val answered = MinorityEndPolicy.sampleHearing(MinorityEndPolicy.tick(looked, t0 + atMs + 1_000L, atMs + 1_000L)) { 1L }
        return MinorityEndPolicy.tick(answered, t0 + atMs + 1_000L + settle, atMs + 1_000L + settle)
    }

    @Test
    fun `a period that ran out while the phone heard nothing from the guardian ends nothing`() {
        // Audit 10 (27): the guardian's phone confirmed the claim, then the child kept the phone on and out of reach.
        // The thirty days ran out on the child's phone alone, and an objection sent in time never arrived.
        val month = MinorityEndPolicy.sampleHearing(waited(heard(claimed()), 30)) { 0L }
        assertEquals(0L, MinorityEndPolicy.remainingMs(month, guardians))
        assertFalse(MinorityEndPolicy.canSelfRelease(month, AgeState.MINOR, birth, birthday18.plusDays(30), guardians))
        assertEquals(90 * day, MinorityEndPolicy.waitingToHearMs(month, guardians), "silence has to last four periods")
        assertTrue(MinorityEndPolicy.reminderDue(month), "the last call goes out when the period ends")
        // What arrived before the end of the period says nothing about what came after it.
        val early = MinorityEndPolicy.sampleHearing(waited(heard(claimed()), 29)) { 7L }
        val earlyMonth = MinorityEndPolicy.sampleHearing(waited(early, 1, fromDay = 29)) { 7L }
        assertFalse(MinorityEndPolicy.canSelfRelease(earlyMonth, AgeState.MINOR, birth, birthday18.plusDays(30), guardians))
        // A guardian who confirmed and then vanished does not hold the end back for ever.
        val silent = MinorityEndPolicy.sampleHearing(waited(month, 89, fromDay = 30)) { 0L }
        assertFalse(MinorityEndPolicy.canSelfRelease(silent, AgeState.MINOR, birth, birthday18.plusDays(119), guardians))
        val longSilent = MinorityEndPolicy.sampleHearing(waited(month, 90, fromDay = 30)) { 0L }
        assertTrue(MinorityEndPolicy.canSelfRelease(longSilent, AgeState.MINOR, birth, birthday18.plusDays(120), guardians))
        // Heard from again after the period: whatever the guardian sent had its chance, the supervision ends.
        assertTrue(MinorityEndPolicy.canSelfRelease(heardAgain(month, 30 * day), AgeState.MINOR, birth, birthday18.plusDays(30), guardians))
    }

    @Test
    fun `a claim stored by an older version is watched from the first look on`() {
        // The record has no watch yet: the guardian counts as heard from when the new version first looks.
        val old = waited(heard(claimed(), atMs = 0L), 40)
        assertTrue(old.watch.isEmpty())
        assertFalse(MinorityEndPolicy.canSelfRelease(old, AgeState.MINOR, birth, birthday18.plusDays(40), guardians))
        assertTrue(MinorityEndPolicy.canSelfRelease(heardAgain(old, 40 * day), AgeState.MINOR, birth, birthday18.plusDays(40), guardians))
        val wire = Projector.json.encodeToString(MajorityState.serializer(), old)
        assertEquals(old, Projector.json.decodeFromString(MajorityState.serializer(), wire.replace(",\"watch\":{}", "")))
    }

    @Test
    fun `the supervision ends by birth date only after the objection period the phone counted itself`() {
        val s = heard(claimed())
        assertFalse(MinorityEndPolicy.canSelfRelease(s, AgeState.MINOR, birth, birthday18, guardians))
        // The date moved a month ahead does not count.
        val jumped = MinorityEndPolicy.tick(s, t0 + 31 * day, 60_000L)
        assertFalse(MinorityEndPolicy.canSelfRelease(jumped, AgeState.MINOR, birth, birthday18.plusDays(31), guardians))
        val month = heardAgain(waited(s, 30), 30 * day)
        assertTrue(MinorityEndPolicy.canSelfRelease(month, AgeState.MINOR, birth, birthday18.plusDays(30), guardians))
        assertEquals(AgeSource.BIRTH_DATE_MAJORITY, MinorityEndPolicy.releasedRecord(t0).source)
        assertEquals(AgeState.ADULT, MinorityEndPolicy.releasedRecord(t0).state)
    }

    @Test
    fun `silence of a guardian whose phone never confirmed the claim ends nothing`() {
        // The review's hole in the first version: thirty days after the claim the supervision ended, although the
        // claim never left the phone (no connection) or the guardian's app was too old to show it.
        val never = waited(claimed(), 365)
        assertEquals(null, MinorityEndPolicy.remainingMs(never, guardians), "no countdown while the guardian's phone has not confirmed")
        assertEquals(guardians, MinorityEndPolicy.waitingFor(never, guardians))
        assertFalse(MinorityEndPolicy.canSelfRelease(never, AgeState.MINOR, birth, birthday18.plusDays(365), guardians))
    }

    @Test
    fun `every guardian gets the whole period from the moment its phone had the claim`() {
        val two = setOf(Fx.GUARDIAN, Fx.GUARDIAN2)
        // Mum's phone confirmed at once, dad's after twenty days.
        val twenty = heard(waited(heard(claimed()), 20), Fx.GUARDIAN2)
        assertEquals(mapOf(Fx.GUARDIAN to 0L, Fx.GUARDIAN2 to 20 * day), twenty.heard)
        assertEquals(30 * day, MinorityEndPolicy.remainingMs(twenty, two))
        var s = twenty
        for (h in 20 * 24 + 1..49 * 24) s = MinorityEndPolicy.tick(s, t0 + h * 3_600_000L, h * 3_600_000L)
        assertFalse(MinorityEndPolicy.canSelfRelease(s, AgeState.MINOR, birth, birthday18.plusDays(49), two), "dad has had 29 days only")
        for (h in 49 * 24 + 1..50 * 24) s = MinorityEndPolicy.tick(s, t0 + h * 3_600_000L, h * 3_600_000L)
        assertTrue(MinorityEndPolicy.canSelfRelease(heardAgain(s, 50 * day), AgeState.MINOR, birth, birthday18.plusDays(50), two))
        // A guardian who joined in the meantime has not heard anything: the period waits for that phone too.
        assertEquals(null, MinorityEndPolicy.remainingMs(s, two + "late-guardian"))
        // The first confirmation of a phone stays; a later one does not give the child a fresh start to wait out again.
        assertEquals(0L, MinorityEndPolicy.noteHeard(s, Fx.GUARDIAN, 9L).heard[Fx.GUARDIAN])
    }

    @Test
    fun `the claim is repeated every week and the last ids per guardian are kept`() {
        val sent = MinorityEndPolicy.noteSent(claimed(), Fx.GUARDIAN, "e1")
        assertEquals(listOf("e1"), sent.sent[Fx.GUARDIAN])
        assertFalse(MinorityEndPolicy.reminderDue(waited(sent, 6)))
        val week = waited(sent, 7)
        assertTrue(MinorityEndPolicy.reminderDue(week))
        val again = MinorityEndPolicy.noteSent(week, Fx.GUARDIAN, "e2")
        assertEquals(listOf("e1", "e2"), again.sent[Fx.GUARDIAN])
        assertFalse(MinorityEndPolicy.reminderDue(again))
        assertFalse(MinorityEndPolicy.reminderDue(week.copy(objectedBy = Fx.GUARDIAN)), "an objected claim is not repeated")
        // A short period of a manual test is repeated four times within it.
        val short = MinorityEndPolicy.claim(Fx.CHILD, birth, birthday18, t0, 0L, objectionWindowMs = 240_000L)
        assertTrue(MinorityEndPolicy.reminderDue(MinorityEndPolicy.tick(short, t0 + 60_000L, 60_000L)))
        var many = sent
        for (i in 2..9) many = MinorityEndPolicy.noteSent(many, Fx.GUARDIAN, "e$i")
        assertEquals(listOf("e6", "e7", "e8", "e9"), many.sent[Fx.GUARDIAN])
    }

    @Test
    fun `a claim made with the clock moved ahead is taken back`() {
        val s = heard(claimed())
        // The clock is right again: by today's date the user is not eighteen.
        assertTrue(MinorityEndPolicy.mustWithdraw(s, birth, birthday18.minusDays(40), t0 - 40 * day))
        // Of age by the date, but the claim is dated more than a day in the phone's future.
        assertTrue(MinorityEndPolicy.mustWithdraw(s, birth, birthday18, t0 - 2 * day))
        assertFalse(MinorityEndPolicy.mustWithdraw(s, birth, birthday18, t0 - day / 2), "clocks are never exact")
        assertFalse(MinorityEndPolicy.mustWithdraw(s, birth, birthday18.plusDays(3), t0 + 3 * day))
        assertTrue(MinorityEndPolicy.mustWithdraw(s, null, birthday18, t0), "no date, no claim")
        // An objection is never thrown away with the claim.
        assertFalse(MinorityEndPolicy.mustWithdraw(s.copy(objectedBy = Fx.GUARDIAN), birth, birthday18.minusDays(40), t0 - 40 * day))
    }

    @Test
    fun `a shorter objection period passed for a manual test is the one the phone counts`() {
        assertEquals(MinorityEndPolicy.OBJECTION_WINDOW_MS, claimed().claim.objectionWindowMs, "the policy value by default")
        val short = heard(MinorityEndPolicy.claim(Fx.CHILD, birth, birthday18, t0, 0L, objectionWindowMs = 180_000L))
        assertEquals(180_000L, short.claim.objectionWindowMs, "the guardians see the period that applies")
        val early = MinorityEndPolicy.tick(short, t0 + 120_000L, 120_000L)
        assertFalse(MinorityEndPolicy.canSelfRelease(early, AgeState.MINOR, birth, birthday18, guardians))
        val done = MinorityEndPolicy.tick(early, t0 + 180_000L, 180_000L)
        assertTrue(MinorityEndPolicy.canSelfRelease(heardAgain(done, 180_000L), AgeState.MINOR, birth, birthday18, guardians))
        assertFailsWith<IllegalArgumentException> { MinorityEndPolicy.claim(Fx.CHILD, birth, birthday18, t0, 0L, objectionWindowMs = -1L) }
    }

    @Test
    fun `an objection of a guardian keeps the supervision, one of anybody else is ignored`() {
        val s = heard(claimed())
        val objection = MajorityObjection(childId = Fx.CHILD, claimedAtMs = t0, objectedAtMs = t0 + day)
        assertTrue(MinorityEndPolicy.mayObject(s, objection, Fx.GUARDIAN, guardians))
        assertFalse(MinorityEndPolicy.mayObject(s, objection, Fx.STRANGER, guardians))
        assertFalse(MinorityEndPolicy.mayObject(s, objection.copy(claimedAtMs = t0 - 1), Fx.GUARDIAN, guardians), "an old claim")
        val objected = waited(s, 30).copy(objectedBy = Fx.GUARDIAN)
        assertFalse(MinorityEndPolicy.canSelfRelease(objected, AgeState.MINOR, birth, birthday18.plusDays(30), guardians))
        assertFalse(MinorityEndPolicy.canSelfRelease(waited(objected, 300), AgeState.MINOR, birth, birthday18.plusDays(330), guardians), "an objection is final")
    }

    @Test
    fun `with no guardian and no supervision ever the birth date alone ends minority`() {
        assertTrue(MinorityEndPolicy.canSelfRelease(null, AgeState.MINOR, birth, birthday18, emptySet(), AgeSource.DECLARED, everSupervised = false))
        assertFalse(MinorityEndPolicy.canSelfRelease(null, AgeState.MINOR, birth, birthday18.minusDays(1), emptySet(), AgeSource.DECLARED, everSupervised = false))
    }

    @Test
    fun `a minor whose guardians all left waits the period, and the safe default is supervised`() {
        // Supervised before: the date was beyond the child's reach only while the link stood, so the moment the last
        // guardian is gone must not be the moment a changed clock ends minority.
        assertFalse(MinorityEndPolicy.canSelfRelease(null, AgeState.MINOR, birth, birthday18, emptySet(), AgeSource.DECLARED, everSupervised = true))
        assertFalse(MinorityEndPolicy.canSelfRelease(null, AgeState.MINOR, birth, birthday18, emptySet()), "default: supervised")
        val s = claimed()
        assertEquals(30 * day, MinorityEndPolicy.remainingMs(s, emptySet()))
        assertFalse(MinorityEndPolicy.canSelfRelease(waited(s, 29), AgeState.MINOR, birth, birthday18.plusDays(29), emptySet()))
        assertTrue(MinorityEndPolicy.canSelfRelease(waited(s, 30), AgeState.MINOR, birth, birthday18.plusDays(30), emptySet()))
    }

    @Test
    fun `an adult who accepted a guardian link is never released by a date`() {
        val s = waited(heard(claimed()), 30)
        assertFalse(MinorityEndPolicy.canSelfRelease(s, AgeState.MINOR, birth, birthday18.plusDays(30), guardians, AgeSource.LINK_ACCEPTED))
        // The first version let such a phone go at once when it had no guardian left and an old date stored.
        assertFalse(MinorityEndPolicy.canSelfRelease(null, AgeState.MINOR, birth, birthday18, emptySet(), AgeSource.LINK_ACCEPTED, everSupervised = false))
    }

    @Test
    fun `a guardian's phone takes a claim only from the child and not from its own future`() {
        val claim = claimed().claim
        assertTrue(MinorityEndPolicy.guardianAcceptsClaim(claim, Fx.CHILD, t0))
        assertTrue(MinorityEndPolicy.guardianAcceptsClaim(claim, Fx.CHILD, t0 - day / 2), "clocks are never exact")
        assertFalse(MinorityEndPolicy.guardianAcceptsClaim(claim, Fx.CHILD, t0 - 2 * day), "made with the child's clock ahead")
        assertFalse(MinorityEndPolicy.guardianAcceptsClaim(claim, Fx.STRANGER, t0))
        assertFalse(MinorityEndPolicy.guardianAcceptsClaim(claim.copy(status = MajorityStatus.RELEASED), Fx.CHILD, t0))
    }

    @Test
    fun `a guardian's phone expects the child's release only after it held the claim for the period and did not object`() {
        val released = claimed().claim.copy(status = MajorityStatus.RELEASED)
        val window = MinorityEndPolicy.OBJECTION_WINDOW_MS
        assertTrue(MinorityEndPolicy.guardianExpectsRelease(released, Fx.CHILD, objected = false, heldMs = 30 * day, windowMs = window))
        assertTrue(MinorityEndPolicy.guardianExpectsRelease(released, Fx.CHILD, objected = false, heldMs = 27 * day, windowMs = window), "clocks differ a little")
        assertFalse(MinorityEndPolicy.guardianExpectsRelease(released, Fx.CHILD, objected = false, heldMs = 26 * day, windowMs = window))
        assertFalse(
            MinorityEndPolicy.guardianExpectsRelease(released, Fx.CHILD, objected = false, heldMs = null, windowMs = window),
            "a release out of the blue: this phone never had the claim",
        )
        // The period the child's message names does not matter: the guardian's phone uses its own.
        val hasty = released.copy(objectionWindowMs = 1L)
        assertFalse(MinorityEndPolicy.guardianExpectsRelease(hasty, Fx.CHILD, objected = false, heldMs = day, windowMs = window))
        assertFalse(MinorityEndPolicy.guardianExpectsRelease(released, Fx.CHILD, objected = true, heldMs = 30 * day, windowMs = window))
        assertFalse(MinorityEndPolicy.guardianExpectsRelease(released, Fx.STRANGER, objected = false, heldMs = 30 * day, windowMs = window))
        assertFalse(MinorityEndPolicy.guardianExpectsRelease(claimed().claim, Fx.CHILD, objected = false, heldMs = 30 * day, windowMs = window), "only a release")
    }
}
