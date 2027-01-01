package app.pulse4.ui

import app.pulse4.analytics.ThresholdEstimate
import app.pulse4.domain.Sport
import app.pulse4.domain.Tr
import app.pulse4.training.DurationSpec
import app.pulse4.training.ExerciseCatalog
import app.pulse4.training.StepType
import app.pulse4.training.TargetSpec
import app.pulse4.training.WorkoutKind
import app.pulse4.training.WorkoutNode
import kotlin.math.roundToInt

/** Prahové hodnoty člověka, ze kterých se počítají cíle předvoleb. Bez hodnoty je předvolba bez cíle (podle pocitu). */
data class AthleteThresholds(val pace: Value? = null, val ftp: Value? = null) {
    /** [sessions] je počet záznamů u odhadu; `null` = hodnotu zadal uživatel. [rough] a [best] viz [ThresholdEstimate.Estimate]. */
    data class Value(val amount: Int, val sessions: Int?, val rough: Boolean = false, val best: Int = amount) {
        val manual: Boolean get() = sessions == null
    }

    companion object {
        val NONE = AthleteThresholds()

        /** Ruční hodnota má přednost před odhadem. */
        fun of(manualPaceSPerKm: Int?, manualFtpW: Int?, sessions: List<ThresholdEstimate.Session>, nowMs: Long) = AthleteThresholds(
            pace = manualPaceSPerKm?.let { Value(it, null) }
                ?: ThresholdEstimate.thresholdPaceSPerKm(sessions, nowMs)?.let { Value(it.value.roundToInt(), it.sessions, it.rough, it.best.roundToInt()) },
            ftp = manualFtpW?.let { Value(it, null) }
                ?: ThresholdEstimate.ftpW(sessions, nowMs)?.let { Value(it.value.roundToInt(), it.sessions) },
        )
    }
}

/** Rychlé předvolby tréninků. Cíle intervalů jsou podíl prahové rychlosti nebo výkonu daného člověka. */
enum class WorkoutPreset(private val workoutNameText: Tr, val kind: WorkoutKind) {
    THRESHOLD_RUN(Tr("Prahové intervaly 4×1 km", "Threshold intervals 4×1 km"), WorkoutKind.RUN),
    VO2MAX_RUN(Tr("VO2max 6×400 m"), WorkoutKind.RUN),
    /** Souvislý běh těsně pod prahem; klasická podoba je 20 minut (Daniels). */
    TEMPO_RUN(Tr("Běh v tempu 20 min", "Tempo run 20 min"), WorkoutKind.RUN),
    /** Mírnější než studie sprintů (4 až 7×30 s naplno, Koral et al. 2018): kratší úseky a rozcvičení 15 minut jsou naše volba. */
    SPRINT_RUN(Tr("Sprinty 6×20 s", "Sprints 6×20 s"), WorkoutKind.RUN),
    EASY_RUN(Tr("Aerobní výklus Z2", "Aerobic easy run Z2"), WorkoutKind.RUN),
    SWEETSPOT_RIDE(Tr("Cyklistický Sweetspot 3×10m", "Cycling sweetspot 3×10m"), WorkoutKind.RIDE),
    STRENGTH_FULL(Tr("Síla celého těla", "Full-body strength"), WorkoutKind.STRENGTH),
    STRENGTH_UPPER(Tr("Síla: horní polovina těla", "Strength: upper body"), WorkoutKind.STRENGTH),
    STRENGTH_LEGS(Tr("Síla: nohy a střed těla", "Strength: legs and core"), WorkoutKind.STRENGTH),
    STRENGTH_HOME(Tr("Síla doma bez náčiní", "Strength at home, no equipment"), WorkoutKind.STRENGTH),
    CARDIO_CIRCUIT(Tr("Kardio kruh 4 kola", "Cardio circuit, 4 rounds"), WorkoutKind.CARDIO),
    HIIT_40_20(Tr("HIIT 40/20"), WorkoutKind.HIIT),
    HIIT_TABATA(Tr("Tabata 8×20 s"), WorkoutKind.HIIT),
    SWIM_INTERVALS(Tr("Plavání 8×50 m", "Swimming 8×50 m"), WorkoutKind.SWIM),
    YOGA_FLOW(Tr("Jóga na uvolnění", "Relaxing yoga"), WorkoutKind.YOGA),
    PILATES_CORE(Tr("Pilates na střed těla", "Pilates for the core"), WorkoutKind.PILATES),
    MOBILITY_SHORT(Tr("Mobilita 10 min", "Mobility 10 min"), WorkoutKind.MOBILITY),
    ;

    val workoutName: String get() = workoutNameText()

