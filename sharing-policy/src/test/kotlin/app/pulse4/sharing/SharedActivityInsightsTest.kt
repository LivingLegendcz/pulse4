package app.pulse4.sharing

import app.pulse4.analytics.RunningDynamicsModel
import app.pulse4.domain.Activity
import app.pulse4.domain.Provider
import app.pulse4.domain.Sport
import app.pulse4.domain.TrackPoint
import java.time.LocalDate
import java.util.Random
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json

class SharedActivityInsightsTest {
    private val start = 1_767_225_600_000L // 2026-01-01T00:00Z
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }

    /** Rovnoměrný běh 10 km za 50:00 (5:00 /km), 1 Hz. */
    private fun evenRun(): List<TrackPoint> {
        val speed = 10_000.0 / 3000.0
        val rnd = Random(7)
        return (0..3000).map { s ->
            TrackPoint(
                tMs = start + s * 1000L, lat = 50.0 + s * speed / 111_195.0, lon = 14.4, elevationM = 250.0,
                heartRate = (150 + 8 * sin(s / 90.0) + rnd.nextGaussian() * 2).toInt(),
                speedMps = speed + rnd.nextGaussian() * 0.15, distanceM = s * speed,
            )
        }
    }

    private fun activity(sport: Sport = Sport.RUNNING, deviceGap: Double? = null) = Activity(
        id = "a", provider = Provider.GARMIN_PERSONAL, accountId = "acc", externalId = "1", sport = sport,
        startUtcMs = start, zoneId = "UTC", totalTimeS = 3000.0, movingTimeS = 3000.0, distanceM = 10_000.0,
        avgGradeAdjustedSpeedMps = deviceGap,
    )

    private fun grant(vararg fields: Field) = ShareGrant(
        id = "g", ownerId = "owner", recipients = setOf("coach"), fields = fields.toSet(),
        scope = TimeScope.from(LocalDate.of(2025, 1, 1)), createdAtMs = 1L,
    )

    @Test
    fun `recipient sees the duration, not the moving time, whatever version they have`() {
        val gym = activity(Sport.STRENGTH).copy(id = "garmin-1", movingTimeS = 240.0)
        val p = assertNotNull(ActivityProjector.project(grant(Field.ACT_SUMMARY), gym, emptyList(), emptyList(), emptyList()))
        assertEquals(listOf(3000.0, 3000.0, 3000.0), listOf(p.durationS, p.totalTimeS, p.movingTimeS))
        assertEquals(3000.0, p.copy(movingTimeS = 240.0).durationS, "sent by an older version")
    }

    @Test
    fun `recipient gets the best efforts the owner computed from the full track`() {
        val track = evenRun()
        val projection = assertNotNull(
            ActivityProjector.project(grant(Field.ACT_SUMMARY, Field.ACT_CHARTS, Field.ACT_ROUTE), activity(), track, emptyList(), emptyList()),
        )
        // Přes drát a zpět jako u příjemce.
        val received = json.decodeFromString(ActivityProjection.serializer(), json.encodeToString(ActivityProjection.serializer(), projection))
        val truth = RunningDynamicsModel.findBestEfforts(track).associate { it.label to it.timeS }
        val shared = received.receivedBestEfforts().associate { it.label to it.timeS }
        assertEquals(setOf("400 m", "1 km", "1 míle", "5 km", "10 km"), shared.keys)
        for ((label, t) in truth) assertEquals(t, assertNotNull(shared[label]), 1e-6, label)
        // 400 m za 120 s, 1 km za 300 s; dříve příjemce viděl 80 s a 262 s (nebo 4 s a 11 s jen s trasou).
        assertEquals(120.0, shared.getValue("400 m"), 1.0)
        assertEquals(300.0, shared.getValue("1 km"), 1.0)
        assertEquals(300.0, received.receivedBestEfforts().first { it.label == "1 km" }.paceSPerKm, 1.0)
    }

    @Test
    fun `a counted distance travels with its mark and a measured one without it`() {
        fun marked(a: Activity) = assertNotNull(ActivityProjector.project(grant(Field.ACT_SUMMARY), a, emptyList(), emptyList(), emptyList())).distanceEstimated
        assertNull(marked(activity()))
        assertEquals(true, marked(activity().copy(distanceFrom = app.pulse4.domain.DistanceFrom.PULSE)))
    }

    @Test
    fun `best efforts and grade adjusted pace travel only with the summary and only for foot sports`() {
        val track = evenRun()
        val routeOnly = assertNotNull(ActivityProjector.project(grant(Field.ACT_ROUTE), activity(), track, emptyList(), emptyList()))
        assertNull(routeOnly.bestEfforts)
        assertNull(routeOnly.gapPaceSPerKm)
        assertNull(routeOnly.gapFromDevice)

        val ride = assertNotNull(ActivityProjector.project(grant(Field.ACT_SUMMARY), activity(Sport.CYCLING, deviceGap = 3.5), track, emptyList(), emptyList()))
        assertNull(ride.bestEfforts)
        assertNull(ride.gapPaceSPerKm)

        val run = assertNotNull(ActivityProjector.project(grant(Field.ACT_SUMMARY), activity(deviceGap = 3.5), track, emptyList(), emptyList()))
        assertEquals(1000.0 / 3.5, assertNotNull(run.gapPaceSPerKm), 1e-9)
        assertEquals(true, run.gapFromDevice)
        val own = assertNotNull(ActivityProjector.project(grant(Field.ACT_SUMMARY), activity(), track, emptyList(), emptyList()))
        assertEquals(300.0, assertNotNull(own.gapPaceSPerKm), 1.0) // rovina: GAP = tempo
        assertEquals(false, own.gapFromDevice)
    }

    @Test
    fun `projection from an older version has no insights and odd received values are dropped`() {
        val old = """{"activityId":"a","sport":"RUNNING","localDate":"2026-01-01","distanceM":10000.0}"""
        val p = json.decodeFromString(ActivityProjection.serializer(), old)
        assertTrue(p.receivedBestEfforts().isEmpty())
        assertNull(p.receivedGapPaceSPerKm())

        val odd = p.copy(
            bestEfforts = listOf(
                SharedBestEffort("1 km", 0.0, 10.0),
                SharedBestEffort("1 km", 1000.0, Double.NaN),
                SharedBestEffort("1 km", 1000.0, -5.0),
                SharedBestEffort("5 km", 5000.0, 1500.0),
            ) + List(20) { SharedBestEffort("x$it", 400.0, 100.0) },
            gapPaceSPerKm = Double.POSITIVE_INFINITY,
        )
        assertEquals("5 km", odd.receivedBestEfforts().first().label)
        assertEquals(8, odd.receivedBestEfforts().size)
        assertNull(odd.receivedGapPaceSPerKm())
    }
}
