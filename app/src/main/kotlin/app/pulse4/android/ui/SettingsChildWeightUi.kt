@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package app.pulse4.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import app.pulse4.android.R
import app.pulse4.android.data.ContactRow
import app.pulse4.android.di.ServiceLocator
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.domain.tr
import app.pulse4.ui.CzechPlural
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Váha dítěte: profil v účtu Withings, telefon dítěte, který ji dostává, a příjem vlastní váhy od rodiče. */
@Composable
internal fun ChildWeightCard(
    sl: ServiceLocator,
    connected: Boolean,
    config: WeightSettingsSnapshot?,
    childName: String?,
    contacts: List<ContactRow>,
    noticeState: MutableState<String?>,
    tickState: MutableState<Int>,
    onChooseProfile: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var notice by noticeState
    var tick by tickState
    var childWeightSendKg by remember { mutableStateOf("") }
    UnsavedDraft(childWeightSendKg.isNotBlank())
    val childUid = config?.childWithingsUserId
    // StrictMode (L5): čtení relace (soubor + Keystore) mimo hlavní vlákno.
    val childSession = io(tick) { sl.withings.loadWebSession() }.value
    val childProfiles = childSession?.let {
        app.pulse4.withings.WithingsProfiles.children(it.allProfiles, it.primaryUserId)
    }.orEmpty()
    val verifiedChildIds by androidx.compose.runtime.produceState(
        initialValue = emptySet<String>(),
        tick,
    ) {
        value = withContext(Dispatchers.IO) {
            runCatchingCancellable {
                val selfId = sl.bridge.ensureStarted().deliveryHash
                sl.shareService.familyLinks()
                    .filter { it.status == app.pulse4.sharing.FamilyLinkStatus.VERIFIED && it.parentId == selfId }
                    .map { it.childId }
                    .toSet()
            }.getOrDefault(emptySet())
        }
    }
    val hasChildConfig = childUid != null || (config?.childRecipientIdentity ?: "").isNotBlank() || verifiedChildIds.isNotEmpty()

    SettingsExpandableCard(
        stringResource(R.string.ui_rodina_detsky_profil),
        when {
            hasChildConfig -> tr("Aktivní přeposílání váhy dítěte", "Active forwarding of the child's weight")
            config?.acceptFromParent == true -> tr("Přijímání váhy od rodiče zapnuto", "Receiving weight from a parent is on")
            else -> tr("Volitelné, pokud má dítě vlastní telefon", "Optional, if the child has their own phone")
        },
        if (hasChildConfig) SettingsGood else SettingsMuted,
    ) {
        Text(stringResource(R.string.ui_withings_nepovoluje_detem_do_16_let),
            style = MaterialTheme.typography.bodySmall,
            color = Color(0xFF94A3B8)
        )

        if (connected) {
            Text(stringResource(R.string.ui_t_1_detsky_profil_na_withings_vaze),
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Bold,
                color = Color.White
            )

            if (childProfiles.isNotEmpty()) {
                FlowRow(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    childProfiles.forEach { cp ->
                        val isSelected = cp.id.toString() == childUid
                        FilterChip(
                            selected = isSelected,
                            onClick = {
                                scope.launch(Dispatchers.IO) {
                                    val s = sl.withings.loadWebSession() ?: return@launch
                                    // selectProfiles(null) means "keep current child", so disconnect explicitly.
                                    if (isSelected) sl.withings.disconnectChild()
                                    else sl.withings.selectProfiles(s.primaryUserId, cp.id)
                                    notice = if (isSelected) tr("Dětský profil odpojen.", "Child profile disconnected.") else tr("Vybrán dětský profil ${cp.displayName}.", "Child profile ${cp.displayName} selected.")
                                    tick++
                                }
                            },
                            label = { Text(cp.displayName, maxLines = 1, softWrap = false) }
                        )
                    }
                }
            }

            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedButton(
                    onClick = {
                        onChooseProfile()
                    },
                    modifier = Modifier.weight(1f)
                ) {
                    Text(
                        if (childUid != null) tr(
                            "Změnit profil (${childName ?: "ID $childUid"})",
                            "Change profile (${childName ?: "ID $childUid"})",
                        ) else tr("Přiřadit profil dítěte", "Assign a child's profile"),
                        maxLines = 1,
                        softWrap = false
                    )
                }
                if (childUid != null) {
                    TextButton(onClick = {
                        scope.launch {
                            withContext(Dispatchers.IO) { sl.withings.disconnectChild() }
                            notice = tr("Dětský profil odpojen.", "Child profile disconnected.")
                            tick++
                        }
                    }) {
                        Text(stringResource(R.string.ui_odpojit), color = MaterialTheme.colorScheme.error)
                    }
                }
            }
            ButtonNote(stringResource(if (childUid == null) R.string.note_child_profile else R.string.note_child_disconnect))

            Text(stringResource(R.string.ui_t_2_telefon_ditete_jen_overene_deti),
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Bold,
                color = Color.White
            )
            // R4-6: pevná vazba dítě ↔ Withings profil. Zobrazujeme jen ověřené dětské vazby
            // (nebo již navázané děti kvůli možnosti Odebrat) — dospělé kontakty ze sdílení se sem nepletou.
            val childBindings by androidx.compose.runtime.produceState(
                initialValue = emptyMap<String, app.pulse4.android.di.WithingsService.ChildWithingsBinding>(),
                contacts, tick,
            ) {
                value = withContext(Dispatchers.IO) {
                    contacts.mapNotNull { c ->
                        runCatchingCancellable { sl.withings.childBinding(c.identity) }.getOrNull()?.let { c.identity to it }
                    }.toMap()
                }
            }
            val boundChildIds = childBindings.filterValues {
                it.status != app.pulse4.android.di.WithingsService.ChildBindingStatus.UNBOUND
            }.keys
            val childContacts = filterEligibleChildContacts(contacts, verifiedChildIds, boundChildIds)

            if (childContacts.isEmpty()) {
                Text(stringResource(R.string.ui_nemate_propojene_zadne_dite_dospele_kontakty),
                    style = MaterialTheme.typography.bodySmall,
                    color = Color(0xFF94A3B8)
                )
                AddChildButton()
            } else {
                var addChildFor by remember { mutableStateOf<app.pulse4.android.data.ContactRow?>(null) }
                var addChildCandidates by remember {
                    mutableStateOf<List<app.pulse4.withings.WithingsUserProfile>>(emptyList())
                }
                var addChildSelectedUid by remember { mutableStateOf<Long?>(null) }

                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    childContacts.forEach { c ->
                        val binding = childBindings[c.identity]
                        val bound = binding != null &&
                            binding.status != app.pulse4.android.di.WithingsService.ChildBindingStatus.UNBOUND
                        val isSelected = config?.childRecipientIdentity == c.identity
                        Column {
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                FilterChip(
                                    selected = isSelected,
                                    onClick = {
                                        scope.launch(Dispatchers.IO) {
                                            if (bound) {
                                                if (!isSelected) sl.withings.selectChildRecipient(c.identity)
                                            } else {
                                                val candidates = runCatchingCancellable { sl.withings.childProfileCandidates() }.getOrDefault(emptyList())
                                                withContext(Dispatchers.Main) {
                                                    addChildCandidates = candidates
                                                    addChildSelectedUid = candidates.singleOrNull()?.id
                                                    addChildFor = c
                                                }
                                            }
                                            tick++
                                        }
                                    },
                                    label = { Text(c.displayName, maxLines = 1, softWrap = false) },
                                    modifier = Modifier.weight(1f, fill = false)
                                )
                                if (bound) {
                                    TextButton(onClick = {
                                        scope.launch(Dispatchers.IO) {
                                            sl.withings.removeChild(c.identity)
                                            notice = tr(
                                                "Dítě ${c.displayName} odebráno (vazba na Withings profil smazána).",
                                                "Child ${c.displayName} removed (the link to the Withings profile was deleted).",
                                            )
                                            tick++
                                        }
                                    }) {
                                        Text(stringResource(R.string.ui_odebrat), color = MaterialTheme.colorScheme.error)
                                    }
                                } else {
                                    Text(stringResource(R.string.ui_priradit_vahu), style = MaterialTheme.typography.bodySmall, color = Color(0xFF94A3B8))
                                }
                            }
                            if (bound) {
                                Text(
                                    tr(
                                        "Withings profil: ${binding.profileName ?: "ID ${binding.withingsUid}"}",
                                        "Withings profile: ${binding.profileName ?: "ID ${binding.withingsUid}"}",
                                    ),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = Color(0xFF94A3B8)
                                )
                                if (binding.status == app.pulse4.android.di.WithingsService.ChildBindingStatus.PROFILE_MISSING) {
                                    Text(
                                        tr(
                                            "Navázaný Withings profil (ID ${binding.withingsUid}) už na účtu není – váhy se tomuto dítěti nepřeposílají. Odeberte dítě a přidejte ho znovu.",
                                            "The linked Withings profile (ID ${binding.withingsUid}) is no longer on the account – weights are not forwarded to this child. Remove the child and add them again.",
                                        ),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = Color(0xFFF59E0B)
                                    )
                                }
                            }
                        }
                    }
                }

                addChildFor?.let { child ->
                    AlertDialog(
                        onDismissRequest = { addChildFor = null },
                        title = { Text(tr("Přidat dítě ${child.displayName}", "Add child ${child.displayName}")) },
                        text = {
                            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                if (addChildCandidates.isEmpty()) {
                                    Text(stringResource(R.string.ui_na_uctu_withings_neni_zadny_detsky))
                                    PlaceButton(tr("Otevřít Withings", "Open Withings"), leave = { addChildFor = null }) { openSettings(app.pulse4.ui.SettingsPage.WITHINGS) }
                                } else {
                                    Text(stringResource(R.string.ui_ktery_detsky_profil_withings_patri_tomuto))
                                    addChildCandidates.forEach { p ->
                                        FilterChip(
                                            selected = addChildSelectedUid == p.id,
                                            onClick = { addChildSelectedUid = p.id },
                                            label = { Text(p.displayName, maxLines = 1, softWrap = false) }
                                        )
                                    }
                                }
                            }
                        },
                        confirmButton = {
                            Button(
                                enabled = addChildSelectedUid != null,
                                onClick = {
                                    val uid = addChildSelectedUid ?: return@Button
                                    addChildFor = null
                                    scope.launch(Dispatchers.IO) {
                                        val ok = sl.withings.addChild(child.identity, uid.toString())
                                        notice = if (ok) tr("Dítě ${child.displayName} přidáno.", "Child ${child.displayName} added.") else tr(
                                            "Dítě už má jinou vazbu nebo je tento Withings profil už přiřazen jinému dítěti.",
                                            "The child already has another link, or this Withings profile is already assigned to another child.",
                                        )
                                        tick++
                                    }
                                }
                            ) { Text(stringResource(R.string.ui_pridat)) }
                        },
                        dismissButton = {
                            TextButton(onClick = { addChildFor = null }) { Text(stringResource(R.string.ui_zrusit)) }
                        }
                    )
                }

                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Button(
                        onClick = {
                            scope.launch(Dispatchers.IO) {
                                val sent = sl.withings.syncAndForwardChildWeights(System.currentTimeMillis())
                                notice = if (sent > 0) tr(
                                    "${CzechPlural.word(sent, "Odesláno", "Odeslána", "Odesláno", "Sent", "Sent")} $sent vážení dítěte.",
                                    "${CzechPlural.word(sent, "Sent", "Sent", "Sent", "Sent", "Sent")} $sent weigh-ins of the child.",
                                )
                                else if ((config?.childRecipientIdentity ?: "").isBlank()) tr("Vyberte, komu posílat.", "Choose who to send to.")
                                else tr("Nic nového k odeslání.", "Nothing new to send.")
                                tick++
                            }
                        },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(stringResource(R.string.ui_odeslat_mereni_ditete), maxLines = 1, softWrap = false)
                    }
                }
                ButtonNote(stringResource(R.string.note_child_send))

                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OutlinedTextField(
                        value = childWeightSendKg,
                        onValueChange = { childWeightSendKg = it },
                        label = { Text(stringResource(R.string.ui_nebo_rucni_vaha_ditete_kg)) },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        singleLine = true,
                        modifier = Modifier.weight(1.4f)
                    )
                    OutlinedButton(
                        onClick = {
                            val kg = childWeightSendKg.replace(',', '.').toDoubleOrNull()
                            val childId = config?.childRecipientIdentity.orEmpty()
                            if (childId.isBlank()) {
                                notice = tr("Vyberte, komu posílat.", "Choose who to send to.")
                            } else if (kg != null && kg in 5.0..150.0) {
                                scope.launch(Dispatchers.IO) {
                                    val now = System.currentTimeMillis()
                                    val today = LocalDate.now(ZoneId.of(sl.settings.zoneId)).toString()
                                    val obs = app.pulse4.android.di.WithingsService.manualChildWeight(kg, now, sl.settings.zoneId, today)
                                    val ok = sl.withings.forwardSingleWeightToChild(obs, now, excludeFromParent = false)
                                    childWeightSendKg = ""
                                    notice = if (ok) tr("${fmt.weight(kg)} odesláno dítěti.", "${fmt.weight(kg)} sent to the child.") else tr("Odeslání se nezdařilo.", "Sending failed.")
                                    tick++
                                }
                            } else notice = tr("Zadejte platnou váhu v kg.", "Enter a valid weight in kg.")
                        },
                        modifier = Modifier.weight(1f)
                    ) { Text(stringResource(R.string.ui_poslat), maxLines = 1, softWrap = false) }
                }
            }
        }

        Box(Modifier.fillMaxWidth().height(1.dp).background(Color(0xFF1E293B)))

        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f).padding(end = 8.dp)) {
                Text(stringResource(R.string.ui_prijimat_moji_vahu_od_rodice),
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = Color.White
                )
                Text(stringResource(R.string.ui_zapnete_na_telefonu_ditete_vaha_zaslana),
                    style = MaterialTheme.typography.labelSmall,
                    color = Color(0xFF94A3B8)
                )
            }
            Switch(
                checked = config?.acceptFromParent ?: false,
                onCheckedChange = { on ->
                    scope.launch(Dispatchers.IO) {
                        sl.settings.acceptWeightFromParent = on
                        if (on) sl.shareService.sendFamilyWeightResyncRequests()
                        tick++
                    }
                }
            )
        }
    }
}

internal fun filterEligibleChildContacts(
    contacts: List<ContactRow>,
    verifiedChildIds: Set<String>,
    boundChildIds: Set<String>,
): List<ContactRow> =
    contacts.filter { it.identity in verifiedChildIds || it.identity in boundChildIds }
