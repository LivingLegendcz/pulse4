package app.pulse4.ui

import app.pulse4.domain.MetricObservation
import app.pulse4.domain.MetricType
import app.pulse4.domain.Provider
import app.pulse4.domain.Sport
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PeriodComparisonTest {
    private val tuesday = LocalDate.of(2026, 12, 22)
    private val longAgo = LocalDate.of(2020, 1, 1)

    private fun run(day: LocalDate, km: Double, sport: Sport = Sport.RUNNING) =
        ComparedActivity(day, sport, ActivityTotals(1, km * 1000, km * 360, 10.0, 50.0))

    private fun row(type: MetricType, day: LocalDate, v: Double) = MetricObservation(
        "$type$day$v", Provider.GARMIN_PERSONAL, "a", null, type, day.toEpochDay() * 86_400_000L, null, v, "Europe/Prague", day.toString(),
    )

    private fun series(type: MetricType, days: IntRange, value: (Int) -> Double) = days.map { row(type, tuesday.minusDays(it.toLong()), value(it)) }

    @Test
    fun `week compares only up to the same weekday`() {
        val items = listOf(
            run(LocalDate.of(2026, 12, 21), 10.0), run(tuesday, 8.0),
            run(LocalDate.of(2026, 12, 15), 12.0), run(LocalDate.of(2026, 12, 16), 30.0), run(LocalDate.of(2026, 12, 13), 40.0),
        )
        val c = ActivityComparisons.of(items, ComparedPeriod.WEEK, tuesday, longAgo).single()
        assertEquals(18_000.0, c.current.distanceM)
        assertEquals(12_000.0, c.previous.distanceM)
        assertEquals(2, c.current.count)
    }

    @Test
    fun `shorter month and leap day end on the last existing day`() {
        val march31 = LocalDate.of(2026, 3, 31)
        val month = ActivityComparisons.of(listOf(run(LocalDate.of(2026, 2, 28), 5.0)), ComparedPeriod.MONTH, march31, longAgo).single()
        assertEquals(5_000.0, month.previous.distanceM)
        val leap = LocalDate.of(2028, 2, 29)
        val year = ActivityComparisons.of(
            listOf(run(LocalDate.of(2027, 2, 28), 5.0), run(LocalDate.of(2027, 3, 1), 7.0)), ComparedPeriod.YEAR, leap, longAgo,
        ).single()
        assertEquals(5_000.0, year.previous.distanceM)
    }

    @Test
    fun `no comparison without full history or any activity`() {
        val items = listOf(run(tuesday, 8.0))
        assertTrue(ActivityComparisons.of(items, ComparedPeriod.WEEK, tuesday, LocalDate.of(2026, 12, 15)).isEmpty())
        assertTrue(ActivityComparisons.of(items, ComparedPeriod.WEEK, tuesday, LocalDate.of(2026, 12, 14)).isNotEmpty())
        assertTrue(ActivityComparisons.of(items, ComparedPeriod.WEEK, tuesday, null).isEmpty())
        assertTrue(ActivityComparisons.of(emptyList(), ComparedPeriod.WEEK, tuesday, longAgo).isEmpty())
    }

    @Test
    fun `sports are never added together`() {
        val thursday = LocalDate.of(2026, 12, 31)
        val lastRun = LocalDate.of(2026, 11, 27)
        val items = listOf(run(lastRun, 7.0), run(LocalDate.of(2026, 12, 24), 5.1, Sport.WALKING), run(LocalDate.of(2026, 12, 29), 6.0))
        val (running, walking) = ActivityComparisons.of(items, ComparedPeriod.WEEK, thursday, longAgo)
        assertEquals(SportComparison(Sport.RUNNING, items[2].totals, ActivityTotals(), lastRun), running)
        assertEquals(SportComparison(Sport.WALKING, ActivityTotals(), items[1].totals, LocalDate.of(2026, 12, 24)), walking)
        assertNull(ActivityComparisons.of(items.drop(2), ComparedPeriod.WEEK, thursday, longAgo).single().lastBefore)
    }

    @Test
    fun `sports without distance and mixed other activities compare time`() {
        fun compared(sport: Sport, now: Double, then: Double) =
            SportComparison(sport, ActivityTotals(1, now, 60.0), ActivityTotals(1, then, 60.0), null).byDistance
        assertTrue(compared(Sport.RUNNING, 5000.0, 4000.0))
        assertFalse(compared(Sport.RUNNING, 5000.0, 0.0))
        assertFalse(compared(Sport.STRENGTH, 0.0, 0.0))
        assertFalse(compared(Sport.OTHER, 5000.0, 4000.0))
    }

    @Test
    fun `small difference is similar, zero baseline is not`() {
        assertTrue(ActivityComparisons.similar(104.0, 100.0))
        assertFalse(ActivityComparisons.similar(106.0, 100.0))
        assertFalse(ActivityComparisons.similar(1.0, 0.0))
        assertTrue(ActivityComparisons.similar(0.0, 0.0))
    }

    @Test
    fun `metric average is compared with the previous window of the same length`() {
        val rows = series(MetricType.HRV, 0..29) { 50.0 } + series(MetricType.HRV, 30..59) { if (it % 2 == 0) 58.0 else 62.0 } +
            series(MetricType.HRV, 60..80) { 500.0 }
        val c = assertNotNull(MetricComparisons.of(MetricType.HRV, rows, tuesday, 30, measuredDaily = true))
        assertEquals(50.0, c.average)
        assertEquals(60.0, c.previousAverage)
        assertEquals(-10.0, c.diff)
        assertFalse(c.withinUsualSwing)
        val noisy = series(MetricType.HRV, 0..29) { 57.0 } + series(MetricType.HRV, 30..59) { if (it % 2 == 0) 50.0 else 70.0 }
        assertTrue(assertNotNull(MetricComparisons.of(MetricType.HRV, noisy, tuesday, 30, measuredDaily = true)).withinUsualSwing)
        assertTrue(MetricPeriodComparison(average = 27_060.0, previousAverage = 27_120.0, dailySwing = 1_800.0).negligible)
        assertFalse(MetricPeriodComparison(average = 75.2, previousAverage = 75.8, dailySwing = 0.4).negligible)
        assertFalse(MetricPeriodComparison(average = 51.0, previousAverage = 50.0, dailySwing = 0.0).negligible)
    }

    @Test
    fun `growing metrics leave today out`() {
        val rows = series(MetricType.STEPS, 1..13) { 9_000.0 } + series(MetricType.STEPS, 0..0) { 100.0 }
        assertEquals(9_000.0, MetricComparisons.of(MetricType.STEPS, rows, tuesday, 7, measuredDaily = true)?.average)
    }

    @Test
    fun `daily metrics need two thirds of days, weighing three measurements`() {
        val sparse = series(MetricType.HRV, 0..29) { 50.0 } + series(MetricType.HRV, 30..48) { 50.0 }
        assertNull(MetricComparisons.of(MetricType.HRV, sparse, tuesday, 30, measuredDaily = true))
        assertNotNull(MetricComparisons.of(MetricType.HRV, sparse + series(MetricType.HRV, 49..49) { 50.0 }, tuesday, 30, measuredDaily = true))
        val weight = listOf(1, 8, 20, 31, 40).map { row(MetricType.WEIGHT, tuesday.minusDays(it.toLong()), 80.0) }
        assertNull(MetricComparisons.of(MetricType.WEIGHT, weight, tuesday, 30, measuredDaily = false))
        assertNotNull(MetricComparisons.of(MetricType.WEIGHT, weight + row(MetricType.WEIGHT, tuesday.minusDays(50), 80.0), tuesday, 30, measuredDaily = false))
    }

    @Test
    fun `fat mass uses only days with both values, classifications have no average`() {
        val weight = series(MetricType.WEIGHT, 0..13) { if (it < 7) 80.0 else 82.0 }
        val fat = series(MetricType.BODY_FAT, (0..13).first..13) { if (it < 7) 20.0 else 25.0 }.filterIndexed { i, _ -> i != 3 }
        val c = assertNotNull(MetricComparisons.fatMass(weight, fat, tuesday, 7))
        assertEquals(16.0, c.average, 1e-9)
        assertEquals(20.5, c.previousAverage, 1e-9)
        assertNull(MetricComparisons.of(MetricType.ECG_AFIB, series(MetricType.ECG_AFIB, 0..13) { 0.0 }, tuesday, 7, measuredDaily = false))
    }
}
