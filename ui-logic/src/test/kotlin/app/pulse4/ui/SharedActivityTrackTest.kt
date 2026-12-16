package app.pulse4.ui

import app.pulse4.domain.Activity
import app.pulse4.domain.Provider
import app.pulse4.domain.Sport
import app.pulse4.domain.TrackPoint
import app.pulse4.sharing.ActivityProjector
import app.pulse4.sharing.ChartSeries
import app.pulse4.sharing.Field
import app.pulse4.sharing.ShareGrant
import app.pulse4.sharing.TimeScope
import java.time.LocalDate
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SharedActivityTrackTest {
    private val start = 1_767_000_000_000L

    private fun project(track: List<TrackPoint>, vararg fields: Field) = assertNotNull(
        ActivityProjector.project(
            ShareGrant(
                id = "g1", ownerId = "owner", recipients = setOf("me"), fields = fields.toSet(),
                scope = TimeScope.from(LocalDate.of(2025, 1, 1)), createdAtMs = 1L,
            ),
            Activity(
                id = "act-1", provider = Provider.GARMIN_PERSONAL, accountId = "acc", externalId = null, sport = Sport.RUNNING,
                startUtcMs = start, zoneId = "Europe/Prague", totalTimeS = 3000.0, movingTimeS = 3000.0, distanceM = 10_000.0,
            ),
            track, emptyList(), emptyList(),
        ),
    )

    /** Hrudní pás se připojil až ve 25:00; první půlka 2,5 m/s, druhá 4,0 m/s. */
    private fun lateStrapRun() = (0..3000).map { s ->
        TrackPoint(
            tMs = start + s * 1000L, lat = 50.0 + s * 3.0 / 111_195.0, lon = 14.4, elevationM = 250.0,
            heartRate = if (s < 1500) null else 140 + (s % 17), speedMps = if (s < 1500) 2.5 else 4.0, distanceM = s * 3.0,
        )
    }

    @Test
    fun `shared chart channels stay on their own time`() {
        val track = SharedActivityTrack.fromCharts(project(lateStrapRun(), Field.ACT_SUMMARY, Field.ACT_CHARTS, Field.ACT_ROUTE).charts)
        // Dříve 40 ze 160 bodů neslo rychlost z jiné části běhu.
        val wrong = track.filter { p -> p.speedMps?.let { abs(it - if (p.tMs < 1_500_000L) 2.5 else 4.0) > 0.01 } ?: false }
        assertTrue(wrong.isEmpty(), "${wrong.size}/${track.size} points carry a speed from another time")
        assertTrue(track.none { it.heartRate != null && it.tMs < 1_500_000L }, "heart rate before the strap connected")
        assertTrue(track.any { it.heartRate != null } && track.any { it.speedMps != null })
        assertEquals(track.map { it.tMs }.sorted(), track.map { it.tMs })
        assertEquals(track.size, track.map { it.tMs }.toSet().size)
    }

    @Test
    fun `route without times yields no timeline and no positions`() {
        val routeOnly = project(lateStrapRun(), Field.ACT_SUMMARY, Field.ACT_ROUTE)
        assertTrue(routeOnly.route.orEmpty().size > 100)
        assertTrue(SharedActivityTrack.fromCharts(routeOnly.charts).isEmpty())
        val withCharts = SharedActivityTrack.fromCharts(project(lateStrapRun(), Field.ACT_CHARTS, Field.ACT_ROUTE).charts)
        assertTrue(withCharts.none { it.hasPosition || it.distanceM != null })
    }

    @Test
    fun `samples at the same time merge and unknown series are ignored`() {
        val track = SharedActivityTrack.fromCharts(
            listOf(
                ChartSeries("heartRate", listOf(0L to 120.0, 10_000L to 130.0)),
                ChartSeries("speed", listOf(10_000L to 3.0, 20_000L to 3.2)),
                ChartSeries("somethingNew", listOf(5_000L to 1.0)),
            ),
        )
        assertEquals(listOf(0L, 5_000L, 10_000L, 20_000L), track.map { it.tMs })
        assertEquals(130, track[2].heartRate)
        assertEquals(3.0, track[2].speedMps)
        assertNull(track[0].speedMps)
        assertNull(track[3].heartRate)
        assertEquals(TrackPoint(tMs = 5_000L), track[1])
    }
}
