@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package app.pulse4.android.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.pulse4.android.R
import app.pulse4.android.di.ServiceLocator
import app.pulse4.android.ui.theme.JetBrainsMonoFamily
import app.pulse4.android.ui.theme.MutedText
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.domain.tr
import app.pulse4.sharing.Category
import app.pulse4.sharing.Field
import app.pulse4.sharing.ShareGrant
import app.pulse4.sharing.TimeScope
import app.pulse4.sync.Wire
import app.pulse4.ui.CzechPlural
import app.pulse4.ui.GrantEditor
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Globální sdílení po sekcích na jednom místě:
 * Uživatel si zapne/vypne přepínače jednotlivých sekcí (Spánek, Body Battery, Tep, HRV, Aktivity, Tělo)
 * a zvolí, zda sdílet všem kontaktům nebo vybranému kruhu.
 */
@Composable
internal fun GlobalSharingSection(
    sl: ServiceLocator,
    onOpenSharingOverview: (() -> Unit)? = null,
) {
    val scope = rememberCoroutineScope()
    // null = oprávnění se z databáze ještě nenačetla. Potvrzení obnovené po otočení nebo obnově procesu se do té doby
    // neukáže: počítalo by změny proti prázdnému seznamu a uložení by stará oprávnění nenahradilo.
    val grantRows by remember(sl) { sl.db.grants().all() }.collectAsStateWithLifecycle(null)
    val grants = grantRows.orEmpty()
    val contacts by remember(sl) { sl.db.contacts().all() }.collectAsStateWithLifecycle(emptyList())
    val groups by remember(sl) { sl.db.grants().groups() }.collectAsStateWithLifecycle(emptyList())
    val grantStateFlow = remember(sl) { sl.shareService.consentStateByGrant() }
    val grantConsentStates by grantStateFlow.collectAsStateWithLifecycle(emptyMap())

    val activeGrants = remember(grants) {
        grants.mapNotNull { runCatchingCancellable { Wire.json.decodeFromString(ShareGrant.serializer(), it.json) }.getOrNull() }
            .filter { it.active }
    }
    val directGrants = remember(activeGrants) { GrantEditor.directGrants(activeGrants) }

    var enabledCategoryNames by rememberSaveable { mutableStateOf(emptySet<String>()) }
    var selectedRecipients by rememberSaveable { mutableStateOf(emptySet<String>()) }
    var extraActFieldNames by rememberSaveable { mutableStateOf(emptySet<String>()) }
    var selectedSourceChoiceName by rememberSaveable { mutableStateOf<String?>(GrantEditor.SourceChoice.ALL.name) }
    var sourceModified by rememberSaveable { mutableStateOf(false) }
    var isDirty by rememberSaveable { mutableStateOf(false) }
    UnsavedDraft(isDirty)

    val incompatibleDirectGrants = remember(directGrants) { GrantEditor.hasIncompatibleDirectGrants(directGrants) }

    LaunchedEffect(directGrants, isDirty) {
        if (!isDirty) {
            val form = GrantEditor.initialGlobalForm(directGrants)
            enabledCategoryNames = form.enabledCategories.map { it.name }.toSet()
            selectedRecipients = form.selectedRecipients
            extraActFieldNames = form.extraActivityFields.map { it.name }.toSet()
            selectedSourceChoiceName = form.sourceChoice?.name
            sourceModified = false
        }
    }

    val enabledCategories = remember(enabledCategoryNames) {
        enabledCategoryNames.mapNotNull { runCatchingCancellable { Category.valueOf(it) }.getOrNull() }.toSet()
    }
    val extraActivityFields = remember(extraActFieldNames) {
        extraActFieldNames.mapNotNull { runCatchingCancellable { Field.valueOf(it) }.getOrNull() }.toSet()
    }
    val selectedSourceChoice = remember(selectedSourceChoiceName) {
        selectedSourceChoiceName?.let { name -> runCatchingCancellable { GrantEditor.SourceChoice.valueOf(name) }.getOrNull() }
    }
    val resolvedSources = remember(selectedSourceChoice, directGrants, sourceModified) {
        GrantEditor.resolveSources(selectedSourceChoice, directGrants.firstOrNull()?.sources, sourceModified)
    }
    val today by rememberToday(sl)
    val currentDiff = remember(directGrants, enabledCategories, selectedRecipients, extraActivityFields, resolvedSources, today) {
        GrantEditor.computeGlobalDiff(directGrants, enabledCategories, selectedRecipients, extraActivityFields, resolvedSources, today = today)
    }
    // Otevřená potvrzení přežijí otočení (H1-V10). Grant k odvolání se pamatuje přes id a hledá se mezi aktivními,
    // takže dialog nad grantem, který mezitím zanikl, sám zmizí.
    var showConfirmSaveDialog by rememberSaveable { mutableStateOf(false) }
    var pendingRevokeGrantId by rememberSaveable { mutableStateOf<String?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }

    // Popisek pod názvem se počítá z polí, která uložení nasdílí (SharingCategoryText), ne z pevného textu.
    val sectionDefs = listOf(
        Triple(Category.SLEEP, tr("Spánek", "Sleep"), R.drawable.img_motif_sleep_night),
        Triple(Category.BODY_BATTERY, tr("Body Battery & Regenerace", "Body Battery & Recovery"), R.drawable.img_motif_body_battery),
        Triple(Category.HEART_RATE, tr("Tep", "Heart rate"), R.drawable.img_motif_heart_pulse),
        Triple(Category.HRV, tr("Variabilita tepu (HRV)", "Heart rate variability (HRV)"), R.drawable.img_motif_hrv_autonomic),
        Triple(Category.ACTIVITY, tr("Aktivity & Trasy", "Activities & Routes"), R.drawable.img_alpine_trail_hero),
        Triple(Category.BODY_COMPOSITION, tr("Tělesné složení & Váha", "Body composition & Weight"), R.drawable.img_motif_body_silhouette)
    )

    SettingsPageColumn {
        SettingsCard(stringResource(R.string.ui_globalni_nastaveni_sdileni_po_sekcich), "${enabledCategories.size}/6") {
            Text(stringResource(R.string.ui_zapnete_biometricke_domeny_ktere_chcete_automaticky),
                style = MaterialTheme.typography.bodySmall,
                color = Color(0xFFCBD5E1)
            )
            // Rychlá tlačítka
            FitColumns(Modifier.fillMaxWidth(), spacing = 8.dp) {
                Button(
                    onClick = {
                        enabledCategoryNames = Category.entries.map { it.name }.toSet()
                        isDirty = true
                    },
                    modifier = Modifier.fillMaxWidth()
                ) { Text(stringResource(R.string.ui_zapnout_vse)) }
                OutlinedButton(
                    onClick = {
                        enabledCategoryNames = emptySet()
                        isDirty = true
                    },
                    modifier = Modifier.fillMaxWidth()
                ) { Text(stringResource(R.string.ui_vypnout_vse)) }
            }
            ButtonNote(stringResource(R.string.note_share_all))

            sectionDefs.forEach { (cat, title, bgRes) ->
                val subtitle = app.pulse4.ui.SharingCategoryText.forDirect(directGrants, cat, extraActivityFields)
                val isOn = cat in enabledCategories
                val catColor = cat.unifiedColor()
                Card(
                    shape = RoundedCornerShape(16.dp),
                    border = BorderStroke(1.dp, if (isOn) catColor.copy(alpha = 0.55f) else Color(0xFF1E293B)),
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF0E1524)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 4.dp)
                        .clickable {
                            enabledCategoryNames = if (isOn) enabledCategoryNames - cat.name else enabledCategoryNames + cat.name
                            isDirty = true
                        }
                ) {
                    Box(Modifier.fillMaxWidth()) {
                        ArtworkImage(
                            res = bgRes,
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.matchParentSize(),
                            alpha = if (isOn) 0.28f else 0.12f
                        )
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .background(
                                    Brush.horizontalGradient(
                                        listOf(Color(0xE60A101C), Color(0xCC0E1524))
                                    )
                                )
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            androidx.compose.material3.Surface(
                                shape = CircleShape,
                                color = catColor.copy(alpha = if (isOn) 0.22f else 0.08f),
                                border = BorderStroke(1.dp, catColor.copy(alpha = if (isOn) 0.55f else 0.22f)),
                                modifier = Modifier.size(38.dp)
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(
                                        imageVector = cat.unifiedIcon(),
                                        contentDescription = null,
                                        tint = if (isOn) catColor else MutedText,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }
                            Spacer(Modifier.width(12.dp))
                            Column(Modifier.weight(1f).padding(end = 8.dp)) {
                                Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.ExtraBold, color = Color.White)
                                Text(subtitle, style = MaterialTheme.typography.labelSmall, color = Color(0xFFCBD5E1))
                            }
                            Switch(
                                checked = isOn,
                                onCheckedChange = { checked ->
                                    enabledCategoryNames = if (checked) enabledCategoryNames + cat.name else enabledCategoryNames - cat.name
                                    isDirty = true
                                }
                            )
                        }
                    }
                }
            }

            if (Category.ACTIVITY in enabledCategories) {
                Spacer(Modifier.height(6.dp))
                Text(stringResource(R.string.ui_citlive_detaily_aktivit_vychozi_je_pouze),
                    style = MaterialTheme.typography.labelSmall,
                    color = Color(0xFFFDE68A)
                )
                listOf(
                    Field.ACT_ROUTE to tr("GPS trasa (může odhalit polohu)", "GPS route (may reveal location)"),
                    Field.ACT_EXACT_TIME to tr("Přesný čas startu a konce", "Exact start and end time"),
                    Field.ACT_CHARTS to stringResource(R.string.sharing_activity_charts_option),
                ).forEach { (field, label) ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(
                            checked = field in extraActivityFields,
                            onCheckedChange = { checked ->
                                extraActFieldNames = if (checked) extraActFieldNames + field.name else extraActFieldNames - field.name
                                isDirty = true
                            }
                        )
                        Text(label, style = MaterialTheme.typography.labelSmall, color = Color(0xFFCBD5E1))
                    }
                }
            }

            Text(stringResource(R.string.ui_zdroj_zdravotnich_dat), style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.padding(vertical = 4.dp)
            ) {
                GrantEditor.SourceChoice.entries.forEach { choice ->
                    FilterChip(
                        selected = selectedSourceChoice == choice,
                        onClick = {
                            selectedSourceChoiceName = choice.name
                            sourceModified = true
                            isDirty = true
                        },
                        label = { Text(choice.label) }
                    )
                }
            }
            ButtonNote(stringResource(R.string.note_share_source))

            Text(stringResource(R.string.ui_prijemci_globalniho_sdileni), style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
            if (contacts.isEmpty()) {
                Text(stringResource(R.string.ui_zatim_nemate_sparovane_zadne_kontakty_pridejte),
                    style = MaterialTheme.typography.bodySmall,
                    color = Color(0xFF94A3B8),
                    modifier = Modifier.padding(vertical = 4.dp)
                )
            } else {
                FlowRow(Modifier.padding(vertical = 4.dp)) {
                    FilterChip(
                        selected = selectedRecipients.containsAll(contacts.map { it.identity }),
                        onClick = {
                            val allIds = contacts.map { it.identity }.toSet()
                            selectedRecipients = if (selectedRecipients.containsAll(allIds)) emptySet() else allIds
                            isDirty = true
                        },
                        label = { Text(tr("Všechny kontakty (${contacts.size})", "All contacts (${contacts.size})")) },
                        modifier = Modifier.padding(end = 4.dp)
                    )
                    contacts.forEach { c ->
                        FilterChip(
                            selected = c.identity in selectedRecipients,
                            onClick = {
                                selectedRecipients = if (c.identity in selectedRecipients) selectedRecipients - c.identity else selectedRecipients + c.identity
                                isDirty = true
                            },
                            label = { Text(c.displayName) },
                            modifier = Modifier.padding(end = 4.dp)
                        )
                    }
                }
            }

            if (incompatibleDirectGrants) {
                Spacer(Modifier.height(8.dp))
                Card(
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(1.dp, Color(0xFFF59E0B).copy(alpha = 0.55f)),
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF1F1607)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(stringResource(R.string.ui_mate_vice_samostatnych_primych_opravneni_s),
                            style = MaterialTheme.typography.labelSmall,
                            color = Color(0xFFFDE68A)
                        )
                    }
                }
            }

            Button(
                enabled = (contacts.isNotEmpty() || directGrants.isNotEmpty()) &&
                    (selectedRecipients.isNotEmpty() || directGrants.isNotEmpty()) &&
                    !incompatibleDirectGrants &&
                    currentDiff.hasChanges,
                onClick = { showConfirmSaveDialog = true },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(stringResource(R.string.ui_ulozit_globalni_profil_sdileni))
            }
            ButtonNote(stringResource(R.string.note_share_save))

            if (showConfirmSaveDialog && grantRows != null) {
                val diff = currentDiff
                val isMinor = sl.settings.ageState != app.pulse4.sharing.AgeState.ADULT
                val isRevokingAll = selectedRecipients.isEmpty() || enabledCategories.isEmpty()
                val needsWideningConfirm = !isRevokingAll && (diff.scopeWidened || diff.planRightsWidened)
                val needsGuardianConsent = isMinor && !isRevokingAll &&
                    (diff.addedByRecipient.isNotEmpty() || diff.scopeWidened || diff.planRightsWidened)
                // Zaškrtnutí platí jen pro změny, které dialog právě ukazuje (WideningConsent): otočení ho zachová,
                // jiný rozdíl ne. Po zavření dialogu stav zaniká, nové otevření začíná nezaškrtnuté.
                var confirmedWidening by rememberSaveable { mutableStateOf<Int?>(null) }
                val wideningConfirmed = app.pulse4.ui.WideningConsent.holds(confirmedWidening, diff)
                fun contactName(id: String) = contacts.firstOrNull { it.identity == id }?.displayName ?: id.take(10)
                fun categoryLabel(cat: Category) = sectionDefs.firstOrNull { it.first == cat }?.second ?: cat.name
                fun formatScope(scope: TimeScope): String = when (scope.kind) {
                    TimeScope.Kind.ONCE -> tr("Jednorázově (${scope.from ?: "?"}–${scope.to ?: "?"})", "One-time (${scope.from ?: "?"}–${scope.to ?: "?"})")
                    TimeScope.Kind.FROM -> "Od ${scope.from ?: "?"}"
                    TimeScope.Kind.CONTINUOUS -> tr("Průběžně od ${scope.from ?: "?"}", "Ongoing since ${scope.from ?: "?"}")
                }
                AlertDialog(
                    onDismissRequest = { showConfirmSaveDialog = false },
                    containerColor = Color(0xFF0A101B),
                    titleContentColor = Color.White,
                    textContentColor = Color(0xFFCBD5E1),
                    title = {
                        Text(
                            if (isRevokingAll) tr("Zrušit přímé sdílení?", "Stop direct sharing?") else tr("Potvrdit změny přímého sdílení", "Confirm direct sharing changes"),
                            fontWeight = FontWeight.ExtraBold
                        )
                    },
                    text = {
                        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            diff.addedByRecipient.forEach { (recipientId, cats) ->
                                Text(
                                    tr(
                                        "Nově uvidí ${contactName(recipientId)}: ${cats.joinToString(", ") { categoryLabel(it) }}",
                                        "${contactName(recipientId)} will newly see: ${cats.joinToString(", ") { categoryLabel(it) }}",
                                    ),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = Color(0xFF34D399)
                                )
                            }
                            diff.revealedHistory.forEach { history ->
                                Text(revealedHistoryText(contactName(history.recipient), history), style = MaterialTheme.typography.bodySmall, color = Color(0xFFF59E0B))
                            }
                            diff.removedByRecipient.forEach { (recipientId, cats) ->
                                Text(
                                    tr(
                                        "Přestane vidět ${contactName(recipientId)}: ${cats.joinToString(", ") { categoryLabel(it) }}",
                                        "${contactName(recipientId)} will stop seeing: ${cats.joinToString(", ") { categoryLabel(it) }}",
                                    ),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = Color(0xFFF59E0B)
                                )
                            }
                            if (diff.sourcesChanged) {
                                Text(
                                    tr("Zdroj dat: ${selectedSourceChoice?.label ?: "Vlastní výběr"}", "Data source: ${selectedSourceChoice?.label ?: "Custom selection"}"),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = Color(0xFF38BDF8)
                                )
                            }
                            if (diff.activityFieldsChanged) {
                                Text(stringResource(R.string.ui_zmena_sdilenych_detailu_aktivit),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = Color(0xFF38BDF8)
                                )
                            }
                            if (diff.scopeWidened && diff.newScope != null) {
                                Text(
                                    tr(
                                        "Rozšíření časového rozsahu: ${diff.widenedFromScopes.joinToString(", ") { formatScope(it) }} → ${formatScope(diff.newScope!!)}",
                                        "Wider time range: ${diff.widenedFromScopes.joinToString(", ") { formatScope(it) }} → ${formatScope(diff.newScope!!)}",
                                    ),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = Color(0xFFF59E0B)
                                )
                            } else if (diff.scopeChanged) {
                                Text(
                                    tr(
                                        "Rozsah historie: ${diff.oldScope?.let(::formatScope) ?: "?"} → ${diff.newScope?.let(::formatScope) ?: "?"}",
                                        "History range: ${diff.oldScope?.let(::formatScope) ?: "?"} → ${diff.newScope?.let(::formatScope) ?: "?"}",
                                    ),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = Color(0xFF38BDF8)
                                )
                            }
                            PlanRightsGainedLines(diff.planRightsGained, ::contactName)
                            if (diff.planRightsWidened) {
                                Text(
                                    tr(
                                        "Rozšíření oprávnění k tréninkovým plánům (${diff.widenedPlanIds.sorted().joinToString(", ")}) oproti některému ze slučovaných sdílení.",
                                        "More training plan permissions (${diff.widenedPlanIds.sorted().joinToString(", ")}) than one of the sharings being merged.",
                                    ),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = Color(0xFFF59E0B)
                                )
                            }
                            if (isRevokingAll) {
                                Text(stringResource(R.string.ui_vsechna_prima_globalni_opravneni_budou_odvolana),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = Color(0xFFF59E0B)
                                )
                            } else {
                                Text(stringResource(R.string.ui_sdileni_v_kruzich_a_rodinnych_vazbach),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = Color(0xFF94A3B8)
                                )
                            }
                            if (needsWideningConfirm) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Checkbox(
                                        checked = wideningConfirmed,
                                        onCheckedChange = { confirmedWidening = if (it) app.pulse4.ui.WideningConsent.keyOf(diff) else null },
                                    )
                                    Spacer(Modifier.width(6.dp))
                                    Text(stringResource(R.string.ui_potvrzuji_rozsireni_casoveho_rozsahu_nebo_prav),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = Color(0xFFFDE68A)
                                    )
                                }
                            }
                            if (needsGuardianConsent) {
                                Text(
                                    tr(
                                        "Účet nezletilého: rozšíření se odešle rodiči ke schválení a zapne se až po jeho souhlasu. Zúžení se uloží hned. ",
                                        "Minor's account: an extension is sent to a parent for approval and turns on only with their consent. Narrowing is saved right away. ",
                                    ) +
                                        app.pulse4.ui.Labels.DELIVERED_DATA_NOTE,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = Color(0xFFFDE68A)
                                )
                            }
                        }
                    },
                    confirmButton = {
                        Button(
                            enabled = !needsWideningConfirm || wideningConfirmed,
                            onClick = {
                                showConfirmSaveDialog = false
                                if (incompatibleDirectGrants || !diff.hasChanges) return@Button
                                scope.launch {
                                    val resultMsg = withContext(Dispatchers.IO) {
                                        val now = System.currentTimeMillis()
                                        val self = sl.bridge.ensureStarted().deliveryHash
                                        val saveToday = LocalDate.now(ZoneId.of(sl.settings.zoneId))
                                        val newGrant = GrantEditor.buildGlobalGrant(
                                            id = UUID.randomUUID().toString(),
                                            ownerId = self,
                                            existingDirectGrants = directGrants,
                                            selectedCategories = enabledCategories,
                                            selectedRecipients = selectedRecipients,
                                            extraActivityFields = extraActivityFields,
                                            today = saveToday,
                                            nowMs = now,
                                            sources = resolvedSources,
                                        )
                                        sl.shareService.saveGlobalDirectProfile(
                                            newGrant = newGrant,
                                            existingDirectGrants = directGrants,
                                            nowMs = now,
                                        ).fold(
                                            onSuccess = { saved ->
                                                isDirty = false
                                                if (saved != null) {
                                                    tr(
                                                        "Sdílení uloženo (${CzechPlural.count(enabledCategories.size, "sekce", "sekce", "sekcí", "section", "sections")}, ",
                                                        "Sharing saved (${CzechPlural.count(enabledCategories.size, "sekce", "sekce", "sekcí", "section", "sections")}, ",
                                                    ) +
                                                        tr(
                                                            "${CzechPlural.count(saved.fields.size, "pole", "pole", "polí", "field", "fields")}) a zařazeno k odeslání.",
                                                            "${CzechPlural.count(saved.fields.size, "pole", "pole", "polí", "field", "fields")}) and queued for sending.",
                                                        )
                                                } else {
                                                    tr("Přímé sdílení bylo vypnuto. Kruhy zůstaly beze změny.", "Direct sharing was turned off. Circles stay unchanged.")
                                                }
                                            },
                                            onFailure = { err ->
                                                err.message ?: tr("Sdílení se nepodařilo uložit.", "The sharing could not be saved.")
                                            }
                                        )
                                    }
                                    notice = resultMsg
                                }
                            }
                        ) {
                            Text(
                                when {
                                    isRevokingAll -> tr("Potvrdit odvolání", "Confirm revocation")
                                    needsGuardianConsent -> tr("Odeslat rodiči ke schválení", "Send to parent for approval")
                                    else -> tr("Potvrdit a uložit", "Confirm and save")
                                },
                                fontWeight = FontWeight.Bold
                            )
                        }
                    },
                    dismissButton = {
                        TextButton(onClick = { showConfirmSaveDialog = false }) { Text(stringResource(R.string.ui_zrusit), color = Color(0xFF94A3B8)) }
                    }
                )
            }

            if (onOpenSharingOverview != null) {
                Spacer(Modifier.height(6.dp))
                OutlinedButton(
                    onClick = onOpenSharingOverview,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(stringResource(R.string.ui_otevrit_sdileni_a_opravneni))
                }
                ButtonNote(stringResource(R.string.note_share_overview))
            }
        }

        // Výsledek akce dole ve Snackbaru, ne v kartě mimo dohled (bod 38).
        SettingsNotice(notice) { notice = null }

        SectionTitle(tr("Přehled aktivních oprávnění (${activeGrants.size})", "Active permissions (${activeGrants.size})"))
        if (activeGrants.isEmpty()) {
            Text(stringResource(R.string.ui_momentalne_nejsou_aktivni_zadna_opravneni_ke), style = MaterialTheme.typography.bodySmall, color = Color(0xFF94A3B8))
        }
        activeGrants.forEach { g ->
            Card(
                shape = RoundedCornerShape(16.dp),
                border = BorderStroke(1.dp, Color(0xFF2DD4BF).copy(alpha = 0.35f)),
                colors = CardDefaults.cardColors(containerColor = Color(0xFF0A101B)),
                modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)
            ) {
                Column(Modifier.padding(14.dp)) {
                    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, itemVerticalAlignment = Alignment.CenterVertically) {
                        Text(
                            tr(
                                "Sdílím · ${pluralStringResource(R.plurals.ui2_recipients, g.recipients.size, g.recipients.size)} · ",
                                "I share · ${pluralStringResource(R.plurals.ui2_recipients, g.recipients.size, g.recipients.size)} · ",
                            ) +
                                "${pluralStringResource(R.plurals.ui2_fields, g.fields.size, g.fields.size)}",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.ExtraBold,
                            color = Color.White
                        )
                        TextButton(onClick = { pendingRevokeGrantId = g.id }) {
                            Text(stringResource(R.string.ui_odvolat), color = MaterialTheme.colorScheme.error)
                        }
                    }
                    Text(g.fields.joinToString { app.pulse4.ui.Labels.field(it) }, style = MaterialTheme.typography.labelSmall, color = Color(0xFF94A3B8))
                    grantConsentStates[g.id]?.let { st ->
                        Spacer(Modifier.height(6.dp))
                        ConsentStateChip(st)
                    }
                }
            }
        }

        pendingRevokeGrantId?.let { id -> activeGrants.firstOrNull { it.id == id } }?.let { g ->
            AlertDialog(
                onDismissRequest = { pendingRevokeGrantId = null },
                containerColor = Color(0xFF0A101B),
                titleContentColor = Color.White,
                textContentColor = Color(0xFFCBD5E1),
                title = { Text(stringResource(R.string.ui_odvolat_opravneni), fontWeight = FontWeight.ExtraBold) },
                text = {
                    DialogText(
                        tr(
                            "Sdílení pro ${CzechPlural.count(g.recipients.size, "příjemce", "příjemce", "příjemců", "recipient", "recipients")} (${CzechPlural.count(g.fields.size, "pole", "pole", "polí", "field", "fields")}) se okamžitě zastaví a data se u příjemce smažou, pokud je nedostává i přes jiné sdílení.",
                            "Sharing for ${CzechPlural.count(g.recipients.size, "příjemce", "příjemce", "příjemců", "recipient", "recipients")} (${CzechPlural.count(g.fields.size, "pole", "pole", "polí", "field", "fields")}) stops immediately and the recipient's data is deleted unless they also get it through another sharing.",
                        ),
                        style = MaterialTheme.typography.bodySmall
                    )
                },
                confirmButton = {
                    Button(onClick = {
                        val targetId = g.id
                        pendingRevokeGrantId = null
                        scope.launch {
                            withContext(Dispatchers.IO) {
                                val now = System.currentTimeMillis()
                                sl.shareService.revoke(targetId, now)
                                sl.shareService.planAndEnqueue(now)
                                sl.shareService.scheduleShare()
                            }
                            notice = tr("Sdílení odvoláno.", "Sharing revoked.")
                        }
                    }) { Text(stringResource(R.string.ui_odvolat)) }
                },
                dismissButton = {
                    TextButton(onClick = { pendingRevokeGrantId = null }) { Text(stringResource(R.string.ui_zrusit), color = Color(0xFF94A3B8)) }
                }
            )
        }
    }
}
