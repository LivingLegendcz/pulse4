package app.pulse4.analytics

import app.pulse4.domain.Activity
import app.pulse4.domain.ActivityLap
import app.pulse4.domain.Provider
import app.pulse4.domain.Sport
import app.pulse4.domain.TrackPoint
import app.pulse4.domain.TrimWindow
import app.pulse4.domain.durationS
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class ActivityTrimTest {
    private val t0 = 1_787_000_000_000L

    /** 20 minut běhu 3 m/s a 10 minut jízdy autem 15 m/s, bod každých 5 s. */
    private val points = (0..360).map { i ->
        val s = i * 5
        val metres = if (s <= 1200) s * 3.0 else 3600.0 + (s - 1200) * 15.0
        TrackPoint(t0 + s * 1000L, heartRate = if (s <= 1200) 150 else 90, speedMps = if (s <= 1200) 3.0 else 15.0, distanceM = metres)
    }
    private val full = Activity(
        "a", Provider.GARMIN_DIRECT, "me", null, Sport.RUNNING, t0, "UTC", totalTimeS = 1800.0, movingTimeS = 1800.0, distanceM = 12_700.0,
        avgHeartRate = 130, maxHeartRate = 152, avgSpeedMps = 7.05, caloriesKcal = 300.0, trainingLoad = 80.0, hrZoneTimesS = listOf(1.0, 2.0),
        laps = listOf(ActivityLap(1, t0, t0 + 900_000, 900.0, 2700.0), ActivityLap(2, t0 + 900_000, t0 + 1_800_000, 900.0, 10_000.0)),
    )

    @Test
    fun cutting_off_the_drive_home_leaves_the_run() {
        val cut = assertNotNull(ActivityTrim.apply(full, points, TrimWindow(t0, t0 + 1_200_000))).activity
        assertEquals(1200.0, cut.totalTimeS, 1.0)
        assertEquals(3629.0, cut.distanceM!!, 5.0) // 12 700 m z hodinek ku 12 600 m z bodů
        assertEquals(3.02, cut.avgSpeedMps!!, 0.02)
        assertEquals(152, cut.maxHeartRate)
        assertEquals(200.0, cut.caloriesKcal!!, 1.0)
        assertEquals(80.0, cut.trainingLoad, "the body did the work, the load stays as the watch measured it")
        assertEquals(emptyList(), cut.hrZoneTimesS)
        assertEquals(listOf(1 to 900.0, 2 to 300.0), cut.laps.map { it.index to it.durationS })
    }

    @Test
    fun cutting_the_start_moves_the_start_and_restarts_the_distance() {
        val cut = assertNotNull(ActivityTrim.apply(full, points, TrimWindow(t0 + 1_200_000, t0 + 1_800_000)))
        assertEquals(t0 + 1_200_000, cut.activity.startUtcMs)
        assertEquals(0.0, cut.points.first().distanceM)
        assertEquals(9000.0, cut.points.last().distanceM)
        assertEquals(listOf(1), cut.activity.laps.map { it.index })
    }

    @Test
    fun nothing_usable_left_or_a_track_without_times_cannot_be_trimmed() {
        assertNull(ActivityTrim.apply(full, points, TrimWindow(t0, t0 + 5_000)))
        assertFalse(ActivityTrim.isPossible(points.map { it.copy(tMs = 0) }))
    }

    @Test
    fun duration_of_a_trimmed_workout_shrinks_with_the_record() {
        val gym = full.copy(id = "garmin-1", sport = Sport.STRENGTH, movingTimeS = 240.0)
        val cut = assertNotNull(ActivityTrim.apply(gym, points, TrimWindow(t0, t0 + 1_200_000))).activity
        assertEquals(1200.0, cut.durationS, 1.0)
        val file = assertNotNull(ActivityTrim.apply(full.copy(id = "fit-1", totalTimeS = 2400.0), points, TrimWindow(t0, t0 + 1_200_000))).activity
        assertEquals(1200.0, file.durationS, 1.0)
    }
}
