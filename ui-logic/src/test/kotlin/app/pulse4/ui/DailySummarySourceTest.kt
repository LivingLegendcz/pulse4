package app.pulse4.ui

import app.pulse4.domain.MetricObservation
import app.pulse4.domain.MetricType
import app.pulse4.domain.Provider
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals

/** One defined source per day for daily summaries that two device families compute differently. */
class DailySummarySourceTest {
    private fun row(type: MetricType, id: String, provider: Provider, startIso: String, value: Double) = MetricObservation(
        id = id, provider = provider, accountId = "a", externalId = id, type = type,
        startUtcMs = Instant.parse(startIso).toEpochMilli(), value = value, zoneId = "Europe/Prague", localDate = "2026-11-18",
    )

    // Garmin stamps the day's resting heart rate 00:00 UTC; Withings stamps the minimum of one sleep with its start.
    @Test
    fun `the source of the day's resting heart rate does not depend on bedtime`() {
        val t = MetricType.RESTING_HEART_RATE
        val garmin = row(t, "g", Provider.GARMIN_PERSONAL, "2026-11-18T00:00:00Z", 52.0)
        val asleepBeforeMidnightUtc = row(t, "w1", Provider.WITHINGS_API, "2026-11-17T22:10:00Z", 44.0)
        val asleepAfterMidnightUtc = row(t, "w2", Provider.WITHINGS_API, "2026-11-18T00:30:00Z", 44.0)

        val early = Aggregation.value(t, listOf(garmin, asleepBeforeMidnightUtc))
        val late = Aggregation.value(t, listOf(garmin, asleepAfterMidnightUtc))

        assertEquals(early, late, "same two devices, same readings; only the bedtime differs")
        assertEquals(52.0, late)
    }

    @Test
    fun `sleep stages follow the same source as the summed sleep duration`() {
        val garmin = row(MetricType.SLEEP_DEEP, "g", Provider.GARMIN_PERSONAL, "2026-11-17T21:00:00Z", 5400.0)
        val withings = row(MetricType.SLEEP_DEEP, "w", Provider.WITHINGS_API, "2026-11-17T23:00:00Z", 7200.0)
        assertEquals(5400.0, Aggregation.value(MetricType.SLEEP_DEEP, listOf(garmin, withings)))
    }

    @Test
    fun `a single source still gives its last sample of the day`() {
        val t = MetricType.RESTING_HEART_RATE
        val night = row(t, "w1", Provider.WITHINGS_API, "2026-11-17T22:10:00Z", 44.0)
        val nap = row(t, "w2", Provider.WITHINGS_API, "2026-11-18T13:00:00Z", 50.0)
        assertEquals(50.0, Aggregation.value(t, listOf(nap, night)))
    }

    @Test
    fun `the last weighing of the day wins whatever its source`() {
        val t = MetricType.WEIGHT
        val morning = row(t, "w", Provider.WITHINGS_API, "2026-11-18T06:00:00Z", 80.0)
        val evening = row(t, "m", Provider.MANUAL, "2026-11-18T19:00:00Z", 81.0)
        assertEquals(81.0, Aggregation.value(t, listOf(morning, evening)))
    }
}

/**
 * E-V03 (zbytek): sdílený den bere denní souhrny stejným pravidlem jako vlastníkův souhrn. Dřív `OwnerDayAssembler`
 * posílal klidový tep a skóre spánku jako poslední vzorek napříč zdroji, takže příjemce viděl Withings (minimum tepu
 * spánku), zatímco vlastník Garmin (klidový tep dne).
 */
class SharedDaySummarySourceTest {
    private val date = java.time.LocalDate.parse("2026-11-18")

    private fun row(type: MetricType, id: String, provider: Provider, startIso: String, value: Double) = MetricObservation(
        id = id, provider = provider, accountId = "a", externalId = id, type = type,
        startUtcMs = Instant.parse(startIso).toEpochMilli(), value = value, zoneId = "Europe/Prague", localDate = "2026-11-18",
    )

    private fun shared(rows: List<MetricObservation>, field: app.pulse4.sharing.Field): Double? =
        (app.pulse4.sharing.OwnerDayAssembler.assemble(date, rows).values[field] as? kotlinx.serialization.json.JsonPrimitive)
            ?.content?.toDouble()

    @Test
    fun `the shared resting heart rate is the owner's value of the day`() {
        val t = MetricType.RESTING_HEART_RATE
        val rows = listOf(
            row(t, "g", Provider.GARMIN_PERSONAL, "2026-11-18T00:00:00Z", 52.0),
            row(t, "w", Provider.WITHINGS_API, "2026-11-18T00:30:00Z", 44.0),
        )

        assertEquals(52.0, shared(rows, app.pulse4.sharing.Field.HR_DAILY))
        assertEquals(Aggregation.value(t, rows), shared(rows, app.pulse4.sharing.Field.HR_DAILY))
    }

    @Test
    fun `the shared sleep score is the owner's value of the day`() {
        val t = MetricType.SLEEP_SCORE
        val rows = listOf(
            row(t, "g", Provider.GARMIN_PERSONAL, "2026-11-17T21:30:00Z", 81.0),
            row(t, "w", Provider.WITHINGS_API, "2026-11-17T23:10:00Z", 64.0),
        )

        assertEquals(81.0, shared(rows, app.pulse4.sharing.Field.SLEEP_SCORE))
        assertEquals(Aggregation.value(t, rows), shared(rows, app.pulse4.sharing.Field.SLEEP_SCORE))
    }

    @Test
    fun `one source keeps its last sample in the shared day as on the owner's dashboard`() {
        val t = MetricType.RESTING_HEART_RATE
        val rows = listOf(
            row(t, "w2", Provider.WITHINGS_API, "2026-11-18T13:00:00Z", 50.0),
            row(t, "w1", Provider.WITHINGS_API, "2026-11-17T22:10:00Z", 44.0),
        )

        assertEquals(50.0, shared(rows, app.pulse4.sharing.Field.HR_DAILY))
        assertEquals(Aggregation.value(t, rows), shared(rows, app.pulse4.sharing.Field.HR_DAILY))
    }
}
