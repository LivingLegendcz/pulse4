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
import androidx.compose.material3.Text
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
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.pulse4.android.data.ContactRow
import app.pulse4.android.di.CircleInvite
import app.pulse4.android.di.ConsentItem
import app.pulse4.android.di.ConsentRole
import app.pulse4.android.di.ConsentUiState
import app.pulse4.android.di.ServiceLocator
import app.pulse4.sharing.AgeProfile
import app.pulse4.sharing.AgeState
import app.pulse4.sharing.ConsentStatus
import app.pulse4.sharing.ConsentSubject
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
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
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
    return if (hint != null) "$hint (kontakt dítěte · …${id.takeLast(4)})"
    else "Neznámý kontakt …${id.takeLast(4)}"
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
            selfId in item.request.guardianIds &&
            (nowMs - (item.decidedAtMs ?: dec.decidedAtMs)) in 0..CO_GUARDIAN_NOTICE_WINDOW_MS
    }
    .sortedByDescending { it.decidedAtMs ?: it.decision?.decidedAtMs ?: it.createdAtMs }
    .take(5)

internal fun coGuardianDeciderLabel(
    item: ConsentItem,
    contacts: List<ContactRow>,
): String {
    val guardianId = item.decision?.guardianId ?: return "druhý rodič"
    val local = contacts.firstOrNull { it.identity == guardianId }?.displayName?.takeIf { it.isNotBlank() }
    if (local != null) return local
    val hint = item.request.displayNames[guardianId]?.trim()?.takeIf { it.isNotBlank() }
    return hint ?: "druhý rodič"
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

/** The device-local onboarding gate; `null` until the first value is known (a short splash is shown meanwhile). */
@Composable
internal fun rememberOnboardingState(sl: ServiceLocator): State<app.pulse4.android.di.OnboardingState?> =
    produceState<app.pulse4.android.di.OnboardingState?>(initialValue = null) {
        sl.shareService.onboardingState
            .map<app.pulse4.android.di.OnboardingState, app.pulse4.android.di.OnboardingState?> { it }
            // Fail-closed: při chybě čtení stavu neudělovat ADULT (Audit Low).
            .catch { emit(app.pulse4.android.di.OnboardingState.UNKNOWN) }
            .collect { value = it }
    }

internal fun consentUiLabel(s: ConsentUiState): String? = when (s) {
    ConsentUiState.NOT_REQUIRED -> null
    ConsentUiState.GRANDFATHERED -> "Dosavadní sdílení"
    ConsentUiState.NEEDS_APPROVAL -> "Vyžaduje schválení"
    ConsentUiState.WAITING -> "Čeká na rodiče"
    ConsentUiState.APPROVED -> "Schváleno rodičem"
    ConsentUiState.REJECTED -> "Zamítnuto"
    ConsentUiState.EXPIRED -> "Vypršelo"
    ConsentUiState.REVOKED -> "Odvoláno"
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
        text = { Text(text, style = MaterialTheme.typography.bodySmall) },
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

@Composable
internal fun FirstRunAgeScreen(sl: ServiceLocator) {
    val scope = rememberCoroutineScope()
    var error by remember { mutableStateOf<String?>(null) }
    Column(
        Modifier.fillMaxSize().systemBarsPadding().verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(Icons.Outlined.FamilyRestroom, contentDescription = null, tint = Teal, modifier = Modifier.size(44.dp))
        Spacer(Modifier.height(14.dp))
        Text(stringResource(R.string.ui_kdo_bude_aplikaci_pouzivat),
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.ExtraBold,
            color = Color.White,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(10.dp))
        Text(
            "Pulse4 umí sdílet zdravotní údaje s lidmi, které si vyberete. Pro děti do 18 let proto platí zvláštní pravidla: " +
                "každé sdílení a každý vstup do kruhu musí schválit rodič nebo zákonný zástupce na svém zařízení.",
            style = MaterialTheme.typography.bodyMedium,
            color = Soft,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(24.dp))
        Button(
            onClick = {
                scope.launch {
                    val ok = withContext(Dispatchers.IO) {
                        // Příznak uvítání předem, aby ho Root viděl hned po změně stavu věku.
                        sl.settings.markWelcomePending(true)
                        sl.shareService.declareAge(AgeState.ADULT).also { if (!it) sl.settings.markWelcomePending(false) }
                    }
                    if (!ok) error = "Volbu se nepodařilo uložit."
                }
            },
            colors = ButtonDefaults.buttonColors(containerColor = Teal, contentColor = Color(0xFF04201C)),
            modifier = Modifier.fillMaxWidth(),
        ) { Text(stringResource(R.string.ui_dospely_18), fontWeight = FontWeight.Bold) }
        Spacer(Modifier.height(10.dp))
        OutlinedButton(
            onClick = {
                scope.launch {
                    val ok = withContext(Dispatchers.IO) {
                        // Příznak uvítání předem, aby ho Root viděl hned po změně stavu věku.
                        sl.settings.markWelcomePending(true)
                        sl.shareService.declareAge(AgeState.MINOR).also { if (!it) sl.settings.markWelcomePending(false) }
                    }
                    if (!ok) error = "Volbu se nepodařilo uložit."
                }
            },
            border = BorderStroke(1.dp, Teal.copy(alpha = 0.7f)),
            modifier = Modifier.fillMaxWidth(),
        ) { Text(stringResource(R.string.ui_dite_do_18_let), fontWeight = FontWeight.Bold, color = Teal) }
        Spacer(Modifier.height(16.dp))
        Text(
            "Dospělý potvrzuje, že mu je alespoň 18 let. Dítě si hned přidá rodiče; do té doby je aplikace zamčená. " +
                "Zpět na dospělého může dítě přejít jen s podpisem rodiče (nebo hned při omylu, dokud rodič vazbu nepotvrdil).",
            style = MaterialTheme.typography.labelSmall,
            color = Muted,
            textAlign = TextAlign.Center,
        )
        error?.let {
            Spacer(Modifier.height(8.dp))
            Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        }
    }
}

// ---------------------------------------------------------------------------------------------------------------------
// Child: waiting-for-parent gate
// ---------------------------------------------------------------------------------------------------------------------

@Composable
internal fun ChildGateScreen(sl: ServiceLocator) {
    val scope = rememberCoroutineScope()
    var notice by remember { mutableStateOf<String?>(null) }
    var confirmAdult by remember { mutableStateOf(false) }
    val links = rememberFamilyLinks(sl)
    val everVerified by io(links) { sl.settings.ageProfileManager.guardianLinkEverVerified() }

    if (confirmAdult) {
        ConfirmDialog(
            title = "Jste dospělý?",
            text = "Potvrzujete, že vám je alespoň 18 let a volbu „Dítě“ jste zvolil(a) omylem. Aplikace se odemkne bez rodiče.",
            confirmLabel = "Ano, jsem dospělý",
            onConfirm = {
                confirmAdult = false
                scope.launch {
                    val ok = withContext(Dispatchers.IO) { sl.shareService.declareAge(AgeState.ADULT) }
                    if (!ok) notice = "Změnu nelze provést: rodinná vazba už byla jednou potvrzena. Uvolnit vás může jen rodič."
                }
            },
            onDismiss = { confirmAdult = false },
        )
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
            "Aplikace je zamčená, protože je určena pro dítě do 18 let. Dokud rodič nebo zákonný zástupce nepotvrdí propojení, " +
                "nelze přihlásit Garmin ani Withings, zobrazit metriky ani vytvářet kruhy a sdílení. " +
                "Spárujte zařízení rodiče, pošlete mu žádost a počkejte na jeho potvrzení.",
            style = MaterialTheme.typography.bodyMedium,
            color = Soft,
        )
        Spacer(Modifier.height(12.dp))
        ParentLinksPanel(sl = sl, gated = true)
        NoticeText(notice)
        if (everVerified == false) {
            Spacer(Modifier.height(18.dp))
            TextButton(onClick = { confirmAdult = true }, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.ui_zvolil_a_jsem_spatne_jsem_dospely), color = Muted)
            }
        }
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

    var showPairing by remember { mutableStateOf(false) }
    var selectedContact by remember { mutableStateOf<String?>(null) }
    var cancelTarget by remember { mutableStateOf<FamilyLink?>(null) }
    var localNotice by remember { mutableStateOf<String?>(null) }
    fun say(msg: String) { localNotice = msg; onNotice?.invoke(msg) }

    if (showPairing) PairingModalDialog(sl = sl, onDismiss = { showPairing = false })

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
            title = "Zrušit žádost?",
            text = "Žádost pro ${nameOf(link.parentId)} se zruší. Rodiči se pošle upozornění o zrušení.",
            confirmLabel = "Zrušit žádost",
            danger = true,
            onConfirm = {
                cancelTarget = null
                scope.launch {
                    val res = withContext(Dispatchers.IO) { sl.shareService.revokeFamilyLink(link.id) }
                    say(res.fold({ "Žádost byla zrušena." }, { it.message ?: "Žádost se nepodařilo zrušit." }))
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
                                say(if (ok) "Žádost byla odeslána znovu." else "Žádost se nepodařilo odeslat.")
                            }
                        }) { Text(stringResource(R.string.ui_odeslat_znovu)) }
                        TextButton(onClick = { cancelTarget = link }) { Text(stringResource(R.string.ui_zrusit_zadost), color = Rose) }
                    }
                }
                ParentLinkPhase.WAITING_FOR_EXISTING_GUARDIAN ->
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        // Review B-06: the request to the existing guardian can be sent again (it expired or was refused).
                        TextButton(onClick = {
                            scope.launch {
                                val res = withContext(Dispatchers.IO) {
                                    contacts.firstOrNull { it.identity == link.parentId }?.let { sl.shareService.requestGuardianAdd(it) }
                                }
                                say(res?.fold({ "Žádost byla odeslána znovu." }, { it.message ?: "Žádost se nepodařilo odeslat." }) ?: "Kontakt nenalezen.")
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
                                    say(if (res != null) "Rodič byl potvrzen." else "Žádost se nepodařilo potvrdit.")
                                }
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = Green),
                        ) { Text(stringResource(R.string.ui_potvrdit), fontWeight = FontWeight.Bold) }
                        OutlinedButton(onClick = {
                            scope.launch {
                                val res = withContext(Dispatchers.IO) { sl.shareService.respondFamilyLink(link.id, accept = false) }
                                say(if (res != null) "Žádost byla odmítnuta." else "Žádost se nepodařilo odmítnout.")
                            }
                        }) { Text(stringResource(R.string.ui_odmitnout), color = Rose) }
                    }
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
            if (verified.isEmpty()) "Přidat rodiče" else "Přidat dalšího rodiče",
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
                                { "Žádost odeslána (${contact.displayName}). Čeká na potvrzení rodiče." },
                                { it.message ?: "Žádost se nepodařilo odeslat." },
                            ),
                        )
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            ) { Text(stringResource(R.string.ui_odeslat_zadost_rodici), fontWeight = FontWeight.Bold) }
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
                            onNotice(if (ok) "Žádost byla stažena." else "Žádost už nelze stáhnout.")
                        }
                    }) { Text(stringResource(R.string.ui_stahnout_zadost), color = Rose) }
                } else if (item.subject == ConsentSubject.SHARE_GRANT && item.proposedGrant != null) {
                    TextButton(onClick = {
                        scope.launch {
                            val res = withContext(Dispatchers.IO) { sl.shareService.requestGuardianConsent(item.proposedGrant) }
                            onNotice(res.fold({ "Žádost byla odeslána znovu." }, { it.message ?: "Žádost se nepodařilo odeslat." }))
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
    if (inbox.isEmpty() && recentByOther.isEmpty()) return

    inbox.forEach { item ->
        val itemNameOf = remember(item.requestId, item.request.displayNames, contacts) {
            nameResolver(contacts, item.request.displayNames)
        }
        val d = remember(item.requestId, item.request.displayNames, contacts) {
            ConsentDiff.describe(item.request, itemNameOf, planNameOf = { "tréninkový plán" })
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
            Spacer(Modifier.height(6.dp))
            DiffLines(d.lines)
            if (!d.firstApproval && d.lines.isEmpty()) {
                Text(stringResource(R.string.ui_zadne_zmeny_oproti_schvalenemu_sdileni), style = MaterialTheme.typography.bodySmall, color = Muted)
            }
            TextButton(onClick = { details = !details }) {
                Text(if (details) "Skrýt podrobnosti" else "Podrobnosti", color = Muted, fontSize = 12.sp)
            }
            if (details) {
                Text(
                    "Žádost platí do ${formatDateTime(item.expiresAtMs)}. Podepíšete ji svým klíčem a dítě její platnost samo ověří. " +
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
                            onNotice(res.fold({ "Žádost byla schválena." }, { it.message ?: "Schválení se nepodařilo." }))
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
                            onNotice(res.fold({ "Žádost byla zamítnuta." }, { it.message ?: "Zamítnutí se nepodařilo." }))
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
                    ConsentDiff.describe(item.request, itemNameOf, planNameOf = { "tréninkový plán" })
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
                            "Už rozhodl(a) $decider$whenText",
                            style = MaterialTheme.typography.labelSmall,
                            color = Soft,
                        )
                    }
                    StatusChip(
                        text = if (approved) "Schváleno" else "Zamítnuto",
                        color = if (approved) Green else Rose,
                    )
                }
            }
        }
    }
}

/** Number of requests waiting for this guardian (drives the banner and the tab counter). */
@Composable
internal fun rememberGuardianInboxCount(sl: ServiceLocator): Int {
    return rememberInbox(sl).size
}

/** Thin banner shown on every main screen while a child's request waits for this guardian. */
@Composable
internal fun GuardianInboxBanner(sl: ServiceLocator, onOpen: () -> Unit) {
    val count = rememberGuardianInboxCount(sl)
    if (count == 0) return
    androidx.compose.material3.Surface(color = Color(0xFF0F2942), modifier = Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                if (count == 1) "1 žádost dítěte čeká na schválení." else "$count žádostí dětí čeká na schválení.",
                modifier = Modifier.weight(1f),
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                color = Color(0xFFE0F2FE),
            )
            TextButton(onClick = onOpen) { Text(stringResource(R.string.ui_otevrit), color = Sky, fontWeight = FontWeight.Bold) }
        }
    }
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
            title = "Odvolat souhlas?",
            text = "${d.title}: dítě přestane sdílet podle tohoto souhlasu a bude muset požádat znovu. ${Labels.DELIVERED_DATA_NOTE}",
            confirmLabel = "Odvolat",
            danger = true,
            onConfirm = {
                revokeTarget = null
                scope.launch {
                    val res = withContext(Dispatchers.IO) {
                        sl.shareService.revokeConsent(item.request.childId, item.permissionId)
                    }
                    onNotice(res.fold({ "Souhlas byl odvolán." }, { it.message ?: "Odvolání se nepodařilo." }))
                }
            },
            onDismiss = { revokeTarget = null },
        )
    }
    releaseTarget?.let { link ->
        ConfirmDialog(
            title = "Uvolnit ${nameOf(link.childId)} na dospělého?",
            text = "Dítě bude mít plnou kontrolu nad svým sdílením a váš dohled skončí. Tento krok nelze vrátit zpět.",
            confirmLabel = "Uvolnit",
            danger = true,
            onConfirm = {
                releaseTarget = null
                scope.launch {
                    val res = withContext(Dispatchers.IO) { sl.shareService.releaseAge(link.childId) }
                    onNotice(res.fold({ "Uvolnění bylo odesláno dítěti." }, { it.message ?: "Uvolnění se nepodařilo." }))
                }
            },
            onDismiss = { releaseTarget = null },
        )
    }
    removeTarget?.let { link ->
        ConfirmDialog(
            title = "Zrušit vaši vazbu s ${nameOf(link.childId)}?",
            text = "Odebere se jen vaše vazba. Druhý rodič zůstává a schválená sdílení zůstanou platná, dokud je neodvolá. " +
                "Pokud jste poslední rodič, dítěti se aplikace zamkne. Jiného rodiče odebrat nelze.",
            confirmLabel = "Zrušit vazbu",
            danger = true,
            onConfirm = {
                removeTarget = null
                scope.launch {
                    val res = withContext(Dispatchers.IO) { sl.shareService.revokeFamilyLink(link.id) }
                    onNotice(res.fold({ "Vaše vazba byla zrušena." }, { it.message ?: "Vazbu se nepodařilo zrušit." }))
                }
            },
            onDismiss = { removeTarget = null },
        )
    }

    children.forEach { link ->
        // newest approved version per subject; the guardian-add approvals are shown but can never be revoked
        val approved = items.filter {
            it.role == ConsentRole.GUARDIAN_IN && it.status == ConsentStatus.APPROVED && it.request.childId == link.childId
        }.groupBy { it.subject to it.subjectId }.values.map { rows -> rows.maxBy { it.permissionVersion } }
            .sortedBy { it.createdAtMs }
        PanelCard(Teal.copy(alpha = 0.4f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.Person, contentDescription = null, tint = Teal, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(nameOf(link.childId), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.ExtraBold, color = Color.White)
            }
            Spacer(Modifier.height(6.dp))
            if (approved.isEmpty()) {
                Text(stringResource(R.string.ui_zatim_nemate_schvalene_zadne_sdileni_tohoto), style = MaterialTheme.typography.bodySmall, color = Muted)
            }
            approved.forEach { item ->
                val itemNameOf = remember(item.requestId, item.request.displayNames, contacts) {
                    nameResolver(contacts, item.request.displayNames)
                }
                val d = ConsentDiff.describe(item.request.copy(baseline = null), itemNameOf, planNameOf = { "tréninkový plán" })
                Spacer(Modifier.height(6.dp))
                Row(verticalAlignment = Alignment.Top) {
                    Column(Modifier.weight(1f)) {
                        Text(d.title, fontWeight = FontWeight.Bold, color = Color.White)
                        if (item.decision != null && item.decision.guardianId != me) {
                            val decider = coGuardianDeciderLabel(item, contacts)
                            Text(
                                "Schválil(a): $decider",
                                style = MaterialTheme.typography.labelSmall,
                                color = Sky,
                            )
                        }
                        d.lines.filter { it.kind != ConsentDiff.Kind.INFO }.forEach {
                            Text("${it.label}: ${it.text}", style = MaterialTheme.typography.labelSmall, color = Soft)
                        }
                    }
                    if (item.subject != ConsentSubject.GUARDIAN_ADD) {
                        TextButton(onClick = { revokeTarget = item }) { Text(stringResource(R.string.ui_odvolat), color = Rose) }
                    } else {
                        StatusChip("Rodič", Teal)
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
                    AgeState.ADULT -> "Dospělý (18+). Sdílení nepotřebuje schválení rodiče."
                    AgeState.MINOR -> "Dítě do 18 let. Každé sdílení a každý kruh schvaluje rodič. Na dospělého vás může uvolnit jen rodič."
                    AgeState.UNKNOWN -> "Zatím nezvoleno."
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
                    "Dítě si vás přidá samo (Nastavení → Rodina → Moji rodiče) a vy žádost potvrdíte v Kruhy → Sdílení a oprávnění → Žádosti. " +
                        "Případně dítě přidejte v Kruhy → Přidat dítě.",
                    style = MaterialTheme.typography.bodySmall,
                    color = Soft,
                )
            }
        }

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
