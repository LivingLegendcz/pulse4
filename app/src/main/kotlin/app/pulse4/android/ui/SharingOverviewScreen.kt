@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package app.pulse4.android.ui

import app.pulse4.domain.runCatchingCancellable
import app.pulse4.android.R
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import app.pulse4.ui.GrantEditor

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.AdminPanelSettings
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.FamilyRestroom
import androidx.compose.material.icons.outlined.NotificationsActive
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material.icons.outlined.Security
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material.icons.outlined.Upload
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.pulse4.android.data.ContactRow
import app.pulse4.android.data.PendingRequestRow
import app.pulse4.android.data.ReceivedRow
import app.pulse4.android.di.ConsentUiState
import app.pulse4.android.di.ServiceLocator
import app.pulse4.android.ui.theme.JetBrainsMonoFamily
import app.pulse4.domain.tr
import app.pulse4.sharing.AgeProfile
import app.pulse4.sharing.Category
import app.pulse4.sharing.FamilyLink
import app.pulse4.sharing.Field
import app.pulse4.sharing.Group
import app.pulse4.sharing.MembershipPolicy
import app.pulse4.sharing.RevocationLimit
import app.pulse4.sharing.RevocationPlan
import app.pulse4.sharing.ShareGrant
import app.pulse4.sharing.SharedProjection
import app.pulse4.sharing.isPlanOnly
import app.pulse4.sync.Wire
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun SharingOverviewScreen(
    sl: ServiceLocator,
    onBack: () -> Unit,
    initialTab: Int = 0,
    /** Jen sdílení s tímto kontaktem: co mu posílám já a co posílá on, bez záložek. */
    contactId: String? = null,
) {
    val scope = rememberCoroutineScope()
    val contacts by remember(sl) { sl.db.contacts().all() }.collectAsStateWithLifecycle(emptyList())
    val groups by remember(sl) { sl.db.grants().groups() }.collectAsStateWithLifecycle(emptyList())
    val grants by remember(sl) { sl.db.grants().all() }.collectAsStateWithLifecycle(emptyList())
    val receivedDaily by remember(sl) { sl.db.inbox().objects("daily") }.collectAsStateWithLifecycle(emptyList())
    val receivedActsRaw by remember(sl) { sl.db.inbox().objects("activity") }.collectAsStateWithLifecycle(emptyList())
    val receivedActs = remember(receivedActsRaw) { filterTopLevelReceivedActivities(receivedActsRaw) }
    val pendingRows by remember(sl) { sl.db.pendingRequests().all() }.collectAsStateWithLifecycle(emptyList())

    val selfHash by io(Unit) { sl.bridge.ensureStarted().deliveryHash }
    val meId = selfHash ?: sl.bridge.info?.deliveryHash ?: "me"

    val decodedGroups = remember(groups) {
        groups.mapNotNull { runCatchingCancellable { Wire.json.decodeFromString(Group.serializer(), it.json) }.getOrNull() }
    }
    val groupsById = remember(decodedGroups) { decodedGroups.associateBy { it.id } }
    val decodedGrants = remember(grants) {
        grants.mapNotNull { runCatchingCancellable { Wire.json.decodeFromString(ShareGrant.serializer(), it.json) }.getOrNull() }
    }
    val myActiveGrants = remember(decodedGrants, meId) {
        decodedGrants.filter { it.active && it.ownerId == meId }
    }

    val pendingFamilyRequests = remember(pendingRows) {
        pendingRows.filter { it.status == "PENDING" && it.kind == "FAMILY_LINK_REQUEST" }
    }
    val pendingHandoverGroups = remember(decodedGroups, meId) {
        // Review B-12: an expired offer cannot be accepted any more, so it is neither shown nor counted.
        decodedGroups.filter { app.pulse4.sharing.CircleAdminPolicy.openHandoverFor(it, meId, System.currentTimeMillis()) != null }
    }
    // Review H2-V01: only members this phone can reach are offered (paired, or the key passed on by an admin), and
    // members reached through an admin are named after the name they paired with the admin with.
    val passedOn by io(groupsById) { sl.shareService.circleKeys.byIdentity() }
    val passedOnWords = PassedOnWords.of(androidx.compose.ui.platform.LocalResources.current)
    val namedContacts = remember(contacts, passedOn, passedOnWords) { withPassedOnMembers(contacts, passedOn.orEmpty().values, passedOnWords) }
    val awaitingConsentGrants = remember(myActiveGrants, groupsById, contacts, passedOn) {
        val reachable = contacts.mapTo(HashSet()) { it.identity } + passedOn.orEmpty().keys
        myActiveGrants.mapNotNull { g ->
            val grp = g.groupId?.let { groupsById[it] } ?: return@mapNotNull null
            if (grp.dissolved) return@mapNotNull null
            val awaiting = MembershipPolicy.awaitingConsent(g, grp, reachable)
            if (awaiting.isEmpty()) null else Triple(g, grp, awaiting)
        }
    }
    val guardianInboxCount = rememberGuardianInboxCount(sl)
    val grantStateFlow = remember(sl) { sl.shareService.consentStateByGrant() }
    val grantStates by grantStateFlow.collectAsStateWithLifecycle(emptyMap())
    val pairingRequests by sl.contactPairing.requests.collectAsStateWithLifecycle()
    val contact = contacts.firstOrNull { it.identity == contactId }
    val totalPendingCount = pendingFamilyRequests.size + pendingHandoverGroups.size + awaitingConsentGrants.size + guardianInboxCount +
        pairingRequests.pending.size

    var selectedTab by rememberSaveable { mutableStateOf(initialTab) } // 0 = Sdílím s ostatními, 1 = Ostatní sdílejí se mnou, 2 = Čekající žádosti
    var notice by remember { mutableStateOf<String?>(null) }
    var revocationPlanDialog by remember { mutableStateOf<RevocationPlan?>(null) }
    var editingGrant by remember { mutableStateOf<ShareGrant?>(null) }

    revocationPlanDialog?.let { plan ->
        RevocationPlanDialog(
            plan = plan,
            contacts = contacts,
            onDismiss = { revocationPlanDialog = null }
        )
    }

    editingGrant?.let { grant ->
        EditGrantDialog(
            sl = sl,
            grant = grant,
            groupName = grant.groupId?.let { groupsById[it]?.name },
            contacts = contacts,
            onSaved = {
                editingGrant = null
                notice = tr("Uloženo. Změna platí od teď.", "Saved. The change applies from now on.")
            },
            onError = { msg -> notice = msg },
            onDismiss = { editingGrant = null }
        )
    }

    Column(
        Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .padding(horizontal = 14.dp, vertical = 10.dp)
    ) {
        // Hlavička obrazovky
        Card(
            shape = RoundedCornerShape(20.dp),
            border = BorderStroke(1.dp, Color(0xFF38BDF8).copy(alpha = 0.35f)),
            colors = CardDefaults.cardColors(containerColor = Color(0xFF0A101B)),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(Modifier.padding(14.dp)) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(
                        onClick = onBack,
                        modifier = Modifier
                            .size(36.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(Color(0xFF0F1F32))
                    ) {
                        Icon(
                            Icons.AutoMirrored.Outlined.ArrowBack,
                            contentDescription = tr("Zpět", "Back"),
                            tint = Color(0xFF38BDF8),
                            modifier = Modifier.size(18.dp)
                        )
                    }
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Text(contact?.displayName ?: stringResource(R.string.ui_sdileni_a_opravneni),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.ExtraBold,
                            color = Color.White
                        )
                        Text(stringResource(if (contactId != null) R.string.sharing_contact_subtitle else R.string.ui_centralni_prehled_aktivnich_grantu_prichozich_dat),
                            style = MaterialTheme.typography.labelSmall,
                            color = Color(0xFF94A3B8)
                        )
                    }
                }

                // 3 záložky
                if (contactId == null) Row(
                    Modifier.fillMaxWidth().padding(top = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    val tabs = listOf(
                        Triple(0, tr("Sdílím (${myActiveGrants.size})", "I share (${myActiveGrants.size})"), Icons.Outlined.Share),
                        Triple(1, tr("Sdílejí se mnou", "Shared with me"), Icons.Outlined.Download),
                        Triple(2, tr("Žádosti ($totalPendingCount)", "Requests ($totalPendingCount)"), Icons.Outlined.NotificationsActive)
                    )
                    tabs.forEach { (idx, label, icon) ->
                        val selected = selectedTab == idx
                        Card(
                            shape = RoundedCornerShape(12.dp),
                            border = BorderStroke(
                                1.dp,
                                if (selected) Color(0xFF38BDF8) else Color(0xFF1E293B)
                            ),
                            colors = CardDefaults.cardColors(
                                containerColor = if (selected) Color(0xFF0E2942) else Color(0xFF0B121E)
                            ),
                            modifier = Modifier
                                .weight(1f)
                                .clickable { selectedTab = idx }
                        ) {
                            Column(
                                Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 6.dp, vertical = 8.dp),
                                horizontalAlignment = Alignment.CenterHorizontally
                            ) {
                                Icon(
                                    icon,
                                    contentDescription = null,
                                    tint = if (selected) Color(0xFF38BDF8) else Color(0xFF94A3B8),
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(Modifier.height(3.dp))
                                Text(
                                    label,
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = if (selected) FontWeight.ExtraBold else FontWeight.Medium,
                                    color = if (selected) Color.White else Color(0xFF94A3B8),
                                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }
            }
        }

        notice?.let { msg ->
            Spacer(Modifier.height(8.dp))
            Card(
                shape = RoundedCornerShape(14.dp),
                border = BorderStroke(1.dp, Color(0xFF38BDF8).copy(alpha = 0.5f)),
                colors = CardDefaults.cardColors(containerColor = Color(0xFF0F2942)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(msg, Modifier.padding(12.dp), style = MaterialTheme.typography.bodySmall, color = Color.White)
            }
        }

        Spacer(Modifier.height(10.dp))

        var pendingRevokeGrant by remember { mutableStateOf<ShareGrant?>(null) }

        pendingRevokeGrant?.let { grantToRevoke ->
            // U kontaktu se ze společného přímého sdílení odebere jen on, ostatním se posílá dál.
            val narrowed = contactId?.let { app.pulse4.ui.ContactSharing.without(grantToRevoke, it) }
            val recNames = (if (narrowed != null) setOf(contactId) else grantToRevoke.recipients).joinToString(", ") { id ->
                contacts.firstOrNull { it.identity == id }?.displayName ?: id.take(10)
            }
            AlertDialog(
                onDismissRequest = { pendingRevokeGrant = null },
                containerColor = Color(0xFF0A101B),
                titleContentColor = Color.White,
                textContentColor = Color(0xFFCBD5E1),
                title = { Text(stringResource(R.string.ui_odvolat_opravneni), fontWeight = FontWeight.ExtraBold) },
                text = {
                    DialogText(
                        tr(
                            "Sdílení pro $recNames bude okamžitě zastaveno a data se u příjemce smažou, pokud je nedostává i přes jiné sdílení. Již doručené kopie v cizích zařízeních nelze technicky vynutit zpět.",
                            "Sharing for $recNames stops immediately and the recipient's data is deleted unless they also get it through another sharing. Copies already delivered to other people's devices cannot technically be forced back.",
                        ),
                        style = MaterialTheme.typography.bodySmall
                    )
                },
                confirmButton = {
                    Button(onClick = {
                        pendingRevokeGrant = null
                        scope.launch {
                            if (narrowed != null) {
                                notice = withContext(Dispatchers.IO) {
                                    sl.shareService.saveGrantWithPolicy(narrowed).fold(
                                        onSuccess = {
                                            sl.shareService.planAndEnqueue(System.currentTimeMillis())
                                            sl.shareService.scheduleShare()
                                            tr("Tomuto kontaktu se to už neposílá.", "This is no longer sent to this contact.")
                                        },
                                        onFailure = { it.message ?: tr("Oprávnění se nepodařilo odvolat.", "The permission could not be revoked.") },
                                    )
                                }
                                return@launch
                            }
                            val plan = withContext(Dispatchers.IO) {
                                val now = System.currentTimeMillis()
                                sl.shareService.revoke(grantToRevoke.id, now)?.also {
                                    sl.shareService.planAndEnqueue(now)
                                    sl.shareService.scheduleShare()
                                }
                            }
                            if (plan != null) {
                                revocationPlanDialog = plan
                            } else {
                                notice = tr("Oprávnění se nepodařilo odvolat.", "The permission could not be revoked.")
                            }
                        }
                    }) { Text(stringResource(R.string.ui_odvolat), fontWeight = FontWeight.Bold) }
                },
                dismissButton = {
                    TextButton(onClick = { pendingRevokeGrant = null }) { Text(stringResource(R.string.ui_zrusit), color = Color(0xFF94A3B8)) }
                }
            )
        }

        Column(
            Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
        ) {
            val planShareNotice = stringResource(R.string.plans_share_edit_in_training)
            // Sdílení tréninkového plánu se mění na obrazovce Tréninky, editor dat by z něj udělal sdílení dat.
            val onEdit: (ShareGrant) -> Unit = { if (it.isPlanOnly) notice = planShareNotice else editingGrant = it }
            if (contactId != null) {
                val sent = app.pulse4.ui.ContactSharing.grantsTo(myActiveGrants, groupsById, contactId)
                val today by rememberToday(sl)
                SectionTitle(stringResource(R.string.sharing_contact_out), Icons.Outlined.Upload)
                if (sent.isEmpty()) EmptyStateCard(stringResource(R.string.contact_sends_nothing), stringResource(R.string.sharing_contact_out_empty))
                if (sent.isNotEmpty()) OutgoingGrantsTab(sl, grantStates, { notice = it }, sent, groupsById, contacts, onEdit, { pendingRevokeGrant = it }, overview = false)
                if (GrantEditor.directGrants(sent).isEmpty()) {
                    StartSendingButton(sent.isEmpty(), enabled = selfHash != null) {
                        editingGrant = app.pulse4.ui.ContactSharing.newGrant(java.util.UUID.randomUUID().toString(), meId, contactId, today, System.currentTimeMillis())
                    }
                }
                SectionTitle(stringResource(R.string.sharing_contact_in), Icons.Outlined.Download)
                IncomingSharingTab(
                    contacts = namedContacts,
                    receivedDaily = receivedDaily.filter { it.author == contactId },
                    receivedActs = receivedActs.filter { it.author == contactId },
                    today = today,
                    emptyTitle = stringResource(R.string.contact_receives_nothing),
                    emptyNote = stringResource(R.string.sharing_contact_in_empty),
                )
            } else when (selectedTab) {
                0 -> OutgoingGrantsTab(
                    sl = sl,
                    grantStates = grantStates,
                    onNotice = { notice = it },
                    grants = myActiveGrants,
                    groupsById = groupsById,
                    contacts = contacts,
                    onEdit = onEdit,
                    onRevoke = { grant -> pendingRevokeGrant = grant }
                )
                1 -> IncomingSharingTab(
                    contacts = namedContacts,
                    receivedDaily = receivedDaily,
                    receivedActs = receivedActs,
                    today = rememberToday(sl).value,
                )
                else -> PendingRequestsTab(
                    sl = sl,
                    contacts = namedContacts,
                    pendingFamilyRequests = pendingFamilyRequests,
                    pendingHandoverGroups = pendingHandoverGroups,
                    awaitingConsentGrants = awaitingConsentGrants,
                    onNotice = { notice = it }
                )
            }
            Spacer(Modifier.height(16.dp))
        }
    }
}

@Composable
private fun OutgoingGrantsTab(
    sl: ServiceLocator,
    grantStates: Map<String, ConsentUiState>,
    onNotice: (String) -> Unit,
    grants: List<ShareGrant>,
    groupsById: Map<String, Group>,
    contacts: List<ContactRow>,
    onEdit: (ShareGrant) -> Unit,
    onRevoke: (ShareGrant) -> Unit,
    overview: Boolean = true,
) {
    val scope = rememberCoroutineScope()
    // Child: requests that wait for a guardian (their grants do not exist yet) and the delivered-data note.
    ChildRequestsSection(sl = sl, onNotice = onNotice)
    if (overview) SilentRecipientsCard(sl, nameOf = { id -> contacts.firstOrNull { it.identity == id }?.displayName ?: id.take(10) }, onNotice = onNotice)

    if (grants.isEmpty()) {
        EmptyStateCard(
            title = tr("Zatím nesdílíte žádná data", "You are not sharing any data yet"),
            subtitle = tr("Oprávnění můžete zapnout v detailu kteréhokoli kruhu.", "You can turn on permissions in the detail of any circle.")
        )
        return
    }

    ButtonNote(stringResource(R.string.note_sharing_edit))
    grants.forEach { grant ->
        val recipientNames = grant.recipients.map { id ->
            contacts.firstOrNull { it.identity == id }?.displayName ?: id.take(10)
        }
        val circleName = grant.groupId?.let { groupsById[it]?.name } ?: tr("Přímé sdílení", "Direct sharing")
        val categories = grant.fields.map { it.category }.distinct()

        Card(
            shape = RoundedCornerShape(18.dp),
            border = BorderStroke(1.dp, Color(0xFF232A3B)),
            colors = CardDefaults.cardColors(containerColor = Color(0xFF0A101B)),
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 5.dp)
        ) {
            Column(Modifier.padding(14.dp)) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            if (recipientNames.isEmpty()) tr("Žádní příjemci", "No recipients") else recipientNames.joinToString(", "),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.ExtraBold,
                            color = Color.White,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            circleName + grant.sources?.let { " · " + app.pulse4.ui.Labels.sources(it) }.orEmpty(),
                            style = MaterialTheme.typography.labelSmall,
                            color = Color(0xFF38BDF8)
                        )
                    }
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(Color(0xFF10B981).copy(alpha = 0.16f))
                            .padding(horizontal = 8.dp, vertical = 4.dp)
                    ) {
                        Text(
                            if (grant.active) tr("Aktivní", "Active") else tr("Odvoláno", "Revoked"),
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            color = if (grant.active) Color(0xFF10B981) else Color(0xFFF43F5E)
                        )
                    }
                }

                Spacer(Modifier.height(8.dp))

                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    PlanShareChip(visible = grant.isPlanOnly)
                    categories.forEach { cat ->
                        val catColor = cat.unifiedColor()
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(catColor.copy(alpha = 0.15f))
                                .padding(horizontal = 8.dp, vertical = 4.dp)
                        ) {
                            Text(
                                categoryLabel(cat),
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = catColor
                            )
                        }
                    }
                }

                val consentState = grantStates[grant.id]
                if (consentState != null && consentState != ConsentUiState.NOT_REQUIRED) {
                    Spacer(Modifier.height(8.dp))
                    FlowRow(itemVerticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        ConsentStateChip(consentState)
                        if (consentState == ConsentUiState.NEEDS_APPROVAL) {
                            TextButton(onClick = {
                                scope.launch {
                                    val res = withContext(Dispatchers.IO) { sl.shareService.requestGuardianConsent(grant) }
                                    onNotice(res.fold({ tr("Žádost o schválení byla odeslána rodiči.", "The approval request was sent to a parent.") }, { it.message ?: tr("Žádost se nepodařilo odeslat.", "The request could not be sent.") }))
                                }
                            }) { Text(stringResource(R.string.ui_pozadat_rodice_o_schvaleni), color = Color(0xFF38BDF8), fontWeight = FontWeight.Bold) }
                        }
                    }
                }

                Spacer(Modifier.height(10.dp))

                FitColumns(Modifier.fillMaxWidth(), spacing = 8.dp) {
                    OutlinedButton(
                        onClick = { onEdit(grant) },
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(1.dp, Color(0xFF38BDF8).copy(alpha = 0.5f)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Outlined.Edit, contentDescription = null, tint = Color(0xFF38BDF8), modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.ui_upravit), color = Color(0xFF38BDF8))
                    }
                    OutlinedButton(
                        onClick = { onRevoke(grant) },
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(1.dp, Color(0xFFF43F5E).copy(alpha = 0.5f)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Outlined.DeleteOutline, contentDescription = null, tint = Color(0xFFF43F5E), modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.ui_odebrat), color = Color(0xFFF43F5E))
                    }
                }
            }
        }
    }
}

