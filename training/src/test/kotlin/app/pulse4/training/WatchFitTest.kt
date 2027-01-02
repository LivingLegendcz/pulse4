package app.pulse4.training

import app.pulse4.domain.Sport
import com.garmin.fit.DateTime as FitDate
import com.garmin.fit.Decode
import com.garmin.fit.ExerciseCategory
import com.garmin.fit.ExerciseTitleMesg
import com.garmin.fit.FileIdMesg
import com.garmin.fit.Intensity
import com.garmin.fit.Mesg
import com.garmin.fit.MesgListener
import com.garmin.fit.ScheduleMesg
import com.garmin.fit.SubSport
import com.garmin.fit.WktStepDuration
import com.garmin.fit.WktStepTarget
import com.garmin.fit.WorkoutMesg
import com.garmin.fit.WorkoutStepMesg
import java.io.ByteArrayInputStream
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** Soubory pro hodinky čte oficiální FIT SDK, takže chyba v zápisu se neschová za stejnou chybou ve čtení. */
class WatchFitTest {
    private val run = Workout(
        "w", "Žluťoučký kůň úpěl ďábelské ódy ".repeat(3), Sport.RUNNING,
        listOf(
            WorkoutNode.Step(StepType.WARMUP, DurationSpec.Time(600), TargetSpec.HeartRate(120, 140)),
            WorkoutNode.Repeat(
                3,
                listOf(
                    WorkoutNode.Step(StepType.WORK, DurationSpec.Distance(1000), TargetSpec.Pace(250, 270)),
                    WorkoutNode.Step(StepType.RECOVERY, DurationSpec.Time(90), TargetSpec.Cadence(160, 180)),
                ),
            ),
            WorkoutNode.Step(StepType.COOLDOWN, DurationSpec.LapButton),
        ),
        "me",
    )

    private fun read(fit: ByteArray): List<Mesg> {
        assertTrue(Decode().checkFileIntegrity(ByteArrayInputStream(fit)))
        return buildList { Decode().read(ByteArrayInputStream(fit), MesgListener { add(it) }) }
    }

    @Test fun `workout reads back in the garmin sdk with its steps, targets and repeat`() {
        val mesgs = read(WatchFit.workout(run, "plan-1", "2026-12-30").fit)
        val head = WorkoutMesg(mesgs.single { it.num == 26 })
        assertTrue("P4: ${run.name}".startsWith(head.wktName) && head.wktName.toByteArray().size in 40..WatchFit.MAX_NAME_BYTES)
        assertEquals(5, head.numValidSteps)
        val steps = mesgs.filter { it.num == 27 }.map(::WorkoutStepMesg)
        assertEquals(listOf(0, 1, 2, 3, 4), steps.map { it.messageIndex })
        assertEquals(listOf(Intensity.WARMUP, Intensity.ACTIVE, Intensity.RECOVERY, Intensity.ACTIVE, Intensity.COOLDOWN), steps.map { it.intensity })
        assertEquals(listOf(600f, null, 90f), steps.take(3).map { it.durationTime })
        assertEquals(1000f, steps[1].durationDistance)
        assertEquals(listOf(220L, 240L), listOf(steps[0].customTargetValueLow, steps[0].customTargetValueHigh))
        assertEquals(listOf(3.703f, 4.0f), listOf(steps[1].customTargetSpeedLow, steps[1].customTargetSpeedHigh))
        assertEquals(listOf(80L, 90L), listOf(steps[2].customTargetValueLow, steps[2].customTargetValueHigh))
        assertEquals(WktStepDuration.REPEAT_UNTIL_STEPS_CMPLT, steps[3].durationType)
        assertEquals(listOf(1L, 3L), listOf(steps[3].durationValue, steps[3].targetValue), "od kroku 1, celkem třikrát")
        assertEquals(listOf(WktStepDuration.OPEN, WktStepTarget.OPEN), listOf(steps[4].durationType, steps[4].targetType))

        val ride = run.copy(sport = Sport.CYCLING, nodes = listOf(WorkoutNode.Step(StepType.WORK, DurationSpec.Time(60), TargetSpec.Power(200, 220))))
        val step = WorkoutStepMesg(read(WatchFit.workout(ride, "x", "2026-12-30").fit).single { it.num == 27 })
        assertEquals(listOf(1200L, 1220L), listOf(step.customTargetValueLow, step.customTargetValueHigh))
    }

