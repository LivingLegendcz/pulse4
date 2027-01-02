@file:Suppress("FunctionNaming") // Composable funkce se píší s velkým písmenem

package app.pulse4.android.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Flag
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.pulse4.android.R
import app.pulse4.android.data.ContactRow
import app.pulse4.android.data.ReceivedRow
import app.pulse4.android.di.CircleGoalService
import app.pulse4.android.di.ServiceLocator
import app.pulse4.domain.MetricType
import app.pulse4.sharing.Group
import app.pulse4.sync.CircleGoalMetric
import app.pulse4.sync.CircleGoalPeriod
import app.pulse4.sync.CircleGoalSport
import app.pulse4.ui.CircleGoalProgress
import app.pulse4.ui.CircleGoalText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val Sky = Color(0xFF38BDF8)
private val Done = Color(0xFF10B981)
private val Amber = Color(0xFFF59E0B)
private val CardBackground = Color(0xFF14161F)
private val DialogBackground = Color(0xFF0A101B)
private val BodyText = Color(0xFFE2E8F0)
private val Muted = Color(0xFF94A3B8)
private val Track = Color(0xFF263041)
private const val SHORT_ID_CHARS = 8
private const val WATCHED_ACTIVITIES = 60

/** Změny starších kroků si karta přečte při dalším otevření. */
private const val WATCHED_STEP_DAYS = 1L

/** Co přišlo od ostatních a může se do cíle počítat. */
internal data class ReceivedForGoal(val activities: List<ReceivedRow>, val days: List<ReceivedRow>)

/** Stav cíle; přepočítá se při změně cíle, členů, sdílení, vlastních i přijatých aktivit a kroků a o půlnoci. */
@Composable
private fun rememberGoalProgress(sl: ServiceLocator, group: Group, meId: String, received: ReceivedForGoal): CircleGoalProgress? {
    val stored by remember(sl) { sl.db.settings().observe(listOf(CircleGoalService.KEY)) }.collectAsStateWithLifecycle(emptyList())
    val grants by remember(sl) { sl.db.grants().all() }.collectAsStateWithLifecycle(emptyList())
    val own by remember(sl) { sl.db.activities().recentSummaries(WATCHED_ACTIVITIES) }.collectAsStateWithLifecycle(emptyList())
    val today by rememberToday(sl)
    val ownSteps by remember(sl, today) {
        sl.db.observations().series(MetricType.STEPS.name, today.minusDays(WATCHED_STEP_DAYS).toString(), today.toString())
    }.collectAsStateWithLifecycle(emptyList())
    val progress by io(listOf(stored, grants, own, ownSteps, today, group, meId, received)) {
        sl.circleGoals.progress(meId, group, received.activities + received.days, today)
    }
    return progress
}

/** Společný cíl v detailu kruhu: karta s průběhem; správci bez cíle nabídka ho nastavit, mimo záložku členů ([full]) jen jako odkaz. */
@Composable
internal fun CircleGoalSection(sl: ServiceLocator, group: Group, meId: String, contacts: List<ContactRow>, received: ReceivedForGoal, full: Boolean) {
    val progress = rememberGoalProgress(sl, group, meId, received)
    val canManage by io(group to meId) { sl.circleGoals.canManage(meId, group) }
    var detail by rememberSaveable(group.id) { mutableStateOf(false) }
    var editing by rememberSaveable(group.id) { mutableStateOf(false) }
    if (progress != null) {
        GoalCard(progress) { detail = true }
        if (detail) {
            GoalDetailDialog(
                sl, progress, meId, contacts, canManage = canManage == true,
                onChange = { detail = false; editing = true }, onDismiss = { detail = false },
            )
        }
    } else if (canManage == true) {
        if (full) SetGoalCard { editing = true } else CircleLink(Icons.Outlined.Flag, stringResource(R.string.goal_set), Sky) { editing = true }
    }
    if (editing) GoalEditorDialog(sl, group.id, progress?.goal, group.activeMembers.size) { editing = false }
}

