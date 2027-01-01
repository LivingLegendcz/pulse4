@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package app.pulse4.android.ui

import app.pulse4.domain.runCatchingCancellable
import app.pulse4.android.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.FamilyRestroom
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material.icons.outlined.QrCode
import androidx.compose.material.icons.outlined.Security
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.pulse4.android.data.ContactRow
import app.pulse4.android.di.CircleInvite
import app.pulse4.android.di.ConsentItem
import app.pulse4.android.di.ConsentRole
import app.pulse4.android.di.ConsentUiState
import app.pulse4.android.di.ServiceLocator
import app.pulse4.android.di.UNCHECKED_CONTACT
import app.pulse4.android.di.unchecked
import app.pulse4.domain.tr
import app.pulse4.sharing.AgeProfile
import app.pulse4.sharing.AgeState
import app.pulse4.sharing.ConsentStatus
import app.pulse4.sharing.ConsentSubject
import app.pulse4.sharing.ConsentVerdict
import app.pulse4.sharing.DecisionProof
import app.pulse4.sharing.FamilyLink
import app.pulse4.sharing.FamilyLinkStatus
import app.pulse4.sharing.Group
import app.pulse4.sharing.MembershipAction
import app.pulse4.sync.Wire
import app.pulse4.ui.ConsentDiff
import app.pulse4.ui.Labels
import app.pulse4.ui.ParentLinkPhase
import app.pulse4.ui.ParentLinkStatus
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// ---------------------------------------------------------------------------------------------------------------------
// Shared helpers
// ---------------------------------------------------------------------------------------------------------------------

private val CardBg = Color(0xFF0A101B)
private val Muted = Color(0xFF94A3B8)
private val Soft = Color(0xFFCBD5E1)
private val Teal = Color(0xFF2DD4BF)
private val Sky = Color(0xFF38BDF8)
private val Amber = Color(0xFFF59E0B)
private val Green = Color(0xFF10B981)
private val Rose = Color(0xFFF43F5E)

internal fun resolveGuardianDisplayName(
    id: String,
    contactsById: Map<String, ContactRow>,
    fallbackNames: Map<String, String> = emptyMap(),
): String {
    contactsById[id]?.displayName?.takeIf { it.isNotBlank() }?.let { return it }
    val hint = fallbackNames[id]?.trim()?.takeIf { it.isNotBlank() }
    return if (hint != null) tr("$hint (kontakt dítěte · …${id.takeLast(4)})", "$hint (child's contact · …${id.takeLast(4)})")
    else tr("Neznámý kontakt …${id.takeLast(4)}", "Unknown contact …${id.takeLast(4)}")
}

private fun nameResolver(
    contacts: List<ContactRow>,
    fallbackNames: Map<String, String> = emptyMap(),
): (String) -> String {
    val byId = contacts.associateBy { it.identity }
    return { id -> resolveGuardianDisplayName(id, byId, fallbackNames) }
}

private const val CO_GUARDIAN_NOTICE_WINDOW_MS = 7L * 24 * 3600 * 1000

/**
 * Nedávná rozhodnutí druhého rodiče (schváleno / zamítnuto v posledních 7 dnech), u žádostí adresovaných i tomuto
 * rodiči – aby druhý rodič viděl jasné „už rozhodl(a) …“ místo zmizelé nebo zaseknuté žádosti.
 *
 * Audit 9 (24): only decisions that this phone verified ([DecisionProof.VERIFIED]: signed by a guardian it knows).
 * What only the child's phone says is listed apart ([recentUnverifiedReports]).
 */
internal fun recentCoGuardianDecisions(
    items: List<ConsentItem>,
    selfId: String,
    nowMs: Long,
): List<ConsentItem> = items
    .filter { item ->
        val dec = item.decision
        item.role == ConsentRole.GUARDIAN_IN &&
            (item.status == ConsentStatus.APPROVED || item.status == ConsentStatus.REJECTED) &&
            dec != null &&
            dec.guardianId != selfId &&
            item.proof == DecisionProof.VERIFIED &&
            selfId in item.request.guardianIds &&
            (nowMs - (item.decidedAtMs ?: dec.decidedAtMs)) in 0..CO_GUARDIAN_NOTICE_WINDOW_MS
    }
    .sortedByDescending { it.decidedAtMs ?: it.decision?.decidedAtMs ?: it.createdAtMs }
    .take(5)

internal fun coGuardianDeciderLabel(
    item: ConsentItem,
    contacts: List<ContactRow>,
): String = coGuardianLabel(item.decision?.guardianId, item, contacts)

/** The name of [guardianId] next to a request: this phone's own contact name, else the child's hint, marked as such. */
internal fun coGuardianLabel(guardianId: String?, item: ConsentItem, contacts: List<ContactRow>): String {
    // Audit 2026-12-22 (9, finding 15): a name the child's phone gave is marked as the child's and carries the id, the
    // same as everywhere else a guardian is named from the child's hint.
    val local = contacts.firstOrNull { it.identity == guardianId }?.displayName?.takeIf { it.isNotBlank() }
    return when {
        guardianId == null -> tr("druhý rodič", "the other parent")
        local != null -> local
        item.request.displayNames[guardianId].isNullOrBlank() -> tr("druhý rodič …${guardianId.takeLast(4)}", "the other parent …${guardianId.takeLast(4)}")
        else -> resolveGuardianDisplayName(guardianId, emptyMap(), item.request.displayNames)
    }
}

/** Audit 9 (24): what the child's phone says another guardian decided, shown as that phone's word and nothing more. */
@Suppress("FunctionNaming")
@Composable
private fun UnverifiedClaimNote(item: ConsentItem, contacts: List<ContactRow>) {
    val claim = item.unverifiedClaim ?: return
    val who = coGuardianLabel(claim.guardianId, item, contacts)
    val text = if (claim.verdict == ConsentVerdict.APPROVED) R.string.consent_guardian_claim_approved else R.string.consent_guardian_claim_rejected
    Spacer(Modifier.height(4.dp))
    Text(stringResource(text, who), style = MaterialTheme.typography.labelSmall, color = Amber)
    Text(stringResource(R.string.consent_guardian_how_to_verify), style = MaterialTheme.typography.labelSmall, color = Muted)
}

/** Audit 9 (24): a few recent rows under one heading, each with the request and one line of explanation. */
@Suppress("FunctionNaming")
@Composable
private fun ReportedRowsPanel(
    title: String,
    rows: List<ConsentItem>,
    contacts: List<ContactRow>,
    nameOf: (String) -> String,
    line: @Composable (ConsentItem) -> String,
) {
    if (rows.isEmpty()) return
    PanelCard(Amber.copy(alpha = 0.35f)) {
        Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.ExtraBold, color = Color.White)
        rows.forEach { item ->
            val itemNameOf = remember(item.requestId, item.request.displayNames, contacts) {
                nameResolver(contacts, item.request.displayNames)
            }
            val d = remember(item.requestId, item.request.displayNames, contacts) {
                ConsentDiff.describe(item.request, itemNameOf, planNameOf = { tr("tréninkový plán", "training plan") })
            }
            Spacer(Modifier.height(8.dp))
            Text("${nameOf(item.request.childId)}: ${d.title}", fontWeight = FontWeight.Bold, color = Color.White)
            Text(line(item), style = MaterialTheme.typography.labelSmall, color = Soft)
        }
    }
}

private fun formatDateTime(ms: Long): String =
    DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(ms))

