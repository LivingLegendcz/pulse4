package app.pulse4.domain

import kotlin.test.Test
import kotlin.test.assertEquals

class SleepWindowsTest {
    private fun sleep(id: String, startMs: Long, endMs: Long?, seconds: Double) = MetricObservation(
        id = id, provider = Provider.GARMIN_PERSONAL, accountId = "acc", externalId = null, type = MetricType.SLEEP_DURATION,
        startUtcMs = startMs, endUtcMs = endMs, value = seconds, zoneId = "UTC", localDate = "2025-01-15",
    )

    private val hour = 3_600_000L

    @Test fun `overlapping windows of one night collapse to the longest one`() {
        val tentative = sleep("a", 2 * hour, 9 * hour, 24_000.0)
        val revised = sleep("b", 1 * hour, 9 * hour, 27_500.0)
        assertEquals(listOf(revised), SleepWindows.distinctNights(listOf(tentative, revised)))
        assertEquals(listOf(revised), SleepWindows.distinctNights(listOf(revised, tentative)))
    }

    @Test fun `separate sleeps of one day are all kept`() {
        val night = sleep("night", 0, 7 * hour, 24_000.0)
        val nap = sleep("nap", 13 * hour, 14 * hour, 3_000.0)
        assertEquals(listOf(night, nap), SleepWindows.distinctNights(listOf(nap, night)))
    }

    @Test fun `windows that only touch are two sleeps`() {
        val first = sleep("first", 0, 3 * hour, 10_000.0)
        val second = sleep("second", 3 * hour, 7 * hour, 14_000.0)
        assertEquals(2, SleepWindows.distinctNights(listOf(first, second)).size)
    }

    @Test fun `chain of overlapping windows is one night`() {
        val a = sleep("a", 0, 4 * hour, 14_000.0)
        val b = sleep("b", 3 * hour, 8 * hour, 17_000.0)
        val c = sleep("c", 7 * hour, 9 * hour, 7_000.0)
        assertEquals(listOf(b), SleepWindows.distinctNights(listOf(a, b, c)))
    }

    @Test fun `equal windows prefer the higher value and rows without an end are never merged`() {
        val low = sleep("x", 0, 7 * hour, 20_000.0)
        val high = sleep("y", 0, 7 * hour, 21_000.0)
        assertEquals(listOf(high), SleepWindows.distinctNights(listOf(low, high)))
        val pointA = sleep("p1", 5 * hour, null, 100.0)
        val pointB = sleep("p2", 5 * hour, null, 200.0)
        assertEquals(2, SleepWindows.distinctNights(listOf(pointA, pointB)).size)
    }
}
