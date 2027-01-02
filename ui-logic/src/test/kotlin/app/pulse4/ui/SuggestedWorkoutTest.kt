package app.pulse4.ui

import app.pulse4.analytics.BodyPart
import app.pulse4.analytics.DailyTraining
import app.pulse4.analytics.PlannedRun
import app.pulse4.analytics.RatedSession
import app.pulse4.analytics.RunKind
import app.pulse4.analytics.RunStyle
import app.pulse4.analytics.SessionGuide
import app.pulse4.analytics.Strain
import app.pulse4.analytics.StrengthFocus
import app.pulse4.analytics.TrainingChoice
import app.pulse4.analytics.TrainingLevel
import app.pulse4.analytics.TrainingOption
import app.pulse4.domain.Sport
import app.pulse4.domain.StrengthSet
import app.pulse4.training.DurationSpec
import app.pulse4.training.TargetSpec
import app.pulse4.training.WorkoutKind
import app.pulse4.training.WorkoutNode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SuggestedWorkoutTest {
    private fun option(level: TrainingLevel, choice: TrainingChoice = TrainingChoice.RUN, minutes: Int? = null, maxRunM: Double? = null, focus: StrengthFocus? = null, styles: List<RunStyle> = listOf(RunStyle.TEMPO)) =
        TrainingOption(choice, level, Sport.RUNNING, minutes, maxRunM, focus = focus, styles = styles.takeIf { choice == TrainingChoice.RUN && level == TrainingLevel.HARD }.orEmpty())

    private fun advice(o: TrainingOption) = DailyTraining.Result.Advice(
        o.level, doneToday = false, last = RatedSession("a", Sport.RUNNING, 0, 1, 40.0, null, Strain.LIGHT, true), reasons = emptyList(), options = listOf(o),
        regularFromMs = null, staleSinceMs = null, nightKnown = true, planned = null,
    )

    private val known = AthleteThresholds(AthleteThresholds.Value(300, 12))

    private fun of(o: TrainingOption, t: AthleteThresholds = AthleteThresholds.NONE) = SuggestedWorkout.of(o, t)

    @Test
    fun `an easy day keeps the suggested length and passes the editor checks`() {
        val draft = of(option(TrainingLevel.LIGHT, minutes = 20))!!
        assertEquals(20 * 60, draft.workout.nodes.sumOf { ((it as WorkoutNode.Step).duration as DurationSpec.Time).seconds })
        assertTrue(draft.valid)
        fun target(g: SessionGuide?) = of(option(TrainingLevel.LIGHT, minutes = 30).copy(guide = g))!!.also { assertTrue(it.valid) }.workout.nodes.map { (it as WorkoutNode.Step).target }
        val none = TargetSpec.None
        assertEquals(listOf(none, TargetSpec.Pace(357, 455), none), target(SessionGuide(127, 148, 357, 455)))
        assertEquals(listOf(none, TargetSpec.HeartRate(127, 148), none), target(SessionGuide(127, 148)))
        assertEquals(listOf(none, none, none), target(null))
        assertEquals("Jízda v obvyklé délce" to Sport.CYCLING, of(option(TrainingLevel.REGULAR, TrainingChoice.RIDE, 60))!!.workout.let { it.name to it.sport })
    }

    @Test
    fun `a run from the goal plan keeps the planned distance and the race is not a workout`() {
        fun planned(kind: RunKind) = of(option(TrainingLevel.REGULAR, minutes = 90).copy(guide = SessionGuide(paceFast = 357, paceSlow = 455), planned = PlannedRun(java.time.LocalDate.of(2027, 1, 10), kind, 12_000)))
        val long = planned(RunKind.LONG)!!
        assertTrue(long.valid)
        assertEquals("Dlouhý běh" to listOf(DurationSpec.Distance(12_000) to TargetSpec.Pace(357, 455)), long.workout.name to long.workout.nodes.map { (it as WorkoutNode.Step).let { s -> s.duration to s.target } })
        assertEquals("Volný běh", planned(RunKind.EASY)!!.workout.name)
        assertNull(planned(RunKind.RACE))
    }

    @Test
    fun `a harder run is a tempo run at the runner's own pace and within the longest run limit`() {
        // Práh 5:00/km: 20 + 20 min je 7,2 km, 15 + 20 min 6,2 km.
        val lengths = listOf(7_300.0, 7_100.0, 6_100.0).map { HarderRun.tempoMinutes(option(TrainingLevel.HARD, maxRunM = it), known) }
        assertEquals(listOf(20, 15, null), lengths)
        val short = of(option(TrainingLevel.HARD, maxRunM = 7_100.0), known)!!
        val work = short.workout.nodes[1] as WorkoutNode.Step
        assertEquals(DurationSpec.Time(900) to TargetSpec.Pace(300, 316), work.duration to work.target)
        assertTrue(short.valid && "15" in short.workout.name && WorkoutTraits.isDemanding(short.workout))

        assertEquals(WorkoutPreset.TEMPO_RUN.workoutName, of(option(TrainingLevel.HARD, maxRunM = 11_000.0))!!.workout.name)
        assertNull(of(option(TrainingLevel.HARD, maxRunM = 5_000.0)))
        assertNull(of(option(TrainingLevel.HARD)))
        assertEquals(WorkoutPreset.SWEETSPOT_RIDE.workoutName, of(option(TrainingLevel.HARD, TrainingChoice.RIDE))!!.workout.name)
        assertFalse(WorkoutTraits.isDemanding(WorkoutPreset.EASY_RUN.build(known).workout))
    }

    @Test
    fun `intervals and sprints are offered only when they fit the longest run limit`() {
        fun run(maxRunM: Double, vararg s: RunStyle) = option(TrainingLevel.HARD, maxRunM = maxRunM, styles = s.toList().ifEmpty { RunStyle.entries })
        assertEquals(RunStyle.entries.toList(), HarderRun.styles(run(9_000.0), known))
        assertEquals(emptyList(), HarderRun.styles(run(3_000.0), known))
        // Práh 5:00/km: kratší běh v tempu 6,2 km, sprinty i s rozklusáním 6,2 km, intervaly 7,8 km.
        assertEquals(listOf(RunStyle.TEMPO, RunStyle.SPRINTS), HarderRun.styles(run(6_300.0), known))
        assertNull(HarderRun.tempoMinutes(run(9_000.0, RunStyle.SPRINTS), known))
        val sprints = of(run(9_000.0, RunStyle.SPRINTS), known)!!
        assertTrue(sprints.valid && WorkoutTraits.isDemanding(sprints.workout))
        assertEquals(listOf(WorkoutPreset.SPRINT_RUN, WorkoutPreset.VO2MAX_RUN).map { it.workoutName }, listOf(sprints, of(run(9_000.0, RunStyle.INTERVALS))!!).map { it.workout.name })
    }

    @Test
    fun `own order of kinds survives unknown and missing names and sorts the offer`() {
        assertNull(ChoiceOrder.parse(null) ?: ChoiceOrder.parse(" ,NONSENSE"))
        val order = ChoiceOrder.parse("STRENGTH,NONSENSE,WALK,STRENGTH")!!
        assertEquals(ChoiceOrder.ALL.toSet() to listOf(TrainingChoice.STRENGTH, TrainingChoice.WALK, TrainingChoice.RUN), order.toSet() to order.take(3))
        assertEquals(ChoiceOrder.ALL.size, order.size)
        assertEquals(order, ChoiceOrder.parse(ChoiceOrder.format(order)))
        assertEquals(listOf(TrainingChoice.WALK, TrainingChoice.STRENGTH), ChoiceOrder.move(order, 0, 1).take(2))
        assertEquals(order to order, ChoiceOrder.move(order, 0, -1) to ChoiceOrder.move(order, order.lastIndex, 1))
        val offer = listOf(TrainingChoice.RUN, TrainingChoice.STRENGTH, TrainingChoice.WALK).map { option(TrainingLevel.LIGHT, it) }
        assertEquals(listOf(TrainingChoice.STRENGTH, TrainingChoice.WALK, TrainingChoice.RUN), ChoiceOrder.sort(offer, "STRENGTH,WALK").map { it.choice })
        val rest = option(TrainingLevel.REST, TrainingChoice.REST)
        assertEquals(listOf(TrainingChoice.REST, TrainingChoice.STRENGTH), ChoiceOrder.sort(listOf(rest) + offer, "STRENGTH,WALK").map { it.choice }.take(2))
        assertNull(of(rest))
        assertEquals(offer, ChoiceOrder.sort(offer, null))
    }

    @Test
    fun `every kind has a valid workout that matches the day`() {
        for (level in listOf(TrainingLevel.LIGHT, TrainingLevel.REGULAR, TrainingLevel.HARD)) for (choice in ChoiceOrder.ALL) {
            val w = of(option(level, choice, minutes = 20, maxRunM = 9_000.0, focus = StrengthFocus.FULL), known)!!.also { assertTrue(it.valid, "$level $choice ${it.issues}") }.workout
            if (level < TrainingLevel.HARD) assertFalse(WorkoutTraits.isDemanding(w), "$level $choice")
            assertEquals(choice in listOf(TrainingChoice.WALK, TrainingChoice.MOBILITY), WorkoutTraits.isGentle(w))
        }
        assertEquals(WorkoutKind.CARDIO to WorkoutKind.HIIT, of(option(TrainingLevel.REGULAR, TrainingChoice.CARDIO))!!.workout.kind to of(option(TrainingLevel.HARD, TrainingChoice.CARDIO))!!.workout.kind)
        fun lift(level: TrainingLevel, f: StrengthFocus) = of(option(level, TrainingChoice.STRENGTH, focus = f))!!.also { assertTrue(it.valid) }.workout
        assertEquals(4, StrengthFocus.entries.map { lift(TrainingLevel.REGULAR, it).name }.toSet().size)
        assertTrue(WorkoutTraits.isDemanding(lift(TrainingLevel.HARD, StrengthFocus.LEGS)))
        assertFalse(WorkoutTraits.isDemanding(WorkoutPreset.PILATES_CORE.build(known).workout))
    }

    @Test
    fun `nothing is prepared when strength should wait, on a finished day or a day that has a plan`() {
        assertNull(of(option(TrainingLevel.LIGHT, TrainingChoice.STRENGTH)))
        val easy = option(TrainingLevel.LIGHT, minutes = 40)
        fun planned(change: (DailyTraining.Result.Advice) -> DailyTraining.Result.Advice) = SuggestedWorkout.of(change(advice(easy)), easy, known)
        assertTrue(planned { it }!!.valid)
        assertNull(planned { it.copy(doneToday = true) })
        assertNull(planned { it.copy(planned = DailyTraining.Planned("w", "X", demanding = false)) })
    }

    @Test
    fun `sets of a finished strength workout tell what was trained`() {
        fun trained(vararg sets: Pair<String?, String?>) = WorkoutTraits.trained(sets.map { (c, n) -> StrengthSet(0, "ACTIVE", exerciseCategory = c, exerciseName = n) } + StrengthSet(1, "REST"))
        assertEquals(setOf(BodyPart.UPPER), trained("BENCH_PRESS" to "BARBELL_BENCH_PRESS", "row" to null, "PLANK" to "PLANK"))
        assertEquals(setOf(BodyPart.LEGS), trained("SQUAT" to "GOBLET_SQUAT", "LUNGE" to null))
        assertEquals(BodyPart.entries.toSet(), trained("SQUAT" to null, "CURL" to null))
        assertEquals(listOf(null, null, null, null), listOf(trained(), trained("UNKNOWN" to null, "SQUAT" to null), trained("DEADLIFT" to null), trained("PLANK" to "PLANK")))
    }

    @Test
    fun `a beginner starts lighter with own weights and a long pause or a child keeps body weight`() {
        val own = AthleteThresholds(equipment = Equipment().add(Gear.KETTLEBELL, 8_000).add(Gear.KETTLEBELL, 12_000).add(Gear.KETTLEBELL, 16_000))
        fun lift(why: TrainingOption.Why?) = of(option(TrainingLevel.HARD, TrainingChoice.STRENGTH, focus = StrengthFocus.BODYWEIGHT).copy(why = why), own)!!.workout
        val beginner = lift(TrainingOption.Why.NewToYou)
        assertEquals(12_000, beginner.exercises().maxOf { it.weightG ?: 0 })
        assertTrue(beginner.nodes.filterIsInstance<WorkoutNode.Repeat>().all { it.count == 2 })
        assertTrue(lift(null).exercises().all { it.weightG == null })
    }
}
