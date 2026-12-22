package app.pulse4.ui

import app.pulse4.domain.Activity
import app.pulse4.domain.Provider
import app.pulse4.domain.Sport
import app.pulse4.domain.TrackPoint
import app.pulse4.sharing.ActivityProjector
import app.pulse4.sharing.Category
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

/** Stoupání v detailu sdílené aktivity jen ze souhrnu odesílatele, ne ze zředěných grafů. */
class ActivityClimbTest {
    private val fmt = Fmt.default

    /** 1 h běhu po zvlněném terénu (6 m nahoru a dolů každých 30 s, třeba okruh kolem rybníka s náspy) při 1 Hz. */
    private fun hillyRun(): Pair<Activity, List<TrackPoint>> {
        val start = 1_767_000_000_000L
        val track = (0..3600).map { s ->
            val phase = s % 30
            val ele = 300.0 + if (phase < 15) phase * 6.0 / 15 else (30 - phase) * 6.0 / 15
            TrackPoint(tMs = start + s * 1000L, elevationM = ele, heartRate = 150, speedMps = 3.0, distanceM = s * 3.0)
        }
        val ascent = ActivityView(track).summary(null, movingOnly = false).ascentM
        val run = Activity(
            id = "run", provider = Provider.GARMIN_PERSONAL, accountId = "acc", externalId = null, sport = Sport.RUNNING,
            startUtcMs = start, zoneId = "Europe/Prague", totalTimeS = 3600.0, movingTimeS = 3600.0, distanceM = 10_800.0,
            ascentM = ascent,
        )
        return run to track
    }

    @Test
    fun `a shared activity shows the sender's ascent, not one summed from the thinned charts`() {
        val (run, track) = hillyRun()
        val grant = ShareGrant(
            id = "g", ownerId = "coach", recipients = setOf("me"),
            fields = GrantEditor.defaultFieldsFor(Category.ACTIVITY) + Field.ACT_CHARTS,
            scope = TimeScope.from(LocalDate.of(2025, 1, 1)), createdAtMs = 1L,
        )
        val p = assertNotNull(ActivityProjector.project(grant, run, track, emptyList(), emptyList()))
        val senderAscent = assertNotNull(p.ascentM)
        val received = ActivityView(SharedActivityTrack.fromCharts(p.charts)).summary(null, movingOnly = false)
        val thinned = assertNotNull(received.ascentM)
        assertTrue(abs(thinned - senderAscent) > senderAscent * 0.2, "precondition: thinned charts miscount climb ($thinned m of $senderAscent m)")

        val whole = ActivityClimb.of(true, false, true, received.ascentM, received.descentM, p.ascentM, null)
        assertEquals(senderAscent, whole.ascentM)
        assertNull(whole.descentM, "the shared summary carries no descent")
        assertEquals("—", ActivityClimb.down(whole.descentM, fmt))

        val range = ActivityClimb.of(true, true, true, 40.0, 40.0, p.ascentM, null)
        assertEquals(ActivityClimb.Climb(null, null), range)
        assertEquals("—", ActivityClimb.up(range.ascentM, fmt))
    }

    @Test
    fun `own activity uses the record for the whole and the track for a selected range`() {
        assertEquals(ActivityClimb.Climb(250.0, 240.0), ActivityClimb.of(false, false, true, 230.0, 228.0, 250.0, 240.0))
        assertEquals(ActivityClimb.Climb(230.0, 228.0), ActivityClimb.of(false, false, true, 230.0, 228.0, null, null))
        // A selected range: ascent and descent of the same range (descent used to stay the whole activity's).
        assertEquals(ActivityClimb.Climb(35.0, 12.0), ActivityClimb.of(false, true, true, 35.0, 12.0, 250.0, 240.0))
        assertEquals("+35 m", ActivityClimb.up(35.0, fmt))
        assertEquals("-12 m", ActivityClimb.down(12.0, fmt))
        assertEquals("—", ActivityClimb.up(null, fmt))
        assertEquals("—", ActivityClimb.up(Double.NaN, fmt))
    }

    @Test
    fun `map legend shows the lowest and the highest point in the units of the user`() {
        val track = listOf(212.4, 251.0, 304.6, Double.NaN, 280.0)
        assertEquals(ActivityClimb.Span("212 m", "305 m", "+93 m"), ActivityClimb.span(track, fmt))

        // The legend used to print metres whatever the units were (rest of H1-14).
        val imperial = Fmt(units = UnitSystem.IMPERIAL)
        val feet = assertNotNull(ActivityClimb.span(track, imperial))
        assertEquals(ActivityClimb.Span("697 ft", "999 ft", "+302 ft"), feet)
        // The three numbers stand next to each other, so the difference is the difference of the two shown ends
        // (304.6 − 212.4 = 92.2 m is 302.49 ft, the ends differ by 302 ft as well; with 212.6 and 304.4 m the
        // difference of the rounded ends decides).
        assertEquals(ActivityClimb.Span("698 ft", "999 ft", "+301 ft"), ActivityClimb.span(listOf(212.6, 304.4), imperial))
        assertEquals(imperial.elevation(304.6), feet.high)

        assertEquals(ActivityClimb.Span("300 m", "300 m", "+0 m"), ActivityClimb.span(listOf(300.0), fmt))
        assertEquals(ActivityClimb.Span("-3 m", "2 m", "+5 m"), ActivityClimb.span(listOf(-3.2, 1.9), fmt))
        assertNull(ActivityClimb.span(emptyList(), fmt))
        assertNull(ActivityClimb.span(listOf(Double.NaN, Double.POSITIVE_INFINITY), fmt))
    }
}