@Composable
private fun IncomingSharingTab(
    contacts: List<ContactRow>,
    receivedDaily: List<ReceivedRow>,
    receivedActs: List<ReceivedRow>,
    today: java.time.LocalDate,
    emptyTitle: String = tr("Zatím nikdo nesdílí data s vámi", "Nobody shares data with you yet"),
    emptyNote: String = tr(
        "Jakmile vám ověřený kontakt nasdílí své metriky nebo aktivity, zobrazí se přehled zde.",
        "When a verified contact shares their metrics or activities with you, an overview appears here.",
    ),
) {
    val contactsById = remember(contacts) { contacts.associateBy { it.identity } }
    val (dailyByAuthor, actsByAuthor, authors) = remember(receivedDaily, receivedActs) {
        val dailyMap = receivedDaily.groupBy { it.author }
        val actsMap = receivedActs.groupBy { it.author }
        val allAuthors = (dailyMap.keys + actsMap.keys).toList()
        Triple(dailyMap, actsMap, allAuthors)
    }

    if (authors.isEmpty()) {
        EmptyStateCard(emptyTitle, emptyNote)
        return
    }

    authors.forEach { authorId ->
        key(authorId) {
            val contact = contactsById[authorId]
            val authorName = contact?.displayName ?: authorId.take(12)
            val authorDaily = dailyByAuthor[authorId].orEmpty()
            val authorActs = actsByAuthor[authorId].orEmpty()
            val decodedCategories by produceState<List<Category>>(
                initialValue = emptyList(),
                authorDaily,
                authorActs
            ) {
                value = withContext(Dispatchers.Default) {
                    val dailyCats = authorDaily.flatMap { row ->
                        runCatchingCancellable {
                            Wire.json.decodeFromString(SharedProjection.serializer(), row.payload).fields.keys.map { it.category }
                        }.getOrDefault(emptyList())
                    }
                    val actCats = if (authorActs.isNotEmpty()) listOf(Category.ACTIVITY) else emptyList()
                    (dailyCats + actCats).distinct()
                }
            }

            // Den nejnovějších dat místo „Aktivní příjem“: stará data od kontaktu jsou poznat (H1-V08).
            val freshness by produceState(app.pulse4.ui.SharedDataFreshness.LOADING, authorDaily, authorActs, today, fmt) {
                value = withContext(Dispatchers.Default) {
                    val newestDay = app.pulse4.ui.SharedDataFreshness.newestDay(
                        authorDaily.map { it.objectId },
                        authorActs.map { app.pulse4.ui.SharedDataFreshness.activityDay(it.payload) },
                        today,
                    )
                    app.pulse4.ui.SharedDataFreshness.of(newestDay, today, fmt)
                }
            }
            val freshnessColor = if (freshness.level == app.pulse4.ui.SharedDataFreshness.Level.STALE) Color(0xFFF59E0B) else Color(0xFF38BDF8)

            Card(
                shape = RoundedCornerShape(18.dp),
                border = BorderStroke(1.dp, Color(0xFF232A3B)),
                colors = CardDefaults.cardColors(containerColor = Color(0xFF0A101B)),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 5.dp)
            ) {
                Column(Modifier.padding(14.dp)) {
                    ContentWithActions(
                        Modifier.fillMaxWidth(),
                        below = Alignment.Start,
                        rowSpacing = 6.dp,
                        actions = {
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(freshnessColor.copy(alpha = 0.16f))
                                    .padding(horizontal = 8.dp, vertical = 4.dp)
                            ) {
                                Text(freshness.text,
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.Bold,
                                    color = freshnessColor
                                )
                            }
                        },
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Outlined.Person, contentDescription = null, tint = Color(0xFF2DD4BF), modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Column {
                                Text(
                                    authorName,
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.ExtraBold,
                                    color = Color.White
                                )
                                Text(
                                    "${pluralStringResource(R.plurals.ui2_daily_records, authorDaily.size, authorDaily.size)} · " +
                                        pluralStringResource(R.plurals.ui2_activities, authorActs.size, authorActs.size),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = Color(0xFF94A3B8)
                                )
                            }
                        }
                    }

                    if (decodedCategories.isNotEmpty()) {
                        Spacer(Modifier.height(8.dp))
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            decodedCategories.forEach { cat ->
                                val catColor = cat.unifiedColor()
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(8.dp))
                                        .background(catColor.copy(alpha = 0.15f))
                                        .padding(horizontal = 8.dp, vertical = 4.dp)
                                ) {
                                    Text(
                                        categoryLabel(cat),
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.SemiBold,
                                        color = catColor
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PendingRequestsTab(
    sl: ServiceLocator,
    contacts: List<ContactRow>,
    pendingFamilyRequests: List<PendingRequestRow>,
    pendingHandoverGroups: List<Group>,
    awaitingConsentGrants: List<Triple<ShareGrant, Group, Set<String>>>,
    onNotice: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val isMinor by sl.settings.isMinorFlow.collectAsStateWithLifecycle()
    var pendingMinorAwaitingGrant by remember { mutableStateOf<Triple<ShareGrant, Group, Set<String>>?>(null) }
    val guardianInboxCount = rememberGuardianInboxCount(sl)
    // Rozsah zpřístupněné historie se počítá ke „dnešku“ z Nastavení, stejně jako při uložení sdílení.
    val today by rememberToday(sl)

    val pairingRequests by sl.contactPairing.requests.collectAsStateWithLifecycle()
    val noRequests = guardianInboxCount == 0 && pairingRequests.requests.isEmpty()
    val noLinksOrGrants = pendingFamilyRequests.isEmpty() && pendingHandoverGroups.isEmpty() && awaitingConsentGrants.isEmpty()
    if (noRequests && noLinksOrGrants) {
        EmptyStateCard(
            title = tr("Žádné čekající žádosti", "No pending requests"),
            subtitle = tr(
                "Všechny rodinné vazby, předání správy kruhů, žádosti dětí i potvrzení nových členů jsou vyřízené.",
                "All family links, circle handovers, children's requests and confirmations of new members are done.",
            )
        )
        return
    }

    // H2-01/H2-03: kdo nás naskenoval a chce se spárovat (oznámení i banner vedou sem)
    PairingRequestsSection(sl, Modifier.padding(bottom = 8.dp))

    // 0. Žádosti dětí o souhlas (zákonný zástupce): schválit / zamítnout
    GuardianInboxSection(sl = sl, onNotice = onNotice)

    // 1. Čekající žádosti o rodinné propojení
    pendingFamilyRequests.forEach { req ->
        val link = remember(req) {
            runCatchingCancellable { Wire.json.decodeFromString(FamilyLink.serializer(), req.json) }.getOrNull()
        }
        val senderName = contacts.firstOrNull { it.identity == req.fromId }?.displayName ?: req.fromId.take(12)
        val profileLabel = if (link?.childAgeProfile == AgeProfile.MINOR) tr("Dítě / nezletilý", "Child / minor") else tr("Dospělý člen", "Adult member")
        val childInitiated = link != null && req.fromId == link.childId
        // Audit 2026-12: accepting a parent-initiated MINOR link makes THIS device a locked minor under the sender.
        val receiverBecomesMinor = link != null && !childInitiated &&
            link.childAgeProfile == AgeProfile.MINOR && link.childId == req.toId && link.parentId == req.fromId
        val confirmMinor = remember(req.id) { mutableStateOf(false) }
        val acceptLink: () -> Unit = {
            scope.launch {
                val res = withContext(Dispatchers.IO) {
                    sl.shareService.respondFamilyLink(req.id, accept = true)
                }
                onNotice(
                    if (res != null) tr("Rodinné propojení s '$senderName' potvrzeno.", "Family link with '$senderName' confirmed.")
                    else tr("Žádost se nepodařilo potvrdit.", "The request could not be confirmed.")
                )
            }
        }
        if (confirmMinor.value) {
            AlertDialog(
                onDismissRequest = { confirmMinor.value = false },
                title = { Text(tr("Stát se nezletilým pod dohledem?", "Become a supervised minor?")) },
                text = {
                    DialogText(
                        stringResource(R.string.consent_become_minor_text, senderName)
                    )
                },
                confirmButton = {
                    TextButton(onClick = { confirmMinor.value = false; acceptLink() }) {
                        Text(tr("Ano, je to můj rodič", "Yes, this is my parent"), color = Color(0xFFF43F5E), fontWeight = FontWeight.Bold)
                    }
                },
                dismissButton = { TextButton(onClick = { confirmMinor.value = false }) { Text(tr("Zpět", "Back")) } },
            )
        }

        Card(
            shape = RoundedCornerShape(18.dp),
            border = BorderStroke(1.dp, Color(0xFF2DD4BF).copy(alpha = 0.45f)),
            colors = CardDefaults.cardColors(containerColor = Color(0xFF0A101B)),
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 5.dp)
        ) {
            Column(Modifier.padding(14.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Outlined.FamilyRestroom, contentDescription = null, tint = Color(0xFF2DD4BF), modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(
                        if (childInitiated) tr("Dítě vás žádá o roli rodiče", "A child is asking you to be their parent") else tr("Žádost o rodinné propojení", "Family link request"),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.ExtraBold,
                        color = Color.White
                    )
                }
                Spacer(Modifier.height(4.dp))
                Text(
                    tr("Od: $senderName · Profil: $profileLabel", "From: $senderName · Profile: $profileLabel"),
                    style = MaterialTheme.typography.bodySmall,
                    color = Color(0xFFCBD5E1)
                )
                Text(
                    if (link == null) {
                        tr("Žádost nelze přečíst, potvrdit ji proto nejde.", "The request cannot be read, so it cannot be confirmed.")
                    } else if (receiverBecomesMinor) {
                        tr(
                            "Pozor: potvrzením se $senderName stane vaším rodičem a váš profil se uzamkne jako nezletilý. Zrušit to může jen $senderName.",
                            "Warning: by confirming, $senderName becomes your parent and your profile is locked as a minor. Only $senderName can undo this.",
                        )
                    } else if (childInitiated) {
                        tr(
                            "Potvrdíte-li, stanete se rodičem (zákonným zástupcem) tohoto dítěte: budete schvalovat jeho sdílení a kruhy. ",
                            "If you confirm, you become the parent (legal guardian) of this child: you will approve their sharing and circles. ",
                        ) +
                            tr(
                                "Potvrzujte jen dítě, které opravdu znáte. Sami se můžete kdykoli odebrat; jiného rodiče odebrat nelze.",
                                "Confirm only a child you really know. You can remove yourself at any time; another parent cannot be removed.",
                            )
                    } else {
                        tr(
                            "Potvrzením nevznikne automatické sdílení zdravotních dat — oprávnění se nastavují zvlášť.",
                            "Confirming does not start any automatic sharing of health data — permissions are set separately.",
                        )
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = Color(0xFF94A3B8)
                )
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = { if (receiverBecomesMinor) confirmMinor.value = true else acceptLink() },
                        enabled = link != null,
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF10B981)),
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Outlined.Check, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(stringResource(R.string.ui_potvrdit), fontWeight = FontWeight.Bold)
                    }
                    OutlinedButton(
                        onClick = {
                            scope.launch {
                                val res = withContext(Dispatchers.IO) {
                                    sl.shareService.respondFamilyLink(req.id, accept = false)
                                }
                                onNotice(
                                    if (res != null) tr("Žádost o rodinné propojení odmítnuta.", "The family link request was declined.")
                                    else tr("Žádost se nepodařilo odmítnout.", "The request could not be declined.")
                                )
                            }
                        },
                        border = BorderStroke(1.dp, Color(0xFFF43F5E).copy(alpha = 0.5f)),
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Outlined.Close, contentDescription = null, tint = Color(0xFFF43F5E), modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(stringResource(R.string.ui_odmitnout), color = Color(0xFFF43F5E))
                    }
                }
            }
        }
    }

    // 2. Čekající předání správy kruhu
    pendingHandoverGroups.forEach { grp ->
        val handover = grp.pendingAdminHandover ?: return@forEach
        val initiatorName = contacts.firstOrNull { it.identity == handover.initiatedBy }?.displayName
            ?: handover.initiatedBy.take(12)

        Card(
            shape = RoundedCornerShape(18.dp),
            border = BorderStroke(1.dp, Color(0xFFF59E0B).copy(alpha = 0.55f)),
            colors = CardDefaults.cardColors(containerColor = Color(0xFF0A101B)),
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 5.dp)
        ) {
            Column(Modifier.padding(14.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Outlined.AdminPanelSettings, contentDescription = null, tint = Color(0xFFF59E0B), modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(
                        tr("Předání správy kruhu '${grp.name}'", "Handover of the circle '${grp.name}'"),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.ExtraBold,
                        color = Color.White
                    )
                }
                Spacer(Modifier.height(4.dp))
                Text(
                    tr("Dosavadní správce $initiatorName vám nabízí převzetí správy kruhu.", "The current admin $initiatorName offers you the management of the circle."),
                    style = MaterialTheme.typography.bodySmall,
                    color = Color(0xFFCBD5E1)
                )
                Spacer(Modifier.height(10.dp))
                Button(
                    onClick = {
                        scope.launch {
                            val res = withContext(Dispatchers.IO) {
                                sl.shareService.acceptAdminHandover(grp.id)
                            }
                            onNotice(
                                res.fold(
                                    onSuccess = { tr("Správa kruhu '${grp.name}' byla převzata.", "You have taken over the management of the circle '${grp.name}'.") },
                                    onFailure = { it.message ?: tr("Převzetí správy selhalo.", "Taking over the management failed.") }
                                )
                            )
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFF59E0B), contentColor = Color.Black),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(stringResource(R.string.ui_prevzit_spravu), fontWeight = FontWeight.ExtraBold)
                }
                ButtonNote(stringResource(R.string.note_circle_admin_accept))
            }
        }
    }

    // 3. Noví členové kruhu čekající na potvrzení rozšíření sdílení (MembershipPolicy.awaitingConsent)
    awaitingConsentGrants.forEach { (grant, grp, awaitingIds) ->
        val awaitingNames = awaitingIds.map { id ->
            contacts.firstOrNull { it.identity == id }?.displayName ?: id.take(10)
        }
        val cats = grant.fields.map { categoryLabel(it.category) }.distinct().joinToString(", ").ifEmpty { stringResource(R.string.plans_share_chip) }

        Card(
            shape = RoundedCornerShape(18.dp),
            border = BorderStroke(1.dp, Color(0xFF38BDF8).copy(alpha = 0.45f)),
            colors = CardDefaults.cardColors(containerColor = Color(0xFF0A101B)),
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 5.dp)
        ) {
            Column(Modifier.padding(14.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Outlined.Security, contentDescription = null, tint = Color(0xFF38BDF8), modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(
                        tr("Čekající souhlas v kruhu '${grp.name}'", "Pending consent in the circle '${grp.name}'"),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.ExtraBold,
                        color = Color.White
                    )
                }
                Spacer(Modifier.height(4.dp))
                Text(
                    tr(
                        "Noví členové bez přístupu k '$cats': ${awaitingNames.joinToString(", ")}",
                        "New members without access to '$cats': ${awaitingNames.joinToString(", ")}",
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = Color(0xFFCBD5E1)
                )
                Text(stringResource(R.string.ui_pridani_clena_do_kruhu_automaticky_nerozsiruje),
                    style = MaterialTheme.typography.labelSmall,
                    color = Color(0xFF94A3B8)
                )
                app.pulse4.ui.HistoryDisclosure.revealed(grant.scope, awaitingIds, today).forEach { history ->
                    Text(revealedHistoryText(contacts.firstOrNull { it.identity == history.recipient }?.displayName ?: history.recipient.take(10), history), style = MaterialTheme.typography.bodySmall, color = Color(0xFFF59E0B))
                }
                Spacer(Modifier.height(10.dp))
                Button(
                    onClick = {
                        if (isMinor) {
                            pendingMinorAwaitingGrant = Triple(grant, grp, awaitingIds)
                        } else {
                            scope.launch {
                                val res = withContext(Dispatchers.IO) {
                                    val updated = grant.copy(recipients = grant.recipients + awaitingIds)
                                    sl.shareService.saveGrantWithPolicy(updated).also {
                                        if (it.isSuccess) sl.shareService.planAndEnqueue(System.currentTimeMillis())
                                    }
                                }
                                onNotice(
                                    res.fold(
                                        onSuccess = { tr(
                                            "Sdílení v kruhu '${grp.name}' rozšířeno pro nové členy.",
                                            "Sharing in the circle '${grp.name}' was extended to new members.",
                                        ) },
                                        onFailure = { it.message ?: tr("Nepodařilo se potvrdit rozšíření sdílení.", "Extending the sharing could not be confirmed.") }
                                    )
                                )
                            }
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF0284C7)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(stringResource(R.string.ui_povolit_sdileni_novym_clenum), fontWeight = FontWeight.Bold)
                }
            }
        }
    }

    pendingMinorAwaitingGrant?.let { (grant, grp, awaitingIds) ->
        AlertDialog(
            onDismissRequest = { pendingMinorAwaitingGrant = null },
            containerColor = Color(0xFF0A101B),
            titleContentColor = Color.White,
            textContentColor = Color(0xFFCBD5E1),
            title = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Outlined.Security, contentDescription = null, tint = Color(0xFFF59E0B), modifier = Modifier.size(22.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.ui_souhlas_zakonneho_zastupce), fontWeight = FontWeight.ExtraBold)
                }
            },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        tr(
                            "Tento účet má profil nezletilého. Rozšíření sdílení v kruhu '${grp.name}' pro nové členy vyžaduje schválení zákonného zástupce na jeho zařízení. Žádost se odešle a sdílení se rozšíří až po schválení.",
                            "This account has a minor's profile. Extending sharing in the circle '${grp.name}' to new members needs a legal guardian's approval on their device. The request will be sent and sharing extends only after approval.",
                        ),
                        style = MaterialTheme.typography.bodySmall
                    )
                    app.pulse4.ui.HistoryDisclosure.revealed(grant.scope, awaitingIds, today).take(1).forEach { history ->
                        Text(revealedHistoryText(stringResource(R.string.sharing_each_new_member), history), style = MaterialTheme.typography.bodySmall, color = Color(0xFFF59E0B))
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        pendingMinorAwaitingGrant = null
                        scope.launch {
                            val res = withContext(Dispatchers.IO) {
                                val updated = grant.copy(recipients = grant.recipients + awaitingIds)
                                val now = System.currentTimeMillis()
                                sl.shareService.saveGrantWithPolicy(updated).also {
                                    if (it.isSuccess) sl.shareService.planAndEnqueue(now)
                                }
                            }
                            onNotice(
                                res.fold(
                                    onSuccess = { tr(
                                        "Sdílení v kruhu '${grp.name}' rozšířeno pro nové členy.",
                                        "Sharing in the circle '${grp.name}' was extended to new members.",
                                    ) },
                                    onFailure = { it.message ?: tr("Nepodařilo se potvrdit rozšíření sdílení.", "Extending the sharing could not be confirmed.") }
                                )
                            )
                        }
                    }
                ) {
                    Text(stringResource(R.string.ui_odeslat_rodici_ke_schvaleni), fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingMinorAwaitingGrant = null }) {
                    Text(stringResource(R.string.ui_zrusit), color = Color(0xFF94A3B8))
                }
            }
        )
    }
}

