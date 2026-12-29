package app.pulse4.ui

import app.pulse4.analytics.ThresholdEstimate
import app.pulse4.domain.Sport
import app.pulse4.domain.Tr
import app.pulse4.training.DurationSpec
import app.pulse4.training.StepType
import app.pulse4.training.TargetSpec
import app.pulse4.training.WorkoutNode
import kotlin.math.roundToInt

/** Prahové hodnoty člověka, ze kterých se počítají cíle předvoleb. Bez hodnoty je předvolba bez cíle (podle pocitu). */
data class AthleteThresholds(val pace: Value? = null, val ftp: Value? = null) {
    /** [sessions] je počet záznamů u odhadu; `null` = hodnotu zadal uživatel. */
    data class Value(val amount: Int, val sessions: Int?) {
        val manual: Boolean get() = sessions == null
    }

    companion object {
        val NONE = AthleteThresholds()

        /** Ruční hodnota má přednost před odhadem. */
        fun of(manualPaceSPerKm: Int?, manualFtpW: Int?, sessions: List<ThresholdEstimate.Session>, nowMs: Long) = AthleteThresholds(
            pace = manualPaceSPerKm?.let { Value(it, null) }
                ?: ThresholdEstimate.thresholdPaceSPerKm(sessions, nowMs)?.let { Value(it.value.roundToInt(), it.sessions) },
            ftp = manualFtpW?.let { Value(it, null) }
                ?: ThresholdEstimate.ftpW(sessions, nowMs)?.let { Value(it.value.roundToInt(), it.sessions) },
        )
    }
}

/** Rychlé předvolby tréninků. Cíle intervalů jsou podíl prahové rychlosti nebo výkonu daného člověka. */
enum class WorkoutPreset(private val workoutNameText: Tr, val sport: Sport) {
    THRESHOLD_RUN(Tr("Prahové intervaly 4×1 km", "Threshold intervals 4×1 km"), Sport.RUNNING),
    VO2MAX_RUN(Tr("VO2max 6×400 m"), Sport.RUNNING),
    /** Souvislý běh těsně pod prahem; klasická podoba je 20 minut (Daniels). */
    TEMPO_RUN(Tr("Běh v tempu 20 min", "Tempo run 20 min"), Sport.RUNNING),
    EASY_RUN(Tr("Aerobní výklus Z2", "Aerobic easy run Z2"), Sport.RUNNING),
    SWEETSPOT_RIDE(Tr("Cyklistický Sweetspot 3×10m", "Cycling sweetspot 3×10m"), Sport.CYCLING),
    ;

    val workoutName: String get() = workoutNameText()

    /** Cíl intervalů, nebo [TargetSpec.None], když prahová hodnota není známá nebo předvolba cíl nemá. */
    fun target(t: AthleteThresholds): TargetSpec = when (this) {
        THRESHOLD_RUN -> pace(t, THRESHOLD_SPEED)
        VO2MAX_RUN -> pace(t, VO2MAX_SPEED)
        TEMPO_RUN -> pace(t, TEMPO_SPEED)
        EASY_RUN -> TargetSpec.None
        SWEETSPOT_RIDE -> t.ftp?.let {
            TargetSpec.Power((it.amount * SWEETSPOT_POWER.start).roundToInt(), (it.amount * SWEETSPOT_POWER.endInclusive).roundToInt())
        } ?: TargetSpec.None
    }

    fun build(t: AthleteThresholds): WorkoutDraft {
        val target = target(t)
        val nodes = when (this) {
            THRESHOLD_RUN -> listOf(time(StepType.WARMUP, 600), intervals(4, DurationSpec.Distance(1000), 120, target), time(StepType.COOLDOWN, 600))
            VO2MAX_RUN -> listOf(time(StepType.WARMUP, 900), intervals(6, DurationSpec.Distance(400), 90, target), time(StepType.COOLDOWN, 600))
            TEMPO_RUN -> listOf(time(StepType.WARMUP, 600), time(StepType.WORK, 1200).copy(target = target), time(StepType.COOLDOWN, 600))
            EASY_RUN -> listOf(time(StepType.WARMUP, 300), time(StepType.WORK, 2100), time(StepType.COOLDOWN, 300))
            SWEETSPOT_RIDE -> listOf(time(StepType.WARMUP, 600), intervals(3, DurationSpec.Time(600), 180, target), time(StepType.COOLDOWN, 600))
        }
        return nodes.fold(WorkoutDraft.empty(sport).rename(workoutName)) { draft, node -> draft.add(node) }
    }

    companion object {
        private val THRESHOLD_SPEED = 0.98..1.03
        private val TEMPO_SPEED = 0.95..1.0
        private val VO2MAX_SPEED = 1.06..1.12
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
