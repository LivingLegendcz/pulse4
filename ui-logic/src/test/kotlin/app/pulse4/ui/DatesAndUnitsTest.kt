package app.pulse4.ui

import app.pulse4.domain.MetricType
import app.pulse4.domain.TrackPoint
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Dny, data a jednotky v UI (H1-11, H1-12, H1-13, H1-14, H1-V09). */
class DatesAndUnitsTest {
    private val prague = ZoneId.of("Europe/Prague")
    private val clock = Clock.fixed(Instant.parse("2026-03-20T12:00:00Z"), ZoneId.of("UTC"))
    private val metric = Fmt(prague, clock = clock)
    private val imperial = Fmt(prague, units = UnitSystem.IMPERIAL, clock = clock)

    // ------------------------------------------------------------------ H1-12

    @Test
    fun `seven and thirty day windows cover exactly seven and thirty calendar days`() {
        val today = LocalDate.of(2026, 3, 18)
        val days = (0..60).map { today.minusDays(it.toLong()) }
        assertEquals(7, days.count { DayWindow.containsLastDays(it, today, 7) })
        assertEquals(30, days.count { DayWindow.containsLastDays(it, today, 30) })
        // Wednesday today: last Wednesday is not part of "7 dní" (it was with minusDays(7)).
        assertEquals(false, DayWindow.containsLastDays(today.minusDays(7), today, 7))
        assertEquals(true, DayWindow.containsLastDays(today.minusDays(6), today, 7))
        assertEquals(false, DayWindow.containsLastDays(today.plusDays(1), today, 7))
        assertEquals(false, DayWindow.containsLastDays(null, today, 7))
        assertEquals(null, DayWindow.parse("not-a-date"))
    }

    @Test
    fun `a list of recent items keeps a day that is already tomorrow elsewhere`() {
        val today = LocalDate.of(2026, 3, 18)
        val days = (-2..60).map { today.minusDays(it.toLong()) }
        assertEquals(7 + 2, days.count { DayWindow.notOlderThanLastDays(it, today, 7) })
        assertEquals(true, DayWindow.notOlderThanLastDays(today.plusDays(1), today, 7))
        assertEquals(true, DayWindow.notOlderThanLastDays(today.minusDays(6), today, 7))
        assertEquals(false, DayWindow.notOlderThanLastDays(today.minusDays(7), today, 7))
        assertEquals(true, DayWindow.notOlderThanLastDays(today, today, 0), "a window is never shorter than today")
        assertEquals(false, DayWindow.notOlderThanLastDays(null, today, 7))
    }

    // ------------------------------------------------------------------ H1-13

    @Test
    fun `an activity belongs to the day of its start in its own zone`() {
        // 23:30 in New York on 19 March is already 20 March in Prague.
        val start = Instant.parse("2026-03-20T03:30:00Z").toEpochMilli()
        assertEquals(LocalDate.of(2026, 3, 19), DayWindow.activityDay(start, "America/New_York", prague))
        assertEquals(LocalDate.of(2026, 3, 20), DayWindow.activityDay(start, null, prague))
        assertEquals(LocalDate.of(2026, 3, 20), DayWindow.activityDay(start, "Not/AZone", prague))
    }

    // ------------------------------------------------------------------ H1-11

    @Test
    fun `manual weight is typed in the display unit and stored in kilograms`() {
        val lb = assertIs<ManualWeightEntry.Parsed.Ok>(ManualWeightEntry.parse("165", imperial))
        assertEquals(74.84, lb.kg, 0.01)
        val kg = assertIs<ManualWeightEntry.Parsed.Ok>(ManualWeightEntry.parse(" 75,2 ", metric))
        assertEquals(75.2, kg.kg, 1e-9)
        assertEquals(ManualWeightEntry.Parsed.OutOfRange("5 kg", "250 kg"), ManualWeightEntry.parse("300", metric))
        assertEquals(ManualWeightEntry.Parsed.OutOfRange("12 lb", "551 lb"), ManualWeightEntry.parse("600", imperial))
        // The limits named in the message are values the field accepts (5 kg is 11.02 lb, so "from 11 lb" was not).
        assertEquals(ManualWeightEntry.Parsed.OutOfRange("12 lb", "551 lb"), ManualWeightEntry.parse("11", imperial))
        assertIs<ManualWeightEntry.Parsed.Ok>(ManualWeightEntry.parse("12", imperial))
        assertIs<ManualWeightEntry.Parsed.Ok>(ManualWeightEntry.parse("551", imperial))
        assertIs<ManualWeightEntry.Parsed.OutOfRange>(ManualWeightEntry.parse("551,5", imperial))
        assertEquals(5.0, assertIs<ManualWeightEntry.Parsed.Ok>(ManualWeightEntry.parse("5", metric)).kg)
        assertEquals(250.0, assertIs<ManualWeightEntry.Parsed.Ok>(ManualWeightEntry.parse("250", metric)).kg)
        assertEquals(ManualWeightEntry.Parsed.OutOfRange("5 kg", "250 kg"), ManualWeightEntry.parse("4,9", metric))
        assertEquals(ManualWeightEntry.Parsed.OutOfRange("5 kg", "250 kg"), ManualWeightEntry.parse("-70", metric))
        assertEquals(ManualWeightEntry.Parsed.NotANumber, ManualWeightEntry.parse("abc", metric))
        assertEquals(ManualWeightEntry.Parsed.Empty, ManualWeightEntry.parse("  ", metric))
        assertEquals("75,2", ManualWeightEntry.example(metric))
        assertEquals("165,8", ManualWeightEntry.example(imperial))
    }

