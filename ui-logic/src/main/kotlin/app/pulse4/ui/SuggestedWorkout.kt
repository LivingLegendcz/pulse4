package app.pulse4.ui

import app.pulse4.analytics.DailyTraining
import app.pulse4.analytics.TrainingLevel
import app.pulse4.domain.Sport
import app.pulse4.training.DurationSpec
import app.pulse4.training.StepType
import app.pulse4.training.TargetSpec
import app.pulse4.training.Workout
import app.pulse4.training.WorkoutKind
import app.pulse4.training.WorkoutNode

/** Návrh z karty „Dnešní trénink“ jako rozepsaný trénink: do editoru v Trénincích, nebo rovnou do hodinek. */
object SuggestedWorkout {
    private const val EDGE_S = 300
    private const val S_PER_MIN = 60
    private const val REGULAR_SETS = 2
    private const val M_PER_KM = 1000.0

    /** Tempo pro výpočet vzdálenosti, když prahové tempo neznáme. */
    private const val USUAL_THRESHOLD_S = 360
    private const val EASY_SHARE = 1.25

    /** Kolik minut volně má běh v tempu před svižnou částí a po ní dohromady ([WorkoutPreset.TEMPO_RUN]). */
    private const val TEMPO_EASY_MIN = 20
    private val TEMPO_MIN = listOf(20, 15)

    /**
     * Minuty svižné části běhu v tempu, když na něj dnes je; `null` jindy. Celý běh se musí vejít do meze pro nejdelší
     * běh ([DailyTraining.Result.Advice.maxRunM]), jinak by návrh porušil vlastní pravidlo.
     */
    fun tempoMinutes(advice: DailyTraining.Result.Advice, t: AthleteThresholds): Int? {
        val max = advice.maxRunM?.takeIf { !advice.doneToday && advice.level == TrainingLevel.HARD && advice.sport == Sport.RUNNING } ?: return null
        return TEMPO_MIN.firstOrNull { tempoDistanceM(it, t) <= max }
    }

    /** Celý běh v tempu: délka i s rozklusáním a odhad vzdálenosti (bez prahového tempa jen pro kontrolu meze). */
    fun tempoTotalMinutes(minutes: Int): Int = minutes + TEMPO_EASY_MIN

    fun tempoDistanceM(minutes: Int, t: AthleteThresholds): Double =
        (minutes + TEMPO_EASY_MIN / EASY_SHARE) * S_PER_MIN / (t.pace?.amount ?: USUAL_THRESHOLD_S) * M_PER_KM

    /**
     * `null`, když není co připravit: volno, hotovo, trénink už v plánu, nebo sport, pro který hotový trénink není
     * (běh, kolo a posilování ho mají).
     */
    fun of(advice: DailyTraining.Result.Advice, easyName: String, t: AthleteThresholds): WorkoutDraft? {
        val minutes = advice.minutes
        return when {
            advice.doneToday || advice.planned != null -> null
            advice.sport == Sport.STRENGTH -> strength(advice.level, t)
            advice.sport !in listOf(Sport.RUNNING, Sport.CYCLING) -> null
            advice.level == TrainingLevel.HARD && advice.sport == Sport.CYCLING -> WorkoutPreset.SWEETSPOT_RIDE.build(t)
            advice.level == TrainingLevel.HARD -> tempoMinutes(advice, t)?.let { tempo(it, t) }
            minutes == null -> null
            else -> listOf(StepType.WARMUP to EDGE_S, StepType.WORK to minutes * S_PER_MIN - 2 * EDGE_S, StepType.COOLDOWN to EDGE_S)
                .fold(WorkoutDraft.empty(if (advice.sport == Sport.CYCLING) WorkoutKind.RIDE else WorkoutKind.RUN).rename(easyName)) { d, (type, s) ->
                    d.add(WorkoutNode.Step(type, DurationSpec.Time(s), if (type == StepType.WORK) easyTarget(advice) else TargetSpec.None))
                }
        }
    }

    /** Celé tělo: v náročnější den tři série od cviku, v běžný dvě. Lehčí den posilování nenabízí. */
    private fun strength(level: TrainingLevel, t: AthleteThresholds): WorkoutDraft? {
        val full = WorkoutPreset.STRENGTH_FULL.build(t)
        return when (level) {
            TrainingLevel.HARD -> full
            TrainingLevel.REGULAR ->
                WorkoutDraft(full.workout.copy(nodes = full.workout.nodes.map { if (it is WorkoutNode.Repeat) it.copy(count = REGULAR_SETS) else it }))
            else -> null
        }
    }

    /** Stejné rozmezí, jaké ukazuje karta: tempo u běhu, jinak tep; bez vlastních dat trénink cíl nemá. */
    private fun easyTarget(advice: DailyTraining.Result.Advice): TargetSpec {
        val g = advice.guide
        val (fast, slow) = g?.paceFast to g?.paceSlow
        val (low, high) = g?.hrLow to g?.hrHigh
        return when {
            fast != null && slow != null && fast < slow -> TargetSpec.Pace(fast, slow)
            low != null && high != null && low < high -> TargetSpec.HeartRate(low, high)
            else -> TargetSpec.None
        }
    }

    private fun tempo(minutes: Int, t: AthleteThresholds): WorkoutDraft {
        val full = WorkoutPreset.TEMPO_RUN.build(t)
        if (minutes == TEMPO_MIN.first()) return full
        val nodes = full.workout.nodes.map { n ->
            if (n is WorkoutNode.Step && n.stepType == StepType.WORK) n.copy(duration = DurationSpec.Time(minutes * S_PER_MIN)) else n
        }
        return WorkoutDraft(full.workout.copy(name = full.workout.name.replace("${TEMPO_MIN.first()}", "$minutes"), nodes = nodes))
    }

    /**
     * Je trénink z plánu náročný? Intervaly, posilování s víc než dvěma sériemi, nebo svižný úsek s cílem běhu v tempu;
     * volný běh se zadaným tempem, jóga, pilates a mobilita ne.
     */
    fun isDemanding(w: Workout): Boolean = when (w.kind) {
        WorkoutKind.YOGA, WorkoutKind.PILATES, WorkoutKind.MOBILITY -> false
        WorkoutKind.STRENGTH -> w.nodes.any { it is WorkoutNode.Repeat && it.count > REGULAR_SETS }
        else -> w.nodes.any { it is WorkoutNode.Repeat } || isTempo(w)
    }

    private fun isTempo(w: Workout): Boolean = TEMPO_MIN.any { w.name == WorkoutPreset.TEMPO_RUN.workoutName.replace("${TEMPO_MIN.first()}", "$it") }
}
