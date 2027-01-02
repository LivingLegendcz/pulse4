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
import app.pulse4.android.R
import app.pulse4.android.di.WatchWorkouts
import app.pulse4.coros.CorosWorkouts
import app.pulse4.domain.tr
import app.pulse4.training.ExportLevel
import app.pulse4.training.ExportRecord
import app.pulse4.training.ScheduledWorkout
import app.pulse4.training.TargetSpec
import app.pulse4.training.Workout
import app.pulse4.training.WorkoutKind
import app.pulse4.ui.AthleteThresholds
import app.pulse4.ui.TextFit
import app.pulse4.ui.WorkoutDraft
import app.pulse4.ui.WorkoutPreset
import java.time.LocalDate

/** Průběh a výsledek odeslání tréninku do hodinek. */
sealed interface WatchSend {
    /** Na který den trénink je; `workout` chybí jen u toho, který se ani neuložil do plánu. */
    val date: String
    val workout: ScheduledWorkout?

    /** Právě se posílá: rovnou do hodinek, do kalendáře Coros, nebo do účtu Garmin. */
    data class Running(override val workout: ScheduledWorkout, val toWatch: Boolean, val toCoros: Boolean = false) : WatchSend {
        override val date get() = workout.date
    }

    /** Povedlo se; kam se trénink dostal, říká záznam exportu. [accountProblem] = hodinky ho mají, účet Garmin ne. [corosNote] = co říct o kalendáři Coros. */
    data class Done(override val workout: ScheduledWorkout, val accountProblem: String?, val corosNote: String? = null) : WatchSend {
        override val date get() = workout.date
    }

    /**
     * Nepovedlo se. [toWatch] = cesta rovnou do hodinek, [inAccount] = v účtu Garmin trénink přesto je,
     * [canUseAccount] = jde ho tam poslat a [ask] = na to se teď zeptat.
     */
    data class Failed(
        override val date: String,
        override val workout: ScheduledWorkout?,
        val reason: String,
        val toWatch: Boolean = true,
        val inAccount: Boolean = false,
        val canUseAccount: Boolean = false,
        val ask: Boolean = canUseAccount,
        /** Posílalo se jen do kalendáře Coros. */
        val toCoros: Boolean = false,
        val corosNote: String? = null,
    ) : WatchSend
}

/** Kudy jde trénink do hodinek poslat: přímo ([direct], telefon hodinky zná), přes připojený účet Garmin ([account]) a přes účet Coros ([coros]). */
internal class WatchLink(
    val account: Boolean,
    val direct: Boolean,
    val coros: Boolean = false,
    private val mobilityAs: WorkoutKind? = null,
    /** Uživatel u tréninku vybral aktivitu v hodinkách. */
    val onActivity: (Workout, WorkoutKind) -> Unit = { _, _ -> },
) {
    /** Nový trénink jde do aktivity, kam patří; mobilita tam, kam ji uživatel poslal naposledy, protože ji všechny hodinky nemají. */
    fun usual(w: Workout): Workout = if (w.kind == WorkoutKind.MOBILITY && w.watchAs == null && mobilityAs != null) w.inWatchAs(mobilityAs) else w

    val garmin get() = account || direct
    val any get() = garmin || coros

    /** Přímo se vejdou jen nejbližší dny, na později je potřeba kalendář v účtu. */
    fun reaches(day: LocalDate, today: LocalDate) =
        account && day >= today || direct && WatchWorkouts.fits(day, today) || coros && day in today..today.plusDays(CorosWorkouts.DAYS_AHEAD)

    /** Co se po klepnutí na šipku stane s tréninkem na [day]; [planned] = v plánu už je. */
    @Composable
    fun note(day: LocalDate, today: LocalDate, planned: Boolean): String =
        if (!garmin) corosNote(planned) else garminNote(day, today, planned) + if (coros) " " + tr("Přidá ho i do kalendáře Coros.", "It is added to the COROS calendar too.") else ""

    private fun corosNote(planned: Boolean) =
        (if (planned) tr("Přidá trénink do kalendáře Coros.", "Adds the workout to the COROS calendar.") else tr("Uloží trénink do plánu a přidá ho do kalendáře Coros.", "Saves the workout to the plan and adds it to the COROS calendar.")) +
            " " + COROS_NEXT

    @Composable
    private fun garminNote(day: LocalDate, today: LocalDate, planned: Boolean): String = when {
        !direct || !WatchWorkouts.fits(day, today) -> stringResource(if (planned) R.string.daily_send_planned_note else R.string.daily_send_note)
        else -> stringResource(if (planned) R.string.daily_direct_planned_note else R.string.daily_direct_note) + " " +
            stringResource(if (account) R.string.daily_direct_account else R.string.daily_direct_no_account)
    }

    /** Jedna věta nad naplánovanými tréninky, aby se neopakovala u každého. */
    @Composable
    fun planNote(): String = if (!garmin) tr("Šipka s hodinkami přidá trénink do kalendáře Coros.", "The watch arrow adds the workout to the COROS calendar.") + " " + COROS_NEXT else stringResource(if (!direct) R.string.note_plan_send_account else if (account) R.string.note_plan_send else R.string.note_plan_send_direct)
}

