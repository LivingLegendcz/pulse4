@file:Suppress("FunctionNaming") // Composable funkce se píší s velkým písmenem

package app.pulse4.android.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import app.pulse4.android.R
import app.pulse4.android.di.ServiceLocator
import app.pulse4.sync.CircleGoal
import app.pulse4.sync.CircleGoalMetric
import app.pulse4.sync.CircleGoalPeriod
import app.pulse4.sync.CircleGoalSport
import app.pulse4.ui.CircleGoalText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val Amber = Color(0xFFF59E0B)
private val DialogBackground = Color(0xFF0A101B)
private val BodyText = Color(0xFFE2E8F0)
private val Muted = Color(0xFF94A3B8)
private const val MAX_TARGET_CHARS = 11
private const val DAYS_IN_WEEK = 7
private const val DAYS_IN_MONTH = 30

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun <T> Choice(title: String, options: List<Pair<T, Int>>, selected: T, onSelect: (T) -> Unit) {
    Column {
        Text(title, style = MaterialTheme.typography.labelMedium, color = Muted)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            options.forEach { (value, label) ->
                FilterChip(selected = value == selected, onClick = { onSelect(value) }, label = { Text(stringResource(label)) })
            }
        }
    }
}

@Composable
internal fun GoalEditorDialog(sl: ServiceLocator, circleId: String, current: CircleGoal?, members: Int, onDismiss: () -> Unit) {
    var metric by rememberSaveable { mutableStateOf(current?.metric ?: CircleGoalMetric.DISTANCE) }
    var sport by rememberSaveable { mutableStateOf(current?.sport ?: CircleGoalSport.ALL) }
    var period by rememberSaveable { mutableStateOf(current?.period ?: CircleGoalPeriod.WEEK) }
    var text by rememberSaveable { mutableStateOf(current?.let { CircleGoalText.editable(it.metric, it.target, fmt) } ?: CircleGoalText.suggested(metric)) }
    var saving by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val target = CircleGoalText.target(metric, text, fmt.isImperial)
    val save = {
        if (target != null) {
            saving = true
            scope.launch {
                val result = withContext(Dispatchers.IO) { sl.circleGoals.set(circleId, metric, sport, period, target) }
                saving = false
                if (result.isSuccess) onDismiss() else failed = true
            }
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = DialogBackground,
        titleContentColor = Color.White,
        textContentColor = BodyText,
        title = { Text(stringResource(R.string.goal_title), fontWeight = FontWeight.ExtraBold) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Choice(stringResource(R.string.goal_what), METRICS, metric) {
                    if (it != metric) text = current?.takeIf { c -> c.metric == it }?.let { c -> CircleGoalText.editable(it, c.target, fmt) } ?: CircleGoalText.suggested(it)
                    metric = it
                    if (sport !in sportsFor(it)) sport = CircleGoalSport.ALL
                }
                TargetField(metric, text, target, period, members) { text = it }
                Choice(stringResource(R.string.goal_period), PERIODS, period) { period = it }
                if (metric.bySport) Choice(stringResource(R.string.goal_sport), SPORTS.filter { it.first in sportsFor(metric) }, sport) { sport = it }
                Text(
                    stringResource(if (metric == CircleGoalMetric.STEPS) R.string.goal_counts_steps else R.string.goal_counts_activities),
                    style = MaterialTheme.typography.bodySmall, color = Muted,
                )
                Text(stringResource(R.string.goal_repeats), style = MaterialTheme.typography.bodySmall, color = Muted)
                if (failed) Text(stringResource(R.string.goal_failed), style = MaterialTheme.typography.bodySmall, color = Amber)
            }
        },
        confirmButton = {
            TextButton(onClick = save, enabled = target != null && !saving) { Text(stringResource(R.string.goal_save), fontWeight = FontWeight.Bold) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.goal_cancel), color = Muted) } },
    )
}

@Composable
private fun TargetField(metric: CircleGoalMetric, text: String, target: Long?, period: CircleGoalPeriod, members: Int, onChange: (String) -> Unit) {
    val unit = when (metric) {
        CircleGoalMetric.DISTANCE -> fmt.distanceUnit()
        CircleGoalMetric.TIME -> stringResource(R.string.goal_target_hours)
        CircleGoalMetric.COUNT -> stringResource(R.string.goal_target_count)
        CircleGoalMetric.ASCENT -> fmt.elevationUnit()
        CircleGoalMetric.STEPS -> stringResource(R.string.goal_target_steps)
    }
    val days = if (period == CircleGoalPeriod.WEEK) DAYS_IN_WEEK else DAYS_IN_MONTH
    val note = when {
        target == null -> stringResource(R.string.goal_target_invalid, CircleGoalText.limit(metric, metric.range.first, fmt), CircleGoalText.limit(metric, metric.range.last, fmt))
        metric == CircleGoalMetric.STEPS && members > 1 -> stringResource(R.string.goal_steps_per_day, fmt.grouped(CircleGoalText.stepsPerDay(target, days, members)), members)
        else -> null
    }
    OutlinedTextField(
        value = text,
        onValueChange = { onChange(it.take(MAX_TARGET_CHARS)) },
        label = { Text(stringResource(R.string.goal_target)) },
        suffix = { Text(unit) },
        isError = target == null,
        supportingText = note?.let { { Text(it) } },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
        modifier = Modifier.fillMaxWidth(),
    )
}

private val METRICS = listOf(
    CircleGoalMetric.DISTANCE to R.string.goal_metric_distance,
    CircleGoalMetric.STEPS to R.string.goal_metric_steps,
    CircleGoalMetric.ASCENT to R.string.goal_metric_ascent,
    CircleGoalMetric.TIME to R.string.goal_metric_time,
    CircleGoalMetric.COUNT to R.string.goal_metric_count,
)
private val PERIODS = listOf(CircleGoalPeriod.WEEK to R.string.goal_period_week, CircleGoalPeriod.MONTH to R.string.goal_period_month)
private val SPORTS = listOf(
    CircleGoalSport.ALL to R.string.goal_sport_all,
    CircleGoalSport.RUNNING to R.string.goal_sport_running,
    CircleGoalSport.CYCLING to R.string.goal_sport_cycling,
    CircleGoalSport.ON_FOOT to R.string.goal_sport_on_foot,
    CircleGoalSport.SWIMMING to R.string.goal_sport_swimming,
)

/** Převýšení plavání nemá, kroky se na sporty nedělí. */
private fun sportsFor(metric: CircleGoalMetric): Set<CircleGoalSport> = when {
    !metric.bySport -> setOf(CircleGoalSport.ALL)
    metric == CircleGoalMetric.ASCENT -> CircleGoalSport.entries.toSet() - CircleGoalSport.SWIMMING
    else -> CircleGoalSport.entries.toSet()
}
