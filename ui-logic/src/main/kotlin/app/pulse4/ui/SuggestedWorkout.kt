package app.pulse4.ui

import app.pulse4.analytics.DailyTraining
import app.pulse4.analytics.TrainingLevel
import app.pulse4.domain.Sport
import app.pulse4.training.DurationSpec
import app.pulse4.training.StepType
import app.pulse4.training.WorkoutNode

/** Návrh z karty „Dnešní trénink“ jako rozepsaný trénink pro editor v Trénincích. */
object SuggestedWorkout {
    private const val EDGE_S = 300
    private const val S_PER_MIN = 60
    /** Prahové intervaly s rozcvičením a závěrem měří kolem 8 km; komu to překročí mez pro běh, tomu se nenabídnou. */
    private const val INTERVAL_RUN_M = 8000.0

    /** `null`, když editor sport neumí (umí běh a kolo) nebo není co připravit: volno, hotovo, trénink už v plánu. */
    fun of(advice: DailyTraining.Result.Advice, easyName: String): WorkoutDraft? {
        val minutes = advice.minutes
        val fits = advice.maxRunM?.let { it >= INTERVAL_RUN_M } ?: false
        return when {
            advice.doneToday || advice.planned != null || advice.sport !in listOf(Sport.RUNNING, Sport.CYCLING) -> null
            advice.level == TrainingLevel.HARD && advice.sport == Sport.CYCLING -> WorkoutPreset.SWEETSPOT_RIDE.build(AthleteThresholds.NONE)
            advice.level == TrainingLevel.HARD && fits -> WorkoutPreset.THRESHOLD_RUN.build(AthleteThresholds.NONE)
            minutes == null -> null
            else -> listOf(StepType.WARMUP to EDGE_S, StepType.WORK to minutes * S_PER_MIN - 2 * EDGE_S, StepType.COOLDOWN to EDGE_S)
                .fold(WorkoutDraft.empty(advice.sport).rename(easyName)) { d, (type, s) -> d.add(WorkoutNode.Step(type, DurationSpec.Time(s))) }
        }
    }
}