@Composable
private fun rememberSelfId(sl: ServiceLocator): String? {
    val self by io(Unit) { sl.bridge.ensureStarted().deliveryHash }
    return self
}

@Composable
private fun rememberFamilyLinks(sl: ServiceLocator): List<FamilyLink> {
    val rows by remember(sl) { sl.db.familyLinks().all() }.collectAsStateWithLifecycle(emptyList())
    return remember(rows) {
        rows.mapNotNull { runCatchingCancellable { Wire.json.decodeFromString(FamilyLink.serializer(), it.json) }.getOrNull() }
    }
}

@Composable
private fun rememberConsentItems(sl: ServiceLocator): List<ConsentItem> {
    val flow = remember(sl) { sl.shareService.consentItems() }
    val items by flow.collectAsStateWithLifecycle(emptyList())
    return items
}

@Composable
private fun rememberInbox(sl: ServiceLocator): List<ConsentItem> {
    val flow = remember(sl) { sl.shareService.pendingGuardianInbox() }
    val items by flow.collectAsStateWithLifecycle(emptyList())
    return items
}

@Composable
private fun rememberContacts(sl: ServiceLocator): List<ContactRow> {
    val contacts by remember(sl) { sl.db.contacts().all() }.collectAsStateWithLifecycle(emptyList())
    return contacts
}

/**
 * The device-local onboarding gate; `null` until the first read finished (a short splash is shown meanwhile).
 * Fail-closed (Audit Low): a read error never grants ADULT and is not "age not declared" either; the last known
 * state stays and the gate is read again ([OnboardingReads]).
 */
@Composable
internal fun rememberOnboardingState(sl: ServiceLocator): State<OnboardingRead?> =
    produceState<OnboardingRead?>(initialValue = null) {
        OnboardingReads.of(sl.shareService.onboardingState).collect { value = it }
    }

internal fun consentUiLabel(s: ConsentUiState): String? = when (s) {
    ConsentUiState.NOT_REQUIRED -> null
    ConsentUiState.GRANDFATHERED -> tr("Dosavadní sdílení", "Sharing so far")
    ConsentUiState.NEEDS_APPROVAL -> tr("Vyžaduje schválení", "Needs approval")
    ConsentUiState.WAITING -> tr("Čeká na rodiče", "Waiting for a parent")
    ConsentUiState.APPROVED -> tr("Schváleno rodičem", "Approved by a parent")
    ConsentUiState.REJECTED -> tr("Zamítnuto", "Rejected")
    ConsentUiState.EXPIRED -> tr("Vypršelo", "Expired")
    ConsentUiState.REVOKED -> tr("Odvoláno", "Revoked")
}

private fun consentUiColor(s: ConsentUiState): Color = when (s) {
    ConsentUiState.NOT_REQUIRED -> Muted
    ConsentUiState.GRANDFATHERED, ConsentUiState.NEEDS_APPROVAL -> Amber
    ConsentUiState.WAITING -> Sky
    ConsentUiState.APPROVED -> Green
    ConsentUiState.REJECTED, ConsentUiState.REVOKED -> Rose
    ConsentUiState.EXPIRED -> Muted
}

/** Small status badge (nothing for ADULT, where no approval is involved). */
@Composable
internal fun ConsentStateChip(state: ConsentUiState?, modifier: Modifier = Modifier) {
    val label = state?.let(::consentUiLabel) ?: return
    val color = consentUiColor(state)
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(8.dp))
            .background(color.copy(alpha = 0.16f))
            .padding(horizontal = 8.dp, vertical = 4.dp),
    ) {
        Text(label, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold, color = color)
    }
}

@Composable
private fun StatusChip(text: String, color: Color) {
    Box(
        Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(color.copy(alpha = 0.16f))
            .padding(horizontal = 8.dp, vertical = 4.dp),
    ) {
        Text(text, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold, color = color)
    }
}

@Composable
private fun PanelCard(accent: Color = Color(0xFF232A3B), content: @Composable () -> Unit) {
    Card(
        shape = RoundedCornerShape(18.dp),
        border = BorderStroke(1.dp, accent),
        colors = CardDefaults.cardColors(containerColor = CardBg),
        modifier = Modifier.fillMaxWidth().padding(vertical = 5.dp),
    ) {
        Column(Modifier.padding(14.dp)) { content() }
    }
}

@Composable
private fun ConfirmDialog(
    title: String,
    text: String,
    confirmLabel: String,
    danger: Boolean = false,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = CardBg,
        titleContentColor = Color.White,
        textContentColor = Soft,
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.WarningAmber, contentDescription = null, tint = Amber, modifier = Modifier.size(22.dp))
                Spacer(Modifier.width(8.dp))
                Text(title, fontWeight = FontWeight.ExtraBold)
            }
        },
        text = { DialogText(text, style = MaterialTheme.typography.bodySmall) },
        confirmButton = {
            Button(
                onClick = onConfirm,
                colors = if (danger) ButtonDefaults.buttonColors(containerColor = Rose) else ButtonDefaults.buttonColors(),
            ) { Text(confirmLabel, fontWeight = FontWeight.Bold) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.ui_zrusit), color = Muted) } },
    )
}

@Composable
private fun NoticeText(text: String?) {
    if (text == null) return
    Spacer(Modifier.height(6.dp))
    Text(text, style = MaterialTheme.typography.bodySmall, color = Teal)
}

// ---------------------------------------------------------------------------------------------------------------------
// First run: "Kdo bude aplikaci používat?"
// ---------------------------------------------------------------------------------------------------------------------

/**
 * Neutrální zjištění věku (Google Play Families): volné zadání data narození, nic předvyplněného a žádné
 * vysvětlování, co z odpovědi plyne. Datum se jen přepočte na stávající stav ADULT/MINOR.
 */
@Composable
internal fun FirstRunAgeScreen(sl: ServiceLocator) {
    // Review G-01: nový telefon může místo nastavení převzít identitu ze zálohy starého telefonu.
    IdentityMoveInHost(sl) { BirthDateEntryScreen(sl, correction = false) }
}

// ---------------------------------------------------------------------------------------------------------------------
// Child: waiting-for-parent gate
// ---------------------------------------------------------------------------------------------------------------------

