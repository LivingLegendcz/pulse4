package app.pulse4.analytics

import app.pulse4.domain.Sport
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class ThresholdEstimateTest {
    private val now = 1_800_000_000_000L
    private val day = 86_400_000L

    private fun run(paceS: Double, timeS: Double = 3600.0, daysAgo: Int = 1) =
        ThresholdEstimate.Session(Sport.RUNNING, now - daysAgo * day, timeS / paceS * 1000, timeS, null)

    private fun ride(watts: Double?, timeS: Double = 3600.0) =
        ThresholdEstimate.Session(Sport.CYCLING, now - day, 30_000.0, timeS, watts)

    @Test
    fun hourLongRunsGiveTheirOwnPace() {
        val e = assertNotNull(ThresholdEstimate.thresholdPaceSPerKm(listOf(run(300.0), run(300.0), run(300.0)), now))
        assertEquals(300.0, e.value, 0.01)
        assertEquals(3, e.sessions)
    }

    @Test
    fun shorterRunIsSlowedDownToAnHour() {
        // Riegel: 10 km za 40:00 odpovídá hodinovému tempu kolem 4:06/km.
        val tenK = run(240.0, 2400.0)
        assertEquals(245.6, ThresholdEstimate.thresholdPaceSPerKm(listOf(tenK, tenK, tenK), now)!!.value, 0.5)
    }

    @Test
    fun oneOutlierDoesNotDecide() {
        val runs = listOf(run(200.0), run(300.0), run(310.0), run(400.0))
        assertEquals(300.0, ThresholdEstimate.thresholdPaceSPerKm(runs, now)!!.value, 0.01)
    }

    @Test
    fun tooFewOldShortOrImplausibleRunsGiveNothing() {
        assertNull(ThresholdEstimate.thresholdPaceSPerKm(listOf(run(300.0), run(300.0)), now))
        val unusable = listOf(run(300.0, daysAgo = 91), run(300.0, 600.0), run(300.0, 9000.0), run(100.0), run(1200.0), run(300.0, daysAgo = -1))
        assertNull(ThresholdEstimate.thresholdPaceSPerKm(unusable, now))
    }

    @Test
    fun ftpNeedsRidesWithPower() {
        assertNull(ThresholdEstimate.ftpW(listOf(ride(200.0), ride(200.0), ride(null)), now))
        assertEquals(200.0, ThresholdEstimate.ftpW(listOf(ride(200.0), ride(210.0), ride(190.0)), now)!!.value, 0.01)
    }
}
