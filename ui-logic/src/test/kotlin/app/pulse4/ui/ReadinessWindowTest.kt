package app.pulse4.ui

import app.pulse4.analytics.Readiness
import app.pulse4.analytics.Readiness.Signal
import app.pulse4.domain.MetricObservation
import app.pulse4.domain.MetricType
import app.pulse4.domain.Provider
import java.time.LocalDate
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ReadinessWindowTest {
    private val zone = ZoneId.of("Europe/Prague")
    private val today = LocalDate.of(2026, 3, 20)

    private fun obs(type: MetricType, date: LocalDate, value: Double, minuteOfDay: Int = 0, provider: Provider = Provider.GARMIN_PERSONAL) =
        MetricObservation(
            id = "$type-$date-$minuteOfDay-$provider",
            provider = provider,
            accountId = "acc",
            externalId = null,
            type = type,
            startUtcMs = date.atStartOfDay(zone).toInstant().toEpochMilli() + minuteOfDay * 60_000L,
            value = value,
            zoneId = zone.id,
            localDate = date.toString(),
        )

    @Test
    fun `the window is today plus the sixty days before it, whatever older rows exist`() {
        // Posledních 10 dní 60 ms, 80 dní předtím 40 ms (H1-02: skóre se dřív měnilo s přepínačem délky grafů).
        val rows = (0 until 90).map { back -> obs(MetricType.HRV, today.minusDays(back.toLong()), if (back < 10) 60.0 else 40.0) }
        val hrv = ReadinessWindow.inputs(rows, today).signals.getValue(Signal.HRV)
        assertEquals(60.0, hrv.today)
        assertEquals(Readiness.BASELINE_DAYS, hrv.history.size)
        assertEquals(9, hrv.history.count { it == 60.0 })
        assertEquals(51, hrv.history.count { it == 40.0 })
        assertEquals(today.minusDays(60), ReadinessWindow.firstDay(today))
        // Stejný výsledek, i když volající načte jen dny okna.
        val onlyWindow = rows.filter { it.localDate!! >= ReadinessWindow.firstDay(today).toString() }
        assertEquals(hrv, ReadinessWindow.inputs(onlyWindow, today).signals.getValue(Signal.HRV))
    }

    @Test
    fun `days without a measurement and deleted rows do not enter the baseline`() {
        val rows = listOf(
            obs(MetricType.RESTING_HEART_RATE, today, 56.0),
            obs(MetricType.RESTING_HEART_RATE, today.minusDays(1), 55.0),
            obs(MetricType.RESTING_HEART_RATE, today.minusDays(3), 54.0),
            obs(MetricType.RESTING_HEART_RATE, today.minusDays(4), 99.0).copy(deleted = true),
            obs(MetricType.RESTING_HEART_RATE, today.minusDays(61), 70.0),
            obs(MetricType.SLEEP_SCORE, today.minusDays(1), 82.0),
        )
        val inputs = ReadinessWindow.inputs(rows, today)
        val rhr = inputs.signals.getValue(Signal.RESTING_HR)
        assertEquals(56.0, rhr.today)
        assertEquals(listOf(54.0, 55.0), rhr.history)
        val sleep = inputs.signals.getValue(Signal.SLEEP_SCORE)
        assertNull(sleep.today)
        assertEquals(listOf(82.0), sleep.history)
        assertNull(inputs.signals.getValue(Signal.HRV).today)
        assertTrue(inputs.signals.getValue(Signal.BODY_BATTERY_PEAK).history.isEmpty())
        assertEquals(
            setOf(MetricType.HRV, MetricType.RESTING_HEART_RATE, MetricType.SLEEP_SCORE, MetricType.BODY_BATTERY),
            ReadinessWindow.TYPES.toSet(),
        )
    }

    @Test
    fun `body battery of a day is its peak, so it does not depend on the hour of the last sync`() {
        // Hodinky posílají Body Battery po 15 minutách: ráno 80, do večera vybití na 15.
        fun watchDay(date: LocalDate, untilMinute: Int) = (7 * 60..untilMinute step 15).map { minute ->
            val level = 80.0 - 65.0 * (minute - 7 * 60) / (16.0 * 60)
            obs(MetricType.BODY_BATTERY, date, level, minute, Provider.GARMIN_DIRECT)
        }
        val morning = ReadinessWindow.inputs(watchDay(today, 8 * 60), today).signals.getValue(Signal.BODY_BATTERY_PEAK)
        val evening = ReadinessWindow.inputs(watchDay(today, 23 * 60), today).signals.getValue(Signal.BODY_BATTERY_PEAK)
        assertEquals(80.0, morning.today)
        assertEquals(morning.today, evening.today)
        assertEquals(Agg.MAX, Aggregation.of(MetricType.BODY_BATTERY))
        // Denní řádek z Garmin Connect (maximum dne) vedle vzorků z hodinek výsledek nemění.
        val both = watchDay(today, 23 * 60) + obs(MetricType.BODY_BATTERY, today, 80.0)
        assertEquals(80.0, ReadinessWindow.inputs(both, today).signals.getValue(Signal.BODY_BATTERY_PEAK).today)
    }

    @Test
    fun `fixed window feeds a score that needs fourteen baseline days`() {
        fun rows(days: Int) = (0..days).map { back -> obs(MetricType.HRV, today.minusDays(back.toLong()), 50.0 + back % 3) }
        assertNull(Readiness.evaluate(ReadinessWindow.inputs(rows(13), today)).score)
        assertNotNull(Readiness.evaluate(ReadinessWindow.inputs(rows(14), today)).score)
    }
}
