package app.pulse4.android.di

import app.pulse4.analytics.RunningDynamicsModel
import app.pulse4.domain.Provider
import app.pulse4.domain.Sport
import app.pulse4.domain.TrackPoint
import app.pulse4.fit.ParsedFit
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Tepové zóny importované aktivity: jen ze shrnutí Garmin Connect nebo ze zón zapsaných hodinkami do FIT. */
class ImportHrZonesTest {
    private fun parsed(pts: List<TrackPoint>, watchZones: List<Double> = emptyList()): ParsedFit {
        val hrs = pts.mapNotNull { it.heartRate }
        return ParsedFit(
            sport = Sport.RUNNING, startMs = 0L, totalTimeS = 3600.0, movingTimeS = 3600.0, distanceM = 9_500.0, ascentM = null,
            avgHeartRate = hrs.average().toInt(), maxHeartRate = hrs.max(), points = pts, laps = emptyList(), hrZoneTimesS = watchZones,
        )
    }

    private fun zones(p: ParsedFit, obj: JsonObject? = null): List<Double> = ImportService.buildActivityFromGarminAndFit(
        id = "fit-x", provider = Provider.MANUAL, extId = "x", obj = obj, parsed = p, nowMs = 0L, accountId = "acc", zoneId = "UTC",
    ).hrZoneTimesS

    /** Hodina na 138–146 bpm, volitelně s jedním 20s výkyvem na 172 bpm (sprint do kopce, chyba optického snímače). */
    private fun easyHour(withSpike: Boolean) = (0..3600).map { s ->
        TrackPoint(tMs = s * 1000L, heartRate = if (withSpike && s in 1800..1820) 172 else if (s % 120 < 60) 146 else 138)
    }

    /** Stejný tvar křivky tepu vztažený k maximu [peak]. */
    private fun shaped(peak: Int) = (0..3600).map { s -> TrackPoint(tMs = s * 1000L, heartRate = (peak * (0.86 + 0.14 * sin(s / 40.0))).toInt()) }

    @Test
    fun `one short heart-rate spike does not turn an easy hour into a maximal effort`() {
        // Dříve: bez výkyvu žádné zóny, s výkyvem 59 min v Z4 a úsilí 289 „velmi vysoké“.
        val spiked = zones(parsed(easyHour(withSpike = true)))
        assertTrue(spiked.isEmpty(), "zones from the session peak: $spiked")
        assertTrue(zones(parsed(easyHour(withSpike = false))).isEmpty())
        assertNull(RunningDynamicsModel.computeStravaRelativeEffort(spiked, 3600.0))
    }

    @Test
    fun `easy run and race with the same curve shape do not get the same invented zone split`() {
        // Dříve: lehký běh s maximem 173 i závod s maximem 192 měly 25 a 27 min v „Z5“.
        assertTrue(zones(parsed(shaped(173))).isEmpty())
        assertTrue(zones(parsed(shaped(192))).isEmpty())
    }

    @Test
    fun `garmin summary wins, then the watch zones from the file`() {
        val watch = listOf(600.0, 1800.0, 900.0, 240.0, 60.0)
        assertEquals(watch, zones(parsed(easyHour(true), watch)))
        val summary = JsonObject((1..5).associate { "hrTimeInZone_$it" to JsonPrimitive(it * 100.0) })
        assertEquals(listOf(100.0, 200.0, 300.0, 400.0, 500.0), zones(parsed(easyHour(true), watch), summary))
    }
}
