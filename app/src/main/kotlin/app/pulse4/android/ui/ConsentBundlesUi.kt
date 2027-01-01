@file:Suppress("FunctionNaming") // Composable funkce se píší s velkým písmenem

package app.pulse4.android.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.pulse4.android.R
import app.pulse4.android.data.ContactRow
import app.pulse4.android.di.ConsentItem
import app.pulse4.android.di.ConsentRole
import app.pulse4.android.di.ConsentUiState
import app.pulse4.android.di.ServiceLocator
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.domain.tr
import app.pulse4.sharing.AgeState
import app.pulse4.sharing.Category
import app.pulse4.sharing.ConsentStatus
import app.pulse4.sharing.ConsentSubject
import app.pulse4.sharing.DecisionProof
import app.pulse4.sharing.Group
import app.pulse4.sync.Wire
import app.pulse4.ui.ConsentDiff
import app.pulse4.ui.GrantEditor
import app.pulse4.ui.Labels
import app.pulse4.ui.SharingCategoryText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val Muted = Color(0xFF94A3B8)
private val Soft = Color(0xFFCBD5E1)
private val Teal = Color(0xFF2DD4BF)
private val Sky = Color(0xFF38BDF8)
private val Amber = Color(0xFFF59E0B)
private val Green = Color(0xFF10B981)
private val Rose = Color(0xFFF43F5E)

/** Jména kruhů v tomto telefonu, podle id. */
@Composable
private fun rememberCircleNames(sl: ServiceLocator): Map<String, String> {
    val rows by remember(sl) { sl.db.grants().groups() }.collectAsStateWithLifecycle(emptyList())
    return remember(rows) {
        rows.mapNotNull { runCatchingCancellable { Wire.json.decodeFromString(Group.serializer(), it.json) }.getOrNull() }.associate { it.id to it.name }
    }
}

@Composable
private fun Title(text: String) = Text(text, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.ExtraBold, color = Color.White)

@Composable
private fun Line(text: String, color: Color = Soft) = Text(text, style = MaterialTheme.typography.bodySmall, color = color)

@Composable
private fun Small(text: String, color: Color = Muted) = Text(text, style = MaterialTheme.typography.labelSmall, color = color)

/** Jména pro celý balík. Kdo se na telefon dívá, je „vy“, ne neznámý kontakt. */
private fun ConsentBundle.names(contacts: List<ContactRow>, selfId: String?): (String) -> String {
    val resolve = nameResolver(contacts, items.flatMap { it.request.displayNames.entries }.associate { it.key to it.value })
    return { id -> if (id == selfId) tr("vy", "you") else resolve(id) }
}

/** U aktivit je vidět, jestli v nich je i trasa a přesný čas. */
@Composable
private fun ActivityDetailsNote(bundle: ConsentBundle) {
    if (bundle.extras.isEmpty()) return
    val fields = bundle.items.flatMapTo(HashSet()) { it.request.terms?.fields.orEmpty() }.filterTo(HashSet()) { it.category == Category.ACTIVITY }
    Small(categoryLabel(Category.ACTIVITY) + ": " + SharingCategoryText.describe(fields), Amber)
}

/** Popis žádosti rodičovým pohledem: rozdíl je vždy proti tomu, co schválil on sám. */
@Composable
internal fun rememberGuardianDescription(item: ConsentItem, all: List<ConsentItem>, contacts: List<ContactRow>, selfId: String?): ConsentDiff.Description =
    remember(item.requestId, item.request.displayNames, contacts, all, selfId) {
        ConsentDiff.describeForGuardian(
            item.request,
            approvedBaseline = ownApprovedTerms(all, item, selfId),
            ownKeyDigest = ownContactKeyDigest(contacts, item),
            nameOf = nameResolver(contacts, item.request.displayNames),
            planNameOf = { tr("tréninkový plán", "training plan") },
            ownCircleAdmins = ownApprovedCircleAdmins(all, item, selfId),
        )
    }

/**
 * Rodič: jedna otázka dítěte o sdílení. Všechny druhy dat, které dítě poslalo najednou, jsou na jedné kartě; rodič je
 * potvrdí naráz, nebo některé vypne. Odpovídá se jen na to, co karta právě ukazuje.
 */
