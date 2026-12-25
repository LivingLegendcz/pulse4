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
}
