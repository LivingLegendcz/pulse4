package app.pulse4.garmin

import app.pulse4.domain.MetricObservation
import app.pulse4.domain.MetricType
import app.pulse4.provider.AreaState
import app.pulse4.provider.AreaStateStore
import app.pulse4.provider.HttpGateway
import app.pulse4.provider.HttpResponse
import app.pulse4.provider.SyncArea
import app.pulse4.provider.SyncEngine
import java.time.LocalDate
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Klouzavé okno: hodinky nahrávají do cloudu Garminu jen při synchronizaci s Garmin Connect. Když k ní dojde později,
 * než je překryv kurzoru, musí se dříve stažené (dílčí nebo prázdné) dny přečíst znovu. Produkční fetcher, mapper
 * a SyncEngine se specifikacemi z produkčního assetu; nahrazuje se jen HTTP.
 */
class GarminRollingWindowTest {
    private val cfg = GarminEndpointsConfig.parse(java.io.File("../app/src/main/assets/garmin_endpoints.json").readText())
    private val day10: LocalDate = LocalDate.of(2026, 12, 10)
    private fun at(d: LocalDate, h: Int, min: Int = 0) =
        d.atStartOfDay(ZoneOffset.UTC).plusHours(h.toLong()).plusMinutes(min.toLong()).toInstant().toEpochMilli()

    private class Cloud : HttpGateway {
        val steps = HashMap<LocalDate, Int>()
        val sleepSeconds = HashMap<LocalDate, Int>()
        val gets = ArrayList<String>()
        override fun postForm(url: String, form: Map<String, String>, headers: Map<String, String>) = HttpResponse(200, emptyMap(), "tok")
        override fun get(url: String, headers: Map<String, String>): HttpResponse {
            gets += url
            return when {
                url.contains("/steps/daily/") -> {
                    val parts = url.substringAfter("/steps/daily/").split('/')
                    val from = LocalDate.parse(parts[0])
                    val to = LocalDate.parse(parts[1])
                    val body = steps.filterKeys { !it.isBefore(from) && !it.isAfter(to) }.toSortedMap()
                        .entries.joinToString(",", "[", "]") { (d, n) -> """{"calendarDate":"$d","totalSteps":$n}""" }
                    HttpResponse(200, emptyMap(), body)
                }
                url.contains("/sleep-service/sleep/dailySleep?date=") -> {
                    val date = LocalDate.parse(url.substringAfter("date="))
                    val seconds = sleepSeconds[date] ?: return HttpResponse(200, emptyMap(), "")
                    val endMs = date.atStartOfDay(ZoneOffset.UTC).plusHours(6).toInstant().toEpochMilli()
                    val startMs = endMs - seconds * 1000L
                    HttpResponse(200, emptyMap(), """{"id":$startMs,"calendarDate":"$date","sleepTimeSeconds":$seconds,
                        "sleepStartTimestampGMT":$startMs,"sleepEndTimestampGMT":$endMs}""")
                }
                else -> HttpResponse(200, emptyMap(), "")
            }
        }
        fun sleepRequests(): List<LocalDate> = gets.filter { it.contains("dailySleep?date=") }.map { LocalDate.parse(it.substringAfter("date=")) }
    }

    private class States : AreaStateStore {
        val map = HashMap<SyncArea, AreaState>()
        override fun get(area: SyncArea) = map[area] ?: AreaState()
        override fun put(area: SyncArea, state: AreaState) { map[area] = state }
    }

    private class Harness(cfg: GarminEndpointsConfig, startMs: Long) {
        var now = startMs
        val cloud = Cloud()
        val stored = HashMap<String, MetricObservation>()
        val states = States()
        private val fetcher = GarminPersonalFetcher(cfg, cloud, { "KEY" }, "acc", "UTC", { now }, initialDays = 28)
        private val engine = SyncEngine(fetcher, { _, b -> b.items.forEach { stored[it.id] = it } }, states)
        fun sync(area: SyncArea, atMs: Long) {
            now = atMs
            cloud.gets.clear()
            engine.runArea(area, atMs)
        }
        fun value(type: MetricType, date: LocalDate) = stored.values.firstOrNull { it.type == type && it.localDate == date.toString() }?.value
    }