@Composable
internal fun SharingRequestCard(sl: ServiceLocator, bundle: ConsentBundle, all: List<ConsentItem>, contacts: List<ContactRow>, selfId: String?, onNotice: (String) -> Unit) {
    val scope = rememberCoroutineScope()
    val circles = rememberCircleNames(sl)
    var refused by remember(bundle.key) { mutableStateOf(emptySet<String>()) }
    var busy by remember(bundle.key) { mutableStateOf(false) }
    val ids = bundle.items.map { it.requestId }
    val allowed = ids.filter { it !in refused }
    val nameOf = bundle.names(contacts, selfId)
    val approvedText = stringResource(R.string.child_answer_sent_approved)
    val partText = stringResource(R.string.child_answer_sent_part)
    val refusedText = stringResource(R.string.child_answer_sent_refused)
    val failedText = stringResource(R.string.child_answer_failed)
    val answer = { yes: Set<String> ->
        busy = true
        scope.launch {
            val res = withContext(Dispatchers.IO) { sl.shareService.decideConsents(ids.associateWith { it in yes }) }
            busy = false
            val done = if (yes.isEmpty()) refusedText else if (yes.size < ids.size) partText else approvedText
            onNotice(res.fold({ done }, { it.message ?: failedText }))
        }
        Unit
    }
    GuardianCard(Teal.copy(alpha = 0.5f)) {
        val child = nameOf(bundle.childId)
        val circle = bundle.groupId?.let { consentCircleName(all, bundle.childId, it, circles) }
        Title(
            when {
                bundle.groupId == null -> stringResource(R.string.child_wants_share_person, child, bundle.people(nameOf))
                circle != null -> stringResource(R.string.child_wants_share_circle, child, circle)
                else -> stringResource(R.string.child_wants_share_some_circle, child)
            },
        )
        if (bundle.groupId != null) bundle.common { it.recipients }?.let { Line(stringResource(R.string.child_request_seen_by, bundle.people(nameOf))) }
        bundle.common { it.scope }?.let { Line(stringResource(R.string.child_request_period, Labels.scope(it))) }
        bundle.common { it.sources }?.let { Line(stringResource(R.string.child_request_sources, Labels.sources(it))) }
        if (bundle.items.size > 1) Small(stringResource(R.string.child_request_choose))
        bundle.items.forEach { item ->
            RequestedData(bundle, item, rememberGuardianDescription(item, all, contacts, selfId), nameOf, item.requestId !in refused) { on ->
                refused = if (on) refused - item.requestId else refused + item.requestId
            }
            UnverifiedClaimNote(item, contacts)
        }
        FitColumns(Modifier.fillMaxWidth(), spacing = 8.dp) {
            Button({ answer(allowed.toSet()) }, Modifier.fillMaxWidth(), enabled = !busy && allowed.isNotEmpty(), colors = ButtonDefaults.buttonColors(containerColor = Green)) {
                val label = if (ids.size == 1) R.string.ui_schvalit else if (allowed.size == ids.size) R.string.child_approve_all else R.string.child_approve_chosen
                Text(stringResource(label), fontWeight = FontWeight.Bold)
            }
            OutlinedButton({ answer(emptySet()) }, Modifier.fillMaxWidth(), enabled = !busy, border = BorderStroke(1.dp, Rose.copy(alpha = 0.5f))) {
                Text(stringResource(if (ids.size == 1) R.string.ui_zamitnout else R.string.child_refuse_all), color = Rose)
            }
        }
        ButtonNote(stringResource(if (ids.size == 1) R.string.note_consent_decide else R.string.child_decide_note))
        Small(stringResource(R.string.child_request_valid, formatDateTime(bundle.items.minOf { it.expiresAtMs })))
    }
}

