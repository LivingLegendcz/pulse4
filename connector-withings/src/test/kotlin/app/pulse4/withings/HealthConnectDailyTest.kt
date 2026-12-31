package app.pulse4.withings

import app.pulse4.domain.Activity
import app.pulse4.domain.MetricObservation
import app.pulse4.domain.MetricType
import app.pulse4.domain.Provider
import app.pulse4.domain.Sport
import app.pulse4.domain.WatchWindows
import app.pulse4.domain.durationS
import java.time.Instant
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HealthConnectDailyTest {
    private val zone = "Europe/Prague"
    private fun at(local: String) = java.time.LocalDateTime.parse(local).atZone(java.time.ZoneId.of(zone)).toInstant().toEpochMilli()
    private fun sleep(from: String, to: String, vararg stages: Triple<HcStage, String, String>, origin: String = "watch") =
        HcSleep(origin, at(from), at(to), null, stages.map { (s, a, b) -> HcSleepStage(s, at(a), at(b)) })
    private fun List<MetricObservation>.of(type: MetricType, date: String = "2026-12-02") =
        filter { it.type == type && it.localDate == date }.map { it.value }

    @Test fun `a night with stages belongs to the day of waking up and awake time is not sleep`() {
        val rows = HealthConnectDaily.sleep(
            listOf(
                sleep(
                    "2026-12-01T23:00", "2026-12-02T07:00",
                    Triple(HcStage.LIGHT, "2026-12-01T23:00", "2026-12-02T03:00"), Triple(HcStage.DEEP, "2026-12-02T03:00", "2026-12-02T04:30"),
                    Triple(HcStage.AWAKE, "2026-12-02T04:30", "2026-12-02T05:00"), Triple(HcStage.REM, "2026-12-02T05:00", "2026-12-02T07:00"),
                ),
            ), zone,
        )
        assertEquals(listOf(7.5 * 3600), rows.of(MetricType.SLEEP_DURATION))
        assertEquals(listOf(1.5 * 3600), rows.of(MetricType.SLEEP_DEEP))
        assertEquals(listOf(1800.0), rows.of(MetricType.SLEEP_AWAKE))
        assertEquals(listOf(1.0), rows.of(MetricType.SLEEP_AWAKE_COUNT))
        assertTrue(rows.all { it.localDate == "2026-12-02" })
    }

    @Test fun `a night split by waking up is one night, a repeated record does not count twice and a nap stays apart`() {
        val rows = HealthConnectDaily.sleep(
            listOf(
                sleep("2026-12-01T23:00", "2026-12-02T03:00"),
                sleep("2026-12-01T23:10", "2026-12-02T02:50"),
                sleep("2026-12-02T03:30", "2026-12-02T07:00"),
                sleep("2026-12-02T14:00", "2026-12-02T14:40"),
            ), zone,
        )
        assertEquals(listOf(7.5 * 3600), rows.of(MetricType.SLEEP_DURATION))
        assertEquals(listOf(1800.0), rows.of(MetricType.SLEEP_AWAKE))
        assertEquals(listOf(2400.0), rows.of(MetricType.SLEEP_NAP))
        assertTrue(rows.of(MetricType.SLEEP_DEEP).isEmpty(), "unknown stages must not be reported as zero")
    }

    @Test fun `heart rate becomes quarter hour averages that keep the last sample`() {
        val w = HcHeartWindows()
        val t = at("2026-12-02T10:00")
        w.add("watch", t, 60.0); w.add("watch", t + 60_000, 80.0); w.add("watch", t + 20 * 60_000, 100.0); w.add("watch", t, 400.0)
        val rows = HealthConnectDaily.heartRate(w, zone)
        assertEquals(listOf(70.0, 100.0), rows.map { it.value })
        assertEquals("watch", HealthConnectOverlap.originOf(rows.first()))
        assertEquals(80.0, WatchWindows.lastSample(rows.first()).value)
    }

    @Test fun `HRV of a day is the average of the night and a daytime value counts only without a night`() {
        val night = listOf(sleep("2026-12-01T23:00", "2026-12-02T07:00"))
        val points = listOf(
            HcPoint("watch", at("2026-12-01T23:30"), null, 40.0), HcPoint("watch", at("2026-12-02T05:00"), null, 60.0),
            HcPoint("watch", at("2026-12-02T18:00"), null, 10.0), HcPoint("watch", at("2026-12-03T09:00"), null, 33.0),
        )
        val rows = HealthConnectDaily.hrv(points, night, zone)
        assertEquals(listOf(50.0), rows.of(MetricType.HRV))
        assertEquals(listOf(33.0), rows.of(MetricType.HRV, "2026-12-03"))
        assertTrue(rows.of(MetricType.HRV, "2026-12-01").isEmpty())
    }

    @Test fun `one app counts per day and the direct source or a switched off app leaves the day to the others`() {
        val day = LocalDate.parse("2026-12-02")
        val rows = HealthConnectDaily.steps(listOf(HcDaySteps("phone", day, 4000), HcDaySteps("watch", day, 9000)), zone)
        fun shown(direct: Set<HcDirectDay> = emptySet(), hidden: Set<String> = emptySet()) =
            HealthConnectOverlap.visible(rows, direct, hidden).map { id -> rows.first { it.id == id }.value }
        assertEquals(listOf(9000.0), shown())
        assertEquals(listOf(4000.0), shown(hidden = setOf("watch")))
        assertTrue(shown(direct = setOf(HcDirectDay(HcKind.STEPS, "2026-12-02"))).isEmpty())
        assertEquals(listOf(9000.0), shown(direct = setOf(HcDirectDay(HcKind.STEPS, "2026-12-01"), HcDirectDay(HcKind.SLEEP, "2026-12-02"))))
    }

    @Test fun `sleep of a day never mixes two apps`() {
        val rows = HealthConnectDaily.sleep(
            listOf(
                sleep("2026-12-01T22:00", "2026-12-02T08:00", origin = "phone"),
                sleep("2026-12-01T23:00", "2026-12-02T07:00", Triple(HcStage.DEEP, "2026-12-02T01:00", "2026-12-02T02:00"), Triple(HcStage.LIGHT, "2026-12-02T02:00", "2026-12-02T07:00")),
            ), zone,
        )
        val visible = HealthConnectOverlap.visible(rows, emptySet(), emptySet())
        assertEquals(setOf("watch"), rows.filter { it.id in visible }.map { it.origin }.toSet(), "the app that knows sleep stages wins")
    }

    private fun exercise(id: String, from: String, to: String, type: Int = 56, origin: String = "watch", km: Double? = null) =
        HealthConnectDaily.activity(HcExercise(id, origin, at(from), at(to), type, distanceM = km?.times(1000)), zone)!!

    @Test fun `one workout from more sources is kept once`() {
        val watch = exercise("a", "2026-12-02T10:00", "2026-12-02T11:00", km = 10.0)
        val copy = exercise("b", "2026-12-02T10:02", "2026-12-02T11:05", origin = "strava")
        val evening = exercise("c", "2026-12-02T18:00", "2026-12-02T18:30", type = 83)
        assertEquals(listOf("hc-a", "hc-c"), HealthConnectActivities.keep(listOf(copy, watch, evening), emptyList()).map { it.id }.sorted())
        val garmin = Activity("garmin-1", Provider.GARMIN_PERSONAL, "me", "1", Sport.RUNNING, at("2026-12-02T09:58"), zone, 3700.0)
        assertEquals(listOf("hc-c"), HealthConnectActivities.keep(listOf(copy, watch, evening), listOf(garmin)).map { it.id })
    }

    @Test fun `exercise types get their sport or an own name`() {
        assertEquals(Sport.RUNNING, exercise("a", "2026-12-02T10:00", "2026-12-02T11:00").sport)
        assertEquals(Sport.OTHER to "Jóga", exercise("y", "2026-12-02T10:00", "2026-12-02T11:00", type = 83).let { it.sport to it.title })
        assertEquals(Sport.OTHER, exercise("z", "2026-12-02T10:00", "2026-12-02T11:00", type = 999).sport)
        assertNull(HealthConnectDaily.activity(HcExercise("x", "watch", 0, 5_000, 56), zone), "a few seconds are not a workout")
        val paused = HealthConnectDaily.activity(HcExercise("p", "watch", 0, 3_600_000, 56, distanceM = 6000.0, pausedMs = 600_000), zone)!!
        assertEquals(3000.0 to 2.0, paused.durationS to paused.avgSpeedMps)
        assertEquals(Instant.ofEpochMilli(at("2026-12-02T11:00")).toEpochMilli(), HealthConnectActivities.end(exercise("a", "2026-12-02T10:00", "2026-12-02T11:00")))
    }
}
