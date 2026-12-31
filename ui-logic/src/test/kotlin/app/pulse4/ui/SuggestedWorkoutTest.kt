package app.pulse4.ui

import app.pulse4.analytics.DailyTraining
import app.pulse4.analytics.RatedSession
import app.pulse4.analytics.SessionGuide
import app.pulse4.analytics.Strain
import app.pulse4.analytics.TrainingLevel
import app.pulse4.domain.Sport
import app.pulse4.training.DurationSpec
import app.pulse4.training.TargetSpec
import app.pulse4.training.WorkoutNode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SuggestedWorkoutTest {
    private fun advice(level: TrainingLevel, sport: Sport = Sport.RUNNING, minutes: Int? = null, maxRunM: Double? = null) = DailyTraining.Result.Advice(
        level, doneToday = false, last = RatedSession("a", sport, 0, 1, 40.0, null, Strain.LIGHT, true), reasons = emptyList(), sport = sport,
        minutes = minutes, maxRunM = maxRunM, regularFromMs = null, staleSinceMs = null, nightKnown = true, planned = null,
    )

    private val known = AthleteThresholds(AthleteThresholds.Value(300, 12))

    private fun of(a: DailyTraining.Result.Advice, t: AthleteThresholds = AthleteThresholds.NONE) = SuggestedWorkout.of(a, "Volně", t)

    @Test
    fun `an easy day keeps the suggested length and passes the editor checks`() {
        val draft = of(advice(TrainingLevel.LIGHT, minutes = 20))!!
        assertEquals(20 * 60, draft.workout.nodes.sumOf { ((it as WorkoutNode.Step).duration as DurationSpec.Time).seconds })
        assertTrue(draft.valid)
        fun target(g: SessionGuide?) = of(advice(TrainingLevel.LIGHT, minutes = 30).copy(guide = g))!!.also { assertTrue(it.valid) }.workout.nodes.map { (it as WorkoutNode.Step).target }
        val none = TargetSpec.None
        assertEquals(listOf(none, TargetSpec.Pace(357, 455), none), target(SessionGuide(127, 148, 357, 455)))
        assertEquals(listOf(none, TargetSpec.HeartRate(127, 148), none), target(SessionGuide(127, 148)))
        assertEquals(listOf(none, none, none), target(null))
        assertEquals("Volně" to Sport.CYCLING, of(advice(TrainingLevel.REGULAR, Sport.CYCLING, 60))!!.workout.let { it.name to it.sport })
    }

    @Test
    fun `a harder run is a tempo run at the runner's own pace and within the longest run limit`() {
        // Práh 5:00/km: 20 + 20 min je 7,2 km, 15 + 20 min 6,2 km.
        val lengths = listOf(7_300.0, 7_100.0, 6_100.0).map { SuggestedWorkout.tempoMinutes(advice(TrainingLevel.HARD, maxRunM = it), known) }
        assertEquals(listOf(20, 15, null), lengths)
        val short = of(advice(TrainingLevel.HARD, maxRunM = 7_100.0), known)!!
        val work = short.workout.nodes[1] as WorkoutNode.Step
        assertEquals(DurationSpec.Time(900) to TargetSpec.Pace(300, 316), work.duration to work.target)
        assertTrue(short.valid && "15" in short.workout.name && SuggestedWorkout.isDemanding(short.workout))

        assertEquals(WorkoutPreset.TEMPO_RUN.workoutName, of(advice(TrainingLevel.HARD, maxRunM = 11_000.0))!!.workout.name)
        assertNull(of(advice(TrainingLevel.HARD, maxRunM = 5_000.0)))
        assertNull(of(advice(TrainingLevel.HARD)))
        assertEquals(WorkoutPreset.SWEETSPOT_RIDE.workoutName, of(advice(TrainingLevel.HARD, Sport.CYCLING))!!.workout.name)
        assertFalse(SuggestedWorkout.isDemanding(WorkoutPreset.EASY_RUN.build(known).workout))
    }

    @Test
    fun `nothing is prepared for rest, other sports, a finished day or a day that has a plan`() {
        assertNull(of(advice(TrainingLevel.REST)))
        assertNull(of(advice(TrainingLevel.REGULAR, Sport.SWIMMING, 40)))
        assertNull(of(advice(TrainingLevel.LIGHT, Sport.STRENGTH, 20)))
        fun strength(l: TrainingLevel) = of(advice(l, Sport.STRENGTH, 45))!!.also { assertTrue(it.valid) }.workout
        assertTrue(SuggestedWorkout.isDemanding(strength(TrainingLevel.HARD)) && !SuggestedWorkout.isDemanding(strength(TrainingLevel.REGULAR)))
        assertFalse(SuggestedWorkout.isDemanding(WorkoutPreset.PILATES_CORE.build(known).workout))
        val easy = advice(TrainingLevel.LIGHT, minutes = 40)
        assertNull(of(easy.copy(doneToday = true)))
        assertNull(of(easy.copy(planned = DailyTraining.Planned("w", "X", demanding = false))))
    }
}