@Composable
internal fun ChildGateScreen(sl: ServiceLocator) {
    var notice by remember { mutableStateOf<String?>(null) }
    var correcting by remember { mutableStateOf(false) }
    var movingIn by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    val links = rememberFamilyLinks(sl)
    val everVerified by io(links) { sl.settings.ageProfileManager.guardianLinkEverVerified() }
    val corrections by io(links to correcting) { sl.settings.birthDateCorrections() }
    val correctionRejected = stringResource(R.string.play_birth_correct_rejected)

    // Oprava překlepu v datu narození: stejné neutrální zadání jako při prvním spuštění, žádné „jsem dospělý".
    if (correcting) {
        BirthDateEntryScreen(
            sl = sl,
            correction = true,
            onCancel = { correcting = false },
            onDone = { outcome ->
                correcting = false
                if (outcome == BirthDateOutcome.REJECTED) notice = correctionRejected
            },
        )
        return
    }
    if (movingIn) {
        IdentityMoveInScreen(sl, onBack = { movingIn = false })
        return
    }

    Column(
        Modifier.fillMaxSize().systemBarsPadding().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 20.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Outlined.Security, contentDescription = null, tint = Amber, modifier = Modifier.size(28.dp))
            Spacer(Modifier.width(10.dp))
            Text(stringResource(R.string.ui_cekame_na_rodice),
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.ExtraBold,
                color = Color.White,
            )
        }
        Spacer(Modifier.height(10.dp))
        Text(
            tr(
                "Aplikace je zamčená, protože je určena pro dítě do 18 let. Dokud rodič nebo zákonný zástupce nepotvrdí propojení, ",
                "The app is locked because it is meant for a child under 18. Until a parent or legal guardian confirms the link, ",
            ) +
                tr(
                    "nelze připojit zdroje dat, zobrazit metriky ani vytvářet kruhy a sdílení. ",
                    "you cannot connect data sources, view metrics or create circles and sharing. ",
                ) +
                tr(
                    "Spárujte zařízení rodiče, pošlete mu žádost a počkejte na jeho potvrzení.",
                    "Pair the parent's device, send them a request and wait for their confirmation.",
                ),
            style = MaterialTheme.typography.bodyMedium,
            color = Soft,
        )
        Spacer(Modifier.height(12.dp))
        // H2-01: rodič, který naskenoval kód dítěte, se tu ukáže jako žádost o spárování
        PairingRequestsSection(sl, Modifier.padding(bottom = 12.dp))
        ParentLinksPanel(sl = sl, gated = true)
        NoticeText(notice)
        BirthDateCorrectionEntry(everVerified, corrections) { correcting = true }
        IdentityMoveInLink { movingIn = true }
    }
}

// ---------------------------------------------------------------------------------------------------------------------
// Child: "Moji rodiče" (also used by the gate)
// ---------------------------------------------------------------------------------------------------------------------

@Composable
internal fun ParentLinksPanel(sl: ServiceLocator, gated: Boolean, onNotice: ((String) -> Unit)? = null) {
    val scope = rememberCoroutineScope()
    val selfId = rememberSelfId(sl)
    val links = rememberFamilyLinks(sl)
    val contacts = rememberContacts(sl)
    val markers by remember(sl) { sl.db.pendingRequests().all() }.collectAsStateWithLifecycle(emptyList())
    val consents = rememberConsentItems(sl)
    val nameOf = remember(contacts) { nameResolver(contacts) }

    var showPairing by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    var selectedContact by remember { mutableStateOf<String?>(null) }
    var cancelTarget by remember { mutableStateOf<FamilyLink?>(null) }
    var localNotice by remember { mutableStateOf<String?>(null) }
    fun say(msg: String) { localNotice = msg; onNotice?.invoke(msg) }

    if (showPairing) PairingModalDialog(sl = sl, onDismiss = { showPairing = false }, waitingForParent = gated)

    val me = selfId ?: return
    val mine = links.filter { it.childId == me && it.childAgeProfile == AgeProfile.MINOR }
    val verified = mine.filter { it.status == FamilyLinkStatus.VERIFIED }
    val pending = mine.filter { it.status == FamilyLinkStatus.PENDING }
    val rejected = if (gated) mine.filter { it.status == FamilyLinkStatus.REJECTED } else emptyList()
    val awaitingMarkers = markers.filter { it.kind == "GUARDIAN_LINK_AWAITING_ADD" && it.status == "AWAITING" }.map { it.id }.toSet()
    val addPendingFor = consents.filter {
        it.role == ConsentRole.CHILD_OUT && it.subject == ConsentSubject.GUARDIAN_ADD && it.status == ConsentStatus.PENDING
    }.map { it.subjectId }.toSet()

    cancelTarget?.let { link ->
        ConfirmDialog(
            title = tr("Zrušit žádost?", "Cancel the request?"),
            text = tr(
                "Žádost pro ${nameOf(link.parentId)} se zruší. Rodiči se pošle upozornění o zrušení.",
                "The request for ${nameOf(link.parentId)} will be cancelled. The parent gets a notice about the cancellation.",
            ),
            confirmLabel = tr("Zrušit žádost", "Cancel request"),
            danger = true,
            onConfirm = {
                cancelTarget = null
                scope.launch {
                    val res = withContext(Dispatchers.IO) { sl.shareService.revokeFamilyLink(link.id) }
                    say(res.fold({ tr("Žádost byla zrušena.", "The request was cancelled.") }, { it.message ?: tr("Žádost se nepodařilo zrušit.", "The request could not be cancelled.") }))
                }
            },
            onDismiss = { cancelTarget = null },
        )
    }

    PanelCard(Teal.copy(alpha = 0.45f)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Outlined.FamilyRestroom, contentDescription = null, tint = Teal, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text(stringResource(R.string.ui_moji_rodice), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.ExtraBold, color = Color.White)
        }
        Spacer(Modifier.height(6.dp))
        if (mine.none { it.status != FamilyLinkStatus.REVOKED && it.status != FamilyLinkStatus.REJECTED }) {
            Text(stringResource(R.string.ui_zatim_nemate_zadneho_rodice), style = MaterialTheme.typography.bodySmall, color = Muted)
        }
        (verified + pending + rejected).forEach { link ->
            val phase = ParentLinkStatus.phase(
                status = link.status,
                initiatedByChild = link.initiator == me,
                hasVerifiedGuardians = verified.isNotEmpty(),
                awaitingGuardianAdd = "gadd-await-${link.id}" in awaitingMarkers,
                guardianAddPending = link.parentId in addPendingFor,
            )
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.Person, contentDescription = null, tint = Teal, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Column(Modifier.weight(1f)) {
                    Text(nameOf(link.parentId), fontWeight = FontWeight.Bold, color = Color.White)
                    Text(
                        ParentLinkStatus.label(phase),
                        style = MaterialTheme.typography.labelSmall,
                        color = if (phase == ParentLinkPhase.VERIFIED) Green else Muted,
                    )
                }
            }
            when (phase) {
                ParentLinkPhase.WAITING_FOR_PARENT, ParentLinkPhase.WAITING_FOR_PARENT_AND_GUARDIAN -> {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 4.dp)) {
                        OutlinedButton(onClick = {
                            scope.launch {
                                val ok = withContext(Dispatchers.IO) { sl.shareService.resendFamilyLinkRequest(link.id) }
                                say(if (ok) tr("Žádost byla odeslána znovu.", "The request was sent again.") else tr("Žádost se nepodařilo odeslat.", "The request could not be sent."))
                            }
                        }) { Text(stringResource(R.string.ui_odeslat_znovu)) }
                        TextButton(onClick = { cancelTarget = link }) { Text(stringResource(R.string.ui_zrusit_zadost), color = Rose) }
                    }
                    ButtonNote(stringResource(R.string.note_parent_resend))
                }
                ParentLinkPhase.WAITING_FOR_EXISTING_GUARDIAN ->
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        // Review B-06: the request to the existing guardian can be sent again (it expired or was refused).
                        TextButton(onClick = {
                            scope.launch {
                                val res = withContext(Dispatchers.IO) {
                                    contacts.firstOrNull { it.identity == link.parentId }?.let { sl.shareService.requestGuardianAdd(it) }
                                }
                                say(res?.fold({ tr("Žádost byla odeslána znovu.", "The request was sent again.") }, { it.message ?: tr("Žádost se nepodařilo odeslat.", "The request could not be sent.") }) ?: tr("Kontakt nenalezen.", "Contact not found."))
                            }
                        }) { Text(stringResource(R.string.consent_ask_guardian_again)) }
                        TextButton(onClick = { cancelTarget = link }) { Text(stringResource(R.string.ui_zrusit_zadost), color = Rose) }
                    }
                ParentLinkPhase.INVITED_BY_PARENT -> {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 4.dp)) {
                        Button(
                            onClick = {
                                scope.launch {
                                    val res = withContext(Dispatchers.IO) { sl.shareService.respondFamilyLink(link.id, accept = true) }
                                    say(if (res != null) tr("Rodič byl potvrzen.", "The parent was confirmed.")
                                        else if (contacts.any { it.identity == link.parentId && it.unchecked }) UNCHECKED_CONTACT
                                        else tr("Žádost se nepodařilo potvrdit.", "The request could not be confirmed."))
                                }
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = Green),
                        ) { Text(stringResource(R.string.ui_potvrdit), fontWeight = FontWeight.Bold) }
                        OutlinedButton(onClick = {
                            scope.launch {
                                val res = withContext(Dispatchers.IO) { sl.shareService.respondFamilyLink(link.id, accept = false) }
                                say(if (res != null) tr("Žádost byla odmítnuta.", "The request was declined.") else tr("Žádost se nepodařilo odmítnout.", "The request could not be declined."))
                            }
                        }) { Text(stringResource(R.string.ui_odmitnout), color = Rose) }
                    }
                    ButtonNote(stringResource(R.string.note_parent_confirm))
                }
                // A verified link can be removed only by the parent; the child gets no remove action.
                ParentLinkPhase.VERIFIED -> Text(
                    ParentLinkStatus.VERIFIED_REMOVAL_HINT,
                    style = MaterialTheme.typography.labelSmall,
                    color = Muted,
                    modifier = Modifier.padding(top = 2.dp),
                )
                else -> Unit
            }
        }

        // add a (further) parent
        val takenIds = (verified + pending).map { it.parentId }.toSet()
        val candidates = contacts.filter { it.identity !in takenIds && it.identity != me }
        Spacer(Modifier.height(14.dp))
        Text(
            if (verified.isEmpty()) tr("Přidat rodiče", "Add parent") else tr("Přidat dalšího rodiče", "Add another parent"),
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.Bold,
            color = Color.White,
        )
        if (verified.isNotEmpty()) {
            Text(stringResource(R.string.ui_dalsi_rodic_musi_zadost_potvrdit_na),
                style = MaterialTheme.typography.labelSmall,
                color = Muted,
            )
        }
        Spacer(Modifier.height(6.dp))
        if (candidates.isEmpty()) {
            Text(stringResource(R.string.ui_nejdriv_sparujte_zarizeni_rodice_pres_qr),
                style = MaterialTheme.typography.bodySmall,
                color = Soft,
            )
            AddContactButton()
        } else {
            Text(stringResource(R.string.ui_vyberte_sparovany_kontakt), style = MaterialTheme.typography.labelMedium, color = Soft)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                candidates.forEach { c ->
                    FilterChip(
                        selected = selectedContact == c.identity,
                        onClick = { selectedContact = c.identity },
                        leadingIcon = { Icon(Icons.Outlined.Person, contentDescription = null, modifier = Modifier.size(16.dp)) },
                        label = { Text(c.displayName) },
                    )
                }
            }
            Spacer(Modifier.height(6.dp))
            Button(
                enabled = selectedContact != null,
                onClick = {
                    val contact = candidates.firstOrNull { it.identity == selectedContact } ?: return@Button
                    scope.launch {
                        val res = withContext(Dispatchers.IO) { sl.shareService.sendChildFamilyLinkRequest(contact) }
                        selectedContact = null
                        say(
                            res.fold(
                                { tr(
                                    "Žádost odeslána (${contact.displayName}). Čeká na potvrzení rodiče.",
                                    "Request sent (${contact.displayName}). Waiting for the parent to confirm.",
                                ) },
                                { it.message ?: tr("Žádost se nepodařilo odeslat.", "The request could not be sent.") },
                            ),
                        )
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            ) { Text(stringResource(R.string.ui_odeslat_zadost_rodici), fontWeight = FontWeight.Bold) }
            ButtonNote(stringResource(R.string.note_parent_send))
        }
        Spacer(Modifier.height(6.dp))
        OutlinedButton(
            onClick = { showPairing = true },
            border = BorderStroke(1.dp, Teal.copy(alpha = 0.7f)),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Icon(Icons.Outlined.QrCode, contentDescription = null, tint = Teal, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(6.dp))
            Text(stringResource(R.string.ui_sparovat_zarizeni_rodice_qr), color = Teal)
        }
        ButtonNote(stringResource(R.string.note_parent_pair))
        if (onNotice == null) NoticeText(localNotice)
    }
}