@Composable
private fun RevocationPlanDialog(
    plan: RevocationPlan,
    contacts: List<ContactRow>,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Color(0xFF0A101B),
        titleContentColor = Color.White,
        textContentColor = Color(0xFFCBD5E1),
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.WarningAmber, contentDescription = null, tint = Color(0xFFF59E0B), modifier = Modifier.size(22.dp))
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.ui_sdileni_odvolano), fontWeight = FontWeight.ExtraBold)
            }
        },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.ui_budouci_synchronizace_i_neodeslane_zpravy_ve),
                    style = MaterialTheme.typography.bodySmall,
                    color = Color.White
                )
                Text(
                    tr(
                        "• Odesláno požadavků na odstranění doručených kopií: ${plan.removalRequests.size}",
                        "• Requests sent to delete delivered copies: ${plan.removalRequests.size}",
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = Color(0xFF38BDF8),
                    fontFamily = JetBrainsMonoFamily
                )
                if (plan.removalRequests.isNotEmpty()) {
                    val recipients = plan.removalRequests.map { rq ->
                        contacts.firstOrNull { it.identity == rq.recipient }?.displayName ?: rq.recipient.take(10)
                    }.distinct()
                    Text(
                        tr("Příjemci požadavku: ${recipients.joinToString(", ")}", "Request recipients: ${recipients.joinToString(", ")}"),
                        style = MaterialTheme.typography.labelSmall,
                        color = Color(0xFF94A3B8)
                    )
                }
                plan.limits.forEach { limit ->
                    val text = when (limit) {
                        RevocationLimit.ALREADY_DELIVERED_CANNOT_BE_RECALLED ->
                            tr(
                                "Již doručené kopie v zařízeních příjemců nelze technicky vynutit zpět — aplikace příjemce obdrží požadavek na jejich smazání.",
                                "Copies already delivered to recipients' devices cannot technically be forced back — the recipient's app gets a request to delete them.",
                            )
                        RevocationLimit.MESSAGES_ON_FOREIGN_NODE_MAY_REMAIN ->
                            tr("Zprávy již uložené v cizí schránce tam mohou dočasně zůstat.", "Messages already stored in someone else's mailbox may stay there for a while.")
                        RevocationLimit.OFFLINE_RECIPIENT_LEARNS_LATER ->
                            tr("Offline příjemce se o odvolání dozví při příštím spojení.", "An offline recipient learns about the revocation the next time they connect.")
                    }
                    Text("• $text", style = MaterialTheme.typography.labelSmall, color = Color(0xFFF59E0B))
                }
            }
        },
        confirmButton = {
            Button(onClick = onDismiss) {
                Text(stringResource(R.string.ui_rozumim), fontWeight = FontWeight.Bold)
            }
        }
    )
}

