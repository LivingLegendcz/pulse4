package app.pulse4.analytics

import app.pulse4.domain.Activity
import app.pulse4.domain.Provider
import app.pulse4.domain.Sport
import app.pulse4.domain.TrackPoint
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class RunRecordsTest {
    private fun run(distanceM: Double?, timeS: Double = 3000.0) =
        Activity("a", Provider.GARMIN_PERSONAL, "me", "a", Sport.RUNNING, 0, "Europe/Prague", totalTimeS = timeS, distanceM = distanceM)

    /** Bod po každých 100 m; [paceS] dostane pořadí stometrovky. */
    private fun track(hundreds: Int, paceS: (Int) -> Double): List<TrackPoint> =
        (0 until hundreds).runningFold(0.0) { t, i -> t + paceS(i) / 10 }.mapIndexed { i, t -> TrackPoint((t * 1000).toLong(), distanceM = i * 100.0) }

    private fun times(a: Activity, track: List<TrackPoint> = emptyList()) = RunRecords.effortsOf(a, track).map { Triple(it.distanceM, it.timeS, it.average) }

    @Test
    fun segmentFromTheTrackIsTheSameAsInTheActivityDetail() {
        val points = track(60) { if (it in 20..29) 240.0 else 360.0 }
        val a = run(6000.0, 2040.0).copy(fastestSplit1kS = 250.0)
        assertEquals(listOf(Triple(1000.0, 240.0, false), Triple(5000.0, 1680.0, false)), times(a, points))
        assertEquals(RunInsights.of(Sport.RUNNING, points).bestEfforts.first { it.distanceM == 5000.0 }.timeS, 1680.0)
    }

    @Test
    fun withoutATrackDeviceSplitsAndThenTheAverageServe() {
        val a = run(12_000.0, 3600.0).copy(fastestSplit1kS = 250.0, fastestSplit5kS = 1400.0)
        assertEquals(listOf(Triple(1000.0, 250.0, false), Triple(5000.0, 1400.0, false), Triple(10_000.0, 3000.0, true)), times(a))
        assertEquals(emptyList(), times(run(null)))
        assertEquals(listOf(1000.0), times(run(4999.0)).map { it.first })
    }

    @Test
    fun measurementErrorsAndTreadmillGiveNoRecord() {
        assertEquals(emptyList(), times(run(900.0).copy(fastestSplit1kS = 90.0)))
        // Trasa o polovinu delší než aktivita: skok v GPS, platí průměr celého běhu.
        assertEquals(listOf(Triple(1000.0, 300.0, true)), times(run(4000.0, 1200.0), track(60) { 200.0 }))
        assertEquals(emptyList(), times(run(10_000.0).copy(garminType = "treadmill_running")))
        assertEquals(emptyList(), times(run(10_000.0).copy(sport = Sport.WALKING)))
    }

    @Test
    fun recordKnowsWhatItBeat() {
        fun r(id: String, at: Long, s: Double) = RunRecords.Run(id, at, listOf(RunEffort(5000.0, s)))
        val runs = listOf(r("late", 4, 1600.0), r("best", 3, 1500.0), r("first", 1, 1700.0), r("second", 2, 1550.0), r("tie", 5, 1500.0))
        RunRecords.best(runs, 5000.0)!!.let { assertEquals("best" to 1550.0, it.run.id to it.previousS) }
        assertNull(RunRecords.best(runs.take(1), 5000.0)!!.previousS)
        assertNull(RunRecords.best(runs, 1000.0))
    }
}
