package app.pulse4.android.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.pulse4.android.R
import app.pulse4.android.data.TemplateRow
import app.pulse4.android.di.OutgoingView
import app.pulse4.android.di.PlanCollaboration
import app.pulse4.android.di.SharedPlan
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.sync.Wire
import app.pulse4.training.OutgoingStatus
import app.pulse4.training.PlanOp
import app.pulse4.training.ScheduledWorkout
import app.pulse4.training.Workout
import app.pulse4.ui.PlanAgenda
import app.pulse4.ui.PlanChanges
import app.pulse4.ui.PlanRightActions
import java.time.LocalDate
import kotlinx.serialization.Serializable

/**
 * Změna čekající na odeslání: co se navrhuje a do kterého plánu, než autor připíše poznámku a návrh odešle.
 * Ukládá se jako text, aby rozepsaný návrh přežil otočení displeje i ukončení procesu; plán se podle vlastníka a ID
 * dohledá znovu, protože jeho kopie se mezitím mohla změnit nebo zmizet.
 */
@Serializable
private data class PendingProposal(val ownerId: String, val planId: String, val ops: List<PlanOp>) {
    fun encode(): String = Wire.json.encodeToString(serializer(), this)

    companion object {
        fun of(plan: SharedPlan, ops: List<PlanOp>) = PendingProposal(plan.ownerId, plan.plan.planId, ops)

        fun decode(raw: String?): PendingProposal? =
            raw?.let { runCatchingCancellable { Wire.json.decodeFromString(serializer(), it) }.getOrNull() }
    }
}

/**
 * Plány, které s námi sdílejí ostatní (H2-04): nadcházející tréninky a podle práva od vlastníka kopie do vlastního
 * plánu, návrh přesunu, smazání nebo nového tréninku z editoru. Návrh dostane vlastník; s právem „upravovat“
 * se změna z aktuální verze použije hned.
 */
@OptIn(ExperimentalLayoutApi::class)
@Suppress("FunctionNaming", "LongParameterList", "LongMethod")
@Composable
internal fun SharedPlansSection(
    plans: List<SharedPlan>,
    today: LocalDate,
    busy: Boolean,
    nameOf: (String) -> String,
    onNew: () -> Unit,
    onPropose: (SharedPlan, List<PlanOp>, String?) -> Unit,
    onCopy: (SharedPlan, ScheduledWorkout, LocalDate) -> Unit,
) {
    if (plans.isEmpty()) return
    var pendingRaw by rememberSaveable { mutableStateOf<String?>(null) }
    val pending = remember(pendingRaw) { PendingProposal.decode(pendingRaw) }
    Spacer(Modifier.height(16.dp))
    PlanSectionTitle(stringResource(R.string.plans_shared_title))
    plans.forEach { shared ->
        val right = shared.right
        val agenda = remember(shared.plan, today) { PlanAgenda.split(shared.plan, today) }
        PlanSectionCard(CardArt.People) {
            Text(stringResource(R.string.plans_shared_owner, nameOf(shared.ownerId)), fontWeight = FontWeight.Bold, color = Color.White)
            Text(stringResource(R.string.plans_shared_right, planRightLabel(right)), style = MaterialTheme.typography.labelSmall, color = PlanAccent)
            if (shared.replica.trimmedBefore != null) {
                Text(stringResource(R.string.plans_shared_trimmed), style = MaterialTheme.typography.bodySmall, color = PlanWarning)
            }
            if (PlanRightActions.appliesDirectly(right)) {
                Text(stringResource(R.string.plans_shared_applies_directly), style = MaterialTheme.typography.bodySmall, color = PlanMuted)
            }
            if (agenda.upcoming.isEmpty()) {
                Text(stringResource(R.string.plans_shared_empty), style = MaterialTheme.typography.bodySmall, color = PlanMuted)
            }
            agenda.upcoming.forEach { sw ->
                SharedWorkoutRow(shared, sw, today, busy, onCopy) { ops -> pendingRaw = PendingProposal.of(shared, ops).encode() }
            }
            if (agenda.past.isNotEmpty()) {
                Text(
                    pluralStringResource(R.plurals.plans_past_workouts, agenda.past.size, agenda.past.size),
                    style = MaterialTheme.typography.labelSmall, color = PlanMuted,
                )
            }
            if (PlanRightActions.canPropose(right)) {
                Spacer(Modifier.height(6.dp))
                OutlinedButton(enabled = !busy, shape = RoundedCornerShape(12.dp), onClick = onNew) { Text(stringResource(R.string.plans_shared_propose_new), color = PlanAccent) }
                ButtonNote(stringResource(R.string.note_plan_propose))
            }
        }
    }
    PendingDialog(pending, plans, nameOf, onPropose) { pendingRaw = null }
}

