package app.pulse4.android.ui

import android.content.res.Resources
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowForward
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.CloudDone
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Watch
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.pulse4.analytics.DailyTraining
import app.pulse4.analytics.RunStyle
import app.pulse4.analytics.TrainingOption
import app.pulse4.android.R
import app.pulse4.training.ExportLevel
import app.pulse4.training.ExportRecord
import app.pulse4.training.ScheduledWorkout
import app.pulse4.training.TargetSpec
import app.pulse4.training.Workout
import app.pulse4.ui.AthleteThresholds
import app.pulse4.ui.SuggestedWorkout
import app.pulse4.ui.TextFit
import app.pulse4.ui.WorkoutDraft
import app.pulse4.ui.WorkoutPreset

/** Průběh a výsledek odeslání tréninku z karty „Dnešní trénink“. */
sealed interface WatchSend {
    /** Právě se posílá: rovnou do hodinek, nebo do účtu Garmin. */
    data class Running(val toWatch: Boolean) : WatchSend

    /** Povedlo se; kam se trénink dostal, říká záznam exportu. [accountProblem] = hodinky ho mají, účet Garmin ne. */
    data class Done(val accountProblem: String?) : WatchSend

    /**
     * Nepovedlo se. [toWatch] = cesta rovnou do hodinek, [inAccount] = v účtu Garmin trénink přesto je,
     * [canUseAccount] = jde ho tam poslat a [ask] = na to se teď zeptat.
     */
    data class Failed(
        val workout: ScheduledWorkout?,
        val reason: String,
        val toWatch: Boolean = true,
        val inAccount: Boolean = false,
        val canUseAccount: Boolean = false,
        val ask: Boolean = canUseAccount,
    ) : WatchSend
}

/** Odeslání dnešního tréninku do hodinek: přímo ([direct], telefon hodinky zná) a přes připojený účet Garmin ([account]). */
internal class WatchDelivery(
    val account: Boolean,
    val direct: Boolean,
    val busy: Boolean,
    val state: WatchSend?,
    /** Dnešní trénink z vlastního plánu a záznam, jak daleko se dostal. */
    val planned: ScheduledWorkout?,
    val record: ExportRecord?,
    val onSend: (Workout) -> Unit,
    val onSendPlanned: (ScheduledWorkout) -> Unit,
    val onAccount: (ScheduledWorkout) -> Unit,
    val onDecline: () -> Unit,
) {
    val offered get() = account || direct
    val level get() = record?.level ?: ExportLevel.LOCAL_ONLY
    val sent get() = level >= ExportLevel.SCHEDULED

    /** Neúspěch, který se týká dnešního tréninku; včerejší už nikoho nezajímá. */
    val failed get() = (state as? WatchSend.Failed)?.takeIf { it.workout == null || planned == null || it.workout.date == planned.date }

    @Composable
    fun note(): String = when {
        !direct -> stringResource(if (planned == null) R.string.daily_send_note else R.string.daily_send_planned_note)
        else -> stringResource(if (planned == null) R.string.daily_direct_note else R.string.daily_direct_planned_note) + " " +
            stringResource(if (account) R.string.daily_direct_account else R.string.daily_direct_no_account)
    }
}

/** Trénink neprošel přes Bluetooth: zeptá se, jestli ho poslat přes účet Garmin. */
@Suppress("FunctionNaming")
@Composable
internal fun AskForAccount(watch: WatchDelivery) {
    val failed = watch.failed?.takeIf { it.ask } ?: return
    val workout = failed.workout ?: return
    AlertDialog(
        onDismissRequest = watch.onDecline,
        title = { Text(stringResource(R.string.daily_ask_title), fontWeight = FontWeight.Bold) },
        text = { DialogText(failed.reason + "\n\n" + stringResource(R.string.daily_ask_text)) },
        confirmButton = { Button(onClick = { watch.onAccount(workout) }) { Text(stringResource(R.string.daily_ask_yes)) } },
        dismissButton = { TextButton(onClick = watch.onDecline) { Text(stringResource(R.string.daily_ask_no)) } },
    )
}

