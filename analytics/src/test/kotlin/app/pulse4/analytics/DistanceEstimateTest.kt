package app.pulse4.analytics

import app.pulse4.domain.Activity
import app.pulse4.domain.ActivityKinds
import app.pulse4.domain.DistanceFrom
import app.pulse4.domain.Provider
import app.pulse4.domain.Sport
import app.pulse4.domain.TrackPoint
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DistanceEstimateTest {
    private val person = DistanceEstimate.Person(restingBpm = 55, hrMaxBpm = 185)

    private fun activity(type: String, minutes: Int = 60, km: Double? = null, bpm: Int? = null, steps: Int? = null, from: DistanceFrom? = null, id: String = "$type$km") = Activity(
        id = id, provider = Provider.GARMIN_PERSONAL, accountId = "a", externalId = null, sport = ActivityKinds.of(type)!!.sport, startUtcMs = 0, zoneId = "UTC",
        totalTimeS = minutes * 60.0, distanceM = km?.times(1000), avgHeartRate = bpm, steps = steps, garminType = type, distanceFrom = from,
    )

    private fun options(a: Activity, history: List<Activity> = emptyList(), track: List<TrackPoint> = emptyList(), of: DistanceEstimate.Person = person) =
        DistanceEstimate.options(a, a.sport, ActivityKinds.specific(a.garminType), track, history, of)

    private fun possible(a: Activity) = DistanceEstimate.possible(a, a.sport, ActivityKinds.specific(a.garminType))

    @Test fun `offered only where the watch measured nothing and the distance makes sense`() {
        assertTrue(possible(activity("skating")))
        assertTrue(possible(activity("field_hockey", km = 0.0)))
        assertTrue(possible(activity("indoor_cardio")))
        assertTrue(possible(activity("skating", km = 12.0, from = DistanceFrom.PULSE)), "an estimate can be redone")
        assertFalse(possible(activity("skating", km = 12.0)), "a measured distance is never replaced")
        for (still in listOf("yoga", "strength_training", "jump_rope", ActivityKinds.MULTISPORT)) assertFalse(possible(activity(still)), still)
    }

    @Test fun `field hockey is counted from steps and learns the step from measured games`() {
        val game = activity("field_hockey", minutes = 70, bpm = 150, steps = 8_000)
        val first = options(game).guesses.first()
        assertEquals(DistanceFrom.STEPS, first.from)
        assertEquals(8_000 * 0.86, first.distanceM, 1.0)
        val learned = options(game, listOf(activity("field_hockey", km = 7.0, steps = 7_000))).guesses.first()
        assertEquals(8_000.0, learned.distanceM, 1.0)
        assertEquals(1, learned.own)
        assertTrue(learned.highM - learned.lowM < first.highM - first.lowM)
    }

    @Test fun `skating without laps comes from heart rate and steps are ignored`() {
        val guess = options(activity("skating", bpm = 130, steps = 3_000)).guesses.single()
        assertEquals(DistanceFrom.PULSE, guess.from)
        assertTrue(guess.distanceM in 9_000.0..17_000.0, "${guess.distanceM}")
        assertTrue(options(activity("skating", bpm = 130), of = DistanceEstimate.Person()).guesses.isEmpty(), "no personal maximum, no guess")
        assertEquals(11 / 3.6, options(activity("skating")).speedMps, 1e-9)
    }

    @Test fun `standing with a low pulse adds nothing`() {
        fun track(bpm: (Int) -> Int) = (0..720).map { TrackPoint(tMs = it * 5_000L, heartRate = bpm(it)) }
        val skating = activity("skating", bpm = 110)
        val whole = options(skating, track = track { 140 }).guesses.single().distanceM
        val half = options(skating, track = track { if (it <= 360) 140 else 60 }).guesses.single().distanceM
        assertEquals(whole / 2, half, whole * 0.01)
    }

    @Test fun `counted laps and measured skates correct the next estimate, other estimates do not`() {
        val today = activity("skating", bpm = 130, id = "today")
        val plain = options(today).guesses.single().distanceM
        fun after(from: DistanceFrom?) = options(today, listOf(activity("skating", km = plain / 1000 * 0.7, bpm = 130, from = from, id = "before"))).guesses.single()
        assertEquals(plain * 0.7, after(DistanceFrom.LAPS).distanceM, 1.0)
        assertEquals(plain * 0.7, after(null).distanceM, 1.0)
        assertEquals(plain, after(DistanceFrom.PULSE).distanceM, 1.0)
    }

    @Test fun `own runs tell how much effort a heart beat means`() {
        val runs = { kmh: Double -> (1..3).map { activity("running", km = kmh, bpm = 145, id = "r$it") } }
        fun skated(kmh: Double) = options(activity("skating", bpm = 130), runs(kmh)).guesses.single().distanceM
        assertTrue(skated(12.0) > skated(8.0))
    }

    @Test fun `an estimated run sets no record`() {
        val run = activity("running", km = 10.0, minutes = 45)
        assertTrue(RunRecords.measure(run, emptyList()).efforts.isNotEmpty())
        assertTrue(RunRecords.measure(run.copy(distanceFrom = DistanceFrom.STEPS), emptyList()).efforts.isEmpty())
    }
}