    @Test fun `day uploaded late to the Garmin cloud is fetched again`() {
        val h = Harness(cfg, at(day10, 20))
        // Day 10, 20:00: the watch last synced to Garmin Connect at noon, so the cloud has a partial day.
        h.cloud.steps[day10] = 3_000
        h.sync(SyncArea.STEPS_STRESS, at(day10, 20))
        // Days 11 and 12: the watch does not reach Garmin Connect, pulse4 keeps syncing.
        h.sync(SyncArea.STEPS_STRESS, at(day10.plusDays(1), 20))
        h.sync(SyncArea.STEPS_STRESS, at(day10.plusDays(2), 20))
        // Day 13: the watch finally syncs and the cloud now has the complete days 10 to 12.
        h.cloud.steps[day10] = 12_000
        h.cloud.steps[day10.plusDays(1)] = 9_000
        h.cloud.steps[day10.plusDays(2)] = 8_000
        h.sync(SyncArea.STEPS_STRESS, at(day10.plusDays(3), 20))

        assertEquals(12_000.0, h.value(MetricType.STEPS, day10), "day 10 must not stay at its partial value")
        assertEquals(9_000.0, h.value(MetricType.STEPS, day10.plusDays(1)))
        assertEquals(8_000.0, h.value(MetricType.STEPS, day10.plusDays(2)))
    }

    @Test fun `range endpoints re-read the whole rolling window on every sync`() {
        val h = Harness(cfg, at(day10, 8))
        h.sync(SyncArea.STEPS_STRESS, at(day10, 8))
        h.sync(SyncArea.STEPS_STRESS, at(day10, 8, 15))
        val stepsUrl = h.cloud.gets.single { it.contains("/steps/daily/") }
        val from = LocalDate.parse(stepsUrl.substringAfter("/steps/daily/").substringBefore('/'))
        assertEquals(day10.minusDays(GarminPersonalFetcher.DEFAULT_ROLLING_DAYS.toLong()), from, "window start of the second sync: $stepsUrl")
    }

    @Test fun `night uploaded late is picked up by the next deep pass of a per-day endpoint`() {
        val h = Harness(cfg, at(day10, 7))
        h.sync(SyncArea.SLEEP, at(day10, 7))
        // Five days without Garmin Connect; pulse4 syncs every morning and sees no nights.
        for (d in 1..5L) h.sync(SyncArea.SLEEP, at(day10.plusDays(d), 7))
        // The watch uploads all missed nights at once, well outside the three-day cursor overlap.
        for (d in 1..5L) h.cloud.sleepSeconds[day10.plusDays(d)] = 25_000 + d.toInt()
        h.sync(SyncArea.SLEEP, at(day10.plusDays(6), 7))
        for (d in 1..5L) {
            assertEquals(25_000.0 + d, h.value(MetricType.SLEEP_DURATION, day10.plusDays(d)), "night ${day10.plusDays(d)} arrived late and must be stored")
        }
    }

    @Test fun `per-day endpoints read the whole window once per interval and only the overlap in between`() {
        val h = Harness(cfg, at(day10, 6, 5))
        h.sync(SyncArea.SLEEP, at(day10, 6, 5)) // first import: the initial window
        h.sync(SyncArea.SLEEP, at(day10, 6, 20)) // same six-hour block: only the cursor overlap (3 days + today)
        val shallow = h.cloud.sleepRequests()
        assertEquals(listOf(day10.minusDays(3), day10.minusDays(2), day10.minusDays(1), day10), shallow.sorted())
        h.sync(SyncArea.SLEEP, at(day10, 12, 5)) // next block: the whole rolling window
        val deep = h.cloud.sleepRequests()
        assertEquals(GarminPersonalFetcher.DEFAULT_ROLLING_DAYS + 1, deep.size, "one request per day of the rolling window: $deep")
        assertEquals(day10.minusDays(GarminPersonalFetcher.DEFAULT_ROLLING_DAYS.toLong()), deep.min())
        h.sync(SyncArea.SLEEP, at(day10, 12, 20))
        assertEquals(4, h.cloud.sleepRequests().size, "back to the overlap until the next block")
    }

    @Test fun `cursor older than the rolling window is still honoured`() {
        val h = Harness(cfg, at(day10, 8))
        h.sync(SyncArea.STEPS_STRESS, at(day10, 8))
        // The phone was off for three weeks.
        h.sync(SyncArea.STEPS_STRESS, at(day10.plusDays(21), 8))
        val stepsUrl = h.cloud.gets.first { it.contains("/steps/daily/") }
        val from = LocalDate.parse(stepsUrl.substringAfter("/steps/daily/").substringBefore('/'))
        assertTrue(!from.isAfter(day10.minusDays(1)), "window must start at the cursor minus overlap, not at the rolling window: $stepsUrl")
    }
}