/** Trénink z jeho stránky jako návrh do cizích plánů, kam smíme navrhovat; odejde až po potvrzení. */
@Suppress("FunctionNaming", "LongParameterList")
@Composable
internal fun ProposeToPlans(plans: List<SharedPlan>, workout: Workout?, day: LocalDate, busy: Boolean, nameOf: (String) -> String, onPropose: (SharedPlan, List<PlanOp>, String?) -> Unit) {
    var pendingRaw by rememberSaveable { mutableStateOf<String?>(null) }
    plans.filter { PlanRightActions.canPropose(it.right) }.forEach { shared ->
        OutlinedButton(enabled = !busy && workout != null, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(12.dp), onClick = {
            val id = java.util.UUID.randomUUID().toString()
            val unit = ScheduledWorkout(id, checkNotNull(workout).copy(id = id, ownerId = shared.ownerId), shared.ownerId, day.toString())
            pendingRaw = PendingProposal.of(shared, listOf(PlanOp.Add(unit))).encode()
        }) { Text(stringResource(R.string.plans_page_propose, nameOf(shared.ownerId)), color = PlanAccent) }
    }
    PendingDialog(remember(pendingRaw) { PendingProposal.decode(pendingRaw) }, plans, nameOf, onPropose) { pendingRaw = null }
}

@Suppress("FunctionNaming")
@Composable
private fun PendingDialog(pending: PendingProposal?, plans: List<SharedPlan>, nameOf: (String) -> String, onPropose: (SharedPlan, List<PlanOp>, String?) -> Unit, onClose: () -> Unit) {
    pending?.let { p ->
        // Plán, do kterého návrh míří, už s námi vlastník sdílet nemusí: pak není komu návrh poslat.
        val plan = plans.firstOrNull { it.ownerId == p.ownerId && it.plan.planId == p.planId }
        if (plan == null) {
            LaunchedEffect(p) { onClose() }
        } else {
            ProposeDialog(plan, p.ops, nameOf, onDismiss = onClose) { note ->
                onClose()
                onPropose(plan, p.ops, note)
            }
        }
    }
}

/** Nadcházející trénink cizího plánu s akcemi podle práva od vlastníka. */
@OptIn(ExperimentalLayoutApi::class)
@Suppress("FunctionNaming", "LongParameterList")
@Composable
private fun SharedWorkoutRow(
    shared: SharedPlan,
    sw: ScheduledWorkout,
    today: LocalDate,
    busy: Boolean,
    onCopy: (SharedPlan, ScheduledWorkout, LocalDate) -> Unit,
    onPropose: (List<PlanOp>) -> Unit,
) {
    val context = LocalContext.current
    val right = shared.right
    val initial = runCatchingCancellable { LocalDate.parse(sw.date) }.getOrNull() ?: today
    Spacer(Modifier.height(6.dp))
    Text("${fmt.date(sw.date)} · ${sw.workout.name}", color = Color.White, fontWeight = FontWeight.SemiBold)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        if (PlanRightActions.canCopy(right)) {
            TextButton(enabled = !busy, onClick = { pickPlanDate(context, initial) { onCopy(shared, sw, it) } }) {
                Text(stringResource(R.string.plans_shared_copy), color = PlanAccent)
            }
        }
        if (PlanRightActions.canPropose(right)) {
            TextButton(enabled = !busy, onClick = {
                pickPlanDate(context, initial) { date -> PlanChanges.reschedule(sw, date)?.let { onPropose(listOf(it)) } }
            }) { Text(stringResource(R.string.plans_shared_propose_move), color = PlanAccent) }
            TextButton(enabled = !busy, onClick = { onPropose(listOf(PlanOp.Remove(sw.id))) }) {
                Text(stringResource(R.string.plans_shared_propose_delete), color = PlanDanger)
            }
        }
    }
}

@Suppress("FunctionNaming")
@Composable
private fun ProposeDialog(plan: SharedPlan, ops: List<PlanOp>, nameOf: (String) -> String, onDismiss: () -> Unit, onSend: (String?) -> Unit) {
    var note by rememberSaveable { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.plans_propose_title, nameOf(plan.ownerId))) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                PlanChanges.describe(ops, plan.plan).forEach { Text("• " + planChangeText(it), style = MaterialTheme.typography.bodySmall) }
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = note,
                    onValueChange = { note = it.take(PlanCollaboration.MAX_NOTE_LENGTH) },
                    label = { Text(stringResource(R.string.plans_propose_note)) },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = { Button(onClick = { onSend(note.trim().ifEmpty { null }) }) { Text(stringResource(R.string.plans_propose_send)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.plans_cancel)) } },
    )
}

/** Od kolika vyřízených návrhů seznam nabídne „Skrýt vyřízené“. */
private const val HIDE_ALL_FROM = 2