/** Řádek pod kartou kruhu v seznamu; bez cíle se neukáže nic. */
@Composable
internal fun CircleGoalLine(sl: ServiceLocator, group: Group, meId: String, received: ReceivedForGoal) {
    val progress = rememberGoalProgress(sl, group, meId, received) ?: return
    Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            stringResource(R.string.goal_title) + ": " + summary(progress),
            style = MaterialTheme.typography.bodySmall, color = BodyText, maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
        Bar(progress.fraction, if (progress.reached) Done else Sky, height = 4)
    }
}

@Composable
private fun GoalCard(progress: CircleGoalProgress, onClick: () -> Unit) {
    val accent = if (progress.reached) Done else Sky
    Card(
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(1.dp, accent.copy(alpha = 0.5f)),
        colors = CardDefaults.cardColors(containerColor = CardBackground),
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp).clickable(role = Role.Button, onClick = onClick),
    ) {
        Column(Modifier.cardArtwork(CardArt.Goal).padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(stringResource(R.string.goal_title), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.ExtraBold, color = Color.White)
                Text(
                    if (progress.reached) stringResource(R.string.goal_reached) else timeLeft(progress),
                    style = MaterialTheme.typography.bodySmall, color = if (progress.reached) Done else Muted,
                )
            }
            Text(summary(progress), style = MaterialTheme.typography.bodyMedium, color = BodyText)
            Bar(progress.fraction, accent, height = 8)
        }
    }
}

@Composable
private fun SetGoalCard(onClick: () -> Unit) {
    Card(
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(1.dp, Sky.copy(alpha = 0.35f)),
        colors = CardDefaults.cardColors(containerColor = CardBackground),
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp).clickable(role = Role.Button, onClick = onClick),
    ) {
        Column(Modifier.cardArtwork(CardArt.Goal).padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(stringResource(R.string.goal_set), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, color = Sky)
            Text(stringResource(R.string.goal_set_hint), style = MaterialTheme.typography.bodySmall, color = Muted)
        }
    }
}

@Composable
private fun GoalDetailDialog(
    sl: ServiceLocator,
    progress: CircleGoalProgress,
    meId: String,
    contacts: List<ContactRow>,
    canManage: Boolean,
    onChange: () -> Unit,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val confirm = rememberConfirmAction()
    var failed by remember { mutableStateOf(false) }
    val steps = progress.goal.metric == CircleGoalMetric.STEPS
    val endTitle = stringResource(R.string.goal_end_title)
    val endText = stringResource(R.string.goal_end_text)
    val endLabel = stringResource(R.string.goal_end)
    val end = {
        scope.launch {
            val result = withContext(Dispatchers.IO) { sl.circleGoals.end(progress.goal.circleId) }
            if (result.isSuccess) onDismiss() else failed = true
        }
        Unit
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = DialogBackground,
        titleContentColor = Color.White,
        textContentColor = BodyText,
        title = { Text(stringResource(R.string.goal_title), fontWeight = FontWeight.ExtraBold) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(summary(progress), style = MaterialTheme.typography.bodyLarge, color = Color.White)
                Bar(progress.fraction, if (progress.reached) Done else Sky, height = 8)
                Text(timeLeft(progress), style = MaterialTheme.typography.bodySmall, color = Muted)
                progress.members.forEach { member ->
                    val name = contacts.firstOrNull { it.identity == member.id }?.displayName ?: member.id.take(SHORT_ID_CHARS)
                    MemberRow(progress, member, isMe = member.id == meId, name = name)
                }
                if (progress.members.any { it.id == meId && it.state == CircleGoalProgress.State.NOT_SHARING }) {
                    Text(stringResource(if (steps) R.string.goal_not_sending_steps_hint else R.string.goal_not_sharing_hint), style = MaterialTheme.typography.bodySmall, color = Amber)
                }
                if (steps && progress.members.any { it.id != meId && it.state == CircleGoalProgress.State.NOT_SHARING }) {
                    Text(stringResource(R.string.goal_steps_missing), style = MaterialTheme.typography.bodySmall, color = Muted)
                }
                progress.previousTotal?.let {
                    val text = if (progress.goal.period == CircleGoalPeriod.WEEK) R.string.goal_previous_week else R.string.goal_previous_month
                    Text(stringResource(text, amount(progress.goal.metric, it)), style = MaterialTheme.typography.bodySmall, color = BodyText)
                }
                Text(stringResource(R.string.goal_privacy), style = MaterialTheme.typography.bodySmall, color = Muted)
                if (failed) Text(stringResource(R.string.goal_failed), style = MaterialTheme.typography.bodySmall, color = Amber)
                if (canManage) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(onClick = onChange) { Text(stringResource(R.string.goal_change), color = Sky) }
                        TextButton(onClick = { confirm.ask(endTitle, endText, endLabel, end) }) { Text(endLabel, color = Amber) }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.goal_close), color = Sky) } },
    )
    ConfirmActionHost(confirm)
}

