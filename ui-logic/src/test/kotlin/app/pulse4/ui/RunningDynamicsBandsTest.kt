package app.pulse4.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class RunningDynamicsBandsTest {
    @Test
    fun `vertical oscillation uses its own centimetre bands`() {
        // Garmin: < 6,4 / 6,4–8,1 / 8,2–9,7 / 9,8–11,5 / > 11,5 cm.
        val expected = mapOf(6.0 to 0, 6.4 to 1, 7.8 to 1, 8.2 to 2, 9.0 to 2, 9.7 to 2, 9.8 to 3, 10.5 to 3, 11.5 to 3, 11.6 to 4)
        for ((cm, band) in expected) assertEquals(band, RunningDynamicsBands.band(Channel.VERTICAL_OSCILLATION, cm), "$cm cm")
    }

    @Test
    fun `vertical ratio keeps the percent bands`() {
        // Garmin: < 6,1 / 6,1–7,4 / 7,5–8,6 / 8,7–10,1 / > 10,1 %.
        val expected = mapOf(6.0 to 0, 6.1 to 1, 7.4 to 1, 7.5 to 2, 8.6 to 2, 8.7 to 3, 10.1 to 3, 10.2 to 4)
        for ((pct, band) in expected) assertEquals(band, RunningDynamicsBands.band(Channel.VERTICAL_RATIO, pct), "$pct %")
    }

    @Test
    fun `other channels have no such bands`() {
        assertNull(RunningDynamicsBands.band(Channel.CADENCE, 170.0))
        assertNull(RunningDynamicsBands.band(Channel.HEART_RATE, 150.0))
    }
}
