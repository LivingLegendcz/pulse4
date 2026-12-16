package app.pulse4.garmin

import app.pulse4.domain.MetricType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * Noční a denní souhrny Garmin Personal mají jeden řádek na (metrika, calendarDate). Garmin noc po dopočítání nebo
 * po ruční úpravě vrací s jiným začátkem a jeho `id` spánku je roven začátku (docs/samples/sleep.json), takže klíč
 * podle `id` by téže noci založil druhý řádek. Specifikace se čtou z produkčního assetu.
 */
class GarminNightKeyTest {
    private val cfg = GarminEndpointsConfig.parse(java.io.File("../app/src/main/assets/garmin_endpoints.json").readText())
    private fun spec(metric: MetricType) = cfg.endpoints.first { it.metric == metric && !it.fallback }

    private val firstStart = 1_736_897_964_000L // 2025-01-14T23:39:24Z
    private val end = 1_736_924_405_000L

    private fun sleepBody(startMs: Long, endMs: Long, seconds: Int, date: String = "2025-01-15") =
        """[{"id": $startMs, "calendarDate": "$date", "sleepTimeSeconds": $seconds, "deepSleepSeconds": 5000,
             "lightSleepSeconds": 15000, "remSleepSeconds": 6000, "awakeSleepSeconds": 600, "awakeCount": 2,
             "napTimeSeconds": 0, "averageRespirationValue": 14.0, "sleepScores": {"overall": {"value": 81}},
             "sleepStartTimestampGMT": $startMs, "sleepEndTimestampGMT": $endMs}]"""

    private fun map(metric: MetricType, body: String) = ResponseMapper.map(spec(metric), body, "acc", "Europe/Prague").items.single()

    @Test fun `revised sleep start of the same night keeps the same observation id`() {
        val first = map(MetricType.SLEEP_DURATION, sleepBody(firstStart, end, 26_000))
        val revised = map(MetricType.SLEEP_DURATION, sleepBody(firstStart - 25 * 60_000L, end, 27_500))
        assertEquals(first.localDate, revised.localDate)
        assertEquals(first.id, revised.id, "same night (calendarDate 2025-01-15) must upsert one row, not add a second one")
        assertEquals(27_500.0, revised.value)
    }

    @Test fun `every metric of the night summary is keyed by metric and calendar date`() {
        val nightMetrics = cfg.endpoints.filter { it.area == app.pulse4.provider.SyncArea.SLEEP }.map { it.metric }.distinct()
        assertTrue(nightMetrics.size >= 9, "asset lists the whole sleep family: $nightMetrics")
        val ids = HashSet<String>()
        for (metric in nightMetrics) {
            val a = map(metric, sleepBody(firstStart, end, 26_000))
            val b = map(metric, sleepBody(firstStart - 40 * 60_000L, end + 10 * 60_000L, 28_000))
            assertEquals(a.id, b.id, "$metric of one night keeps one id when the window is revised")
            assertEquals(GarminDayKeys.id("acc", metric, "2025-01-15"), a.id)
            assertTrue(ids.add(a.id), "ids of different metrics of the night must differ")
        }
    }

    @Test fun `two different nights never share an id`() {
        val a = map(MetricType.SLEEP_DURATION, sleepBody(firstStart, end, 26_000, date = "2025-01-15"))
        val b = map(MetricType.SLEEP_DURATION, sleepBody(firstStart + 86_400_000L, end + 86_400_000L, 26_000, date = "2025-01-16"))
        assertNotEquals(a.id, b.id)
    }

    @Test fun `recomputed nightly HRV summary keeps the id of its night`() {
        fun body(created: String, avg: Int) = """{"hrvSummaries":[{"calendarDate":"2025-01-15","createTimeStamp":"$created","lastNightAvg":$avg}]}"""
        val first = map(MetricType.HRV, body("2025-01-15T06:10:00.0", 48))
        val recomputed = map(MetricType.HRV, body("2025-01-15T09:45:00.0", 51))
        assertEquals(first.id, recomputed.id)
        assertEquals(GarminDayKeys.id("acc", MetricType.HRV, "2025-01-15"), first.id)
    }

    @Test fun `measurements that are not daily summaries keep their time based id`() {
        val spec = spec(MetricType.WEIGHT)
        fun body(ts: String) = """{"dailyWeightSummaries":[{"summaryDate":"2025-01-15","latestWeight":{"timestampGMT":"$ts","weight":80500}}]}"""
        val morning = ResponseMapper.map(spec, body("2025-01-15T06:00:00.0"), "acc", "Europe/Prague").items.single()
        val evening = ResponseMapper.map(spec, body("2025-01-15T19:00:00.0"), "acc", "Europe/Prague").items.single()
        assertNotEquals(morning.id, evening.id, "two weigh-ins of one day are two measurements")
    }
}