private val COROS_NEXT get() = tr("Do hodinek přijde, až je synchronizujete v aplikaci Coros.", "It reaches the watch when you sync it in the COROS app.")

/** Odeslání jednoho tréninku do hodinek a jak dopadlo. */
internal class WatchDelivery(
    val link: WatchLink,
    val busy: Boolean,
    val state: WatchSend?,
    /** Trénink z vlastního plánu (na kartě „Dnešní trénink“ ten dnešní) a záznam, jak daleko se dostal. */
    val planned: ScheduledWorkout?,
    val record: ExportRecord?,
    val onSend: (Workout) -> Unit,
    val onSendPlanned: (ScheduledWorkout) -> Unit,
    val onAccount: (ScheduledWorkout) -> Unit,
    val onActivity: (ScheduledWorkout, WorkoutKind) -> Unit,
) {
    val level get() = record?.level ?: ExportLevel.LOCAL_ONLY
    val inCoros get() = record?.corosDate != null && record.corosDate == planned?.date
    val sent get() = level >= ExportLevel.SCHEDULED || inCoros

    /** Co k výsledku v Garminu dodat o kalendáři Coros. */
    val aboutCoros get() = when (val s = state) { is WatchSend.Done -> s.corosNote; is WatchSend.Failed -> s.corosNote; else -> null }
        ?: tr("Je i v kalendáři Coros.", "It is in the COROS calendar too.").takeIf { inCoros }

    /** Neúspěch, který se týká tohoto tréninku. */
    val failed get() = (state as? WatchSend.Failed)?.takeIf { it.workout == null || planned == null || it.workout.id == planned.id }
}

/** Trénink neprošel přes Bluetooth: zeptá se, jestli ho poslat přes účet Garmin. */
@Suppress("FunctionNaming")
@Composable
internal fun AskForAccount(state: WatchSend?, onAccount: (ScheduledWorkout) -> Unit, onDecline: () -> Unit) {
    val failed = (state as? WatchSend.Failed)?.takeIf { it.ask } ?: return
    val workout = failed.workout ?: return
    AlertDialog(
        onDismissRequest = onDecline,
        title = { Text(stringResource(R.string.daily_ask_title), fontWeight = FontWeight.Bold) },
        text = { DialogText(failed.reason + "\n\n" + stringResource(R.string.daily_ask_text)) },
        confirmButton = { Button(onClick = { onAccount(workout) }) { Text(stringResource(R.string.daily_ask_yes)) } },
        dismissButton = { TextButton(onClick = onDecline) { Text(stringResource(R.string.daily_ask_no)) } },
    )
}