private fun outgoingStatusColor(status: OutgoingStatus): Color = when (status) {
    OutgoingStatus.SENDING, OutgoingStatus.DELIVERED, OutgoingStatus.UNKNOWN -> PlanMuted
    OutgoingStatus.PENDING -> PlanAccent
    OutgoingStatus.ACCEPTED -> PlanGood
    OutgoingStatus.CONFLICT -> PlanWarning
    OutgoingStatus.REJECTED, OutgoingStatus.REFUSED, OutgoingStatus.UNDELIVERED -> PlanDanger
}

/**
 * Vlastní návrhy do cizích plánů a jejich stav (H2-04). Změny se popisují proti tréninkům, jak je autor viděl při
 * odeslání; stav i důvod zamítnutí jsou věty aplikace podle kódu od vlastníka, nikdy jeho vlastní text. Skrýt jde
 * každý návrh, který už neodchází: i ten, na který odpověď nikdy nepřijde (vlastník nás třeba smazal z kontaktů).
 */
@Suppress("FunctionNaming")
@Composable
internal fun OutgoingProposalsSection(
    outgoing: List<OutgoingView>,
    plans: List<SharedPlan>,
    nameOf: (String) -> String,
    onDismiss: (String) -> Unit,
    onDismissFinished: () -> Unit,
) {
    if (outgoing.isEmpty()) return
    Spacer(Modifier.height(16.dp))
    PlanSectionTitle(stringResource(R.string.plans_outgoing_title))
    // Kdo plán upravuje často, má vyřízených návrhů hodně: skrýt je jde najednou, staré se po čase uklidí samy.
    if (outgoing.count { it.status.finished } >= HIDE_ALL_FROM) {
        TextButton(onClick = onDismissFinished) { Text(stringResource(R.string.plans_outgoing_dismiss_finished), color = PlanMuted) }
    }
    outgoing.forEach { view ->
        val p = view.proposal.proposal
        val known = view.proposal.before.ifEmpty {
            plans.firstOrNull { it.ownerId == view.proposal.ownerId && it.plan.planId == p.planId }?.plan?.workouts.orEmpty()
        }
        PlanSectionCard(CardArt.People) {
            Text(stringResource(R.string.plans_outgoing_to, nameOf(view.proposal.ownerId)), fontWeight = FontWeight.Bold, color = Color.White)
            PlanChanges.describe(p.ops, known).forEach { Text("• " + planChangeText(it), style = MaterialTheme.typography.bodySmall, color = PlanText) }
            p.note?.let { Text(stringResource(R.string.plans_note, it), style = MaterialTheme.typography.bodySmall, color = PlanMuted) }
            Text(
                stringResource(PlanMessages.outgoing(view.status, view.decision)),
                style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold, color = outgoingStatusColor(view.status),
            )
            if (view.status != OutgoingStatus.SENDING) {
                TextButton(onClick = { onDismiss(p.id) }) { Text(stringResource(R.string.plans_outgoing_dismiss), color = PlanMuted) }
            }
        }
    }
}

/** Vlastní šablony tréninků (tabulka workout_template): načtení do editoru a smazání. */
@OptIn(ExperimentalLayoutApi::class)
@Suppress("FunctionNaming")
@Composable
internal fun UserTemplatesRow(templates: List<TemplateRow>, onLoad: (Workout) -> Unit, onDelete: (TemplateRow) -> Unit) {
    if (templates.isEmpty()) return
    val confirm = rememberConfirmAction()
    val title = stringResource(R.string.plans_template_delete_title)
    val deleteLabel = stringResource(R.string.plans_workout_delete)
    Spacer(Modifier.height(10.dp))
    Text(stringResource(R.string.plans_templates_title), style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold, color = PlanMuted)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        templates.forEach { row ->
            val workout = remember(row.json) { TrainingViewModel.templateWorkout(row) }
            val text = stringResource(R.string.plans_template_delete_text, row.name)
            OutlinedButton(enabled = workout != null, onClick = { workout?.let(onLoad) }, shape = RoundedCornerShape(12.dp)) {
                Text(row.name, color = Color.White)
            }
            IconButton(onClick = { confirm.ask(title, text, deleteLabel) { onDelete(row) } }) {
                Icon(Icons.Outlined.Close, contentDescription = stringResource(R.string.plans_template_delete_title), tint = PlanDanger)
            }
        }
    }
    ConfirmActionHost(confirm)
}

/** Výsledek akce spolupráce jako krátká zpráva dole na obrazovce; po zobrazení se smaže. */
@Suppress("FunctionNaming")
@Composable
internal fun PlanNoticeSnackbar(notice: String?, onShown: () -> Unit) {
    val host = LocalPulseSnackbar.current
    LaunchedEffect(notice) {
        if (notice != null && host != null) {
            host.showSnackbar(notice)
            onShown()
        }
    }
}
