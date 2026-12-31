package app.pulse4.ui

import app.pulse4.analytics.RunStyle
import app.pulse4.analytics.TrainingOption
import app.pulse4.training.DurationSpec
import app.pulse4.training.StepType
import app.pulse4.training.WorkoutNode

/** Náročnější běh z karty „Dnešní trénink“: v tempu, intervaly nebo sprinty. */
object HarderRun {
    private const val S_PER_MIN = 60
    private const val M_PER_KM = 1000.0

    /** Tempo pro výpočet vzdálenosti, když prahové tempo neznáme. */
    private const val USUAL_THRESHOLD_S = 360
    private const val EASY_SHARE = 1.25

    /** Intervaly a sprinty se bez prahového tempa měří rozklusáním 6:00 na kilometr. */
    private val ASSUMED = AthleteThresholds(AthleteThresholds.Value((USUAL_THRESHOLD_S / EASY_SHARE).toInt(), null))

    /** Kolik minut volně má běh v tempu před svižnou částí a po ní dohromady ([WorkoutPreset.TEMPO_RUN]). */
    private const val TEMPO_EASY_MIN = 20
    internal val TEMPO_MIN = listOf(20, 15)

    /**
     * Podoby, které se i s rozklusáním vejdou do meze pro nejdelší běh ([TrainingOption.maxRunM]); jinak by návrh
     * porušil vlastní pravidlo. První je hlavní.
     */
    fun styles(o: TrainingOption, t: AthleteThresholds): List<RunStyle> {
        val max = o.maxRunM ?: return emptyList()
        return o.styles.filter { style ->
            if (style == RunStyle.TEMPO) tempoWithin(max, t) != null else (WorkoutEstimate.of(preset(style).build(t).workout, if (t.pace == null) ASSUMED else t).meters ?: 0) <= max
        }
    }

    /** Minuty svižné části, když je návrhem běh v tempu; `null` jindy. */
    fun tempoMinutes(o: TrainingOption, t: AthleteThresholds): Int? =
        if (styles(o, t).firstOrNull() == RunStyle.TEMPO) o.maxRunM?.let { tempoWithin(it, t) } else null

    private fun tempoWithin(max: Double, t: AthleteThresholds) = TEMPO_MIN.firstOrNull { tempoDistanceM(it, t) <= max }

    /** Celý běh v tempu: délka i s rozklusáním a odhad vzdálenosti (bez prahového tempa jen pro kontrolu meze). */
    fun tempoTotalMinutes(minutes: Int): Int = minutes + TEMPO_EASY_MIN

    fun tempoDistanceM(minutes: Int, t: AthleteThresholds): Double =
        (minutes + TEMPO_EASY_MIN / EASY_SHARE) * S_PER_MIN / (t.pace?.amount ?: USUAL_THRESHOLD_S) * M_PER_KM

    internal fun of(o: TrainingOption, t: AthleteThresholds): WorkoutDraft? =
        tempoMinutes(o, t)?.let { tempo(it, t) } ?: styles(o, t).firstOrNull()?.let { preset(it).build(t) }

    private fun preset(style: RunStyle) = when (style) {
        RunStyle.TEMPO -> WorkoutPreset.TEMPO_RUN
        RunStyle.INTERVALS -> WorkoutPreset.VO2MAX_RUN
        RunStyle.SPRINTS -> WorkoutPreset.SPRINT_RUN
    }

    private fun tempo(minutes: Int, t: AthleteThresholds): WorkoutDraft {
        val full = WorkoutPreset.TEMPO_RUN.build(t)
        if (minutes == TEMPO_MIN.first()) return full
        val nodes = full.workout.nodes.map { n ->
            if (n is WorkoutNode.Step && n.stepType == StepType.WORK) n.copy(duration = DurationSpec.Time(minutes * S_PER_MIN)) else n
        }
        return WorkoutDraft(full.workout.copy(name = full.workout.name.replace("${TEMPO_MIN.first()}", "$minutes"), nodes = nodes))
    }
}