/** Jak odeslání dopadlo, barevně a s ikonou, aby se to neztratilo v textu karty; [brief] je jeden řádek pro sbalenou kartu. */
@Suppress("FunctionNaming")
@Composable
internal fun WatchResult(watch: WatchDelivery, brief: Boolean = false) {
    val failed = watch.failed
    val running = (watch.state as? WatchSend.Running)?.takeIf { watch.busy }
    when {
        running != null -> ResultBox(null, DAY_CALM, if (running.toCoros) tr("Posílám do kalendáře Coros…", "Sending to the COROS calendar…") else stringResource(if (running.toWatch) R.string.daily_sending else R.string.daily_sending_account), brief)
        failed != null -> ResultBox(
            Icons.Outlined.ErrorOutline, DAY_BELOW,
            if (failed.toCoros) tr("Trénink se do kalendáře Coros nedostal", "The workout did not reach the COROS calendar") else stringResource(if (failed.toWatch) R.string.daily_failed else R.string.daily_failed_account), brief,
            listOfNotNull(failed.reason, stringResource(R.string.daily_failed_in_account).takeIf { failed.inAccount }, watch.aboutCoros),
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
                watch.planned?.workout?.activityInWatch()?.let { tr("Najdete ho v jejich kalendáři tréninků a v aktivitě ${it.title}.", "You will find it in the workout calendar on the watch and in the ${it.title} activity.") }
                    ?: stringResource(R.string.daily_in_watch_where),
                (watch.state as? WatchSend.Done)?.accountProblem?.let { stringResource(R.string.daily_not_in_account, it) },
                watch.aboutCoros,
            ),
        )
        watch.level < ExportLevel.SCHEDULED && watch.inCoros -> ResultBox(
            Icons.Outlined.CloudDone, DAY_CALM, tr("Trénink je v kalendáři Coros", "The workout is in the COROS calendar"), brief,
            listOfNotNull(COROS_NEXT, (watch.state as? WatchSend.Done)?.corosNote),
        )
        watch.sent -> ResultBox(
            Icons.Outlined.CloudDone, DAY_BELOW, stringResource(R.string.daily_sent), brief, listOfNotNull(stringResource(R.string.daily_sent_next), watch.aboutCoros),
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

/** Odeslání tréninku z plánu, jinak návrhu; `null`, když není co nebo kam poslat. */
private fun sendAction(advice: DailyTraining.Result.Advice, draft: WorkoutDraft?, watch: WatchDelivery): (() -> Unit)? {
    val planned = watch.planned?.takeUnless { advice.doneToday }
    return when {
        !watch.link.any -> null
        planned != null -> ({ watch.onSendPlanned(planned) })
        else -> draft?.let { { watch.onSend(it.workout) } }
    }
}

/**
 * Šipka do hodinek: jediná podoba odeslání tréninku v celé aplikaci. Plná znamená, že se ještě neposlal, obrys že už
 * v hodinkách nebo v kalendáři Garminu je a klepnutí ho pošle znovu. Slovy ji popisuje čtečka obrazovky.
 */
@Suppress("FunctionNaming")
@Composable
internal fun SendToWatchButton(sent: Boolean, enabled: Boolean, onSend: () -> Unit) {
    val what = stringResource(if (sent) R.string.daily_send_again else R.string.daily_send)
    Button(
        enabled = enabled, onClick = onSend, modifier = Modifier.semantics { contentDescription = what }, contentPadding = PaddingValues(horizontal = 14.dp),
        colors = ButtonDefaults.buttonColors(containerColor = if (sent) Color.Transparent else MaterialTheme.colorScheme.primary, contentColor = if (sent) DAY_CALM else MaterialTheme.colorScheme.onPrimary),
        border = if (sent) BorderStroke(1.dp, DAY_CALM) else null,
    ) {
        Icon(Icons.AutoMirrored.Outlined.ArrowForward, contentDescription = null, Modifier.size(18.dp))
        Icon(Icons.Outlined.Watch, contentDescription = null, Modifier.size(24.dp))
    }
}

/** Kde je na odeslání víc místa: slovy, co šipka udělá, a ona sama vpravo jako všude jinde. */
@Suppress("FunctionNaming")
@Composable
internal fun SendToWatchRow(note: String, sent: Boolean, enabled: Boolean, onSend: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                stringResource(if (sent) R.string.daily_send_again else R.string.daily_send), Modifier.weight(1f),
                style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, color = Color.White,
            )
            SendToWatchButton(sent, enabled, onSend)
        }
        ButtonNote(note)
    }
}

/** Odeslání na sbalené kartě. Plán náročnější než dnešní návrh se odsud neposílá, nejdřív má být vidět proč. */
@Suppress("FunctionNaming")
@Composable
internal fun BriefSend(advice: DailyTraining.Result.Advice, draft: WorkoutDraft?, watch: WatchDelivery) {
    val send = sendAction(advice, draft, watch)?.takeUnless { advice.planTooHard } ?: return
    SendToWatchButton(watch.sent, !watch.busy, send)
}

/** Pod návrhem na sbalené kartě: jak odeslání dopadlo a předem jen to, že přepíše kalendář v hodinkách. */
@Suppress("FunctionNaming")
@Composable
internal fun BriefResult(watch: WatchDelivery, offered: Boolean) {
    WatchResult(watch, brief = true)
    if (offered && watch.link.direct && !watch.link.account && !watch.sent) ButtonNote(stringResource(R.string.daily_direct_no_account))
}

/** Co jde s návrhem udělat: poslat do hodinek, nebo si ho nejdřív otevřít a upravit. */
@Suppress("FunctionNaming")
@Composable
internal fun DailyTrainingActions(advice: DailyTraining.Result.Advice, draft: WorkoutDraft?, watch: WatchDelivery, onActivity: (WorkoutKind) -> Unit, onPrepare: (WorkoutDraft) -> Unit) {
    sendAction(advice, draft, watch)?.let { send ->
        WatchResult(watch)
        val planned = watch.planned?.takeUnless { advice.doneToday }
        (planned?.workout ?: draft?.workout)?.let { w ->
            WatchActivityRow(w, !watch.busy, inAccount = planned != null && watch.record?.garminWorkoutId != null) { k -> if (planned != null) watch.onActivity(planned, k) else onActivity(k) }
        }
        SendToWatchRow(LocalDate.now().let { watch.link.note(it, it, watch.planned != null) }, watch.sent, !watch.busy, send)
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