// ---------------------------------------------------------------------------------------------------------------------
// Child: my requests to the parents (waiting / rejected / expired / revoked)
// ---------------------------------------------------------------------------------------------------------------------

@Composable
internal fun ChildRequestsSection(sl: ServiceLocator, groupId: String? = null, onNotice: (String) -> Unit = {}) {
    val scope = rememberCoroutineScope()
    val contacts = rememberContacts(sl)
    val items = rememberConsentItems(sl)
    val ageState by sl.settings.ageStateFlow.collectAsStateWithLifecycle()
    val nameOf = remember(contacts) { nameResolver(contacts) }
    if (ageState == AgeState.ADULT) return

    val now = System.currentTimeMillis()
    val mine = items.filter { it.role == ConsentRole.CHILD_OUT && it.subject != ConsentSubject.GUARDIAN_ADD }
        .filter { groupId == null || it.request.groupId == groupId || it.subjectId == groupId }
    val waiting = mine.filter { it.status == ConsentStatus.PENDING && it.expiresAtMs >= now }
    val settledSubjects = mine.filter {
        (it.status == ConsentStatus.PENDING && it.expiresAtMs >= now) || it.status == ConsentStatus.APPROVED
    }.map { it.subject to it.subjectId }.toSet()
    val failed = mine.filter {
        (it.status == ConsentStatus.REJECTED || it.status == ConsentStatus.EXPIRED || it.status == ConsentStatus.REVOKED ||
            (it.status == ConsentStatus.PENDING && it.expiresAtMs < now)) && (it.subject to it.subjectId) !in settledSubjects
    }.groupBy { it.subject to it.subjectId }.values.map { rows -> rows.maxBy { it.createdAtMs } }
        .sortedByDescending { it.createdAtMs }.take(5)
    if (waiting.isEmpty() && failed.isEmpty()) return
    // Review B-09: a request the guardian's phone refused gets a hint instead of waiting without a word.
    val refused by produceState(emptySet<String>(), items) {
        value = withContext(Dispatchers.IO) { runCatchingCancellable { sl.shareService.consentRequestsRefused() }.getOrDefault(emptySet()) }
    }

    PanelCard(Sky.copy(alpha = 0.4f)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Outlined.Security, contentDescription = null, tint = Sky, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text(stringResource(R.string.ui_moje_zadosti_rodicum), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.ExtraBold, color = Color.White)
        }
        (waiting + failed).forEach { item ->
            val itemNameOf = remember(item.requestId, item.request.displayNames, contacts) {
                nameResolver(contacts, item.request.displayNames)
            }
            val d = remember(item.requestId, item.request.displayNames, contacts) { ConsentDiff.describe(item.request, itemNameOf) }
            val state = when {
                item.status == ConsentStatus.PENDING && item.expiresAtMs >= now -> ConsentUiState.WAITING
                item.status == ConsentStatus.REJECTED -> ConsentUiState.REJECTED
                item.status == ConsentStatus.REVOKED -> ConsentUiState.REVOKED
                else -> ConsentUiState.EXPIRED
            }
            Spacer(Modifier.height(10.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(d.title, fontWeight = FontWeight.Bold, color = Color.White)
                    Text(d.headline, style = MaterialTheme.typography.labelSmall, color = Muted)
                }
                ConsentStateChip(state)
            }
            DiffLines(d.lines)
            if (state == ConsentUiState.WAITING && item.requestId in refused) {
                Text(stringResource(R.string.consent_request_refused_hint), style = MaterialTheme.typography.labelSmall, color = Amber)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (state == ConsentUiState.WAITING) {
                    TextButton(onClick = {
                        scope.launch {
                            val ok = withContext(Dispatchers.IO) { sl.shareService.withdrawConsentRequest(item.requestId) }
                            onNotice(if (ok) tr("Žádost byla stažena.", "The request was withdrawn.") else tr("Žádost už nelze stáhnout.", "The request can no longer be withdrawn."))
                        }
                    }) { Text(stringResource(R.string.ui_stahnout_zadost), color = Rose) }
                } else if (item.subject == ConsentSubject.SHARE_GRANT && item.proposedGrant != null) {
                    TextButton(onClick = {
                        scope.launch {
                            val res = withContext(Dispatchers.IO) { sl.shareService.requestGuardianConsent(item.proposedGrant) }
                            onNotice(res.fold({ tr("Žádost byla odeslána znovu.", "The request was sent again.") }, { it.message ?: tr("Žádost se nepodařilo odeslat.", "The request could not be sent.") }))
                        }
                    }) { Text(stringResource(R.string.ui_pozadat_znovu), color = Sky) }
                }
            }
        }
        Spacer(Modifier.height(6.dp))
        Text(Labels.DELIVERED_DATA_NOTE, style = MaterialTheme.typography.labelSmall, color = Muted)
    }
}