@Composable
private fun MemberRow(progress: CircleGoalProgress, member: CircleGoalProgress.Member, isMe: Boolean, name: String) {
    val value = when (member.state) {
        CircleGoalProgress.State.COUNTED -> amount(progress.goal.metric, member.value)
        CircleGoalProgress.State.NOTHING_YET -> stringResource(R.string.goal_nothing_yet)
        CircleGoalProgress.State.NOT_SHARING -> stringResource(notSharing(progress.goal.metric, isMe))
    }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        ContentWithActions(
            Modifier.fillMaxWidth(),
            spacing = 12.dp,
            actions = { Text(value, style = MaterialTheme.typography.bodySmall, color = if (member.state == CircleGoalProgress.State.COUNTED) BodyText else Muted) },
        ) {
            Text(
                if (isMe) stringResource(R.string.goal_me) else name,
                style = MaterialTheme.typography.bodyMedium, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
        // Délka ukazuje příspěvek k cíli, takže se členové neporovnávají mezi sebou.
        if (member.state == CircleGoalProgress.State.COUNTED) Bar((member.value / progress.goal.target).coerceIn(0.0, 1.0).toFloat(), Sky, height = 4)
    }
}

private fun notSharing(metric: CircleGoalMetric, isMe: Boolean): Int = when {
    metric == CircleGoalMetric.STEPS -> if (isMe) R.string.goal_not_sending_steps_me else R.string.goal_not_sending_steps
    else -> if (isMe) R.string.goal_not_sharing_me else R.string.goal_not_sharing
}

/** „42,3 z 100 km tento týden, jen běh“ */
@Composable
private fun summary(progress: CircleGoalProgress): String {
    val goal = progress.goal
    val target = when (goal.metric) {
        CircleGoalMetric.COUNT -> pluralStringResource(R.plurals.goal_of_activities, goal.target.toInt(), goal.target.toInt())
        else -> amount(goal.metric, goal.target.toDouble())
    }
    val line = if (goal.period == CircleGoalPeriod.WEEK) R.string.goal_line_week else R.string.goal_line_month
    val only = when (goal.sport) {
        CircleGoalSport.ALL -> null
        CircleGoalSport.RUNNING -> R.string.goal_only_running
        CircleGoalSport.CYCLING -> R.string.goal_only_cycling
        CircleGoalSport.ON_FOOT -> R.string.goal_only_on_foot
        CircleGoalSport.SWIMMING -> R.string.goal_only_swimming
    }
    return stringResource(line, CircleGoalText.done(goal.metric, progress.total, fmt), target) + only?.let { ", " + stringResource(it) }.orEmpty()
}

@Composable
private fun amount(metric: CircleGoalMetric, value: Double): String =
    when (metric) {
        CircleGoalMetric.COUNT -> pluralStringResource(R.plurals.goal_activities, value.toInt(), value.toInt())
        CircleGoalMetric.STEPS -> pluralStringResource(R.plurals.goal_steps, value.toInt(), CircleGoalText.done(metric, value, fmt))
        else -> CircleGoalText.withUnit(metric, value, fmt)
    }

@Composable
private fun timeLeft(progress: CircleGoalProgress): String =
    if (progress.daysLeft <= 1) stringResource(R.string.goal_last_day) else pluralStringResource(R.plurals.goal_days_left, progress.daysLeft, progress.daysLeft)

@Composable
private fun Bar(fraction: Float, color: Color, height: Int) {
    val shape = RoundedCornerShape(percent = 50)
    Box(Modifier.fillMaxWidth().height(height.dp).background(Track, shape), contentAlignment = Alignment.CenterStart) {
        if (fraction > 0f) Box(Modifier.fillMaxWidth(fraction).fillMaxHeight().background(color, shape))
    }
}
