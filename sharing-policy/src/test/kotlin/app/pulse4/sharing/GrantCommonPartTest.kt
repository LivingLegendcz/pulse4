package app.pulse4.sharing

import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GrantCommonPartTest {
    private val day = LocalDate.of(2026, 12, 1)
    private val current = ShareGrant(
        id = "p1", ownerId = "kid", recipients = setOf("a", "c"), fields = setOf(Field.SLEEP_DURATION, Field.WEIGHT),
        scope = TimeScope.continuousFrom(day), createdAtMs = 1,
    )

    @Test
    fun `the common part keeps the id and never shares more than the current grant`() {
        val wanted = current.copy(
            id = "p2", recipients = setOf("a", "b"), fields = setOf(Field.SLEEP_DURATION, Field.HRV_DAILY),
            scope = TimeScope.continuousFrom(day.minusDays(30)),
        )
        val common = GuardianConsentPolicy.commonPart(current, wanted)!!
        assertEquals("p1", common.id)
        assertEquals(setOf("a"), common.recipients)
        assertEquals(setOf(Field.SLEEP_DURATION), common.fields)
        assertEquals(current.scope, common.scope, "an earlier start is a widening and waits")
        assertTrue(GuardianConsentPolicy.covers(current.terms(), common.terms()))
        assertTrue(GuardianConsentPolicy.covers(wanted.terms(), common.terms()))
    }

    @Test
    fun `nothing in common gives no grant`() {
        assertNull(GuardianConsentPolicy.commonPart(current, current.copy(recipients = setOf("b"))))
        assertNull(GuardianConsentPolicy.commonPart(current, current.copy(fields = setOf(Field.HRV_DAILY))))
    }

    @Test
    fun `an unchanged grant is its own common part`() {
        assertEquals(current, GuardianConsentPolicy.commonPart(current, current.copy(id = "other", recipients = setOf("a", "b", "c"))))
    }
}