    /** Cíl intervalů, nebo [TargetSpec.None], když prahová hodnota není známá nebo předvolba cíl nemá. */
    fun target(t: AthleteThresholds): TargetSpec = when (this) {
        THRESHOLD_RUN -> pace(t, THRESHOLD_SPEED)
        VO2MAX_RUN -> pace(t, VO2MAX_SPEED)
        TEMPO_RUN -> pace(t, TEMPO_SPEED)
        // Hrubý odhad vychází z obvyklých běhů, a ty už většinou volné jsou.
        EASY_RUN -> pace(t, if (t.pace?.rough == true) EASY_OF_USUAL_SPEED else EASY_SPEED)
        SWEETSPOT_RIDE -> t.ftp?.let {
            TargetSpec.Power((it.amount * SWEETSPOT_POWER.start).roundToInt(), (it.amount * SWEETSPOT_POWER.endInclusive).roundToInt())
        } ?: TargetSpec.None
        else -> TargetSpec.None
    }

    @Suppress("CyclomaticComplexMethod") // tabulka: jedna předvolba na řádek
    fun build(t: AthleteThresholds): WorkoutDraft {
        val target = target(t)
        val nodes = when (this) {
            THRESHOLD_RUN -> listOf(time(StepType.WARMUP, 600), intervals(4, DurationSpec.Distance(1000), 120, target), time(StepType.COOLDOWN, 600))
            VO2MAX_RUN -> listOf(time(StepType.WARMUP, 900), intervals(6, DurationSpec.Distance(400), 90, target), time(StepType.COOLDOWN, 600))
            TEMPO_RUN -> listOf(time(StepType.WARMUP, 600), time(StepType.WORK, 1200).copy(target = target), time(StepType.COOLDOWN, 600))
            SPRINT_RUN -> listOf(time(StepType.WARMUP, 900), intervals(6, DurationSpec.Time(20), 120, target), time(StepType.COOLDOWN, 600))
            EASY_RUN -> listOf(time(StepType.WARMUP, 300), time(StepType.WORK, 2100).copy(target = target), time(StepType.COOLDOWN, 300))
            SWEETSPOT_RIDE -> listOf(time(StepType.WARMUP, 600), intervals(3, DurationSpec.Time(600), 180, target), time(StepType.COOLDOWN, 600))
            SWIM_INTERVALS -> listOf(
                WorkoutNode.Step(StepType.WARMUP, DurationSpec.Distance(200)),
                WorkoutNode.Repeat(8, listOf(WorkoutNode.Step(StepType.WORK, DurationSpec.Distance(50)), time(StepType.REST, 20))),
                WorkoutNode.Step(StepType.COOLDOWN, DurationSpec.Distance(200)),
            )
            STRENGTH_FULL -> strength("SQUAT/GOBLET_SQUAT", "BENCH_PRESS/DUMBBELL_BENCH_PRESS", "ROW/DUMBBELL_ROW", "DEADLIFT/ROMANIAN_DEADLIFT", "SHOULDER_PRESS/OVERHEAD_DUMBBELL_PRESS", "PLANK/PLANK")
            STRENGTH_UPPER -> strength("BENCH_PRESS/BARBELL_BENCH_PRESS", "PULL_UP/LAT_PULLDOWN", "SHOULDER_PRESS/OVERHEAD_DUMBBELL_PRESS", "ROW/SEATED_CABLE_ROW", "CURL/STANDING_DUMBBELL_BICEPS_CURL", "TRICEPS_EXTENSION/TRICEPS_PRESSDOWN")
            STRENGTH_LEGS -> strength("SQUAT/BARBELL_BACK_SQUAT", "DEADLIFT/ROMANIAN_DEADLIFT", "LUNGE/DUMBBELL_LUNGE", "HIP_RAISE/BARBELL_HIP_THRUST_WITH_BENCH", "CALF_RAISE/STANDING_CALF_RAISE", "PLANK/SIDE_PLANK")
            STRENGTH_HOME -> strength("SQUAT/SQUAT", "PUSH_UP/PUSH_UP", "LUNGE/LUNGE", "HIP_RAISE/HIP_RAISE", "HYPEREXTENSION/SUPERMAN_FROM_FLOOR", "PLANK/PLANK", restS = 60)
            CARDIO_CIRCUIT -> circuit(4, 45, 15, 60, "CARDIO/JUMPING_JACKS", "SQUAT/SQUAT", "WARM_UP/WALKING_HIGH_KNEES", "PLANK/MOUNTAIN_CLIMBER", "CARDIO/JUMP_ROPE")
            HIIT_40_20 -> circuit(3, 40, 20, 60, "TOTAL_BODY/BURPEE", "PLYO/BODY_WEIGHT_JUMP_SQUAT", "PLANK/MOUNTAIN_CLIMBER", "PLYO/ALTERNATING_JUMP_LUNGE", "CARDIO/SQUAT_JACKS")
            HIIT_TABATA -> circuit(8, 20, 0, 10, "TOTAL_BODY/BURPEE")
            YOGA_FLOW -> poses(60, "POSE/CAT", "POSE/COW", "POSE/DOWNWARD_FACING_DOG", "POSE/WARRIOR_ONE", "POSE/WARRIOR_TWO", "POSE/TRIANGLE", "POSE/BABY_COBRA", "POSE/ONE_LEGGED_PIGEON", "POSE/CHILDS") + pose("POSE/CORPSE", 180)
            PILATES_CORE -> circuit(3, 40, 15, 45, "CORE/THE_HUNDRED", "MOVE/HALF_ROLL_UP", "HIP_RAISE/LEG_CIRCLES", "MOVE/SAW", "MOVE/SPINE_STRETCH_FORWARD")
            MOBILITY_SHORT -> poses(75, "WARM_UP/ARM_CIRCLES", "POSE/CAT", "MOVE/SPINAL_TWIST", "MOVE/PSOAS_LUNGE_STRETCH", "MOVE/HAMSTRING_STRETCH", "MOVE/PIRIFORMIS_STRETCH", "POSE/DOWNWARD_FACING_DOG", "POSE/CHILDS")
        }
        return nodes.fold(WorkoutDraft.empty(kind).rename(workoutName)) { draft, node -> draft.add(node) }
    }

