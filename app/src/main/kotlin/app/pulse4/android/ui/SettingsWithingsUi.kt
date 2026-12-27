package app.pulse4.android.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Login
import androidx.compose.material.icons.outlined.LinkOff
import androidx.compose.material.icons.outlined.Sync
import androidx.compose.material.icons.outlined.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.pulse4.android.R
import app.pulse4.android.data.toRow
import app.pulse4.android.di.ServiceLocator
import app.pulse4.android.ui.theme.MutedText
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.ui.Labels
import app.pulse4.ui.SyncProvider
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Účet Withings a vše kolem váhy: četnost stahování, filtr, váha dítěte, ruční zápis a import. */
@Composable
internal fun WithingsSettings(sl: ServiceLocator) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val states by remember(sl) { sl.db.areaStates().all() }.collectAsStateWithLifecycle(emptyList())
    val wState by sl.withings.state.collectAsStateWithLifecycle()
    var minKgInput by remember { mutableStateOf("") }
    var maxKgInput by remember { mutableStateOf("") }
    var manualWeightKg by remember { mutableStateOf("") }
    val noticeState = remember { mutableStateOf<String?>(null) }
    var notice by noticeState
    var syncing by remember { mutableStateOf(false) }
    val tickState = remember { mutableStateOf(0) }
    var tick by tickState
    var withingsDisconnecting by remember { mutableStateOf(false) }
    // R4-5: odpojení nikdy na UI vlákně – čeká na zámek autentizace (max. 5 s) a ukazuje průběh.
    val confirm = rememberConfirmAction()
    ConfirmActionHost(confirm)
    val disconnectWithings: () -> Unit = {
        if (!withingsDisconnecting) {
            confirm.ask(
                "Odpojit Withings?",
                "Pulse4 přestane stahovat váhu a další měření z Withings. Už stažená data zůstanou. " +
                    "Pro opětovné připojení se budete muset znovu přihlásit.",
                "Odpojit",
            ) {
                if (!withingsDisconnecting) {
                    withingsDisconnecting = true
                    notice = WITHINGS_DISCONNECTING_TEXT
                    scope.launch {
                        val ok = withContext(Dispatchers.IO) { runCatchingCancellable { sl.withings.disconnect() }.getOrDefault(false) }
                        withingsDisconnecting = false
                        notice = if (ok) "Withings byl odpojen." else WITHINGS_DISCONNECT_BUSY_TEXT
                        tick++
                    }
                }
            }
        }
    }
    var showFilter by remember { mutableStateOf(false) }
    var showWebLoginDialog by remember { mutableStateOf(false) }
    var webLoginMode by remember { mutableStateOf(WithingsDialogMode.FullLogin) }

    val contacts by remember(sl) { sl.db.contacts().all() }.collectAsStateWithLifecycle(emptyList())
    val wCfg by io(tick) {
        WithingsSettingsSnapshot(
            profileLabel = sl.settings.withingsProfileLabel,
            filterEnabled = sl.settings.weightFilterEnabled,
            minKg = sl.settings.weightFilterMinKg,
            maxKg = sl.settings.weightFilterMaxKg,
            childRecipientIdentity = sl.settings.childRecipientIdentity,
            acceptFromParent = sl.settings.acceptWeightFromParent,
            childWithingsUserId = sl.withings.childUserId()
        )
    }
    val csvLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            notice = withContext(Dispatchers.IO) {
                val bytes = ctx.contentResolver.openInputStream(uri)?.use { it.readAtMost(WITHINGS_CSV_MAX_BYTES) }
                    ?: return@withContext "Soubor nelze přečíst nebo je příliš velký."
                // Vážení a hodnoty opravdu uložené po vyřazeních a důvody přeskočených řádků (H1-V11).
                sl.withings.importCsv(bytes).summary()
            }
            tick++
        }
    }
    val webSession by io(tick) { sl.withings.loadWebSession() }
    // Single source of truth for the child label (follows the R4-6 binding, never an adult profile).
    val shownChild by io(tick) { sl.withings.displayedChild() }
    val wConnected = wState is app.pulse4.android.di.WithingsUiState.Connected || webSession?.isConnected() == true
    val latestBody by io(tick + states.size) { sl.withings.latestBodyComposition(730) }

    if (showWebLoginDialog) {
        WithingsWebLoginDialog(
            sl = sl,
            mode = webLoginMode,
            onDismiss = { showWebLoginDialog = false },
            onSuccess = { profile ->
                showWebLoginDialog = false
                notice = "Withings připojen k profilu: ${profile.displayName}"
                tick++
            }
        )
    }

    val conn = wState as? app.pulse4.android.di.WithingsUiState.Connected
    val failed = wState as? app.pulse4.android.di.WithingsUiState.Failed
    val profName = conn?.userName ?: webSession?.primaryUserName ?: wCfg?.profileLabel?.ifBlank { null }
    val wSyncState = states.firstOrNull { it.area == "withings.WEIGHT" }
    val lastWithingsSyncMs = wSyncState?.lastSuccessMs ?: conn?.lastSyncMs ?: webSession?.lastSyncMs

    SettingsPageColumn {
        if (failed != null) {
            Card(
                Modifier.fillMaxWidth().padding(bottom = 12.dp),
                shape = RoundedCornerShape(14.dp),
                colors = CardDefaults.cardColors(containerColor = Color(0xFF450A0A)),
                border = BorderStroke(1.dp, Color(0xFFEF4444).copy(alpha = 0.8f))
            ) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            Icons.Outlined.Warning,
                            contentDescription = null,
                            tint = Color(0xFFEF4444),
                            modifier = Modifier.size(22.dp)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.ui_withings_vyzaduje_prihlaseni_obnoveni),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                            color = Color.White
                        )
                    }
                    Text(
                        failed.message.takeIf { it.isNotBlank() }
                            ?: "Přihlášení k Withings vypršelo. Aby se data dál stahovala, přihlaste se znovu heslem, nebo účet odpojte.",
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFFFCA5A5)
                    )
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Button(
                            onClick = {
                                webLoginMode = WithingsDialogMode.Reconnect
                                showWebLoginDialog = true
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFDC2626)),
                            modifier = Modifier.weight(1.3f)
                        ) {
                            Icon(Icons.AutoMirrored.Outlined.Login, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(stringResource(R.string.ui_znovu_prihlasit), fontWeight = FontWeight.Bold)
                        }
                        OutlinedButton(
                            onClick = disconnectWithings,
                            enabled = !withingsDisconnecting,
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = Color(0xFFFCA5A5)),
                            border = BorderStroke(1.dp, Color(0xFFEF4444).copy(alpha = 0.6f)),
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(Icons.Outlined.LinkOff, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(stringResource(R.string.ui_odpojit))
                        }
                    }
                }
            }
        }

        if (wConnected) {
            SettingsCard("Withings účet", if (failed == null) "Propojeno" else null) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                profName ?: "Withings Uživatel",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                                color = Color.White
                            )
                            Text(
                                "Připojeno účtem Withings (ID ${conn?.userId ?: webSession?.primaryUserId?.toString() ?: ""})",
                                style = MaterialTheme.typography.bodySmall,
                                color = Color(0xFF38BDF8)
                            )
                            val shownChildName = shownChild?.displayName
                            if (shownChildName != null) {
                                Text(
                                    "Dětský profil: $shownChildName",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = Color(0xFFA7F3D0)
                                )
                            }
                        }
                    }

                    Text(stringResource(R.string.ui_stahuje_kompletni_telesna_data_vahu_tuku),
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFF94A3B8)
                    )

                    if (lastWithingsSyncMs != null && lastWithingsSyncMs > 0L) {
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(stringResource(R.string.ui_posledni_synchronizace), style = MaterialTheme.typography.labelSmall, color = Color(0xFF94A3B8))
                            Text(fmt.time(lastWithingsSyncMs), style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold, color = Color(0xFF10B981))
                        }
                    }
                    if (!wSyncState?.lastError.isNullOrBlank()) {
                        Text(
                            "Poslední chyba: ${Labels.syncError(wSyncState.lastError.orEmpty())}",
                            style = MaterialTheme.typography.labelSmall,
                            color = Color(0xFFF87171)
                        )
                        WithingsPartialSyncDetails(wSyncState.lastError, states) { fmt.time(it) }
                    }

                    // Adult profiles are intentionally never listed or switchable here: Withings shares data
                    // between the adults of an account, so only the (bound) child is shown (see label above).

                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            enabled = !syncing,
                            onClick = {
                                if (failed != null) {
                                    webLoginMode = WithingsDialogMode.Reconnect
                                    showWebLoginDialog = true
                                } else {
                                    scope.launch {
                                        syncing = true
                                        val outcome = withContext(Dispatchers.IO) {
                                            sl.withings.renewSession(manualTriggered = true)
                                            val res = runCatchingCancellable { sl.withings.runImport(System.currentTimeMillis()) }.getOrNull()
                                            sl.withings.describeSync(res)
                                        }
                                        syncing = false
                                        notice = withingsSyncNotice(outcome) { fmt.time(it) }.text(ctx)
                                        tick++
                                    }
                                }
                            },
                            colors = if (failed != null) ButtonDefaults.buttonColors(containerColor = Color(0xFFDC2626)) else ButtonDefaults.buttonColors(),
                            modifier = Modifier.weight(1.3f)
                        ) {
                            Icon(
                                if (failed != null) Icons.AutoMirrored.Outlined.Login else Icons.Outlined.Sync,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(if (syncing) "Stahuji…" else if (failed != null) "Znovu přihlásit" else "Synchronizovat", maxLines = 1, softWrap = false)
                        }

                        OutlinedButton(
                            onClick = {
                                webLoginMode = WithingsDialogMode.SelectProfilesOnly
                                showWebLoginDialog = true
                            },
                            modifier = Modifier.weight(1f)
                        ) { Text(stringResource(R.string.ui_zmenit_profil), maxLines = 1, softWrap = false) }
                    }

                    Row(
                        Modifier.fillMaxWidth().padding(top = 4.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(stringResource(R.string.ui_odebrani_propojeni_uctu),
                            style = MaterialTheme.typography.labelSmall,
                            color = MutedText
                        )
                        OutlinedButton(
                            onClick = disconnectWithings,
                            enabled = !withingsDisconnecting,
                            border = BorderStroke(1.dp, Color(0xFFEF4444).copy(alpha = 0.5f)),
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = Color(0xFFEF4444)),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                        ) {
                            Icon(Icons.Outlined.LinkOff, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(stringResource(R.string.ui_odpojit_withings), style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }
        } else {
            SettingsCard("Přihlášení Withings účtem") {
                WithingsNativeLoginForm(
                    sl = sl,
                    onLoggedIn = { res ->
                        val primaryName = res.profiles.firstOrNull { it.isPrimary }?.displayName
                            ?: res.profiles.firstOrNull()?.displayName
                            ?: "Hlavní"
                        notice = "Přihlášeno k Withings profilu $primaryName."
                        tick++
                        if (res.profiles.size > 1) {
                            webLoginMode = WithingsDialogMode.SelectProfilesOnly
                            showWebLoginDialog = true
                        }
                    },
                    onNotice = { notice = it }
                )
            }
        }

        WithingsMeasurementsCard(latestBody.orEmpty())
        SyncIntervalCard(SyncProvider.WITHINGS, sl)

        // Ochranný filtr – aby se do vašeho grafu nepletlo vážení dítěte
        val filterOn = wCfg?.filterEnabled ?: true
        val curMin = wCfg?.minKg ?: 45.0
        val curMax = wCfg?.maxKg ?: 130.0
        SettingsCard("Filtr cizích vážení") {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f).clickable { showFilter = !showFilter }) {
                    Text("Jen ${curMin.toInt()}–${curMax.toInt()} kg", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                    Text(
                        if (showFilter) "Skrýt ▲" else "Upravit ▼",
                        style = MaterialTheme.typography.labelSmall,
                        color = Color(0xFF38BDF8)
                    )
                }
                Switch(
                    checked = filterOn,
                    onCheckedChange = { on -> scope.launch(Dispatchers.IO) { sl.settings.weightFilterEnabled = on; tick++ } }
                )
            }
            if (showFilter) {
                Text(stringResource(R.string.ui_vazeni_mimo_rozsah_dite_na_vaze),
                    style = MaterialTheme.typography.labelSmall,
                    color = Color(0xFF94A3B8)
                )
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OutlinedTextField(
                        value = minKgInput.ifEmpty { curMin.toInt().toString() },
                        onValueChange = { minKgInput = it },
                        label = { Text(stringResource(R.string.ui_od_kg)) },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedTextField(
                        value = maxKgInput.ifEmpty { curMax.toInt().toString() },
                        onValueChange = { maxKgInput = it },
                        label = { Text(stringResource(R.string.ui_do_kg)) },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    Button(
                        onClick = {
                            val mn = minKgInput.replace(',', '.').toDoubleOrNull() ?: curMin
                            val mx = maxKgInput.replace(',', '.').toDoubleOrNull() ?: curMax
                            if (mn in 5.0..250.0 && mx > mn) {
                                scope.launch(Dispatchers.IO) {
                                    sl.settings.weightFilterMinKg = mn
                                    sl.settings.weightFilterMaxKg = mx
                                    notice = "Filtr ${mn.toInt()}–${mx.toInt()} kg uložen."
                                    tick++
                                }
                            } else notice = "Neplatný rozsah."
                        },
                        modifier = Modifier.weight(0.8f)
                    ) { Text(stringResource(R.string.ui_ok), maxLines = 1, softWrap = false) }
                }
            }
        }

        SettingsCard(stringResource(R.string.settings_manual_title)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = manualWeightKg,
                    onValueChange = { manualWeightKg = it },
                    label = { Text(stringResource(R.string.ui_vaha_kg)) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    singleLine = true,
                    modifier = Modifier.weight(1.4f)
                )
                Button(
                    onClick = {
                        val kg = manualWeightKg.replace(',', '.').toDoubleOrNull()
                        if (kg != null && kg in 5.0..250.0) {
                            scope.launch {
                                withContext(Dispatchers.IO) {
                                    val now = System.currentTimeMillis()
                                    val today = LocalDate.now(ZoneId.of(sl.settings.zoneId)).toString()
                                    val obs = app.pulse4.domain.MetricObservation(
                                        id = "manual-weight-$now",
                                        provider = app.pulse4.domain.Provider.MANUAL,
                                        accountId = "local",
                                        externalId = "mw-$now",
                                        type = app.pulse4.domain.MetricType.WEIGHT,
                                        startUtcMs = now,
                                        endUtcMs = now,
                                        value = kg,
                                        zoneId = sl.settings.zoneId,
                                        localDate = today
                                    )
                                    sl.db.observations().upsert(listOf(obs.toRow()))
                                }
                                manualWeightKg = ""
                                notice = "Váha ${fmt.weight(kg)} uložena."
                            }
                        } else notice = "Zadejte platnou váhu v kg (např. 75.4)."
                    },
                    modifier = Modifier.weight(1f)
                ) { Text(stringResource(R.string.ui_zapsat), maxLines = 1, softWrap = false) }
            }
            OutlinedButton(
                onClick = { csvLauncher.launch(arrayOf("text/*", "application/*")) },
                modifier = Modifier.fillMaxWidth()
            ) { Text(stringResource(R.string.ui_import_csv_z_aplikace_withings), maxLines = 1, softWrap = false) }
        }

        ChildWeightCard(
            sl = sl,
            connected = wConnected,
            config = wCfg,
            childName = shownChild?.displayName,
            contacts = contacts,
            noticeState = noticeState,
            tickState = tickState,
            onChooseProfile = {
                webLoginMode = WithingsDialogMode.SelectProfilesOnly
                showWebLoginDialog = true
            },
        )

        WithingsDiagnosticsCard(sl = sl, refreshKey = tick)
        // Výsledek akce dole ve Snackbaru, ne v kartě mimo dohled (bod 38).
        SettingsNotice(notice) { notice = null }
    }
}

internal data class WithingsSettingsSnapshot(
    val profileLabel: String,
    val filterEnabled: Boolean,
    val minKg: Double,
    val maxKg: Double,
    val childRecipientIdentity: String,
    val acceptFromParent: Boolean,
    val childWithingsUserId: String?,
)
