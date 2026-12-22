package app.pulse4.analytics

import app.pulse4.domain.Sport
import app.pulse4.domain.TrackPoint
import java.util.Random
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GradeAdjustedPaceTest {
    /** Minetti et al. 2002, J Appl Physiol 93:1039, Fig. 1. */
    private fun minettiCr(i: Double): Double =
        155.4 * i.pow(5) - 30.4 * i.pow(4) - 43.3 * i.pow(3) + 46.3 * i.pow(2) + 19.5 * i + 3.6

    private fun climb(grade: Double, speed: Double = 3.0, seconds: Int = 600, noise: (Int) -> Double = { 0.0 }) = (0..seconds).map { s ->
        TrackPoint(tMs = s * 1000L, speedMps = speed, distanceM = s * speed, elevationM = 300.0 + s * speed * grade + noise(s))
    }

    @Test
    fun `steady ten percent climb recorded every second gets the Minetti adjustment`() {
        // 3,0 m/s (333 s/km) ve sklonu +10 %: faktor 1,658, tedy 201 s/km. Dříve vycházelo 333 s/km (sklon 0).
        val gap = assertNotNull(GradeAdjustedPace.averagePaceSPerKm(climb(0.10)))
        assertEquals(201.0, gap, 2.0)
        assertEquals(gap, assertNotNull(RunningDynamicsModel.computeAverageGapPaceSPerKm(climb(0.10))), 1e-9)
    }

    @Test
    fun `cost factor follows the published Minetti polynomial`() {
        val expected = mapOf(-0.30 to 0.684, -0.20 to 0.500, -0.10 to 0.598, -0.05 to 0.763, 0.0 to 1.0, 0.10 to 1.658, 0.20 to 2.502)
        for ((grade, factor) in expected) {
            assertEquals(factor, GradeAdjustedPace.costFactor(grade), 0.002, "grade $grade")
            assertEquals(minettiCr(grade) / 3.6, RunningDynamicsModel.computeGapSpeedMps(1.0, grade), 1e-9, "grade $grade")
        }
        // Mimo platnost rovnice (±0,45) se sklon ořízne.
        assertEquals(GradeAdjustedPace.costFactor(0.45), GradeAdjustedPace.costFactor(0.80), 1e-12)
    }

    @Test
    fun `barometer noise on a flat run does not change the pace`() {
        // Rovina, výška kvantovaná po 0,2 m se šumem ±0,5 m: sklon mezi sousedními vzorky by byl ±15 %.
        val rnd = Random(11)
        val flat = climb(0.0) { ((rnd.nextGaussian() * 0.5) / 0.2).roundToInt() * 0.2 }
        val gap = assertNotNull(GradeAdjustedPace.averagePaceSPerKm(flat))
        assertTrue(abs(gap - 333.3) / 333.3 < 0.01, "flat GAP $gap s/km vs pace 333.3")
    }

    @Test
    fun `out and back over a hill is slower on the flat equivalent than the raw pace suggests`() {
        // 300 s do kopce +8 %, 300 s z kopce −8 %, stále 3,0 m/s: průměr faktorů (1,507 + 0,627) / 2 = 1,067.
        val pts = (0..600).map { s ->
            val d = s * 3.0
            TrackPoint(tMs = s * 1000L, speedMps = 3.0, distanceM = d, elevationM = 300.0 + 0.08 * (if (s <= 300) d else 1800.0 - d))
        }
        val expected = 1000.0 / (3.0 * (minettiCr(0.08) + minettiCr(-0.08)) / 2 / 3.6)
        assertEquals(expected, assertNotNull(GradeAdjustedPace.averagePaceSPerKm(pts)), 3.0)
    }

    @Test
    fun `no elevation or no distance means no grade adjusted pace`() {
        val noElevation = (0..600).map { TrackPoint(tMs = it * 1000L, speedMps = 3.0, distanceM = it * 3.0) }
        assertNull(GradeAdjustedPace.averagePaceSPerKm(noElevation))
        val noDistance = (0..600).map { TrackPoint(tMs = it * 1000L, speedMps = 3.0, elevationM = 300.0 + it) }
        assertNull(GradeAdjustedPace.averagePaceSPerKm(noDistance))
        assertNull(GradeAdjustedPace.averagePaceSPerKm(emptyList()))
    }

    @Test
    fun `pauses do not count into the adjusted pace`() {
        val moving = climb(0.0, seconds = 300)
        val paused = moving + TrackPoint(tMs = 900_000L, speedMps = 0.0, distanceM = 900.0, elevationM = 300.0)
        assertEquals(333.3, assertNotNull(GradeAdjustedPace.averagePaceSPerKm(paused)), 0.5)
    }

    @Test
    fun `bike ride gets no running pace model and no running distance records`() {
        val ride = (0..3600).map { s ->
            TrackPoint(tMs = s * 1000L, speedMps = 8.33, distanceM = s * 8.33, elevationM = 300.0 + (s % 300) * 0.3)
        }
        for (sport in listOf(Sport.CYCLING, Sport.SWIMMING, Sport.STRENGTH, Sport.OTHER)) {
            val r = RunInsights.of(sport, ride, deviceGapSpeedMps = 3.0)
            assertNull(r.gapPaceSPerKm, "$sport")
            assertTrue(r.bestEfforts.isEmpty(), "$sport")
        }
        val hike = RunInsights.of(Sport.HIKING, climb(0.05, speed = 1.4, seconds = 3600))
        assertNull(hike.gapPaceSPerKm)
        assertTrue(hike.bestEfforts.any { it.label == "1 km" })
    }

    @Test
    fun `device grade adjusted speed wins over the app estimate for runs`() {
        val run = climb(0.10)
        val own = RunInsights.of(Sport.RUNNING, run)
        assertFalse(own.gapFromDevice)
        assertEquals(201.0, assertNotNull(own.gapPaceSPerKm), 2.0)
        val device = RunInsights.of(Sport.RUNNING, run, deviceGapSpeedMps = 4.0)
        assertTrue(device.gapFromDevice)
        assertEquals(250.0, assertNotNull(device.gapPaceSPerKm), 1e-9)
        assertFalse(RunInsights.of(Sport.RUNNING, run, deviceGapSpeedMps = 0.0).gapFromDevice)
    }
}
