package app.pulse4.android.ui

import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import app.pulse4.analytics.DailyTraining
import app.pulse4.analytics.TrainingOption
import app.pulse4.android.R
import app.pulse4.training.ExportLevel
import app.pulse4.training.ScheduledWorkout
import app.pulse4.training.TargetSpec
import app.pulse4.training.Workout
import app.pulse4.ui.AthleteThresholds
import app.pulse4.ui.SuggestedWorkout
import app.pulse4.ui.TextFit
import app.pulse4.ui.WorkoutDraft
import app.pulse4.ui.WorkoutPreset

/** Odeslání dnešního tréninku do hodinek: přímo ([direct], telefon hodinky zná) a přes připojený účet Garmin ([account]). */
internal class WatchDelivery(
    val account: Boolean,
    val direct: Boolean,
    val busy: Boolean,
    val problem: String?,
    /** Dnešní trénink z vlastního plánu a jak daleko se dostal. */
    val planned: ScheduledWorkout?,
    val level: ExportLevel,
    val onSend: (Workout) -> Unit,
    val onSendPlanned: (ScheduledWorkout) -> Unit,
) {
    val offered get() = account || direct
    val sent get() = level >= ExportLevel.SCHEDULED

    @Composable
    fun note(): String = when {
        !direct -> stringResource(if (planned == null) R.string.daily_send_note else R.string.daily_send_planned_note)
        else -> stringResource(if (planned == null) R.string.daily_direct_note else R.string.daily_direct_planned_note) + " " +
            stringResource(if (account) R.string.daily_direct_account else R.string.daily_direct_no_account)
    }
}

/** Co jde s návrhem udělat: poslat do hodinek, nebo si ho nejdřív upravit v editoru. */
@Suppress("FunctionNaming")
@Composable
internal fun DailyTrainingActions(advice: DailyTraining.Result.Advice, option: TrainingOption, thresholds: AthleteThresholds, watch: WatchDelivery, onPrepare: (WorkoutDraft) -> Unit) {
    val draft = SuggestedWorkout.of(advice, option, thresholds)
    val planned = watch.planned?.takeUnless { advice.doneToday }
    if (watch.offered && (draft != null || planned != null)) {
        if (watch.level == ExportLevel.DEVICE_VERIFIED) {
            DayDetail(stringResource(R.string.daily_in_watch))
        } else if (watch.sent) {
            DayDetail(stringResource(R.string.daily_sent))
            OpenGarminConnect()
        }
        WithNote(watch.note()) {
            Button(enabled = !watch.busy, onClick = { if (planned != null) watch.onSendPlanned(planned) else draft?.let { watch.onSend(it.workout) } }) {
                Text(stringResource(if (watch.sent) R.string.daily_send_again else R.string.daily_send))
            }
        }
        watch.problem?.let { DayDetail(it) }
    }
    if (draft != null) {
        WithNote(stringResource(R.string.daily_prepare_note)) {
            OutlinedButton(onClick = { onPrepare(draft) }) { Text(stringResource(R.string.daily_prepare)) }
        }
    }
}

private fun tempoTarget(thresholds: AthleteThresholds) = WorkoutPreset.TEMPO_RUN.target(thresholds) as? TargetSpec.Pace

/** Z čeho se běh v tempu skládá, jednou větou. */
@Composable
internal fun tempoText(minutes: Int, thresholds: AthleteThresholds): String {
    val target = tempoTarget(thresholds) ?: return stringResource(R.string.daily_tempo_feel, minutes)
    val from = fmt.pace(target.minSecPerKm.toDouble()).substringBefore(" ")
    return stringResource(R.string.daily_tempo, minutes, from, TextFit.unbroken(fmt.pace(target.maxSecPerKm.toDouble())))
}

/** Čísla k běhu v tempu a odkud je cílové tempo. */
@Suppress("FunctionNaming")
@Composable
internal fun TempoDetails(minutes: Int, thresholds: AthleteThresholds) {
    val target = tempoTarget(thresholds) ?: return
    TempoFacts(minutes, thresholds, target)
    DayNote(stringResource(if (thresholds.pace?.manual == true) R.string.daily_tempo_manual else R.string.daily_tempo_estimate))
}
