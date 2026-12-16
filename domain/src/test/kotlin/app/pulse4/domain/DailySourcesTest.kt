package app.pulse4.domain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class DailySourcesTest {
    private fun row(id: String, provider: Provider, startMs: Long, value: Double) = MetricObservation(
        id = id, provider = provider, accountId = "a", externalId = id, type = MetricType.RESTING_HEART_RATE,
        startUtcMs = startMs, value = value, zoneId = "UTC", localDate = "2026-11-18",
    )

    @Test
    fun `the first provider in the order wins whatever the time of its sample`() {
        val rows = listOf(row("w", Provider.WITHINGS_API, 2_000, 44.0), row("d", Provider.GARMIN_DIRECT, 1_000, 51.0))
        assertEquals("d", DailySources.summaryOf(rows)?.id)
    }

    @Test
    fun `the cloud connector is preferred over the watch-direct copy of the same day`() {
        val rows = listOf(row("d", Provider.GARMIN_DIRECT, 1_000, 51.0), row("g", Provider.GARMIN_PERSONAL, 500, 52.0))
        assertEquals(listOf("g"), DailySources.ofPreferredProvider(rows).map { it.id })
    }

    @Test
    fun `no samples give no summary`() {
        assertNull(DailySources.summaryOf(emptyList()))
    }
}
