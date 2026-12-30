package app.pulse4.domain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class HealthSnapshotsTest {
    private val start = 1_797_100_000_000L

    private fun row(provider: Provider, startMs: Long, value: Double, origin: String?) = MetricObservation(
        id = "$provider-$startMs", provider = provider, accountId = "acc", externalId = null, type = MetricType.HEALTH_SNAPSHOT,
        startUtcMs = startMs, endUtcMs = startMs + 120_000, value = value, zoneId = "Europe/Prague", localDate = "2026-12-12", origin = origin,
    )

    @Test fun `snapshot survives storing and copies from watch and account become one`() {
        val watch = HealthSnapshot(start, start + 120_000, SnapshotReading(81.0, 76.0, 85.0), stress = SnapshotReading(20.0), rmssdMs = 42.0)
        val fromWatch = row(Provider.GARMIN_DIRECT, start, 81.0, HealthSnapshots.origin("Watch | 7", watch))
        assertEquals(listOf(watch), HealthSnapshots.read(listOf(fromWatch)))

        val fromAccount = row(Provider.GARMIN_PERSONAL, start + 1_000, 81.0, "garmin:value=avgValue:spo2=97.0:sdrr=60.0")
        val next = row(Provider.GARMIN_DIRECT, start + 125_000, 70.0, null)
        val read = HealthSnapshots.read(listOf(next, fromAccount, fromWatch))
        assertEquals(listOf(70.0, 81.0), read.map { it.heartRate.average })
        assertEquals(watch.copy(endMs = start + 121_000, spo2 = SnapshotReading(97.0), sdrrMs = 60.0), read.last())
    }

    @Test fun `nonsense numbers are left out`() {
        val s = HealthSnapshots.read(listOf(row(Provider.GARMIN_PERSONAL, start, 60.0, "stress=-1.0:spo2=0.0:rmssd=NaN"))).single()
        assertEquals(HealthSnapshot(start, start + 120_000, SnapshotReading(60.0)), s)
        assertTrue(HealthSnapshots.read(listOf(row(Provider.GARMIN_PERSONAL, start, 0.0, null))).isEmpty())
    }
}