/** Jeden druh dat v žádosti: s přepínačem, když jich je víc. Co je jinak než u ostatních, stojí přímo u něj. */
@Composable
private fun RequestedData(bundle: ConsentBundle, item: ConsentItem, d: ConsentDiff.Description, nameOf: (String) -> String, on: Boolean, onChange: (Boolean) -> Unit) {
    val terms = item.request.terms ?: return
    val own = listOfNotNull(
        stringResource(R.string.child_request_seen_by, terms.recipients.map(nameOf).sorted().joinToString(", ")).takeIf { bundle.common { it.recipients } == null },
        stringResource(R.string.child_request_period, Labels.scope(terms.scope)).takeIf { bundle.common { it.scope } == null },
        terms.sources?.takeIf { bundle.common { it.sources } == null }?.let { stringResource(R.string.child_request_sources, Labels.sources(it)) },
    )
    val changes = d.lines.filter { it.kind != ConsentDiff.Kind.INFO }.map { "${it.label}: ${it.text}" }
    val what = when {
        d.firstApproval -> listOf(item.dataDetails()) + d.lines.filter { terms.planRights.isNotEmpty() }.takeLast(1).map { "${it.label}: ${it.text}" }
        changes.isEmpty() -> listOf(stringResource(R.string.ui_zadne_zmeny_oproti_schvalenemu_sdileni))
        else -> changes
    }
    val text = (what + own).filter { it.isNotBlank() && it != item.dataNames() }.joinToString("\n")
    val category = item.categories.firstOrNull()
    if (bundle.items.size > 1 && category != null) {
        SharingSwitch(category, item.dataNames(), text, on, onChange)
    } else {
        Text(item.dataNames(), fontWeight = FontWeight.Bold, color = Color.White)
        Line(text)
    }
    if (on) ActivityDetailsLine(GrantEditor.activityExtrasOf(terms.fields))
    d.lines.filter { it.kind == ConsentDiff.Kind.INFO }.forEach { Small("${it.label}: ${it.text}", Amber) }
}

// ---------------------------------------------------------------------------------------------------------------------
// Dítě: moje žádosti
// ---------------------------------------------------------------------------------------------------------------------

private class ChildRequest(val bundle: ConsentBundle, val state: ConsentUiState)

/** Co dítě právě vidí: čekající žádosti, odpovědi za poslední den a neúspěšné, které novější žádost nenahradila. */
private fun childRequests(items: List<ConsentItem>, groupId: String?, now: Long): List<ChildRequest> {
    fun ConsentItem.waits() = status == ConsentStatus.PENDING && expiresAtMs >= now
    val mine = items.filter { it.role == ConsentRole.CHILD_OUT && it.subject != ConsentSubject.GUARDIAN_ADD }
        .filter { groupId == null || it.request.groupId == groupId || it.subjectId == groupId }
    val settled = mine.filter { it.waits() || it.status == ConsentStatus.APPROVED }.mapTo(HashSet()) { it.subject to it.subjectId }
    val failed = mine.filter { !it.waits() && it.status != ConsentStatus.APPROVED && it.status != ConsentStatus.SUPERSEDED && (it.subject to it.subjectId) !in settled }
        .groupBy { it.subject to it.subjectId }.values.map { rows -> rows.maxBy { it.createdAtMs } }
    fun of(rows: List<ConsentItem>, state: ConsentUiState) = consentBundles(rows).map { ChildRequest(it, state) }
    return of(mine.filter { it.waits() }, ConsentUiState.WAITING) +
        of(recentAnswers(mine, now).filter { it.status == ConsentStatus.APPROVED }, ConsentUiState.APPROVED) +
        (
            of(failed.filter { it.status == ConsentStatus.REJECTED }, ConsentUiState.REJECTED) +
                of(failed.filter { it.status == ConsentStatus.REVOKED }, ConsentUiState.REVOKED) +
                of(failed.filter { it.status == ConsentStatus.EXPIRED || it.status == ConsentStatus.PENDING }, ConsentUiState.EXPIRED)
            ).sortedByDescending { r -> r.bundle.items.maxOf { it.createdAtMs } }.take(FAILED_SHOWN)
}

private const val FAILED_SHOWN = 5