    companion object {
        /** Rozcvičení a závěr u cvičení. */
        private const val EASY_S = 300
        private val THRESHOLD_SPEED = 0.98..1.03
        private val TEMPO_SPEED = 0.95..1.0
        private val VO2MAX_SPEED = 1.06..1.12
        /** Volný běh pod prahem; rozmezí jsme zvolili sami. */
        private val EASY_SPEED = 0.77..0.87
        private val EASY_OF_USUAL_SPEED = 0.88..1.0
        private val SWEETSPOT_POWER = 0.88..0.94

        /**
         * Rozpracovaný trénink po změně prahových hodnot: nedotčená předvolba dostane nové cíle, cokoli, co uživatel
         * upravil, zůstane beze změny.
         */
        fun retarget(draft: WorkoutDraft, from: AthleteThresholds, to: AthleteThresholds): WorkoutDraft {
            val untouched = entries.firstOrNull { it.build(from).workout.copy(id = draft.workout.id) == draft.workout } ?: return draft
            return untouched.build(to)
        }

        private fun pace(t: AthleteThresholds, speed: ClosedFloatingPointRange<Double>): TargetSpec = t.pace?.let {
            TargetSpec.Pace((it.amount / speed.endInclusive).roundToInt(), (it.amount / speed.start).roundToInt())
        } ?: TargetSpec.None

        /** Rozcvičení a tři série od každého cviku; výdrže jsou na čas. Váhu si každý doplní sám. */
        private fun strength(vararg keys: String, restS: Int = 90): List<WorkoutNode> =
            listOf(time(StepType.WARMUP, EASY_S)) + keys.map { ExerciseForm.new(entry(it)).copy(sets = "3", rest = "$restS").build() }

        /** Kola cviků na čas: [betweenS] mezi cviky, [restS] mezi koly. */
        private fun circuit(rounds: Int, workS: Int, betweenS: Int, restS: Int, vararg keys: String): List<WorkoutNode> {
            val steps = keys.flatMapIndexed { i, key ->
                val pause = if (i == keys.lastIndex) restS else betweenS
                listOfNotNull(pose(key, workS), if (pause > 0) time(StepType.REST, pause) else null)
            }
            return listOf(time(StepType.WARMUP, EASY_S), WorkoutNode.Repeat(rounds, steps), time(StepType.COOLDOWN, EASY_S))
        }

        private fun poses(seconds: Int, vararg keys: String): List<WorkoutNode> = keys.map { pose(it, seconds) }
        private fun pose(key: String, seconds: Int) = ExerciseForm.new(entry(key)).copy(timed = true, amount = "$seconds").step()

        private fun entry(key: String) = ExerciseCatalog.entries.first { it.key == key }

        private fun time(type: StepType, seconds: Int) = WorkoutNode.Step(type, DurationSpec.Time(seconds))

        private fun intervals(count: Int, work: DurationSpec, restS: Int, target: TargetSpec) =
            WorkoutNode.Repeat(count, listOf(WorkoutNode.Step(StepType.WORK, work, target), time(StepType.RECOVERY, restS)))
    }
}

/** Tempo zapsané jako „4:35“; samotné číslo jsou sekundy na kilometr. */
object PaceInput {
    val PACE_RANGE = 120..900
    val FTP_RANGE = 40..600
    private val CLOCK = Regex("""(\d{1,2}):([0-5]\d)""")
    private const val SEC_PER_MIN = 60

    fun parse(text: String): Int? {
        val t = text.trim()
        CLOCK.matchEntire(t)?.let { return it.groupValues[1].toInt() * SEC_PER_MIN + it.groupValues[2].toInt() }
        return t.toIntOrNull()
    }

    fun format(secPerKm: Int): String = "%d:%02d".format(secPerKm / SEC_PER_MIN, secPerKm % SEC_PER_MIN)

    fun allowed(c: Char): Boolean = c.isDigit() || c == ':'
}