@Composable
private fun DiffLines(lines: List<ConsentDiff.Line>) {
    lines.forEach { line ->
        val color = when (line.kind) {
            ConsentDiff.Kind.ADDED -> Color(0xFF34D399)
            ConsentDiff.Kind.REMOVED -> Amber
            ConsentDiff.Kind.CHANGED -> Sky
            ConsentDiff.Kind.INFO -> Muted
        }
        val prefix = when (line.kind) {
            ConsentDiff.Kind.ADDED -> "+ "
            ConsentDiff.Kind.REMOVED -> "− "
            ConsentDiff.Kind.CHANGED -> "~ "
            ConsentDiff.Kind.INFO -> ""
        }
        Text("$prefix${line.label}: ${line.text}", style = MaterialTheme.typography.bodySmall, color = color)
    }
}

// ---------------------------------------------------------------------------------------------------------------------
// Child: circles - state chips and parked invitations
// ---------------------------------------------------------------------------------------------------------------------

@Composable
internal fun CircleConsentSection(sl: ServiceLocator, onNotice: (String) -> Unit = {}) {
    val scope = rememberCoroutineScope()
    val ageState by sl.settings.ageStateFlow.collectAsStateWithLifecycle()
    if (ageState == AgeState.ADULT) return
    val selfId = rememberSelfId(sl)
    val groupRows by remember(sl) { sl.db.grants().groups() }.collectAsStateWithLifecycle(emptyList())
    val pendingRows by remember(sl) { sl.db.pendingRequests().all() }.collectAsStateWithLifecycle(emptyList())
    val contacts = rememberContacts(sl)
    val stateFlow = remember(sl) { sl.shareService.consentStateByCircle() }
    val states by stateFlow.collectAsStateWithLifecycle(emptyMap())
    val nameOf = remember(contacts) { nameResolver(contacts) }
    val groups = remember(groupRows) {
        groupRows.mapNotNull { runCatchingCancellable { Wire.json.decodeFromString(Group.serializer(), it.json) }.getOrNull() }.filter { !it.dissolved }
    }
    val invites by produceState(emptyList<CircleInvite>(), pendingRows) {
        value = withContext(Dispatchers.IO) { runCatchingCancellable { sl.shareService.circleInvites() }.getOrDefault(emptyList()) }
    }
    val me = selfId ?: return
    // Review B-01: one row per circle; a circle whose change waits for the guardian is asked about by its newest copy.
    val rows = app.pulse4.ui.CircleConsentRows.build(
        me, groups, invites.map { app.pulse4.ui.CircleConsentRows.Waiting(it.group, it.fromId) },
        states.filterValues { it == ConsentUiState.REVOKED }.keys,
    )
    if (rows.isEmpty()) return
    val sentText = stringResource(R.string.consent_circle_request_sent)
    val failedText = stringResource(R.string.consent_circle_request_failed)

    PanelCard(Amber.copy(alpha = 0.4f)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Outlined.Security, contentDescription = null, tint = Amber, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text(stringResource(R.string.ui_kruhy_a_souhlas_rodice), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.ExtraBold, color = Color.White)
        }
        Text(stringResource(R.string.ui_do_kruhu_muzete_vstoupit_nebo_ho),
            style = MaterialTheme.typography.labelSmall,
            color = Muted,
        )
        rows.forEach { row ->
            CircleConsentRow(row, states[row.group.id], me, nameOf) { action ->
                scope.launch {
                    val res = withContext(Dispatchers.IO) {
                        sl.shareService.requestCircleMembership(row.group, action, inviterId = row.inviterId)
                    }
                    onNotice(res.fold({ sentText }, { it.message ?: failedText }))
                }
            }
        }
    }
}

/** One circle of [CircleConsentSection]: name, what waits, state chip and the request button. */
@Suppress("FunctionNaming")
@Composable
private fun CircleConsentRow(
    row: app.pulse4.ui.CircleConsentRows.Row,
    state: ConsentUiState?,
    me: String,
    nameOf: (String) -> String,
    onAsk: (MembershipAction) -> Unit,
) {
    val group = row.group
    Spacer(Modifier.height(8.dp))
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(group.name, fontWeight = FontWeight.Bold, color = Color.White)
            val note = when (row.kind) {
                app.pulse4.ui.CircleConsentRows.Kind.INVITATION ->
                    row.inviterId?.let { stringResource(R.string.consent_circle_invite_from, nameOf(it)) }
                app.pulse4.ui.CircleConsentRows.Kind.CHANGE_WAITING -> stringResource(R.string.consent_circle_change_waits)
                app.pulse4.ui.CircleConsentRows.Kind.LEFT -> stringResource(R.string.consent_circle_left_by_guardian)
                app.pulse4.ui.CircleConsentRows.Kind.MEMBER -> null
            }
            if (note != null) Text(note, style = MaterialTheme.typography.labelSmall, color = Muted)
        }
        ConsentStateChip(state)
    }
    val needs = state in setOf(ConsentUiState.NEEDS_APPROVAL, ConsentUiState.REJECTED, ConsentUiState.EXPIRED, ConsentUiState.REVOKED)
    if (needs && row.canAsk) {
        // Audit 2026-12: a parked invitation is always a JOIN, shown with its authenticated sender; "creates
        // own circle" only for a circle this device founded and still administers.
        val own = row.inviterId == null && group.ownerId == me && me in group.effectiveAdmins
        TextButton(onClick = { onAsk(if (own) MembershipAction.CREATE else MembershipAction.JOIN) }) {
            Text(stringResource(R.string.ui_pozadat_rodice_o_souhlas), color = Sky, fontWeight = FontWeight.Bold)
        }
    }
}

