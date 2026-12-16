package app.pulse4.android.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.pulse4.android.R
import app.pulse4.android.data.ContactRow
import app.pulse4.android.data.ProposalRow
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.sharing.Group
import app.pulse4.sharing.PlanRight
import app.pulse4.sync.Wire
import app.pulse4.training.ChangeProposal
import app.pulse4.training.PlanRevision
import app.pulse4.training.ProposalStatus
import app.pulse4.training.ScheduledWorkout
import app.pulse4.ui.PlanChanges
import app.pulse4.ui.PlanRightActions
import java.time.LocalDate

/**
 * Sdílení vlastního plánu (H2-04): s kým je plán sdílený a s jakým právem, nové sdílení, změna práva a zastavení.
 * Sdílí se jen plán, žádná zdravotní data; nezletilému sdílení schvaluje zákonný zástupce.
 */
@Suppress("FunctionNaming", "LongParameterList")
@Composable
internal fun PlanSharingSection(
    shares: List<PlanShareView>,
    contacts: List<ContactRow>,
    circles: List<Group>,
    busy: Boolean,
    nameOf: (String) -> String,
    onShareContacts: (Set<String>, PlanRight) -> Unit,
    onShareCircle: (String, PlanRight) -> Unit,
    onChangeRight: (String, PlanRight) -> Unit,
    onStop: (String) -> Unit,
) {
    var dialogOpen by rememberSaveable { mutableStateOf(false) }
    var changing by remember { mutableStateOf<PlanShareView?>(null) }
    val confirm = rememberConfirmAction()
    val stopTitle = stringResource(R.string.plans_sharing_stop_title)
    val stopLabel = stringResource(R.string.plans_sharing_stop)
    PlanSectionCard {
        PlanSectionTitle(stringResource(R.string.plans_sharing_title))
        if (shares.isEmpty()) {
            Text(stringResource(R.string.plans_sharing_none), style = MaterialTheme.typography.bodySmall, color = PlanMuted)
        }
        shares.forEach { share ->
            val who = share.circle?.let { stringResource(R.string.plans_sharing_with_circle, it.name) }
                ?: share.recipients.joinToString(", ", transform = nameOf)
            val stopText = stringResource(R.string.plans_sharing_stop_text, who)
            Spacer(Modifier.height(8.dp))
            Text(who, fontWeight = FontWeight.Bold, color = Color.White)
            Text(planRightLabel(share.right), style = MaterialTheme.typography.labelSmall, color = PlanAccent)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(enabled = !busy, onClick = { changing = share }) {
                    Text(stringResource(R.string.plans_sharing_change_right), color = PlanAccent)
                }
                TextButton(enabled = !busy, onClick = { confirm.ask(stopTitle, stopText, stopLabel) { onStop(share.grant.id) } }) {
                    Text(stopLabel, color = PlanDanger)
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        OutlinedButton(enabled = !busy, onClick = { dialogOpen = true }, shape = RoundedCornerShape(12.dp)) {
            Text(stringResource(R.string.plans_sharing_add), color = PlanAccent, fontWeight = FontWeight.Bold)
        }
    }
    ConfirmActionHost(confirm)
    if (dialogOpen) {
        SharePlanDialog(
            contacts = contacts,
            circles = circles,
            onDismiss = { dialogOpen = false },
            onShareContacts = { ids, right -> dialogOpen = false; onShareContacts(ids, right) },
            onShareCircle = { id, right -> dialogOpen = false; onShareCircle(id, right) },
        )
    }
    changing?.let { share ->
        RightPickerDialog(
            initial = share.right,
            onDismiss = { changing = null },
            onPick = { right -> changing = null; if (right != share.right) onChangeRight(share.grant.id, right) },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Suppress("FunctionNaming")
@Composable
private fun RightChooser(selected: PlanRight, onSelect: (PlanRight) -> Unit) {
    Text(stringResource(R.string.plans_share_right_label), style = MaterialTheme.typography.labelSmall, color = PlanMuted)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        PlanRightActions.offered.forEach { right ->
            FilterChip(selected = right == selected, onClick = { onSelect(right) }, label = { Text(planRightLabel(right)) })
        }
    }
    Text(planRightHint(selected), style = MaterialTheme.typography.bodySmall, color = PlanText)
}

@Suppress("FunctionNaming")
@Composable
private fun RightPickerDialog(initial: PlanRight, onDismiss: () -> Unit, onPick: (PlanRight) -> Unit) {
    var right by rememberSaveable { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.plans_sharing_change_right)) },
        text = { Column { RightChooser(right) { right = it } } },
        confirmButton = { Button(onClick = { onPick(right) }) { Text(stringResource(R.string.plans_save)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.plans_cancel)) } },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Suppress("FunctionNaming", "CyclomaticComplexMethod")
@Composable
private fun SharePlanDialog(
    contacts: List<ContactRow>,
    circles: List<Group>,
    onDismiss: () -> Unit,
    onShareContacts: (Set<String>, PlanRight) -> Unit,
    onShareCircle: (String, PlanRight) -> Unit,
) {
    var toCircle by rememberSaveable { mutableStateOf(false) }
    var picked by remember { mutableStateOf(emptySet<String>()) }
    var circleId by rememberSaveable { mutableStateOf<String?>(null) }
    var right by rememberSaveable { mutableStateOf(PlanRight.VIEW) }
    val ready = if (toCircle) circleId != null else picked.isNotEmpty()
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.plans_share_dialog_title)) },
        text = {
            Column {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilterChip(selected = !toCircle, onClick = { toCircle = false }, label = { Text(stringResource(R.string.plans_share_target_contacts)) })
                    FilterChip(selected = toCircle, onClick = { toCircle = true }, label = { Text(stringResource(R.string.plans_share_target_circle)) })
                }
                Spacer(Modifier.height(6.dp))
                if (!toCircle) {
                    if (contacts.isEmpty()) Text(stringResource(R.string.plans_share_no_contacts), style = MaterialTheme.typography.bodySmall, color = PlanMuted)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        contacts.forEach { c ->
                            val on = c.identity in picked
                            FilterChip(selected = on, onClick = { picked = if (on) picked - c.identity else picked + c.identity }, label = { Text(c.displayName) })
                        }
                    }
                } else {
                    if (circles.isEmpty()) Text(stringResource(R.string.plans_share_no_circles), style = MaterialTheme.typography.bodySmall, color = PlanMuted)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        circles.forEach { g -> FilterChip(selected = g.id == circleId, onClick = { circleId = g.id }, label = { Text(g.name) }) }
                    }
                }
                Spacer(Modifier.height(8.dp))
                RightChooser(right) { right = it }
            }
        },
        confirmButton = {
            Button(enabled = ready, onClick = {
                val id = circleId
                if (toCircle && id != null) onShareCircle(id, right) else onShareContacts(picked, right)
            }) { Text(stringResource(R.string.plans_share_confirm)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.plans_cancel)) } },
    )
}

