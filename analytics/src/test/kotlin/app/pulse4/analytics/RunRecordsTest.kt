package app.pulse4.analytics

import app.pulse4.domain.Activity
import app.pulse4.domain.Provider
import app.pulse4.domain.Sport
import app.pulse4.domain.TrackPoint
import kotlin.math.roundToInt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class RunRecordsTest {
    private fun run(distanceM: Double?, timeS: Double = 3000.0) =
        Activity("a", Provider.GARMIN_PERSONAL, "me", "a", Sport.RUNNING, 0, "Europe/Prague", totalTimeS = timeS, distanceM = distanceM)

    /** Bod po každých 100 m; [paceS] dostane pořadí stometrovky. */
    private fun track(hundreds: Int, paceS: (Int) -> Double): List<TrackPoint> =
        (0 until hundreds).runningFold(0.0) { t, i -> t + paceS(i) / 10 }.mapIndexed { i, t -> TrackPoint((t * 1000).toLong(), distanceM = i * 100.0) }

    private fun times(a: Activity, track: List<TrackPoint> = emptyList()) = RunRecords.measure(a, track).efforts.map { Triple(it.distanceM, it.timeS, it.average) }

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
        fun r(id: String, at: Long, s: Double) = RunRecords.Run(id, at, RunRecords.Measured(listOf(RunEffort(5000.0, s))))
        val runs = listOf(r("late", 4, 1600.0), r("best", 3, 1500.0), r("first", 1, 1700.0), r("second", 2, 1550.0), r("tie", 5, 1500.0))
        RunRecords.best(runs, 5000.0)!!.let { assertEquals("best" to 1550.0, it.run.id to it.previousS) }
        assertNull(RunRecords.best(runs.take(1), 5000.0)!!.previousS)
        assertNull(RunRecords.best(runs, 1000.0))
    }

    /** Běh 12 km po 6:07/km, v němž GPS po [at] stometrovkách přeskočí o [jumpM]. */
    private fun jumping(jumpM: Double, at: Int = 60, seconds: Double = 1.0) = track(120) { 367.0 }.let { points ->
        points.take(at + 1) + points.drop(at).map { it.copy(tMs = it.tMs + (seconds * 1000).toLong(), distanceM = it.distanceM!! + jumpM) }
    }

    private fun recorded(points: List<TrackPoint>) = run(points.last().distanceM, points.last().tMs / 1000.0)

    @Test
    fun gpsJumpNeitherMakesARecordNorCountsInThePace() {
        // Bez opravy by z toho bylo 5 km za 13:18 a 10 km za 43:52.
        val jump = jumping(2830.0)
        val measured = RunRecords.measure(recorded(jump).copy(fastestSplit1kS = 2.0, fastestSplit5kS = 797.0), jump)
        assertEquals(listOf(1000.0 to 367, 5000.0 to 1835), measured.efforts.map { it.distanceM to it.timeS.roundToInt() })
        assertEquals(true, measured.distanceWrong)
        // Malý skok zkazí jen úseky, které přes něj vedou, a úseky z hodinek, kde by byl také.
        val small = jumping(200.0)
        RunRecords.measure(recorded(small).copy(fastestSplit1kS = 295.0), small).let { m ->
            assertEquals(listOf(367 to false, 1835 to false), m.efforts.take(2).map { it.timeS.roundToInt() to it.average })
            assertEquals(true to false, m.efforts[2].average to m.distanceWrong)
        }
        // Hodinky zapomenuté v autě: 5 km za 6 minut.
        val car = jumping(5000.0, at = 120, seconds = 360.0)
        assertEquals(RunRecords.Measured(emptyList(), distanceWrong = true), RunRecords.measure(recorded(car), car))
    }

    @Test
    fun impossibleDeviceSplitsMakeTheWholeDistanceWrong() {
        val wrong = RunRecords.Measured(emptyList(), distanceWrong = true)
        val a = run(12_000.0, 3600.0)
        assertEquals(wrong, RunRecords.measure(a.copy(fastestSplit1kS = 90.0, fastestSplit5kS = 800.0), emptyList()))
        // Pětka rychlejší než nejrychlejší kilometr a celý běh rychlejší než nejrychlejší pětka.
        assertEquals(wrong, RunRecords.measure(a.copy(fastestSplit1kS = 267.0, fastestSplit5kS = 798.0), emptyList()))
        assertEquals(wrong, RunRecords.measure(a.copy(fastestSplit5kS = 1700.0), emptyList()))
    }

    @Test
    fun rideSavedAsARunIsLeftOutButARaceIsNot() {
        fun five(s: Double) = RunRecords.Measured(listOf(RunEffort(5000.0, s)))
        val runs = mapOf("a" to five(2250.0), "b" to five(2300.0), "c" to five(2200.0), "race" to five(1100.0), "bike" to five(798.0))
        assertEquals(runs + ("bike" to RunRecords.Measured(emptyList(), distanceWrong = true)), RunRecords.believable(runs))
        // Z pár běhů se obvyklé tempo poznat nedá.
        assertEquals(runs.filterKeys { it in setOf("a", "b", "bike") }, RunRecords.believable(runs.filterKeys { it in setOf("a", "b", "bike") }))
    }
}
