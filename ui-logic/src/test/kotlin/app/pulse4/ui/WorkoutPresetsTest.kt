package app.pulse4.ui

import app.pulse4.analytics.ThresholdEstimate
import app.pulse4.domain.Sport
import app.pulse4.figure.Movements
import app.pulse4.figure.Muscle
import app.pulse4.training.ExerciseCatalog
import app.pulse4.training.ExerciseGroup
import app.pulse4.training.TargetSpec
import app.pulse4.training.WorkoutKind
import app.pulse4.training.WorkoutNode
import app.pulse4.training.WorkoutValidator
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class WorkoutPresetsTest {
    private val known = AthleteThresholds(AthleteThresholds.Value(300, null), AthleteThresholds.Value(200, 5))

    @Test
    fun targetsFollowTheAthlete() {
        assertEquals(TargetSpec.Pace(291, 306), WorkoutPreset.THRESHOLD_RUN.target(known))
        assertEquals(TargetSpec.Pace(268, 283), WorkoutPreset.VO2MAX_RUN.target(known))
        assertEquals(TargetSpec.Power(176, 188), WorkoutPreset.SWEETSPOT_RIDE.target(known))
        assertEquals(TargetSpec.Pace(345, 390), WorkoutPreset.EASY_RUN.target(known))
        assertEquals(TargetSpec.Pace(450, 511), WorkoutPreset.EASY_RUN.target(AthleteThresholds(AthleteThresholds.Value(450, 1, rough = true))))
        assertEquals(TargetSpec.None, WorkoutPreset.SPRINT_RUN.target(known))
    }

    @Test
    fun withoutThresholdsNoPresetInventsATarget() {
        WorkoutPreset.entries.forEach { assertEquals(TargetSpec.None, it.target(AthleteThresholds.NONE), it.name) }
    }

    @Test
    fun everyPresetIsValidAtTheLimits() {
        val cases = listOf(AthleteThresholds.NONE, known) + listOf(
            PaceInput.PACE_RANGE.first to PaceInput.FTP_RANGE.first,
            PaceInput.PACE_RANGE.last to PaceInput.FTP_RANGE.last,
        ).map { (p, w) -> AthleteThresholds(AthleteThresholds.Value(p, null), AthleteThresholds.Value(w, null)) }
        for (t in cases) for (p in WorkoutPreset.entries) {
            val issues = WorkoutValidator.validate(p.build(t).workout)
            assertTrue(issues.isEmpty(), "$p $t: $issues")
        }
    }

    @Test
    fun manualValueWinsOverEstimate() {
        val runs = List(3) { ThresholdEstimate.Session(Sport.RUNNING, 1_000, 12_000.0, 3600.0, null) }
        assertEquals(AthleteThresholds.Value(300, 3), AthleteThresholds.of(null, null, runs, 2_000).pace)
        assertEquals(AthleteThresholds.Value(250, null), AthleteThresholds.of(250, null, runs, 2_000).pace)
    }

    @Test
    fun untouchedPresetIsRetargetedAndEditedOneIsKept() {
        val draft = WorkoutPreset.THRESHOLD_RUN.build(AthleteThresholds.NONE)
        val updated = WorkoutPreset.retarget(draft, AthleteThresholds.NONE, known)
        assertEquals(WorkoutPreset.THRESHOLD_RUN.build(known).workout.nodes, updated.workout.nodes)
        val edited = draft.rename("Můj trénink")
        assertSame(edited, WorkoutPreset.retarget(edited, AthleteThresholds.NONE, known))
    }

    @Test
    fun paceIsReadAsClockOrSeconds() {
        assertEquals(275, PaceInput.parse("4:35"))
        assertEquals(275, PaceInput.parse(" 275 "))
        assertNull(PaceInput.parse("4:75"))
        assertNull(PaceInput.parse("4:"))
        assertEquals("4:05", PaceInput.format(245))
    }

    private fun entry(key: String) = ExerciseCatalog.entries.first { it.key == key }

    @Test
    fun exerciseFormBuildsWhatItReadsBack() {
        val form = ExerciseForm.new(entry("SQUAT/GOBLET_SQUAT")).copy(weight = "12,5", sets = "4", rest = "60")
        val node = form.build() as WorkoutNode.Repeat
        assertEquals(10 to 12_500, node.steps[0].exercise?.let { it.reps to it.weightG })
        assertEquals(form, ExerciseForm.of(node))
        assertEquals("4× [ Goblet dřep · 10× · 12,5 kg → odpočinek · 1 min ]", WorkoutText.describe(node))
        assertTrue(form.copy(sets = "1").build() is WorkoutNode.Step)
        assertTrue(ExerciseForm.new(entry("PLANK/PLANK")).timed)
        for (bad in listOf(form.copy(sets = "0"), form.copy(rest = "x"), form.copy(weight = "abc"), form.copy(amount = ""), form.timed(true).copy(amount = "9999"))) assertTrue(!bad.ready)
        // Blok s více cviky, s jinou pauzou nebo bez cviků se upravuje po krocích.
        assertNull(ExerciseForm.of(node.copy(steps = node.steps + node.steps.first())))
        assertNull(ExerciseForm.of(WorkoutDraft.empty().addInterval().workout.nodes.single()))
        for (p in WorkoutPreset.entries.filter { it.kind == WorkoutKind.STRENGTH }) assertTrue(p.build(known).workout.nodes.drop(1).all { ExerciseForm.of(it) != null }, p.name)
    }

    @Test
    fun lastUsedExercisesComeOnceAndNewestFirst() {
        fun workout(kg: String) = WorkoutDraft.empty(WorkoutKind.STRENGTH).add(ExerciseForm.new(entry("SQUAT/GOBLET_SQUAT")).copy(weight = kg).build()).add(ExerciseForm.new(entry("PLANK/PLANK")).build()).workout
        assertEquals(listOf(20_000, null), recentExercises(listOf(workout("20"), workout("15"))).map { it.exercise?.weightG })
    }

    /** Co člověk napíše a jaký cvik má být mezi prvními třemi. */
    @Test
    fun exercisesAreFoundTheWayPeopleTypeThem() {
        val expected = mapOf(
            "mrtvy tah" to "DEADLIFT/BARBELL_DEADLIFT", "tah mrtvý" to "DEADLIFT/BARBELL_DEADLIFT", "deadlift" to "DEADLIFT/BARBELL_DEADLIFT", "mrtvi tah" to "DEADLIFT/BARBELL_DEADLIFT",
            "bench" to "BENCH_PRESS/BARBELL_BENCH_PRESS", "benchpress" to "BENCH_PRESS/BARBELL_BENCH_PRESS", "bemch jednorucky" to "BENCH_PRESS/DUMBBELL_BENCH_PRESS",
            "legpress" to "SQUAT/LEG_PRESS", "tlak nohama" to "SQUAT/LEG_PRESS", "drepy" to "SQUAT/SQUAT", "drep cinka zada" to "SQUAT/BARBELL_BACK_SQUAT", "bulharsky" to "LUNGE/DUMBBELL_BULGARIAN_SPLIT_SQUAT",
            "biceps kladka" to "CURL/CABLE_BICEPS_CURL", "kladka triceps" to "TRICEPS_EXTENSION/TRICEPS_PRESSDOWN", "shyby" to "PULL_UP/PULL_UP", "kliky" to "PUSH_UP/PUSH_UP", "angličáky" to "TOTAL_BODY/BURPEE",
            "burpe" to "TOTAL_BODY/BURPEE", "lýtka" to "CALF_RAISE/STANDING_CALF_RAISE", "plnak" to "PLANK/PLANK", "prkno na boku" to "PLANK/SIDE_PLANK", "hip thrust" to "HIP_RAISE/BARBELL_HIP_THRUST_WITH_BENCH",
            "rusky tvist" to "CORE/RUSSIAN_TWIST", "kettlebel swing" to "HIP_RAISE/KETTLEBELL_SWING", "face pull" to "ROW/FACE_PULL", "pull up" to "PULL_UP/PULL_UP",
            "zercher drep" to "SQUAT/ZERCHER_SQUAT", "kladivo" to "CURL/DUMBBELL_HAMMER_CURL", "tricak" to "TRICEPS_EXTENSION/TRICEPS_PRESSDOWN",
        )
        val wrong = expected.mapNotNull { (q, key) -> ExerciseSearch.find(q, null).map { it.key }.let { if (key in it.take(TOP)) null else "$q: ${it.indexOf(key)} ${it.take(TOP)}" } }
        assertEquals(emptyList(), wrong)
        assertEquals(emptyList(), ExerciseSearch.find("xyzxyz", null))
    }

    /** Každý cvik má český název a najde se pod ním i pod anglickým; běžné pojmy dají v obou jazycích tentýž cvik. */
    @Test
    fun czechAndEnglishLeadToTheSameExercise() {
        val lost = ExerciseCatalog.entries.flatMap { e -> listOf(e.czech, e.english).filter { name -> e !in ExerciseSearch.find(name, null).take(TOP) }.map { "${e.key}: $it" } }
        assertEquals(emptyList(), lost)
        val pairs = listOf(
            "mrtvý tah" to "deadlift", "rumunský mrtvý tah" to "romanian deadlift", "dřep" to "squat", "výpad" to "lunge", "shyb" to "pull up", "klik" to "push up", "prkno" to "plank",
            "boční prkno" to "side plank", "krčení ramen" to "shrug", "francouzský tlak" to "lying triceps extension", "přítahy v předklonu" to "bent over row", "angličák" to "burpee",
            "hýžďový most" to "glute bridge", "farmářská chůze" to "farmers walk", "turecký zvedák" to "turkish get up", "výskok na bednu" to "box jump", "přemístění" to "clean", "nadhoz" to "clean and jerk",
            "trh" to "snatch", "rozpažky" to "flye", "upažování" to "lateral raise", "předpažování" to "front raise", "zkracovačka" to "crunch", "sed leh" to "sit up", "horolezec" to "mountain climber",
            "švihadlo" to "jump rope", "kladivový zdvih" to "hammer curl", "zakopávání" to "leg curl", "předkopávání" to "leg extension", "výpony" to "calf raise", "bojovník" to "warrior", "holub" to "pigeon",
        )
        val apart = pairs.mapNotNull { (cs, en) -> (ExerciseSearch.find(cs, null).first() to ExerciseSearch.find(en, null).first()).takeIf { it.first != it.second }?.let { "$cs=${it.first.key} $en=${it.second.key}" } }
        assertEquals(emptyList(), apart)
    }

    @Test
    fun exercisesFollowTheChosenGroup() {
        assertEquals(setOf(ExerciseGroup.LEGS), ExerciseSearch.find("", ExerciseGroup.LEGS).map { it.group }.toSet())
        assertEquals(emptyList(), ExerciseSearch.find("mrtvy tah", ExerciseGroup.CHEST).filter { it.group != ExerciseGroup.CHEST })
        assertTrue(ExerciseSearch.find("prsa", null).take(TOP).all { it.group == ExerciseGroup.CHEST })
        // „Vše“ je totéž co partie nebo svaly dohromady, bez hledání i s ním.
        listOf("", "tlak", "mrtvy tah", "bemch jednorucky").forEach { q ->
            val all = ExerciseSearch.find(q, null).map { it.key }
            assertEquals(all.sorted(), ExerciseGroup.entries.flatMap { ExerciseSearch.find(q, it) }.map { it.key }.sorted(), q)
            assertEquals(all.toSet(), Muscle.entries.flatMap { m -> MuscleSearch.find(q, m).flatMap { it.second } }.map { it.key }.toSet() + all.filter { it == NO_MUSCLE }, q)
        }
        assertEquals(ExerciseCatalog.entries.toSet(), ExerciseSearch.find("", null).toSet())
    }

    /** Dynamické cviky mají značku a najdou se i slovem; pohyby, podle kterých se poznají, opravdu existují. */
    @Test
    fun explosiveExercisesAreMarked() {
        assertEquals(emptySet(), EXPLOSIVE - Movements.all.keys)
        val marks = listOf("PLYO/BODY_WEIGHT_JUMP_SQUAT", "HIP_RAISE/KETTLEBELL_SWING", "PULL_UP/KIPPING_PULL_UP", "PLANK/PLANK", "CHOP/CABLE_WOODCHOP").map { ExerciseCatalog.find(it)!!.dynamic }
        assertEquals(listOf(true, true, true, false, false), marks)
        assertTrue(ExerciseSearch.find("dynamika", null).let { found -> found.size > TOP && found.all { it.dynamic } })
    }

    @Test
    fun estimateCountsRepeatsPaceAndReps() {
        val run = WorkoutEstimate.of(WorkoutPreset.THRESHOLD_RUN.build(AthleteThresholds.NONE).workout)
        assertEquals(10, run.bars.size)
        assertEquals("asi 52 min", run.text)
        assertEquals("asi 48 min · 8,4 km", WorkoutEstimate.of(WorkoutPreset.THRESHOLD_RUN.build(known).workout, known).text)
        val open = WorkoutDraft.empty().add(StepForm.new(WorkoutKind.RUN).end(StepForm.End.LAP).build()).workout
        assertNull(WorkoutEstimate.of(open).text)
        assertEquals("asi 2 min", WorkoutEstimate.of(WorkoutDraft.empty(WorkoutKind.STRENGTH).add(ExerciseForm.new(entry("SQUAT/SQUAT")).copy(sets = "2", rest = "30").build()).workout).text)
    }

    /** Tempo zadané u úseku se ukáže tak, jak ho člověk napsal, a rozklusání vyjde vždy pomalejší. */
    @Test
    fun paceEnteredAtAStepIsShownAndSlowsTheJogging() {
        val draft = WorkoutPreset.TEMPO_RUN.build(AthleteThresholds.NONE)
        fun steps(d: WorkoutDraft) = d.workout.nodes.map { it as WorkoutNode.Step }
        val (warmup, work) = steps(draft)
        assertEquals("volně" to null, WorkoutText.easy(WorkoutKind.RUN, warmup, null) to WorkoutText.easy(WorkoutKind.RUN, work, null))
        assertEquals(listOf(false, true, false), steps(draft).map { WorkoutText.lacksPace(WorkoutKind.RUN, it) })
        assertTrue(WorkoutPreset.SPRINT_RUN.build(known).workout.nodes.none { n -> n is WorkoutNode.Repeat && n.steps.any { WorkoutText.lacksPace(WorkoutKind.RUN, it) } })
        val paced = draft.set(NodePath(1), StepForm.of(WorkoutKind.RUN, work).pace("7:30").build())
        assertEquals("20 min · 7:30 /km", WorkoutText.detail(steps(paced)[1]))
        val alone = WorkoutEstimate.of(paced.workout)
        assertEquals("asi 40 min · 4,8 km", alone.text)
        assertEquals("volně, asi 9:20 /km", WorkoutText.easy(WorkoutKind.RUN, warmup, alone.easyS))
        assertEquals(500, WorkoutEstimate.of(paced.workout, known).easyS)
    }

    @Test
    fun anotherKindStartsEmptyWithItsOwnName() {
        val run = WorkoutPreset.THRESHOLD_RUN.build(known)
        assertSame(run, run.kind(WorkoutKind.RUN))
        for (k in WorkoutKind.entries - WorkoutKind.RUN) run.kind(k).workout.let { assertTrue(it.nodes.isEmpty() && it.kind == k && k.title in it.name, "$k") }
        for (p in WorkoutPreset.entries) assertEquals(p.kind, p.build(known).workout.watchKind, "do hodinek jde tam, kam patří")
    }

    private companion object {         /** Uvolnění vleže, při kterém žádný sval nepracuje ani se neprotahuje. */
        const val NO_MUSCLE = "POSE/CORPSE"
const val TOP = 3 }

    private val kettlebells = Equipment().add(Gear.KETTLEBELL, 16_000).add(Gear.KETTLEBELL, 8_000).add(Gear.KETTLEBELL, 12_000)

    @Test
    fun strengthPresetsUseOnlyWhatTheAthleteOwns() {
        val owned = listOf(
            Equipment(limited = true), kettlebells, kettlebells.toggle(Gear.BAR), Equipment().add(Gear.DUMBBELL, 5_000).add(Gear.DUMBBELL, 5_000),
            Equipment().add(Gear.DUMBBELL, 2_500), Equipment().toggle(Gear.BARBELL).toggle(Gear.BENCH), Equipment().toggle(Gear.BANDS),
        )
        for (own in owned) for (p in listOf(WorkoutPreset.STRENGTH_FULL, WorkoutPreset.STRENGTH_UPPER, WorkoutPreset.STRENGTH_LEGS)) {
            val draft = p.build(AthleteThresholds(equipment = own))
            assertTrue(draft.valid, "$p $own")
            val exercises = draft.workout.exercises()
            assertEquals(6, exercises.size, "$p $own")
            exercises.forEach { e ->
                val found = assertNotNull(ExerciseCatalog.find(e))
                assertTrue(own.allows(found), "$p $own ${found.key}")
                e.weightG?.let { assertTrue(it in own.pieces.values.flatten(), "${found.key} $it") }
            }
        }
    }

    @Test
    fun threeDifferentKettlebellsAreNeverAPair() {
        assertEquals(listOf(8_000, 12_000, 16_000), kettlebells.weights(ExerciseNeed.of(entry("SQUAT/GOBLET_SQUAT"))))
        assertEquals(16_000, kettlebells.startWeight(entry("SQUAT/GOBLET_SQUAT")))
        assertEquals(12_000, kettlebells.startWeight(entry("SQUAT/GOBLET_SQUAT"), easier = true))
        val pair = ExerciseCatalog.entries.filter { ExerciseNeed.of(it).pieces == 2 }
        assertTrue(pair.size > 50 && pair.none(kettlebells::allows))
        assertTrue(pair.any(kettlebells.add(Gear.KETTLEBELL, 12_000)::allows))
        assertNull(kettlebells.copy(limited = false).startWeight(entry("SQUAT/GOBLET_SQUAT")))
    }

    @Test
    fun neededGearIsReadFromTheExercise() {
        fun need(key: String) = ExerciseNeed.of(entry(key))
        assertEquals(ExerciseNeed(emptySet()), need("PUSH_UP/PUSH_UP"))
        assertEquals(setOf(Gear.BAR), need("PULL_UP/PULL_UP").gear)
        assertEquals(setOf(Gear.SUSPENSION), need("ROW/TRX_INVERTED_ROW").gear)
        assertEquals(setOf(Gear.BARBELL, Gear.BENCH), need("BENCH_PRESS/BARBELL_BENCH_PRESS").gear)
        assertEquals(ExerciseNeed(emptySet(), 1, setOf(Gear.KETTLEBELL)), need("HIP_RAISE/KETTLEBELL_SWING"))
        assertTrue(Equipment(limited = true, other = setOf(Gear.BENCH)).allows(entry("TRICEPS_EXTENSION/BENCH_DIP")))
    }

    @Test
    fun equipmentSurvivesSavingAndUnknownItems() {
        val own = kettlebells.add(Gear.DUMBBELL, 2_500).toggle(Gear.BAR)
        assertEquals(own, Equipment.parse(own.format()))
        assertEquals(own, Equipment.parse(own.format() + ";HOVERBOARD;LASER=5"))
        assertEquals(Equipment(), Equipment.parse(null))
        assertEquals(listOf(12_000), kettlebells.remove(Gear.KETTLEBELL, 8_000).remove(Gear.KETTLEBELL, 16_000).pieces[Gear.KETTLEBELL])
    }

    @Test
    fun untouchedPresetFollowsNewEquipment() {
        val from = AthleteThresholds.NONE
        val to = AthleteThresholds(equipment = kettlebells)
        val draft = WorkoutPreset.STRENGTH_FULL.build(from)
        assertEquals(WorkoutPreset.STRENGTH_FULL.build(to).workout.nodes, WorkoutPreset.retarget(draft, from, to).workout.nodes)
    }
}
