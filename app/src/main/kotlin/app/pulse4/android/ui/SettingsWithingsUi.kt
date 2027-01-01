package app.pulse4.android.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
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
import app.pulse4.android.di.ServiceLocator
import app.pulse4.android.ui.theme.MutedText
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.domain.tr
import app.pulse4.ui.Labels
import app.pulse4.ui.SyncProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Účet Withings pro všechna jejich zařízení: přihlášení, četnost stahování a import souboru z jejich aplikace. */
@Composable
internal fun WithingsSettings(sl: ServiceLocator) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val states by remember(sl) { sl.db.areaStates().all() }.collectAsStateWithLifecycle(emptyList())
    val wState by sl.withings.state.collectAsStateWithLifecycle()
    var notice by remember { mutableStateOf<String?>(null) }
    var syncing by remember { mutableStateOf(false) }
    var tick by remember { mutableStateOf(0) }
    var withingsDisconnecting by remember { mutableStateOf(false) }
    // R4-5: odpojení nikdy na UI vlákně – čeká na zámek autentizace (max. 5 s) a ukazuje průběh.
    val confirm = rememberConfirmAction()
    ConfirmActionHost(confirm)
    val disconnectWithings: () -> Unit = {
        if (!withingsDisconnecting) {
            confirm.ask(
                tr("Odpojit Withings?", "Disconnect Withings?"),
                tr(
                    "Pulse4 přestane stahovat váhu a další měření z Withings. Už stažená data zůstanou. ",
                    "Pulse4 will stop downloading weight and other measurements from Withings. Data already downloaded stays. ",
                ) +
                    tr("Pro opětovné připojení se budete muset znovu přihlásit.", "To reconnect you will have to sign in again."),
                tr("Odpojit", "Disconnect"),
            ) {
                if (!withingsDisconnecting) {
                    withingsDisconnecting = true
                    notice = WITHINGS_DISCONNECTING_TEXT
                    scope.launch {
                        val ok = withContext(Dispatchers.IO) { runCatchingCancellable { sl.withings.disconnect() }.getOrDefault(false) }
                        withingsDisconnecting = false
                        notice = if (ok) tr("Withings byl odpojen.", "Withings was disconnected.") else WITHINGS_DISCONNECT_BUSY_TEXT
                        tick++
                    }
                }
            }
        }
    }
    var showWebLoginDialog by remember { mutableStateOf(false) }
    var webLoginMode by remember { mutableStateOf(WithingsDialogMode.FullLogin) }

    val profileLabel by io(tick) { sl.settings.withingsProfileLabel }
    val csvLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            notice = withContext(Dispatchers.IO) {
                val bytes = ctx.contentResolver.openInputStream(uri)?.use { it.readAtMost(WITHINGS_CSV_MAX_BYTES) }
                    ?: return@withContext tr("Soubor nelze přečíst nebo je příliš velký.", "The file cannot be read or is too large.")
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

    if (showWebLoginDialog) {
        WithingsWebLoginDialog(
            sl = sl,
            mode = webLoginMode,
            onDismiss = { showWebLoginDialog = false },
            onSuccess = { profile ->
                showWebLoginDialog = false
                notice = tr("Withings připojen k profilu: ${profile.displayName}", "Withings connected to profile: ${profile.displayName}")
                tick++
            }
        )
    }

    val conn = wState as? app.pulse4.android.di.WithingsUiState.Connected
    val failed = wState as? app.pulse4.android.di.WithingsUiState.Failed
    val profName = conn?.userName ?: webSession?.primaryUserName ?: profileLabel?.ifBlank { null }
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
                            ?: tr(
                                "Přihlášení k Withings vypršelo. Aby se data dál stahovala, přihlaste se znovu heslem, nebo účet odpojte.",
                                "The Withings sign-in expired. To keep downloading data, sign in again with your password or disconnect the account.",
                            ),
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
                    ButtonNote(stringResource(R.string.note_withings_reconnect))
                }
            }
        }

        if (wConnected) {
            SettingsCard(tr("Withings účet", "Withings account"), if (failed == null) tr("Propojeno", "Connected") else null) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                profName ?: tr("Withings Uživatel", "Withings user"),
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                                color = Color.White
                            )
                            Text(
                                tr(
                                    "Připojeno účtem Withings (ID ${conn?.userId ?: webSession?.primaryUserId?.toString() ?: ""})",
                                    "Connected with a Withings account (ID ${conn?.userId ?: webSession?.primaryUserId?.toString() ?: ""})",
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = Color(0xFF38BDF8)
                            )
                            val shownChildName = shownChild?.displayName
                            if (shownChildName != null) {
                                Text(
                                    tr("Dětský profil: $shownChildName", "Child profile: $shownChildName"),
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
                        FlowRow(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(stringResource(R.string.ui_posledni_synchronizace), style = MaterialTheme.typography.labelSmall, color = Color(0xFF94A3B8))
                            Text(fmt.time(lastWithingsSyncMs), style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold, color = Color(0xFF10B981))
                        }
                    }
                    if (!wSyncState?.lastError.isNullOrBlank()) {
                        Text(
                            tr("Poslední chyba: ${Labels.syncError(wSyncState.lastError.orEmpty())}", "Last error: ${Labels.syncError(wSyncState.lastError.orEmpty())}"),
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
                            Text(if (syncing) tr("Stahuji…", "Downloading…") else if (failed != null) tr("Znovu přihlásit", "Sign in again") else tr("Synchronizovat", "Sync"), maxLines = 1, softWrap = false)
                        }

                        OutlinedButton(
                            onClick = {
                                webLoginMode = WithingsDialogMode.SelectProfilesOnly
                                showWebLoginDialog = true
                            },
                            modifier = Modifier.weight(1f)
                        ) { Text(stringResource(R.string.ui_zmenit_profil), maxLines = 1, softWrap = false) }
                    }
                    ButtonNote(stringResource(R.string.note_withings_sync))

                    FlowRow(
                        Modifier.fillMaxWidth().padding(top = 4.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        itemVerticalAlignment = Alignment.CenterVertically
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
                    ButtonNote(stringResource(R.string.note_withings_disconnect))
                }
            }
        } else {
            SettingsCard(tr("Přihlášení Withings účtem", "Sign in with a Withings account")) {
                WithingsNativeLoginForm(
                    sl = sl,
                    onLoggedIn = { res ->
                        val primaryName = res.profiles.firstOrNull { it.isPrimary }?.displayName
                            ?: res.profiles.firstOrNull()?.displayName
                            ?: tr("Hlavní", "Main")
                        notice = tr("Přihlášeno k Withings profilu $primaryName.", "Signed in to the Withings profile ${primaryName}.")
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

        if (wConnected) WeightToGarminCard(sl, refreshKey = tick) { notice = it }

        SyncIntervalCard(SyncProvider.WITHINGS, sl)

        SettingsCard(stringResource(R.string.settings_withings_csv_title)) {
            OutlinedButton(
                onClick = { csvLauncher.launch(arrayOf("text/*", "application/*")) },
                modifier = Modifier.fillMaxWidth()
            ) { Text(stringResource(R.string.ui_import_csv_z_aplikace_withings), maxLines = 1, softWrap = false) }
            ButtonNote(stringResource(R.string.note_withings_csv))
        }

        WithingsDiagnosticsCard(sl = sl, refreshKey = tick)
        // Výsledek akce dole ve Snackbaru, ne v kartě mimo dohled (bod 38).
        SettingsNotice(notice) { notice = null }
    }
}
