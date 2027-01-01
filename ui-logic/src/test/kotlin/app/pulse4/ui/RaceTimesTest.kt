package app.pulse4.ui

import app.pulse4.analytics.RaceEstimate
import app.pulse4.analytics.ThresholdEstimate
import app.pulse4.domain.Sport
import app.pulse4.training.TargetSpec
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RaceTimesTest {
    private fun pace(amount: Int, best: Int = amount) = AthleteThresholds.Value(amount, 3, best = best)

    @Test
    fun timesReadLikeOnAStopwatch() {
        assertEquals(listOf("4:38", "52:00", "1:04:10"), listOf(277.6, 3119.9, 3850.0).map(RaceTimes::clock))
        assertEquals("10 km", RaceTimes.distance(10_000.0))
        assertEquals("0:35", RaceTimes.gain(1535.0, 1500.0))
        assertNull(RaceTimes.gain(1500.2, 1500.0))
    }

    @Test
    fun estimateIsARangeOnlyWhenRunsDisagree() {
        assertEquals("23:40", RaceTimes.range(5000.0, pace(300)))
        assertEquals("23:40 až 26:10", RaceTimes.range(5000.0, pace(330, best = 300)))
        assertTrue(RaceTimes.wide(pace(330, 300)))
        assertFalse(RaceTimes.wide(pace(315, 300)))
    }

    /** Odhad a cíle tréninků stojí na jednom čísle: 5 km vyjde rychleji než prahové tempo a pomaleji než úseky na 400 m. */
    @Test
    fun estimateFitsTheWorkoutTargets() {
        val t = AthleteThresholds.of(null, null, List(3) { ThresholdEstimate.Session(Sport.RUNNING, 1_000, 10_000.0, 3000.0, null) }, 2_000)
        val pace = checkNotNull(t.pace)
        assertEquals("50:00", RaceTimes.range(10_000.0, pace))
        val fiveK = RaceEstimate.timeS(5000.0, pace.amount.toDouble()) / 5
        assertTrue(fiveK < pace.amount && fiveK > (WorkoutPreset.VO2MAX_RUN.target(t) as TargetSpec.Pace).centre)
    }
}
