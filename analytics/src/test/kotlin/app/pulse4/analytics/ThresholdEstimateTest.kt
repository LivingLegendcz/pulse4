package app.pulse4.analytics

import app.pulse4.domain.Sport
import kotlin.math.roundToInt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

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
    fun fastSegmentInsideARunCounts() {
        val slow = run(360.0)
        val fast = slow.copy(efforts = listOf(RunEffort(1000.0, 200.0), RunEffort(5000.0, 1500.0)))
        fun estimate(vararg runs: ThresholdEstimate.Session) = ThresholdEstimate.thresholdPaceSPerKm(runs.toList(), now)!!.let { it.value.roundToInt() to it.best.roundToInt() }
        // 5 km za 25:00 odpovídá hodinovému tempu asi 5:15/km.
        assertEquals(315 to 315, estimate(fast, fast, slow))
        // Jediný rychlý běh prahové tempo nezmění, ale ví se o něm.
        assertEquals(360 to 315, estimate(fast, slow, slow))
        assertEquals(360 to 315, estimate(fast))
    }

    @Test
    fun raceTimeReturnsTheEffortItCameFrom() {
        val pace = ThresholdEstimate.thresholdPaceSPerKm(List(3) { run(300.0, 1500.0) }, now)!!.value
        assertEquals(1500.0, RaceEstimate.timeS(5000.0, pace), 0.01)
        assertEquals(3600.0, RaceEstimate.timeS(12_000.0, 300.0), 0.01)
        // Kratší závod je rychlejší a delší pomalejší než prahové tempo.
        assertTrue(RaceEstimate.timeS(5000.0, 300.0) < 1500.0 && RaceEstimate.timeS(21_097.5, 300.0) > 6329.0)
    }

    @Test
    fun fewOldOrShortRunsGiveARoughCautiousPace() {
        fun rough(vararg runs: ThresholdEstimate.Session) = ThresholdEstimate.thresholdPaceSPerKm(runs.toList(), now)!!.also { assertEquals(runs.size.coerceAtMost(3) to true, it.sessions to it.rough) }.value
        assertEquals(450.0, rough(run(450.0, daysAgo = 300)), 0.01)
        assertEquals(450.0, rough(run(450.0), run(420.0)), 0.01)
        assertEquals(480.0, rough(run(300.0, daysAgo = 200), run(500.0, daysAgo = 99), run(450.0, daysAgo = 100), run(480.0, daysAgo = 120)), 0.01)
        // Kratší běh se přepočte na hodinu, takže vyjde pomaleji, než se běžel.
        assertEquals(486.7, rough(run(450.0, 900.0)), 1.0)
        assertEquals(false, ThresholdEstimate.thresholdPaceSPerKm(List(3) { run(450.0) }, now)!!.rough)
    }

    @Test
    fun ancientTinyOrImplausibleRunsGiveNothing() {
        val unusable = listOf(run(300.0, daysAgo = 366), run(300.0, 400.0), run(300.0, 15_000.0), run(100.0), run(1200.0), run(300.0, daysAgo = -1))
        assertNull(ThresholdEstimate.thresholdPaceSPerKm(unusable, now))
    }

    @Test
    fun ftpNeedsRidesWithPower() {
        assertNull(ThresholdEstimate.ftpW(listOf(ride(200.0), ride(200.0), ride(null)), now))
        assertEquals(200.0, ThresholdEstimate.ftpW(listOf(ride(200.0), ride(210.0), ride(190.0)), now)!!.value, 0.01)
    }
}