/** Přesun a smazání tréninku vlastního plánu (H2-04). Smazání se potvrzuje, protože zmizí i z kopií diváků. */
@Suppress("FunctionNaming", "LongParameterList")
@Composable
internal fun OwnWorkoutActions(
    sw: ScheduledWorkout,
    today: LocalDate,
    busy: Boolean,
    inGarmin: Boolean,
    onMove: (LocalDate) -> Unit,
    onDelete: () -> Unit,
) {
    val context = LocalContext.current
    val confirm = rememberConfirmAction()
    val title = stringResource(R.string.plans_workout_delete_title)
    val planText = stringResource(R.string.plans_workout_delete_text, sw.workout.name, sw.date)
    // Export do Garminu je jednosměrný: smazání v plánu kopii v Garmin Connect neodebere.
    val garminText = stringResource(R.string.plans_workout_delete_garmin)
    val text = if (inGarmin) "$planText $garminText" else planText
    val deleteLabel = stringResource(R.string.plans_workout_delete)
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
        TextButton(enabled = !busy, onClick = {
            val initial = runCatchingCancellable { LocalDate.parse(sw.date) }.getOrNull() ?: today
            pickPlanDate(context, initial, onMove)
        }) { Text(stringResource(R.string.plans_workout_move), color = PlanAccent) }
        TextButton(enabled = !busy, onClick = { confirm.ask(title, text, deleteLabel, onDelete) }) { Text(deleteLabel, color = PlanDanger) }
    }
    ConfirmActionHost(confirm)
}

