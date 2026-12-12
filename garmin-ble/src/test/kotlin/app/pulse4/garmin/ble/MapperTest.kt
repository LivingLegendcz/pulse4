package app.pulse4.garmin.ble

import app.pulse4.domain.MetricType
import app.pulse4.domain.Provider
import app.pulse4.domain.Quality
import app.pulse4.fit.FitHealthImporter
import app.pulse4.fit.FitHealthResult
import app.pulse4.fit.FitHealth
import app.pulse4.fit.StepSample
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class MapperTest {
    private val zone = "Europe/Prague"

    private fun health(bytes: ByteArray) = assertIs<FitHealthResult.Ok>(FitHealthImporter.parse(bytes)).health

    @Test fun `monitoring maps heart rate buckets, steps, resting hr and stress`() {
        val obs = GarminDirectMapper.map(health(FitFixtures.monitoring()), "acc", zone, "FR265")
        assertTrue(obs.all { it.provider == Provider.GARMIN_DIRECT && it.origin == "FR265" })
        val hr = obs.filter { it.type == MetricType.HEART_RATE }.sortedBy { it.startUtcMs }
        // 61, 63, 65 v prvním 15min okně (timestamp_16 dopočítán), 90 v okně o 30 min později.
        assertEquals(2, hr.size)
        assertEquals(63.0, hr[0].value)
        assertEquals(90.0, hr[1].value)
        val steps = obs.single { it.type == MetricType.STEPS }
        assertEquals(2500.0 + 800.0, steps.value)
        assertEquals("2026-12-12", steps.localDate)
        assertEquals(52.0, obs.single { it.type == MetricType.RESTING_HEART_RATE }.value)
        val stress = obs.filter { it.type == MetricType.STRESS }
        assertEquals(listOf(35.0), stress.map { it.value })
    }

    @Test fun `sleep window excludes awake before and after and counts awakenings`() {
        val obs = GarminDirectMapper.map(health(FitFixtures.sleep()), "acc", zone, null).associateBy { it.type }
        assertEquals((40 + 20 + 15) * 60.0, obs.getValue(MetricType.SLEEP_DURATION).value)
        assertEquals(20 * 60.0, obs.getValue(MetricType.SLEEP_DEEP).value)
        assertEquals(40 * 60.0, obs.getValue(MetricType.SLEEP_LIGHT).value)
        assertEquals(15 * 60.0, obs.getValue(MetricType.SLEEP_REM).value)
        assertEquals(2 * 60.0, obs.getValue(MetricType.SLEEP_AWAKE).value)
        assertEquals(1.0, obs.getValue(MetricType.SLEEP_AWAKE_COUNT).value)
        assertEquals(82.0, obs.getValue(MetricType.SLEEP_SCORE).value)
        val d = obs.getValue(MetricType.SLEEP_DURATION)
        assertEquals(GarminTime.toEpochMs(FitFixtures.night + 5 * 60), d.startUtcMs)
        assertEquals("2026-12-12", d.localDate) // den probuzení v Praze
    }

    @Test fun `hrv prefers watch summary over own average`() {
        val obs = GarminDirectMapper.map(health(FitFixtures.hrv()), "acc", zone, null).single { it.type == MetricType.HRV }
        assertEquals(48.0, obs.value)
        assertEquals(Quality.OK, obs.quality)
        val noSummary = health(FitFixtures.hrv()).copy(hrvSummary = null)
        val own = GarminDirectMapper.map(noSummary, "acc", zone, null).single { it.type == MetricType.HRV }
        assertEquals(50.0, own.value)
        assertEquals(Quality.ESTIMATED, own.quality)
    }

    @Test fun `ids are deterministic so re-sync overwrites instead of duplicating`() {
        val a = GarminDirectMapper.map(health(FitFixtures.monitoring()), "acc", zone, null).map { it.id }
        val b = GarminDirectMapper.map(health(FitFixtures.monitoring()), "acc", zone, null).map { it.id }
        assertEquals(a, b)
        assertEquals(a.size, a.toSet().size)
    }

    @Test fun `steps merge keeps the higher cumulative day total`() {
        val day = 1_765_530_000_000L
        val h1 = FitHealth(info = null, stepSamples = listOf(StepSample(day, 6, 5000)))
        val h2 = FitHealth(info = null, stepSamples = listOf(StepSample(day - 3_600_000, 6, 3000)))
        val newer = GarminDirectMapper.map(h1, "a", zone, null).single()
        val older = GarminDirectMapper.map(h2, "a", zone, null).single()
        assertEquals(newer.id, older.id)
        assertEquals(5000.0, GarminDirectMerge.merge(newer, older).value)
        assertEquals(5000.0, GarminDirectMerge.merge(older, newer).value)
        assertEquals(3000.0, GarminDirectMerge.merge(null, older).value)
    }
}
