package app.pulse4.ui

import app.pulse4.analytics.NightDeviation
import app.pulse4.analytics.RatedSession
import app.pulse4.analytics.RecoveryKind
import app.pulse4.analytics.Strain
import app.pulse4.domain.MetricObservation
import app.pulse4.domain.MetricType
import app.pulse4.domain.Provider
import app.pulse4.domain.Sport
import java.time.LocalDate
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DaySummaryTest {
    private val today = LocalDate.of(2026, 12, 22)

    private fun obs(type: MetricType, back: Int, value: Double, deleted: Boolean = false) = today.minusDays(back.toLong()).let { d ->
        MetricObservation(
            id = "$type-$d-$value", provider = Provider.GARMIN_PERSONAL, accountId = "acc", externalId = null, type = type,
            startUtcMs = d.toEpochDay() * 86_400_000L, value = value, zoneId = "Europe/Prague", localDate = d.toString(), deleted = deleted,
        )
    }

    private val usual = mapOf(
        MetricType.SLEEP_DURATION to 7.25 * 3600, MetricType.HRV to 53.0, MetricType.RESTING_HEART_RATE to 50.0,
        MetricType.BODY_BATTERY to 85.0, MetricType.STEPS to 9000.0,
    )

    private fun rows(todayValues: Map<MetricType, Double>, days: Int = 61) =
        usual.flatMap { (t, v) -> (1..days).map { obs(t, it, v * (1 + ((it * 7) % 13 - 6) * 0.008)) } } +
            todayValues.map { (t, v) -> obs(t, 0, v) }

    private fun day(rows: List<MetricObservation>) = assertIs<NightDeviation.Result.Day<MetricType>>(DaySummaries.of(rows, today).night)

    private val ordinary = usual - MetricType.STEPS

    @Test
    fun `short sleep with low hrv is a day below usual with both values named`() {
        val d = day(rows(ordinary + mapOf(MetricType.SLEEP_DURATION to 6.0 * 3600, MetricType.HRV to 41.0)))
        assertTrue(d.below)
        assertEquals(setOf(MetricType.HRV, MetricType.SLEEP_DURATION), d.differing.map { it.key }.toSet())
        assertEquals(53.0, d.differing.first { it.key == MetricType.HRV }.usual, 0.6)
    }

    @Test
    fun `higher resting heart rate is worse and lower is not`() {
        assertEquals(listOf(MetricType.RESTING_HEART_RATE), day(rows(ordinary + (MetricType.RESTING_HEART_RATE to 58.0))).differing.map { it.key })
        assertFalse(day(rows(ordinary + (MetricType.RESTING_HEART_RATE to 40.0))).below)
    }

    @Test
    fun `few steps this morning are never judged`() {
        val d = day(rows(ordinary + (MetricType.STEPS to 200.0)))
        assertFalse(d.below)
        assertTrue(d.differing.isEmpty())
        assertTrue(d.compared.none { it.key == MetricType.STEPS })
    }

    @Test
    fun `days outside the fixed window and deleted rows do not matter`() {
        val base = rows(ordinary)
        val noise = (62..90).map { obs(MetricType.HRV, it, 200.0) } + obs(MetricType.HRV, 0, 5.0, deleted = true)
        assertEquals(DaySummaries.of(base, today), DaySummaries.of(base + noise, today))
    }

    @Test
    fun `new user learns first, missing night waits`() {
        assertEquals(NightDeviation.Result.Learning(12), DaySummaries.of(rows(ordinary, days = 12), today).night)
        assertEquals(NightDeviation.Result.WaitingForNight, DaySummaries.of(rows(emptyMap()), today).night)
        assertEquals(NightDeviation.Result.NoData, DaySummaries.of(emptyList(), today).night)
    }

    @Test
    fun `unusually active yesterday is mentioned, an ordinary one is not`() {
        val base = rows(ordinary)
        assertNull(DaySummaries.of(base, today).busyYesterday)
        val steady = (1..61).map { obs(MetricType.STEPS, it, if (it == 1) 9500.0 else 9000.0) }
        assertNull(DaySummaries.of(steady, today).busyYesterday, "o málo víc než v hodně vyrovnaných dnech není rušný den")
        val busy = base.filterNot { it.type == MetricType.STEPS && it.localDate == today.minusDays(1).toString() } + obs(MetricType.STEPS, 1, 21_000.0)
        val y = assertNotNull(DaySummaries.of(busy, today).busyYesterday)
        assertEquals(21_000.0, y.steps)
        assertEquals(9000.0, y.usual, 100.0)
    }

    @Test
    fun `usual value excludes the compared day and needs a week of data`() {
        val r = (1..7).map { obs(MetricType.WEIGHT, it * 7, 80.0) } + obs(MetricType.WEIGHT, 0, 90.0)
        assertEquals(80.0, UsualValue.of(MetricType.WEIGHT, r, today))
        assertNull(UsualValue.of(MetricType.WEIGHT, r.drop(1), today))
        assertNull(UsualValue.of(MetricType.ECG_AFIB, r, today))
        val week = (1..14).map { obs(MetricType.INTENSITY_MINUTES, it, 20.0 * it) }
        assertNull(UsualValue.of(MetricType.INTENSITY_MINUTES, week, today), "součet od pondělí nejde srovnat s jiným dnem v týdnu")
    }

    @Test
    fun `difference size reads as plain words and hides a rounded zero`() {
        val f = Fmt()
        assertEquals("1 h 5 min", MetricDelta.magnitude(MetricType.SLEEP_DURATION, -3900.0, "h", f))
        assertEquals("12 min", MetricDelta.magnitude(MetricType.SLEEP_DURATION, 720.0, "h", f))
        assertEquals("12 ms", MetricDelta.magnitude(MetricType.HRV, -12.2, "ms", f))
        assertEquals("5", MetricDelta.magnitude(MetricType.BODY_BATTERY, 5.0, "/ 100", f))
        assertEquals(f.number(1.2, 1) + " km", MetricDelta.magnitude(MetricType.DISTANCE, 1_234.0, f.distanceUnit(), f), "vzdálenost je uložená v metrech")
        assertEquals("120 m", MetricDelta.magnitude(MetricType.ASCENT, 120.0, f.elevationUnit(), f))
        assertEquals("21\u00a0300", UsualValue.steps(21_342.0, f))
        assertEquals("900", UsualValue.steps(912.0, f))
        assertEquals("0,4 kg", MetricDelta.magnitude(MetricType.WEIGHT, 0.4, "kg", f))
        assertEquals("0,9 lb", MetricDelta.magnitude(MetricType.WEIGHT, 0.4, "kg", Fmt(units = UnitSystem.IMPERIAL)))
        assertNull(MetricDelta.magnitude(MetricType.HRV, 0.3, "ms", f))
        val shown = listOf(f.km(10_184.0), f.elevation(255.0), "9", "160 min", f.weight(75.0), f.weight(31.4, 1), Fmt(units = UnitSystem.IMPERIAL).km(5_000.0))
        assertEquals(listOf(2, 0, 0, 0, 2, 1, 2), shown.map { MetricDelta.rangeDecimals(it, 2.0) }, "rozsah má desetiny jako hodnota nad ním")
        assertEquals(listOf(2, 0), listOf(1.4, 5.0).map { MetricDelta.rangeDecimals(f.sleep(28_080.0), it) })
        assertNull(MetricDelta.magnitude(MetricType.SLEEP_DURATION, 20.0, "h", f))
        // Poslední měření SpO2 (98 %) smí být nad nejvyšším denním průměrem, popisek proto nesmí znít jako maximum měření.
        assertEquals("Denní průměry 94–96", MetricDelta.rangeLabel(MetricType.SPO2, "94", "96"))
        assertEquals("Denní maxima 60–95", MetricDelta.rangeLabel(MetricType.BODY_BATTERY, "60", "95"))
        assertEquals("Min 4 · Max 9", MetricDelta.rangeLabel(MetricType.FLOORS, "4", "9"))
    }

    @Test
    fun `recovery numbers include the last three nights and yesterday's stress`() {
        val base = (rows(ordinary) + (1..61).map { obs(MetricType.STRESS, it, 30.0 + it % 3) }).filterNot { it.type == MetricType.SLEEP_DURATION && it.localDate!! >= today.minusDays(2).toString() }
        val nights = (0..2).map { obs(MetricType.SLEEP_DURATION, it, 6.4 * 3600) }
        fun worse(rows: List<MetricObservation>) = DaySummaries.recovery(rows, today).filter { it.worse }.map { it.kind }
        assertTrue(RecoveryKind.SLEEP_THREE_NIGHTS in worse(base + nights))
        // Jedna chybějící noc: průměr tří se nepočítá.
        assertTrue(DaySummaries.recovery(base + nights.take(2), today).none { it.kind == RecoveryKind.SLEEP_THREE_NIGHTS })
        val stressed = base.filterNot { it.type == MetricType.STRESS && it.localDate == today.minusDays(1).toString() } + obs(MetricType.STRESS, 1, 60.0)
        assertEquals(listOf(RecoveryKind.STRESS_YESTERDAY), worse(stressed + obs(MetricType.STRESS, 0, 5.0)))
    }

    private val zone = ZoneId.of("Europe/Prague")
    private val run = RatedSession("r", Sport.RUNNING, 0, 0, 44.0, 6000.0, Strain.MODERATE, true)

    private fun progress(rows: List<MetricObservation>, hour: Int, activities: List<RatedSession> = emptyList(), syncedHoursAgo: Int = 0) =
        today.atTime(hour, 0).atZone(zone).toInstant().toEpochMilli().let { DayProgress.of(rows, activities, it, zone, it - syncedHoursAgo * 3_600_000L) }

    private fun window(type: MetricType, back: Int, hour: Int, value: Double) = obs(type, back, value).let {
        val at = today.minusDays(back.toLong()).atTime(hour, 0).atZone(zone).toInstant().toEpochMilli()
        it.copy(id = "$type-$back-$hour", provider = Provider.GARMIN_DIRECT, startUtcMs = at, endUtcMs = at)
    }

    @Test
    fun `growing steps are compared with a whole day only in the evening or once they pass a usual day`() {
        val few = rows(mapOf(MetricType.STEPS to 3000.0))
        assertEquals(DayStage.MORNING, progress(few, 9).stage)
        assertEquals(DayStage.DAY to DayVerdict.UNDERWAY, progress(few, 17).let { it.stage to it.verdict })
        assertEquals(DayVerdict.FEWER_STEPS, progress(few, 22).verdict)
        assertEquals(DayVerdict.USUAL_STEPS, progress(rows(mapOf(MetricType.STEPS to 9000.0)), 22).verdict)
        assertEquals(DayVerdict.MORE_STEPS, progress(rows(mapOf(MetricType.STEPS to 15_000.0)), 13).verdict)
        assertEquals(9000.0, progress(few, 17).usualSteps!!, 100.0)
    }

    @Test
    fun `the headline agrees with the shown usual steps even when days differ a lot`() {
        val history = (1..60).map { obs(MetricType.STEPS, it, 8000.0 + ((it * 7) % 13 - 6) * 900) }
        fun verdict(steps: Double, hour: Int = 22, ago: Int = 0) = progress(history + obs(MetricType.STEPS, 0, steps), hour, syncedHoursAgo = ago).also { assertEquals(8000.0, it.usualSteps!!, 1.0) }.verdict
        assertEquals(DayVerdict.FEWER_STEPS, verdict(5700.0))
        assertEquals(listOf(DayVerdict.USUAL_STEPS, DayVerdict.USUAL_STEPS), listOf(verdict(6900.0), verdict(9100.0)))
        assertEquals(DayVerdict.MORE_STEPS, verdict(9500.0, hour = 15))
        assertEquals(DayVerdict.UNDERWAY, verdict(5700.0, ago = 5), "kroky stažené odpoledne nejsou celý den")
    }

    @Test
    fun `an activity moves the card on in the morning and a trained day is never called calm`() {
        val few = rows(mapOf(MetricType.STEPS to 3000.0))
        assertEquals(DayStage.DAY to DayVerdict.TRAINED, progress(few, 8, listOf(run)).let { it.stage to it.verdict })
        assertEquals(DayVerdict.TRAINED, progress(few, 22, listOf(run)).verdict)
        assertEquals(DayStage.MORNING, progress(emptyList(), 17).stage)
    }

    @Test
    fun `body battery and stress are compared with the same time of other days`() {
        fun day(back: Int) = listOf(8 to 80.0, 16 to 50.0, 22 to 20.0).map { (h, v) -> window(MetricType.BODY_BATTERY, back, h, v) } +
            listOf(8 to 20.0, 16 to 40.0, 22 to 90.0).map { (h, v) -> window(MetricType.STRESS, back, h, v) }
        val soFar = listOf(window(MetricType.BODY_BATTERY, 0, 8, 81.0), window(MetricType.BODY_BATTERY, 0, 16, 43.0), window(MetricType.STRESS, 0, 16, 31.0))
        val p = progress((1..30).flatMap(::day) + soFar, 17)
        assertEquals(43.0 to 50.0, p.battery?.let { it.value to it.usualNow })
        assertEquals(81.0, p.batteryPeak)
        assertEquals(31.0 to 30.0, p.stress?.let { it.value to it.usualNow })
        assertNull(progress((1..5).flatMap(::day) + soFar, 17).battery?.usualNow, "pět dní na srovnání nestačí")
        assertNull(progress(soFar, 20).battery, "čtyři hodiny starý vzorek není teď")
    }

    @Test
    fun `the card changes its subject at noon, in the evening and at midnight`() {
        val zone = ZoneId.of("Europe/Prague")
        fun next(hour: Int) = DayProgress.nextStageMs(today.atTime(hour, 0).atZone(zone).toInstant().toEpochMilli(), zone).let { java.time.Instant.ofEpochMilli(it).atZone(zone).toLocalDateTime().toString() }
        assertEquals(listOf("2026-12-22T12:00", "2026-12-22T21:00", "2026-12-23T00:00"), listOf(0, 12, 21).map(::next))
    }
}