/**
 * Návrhy spolupracovníků k vlastnímu plánu (H2-04): kdo navrhuje, co přesně se změní, poznámka a u konfliktu,
 * kterých tréninků se týká. Návrh v konfliktu přijmout nejde (změnil by tréninky, které se mezitím změnily).
 */
@Suppress("FunctionNaming", "LongParameterList")
@Composable
internal fun IncomingProposalsSection(
    proposals: List<ProposalRow>,
    head: PlanRevision?,
    busy: Boolean,
    nameOf: (String) -> String,
    onDecide: (String, Boolean) -> Unit,
) {
    if (proposals.isEmpty()) return
    Spacer(Modifier.height(16.dp))
    PlanSectionTitle(stringResource(R.string.plans_incoming_title), color = PlanWarning)
    proposals.forEach { row ->
        val proposal = remember(row.json) {
            runCatchingCancellable { Wire.json.decodeFromString(ChangeProposal.serializer(), row.json) }.getOrNull()
        } ?: return@forEach
        val conflict = row.status == ProposalStatus.CONFLICT.name
        PlanSectionCard {
            Text(stringResource(R.string.plans_incoming_from, nameOf(proposal.authorId)), fontWeight = FontWeight.Bold, color = Color.White)
            PlanChanges.describe(proposal.ops, head).forEach { change ->
                Text("• " + planChangeText(change), style = MaterialTheme.typography.bodySmall, color = PlanText)
            }
            proposal.note?.let { Text(stringResource(R.string.plans_note, it), style = MaterialTheme.typography.bodySmall, color = PlanMuted) }
            if (conflict) {
                Text(stringResource(R.string.plans_incoming_conflict), style = MaterialTheme.typography.bodySmall, color = PlanWarning)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!conflict) {
                    TextButton(enabled = !busy, onClick = { onDecide(row.id, true) }) {
                        Text(stringResource(R.string.ui_prijmout), color = PlanOk, fontWeight = FontWeight.Bold)
                    }
                }
                TextButton(enabled = !busy, onClick = { onDecide(row.id, false) }) { Text(stringResource(R.string.ui_zamitnout), color = PlanDanger) }
            }
        }
    }
}

/**
 * Spolupráce na plánech pod seznamem vlastních tréninků (H2-04): návrhy ke schválení, sdílení vlastního plánu,
 * plány od ostatních a vlastní návrhy. Obrazovka Tréninky ji vkládá jedním voláním.
 */
@Suppress("FunctionNaming", "LongParameterList")
@Composable
internal fun TrainingCollaboration(
    collab: PlanCollaborationViewModel,
    head: PlanRevision?,
    proposals: List<ProposalRow>,
    busy: Boolean,
    today: LocalDate,
    draft: app.pulse4.training.Workout?,
    onDecide: (String, Boolean) -> Unit,
) {
    val contacts by collab.contacts.collectAsStateWithLifecycle()
    val shares by collab.shares.collectAsStateWithLifecycle()
    val circles by collab.circles.collectAsStateWithLifecycle()
    val sharedPlans by collab.sharedPlans.collectAsStateWithLifecycle()
    val outgoing by collab.outgoing.collectAsStateWithLifecycle()
    val collabBusy by collab.busy.collectAsStateWithLifecycle()
    val notice by collab.notice.collectAsStateWithLifecycle()
    val names = remember(contacts) { contacts.associate { it.identity to it.displayName } }
    val nameOf: (String) -> String = { id -> names[id] ?: id.take(10) }

    IncomingProposalsSection(proposals, head, busy, nameOf, onDecide)
    Spacer(Modifier.height(16.dp))
    PlanSharingSection(
        shares = shares,
        contacts = contacts,
        circles = circles,
        busy = collabBusy,
        nameOf = nameOf,
        onShareContacts = collab::shareWithContacts,
        onShareCircle = collab::shareWithCircle,
        onChangeRight = collab::changeRight,
        onStop = collab::stopSharing,
    )
    SharedPlansSection(sharedPlans, today, collabBusy, nameOf, draft, onPropose = collab::propose, onCopy = collab::copyToOwnPlan)
    OutgoingProposalsSection(outgoing, sharedPlans, nameOf, onDismiss = collab::dismiss)
    PlanNoticeSnackbar(notice, collab::clearNotice)
}
