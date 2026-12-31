package app.pulse4.domain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ActivitiesNamingTest {
    @Test
    fun everySportHasCzechName() {
        Sport.entries.forEach { assertTrue(it.czechName().isNotBlank(), "$it") }
        assertEquals("Běh", Sport.RUNNING.czechName())
        assertEquals("Ostatní aktivita", Sport.OTHER.czechName())
    }

    @Test
    fun durationIsTheTimerForEverySource() {
        assertEquals(3600.0, ActivityDuration.of("garmin-1", 3600.0, 240.0), "účet: čas stopek, ne pohyb")
        assertEquals(3000.0, ActivityDuration.of("garmin-1-s2", 3600.0, 3000.0), "úsek ze souboru: bez pauz")
        assertEquals(3000.0, ActivityDuration.of("fit-a", 3600.0, 3000.0))
        assertEquals(3600.0, ActivityDuration.of("hc-a", 3600.0, null))
        assertEquals(240.0, ActivityDuration.of("garmin-1", 0.0, 240.0))
        assertEquals(null, ActivityDuration.of("x", null, 0.0))
    }
}