@Composable
internal fun ChildRequestsSection(sl: ServiceLocator, groupId: String? = null, onNotice: (String) -> Unit = {}) {
    val contacts = rememberContacts(sl)
    val items = rememberConsentItems(sl)
    val circles = rememberCircleNames(sl)
    val ageState by sl.settings.ageStateFlow.collectAsStateWithLifecycle()
    if (ageState == AgeState.ADULT) return
    val requests = childRequests(items, groupId, System.currentTimeMillis())
    if (requests.isEmpty()) return
    // Review B-09: a request the guardian's phone refused gets a hint instead of waiting without a word.
    val refused by produceState(emptySet<String>(), items) {
        value = withContext(Dispatchers.IO) { runCatchingCancellable { sl.shareService.consentRequestsRefused() }.getOrDefault(emptySet()) }
    }
    GuardianCard(Sky.copy(alpha = 0.4f)) {
        Title(stringResource(R.string.ui_moje_zadosti_rodicum))
        requests.forEach { request ->
            val bundle = request.bundle
            val nameOf = bundle.names(contacts, bundle.childId)
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    bundle.title(nameOf) { consentCircleName(items, bundle.childId, it, circles) },
                    Modifier.weight(1f), fontWeight = FontWeight.Bold, color = Color.White,
                )
                ConsentStateChip(request.state)
            }
            if (bundle.isSharing) {
                Line(bundle.items.joinToString(", ") { it.dataNames() })
                if (bundle.groupId != null) Small(stringResource(R.string.child_request_seen_by, bundle.people(nameOf)))
                ActivityDetailsNote(bundle)
            }
            if (request.state == ConsentUiState.WAITING && bundle.items.any { it.requestId in refused }) Small(stringResource(R.string.consent_request_refused_hint), Amber)
            ChildRequestAction(sl, request, onNotice)
        }
        Small(Labels.DELIVERED_DATA_NOTE)
    }
}

/** Stažení čekající žádosti, nebo nová žádost o totéž; vždy za celý balík. */
@Composable
private fun ChildRequestAction(sl: ServiceLocator, request: ChildRequest, onNotice: (String) -> Unit) {
    val scope = rememberCoroutineScope()
    val items = request.bundle.items
    if (request.state == ConsentUiState.WAITING) {
        TextButton(onClick = {
            scope.launch {
                val ok = withContext(Dispatchers.IO) { items.map { sl.shareService.withdrawConsentRequest(it.requestId) }.any { it } }
                onNotice(if (ok) tr("Žádost byla stažena.", "The request was withdrawn.") else tr("Žádost už nelze stáhnout.", "The request can no longer be withdrawn."))
            }
        }) { Text(stringResource(R.string.ui_stahnout_zadost), color = Rose) }
    } else if (request.state != ConsentUiState.APPROVED && items.any { it.proposedGrant != null }) {
        TextButton(onClick = {
            scope.launch {
                val res = withContext(Dispatchers.IO) { items.mapNotNull { it.proposedGrant }.map { sl.shareService.requestGuardianConsent(it) } }
                onNotice(
                    res.firstOrNull { it.isFailure }?.let { it.exceptionOrNull()?.message ?: tr("Žádost se nepodařilo odeslat.", "The request could not be sent.") }
                        ?: tr("Žádost byla odeslána znovu.", "The request was sent again."),
                )
            }
        }) { Text(stringResource(R.string.ui_pozadat_znovu), color = Sky) }
    }
}

// ---------------------------------------------------------------------------------------------------------------------
// Rodič: co je dítěti schválené
// ---------------------------------------------------------------------------------------------------------------------