// ---------------------------------------------------------------------------------------------------------------------
// Guardian: inbox "Žádosti dětí"
// ---------------------------------------------------------------------------------------------------------------------

@Composable
internal fun GuardianInboxSection(sl: ServiceLocator, onNotice: (String) -> Unit = {}) {
    val scope = rememberCoroutineScope()
    val selfId = rememberSelfId(sl)
    val contacts = rememberContacts(sl)
    val inbox = rememberInbox(sl)
    val allItems = rememberConsentItems(sl)
    val nameOf = remember(contacts) { nameResolver(contacts) }
    val recentByOther = remember(allItems, selfId) {
        selfId?.let { recentCoGuardianDecisions(allItems, it, System.currentTimeMillis()) }.orEmpty()
    }
    // Audit 9 (24): what only the child's phone says about another guardian, and requests it reported void.
    val reported = remember(allItems) { recentUnverifiedReports(allItems, System.currentTimeMillis()) }
    val voided = remember(allItems) { recentlyVoidedRequests(allItems, System.currentTimeMillis()) }
    if (listOf(inbox, recentByOther, reported, voided).all { it.isEmpty() }) return

    inbox.forEach { item ->
        val itemNameOf = remember(item.requestId, item.request.displayNames, contacts) {
            nameResolver(contacts, item.request.displayNames)
        }
        val d = remember(item.requestId, item.request.displayNames, contacts, allItems, selfId) {
            ConsentDiff.describeForGuardian(
                item.request,
                approvedBaseline = ownApprovedTerms(allItems, item, selfId),
                ownKeyDigest = ownContactKeyDigest(contacts, item),
                nameOf = itemNameOf,
                planNameOf = { tr("tréninkový plán", "training plan") },
                ownCircleAdmins = ownApprovedCircleAdmins(allItems, item, selfId),
            )
        }
        var details by remember(item.requestId) { mutableStateOf(false) }
        PanelCard(Teal.copy(alpha = 0.5f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.FamilyRestroom, contentDescription = null, tint = Teal, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        "${nameOf(item.request.childId)}: ${d.title}",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.ExtraBold,
                        color = Color.White,
                    )
                    Text(d.headline, style = MaterialTheme.typography.labelSmall, color = Soft)
                }
            }
            UnverifiedClaimNote(item, contacts)
            Spacer(Modifier.height(6.dp))
            DiffLines(d.lines)
            if (!d.firstApproval && d.lines.isEmpty()) {
                Text(stringResource(R.string.ui_zadne_zmeny_oproti_schvalenemu_sdileni), style = MaterialTheme.typography.bodySmall, color = Muted)
            }
            TextButton(onClick = { details = !details }) {
                Text(if (details) tr("Skrýt podrobnosti", "Hide details") else tr("Podrobnosti", "Details"), color = Muted, fontSize = 12.sp)
            }
            if (details) {
                Text(
                    tr(
                        "Žádost platí do ${formatDateTime(item.expiresAtMs)}. Podepíšete ji svým klíčem a dítě její platnost samo ověří. ",
                        "The request is valid until ${formatDateTime(item.expiresAtMs)}. You sign it with your key and the child checks its validity by itself. ",
                    ) +
                        Labels.DELIVERED_DATA_NOTE,
                    style = MaterialTheme.typography.labelSmall,
                    color = Muted,
                )
            }
            Spacer(Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = {
                        scope.launch {
                            val res = withContext(Dispatchers.IO) { sl.shareService.decideConsent(item.requestId, approve = true) }
                            onNotice(res.fold({ tr("Žádost byla schválena.", "The request was approved.") }, { it.message ?: tr("Schválení se nepodařilo.", "Approval failed.") }))
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = Green),
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(Icons.Outlined.Check, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(stringResource(R.string.ui_schvalit), fontWeight = FontWeight.Bold)
                }
                OutlinedButton(
                    onClick = {
                        scope.launch {
                            val res = withContext(Dispatchers.IO) { sl.shareService.decideConsent(item.requestId, approve = false) }
                            onNotice(res.fold({ tr("Žádost byla zamítnuta.", "The request was rejected.") }, { it.message ?: tr("Zamítnutí se nepodařilo.", "Rejection failed.") }))
                        }
                    },
                    border = BorderStroke(1.dp, Rose.copy(alpha = 0.5f)),
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(Icons.Outlined.Close, contentDescription = null, tint = Rose, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(stringResource(R.string.ui_zamitnout), color = Rose)
                }
            }
            ButtonNote(stringResource(R.string.note_consent_decide))
        }
    }

    if (recentByOther.isNotEmpty()) {
        PanelCard(Sky.copy(alpha = 0.35f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.FamilyRestroom, contentDescription = null, tint = Sky, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.ui_vyrizeno_druhym_rodicem),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.ExtraBold,
                    color = Color.White,
                )
            }
            recentByOther.forEach { item ->
                val itemNameOf = remember(item.requestId, item.request.displayNames, contacts) {
                    nameResolver(contacts, item.request.displayNames)
                }
                val d = remember(item.requestId, item.request.displayNames, contacts) {
                    ConsentDiff.describe(item.request, itemNameOf, planNameOf = { tr("tréninkový plán", "training plan") })
                }
                val decider = remember(item.requestId, item.decision, contacts) {
                    coGuardianDeciderLabel(item, contacts)
                }
                val approved = item.status == ConsentStatus.APPROVED
                Spacer(Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            "${nameOf(item.request.childId)}: ${d.title}",
                            fontWeight = FontWeight.Bold,
                            color = Color.White,
                        )
                        val whenText = (item.decidedAtMs ?: item.decision?.decidedAtMs)?.let { " · ${formatDateTime(it)}" }.orEmpty()
                        Text(
                            tr("Už rozhodl(a) $decider$whenText", "Already decided by $decider$whenText"),
                            style = MaterialTheme.typography.labelSmall,
                            color = Soft,
                        )
                    }
                    StatusChip(
                        text = if (approved) tr("Schváleno", "Approved") else tr("Zamítnuto", "Rejected"),
                        color = if (approved) Green else Rose,
                    )
                }
            }
        }
    }
    ReportedRowsPanel(stringResource(R.string.consent_guardian_reported_title), reported, contacts, nameOf) { item ->
        val text = if (item.status == ConsentStatus.APPROVED) R.string.consent_guardian_reported_approved else R.string.consent_guardian_reported_rejected
        stringResource(text, coGuardianDeciderLabel(item, contacts))
    }
    ReportedRowsPanel(stringResource(R.string.consent_guardian_voided_title), voided, contacts, nameOf) {
        stringResource(R.string.consent_guardian_voided_text)
    }
}

/** Number of requests waiting for this guardian (drives the banner and the tab counter). */
@Composable
internal fun rememberGuardianInboxCount(sl: ServiceLocator): Int {
    return rememberInbox(sl).size
}

// ---------------------------------------------------------------------------------------------------------------------
// Guardian: "Moje děti"
// ---------------------------------------------------------------------------------------------------------------------