/** Jak odeslání dopadlo, barevně a s ikonou, aby se to neztratilo v textu karty; [brief] je jeden řádek pro sbalenou kartu. */
@Suppress("FunctionNaming")
@Composable
internal fun WatchResult(watch: WatchDelivery, brief: Boolean = false) {
    val failed = watch.failed
    val running = (watch.state as? WatchSend.Running)?.takeIf { watch.busy }
    when {
        running != null -> ResultBox(null, DAY_CALM, stringResource(if (running.toWatch) R.string.daily_sending else R.string.daily_sending_account), brief)
        failed != null -> ResultBox(
            Icons.Outlined.ErrorOutline, DAY_BELOW, stringResource(if (failed.toWatch) R.string.daily_failed else R.string.daily_failed_account), brief,
            listOfNotNull(failed.reason, stringResource(R.string.daily_failed_in_account).takeIf { failed.inAccount }),
        ) {
            val workout = failed.workout
            if (failed.canUseAccount && workout != null) {
                OutlinedButton(enabled = !watch.busy, onClick = { watch.onAccount(workout) }) { Text(stringResource(R.string.daily_ask_yes), color = Color.White) }
            }
            if (failed.inAccount) OpenGarminConnect()
        }
        watch.level == ExportLevel.DEVICE_VERIFIED -> ResultBox(
            Icons.Outlined.CheckCircle, DAY_CALM, stringResource(R.string.daily_in_watch), brief,
            listOfNotNull(
                watch.record?.deliveredAtMs?.let { stringResource(R.string.daily_in_watch_at, fmt.hourMinute(it)) },
                stringResource(R.string.daily_in_watch_where),
                (watch.state as? WatchSend.Done)?.accountProblem?.let { stringResource(R.string.daily_not_in_account, it) },
            ),
        )
        watch.sent -> ResultBox(
            Icons.Outlined.CloudDone, DAY_BELOW, stringResource(R.string.daily_sent), brief, listOf(stringResource(R.string.daily_sent_next)),
        ) { OpenGarminConnect() }
    }
}

/** Bez ikony se točí kolečko: ještě se posílá. */
@Suppress("FunctionNaming", "LongParameterList")
@Composable
private fun ResultBox(
    icon: ImageVector?, color: Color, title: String, brief: Boolean, details: List<String> = emptyList(), actions: @Composable () -> Unit = {},
) {
    val frame = if (brief) Modifier.padding(top = 6.dp) else
        Modifier.padding(vertical = 8.dp).background(color.copy(alpha = 0.12f), BOX).border(1.dp, color.copy(alpha = 0.6f), BOX).padding(12.dp)
    Column(Modifier.fillMaxWidth().then(frame).semantics { liveRegion = LiveRegionMode.Polite }) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            val size = Modifier.size(if (brief) 18.dp else 24.dp)
            if (icon == null) CircularProgressIndicator(size, color, strokeWidth = 2.dp) else Icon(icon, contentDescription = null, size, tint = color)
            Text(title, style = if (brief) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = color)
        }
        if (!brief) {
            details.forEach { DayDetail(it) }
            actions()
        }
    }
}

private val BOX = RoundedCornerShape(14.dp)

/** Odeslání dnešního tréninku z plánu, jinak návrhu; `null`, když není co nebo kam poslat. */
private fun sendAction(advice: DailyTraining.Result.Advice, draft: WorkoutDraft?, watch: WatchDelivery): (() -> Unit)? {
    val planned = watch.planned?.takeUnless { advice.doneToday }
    return when {
        !watch.offered -> null
        planned != null -> ({ watch.onSendPlanned(planned) })
        else -> draft?.let { { watch.onSend(it.workout) } }
    }
}

@Suppress("FunctionNaming")
@Composable
private fun SendButton(watch: WatchDelivery, send: () -> Unit) {
    // Po úspěchu už tlačítko nemá přebíjet výsledek nad ním.
    if (watch.sent) OutlinedButton(enabled = !watch.busy, onClick = send) { Text(stringResource(R.string.daily_send_again)) }
    else Button(enabled = !watch.busy, onClick = send) { Text(stringResource(R.string.daily_send)) }
}

/**
 * Malé tlačítko se šipkou do hodinek vedle návrhu na sbalené kartě; popis má jen pro čtečku obrazovky. Plán náročnější než dnešní návrh se odsud neposílá, nejdřív má být
 * vidět proč.
 */
