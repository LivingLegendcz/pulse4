package app.pulse4.brand

import app.pulse4.domain.Activity
import app.pulse4.domain.DailySources
import app.pulse4.domain.MetricType
import app.pulse4.domain.Provider
import app.pulse4.domain.Sport
import app.pulse4.domain.WatchWindows
import app.pulse4.withings.HcSleep
import app.pulse4.withings.HcSleepStage
import app.pulse4.withings.HcStage
import java.time.LocalDate
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BrandWatchMapperTest {
    private val zone = "Europe/Prague"
    private val day = LocalDate.of(2026, 12, 20)
    private val source = BrandSource("watch-1", "Polar Vantage V3")
    private fun at(h: Int, m: Int = 0, date: LocalDate = day) = date.atTime(h, m).atZone(ZoneId.of(zone)).toInstant().toEpochMilli()
    private fun rows(data: BrandWatchData) = BrandWatchMapper.rows(data, Provider.POLAR_DIRECT, source, zone)

    @Test
    fun `day, night and samples become rows of the brand`() {
        val start = at(23, 0, day.minusDays(1))
        val night = HcSleep("", start, at(7), null, listOf(HcSleepStage(HcStage.DEEP, start, at(1)), HcSleepStage(HcStage.LIGHT, at(1), at(7))))
        val rows = rows(
            BrandWatchData(
                days = listOf(BrandDay(day, steps = 9_000, distanceM = 6_500.0, activeKcal = 420.0, totalKcal = 2_300.0)),
                sleep = listOf(night),
                nights = listOf(BrandNight(day, restingHeartRate = 48.0, hrvMs = 62.0, respirationPerMin = 14.2)),
                heartRate = (0 until 15).map { BrandSample(at(10, it), 70.0 + it) },
                temperature = listOf(BrandSample(at(3), 33.4)),
            ),
        )
        val byType = rows.groupBy { it.type }
        assertEquals(9_000.0, byType.getValue(MetricType.STEPS).single().value)
        assertEquals(8 * 3_600.0, byType.getValue(MetricType.SLEEP_DURATION).single().value)
        assertEquals(start, byType.getValue(MetricType.HRV).single().startUtcMs)
        assertEquals(77.0, byType.getValue(MetricType.HEART_RATE).single().value)
        assertEquals(33.4, byType.getValue(MetricType.TEMPERATURE).single().value)
        assertTrue(rows.all { it.provider == Provider.POLAR_DIRECT && it.accountId == "watch-1" && it.localDate == "2026-12-20" })
        assertEquals(rows.size, rows.map { it.id }.toSet().size)
        assertTrue(rows.all { it.origin.orEmpty().startsWith("Polar Vantage V3") })
        assertTrue(WatchWindows.isWindow(byType.getValue(MetricType.HEART_RATE).single()))
        assertEquals(rows.map { it.id }, rows(BrandWatchData(days = listOf(BrandDay(day, 9_000, 6_500.0, 420.0, 2_300.0)), sleep = listOf(night), nights = listOf(BrandNight(day, 48.0, 62.0, 14.2)), heartRate = listOf(BrandSample(at(10), 70.0)), temperature = listOf(BrandSample(at(3), 33.4)))).map { it.id })
    }

    @Test
    fun `missing and impossible values leave no row`() {
        val rows = rows(
            BrandWatchData(
                days = listOf(BrandDay(day, steps = 0, activeKcal = Double.NaN)), nights = listOf(BrandNight(day, restingHeartRate = 255.0, hrvMs = 0.0)),
                heartRate = listOf(BrandSample(at(9), 0.0)), spo2 = listOf(BrandSample(at(9), 0.0)),
            ),
        )
        assertEquals(emptyList(), rows)
    }

    @Test
    fun `an activity gets the number of the brand and nonsense is refused`() {
        val a = Activity("", Provider.MANUAL, "", "2026-12-20/180000", Sport.RUNNING, at(18), zone, 1_800.0)
        val mapped = BrandWatchMapper.activity(SourceBrand.POLAR, source, a)!!
        assertEquals("polar-2026-12-20/180000", mapped.id)
        assertEquals(Provider.POLAR_DIRECT to "watch-1", mapped.provider to mapped.accountId)
        assertNull(BrandWatchMapper.activity(SourceBrand.POLAR, source, a.copy(totalTimeS = 0.0)))
        assertNull(BrandWatchMapper.activity(SourceBrand.POLAR, source, a.copy(externalId = null)))
    }

    @Test
    fun `every provider has its place in the order`() = assertTrue(SourceBrand.entries.all { it.provider in DailySources.PROVIDER_ORDER })
}