@Composable
internal fun MyChildrenSection(sl: ServiceLocator, onNotice: (String) -> Unit = {}) {
    val scope = rememberCoroutineScope()
    val selfId = rememberSelfId(sl)
    val links = rememberFamilyLinks(sl)
    val contacts = rememberContacts(sl)
    val items = rememberConsentItems(sl)
    val nameOf = remember(contacts) { nameResolver(contacts) }
    var revokeTarget by remember { mutableStateOf<ConsentItem?>(null) }
    var releaseTarget by remember { mutableStateOf<FamilyLink?>(null) }
    var removeTarget by remember { mutableStateOf<FamilyLink?>(null) }

    val me = selfId ?: return
    val children = links.filter {
        it.parentId == me && it.status == FamilyLinkStatus.VERIFIED && it.childAgeProfile == AgeProfile.MINOR
    }
    if (children.isEmpty()) return

    revokeTarget?.let { item ->
        val itemNameOf = nameResolver(contacts, item.request.displayNames)
        val d = ConsentDiff.describe(item.request.copy(baseline = null), itemNameOf)
        ConfirmDialog(
            title = tr("Odvolat souhlas?", "Withdraw consent?"),
            text = tr(
                "${d.title}: dítě přestane sdílet podle tohoto souhlasu a bude muset požádat znovu. ${Labels.DELIVERED_DATA_NOTE}",
                "${d.title}: the child stops sharing under this consent and will have to ask again. ${Labels.DELIVERED_DATA_NOTE}",
            ),
            confirmLabel = tr("Odvolat", "Withdraw"),
            danger = true,
            onConfirm = {
                revokeTarget = null
                scope.launch {
                    val res = withContext(Dispatchers.IO) {
                        sl.shareService.revokeConsent(item.request.childId, item.permissionId)
                    }
                    onNotice(res.fold({ tr("Souhlas byl odvolán.", "The consent was revoked.") }, { it.message ?: tr("Odvolání se nepodařilo.", "Revoking failed.") }))
                }
            },
            onDismiss = { revokeTarget = null },
        )
    }
    releaseTarget?.let { link ->
        ConfirmDialog(
            title = tr("Uvolnit ${nameOf(link.childId)} na dospělého?", "Release ${nameOf(link.childId)} as an adult?"),
            text = tr(
                "Dítě bude mít plnou kontrolu nad svým sdílením a váš dohled skončí. Tento krok nelze vrátit zpět.",
                "The child will have full control of their sharing and your supervision ends. This step cannot be undone.",
            ),
            confirmLabel = tr("Uvolnit", "Release"),
            danger = true,
            onConfirm = {
                releaseTarget = null
                scope.launch {
                    val res = withContext(Dispatchers.IO) { sl.shareService.releaseAge(link.childId) }
                    onNotice(res.fold({ tr("Uvolnění bylo odesláno dítěti.", "The release was sent to the child.") }, { it.message ?: tr("Uvolnění se nepodařilo.", "The release failed.") }))
                }
            },
            onDismiss = { releaseTarget = null },
        )
    }
    removeTarget?.let { link ->
        ConfirmDialog(
            title = tr("Zrušit vaši vazbu s ${nameOf(link.childId)}?", "Cancel your link with ${nameOf(link.childId)}?"),
            text = tr(
                "Odebere se jen vaše vazba. Druhý rodič zůstává a schválená sdílení zůstanou platná, dokud je neodvolá. ",
                "Only your link is removed. The other parent stays and approved sharing stays valid until they withdraw it. ",
            ) +
                tr(
                    "Pokud jste poslední rodič, dítěti se aplikace zamkne. Jiného rodiče odebrat nelze.",
                    "If you are the last parent, the child's app will be locked. You cannot remove another parent.",
                ),
            confirmLabel = tr("Zrušit vazbu", "Cancel link"),
            danger = true,
            onConfirm = {
                removeTarget = null
                scope.launch {
                    val res = withContext(Dispatchers.IO) { sl.shareService.revokeFamilyLink(link.id) }
                    onNotice(res.fold({ tr("Vaše vazba byla zrušena.", "Your link was removed.") }, { it.message ?: tr("Vazbu se nepodařilo zrušit.", "The link could not be removed.") }))
                }
            },
            onDismiss = { removeTarget = null },
        )
    }

    children.forEach { link ->
        // newest approved version per subject; the guardian-add approvals are shown but can never be revoked.
        // Audit 9 (24): with how each approval is known; this guardian's own approval stays listed also after the
        // child's phone reported it void, and what only the child's phone says is marked as such.
        val approved = remember(items, link.childId) { guardianApprovals(items, link.childId) }
        PanelCard(Teal.copy(alpha = 0.4f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.Person, contentDescription = null, tint = Teal, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(nameOf(link.childId), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.ExtraBold, color = Color.White)
            }
            Spacer(Modifier.height(6.dp))
            // Review B-08: who joined an approved circle later (no new approval needed; the approval can be revoked below).
            CircleMembersNoticeCards(sl, link.childId, contacts)
            if (approved.isEmpty()) {
                Text(stringResource(R.string.ui_zatim_nemate_schvalene_zadne_sdileni_tohoto), style = MaterialTheme.typography.bodySmall, color = Muted)
            }
            approved.forEach { approval ->
                val item = approval.item
                val itemNameOf = remember(item.requestId, item.request.displayNames, contacts) {
                    nameResolver(contacts, item.request.displayNames)
                }
                val d = ConsentDiff.describe(item.request.copy(baseline = null), itemNameOf, planNameOf = { tr("tréninkový plán", "training plan") })
                val addsGuardian = item.subject == ConsentSubject.GUARDIAN_ADD
                Spacer(Modifier.height(6.dp))
                Row(verticalAlignment = Alignment.Top) {
                    Column(Modifier.weight(1f)) {
                        Text(d.title, fontWeight = FontWeight.Bold, color = Color.White)
                        when (approval.proof) {
                            DecisionProof.OWN -> Unit
                            DecisionProof.VERIFIED -> Text(
                                tr(
                                    "Schválil(a): ${coGuardianLabel(approval.approverId, item, contacts)}",
                                    "Approved by: ${coGuardianLabel(approval.approverId, item, contacts)}",
                                ),
                                style = MaterialTheme.typography.labelSmall,
                                color = Sky,
                            )
                            DecisionProof.UNVERIFIED -> {
                                Text(
                                    stringResource(
                                        if (approval.afterOwnRefusal) R.string.consent_guardian_claim_after_own_refusal else R.string.consent_guardian_reported_approved,
                                        coGuardianLabel(approval.approverId, item, contacts),
                                    ),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = Amber,
                                )
                                if (approval.afterOwnRefusal && !addsGuardian) {
                                    Text(stringResource(R.string.consent_guardian_can_revoke_hint), style = MaterialTheme.typography.labelSmall, color = Amber)
                                }
                            }
                        }
                        if (approval.reportedVoid) {
                            Text(
                                stringResource(if (addsGuardian) R.string.consent_guardian_add_reported_void else R.string.consent_guardian_own_reported_void),
                                style = MaterialTheme.typography.labelSmall,
                                color = Amber,
                            )
                        }
                        d.lines.filter { it.kind != ConsentDiff.Kind.INFO }.forEach {
                            Text("${it.label}: ${it.text}", style = MaterialTheme.typography.labelSmall, color = Soft)
                        }
                    }
                    when {
                        !addsGuardian -> TextButton(onClick = { revokeTarget = item }) { Text(stringResource(R.string.ui_odvolat), color = Rose) }
                        // Nobody is shown as a parent on the word of the child's phone alone.
                        approval.proof == DecisionProof.UNVERIFIED -> StatusChip(stringResource(R.string.consent_guardian_unverified_chip), Amber)
                        else -> StatusChip(tr("Rodič", "Parent"), Teal)
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { releaseTarget = link }, modifier = Modifier.weight(1f)) {
                    Text(stringResource(R.string.ui_uvolnit_na_dospeleho), fontSize = 12.sp, maxLines = 2)
                }
                OutlinedButton(
                    onClick = { removeTarget = link },
                    border = BorderStroke(1.dp, Rose.copy(alpha = 0.5f)),
                    modifier = Modifier.weight(1f),
                ) { Text(stringResource(R.string.ui_zrusit_moji_vazbu), color = Rose, fontSize = 12.sp, maxLines = 2) }
            }
            ButtonNote(stringResource(R.string.note_child_release))
            Text(stringResource(R.string.ui_kazdy_rodic_muze_odebrat_jen_sam),
                style = MaterialTheme.typography.labelSmall,
                color = Muted,
            )
        }
    }
}

// ---------------------------------------------------------------------------------------------------------------------
// Settings tab "Rodina"
// ---------------------------------------------------------------------------------------------------------------------

@Composable
internal fun FamilySettingsSection(sl: ServiceLocator) {
    val ageState by sl.settings.ageStateFlow.collectAsStateWithLifecycle()
    var notice by remember { mutableStateOf<String?>(null) }
    val inboxCount = rememberGuardianInboxCount(sl)
    val selfId = rememberSelfId(sl)
    val links = rememberFamilyLinks(sl)
    val isGuardian = selfId != null && links.any {
        it.parentId == selfId && it.status == FamilyLinkStatus.VERIFIED && it.childAgeProfile == AgeProfile.MINOR
    }

    Column(
        Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(14.dp),
    ) {
        PanelCard {
            Text(stringResource(R.string.ui_vekovy_profil), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.ExtraBold, color = Color.White)
            Spacer(Modifier.height(4.dp))
            Text(
                when (ageState) {
                    AgeState.ADULT -> tr("Dospělý (18+). Sdílení nepotřebuje schválení rodiče.", "Adult (18+). Sharing does not need a parent's approval.")
                    AgeState.MINOR -> tr(
                        "Dítě do 18 let. Každé sdílení a každý kruh schvaluje rodič. Na dospělého vás může uvolnit jen rodič.",
                        "Child under 18. A parent approves every sharing and every circle. Only a parent can release you to adult.",
                    )
                    AgeState.UNKNOWN -> tr("Zatím nezvoleno.", "Not chosen yet.")
                },
                style = MaterialTheme.typography.bodySmall,
                color = Soft,
            )
        }

        if (ageState == AgeState.MINOR) {
            ParentLinksPanel(sl = sl, gated = false, onNotice = { notice = it })
            ChildRequestsSection(sl = sl, onNotice = { notice = it })
        }

        if (isGuardian || inboxCount > 0) {
            Text(stringResource(R.string.ui_zadosti_deti),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.ExtraBold,
                color = Color.White,
                modifier = Modifier.padding(top = 10.dp),
            )
            if (inboxCount == 0) {
                Text(stringResource(R.string.ui_zadne_cekajici_zadosti), style = MaterialTheme.typography.bodySmall, color = Muted)
            }
            GuardianInboxSection(sl, onNotice = { notice = it })
            MyChildrenSection(sl, onNotice = { notice = it })
        } else if (ageState == AgeState.ADULT) {
            PanelCard {
                Text(stringResource(R.string.ui_chcete_byt_rodicem_ditete), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.ExtraBold, color = Color.White)
                Text(
                    tr(
                        "Přidejte dítě tady, nebo ať si vás přidá samo ve svém telefonu (Nastavení → Rodina a souhlasy → Moji rodiče). ",
                        "Add the child here, or let the child add you on their phone (Settings → Family and consents → My parents). ",
                    ) +
                        tr("Jeho žádost se vám pak ukáže nahoře v aplikaci.", "Their request then appears at the top of the app."),
                    style = MaterialTheme.typography.bodySmall,
                    color = Soft,
                )
                AddChildButton()
            }
        }

        // Review B-05: náhrada zástupce, druhý zástupce a konec dohledu podle data narození.
        FamilyContinuitySections(sl, ageState) { notice = it }

        // Review B-V08: links between adults are listed too, and either side can end them.
        AdultFamilyLinksSection(sl, selfId, links, nameResolver(rememberContacts(sl))) { notice = it }

        notice?.let {
            Spacer(Modifier.height(8.dp))
            Card(
                Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
            ) { Text(it, Modifier.padding(12.dp), style = MaterialTheme.typography.bodyMedium) }
        }
        Spacer(Modifier.height(10.dp))
        Text(Labels.DELIVERED_DATA_NOTE, style = MaterialTheme.typography.labelSmall, color = Muted)
        Spacer(Modifier.height(16.dp))
    }
}

/**
 * Audit 2026-12 (8): the terms this guardian itself approved last for the same child and grant (newest permission
 * version, not revoked); null when it approved none. The guardian inbox diffs against this, not the child's claim.
 * Audit 9 (24): a decision that only carries this guardian's name (a row an older version stored on the word of the
 * child's phone, [DecisionProof.UNVERIFIED]) is nobody's approval and no baseline.
 */
internal fun ownApprovedTerms(all: List<ConsentItem>, item: ConsentItem, selfId: String?): app.pulse4.sharing.GrantTerms? {
    if (selfId == null || item.subject != ConsentSubject.SHARE_GRANT) return null
    return all.asSequence()
        .filter {
            it.role == ConsentRole.GUARDIAN_IN && it.status == ConsentStatus.APPROVED && it.subject == ConsentSubject.SHARE_GRANT &&
                it.subjectId == item.subjectId && it.request.childId == item.request.childId &&
                it.decision?.guardianId == selfId && it.proof != DecisionProof.UNVERIFIED && it.requestId != item.requestId
        }
        .maxByOrNull { it.permissionVersion }
        ?.request?.terms
}

/**
 * Ninth audit (44): the admins this guardian itself approved last for the same child and circle (newest permission
 * version, still in force); null when it has no such approval. The inbox says who is a new admin against this, not
 * against what the child's phone calls the previous admins.
 */
internal fun ownApprovedCircleAdmins(all: List<ConsentItem>, item: ConsentItem, selfId: String?): Set<String>? {
    if (selfId == null || item.subject != ConsentSubject.CIRCLE_MEMBERSHIP) return null
    return all.asSequence()
        .filter {
            it.role == ConsentRole.GUARDIAN_IN && it.status == ConsentStatus.APPROVED && it.subject == ConsentSubject.CIRCLE_MEMBERSHIP &&
                it.subjectId == item.subjectId && it.request.childId == item.request.childId &&
                it.decision?.guardianId == selfId && it.proof != DecisionProof.UNVERIFIED && it.requestId != item.requestId
        }
        .maxByOrNull { it.permissionVersion }
        ?.request?.approvedCircleAdmins
}

/** Audit 2026-12 (8): SHA-256 of the new guardian's key from this guardian's own contact (as the child computes it). */
internal fun ownContactKeyDigest(contacts: List<ContactRow>, item: ConsentItem): String? {
    if (item.subject != ConsentSubject.GUARDIAN_ADD) return null
    val key = contacts.firstOrNull { it.identity == item.subjectId }?.publicKeyB64 ?: return null
    return runCatchingCancellable { app.pulse4.sharing.ConsentCanonical.sha256Hex(java.util.Base64.getDecoder().decode(key)) }.getOrNull()
}