    @Test fun `schedule names each workout by its own file and the day by utc noon`() {
        val later = WatchFit.workout(run.copy(name = "B"), "plan-2", "2027-01-02")
        val today = WatchFit.workout(run, "plan-1", "2026-12-30")
        val entries = read(WatchFit.schedule(listOf(later, today), "Pulse4", 1_798_646_800_000)).filter { it.num == 28 }.map(::ScheduleMesg)
        assertEquals(listOf("2026-12-30T12:00:00Z", "2027-01-02T12:00:00Z"), entries.map { Instant.ofEpochMilli(FitDate(it.scheduledTime).date.time).toString() })
        for ((w, e) in listOf(today, later).zip(entries)) {
            val file = FileIdMesg(read(w.fit).first())
            assertEquals(listOf<Any>(file.serialNumber, file.timeCreated.timestamp, file.manufacturer, file.product), listOf(e.serialNumber, e.timeCreated.timestamp, e.manufacturer, e.product))
        }
        assertFailsWith<IllegalArgumentException> { WatchFit.schedule(emptyList(), "Pulse4", 0) }
    }

    @Test fun `sending again is the same file, an edited workout is a new one`() {
        fun id(w: Workout) = WatchFit.workout(w, "plan-1", "2026-12-30").id
        assertEquals(id(run), id(run))
        assertNotEquals(id(run), id(run.copy(nodes = run.nodes.drop(1))))
    }

    @Test fun `strength workout names its exercises, reps and weight for the watch`() {
        val squat = WorkoutNode.Step(StepType.WORK, DurationSpec.LapButton, exercise = Exercise("SQUAT", "GOBLET_SQUAT", 10, 12_500))
        val unknown = WorkoutNode.Step(StepType.WORK, DurationSpec.Time(30), exercise = Exercise("NEW_THING", "SOMETHING"))
        val w = Workout("s", "Síla", Sport.STRENGTH, listOf(WorkoutNode.Repeat(3, listOf(squat, WorkoutNode.Step(StepType.REST, DurationSpec.Time(90)))), unknown), "me")
        val mesgs = read(WatchFit.workout(w, "plan-1", "2026-12-30").fit)
        val head = WorkoutMesg(mesgs.single { it.num == 26 })
        assertEquals(listOf<Any>(com.garmin.fit.Sport.TRAINING, SubSport.STRENGTH_TRAINING, 4), listOf(head.sport, head.subSport, head.numValidSteps))
        val steps = mesgs.filter { it.num == 27 }.map(::WorkoutStepMesg)
        assertEquals(listOf<Any>(WktStepDuration.REPS, 10L, 28, 37, 12.5f, 1), steps[0].let { listOf(it.durationType, it.durationReps, it.exerciseCategory, it.exerciseName, it.exerciseWeight, it.weightDisplayUnit) })
        assertEquals(listOf<Any?>(Intensity.REST, 90f, null), steps[1].let { listOf(it.intensity, it.durationTime, it.exerciseCategory) })
        assertEquals(ExerciseCategory.UNKNOWN, steps[3].exerciseCategory)
        val titles = mesgs.filter { it.num == 264 }.map(::ExerciseTitleMesg)
        assertEquals(listOf(ExerciseCatalog.title(squat.exercise!!), "Something"), titles.map { it.getWktStepName(0) })
        val swim = Workout("p", "Bazén", Sport.SWIMMING, listOf(WorkoutNode.Step(StepType.WORK, DurationSpec.Distance(50))), "me")
        assertEquals(25f, WorkoutMesg(read(WatchFit.workout(swim, "x", "2026-12-30").fit).single { it.num == 26 }).poolLength)
    }

    @Test fun `catalog numbers are the ones of the FIT profile`() {
        for (e in ExerciseCatalog.entries) {
            val names = Class.forName("com.garmin.fit." + e.category.split('_').joinToString("") { it.lowercase().replaceFirstChar(Char::uppercase) } + "ExerciseName")
            assertEquals(ExerciseCategory::class.java.getField(e.category).getInt(null) to names.getField(e.name).getInt(null), e.categoryCode to e.nameCode, e.key)
        }
        assertEquals(ExerciseCatalog.entries.size, ExerciseCatalog.entries.map { it.key }.toSet().size)
    }
}
