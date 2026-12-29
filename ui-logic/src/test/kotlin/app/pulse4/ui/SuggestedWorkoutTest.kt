package app.pulse4.ui

import app.pulse4.analytics.DailyTraining
import app.pulse4.analytics.RatedSession
import app.pulse4.analytics.Strain
import app.pulse4.analytics.TrainingLevel
import app.pulse4.domain.Sport
import app.pulse4.training.DurationSpec
import app.pulse4.training.WorkoutNode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SuggestedWorkoutTest {
    private fun advice(level: TrainingLevel, sport: Sport = Sport.RUNNING, minutes: Int? = null, maxRunM: Double? = null) = DailyTraining.Result.Advice(
        level, doneToday = false, last = RatedSession("a", sport, 0, 1, 40.0, null, Strain.LIGHT, true), reasons = emptyList(), sport = sport,
        minutes = minutes, maxRunM = maxRunM, regularFromMs = null, staleSinceMs = null, nightKnown = true, planned = null,
    )

    private fun of(a: DailyTraining.Result.Advice) = SuggestedWorkout.of(a, "Volně")

    @Test
    fun `an easy day keeps the suggested length and passes the editor checks`() {
        val draft = of(advice(TrainingLevel.LIGHT, minutes = 20))!!
        assertEquals(20 * 60, draft.workout.nodes.sumOf { ((it as WorkoutNode.Step).duration as DurationSpec.Time).seconds })
        assertTrue(draft.valid)
        assertEquals("Volně" to Sport.CYCLING, of(advice(TrainingLevel.REGULAR, Sport.CYCLING, 60))!!.workout.let { it.name to it.sport })
    }

    @Test
    fun `intervals are offered only to a runner whose longest run allows them`() {
        assertEquals(WorkoutPreset.THRESHOLD_RUN.workoutName, of(advice(TrainingLevel.HARD, maxRunM = 11_000.0))!!.workout.name)
        assertNull(of(advice(TrainingLevel.HARD, maxRunM = 6_000.0)))
        assertNull(of(advice(TrainingLevel.HARD)))
        assertEquals(WorkoutPreset.SWEETSPOT_RIDE.workoutName, of(advice(TrainingLevel.HARD, Sport.CYCLING))!!.workout.name)
    }

    @Test
    fun `nothing is prepared for rest, other sports, a finished day or a day that has a plan`() {
        assertNull(of(advice(TrainingLevel.REST)))
        assertNull(of(advice(TrainingLevel.REGULAR, Sport.SWIMMING, 40)))
        val easy = advice(TrainingLevel.LIGHT, minutes = 40)
        assertNull(of(easy.copy(doneToday = true)))
        assertNull(of(easy.copy(planned = DailyTraining.Planned("X", intervals = false))))
    }
}
