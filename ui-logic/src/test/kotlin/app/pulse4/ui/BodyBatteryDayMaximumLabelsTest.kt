package app.pulse4.ui

import app.pulse4.domain.MetricObservation
import app.pulse4.domain.MetricType
import app.pulse4.domain.Provider
import app.pulse4.domain.Reading
import app.pulse4.domain.WatchWindows
import app.pulse4.provider.SyncArea
import app.pulse4.sharing.Field
import app.pulse4.sharing.OwnerDayAssembler
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Regrese ke zbytku dávky 2: denní hodnotou Body Battery je denní maximum (integrace 2e7f23a), popisky ji proto nesmí
 * nazývat „poslední hodnotou“. Karta Dnes ukazuje stav přímo z hodinek vždy s časem měření a s denním maximem.
 */
class BodyBatteryDayMaximumLabelsTest {
    private fun bb(id: String, hoursAfterSeven: Int, value: Double): MetricObservation {
        val t = 1_773_900_000_000L + hoursAfterSeven * 3_600_000L
        return MetricObservation(id, Provider.GARMIN_DIRECT, "acc", null, MetricType.BODY_BATTERY, t, t + 3_599_999L, value, "Europe/Prague", "2026-03-19")
    }

    private val fmt = Fmt(ZoneId.of("Europe/Prague"), clock = Clock.fixed(Instant.parse("2026-03-19T20:00:00Z"), ZoneOffset.UTC))

    private fun card(day: List<MetricObservation>, key: String = "bb"): Pair<String, String?> =
        TodayCards.build(day, emptyMap(), fmt).single { it.key == key }.let { assertIs<Reading.Value<String>>(it.reading).value to it.measuredLabel }

    @Test
    fun `Body Battery read from the watch shows the last sample and the day maximum next to it`() {
        val evening = bb("h18", 11, 27.4).let { it.copy(origin = WatchWindows.tag("Fenix 7 #1", 26.0, it.startUtcMs + 14 * 60_000L)) }
        val time = fmt.time(evening.startUtcMs + 14 * 60_000L)
        assertEquals("26" to "Měřeno $time · nejvíc dnes 88", card(listOf(bb("h7", 0, 88.0), evening)))
        // První den čtení: hodinky předaly jen odpoledne, denní maximum se nezná a nikam se nezapočítá.
        val afternoon = listOf(bb("h16", 9, 31.0), evening)
        assertEquals("26" to "Měřeno $time", card(afternoon))
        assertNull(Aggregation.value(MetricType.BODY_BATTERY, afternoon))
        val shared = OwnerDayAssembler.assemble(LocalDate.parse("2026-03-19"), afternoon).values
        assertFalse(Field.BB_LAST in shared)
        assertTrue(Field.BB_SERIES in shared)
    }

    @Test
    fun `stress averaged from a part of the day says since when and yields to the account value`() {
        val windows = listOf(bb("s16", 9, 40.0), bb("s17", 10, 34.0)).map { it.copy(type = MetricType.STRESS) }
        assertEquals("37" to "Průměr dnes od ${fmt.hourMinute(windows.first().startUtcMs)}", card(windows, "stress"))
        val account = windows.first().copy(id = "cloud", provider = Provider.GARMIN_PERSONAL, value = 38.0)
        assertEquals("38" to "Za den 19. 3.", card(windows + account, "stress"))
    }

    @Test
    fun `the day value of Body Battery is the maximum and is labelled so`() {
        assertEquals(Agg.MAX, Aggregation.of(MetricType.BODY_BATTERY))
        val day = listOf(bb("h7", 0, 88.0), bb("h14", 7, 55.0), bb("h22", 15, 18.0))
        val card = card(listOf(day.first().copy(provider = Provider.GARMIN_PERSONAL)))
        assertEquals("88" to "Nejvyšší za den 19. 3.", card)

        val label = Labels.field.getValue(Field.BB_LAST)
        assertEquals("Body Battery: denní maximum", label)
        for (wrong in listOf("posledn", "aktuáln", "last")) assertFalse(wrong in label.lowercase(), label)
    }
}
