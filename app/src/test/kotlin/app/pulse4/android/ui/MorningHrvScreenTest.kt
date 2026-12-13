package app.pulse4.android.ui

import app.pulse4.domain.MetricObservation
import app.pulse4.domain.MetricType
import app.pulse4.domain.Provider
import app.pulse4.domain.Quality
import java.time.LocalDate
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals

class MorningHrvScreenTest {
    private val zone = ZoneId.of("Europe/Prague")

    private fun obs(id: String, start: Long, value: Double, localDate: String?, quality: Quality = Quality.OK, deleted: Boolean = false) =
        MetricObservation(
            id = id, provider = Provider.BLE_HEART_RATE, accountId = "ble-local", externalId = null,
            type = MetricType.HRV_MORNING, startUtcMs = start, endUtcMs = start + 180_000, value = value,
            zoneId = zone.id, localDate = localDate, quality = quality, deleted = deleted,
        )

    @Test fun `one value per day prefers ok quality and the latest measurement`() {
        val d1 = LocalDate.of(2026, 12, 10)
        val d1Start = d1.atStartOfDay(zone).toInstant().toEpochMilli()
        val rows = listOf(
            obs("a", d1Start + 6 * 3_600_000L, 50.0, d1.toString()),
            obs("b", d1Start + 7 * 3_600_000L, 55.0, d1.toString()),
            obs("c", d1Start + 8 * 3_600_000L, 20.0, d1.toString(), quality = Quality.SUSPECT),
            obs("d", d1Start + 9 * 3_600_000L, 99.0, d1.toString(), deleted = true),
        )
        assertEquals(mapOf(d1 to 55.0), dailyValues(rows, zone))
    }

    @Test fun `estimated beats suspect when no ok measurement exists`() {
        val d = LocalDate.of(2026, 12, 9)
        val start = d.atStartOfDay(zone).toInstant().toEpochMilli() + 6 * 3_600_000L
        val rows = listOf(
            obs("e", start, 48.0, d.toString(), quality = Quality.ESTIMATED),
            obs("s", start + 3_600_000L, 30.0, d.toString(), quality = Quality.SUSPECT),
        )
        assertEquals(mapOf(d to 48.0), dailyValues(rows, zone))
    }

    @Test fun `suspect only day still counts and missing local date falls back to zone`() {
        val d2 = LocalDate.of(2026, 12, 11)
        // 23:30 UTC 10. 12. = 00:30 v Praze 11. 12.
        val start = LocalDate.of(2026, 12, 10).atStartOfDay(ZoneId.of("UTC")).toInstant().toEpochMilli() + 23 * 3_600_000L + 1_800_000L
        val rows = listOf(obs("s", start, 42.0, null, quality = Quality.SUSPECT))
        assertEquals(mapOf(d2 to 42.0), dailyValues(rows, zone))
    }
}
