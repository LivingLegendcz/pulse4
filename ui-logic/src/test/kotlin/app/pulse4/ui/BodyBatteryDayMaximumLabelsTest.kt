package app.pulse4.ui

import app.pulse4.domain.MetricObservation
import app.pulse4.domain.MetricType
import app.pulse4.domain.Provider
import app.pulse4.domain.Reading
import app.pulse4.provider.SyncArea
import app.pulse4.sharing.Field
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs

/**
 * Regrese ke zbytku dávky 2: denní hodnotou Body Battery je denní maximum (integrace 2e7f23a), popisky ji proto nesmí
 * nazývat „poslední hodnotou“ a karta Dnes ani sdílené pole nesmí ukazovat večerní zbytek.
 */
class BodyBatteryDayMaximumLabelsTest {
    private fun bb(id: String, hour: Int, value: Double): MetricObservation {
        val t = 1_773_900_000_000L + hour * 3_600_000L
        return MetricObservation(id, Provider.GARMIN_DIRECT, "acc", null, MetricType.BODY_BATTERY, t, t + 3_599_999L, value, "Europe/Prague", "2026-03-19")
    }

    @Test
    fun `the day value of Body Battery is the maximum and is labelled so`() {
        assertEquals(Agg.MAX, Aggregation.of(MetricType.BODY_BATTERY))
        val day = listOf(bb("h7", 7, 88.0), bb("h14", 14, 55.0), bb("h22", 22, 18.0))
        val card = TodayCards.build(day, mapOf(SyncArea.BODY_BATTERY to 1L)).single { it.key == "bb" }
        assertEquals("Body Battery (denní maximum)", card.title)
        assertEquals("88", assertIs<Reading.Value<String>>(card.reading).value)

        val label = Labels.field.getValue(Field.BB_LAST)
        assertEquals("Body Battery: denní maximum", label)
        for (wrong in listOf("posledn", "aktuáln", "last")) assertFalse(wrong in label.lowercase(), label)
    }
}
