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

    private fun waited(state: MajorityState, days: Int): MajorityState {
        var s = state
        for (h in 1..days * 24) s = MinorityEndPolicy.tick(s, t0 + h * 3_600_000L, h * 3_600_000L)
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

    @Test
    fun `the supervision ends by birth date only after the objection period the phone counted itself`() {
        val s = claimed()
        assertFalse(MinorityEndPolicy.canSelfRelease(s, AgeState.MINOR, birth, birthday18, guardians))
        // The date moved a month ahead does not count.
        val jumped = MinorityEndPolicy.tick(s, t0 + 31 * day, 60_000L)
        assertFalse(MinorityEndPolicy.canSelfRelease(jumped, AgeState.MINOR, birth, birthday18.plusDays(31), guardians))
        val month = waited(s, 30)
        assertTrue(MinorityEndPolicy.canSelfRelease(month, AgeState.MINOR, birth, birthday18.plusDays(30), guardians))
        assertEquals(AgeSource.BIRTH_DATE_MAJORITY, MinorityEndPolicy.releasedRecord(t0).source)
        assertEquals(AgeState.ADULT, MinorityEndPolicy.releasedRecord(t0).state)
    }

    @Test
    fun `a shorter objection period passed for a manual test is the one the phone counts`() {
        assertEquals(MinorityEndPolicy.OBJECTION_WINDOW_MS, claimed().claim.objectionWindowMs, "the policy value by default")
        val short = MinorityEndPolicy.claim(Fx.CHILD, birth, birthday18, t0, 0L, objectionWindowMs = 180_000L)
        assertEquals(180_000L, short.claim.objectionWindowMs, "the guardians see the period that applies")
        val early = MinorityEndPolicy.tick(short, t0 + 120_000L, 120_000L)
        assertFalse(MinorityEndPolicy.canSelfRelease(early, AgeState.MINOR, birth, birthday18, guardians))
        val done = MinorityEndPolicy.tick(early, t0 + 180_000L, 180_000L)
        assertTrue(MinorityEndPolicy.canSelfRelease(done, AgeState.MINOR, birth, birthday18, guardians))
        assertFailsWith<IllegalArgumentException> { MinorityEndPolicy.claim(Fx.CHILD, birth, birthday18, t0, 0L, objectionWindowMs = -1L) }
    }

    @Test
    fun `an objection of a guardian keeps the supervision, one of anybody else is ignored`() {
        val s = claimed()
        val objection = MajorityObjection(childId = Fx.CHILD, claimedAtMs = t0, objectedAtMs = t0 + day)
        assertTrue(MinorityEndPolicy.mayObject(s, objection, Fx.GUARDIAN, guardians))
        assertFalse(MinorityEndPolicy.mayObject(s, objection, Fx.STRANGER, guardians))
        assertFalse(MinorityEndPolicy.mayObject(s, objection.copy(claimedAtMs = t0 - 1), Fx.GUARDIAN, guardians), "an old claim")
        val objected = waited(s, 30).copy(objectedBy = Fx.GUARDIAN)
        assertFalse(MinorityEndPolicy.canSelfRelease(objected, AgeState.MINOR, birth, birthday18.plusDays(30), guardians))
    }

    @Test
    fun `with no guardian left the birth date alone ends minority`() {
        assertTrue(MinorityEndPolicy.canSelfRelease(null, AgeState.MINOR, birth, birthday18, emptySet()))
        assertFalse(MinorityEndPolicy.canSelfRelease(null, AgeState.MINOR, birth, birthday18.minusDays(1), emptySet()))
    }

    @Test
    fun `a guardian follows the child's release only when it did not object`() {
        val released = claimed().claim.copy(status = MajorityStatus.RELEASED)
        assertTrue(MinorityEndPolicy.guardianAcceptsRelease(released, Fx.CHILD, objected = false))
        assertFalse(MinorityEndPolicy.guardianAcceptsRelease(released, Fx.CHILD, objected = true))
        assertFalse(MinorityEndPolicy.guardianAcceptsRelease(released, Fx.STRANGER, objected = false))
        assertFalse(MinorityEndPolicy.guardianAcceptsRelease(claimed().claim, Fx.CHILD, objected = false), "only a release")
    }
}
