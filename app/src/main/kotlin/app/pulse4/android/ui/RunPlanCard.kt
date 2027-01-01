@file:Suppress("FunctionNaming") // Composable funkce se píší s velkým písmenem

package app.pulse4.android.ui

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.RadioButtonUnchecked
import androidx.compose.material.icons.outlined.RemoveCircleOutline
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.pulse4.analytics.PlanWeek
import app.pulse4.analytics.PlannedRun
import app.pulse4.analytics.RaceEstimate
import app.pulse4.analytics.RunGoal
import app.pulse4.analytics.RunKind
import app.pulse4.analytics.RunPlan
import app.pulse4.analytics.RunStyle
import app.pulse4.analytics.WeekPhase
import app.pulse4.android.R
import app.pulse4.ui.AthleteThresholds
import app.pulse4.ui.dates
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import java.time.temporal.TemporalAdjusters

private const val WEEK_DAYS = 7
private const val DEFAULT_WEEKS = 12L
private const val DEFAULT_RUNS = 3
private const val WEEKS_SHOWN = 4
private const val S_PER_MIN = 60
private const val S_PER_HOUR = 3600
private const val HALF_KM = 21
private const val MARATHON_KM = 42
private const val M_PER_KM = 1000

/** Delší čas už Riegelův odhad nepokrývá (platí do 230 minut). */
private const val LONGEST_ESTIMATE_S = 13_800

/** Karta „Běžecký plán“: cíl, běhy na tento týden a po rozbalení další týdny. Pravidla a jejich zdroje jsou v [RunPlan]. */
@Composable
internal fun RunPlanCard(day: TrainingDay, thresholds: AthleteThresholds, onGoal: (RunGoal?) -> Unit) {
    var editing by rememberSaveable { mutableStateOf(false) }
    var open by rememberSaveable { mutableStateOf(false) }
    val plan = day.plan
    DayCard(stringResource(R.string.run_plan_title), if (plan == null) DAY_QUIET else DAY_CALM, plan?.let { DayFold(open) { open = !open } }) {
        if (plan == null) {
            DayHeadline(stringResource(if (day.goal == null) R.string.run_plan_none else R.string.run_plan_over))
            DayDetail(stringResource(if (day.goal == null) R.string.run_plan_none_detail else R.string.run_plan_over_detail))
            Spacer(Modifier.height(4.dp))
            Button(onClick = { editing = true }) { Text(stringResource(if (day.goal == null) R.string.run_plan_set else R.string.run_plan_set_new)) }
            if (day.goal != null) DayLink(R.string.run_plan_remove) { onGoal(null) }
            return@DayCard
        }
        GoalSummary(plan, day.planner.today, thresholds)
        DaySection(stringResource(R.string.run_plan_this_week))
        phaseNote(plan.weeks.first().phase)?.let { DayNote(stringResource(it)) }
        plan.weeks.first().runs.forEach { RunRow(it, done = it in plan.done, day.planner.today) }
        if (plan.weeks.first().runs.isEmpty()) DayDetail(stringResource(R.string.run_plan_week_empty))
        if (!open) return@DayCard
        NextWeeks(plan.weeks.drop(1))
        DayPoints(stringResource(R.string.run_plan_how), RULES.map { stringResource(it) })
        Spacer(Modifier.height(8.dp))
        DayNote(stringResource(R.string.run_plan_sources))
        DayNote(stringResource(R.string.daily_how_not_medical))
        DayLink(R.string.run_plan_edit) { editing = true }
    }
    if (editing) RunGoalDialog(day, onGoal) { editing = false }
}

private val RULES = listOf(R.string.run_plan_rule_growth, R.string.run_plan_rule_lighter, R.string.run_plan_rule_missed, R.string.run_plan_rule_today)

@Composable
private fun GoalSummary(plan: RunPlan.Result, today: LocalDate, thresholds: AthleteThresholds) {
    val days = ChronoUnit.DAYS.between(today, plan.goal.date).toInt()
    DayHeadline("${raceName(plan.goal.distanceM)} · ${fmt.date(plan.goal.date)}")
    DayDetail(
        when {
            days == 0 -> stringResource(R.string.run_plan_today)
            days < 2 * WEEK_DAYS -> pluralStringResource(R.plurals.run_plan_days_left, days, days)
            else -> (days / WEEK_DAYS).let { pluralStringResource(R.plurals.run_plan_weeks_left, it, it) }
        }
    )
    val seconds = thresholds.pace?.let { RaceEstimate.timeS(plan.goal.distanceM.toDouble(), it.amount.toDouble()) }
    if (seconds != null && seconds <= LONGEST_ESTIMATE_S) DayDetail(stringResource(R.string.run_plan_estimate, hoursMinutes(seconds)))
    TimeWarning(plan)
}