@Composable
private fun EditGrantDialog(
    sl: ServiceLocator,
    grant: ShareGrant,
    groupName: String?,
    contacts: List<ContactRow>,
    onSaved: (ShareGrant) -> Unit,
    onError: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val isMinor by sl.settings.isMinorFlow.collectAsStateWithLifecycle()
    // Nové sdílení pro jeden kontakt (ContactSharing.newGrant): ještě nic neobsahuje a neuložilo se.
    val isNew = grant.fields.isEmpty()
    val today by rememberToday(sl)
    var selectedCategories by remember(grant.id) {
        mutableStateOf(grant.fields.map { it.category }.toSet())
    }
    var activityDetailsModified by remember(grant.id) { mutableStateOf(false) }
    var includeActRoute by remember(grant.id) { mutableStateOf(Field.ACT_ROUTE in GrantEditor.activityExtrasOf(grant.fields)) }
    var includeActExactTime by remember(grant.id) { mutableStateOf(Field.ACT_EXACT_TIME in grant.fields) }
    var includeActCharts by remember(grant.id) { mutableStateOf(Field.ACT_CHARTS in grant.fields) }

    fun buildUpdated(): ShareGrant {
        val explicitAct = if (activityDetailsModified) {
            buildSet<Field> {
                if (includeActRoute) add(Field.ACT_ROUTE)
                if (includeActExactTime) add(Field.ACT_EXACT_TIME)
                if (includeActCharts) add(Field.ACT_CHARTS)
            }
        } else {
            null
        }
        return GrantEditor.editGrant(
            existing = grant,
            selectedCategories = selectedCategories,
            explicitActivityFields = explicitAct,
        )
    }
    // Narrowing (and no change) is saved immediately even for a child; only widening goes to the guardian.
    val needsGuardian = isMinor && selectedCategories.isNotEmpty() &&
        !app.pulse4.sharing.GuardianConsentPolicy.isGrantNarrowing(listOf(grant), buildUpdated())

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Color(0xFF0A101B),
        titleContentColor = Color.White,
        textContentColor = Color(0xFFCBD5E1),
        title = {
            Text(
                if (isNew) {
                    stringResource(R.string.sharing_contact_start_title, contacts.firstOrNull { it.identity in grant.recipients }?.displayName.orEmpty())
                } else {
                    tr("Upravit oprávnění (${groupName ?: "Přímé sdílení"})", "Edit permissions (${groupName ?: "Direct sharing"})")
                },
                fontWeight = FontWeight.ExtraBold
            )
        },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val alsoTo = grant.recipients.mapNotNull { id -> contacts.firstOrNull { it.identity == id }?.displayName }
                if (alsoTo.size > 1) {
                    Text(stringResource(R.string.sharing_edit_applies_to, alsoTo.joinToString(", ")), style = MaterialTheme.typography.labelSmall, color = Color(0xFFFDE68A))
                }
                Text(stringResource(R.string.ui_sdilene_kategorie), style = MaterialTheme.typography.labelMedium, color = Color.White)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Category.entries.forEach { cat ->
                        FilterChip(
                            selected = cat in selectedCategories,
                            onClick = {
                                selectedCategories = if (cat in selectedCategories) selectedCategories - cat else selectedCategories + cat
                            },
                            label = { Text(categoryLabel(cat)) }
                        )
                    }
                }

                if (Category.ACTIVITY in selectedCategories) {
                    Text(stringResource(R.string.ui_citlive_detaily_aktivit_vychozi_je_pouze),
                        style = MaterialTheme.typography.labelSmall,
                        color = Color(0xFFFDE68A)
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = includeActRoute, onCheckedChange = { includeActRoute = it; activityDetailsModified = true })
                        Text(stringResource(R.string.ui_gps_trasa_muze_odhalit_polohu), style = MaterialTheme.typography.labelSmall)
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = includeActExactTime, onCheckedChange = { includeActExactTime = it; activityDetailsModified = true })
                        Text(stringResource(R.string.ui_presny_cas_startu_a_konce), style = MaterialTheme.typography.labelSmall)
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = includeActCharts, onCheckedChange = { includeActCharts = it; activityDetailsModified = true })
                        Text(stringResource(R.string.sharing_activity_charts_option), style = MaterialTheme.typography.labelSmall)
                    }
                }

                if (isNew) NewSharingHistory(grant, contacts, today)

                if (isMinor) {
                    Text(
                        if (needsGuardian) {
                            tr(
                                "Tato změna sdílení rozšiřuje: odešle se rodiči ke schválení a zapne se až po jeho souhlasu.",
                                "This change extends the sharing: it will be sent to a parent for approval and turns on only with their consent.",
                            )
                        } else {
                            tr(
                                "Změna sdílení zužuje nebo nic nemění: uloží se hned, souhlas rodiče není potřeba.",
                                "The change narrows the sharing or changes nothing: it is saved right away, no parental consent is needed.",
                            )
                        } + " " + app.pulse4.ui.Labels.DELIVERED_DATA_NOTE,
                        style = MaterialTheme.typography.labelSmall,
                        color = Color(0xFFFDE68A)
                    )
                }
            }
        },
        confirmButton = {
            Button(
                enabled = selectedCategories.isNotEmpty(),
                onClick = {
                    val updated = buildUpdated()
                    scope.launch {
                        val res = withContext(Dispatchers.IO) {
                            sl.shareService.saveGrantWithPolicy(updated).also {
                                if (it.isSuccess) sl.shareService.planAndEnqueue(System.currentTimeMillis())
                            }
                        }
                        res.fold(
                            onSuccess = { onSaved(it) },
                            onFailure = { onError(it.message ?: tr("Uložení oprávnění selhalo.", "Saving the permission failed.")) }
                        )
                    }
                }
            ) {
                Text(if (needsGuardian) tr("Odeslat rodiči ke schválení", "Send to parent for approval") else if (isNew) tr("Začít posílat", "Start sending") else tr("Uložit změny", "Save changes"), fontWeight = FontWeight.Bold)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.ui_zrusit), color = Color(0xFF94A3B8))
            }
        }
    )
}

@Composable
private fun EmptyStateCard(title: String, subtitle: String) {
    Card(
        shape = RoundedCornerShape(18.dp),
        border = BorderStroke(1.dp, Color(0xFF232A3B)),
        colors = CardDefaults.cardColors(containerColor = Color(0xFF0A101B)),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(18.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, color = Color.White)
            Spacer(Modifier.height(4.dp))
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = Color(0xFF94A3B8))
        }
    }
}

internal fun categoryLabel(cat: Category): String = when (cat) {
    Category.SLEEP -> tr("Spánek", "Sleep")
    Category.HRV -> "HRV"
    Category.BODY_BATTERY -> "Body Battery"
    Category.HEART_RATE -> tr("Klidový tep", "Resting heart rate")
    Category.ACTIVITY -> tr("Aktivity", "Activities")
    Category.BODY_COMPOSITION -> tr("Váha & Tělo", "Weight & Body")
}