@Composable
internal fun ApprovedForChild(sl: ServiceLocator, childId: String, approved: List<GuardianApproval>, all: List<ConsentItem>, contacts: List<ContactRow>, onNotice: (String) -> Unit) {
    val circles = rememberCircleNames(sl)
    val selfId = rememberSelfId(sl)
    var ending by remember(childId) { mutableStateOf<ConsentBundle?>(null) }
    if (approved.isEmpty()) Line(stringResource(R.string.ui_zatim_nemate_schvalene_zadne_sdileni_tohoto), Muted)
    val byItem = approved.associateBy { it.item.requestId }
    fun title(b: ConsentBundle) = b.title(b.names(contacts, selfId)) { consentCircleName(all, childId, it, circles) }
    ending?.let { b -> RevokeDialog(sl, b, title(b), onNotice) { ending = null } }
    consentBundles(approved.map { it.item }).forEach { bundle ->
        val addsGuardian = bundle.subject == ConsentSubject.GUARDIAN_ADD
        Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Column(Modifier.weight(1f)) {
                Text(if (addsGuardian) title(bundle) + ": " + bundle.items.first().request.subjectName.orEmpty() else title(bundle), fontWeight = FontWeight.Bold, color = Color.White)
                if (bundle.isSharing) {
                    val nameOf = bundle.names(contacts, selfId)
                    Line(bundle.items.joinToString(", ") { it.dataNames() })
                    if (bundle.groupId != null) Small(stringResource(R.string.child_request_seen_by, bundle.people(nameOf)))
                    bundle.common { it.scope }?.let { Small(stringResource(R.string.child_request_period, Labels.scope(it))) }
                    ActivityDetailsNote(bundle)
                }
                // Stejná poznámka u víc druhů dat se řekne jednou, s jejich jmény.
                bundle.items.map { byItem.getValue(it.requestId) }.groupBy { approvalNotes(it, contacts, addsGuardian) }.forEach { (notes, rows) ->
                    val which = if (rows.size == bundle.items.size) "" else rows.joinToString(", ") { it.item.dataNames() } + ": "
                    notes.forEach { (text, color) -> Small(which + text, color) }
                }
            }
            when {
                !addsGuardian -> TextButton(onClick = { ending = bundle }) { Text(stringResource(R.string.ui_odvolat), color = Rose) }
                // Nobody is shown as a parent on the word of the child's phone alone.
                byItem.getValue(bundle.items.first().requestId).proof == DecisionProof.UNVERIFIED -> StatusChip(stringResource(R.string.consent_guardian_unverified_chip), Amber)
                else -> StatusChip(tr("Rodič", "Parent"), Teal)
            }
        }
    }
}

/** Audit 9 (24): how an approval is known, and what the child's phone reported about it since. */
@Composable
private fun approvalNotes(approval: GuardianApproval, contacts: List<ContactRow>, addsGuardian: Boolean): List<Pair<String, Color>> {
    val who = coGuardianLabel(approval.approverId, approval.item, contacts)
    return listOfNotNull(
        when (approval.proof) {
            DecisionProof.OWN -> null
            DecisionProof.VERIFIED -> tr("Schválil(a): $who", "Approved by: $who") to Sky
            DecisionProof.UNVERIFIED ->
                stringResource(if (approval.afterOwnRefusal) R.string.consent_guardian_claim_after_own_refusal else R.string.consent_guardian_reported_approved, who) to Amber
        },
        if (approval.afterOwnRefusal && !addsGuardian) stringResource(R.string.consent_guardian_can_revoke_hint) to Amber else null,
        if (approval.reportedVoid) {
            stringResource(if (addsGuardian) R.string.consent_guardian_add_reported_void else R.string.consent_guardian_own_reported_void) to Amber
        } else {
            null
        },
    )
}

/** Odvolání celého balíku, nebo jen některých druhů dat. */
@Composable
private fun RevokeDialog(sl: ServiceLocator, bundle: ConsentBundle, title: String, onNotice: (String) -> Unit, onDismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    var kept by remember(bundle.key) { mutableStateOf(emptySet<String>()) }
    val ends = bundle.items.filter { it.permissionId !in kept }
    ConfirmDialog(
        title = tr("Odvolat souhlas?", "Withdraw consent?"),
        text = title + ". " + stringResource(R.string.child_revoke_text) + " " + Labels.DELIVERED_DATA_NOTE,
        confirmLabel = tr("Odvolat", "Withdraw"),
        danger = true,
        enabled = ends.isNotEmpty(),
        more = {
            if (bundle.items.size > 1) bundle.items.forEach { item ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(item.permissionId !in kept, { on -> kept = if (on) kept - item.permissionId else kept + item.permissionId })
                    Line(item.dataNames())
                }
            }
        },
        onConfirm = {
            onDismiss()
            scope.launch {
                val res = withContext(Dispatchers.IO) { ends.map { sl.shareService.revokeConsent(it.request.childId, it.permissionId) } }
                onNotice(
                    res.firstOrNull { it.isFailure }?.let { it.exceptionOrNull()?.message ?: tr("Odvolání se nepodařilo.", "Revoking failed.") }
                        ?: tr("Souhlas byl odvolán.", "The consent was revoked."),
                )
            }
        },
        onDismiss = onDismiss,
    )
}