private fun hoursMinutes(s: Double): String = if (s < S_PER_HOUR) "${Math.round(s / S_PER_MIN)} min" else fmt.sleep(s)

/** Málo času na bezpečnou přípravu, a od kdy by ho bylo dost. */
@Composable
private fun TimeWarning(plan: RunPlan.Result) {
    if (plan.enoughTime) return
    val text = plan.earliest?.let { stringResource(R.string.run_plan_short_until, fmt.date(it)) } ?: stringResource(R.string.run_plan_short)
    Text(text, Modifier.padding(vertical = 4.dp), style = MaterialTheme.typography.bodyMedium, color = DAY_BELOW)
}

@Composable
private fun RunRow(run: PlannedRun, done: Boolean, today: LocalDate) {
    val missed = !done && run.date < today
    val (icon, color) = when {
        done -> Icons.Outlined.CheckCircle to DAY_CALM
        missed -> Icons.Outlined.RemoveCircleOutline to DAY_QUIET
        else -> Icons.Outlined.RadioButtonUnchecked to if (run.date == today) DAY_CALM else DAY_QUIET
    }
    val state = when { done -> R.string.run_plan_done; missed -> R.string.run_plan_missed; else -> R.string.run_plan_waiting }
    Row(Modifier.fillMaxWidth().padding(vertical = 5.dp), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
        Icon(icon, contentDescription = stringResource(state), Modifier.size(20.dp), tint = color)
        Column(Modifier.weight(1f)) {
            Text(runText(run), style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold, color = if (missed) DAY_QUIET else Color.White)
            val day = if (run.date == today) stringResource(R.string.daily_today).replaceFirstChar(Char::uppercaseChar) else run.date.format(dates("EEEE d. M.", "EEEE, MMM d")).replaceFirstChar(Char::uppercaseChar)
            Text(if (missed) "$day · ${stringResource(state)}" else day, style = MaterialTheme.typography.labelMedium, color = DAY_QUIET)
        }
    }
}

@Composable
private fun NextWeeks(weeks: List<PlanWeek>) {
    var all by rememberSaveable { mutableStateOf(false) }
    if (weeks.isEmpty()) return
    DaySection(stringResource(R.string.run_plan_next))
    (if (all) weeks else weeks.take(WEEKS_SHOWN)).forEach { week ->
        val dates = "${fmt.dayMonth(week.monday)} – ${fmt.dayMonth(week.monday.plusDays(WEEK_DAYS - 1L))}"
        DayRow(listOfNotNull(dates, phaseName(week.phase)?.let { stringResource(it) }).joinToString(" · "), weekText(week.runs))
    }
    if (!all && weeks.size > WEEKS_SHOWN) DayLink(R.string.run_plan_all) { all = true }
}

/** Stejné běhy v týdnu jen jednou: „2× volný běh 5 km, dlouhý běh 9 km“. */
@Composable
private fun weekText(runs: List<PlannedRun>): String = runs.groupBy { it.copy(date = runs.first().date) }.map { (run, same) ->
    val text = runText(run).replaceFirstChar(Char::lowercaseChar)
    if (same.size > 1) "${same.size}× $text" else text
}.joinToString(", ").replaceFirstChar(Char::uppercaseChar)

@StringRes
private fun phaseName(p: WeekPhase): Int? = when (p) {
    WeekPhase.BUILD -> null
    WeekPhase.LIGHT -> R.string.run_plan_phase_light
    WeekPhase.TAPER -> R.string.run_plan_phase_taper
    WeekPhase.RACE -> R.string.run_plan_phase_race
}

@StringRes
private fun phaseNote(p: WeekPhase): Int? = when (p) {
    WeekPhase.BUILD -> null
    WeekPhase.LIGHT -> R.string.run_plan_note_light
    WeekPhase.TAPER, WeekPhase.RACE -> R.string.run_plan_note_taper
}

