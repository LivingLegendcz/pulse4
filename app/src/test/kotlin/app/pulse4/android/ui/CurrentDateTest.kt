package app.pulse4.android.ui

import java.time.ZoneId
import java.time.ZonedDateTime
import kotlin.test.Test
import kotlin.test.assertEquals

class CurrentDateTest {
    @Test
    fun `next midnight is computed in the given zone including dst change`() {
        val prague = ZoneId.of("Europe/Prague")
        assertEquals(60_000L + 1_000L, millisUntilNextMidnight(ZonedDateTime.of(2026, 12, 11, 23, 59, 0, 0, prague)))
        // 28. 3. 2027 se v Praze posouvá čas (den má 23 h).
        assertEquals(23L * 3_600_000L + 1_000L, millisUntilNextMidnight(ZonedDateTime.of(2027, 3, 28, 0, 0, 0, 0, prague)))
    }
}