    @Test
    fun `manual weight saved after midnight is dated today in the settings zone`() {
        // The screen loaded its bundle on 18 March; the user saves at 00:30 Prague time on 19 March.
        val now = Instant.parse("2026-03-18T23:30:00Z").toEpochMilli()
        assertEquals(LocalDate.of(2026, 3, 19), ManualWeightEntry.localDate(now, prague))
    }

    // ------------------------------------------------------------------ H1-14

    @Test
    fun `speed elevation and stride follow the unit setting`() {
        assertEquals("28,4 km/h", metric.speed(7.9))
        assertEquals("17,7 mph", imperial.speed(7.9))
        assertEquals("—", metric.speed(null))
        assertEquals("1,12 m", metric.stride(1.12))
        assertEquals("3,67 ft", imperial.stride(1.12))
        assertEquals("-12 s/km", metric.paceDelta(-12.0))
        assertEquals("-19 s/mi", imperial.paceDelta(-12.0))
        assertEquals("+5 s/km", metric.paceDelta(5.0))
        // Review: the card shows the real pace, the adjusted pace and their difference next to each other, so the
        // difference is the difference of the two shown paces (300.4 s and 288.6 s are "5:00" and "4:49").
        assertEquals("5:00 /km", metric.pace(300.4))
        assertEquals("4:49 /km", metric.pace(288.6))
        assertEquals("-11 s/km", metric.paceDelta(300.4, 288.6))
        assertEquals("-12 s/km", metric.paceDelta(288.6 - 300.4), "the raw difference rounds to another number")
        assertEquals("8:03 /mi", imperial.pace(300.4))
        assertEquals("7:44 /mi", imperial.pace(288.6))
        assertEquals("-19 s/mi", imperial.paceDelta(300.4, 288.6))
        assertEquals("+11 s/km", metric.paceDelta(288.6, 300.4))
        // No difference has no direction.
        assertEquals("±0 s/km", metric.paceDelta(300.4, 300.2))
        assertEquals("±0 s/mi", imperial.paceDelta(0.2))

        assertEquals("mph", ActivityChannelUnits.unit(Channel.SPEED, imperial))
        assertEquals("km/h", ActivityChannelUnits.unit(Channel.SPEED, metric))
        assertEquals("ft", ActivityChannelUnits.unit(Channel.ELEVATION, imperial))
        assertEquals(listOf(28.44, null), ActivityChannelUnits.convert(Channel.SPEED, listOf(7.9, null), metric).map { it?.let { v -> Math.round(v * 100) / 100.0 } })
        assertEquals(820.21, ActivityChannelUnits.convert(Channel.ELEVATION, 250.0, imperial), 0.01)
        assertEquals(150.0, ActivityChannelUnits.convert(Channel.HEART_RATE, 150.0, imperial))
    }

    @Test
    fun `cursor panel shows speed and elevation in the user units`() {
        val p = TrackPoint(tMs = 0L, speedMps = 7.9, elevationM = 250.0, strideLengthM = 1.12)
        val m = ActivityView(listOf(p, p.copy(tMs = 1000L))).point(0, imperial).toMap()
        assertEquals("17,7 mph", m["Rychlost"])
        assertEquals("820 ft", m["Výška"])
        assertEquals("3,67 ft", m["Délka kroku"])
        val km = ActivityView(listOf(p, p.copy(tMs = 1000L))).point(0, metric).toMap()
        assertEquals("28,4 km/h", km["Rychlost"])
        assertEquals("250 m", km["Výška"])
    }

    // ------------------------------------------------------------------ H1-V09

    @Test
    fun `times are shown in the item zone and dates carry the year only outside this year`() {
        // A night in New York: 23:10-07:05 local time, not shifted to Prague.
        val sleepStart = Instant.parse("2026-03-13T03:10:00Z").toEpochMilli()
        assertEquals("23:10", metric.hourMinute(sleepStart, "America/New_York"))
        assertEquals("04:10", metric.hourMinute(sleepStart, null))
        assertEquals("12. 3. 23:10", metric.time(sleepStart, "America/New_York"))
        // Older than this year: the year is shown.
        val old = Instant.parse("2025-03-19T16:00:00Z").toEpochMilli()
        assertEquals("19. 3. 2025 17:00", metric.time(old))
        assertEquals("19. 3.", metric.date("2026-03-19"))
        assertEquals("19. 3. 2025", metric.date("2025-03-19"))
        assertEquals("—", metric.date(null as String?))
        // A shared activity without an exact time shows its day, never the raw ISO date.
        assertEquals("19. 3.", metric.timeOrDate(null, null, "2026-03-19"))
        assertEquals("19. 3. 17:00", metric.timeOrDate(Instant.parse("2026-03-19T16:00:00Z").toEpochMilli(), "Europe/Prague", "2026-03-19"))
    }

    @Test
    fun `daily totals show their day instead of a measurement time`() {
        // Garmin stores the step total with the day's UTC midnight (01:00 in Prague).
        val utcMidnight = Instant.parse("2026-03-20T00:00:00Z").toEpochMilli()
        assertEquals("Za den 20. 3.", MeasuredAt.label(MetricType.STEPS, utcMidnight, "2026-03-20", "Europe/Prague", metric))
        assertEquals("Za den 20. 3.", MeasuredAt.label(MetricType.BODY_BATTERY, utcMidnight, null, "Europe/Prague", metric))
        val weighing = Instant.parse("2026-03-20T06:07:00Z").toEpochMilli()
        assertEquals("Měřeno 20. 3. 07:07", MeasuredAt.label(MetricType.WEIGHT, weighing, "2026-03-20", "Europe/Prague", metric))
        assertTrue(MeasuredAt.isDailyTotal(MetricType.RESTING_HEART_RATE))
    }
}