@StringRes
internal fun runName(kind: RunKind): Int = when (kind) {
    RunKind.EASY -> R.string.run_plan_easy
    RunKind.LONG -> R.string.run_plan_long
    RunKind.FAST -> R.string.run_plan_fast
    RunKind.RACE -> R.string.run_plan_race
}

@StringRes
internal fun runHeadline(kind: RunKind): Int = when (kind) {
    RunKind.EASY -> R.string.run_plan_head_easy
    RunKind.LONG -> R.string.run_plan_head_long
    RunKind.FAST -> R.string.run_plan_head_fast
    RunKind.RACE -> R.string.run_plan_head_race
}

/** Běh z plánu jednou částí věty: „Dlouhý běh 12 km“, „Svižný běh: intervaly“. */
@Composable
internal fun runText(run: PlannedRun): String {
    val name = stringResource(runName(run.kind))
    val style = run.style ?: return "$name ${planDistance(run.meters ?: 0)}"
    return "$name: ${stringResource(if (style == RunStyle.INTERVALS) R.string.run_plan_intervals else R.string.run_plan_tempo)}"
}

internal fun planDistance(meters: Int): String = fmt.convertDistanceKm(meters.toDouble()).let { "${fmt.number(it, if (it % 1.0 == 0.0) 0 else 1)} ${fmt.distanceUnit()}" }

@Composable
private fun raceName(meters: Int): String = when (meters / M_PER_KM) {
    HALF_KM -> stringResource(R.string.run_plan_half)
    MARATHON_KM -> stringResource(R.string.run_plan_marathon)
    else -> "${meters / M_PER_KM} km"
}

/** Zadání cíle: trať, datum a kolikrát týdně; plán se hned přepočítá a řekne, jestli je na přípravu dost času. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RunGoalDialog(day: TrainingDay, onGoal: (RunGoal?) -> Unit, onDismiss: () -> Unit) {
    val today = day.planner.today
    val current = day.goal?.takeIf { day.plan != null }
    val distances = RunPlan.distances(day.planner.adult)
    var distance by rememberSaveable { mutableIntStateOf(current?.distanceM?.takeIf { it in distances } ?: distances[1]) }
    var date by rememberSaveable { mutableStateOf(current?.date ?: today.plusWeeks(DEFAULT_WEEKS).with(TemporalAdjusters.nextOrSame(DayOfWeek.SUNDAY))) }
    var runs by rememberSaveable { mutableIntStateOf(current?.runsPerWeek ?: DEFAULT_RUNS) }
    val goal = RunGoal(distance, date, runs, current?.from ?: today)
    val allowed = date == current?.date || date in today.plusWeeks(RunPlan.MIN_WEEKS.toLong())..today.plusWeeks(RunPlan.MAX_WEEKS.toLong())
    val preview = remember(goal, day.planner) { if (allowed) day.planner.plan(goal) else null }
    val context = LocalContext.current
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = PlanCardColor,
        titleContentColor = Color.White,
        textContentColor = PlanText,
        title = { Text(stringResource(R.string.run_plan_goal), fontWeight = FontWeight.ExtraBold) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                DayNote(stringResource(R.string.run_plan_distance))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    distances.forEach { d -> FilterChip(d == distance, { distance = d }, { Text(raceName(d)) }) }
                }
                DayNote(stringResource(R.string.run_plan_date))
                OutlinedButton(onClick = { pickPlanDate(context, date) { date = it } }) { Text(date.format(dates("EEEE d. M. yyyy", "EEEE, MMM d, yyyy"))) }
                DayNote(stringResource(R.string.run_plan_runs))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    RunGoal.RUNS.forEach { n -> FilterChip(n == runs, { runs = n }, { Text("$n×") }) }
                }
                when {
                    preview == null -> Text(stringResource(R.string.run_plan_bad_date), style = MaterialTheme.typography.bodyMedium, color = DAY_BELOW)
                    preview.enoughTime -> DayDetail(stringResource(R.string.run_plan_preview, planDistance(preview.longestM)))
                    else -> TimeWarning(preview)
                }
                if (current != null) DayLink(R.string.run_plan_remove) { onGoal(null); onDismiss() }
            }
        },
        confirmButton = {
            TextButton(onClick = { onGoal(goal); onDismiss() }, enabled = preview != null) { Text(stringResource(R.string.run_plan_save), fontWeight = FontWeight.Bold) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.goal_cancel), color = PlanMuted) } },
    )
}
