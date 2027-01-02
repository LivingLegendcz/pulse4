package app.pulse4.android.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.pulse4.android.R
import app.pulse4.android.data.ContactRow
import app.pulse4.android.data.ProposalRow
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.domain.tr
import app.pulse4.sharing.Group
import app.pulse4.sharing.PlanRight
import app.pulse4.sync.Wire
import app.pulse4.training.ChangeProposal
import app.pulse4.training.PlanRevision
import app.pulse4.training.ProposalStatus
import app.pulse4.training.ScheduledWorkout
import app.pulse4.training.Workout
import app.pulse4.ui.PlanChanges
import app.pulse4.ui.PlanPeople
import app.pulse4.ui.PlanRightActions
import app.pulse4.ui.sentKindTitle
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
    // Rozpracovaná změna práva se pamatuje podle ID sdílení, aby dialog přežil otočení displeje; sdílení samo se
    // dohledá znovu, protože mezitím mohlo skončit.
    var changingId by rememberSaveable { mutableStateOf<String?>(null) }
    val confirm = rememberConfirmAction()
    val stopTitle = stringResource(R.string.plans_sharing_stop_title)
    val stopLabel = stringResource(R.string.plans_sharing_stop)
    PlanSectionCard(CardArt.People) {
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
                TextButton(enabled = !busy, onClick = { changingId = share.grant.id }) {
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
        ButtonNote(stringResource(R.string.note_plan_share))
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
    shares.firstOrNull { it.grant.id == changingId }?.let { share ->
        RightPickerDialog(
            initial = share.right,
            onDismiss = { changingId = null },
            onPick = { right -> changingId = null; if (right != share.right) onChangeRight(share.grant.id, right) },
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
        text = { Column(Modifier.verticalScroll(rememberScrollState())) { RightChooser(right) { right = it } } },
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
    var picked by rememberSaveable(stateSaver = StringSetSaver) { mutableStateOf(emptySet<String>()) }
    var circleId by rememberSaveable { mutableStateOf<String?>(null) }
    var right by rememberSaveable { mutableStateOf(PlanRight.VIEW) }
    val ready = if (toCircle) circleId != null else picked.isNotEmpty()
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.plans_share_dialog_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilterChip(selected = !toCircle, onClick = { toCircle = false }, label = { Text(stringResource(R.string.plans_share_target_contacts)) })
                    FilterChip(selected = toCircle, onClick = { toCircle = true }, label = { Text(stringResource(R.string.plans_share_target_circle)) })
                }
                Spacer(Modifier.height(6.dp))
                if (!toCircle) {
                    if (contacts.isEmpty()) {
                        Text(stringResource(R.string.plans_share_no_contacts), style = MaterialTheme.typography.bodySmall, color = PlanMuted)
                        AddContactButton()
                    }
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
    inCoros: Boolean,
    onMove: (LocalDate) -> Unit,
    onDelete: () -> Unit,
) {
    val context = LocalContext.current
    val confirm = rememberConfirmAction()
    val title = stringResource(R.string.plans_workout_delete_title)
    val planText = stringResource(R.string.plans_workout_delete_text, sw.workout.name, fmt.date(sw.date))
    // Export do Garminu je jednosměrný: smazání v plánu kopii v Garmin Connect neodebere.
    val garminText = stringResource(R.string.plans_workout_delete_garmin)
    val corosText = tr("V kalendáři Coros zůstane, smažte ho tam v aplikaci Coros.", "It stays in the COROS calendar; delete it there in the COROS app.")
    val text = listOfNotNull(planText, garminText.takeIf { inGarmin }, corosText.takeIf { inCoros }).joinToString(" ")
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

/** Kolik změn z návrhu ukáže karta; zbytek je vidět celý v potvrzení před přijetím. */
private const val CARD_CHANGES = 6

/**
 * Autor návrhu nebo vlastník plánu: jméno z vlastních kontaktů; u člena kruhu, kterého známe jen přes správce, jméno
 * od správce s poznámkou; jinak celá identita (nikdy její zkratka).
 */
@Composable
internal fun planPersonText(label: PlanPeople.Label): String = when (label) {
    is PlanPeople.Contact -> label.name
    is PlanPeople.CircleMember -> stringResource(R.string.plans_person_circle_member, label.name)
    is PlanPeople.Unknown -> stringResource(R.string.plans_incoming_unknown_author, label.id)
}

/**
 * Jedna změna z návrhu se vším, co vlastník potřebuje vidět, než ji přijme (audit 37): u nového tréninku jeho kroky,
 * u úpravy trénink dosud a nově. Přesun a smazání popisuje už první řádek.
 */
@Suppress("FunctionNaming")
@Composable
internal fun PlanChangeBlock(change: PlanChanges.Change) {
    Text("• " + planChangeText(change), style = MaterialTheme.typography.bodySmall, color = PlanText)
    val details = when (change) {
        is PlanChanges.Added -> listOf(
            stringResource(R.string.plans_change_sport_is, change.workout.workout.sentKindTitle()),
            stringResource(R.string.plans_change_steps, PlanChanges.steps(change.workout.workout)),
        )
        is PlanChanges.Edited -> listOfNotNull(
            change.before?.takeIf { it.workout.watchKind != change.after.workout.watchKind }?.let {
                stringResource(R.string.plans_change_sport, it.workout.sentKindTitle(), change.after.workout.sentKindTitle())
            },
            change.before?.let { stringResource(R.string.plans_change_before, PlanChanges.summary(it, fmt)) },
            stringResource(R.string.plans_change_after, PlanChanges.summary(change.after, fmt)),
        )
        is PlanChanges.Moved, is PlanChanges.Removed -> emptyList()
    }
    details.forEach { Text(it, style = MaterialTheme.typography.labelSmall, color = PlanMuted, modifier = Modifier.padding(start = 12.dp)) }
}

/** Návrh spolupracovníka připravený k zobrazení: kdo ho poslal a co mění proti plánu, jak vypadá teď. */
private data class IncomingProposal(val row: ProposalRow, val proposal: ChangeProposal, val changes: List<PlanChanges.Change>) {
    val conflict: Boolean get() = row.status == ProposalStatus.CONFLICT.name
}

/**
 * Návrhy spolupracovníků k vlastnímu plánu (H2-04): kdo navrhuje ([labelOf]: jméno z kontaktů, člen kruhu se jménem
 * od správce, jinak celá identita), co přesně se změní včetně kroků tréninku, poznámka a u konfliktu, proč návrh
 * přijmout nejde. Přijetí se potvrzuje v dialogu, který ukáže všechny změny návrhu; jedno ťuknutí plán nezmění
 * (audit 37).
 */
@Suppress("FunctionNaming", "LongParameterList")
@Composable
internal fun IncomingProposalsSection(
    proposals: List<ProposalRow>,
    head: PlanRevision?,
    busy: Boolean,
    labelOf: (String) -> PlanPeople.Label,
    onDecide: (String, Boolean) -> Unit,
) {
    if (proposals.isEmpty()) return
    val shown = remember(proposals, head) {
        proposals.mapNotNull { row ->
            runCatchingCancellable { Wire.json.decodeFromString(ChangeProposal.serializer(), row.json) }.getOrNull()
                ?.let { IncomingProposal(row, it, PlanChanges.describe(it.ops, head)) }
        }
    }
    var acceptingId by rememberSaveable { mutableStateOf<String?>(null) }
    Spacer(Modifier.height(16.dp))
    PlanSectionTitle(stringResource(R.string.plans_incoming_title), color = PlanWarning)
    shown.forEach { item ->
        val more = item.changes.size - CARD_CHANGES
        PlanSectionCard(CardArt.People) {
            Text(
                stringResource(R.string.plans_incoming_from, planPersonText(labelOf(item.proposal.authorId))),
                fontWeight = FontWeight.Bold, color = Color.White,
            )
            item.changes.take(CARD_CHANGES).forEach { PlanChangeBlock(it) }
            if (more > 0) {
                Text(pluralStringResource(R.plurals.plans_incoming_more_changes, more, more), style = MaterialTheme.typography.bodySmall, color = PlanWarning)
            }
            item.proposal.note?.let { Text(stringResource(R.string.plans_note, it), style = MaterialTheme.typography.bodySmall, color = PlanMuted) }
            if (item.conflict) {
                Text(stringResource(R.string.plans_incoming_conflict), style = MaterialTheme.typography.bodySmall, color = PlanWarning)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!item.conflict) {
                    TextButton(enabled = !busy, onClick = { acceptingId = item.row.id }) {
                        Text(stringResource(R.string.ui_prijmout), color = PlanOk, fontWeight = FontWeight.Bold)
                    }
                }
                TextButton(enabled = !busy, onClick = { onDecide(item.row.id, false) }) { Text(stringResource(R.string.ui_zamitnout), color = PlanDanger) }
            }
        }
    }
    // Návrh, který mezitím zmizel nebo se dostal do konfliktu, už přijmout nejde: potvrzení se zavře samo.
    shown.firstOrNull { it.row.id == acceptingId && !it.conflict }?.let { item ->
        AcceptProposalDialog(
            item = item,
            author = planPersonText(labelOf(item.proposal.authorId)),
            onDismiss = { acceptingId = null },
            onAccept = { acceptingId = null; onDecide(item.row.id, true) },
        )
    }
}

/** Potvrzení před přijetím návrhu: autor, všechny změny (seznam se posouvá), poznámka a co přijetí způsobí. */
@Suppress("FunctionNaming")
@Composable
private fun AcceptProposalDialog(item: IncomingProposal, author: String, onDismiss: () -> Unit, onAccept: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.plans_accept_title)) },
        text = {
            Column {
                Text(stringResource(R.string.plans_accept_from, author), fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(6.dp))
                LazyColumn(Modifier.heightIn(max = 280.dp)) {
                    items(item.changes) { change -> Column { PlanChangeBlock(change) } }
                }
                item.proposal.note?.let {
                    Spacer(Modifier.height(6.dp))
                    Text(stringResource(R.string.plans_note, it), style = MaterialTheme.typography.bodySmall)
                }
                Spacer(Modifier.height(8.dp))
                Text(stringResource(R.string.plans_accept_effect), style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = { Button(onClick = onAccept) { Text(stringResource(R.string.ui_prijmout)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.plans_cancel)) } },
    )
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
    onNew: () -> Unit,
    onDecide: (String, Boolean) -> Unit,
) {
    val contacts by collab.contacts.collectAsStateWithLifecycle()
    val shares by collab.shares.collectAsStateWithLifecycle()
    val circles by collab.circles.collectAsStateWithLifecycle()
    val sharedPlans by collab.sharedPlans.collectAsStateWithLifecycle()
    val outgoing by collab.outgoing.collectAsStateWithLifecycle()
    val collabBusy by collab.busy.collectAsStateWithLifecycle()
    val notice by collab.notice.collectAsStateWithLifecycle()
    val (labelOf, nameOf) = planNames(collab)

    IncomingProposalsSection(proposals, head, busy, labelOf, onDecide)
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
    SharedPlansSection(sharedPlans, today, collabBusy, nameOf, onNew, onPropose = collab::propose, onCopy = collab::copyToOwnPlan)
    OutgoingProposalsSection(outgoing, sharedPlans, nameOf, onDismiss = collab::dismiss, onDismissFinished = collab::dismissFinished)
    PlanNoticeSnackbar(notice, collab::clearNotice)
}

/** Jména lidí kolem plánů: štítek pro návrhy a věta pro ostatní místa. */
@Composable
private fun planNames(collab: PlanCollaborationViewModel): Pair<(String) -> PlanPeople.Label, (String) -> String> {
    val contacts by collab.contacts.collectAsStateWithLifecycle()
    val circleMembers by collab.circleMemberNames.collectAsStateWithLifecycle()
    val names = remember(contacts) { contacts.associate { it.identity to it.displayName } }
    val resources = LocalResources.current
    // Jméno jen u vlastního kontaktu; člen kruhu, kterého známe jen přes správce, se jménem od správce a s poznámkou;
    // neznámá identita se ukáže celá, ne zkrácená (audit 37).
    val labelOf: (String) -> PlanPeople.Label = { id -> PlanPeople.label(id, names, circleMembers) }
    val nameOf: (String) -> String = { id ->
        when (val label = labelOf(id)) {
            is PlanPeople.Contact -> label.name
            is PlanPeople.CircleMember -> resources.getString(R.string.plans_person_circle_member, label.name)
            is PlanPeople.Unknown -> resources.getString(R.string.plans_incoming_unknown_author, label.id)
        }
    }
    return labelOf to nameOf
}

/** Stejný trénink jako návrh do plánu, který s námi někdo sdílí a dovolil do něj navrhovat; jinak se neukáže nic. */
@Suppress("FunctionNaming")
@Composable
internal fun ProposeWorkout(collab: PlanCollaborationViewModel, workout: Workout?, day: LocalDate) {
    val plans by collab.sharedPlans.collectAsStateWithLifecycle()
    val busy by collab.busy.collectAsStateWithLifecycle()
    val notice by collab.notice.collectAsStateWithLifecycle()
    ProposeToPlans(plans, workout, day, busy, planNames(collab).second, collab::propose)
    PlanNoticeSnackbar(notice, collab::clearNotice)
}