@Suppress("FunctionNaming")
@Composable
internal fun BriefSend(advice: DailyTraining.Result.Advice, option: TrainingOption, thresholds: AthleteThresholds, watch: WatchDelivery) {
    val send = sendAction(advice, SuggestedWorkout.of(advice, option, thresholds), watch)?.takeUnless { advice.planTooHard } ?: return
    val what = stringResource(if (watch.sent) R.string.daily_send_again else R.string.daily_send)
    val color = if (watch.sent) Color.Transparent else MaterialTheme.colorScheme.primary
    Button(
        enabled = !watch.busy, onClick = send, modifier = Modifier.semantics { contentDescription = what }, contentPadding = PaddingValues(horizontal = 14.dp),
        colors = ButtonDefaults.buttonColors(containerColor = color, contentColor = if (watch.sent) DAY_CALM else MaterialTheme.colorScheme.onPrimary),
        border = if (watch.sent) BorderStroke(1.dp, DAY_CALM) else null,
    ) {
        Icon(Icons.AutoMirrored.Outlined.ArrowForward, contentDescription = null, Modifier.size(18.dp))
        Icon(Icons.Outlined.Watch, contentDescription = null, Modifier.size(24.dp))
    }
}

/** Pod návrhem na sbalené kartě: jak odeslání dopadlo a předem jen to, že přepíše kalendář v hodinkách. */
@Suppress("FunctionNaming")
@Composable
internal fun BriefResult(watch: WatchDelivery, offered: Boolean) {
    WatchResult(watch, brief = true)
    if (offered && watch.direct && !watch.account && !watch.sent) ButtonNote(stringResource(R.string.daily_direct_no_account))
}

/** Co jde s návrhem udělat: poslat do hodinek, nebo si ho nejdřív upravit v editoru. */
@Suppress("FunctionNaming")
@Composable
internal fun DailyTrainingActions(advice: DailyTraining.Result.Advice, option: TrainingOption, thresholds: AthleteThresholds, watch: WatchDelivery, onPrepare: (WorkoutDraft) -> Unit) {
    val draft = SuggestedWorkout.of(advice, option, thresholds)
    sendAction(advice, draft, watch)?.let { send ->
        WatchResult(watch)
        WithNote(watch.note()) { SendButton(watch, send) }
    }
    if (draft != null) {
        WithNote(stringResource(R.string.daily_prepare_note)) {
            OutlinedButton(onClick = { onPrepare(draft) }) { Text(stringResource(R.string.daily_prepare)) }
        }
    }
}

private fun paceTarget(preset: WorkoutPreset, thresholds: AthleteThresholds) = preset.target(thresholds) as? TargetSpec.Pace

private fun from(p: TargetSpec.Pace) = fmt.pace(p.minSecPerKm.toDouble()).substringBefore(" ")
private fun to(p: TargetSpec.Pace) = TextFit.unbroken(fmt.pace(p.maxSecPerKm.toDouble()))

/** Z čeho se běh v tempu skládá, jednou větou. */
internal fun tempoText(res: Resources, minutes: Int, thresholds: AthleteThresholds): String {
    val target = paceTarget(WorkoutPreset.TEMPO_RUN, thresholds) ?: return res.getString(R.string.daily_tempo_feel, minutes)
    return res.getString(R.string.daily_tempo, minutes, from(target), to(target))
}

/** Čísla k běhu v tempu a odkud je cílové tempo. */
@Suppress("FunctionNaming")
@Composable
internal fun TempoDetails(minutes: Int, thresholds: AthleteThresholds) {
    val target = paceTarget(WorkoutPreset.TEMPO_RUN, thresholds) ?: return
    TempoFacts(minutes, thresholds, target)
    PaceSource(thresholds)
}

@Suppress("FunctionNaming")
@Composable
private fun PaceSource(thresholds: AthleteThresholds) =
    DayNote(
        stringResource(
            when {
                thresholds.pace?.manual == true -> R.string.daily_tempo_manual
                thresholds.pace?.rough == true -> R.string.daily_tempo_rough
                else -> R.string.daily_tempo_estimate
            },
        ),
    )

/** Intervaly a sprinty krok za krokem a na co si dát pozor. */
@Suppress("FunctionNaming")
@Composable
internal fun FastRunDetails(style: RunStyle, thresholds: AthleteThresholds) {
    val pace = paceTarget(WorkoutPreset.VO2MAX_RUN, thresholds)
    val fast = when {
        style == RunStyle.SPRINTS -> stringResource(R.string.daily_sprints_work)
        pace != null -> stringResource(R.string.daily_intervals_pace, from(pace), to(pace))
        else -> stringResource(R.string.daily_intervals_feel)
    }
    DayPoints(stringResource(R.string.daily_run_steps), listOf(stringResource(R.string.daily_run_warmup), fast, stringResource(R.string.daily_run_cooldown)))
    if (style == RunStyle.SPRINTS) DayNote(stringResource(R.string.daily_sprints_care)) else if (pace != null) PaceSource(thresholds)
}
