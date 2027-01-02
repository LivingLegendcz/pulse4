package app.pulse4.android.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.pulse4.android.BuildConfig
import app.pulse4.android.R
import app.pulse4.android.data.AreaStateRow
import app.pulse4.android.di.ServiceLocator
import app.pulse4.android.reticulum.LoginResult
import app.pulse4.android.security.SecretStore
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.domain.tr
import app.pulse4.provider.ProviderError
import app.pulse4.provider.SyncArea
import app.pulse4.ui.Labels
import app.pulse4.ui.SourceHealth
import app.pulse4.ui.Status
import app.pulse4.ui.SyncProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Oblasti stahované z Garminu a jejich názvy na stránce Garmin Connect; váha chodí z Withings. */
private val garminAreas get() = listOf(
    SyncArea.SLEEP to tr("Spánek", "Sleep"),
    SyncArea.HRV to tr("Variabilita tepu (HRV)", "Heart rate variability (HRV)"),
    SyncArea.BODY_BATTERY to "Body Battery",
    SyncArea.HEART_RATE to tr("Tep", "Heart rate"),
    SyncArea.STEPS_STRESS to tr("Kroky a stres", "Steps and stress"),
    SyncArea.ACTIVITIES to tr("Sportovní aktivity", "Sports activities"),
    SyncArea.HEALTH_SNAPSHOT to tr("Zdravotní snímky", "Health Snapshots"),
)

/** Všechno od Garminu na jedné stránce: účet Garmin Connect a čtení přímo z hodinek. */
@Composable
internal fun GarminSettings(sl: ServiceLocator, deviceFirst: Boolean) = SettingsPageColumn {
    if (deviceFirst) GarminDeviceCards(sl, deviceFirst)
    GarminAccountCards(sl)
    if (!deviceFirst) GarminDeviceCards(sl, deviceFirst)
}

/** Účet Garmin Connect: přihlášení, stav a četnost stahování, osobní API klíč. */
@Composable
private fun GarminAccountCards(sl: ServiceLocator) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val states by remember(sl) { sl.db.areaStates().all() }.collectAsStateWithLifecycle(emptyList())
    var apiKey by remember { mutableStateOf("") }
    var editingGarminKey by rememberSaveable { mutableStateOf(false) }
    var editingGarminLogin by rememberSaveable { mutableStateOf(false) }
    var email by rememberSaveable { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var mfa by rememberSaveable { mutableStateOf("") }
    var needMfa by rememberSaveable { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }
    var syncing by remember { mutableStateOf(false) }
    var tick by remember { mutableStateOf(0) }
    UnsavedDraft(apiKey.isNotEmpty() || password.isNotEmpty() || mfa.isNotEmpty())
    val confirm = rememberConfirmAction()
    ConfirmActionHost(confirm)
    var showKeyHelp by remember { mutableStateOf(false) }
    // Datum vypršení klíče zadává uživatel podle portálu Garminu; API sděluje jen platnost access tokenu (H2-11).
    val keyExpires by io(tick + states.size) { sl.secrets.getString(SecretStore.GARMIN_API_KEY_EXPIRES)?.toLongOrNull() }
    val keyExpiryZone = rememberSettingsZone(sl)
    val keyExpiryToday by rememberToday(sl)
    val pickKeyExpiry: () -> Unit = {
        showGarminKeyExpiryPicker(
            ctx,
            initial = keyExpires?.let { Status.keyExpiryDate(it, keyExpiryZone) } ?: keyExpiryToday,
            canClear = keyExpires != null,
            onPicked = { date ->
                val expiresAt = Status.keyExpiryEndOf(date, keyExpiryZone)
                scope.launch(Dispatchers.IO) {
                    sl.secrets.putString(SecretStore.GARMIN_API_KEY_EXPIRES, expiresAt.toString())
                    tick++
                }
            },
            onCleared = {
                scope.launch(Dispatchers.IO) {
                    sl.secrets.delete(SecretStore.GARMIN_API_KEY_EXPIRES)
                    tick++
                }
            },
        )
    }
    val savedGarminKey by io(tick) { sl.secrets.getString(SecretStore.GARMIN_API_KEY) }
    val hasGarminKey = !savedGarminKey.isNullOrBlank()
    val garminLoggedInFromStore by io(tick) { sl.secrets.getString(SecretStore.GARMIN_EXT_TOKENS) != null }
    // H2-V03: přihlášení k jinému účtu Garmin – nejdřív rozhodnutí o datech předchozího účtu, pak synchronizace.
    val garminAccountChangePending by io(tick) {
        val guard = app.pulse4.android.di.GarminAccountGuard.of(sl)
        guard.rememberCurrent(sl.garminExt.accountEmail())
        guard.pending
    }
    if (garminAccountChangePending == true) {
        val doneText = stringResource(R.string.garmin_account_changed_done)
        fun decide(remove: Boolean) {
            scope.launch {
                syncing = true
                withContext(Dispatchers.IO) {
                    val guard = app.pulse4.android.di.GarminAccountGuard.of(sl)
                    if (remove) guard.removePrevious() else guard.keepPrevious()
                    runCatchingCancellable { sl.importService.runAll(System.currentTimeMillis()) }
                }
                notice = doneText
                syncing = false
                tick++
            }
        }
        GarminAccountChangeDialog(busy = syncing, onKeep = { decide(remove = false) }, onRemove = { decide(remove = true) })
    }
    var garminLoggedInImmediate by remember { mutableStateOf<Boolean?>(null) }
    val garminLoggedIn = garminLoggedInImmediate ?: garminLoggedInFromStore

    // Systémový výběr účtu (Nastavení → Účty), bez nebezpečných oprávnění
    val accountPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val pickedName = result.data?.getStringExtra(android.accounts.AccountManager.KEY_ACCOUNT_NAME)
        if (!pickedName.isNullOrBlank()) email = pickedName
    }

    fun openUrl(url: String) {
        runCatchingCancellable { ctx.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, Uri.parse(url))) }
    }

    val connected = hasGarminKey || garminLoggedIn == true
    fun summarizeGarminSync(res: Map<SyncArea, app.pulse4.provider.AreaResult>?): String =
        app.pulse4.ui.GarminSyncSummary.summarize(res, fmt)

    SettingsSection(stringResource(R.string.settings_garmin_account))
    if (connected) SettingsCard(artwork = CardArt.Cloud) {
        val health = garminHealth(connected = true, states)
        StateHeading(if (health == SourceHealth.FAILED) stringResource(R.string.settings_source_failed_short) else health.text(garminLastSuccess(states)), health.color())
        Button(
            enabled = !syncing,
            onClick = {
                scope.launch {
                    syncing = true
                    notice = null
                    val res = withContext(Dispatchers.IO) {
                        runCatchingCancellable {
                            sl.importService.runAll(System.currentTimeMillis(), app.pulse4.android.di.ImportScope.GARMIN)
                        }.getOrNull()
                    }
                    notice = summarizeGarminSync(res)
                    syncing = false
                    tick++
                }
            },
            modifier = Modifier.fillMaxWidth(),
        ) { Text(if (syncing) tr("Stahuji…", "Downloading…") else tr("Synchronizovat Garmin nyní", "Sync Garmin now")) }
        ButtonNote(stringResource(R.string.settings_garmin_sync_note))
    }
    if (connected) GarminSyncStatusCard(states)

    val signInTitle = tr("Přihlášení Garmin Connect", "Garmin Connect sign-in")
    val signIn: @Composable ColumnScope.() -> Unit = {
        if (garminLoggedIn == true && !editingGarminLogin) {
            CardLead(stringResource(R.string.ui_sifrovana_relace_ulozena_v_keystore))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedButton(
                    onClick = { editingGarminLogin = true },
                    modifier = Modifier.weight(1f)
                ) { Text(stringResource(R.string.ui_prepojit_ucet), maxLines = 1, softWrap = false) }
                // H2-12: odhlášení jako odebrání klíče nebo odpojení Withings potvrzuje uživatel.
                val logoutTitle = stringResource(R.string.garmin_logout_title)
                val logoutText = stringResource(R.string.garmin_logout_text)
                val logoutLabel = stringResource(R.string.ui_odhlasit)
                TextButton(onClick = {
                    confirm.ask(logoutTitle, logoutText, logoutLabel) {
                        garminLoggedInImmediate = false
                        editingGarminLogin = false
                        scope.launch(Dispatchers.IO) {
                            sl.garminExt.logout()
                            sl.importService.clearUnconfiguredGarminErrors()
                            tick++
                        }
                        notice = tr("Odhlášeno z Garmin Connect.", "Signed out of Garmin Connect.")
                    }
                }) { Text(logoutLabel, color = MaterialTheme.colorScheme.error) }
            }
            ButtonNote(stringResource(R.string.settings_garmin_relogin_note))
        } else {
            CardLead(stringResource(R.string.ui_pro_prime_stahovani_metrik_aktivit_a))
            // Audit 2026-12-22 (9, finding 41): the Garmin password and code stay out of screenshots and
            // the recent-apps preview. An empty form holds no secret: without this condition a signed-out
            // user could not take a screenshot of anything on the page, such as the watch card below.
            if (password.isNotEmpty() || mfa.isNotEmpty() || needMfa) SecureWindowEffect()
            OutlinedTextField(
                value = email,
                onValueChange = { email = it },
                label = { Text(stringResource(R.string.ui_e_mail)) },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            TextButton(
                onClick = {
                    runCatchingCancellable {
                        accountPickerLauncher.launch(
                            android.accounts.AccountManager.newChooseAccountIntent(null, null, null, null, null, null, null)
                        )
                    }.onFailure { notice = tr("Výběr účtu nelze otevřít.", "The account picker cannot be opened.") }
                }
            ) { Text(stringResource(R.string.ui_vyplnit_e_mail_z_uctu_v), maxLines = 1, softWrap = false) }
            OutlinedTextField(
                value = password,
                onValueChange = { password = it },
                label = { Text(stringResource(R.string.ui_heslo)) },
                supportingText = { Text(stringResource(R.string.ui_muze_doplnit_bitwarden_spravce_hesel)) },
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            if (needMfa || mfa.isNotBlank() || sl.garminExt.hasPendingMfa()) {
                OutlinedTextField(
                    value = mfa,
                    onValueChange = { mfa = it },
                    label = { Text(stringResource(R.string.ui_overovaci_kod_overovaci_aplikace_totp_e)) },
                    placeholder = { Text(stringResource(R.string.ui_zadejte_kod_pokud_jej_garmin_vyzadal)) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }
            Button(
                enabled = !syncing && ((mfa.isNotBlank() && (needMfa || email.isNotBlank())) || (email.isNotBlank() && password.isNotBlank())),
                onClick = {
                    scope.launch {
                        syncing = true
                        var loginSucceeded = false
                        val loginMsg = withContext(Dispatchers.IO) {
                            try {
                                val r = if (mfa.isNotBlank() && (needMfa || sl.garminExt.hasPendingMfa())) {
                                    sl.garminExt.resumeMfa(mfa)
                                } else {
                                    sl.garminExt.loginPassword(email, password)
                                }
                                when (r) {
                                    LoginResult.Ok -> {
                                        loginSucceeded = true
                                        null
                                    }
                                    LoginResult.NeedsMfa -> {
                                        needMfa = true
                                        tr(
                                            "Zadejte ověřovací kód z e-mailu, SMS nebo ověřovací aplikace (TOTP) do pole výše a klikněte na Potvrdit kód.",
                                            "Enter the verification code from your email, SMS or authenticator app (TOTP) in the field above and tap Confirm code.",
                                        )
                                    }
                                }
                            } catch (e: ProviderError.MfaRequired) {
                                needMfa = true
                                Labels.loginError(e)
                            } catch (e: Exception) {
                                Labels.loginError(e)
                            }
                        }
                        if (loginSucceeded) {
                            // Okamžitě skryjeme pole pro heslo a přepneme kartu na přihlášený účet:
                            password = ""
                            mfa = ""
                            needMfa = false
                            editingGarminLogin = false
                            garminLoggedInImmediate = true
                            val otherAccount = withContext(Dispatchers.IO) {
                                app.pulse4.android.di.GarminAccountGuard.of(sl)
                                    .onLogin(sl.garminExt.accountEmail() ?: email, System.currentTimeMillis())
                            }
                            tick++
                            if (otherAccount) {
                                // Synchronizaci spustí až volba v dialogu (ponechat / odstranit data předchozího účtu).
                                notice = null
                                syncing = false
                                return@launch
                            }
                            notice = tr("Přihlášeno do Garmin Connect ($email). Probíhá synchronizace dat…", "Signed in to Garmin Connect ($email). Syncing data…")
                            val syncRes = withContext(Dispatchers.IO) {
                                runCatchingCancellable { sl.importService.runAll(System.currentTimeMillis()) }.getOrNull()
                            }
                            notice = tr("Přihlášeno do Garmin Connect. ", "Signed in to Garmin Connect. ") + summarizeGarminSync(syncRes)
                        } else {
                            notice = loginMsg
                        }
                        syncing = false
                        tick++
                    }
                },
                modifier = Modifier.fillMaxWidth()
            ) { Text(if (syncing) tr("Přihlašuji a synchronizuji…", "Signing in and syncing…") else if (needMfa || mfa.isNotBlank()) tr("Potvrdit kód a přihlásit", "Confirm code and sign in") else tr("Přihlásit", "Sign in")) }
            ButtonNote(stringResource(R.string.settings_garmin_login_note))
            if (garminLoggedIn == true && editingGarminLogin) {
                TextButton(onClick = { editingGarminLogin = false }) {
                    Text(stringResource(R.string.ui_zrusit_upravu))
                }
            }
        }
    }
    if (garminLoggedIn == true && !editingGarminLogin) SettingsExpandableCard(signInTitle, email.ifBlank { tr("Přihlášeno", "Signed in") }, SettingsGood, content = signIn, artwork = CardArt.Identity)
    else SettingsCard(signInTitle, content = signIn, artwork = CardArt.Identity)

    SyncIntervalCard(SyncProvider.GARMIN, sl)

    SettingsExpandableCard(
        tr("Osobní API klíč", "Personal API key"),
        stringResource(if (hasGarminKey) R.string.ui_ulozen else R.string.settings_api_key_optional),
        if (hasGarminKey) SettingsGood else SettingsMuted,
        artwork = CardArt.Key,
    ) {
        Text(stringResource(R.string.ui_oficialni_personal_api_klic_pro_cteni),
            style = MaterialTheme.typography.bodySmall,
            color = Color(0xFF94A3B8)
        )
        if (showKeyHelp) {
            HelpBox(
                listOf(
                    tr("Přihlaste se na Garmin Developer Portal.", "Sign in to the Garmin Developer Portal."),
                    tr("V sekci Personal API vygenerujte klíč (začíná GCDC_).", "Generate a key in the Personal API section (it starts with GCDC_)."),
                    tr("Vložte ho sem a klikněte na Uložit a synchronizovat.", "Paste it here and tap Save and sync."),
                    stringResource(R.string.ui2_garmin_key_expiry_help),
                )
            ) {
                OutlinedButton(
                    onClick = { openUrl("https://developer.garmin.com/gc-developer-program/") },
                    modifier = Modifier.fillMaxWidth()
                ) { Text(stringResource(R.string.ui_otevrit_developer_garmin_com), maxLines = 1, softWrap = false) }
            }
        }

        if (hasGarminKey && !editingGarminKey) {
            val maskedKey = remember(savedGarminKey) {
                val k = savedGarminKey.orEmpty().trim()
                if (k.length > 10) "${k.take(6)}••••••••${k.takeLast(4)}" else tr("Bezpečně uložen v telefonu", "Stored safely on the phone")
            }
            Row(
                Modifier.fillMaxWidth().padding(vertical = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        maskedKey,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Bold,
                        color = Color.White
                    )
                    Status.keyExpiry(keyExpires, System.currentTimeMillis())?.let { exp ->
                        Text(
                            stringResource(R.string.ui2_garmin_key_validity, exp.text),
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = if (exp.warn) MaterialTheme.colorScheme.error else Color(0xFF10B981)
                        )
                    } ?: Text(stringResource(R.string.ui_klic_bezpecne_ulozen_v_keystore),
                        style = MaterialTheme.typography.labelSmall,
                        color = Color(0xFF10B981)
                    )
                    TextButton(onClick = pickKeyExpiry, contentPadding = PaddingValues(horizontal = 0.dp, vertical = 4.dp)) {
                        Text(
                            stringResource(if (keyExpires == null) R.string.ui2_garmin_key_expiry_set else R.string.ui2_garmin_key_expiry_change),
                            style = MaterialTheme.typography.labelSmall,
                        )
                    }
                }
            }

            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = {
                        apiKey = ""
                        editingGarminKey = true
                    },
                    modifier = Modifier.weight(1f)
                ) { Text(stringResource(R.string.ui_zmenit_klic), maxLines = 1, softWrap = false) }
                TextButton(
                    onClick = {
                        confirm.ask(
                            tr("Odebrat Garmin klíč?", "Remove the Garmin key?"),
                            tr(
                                "Synchronizace z Garminu se zastaví, dokud nezadáte nový osobní API klíč. Už stažená data zůstanou.",
                                "Garmin sync stops until you enter a new personal API key. Data already downloaded stays.",
                            ),
                            tr("Odebrat klíč", "Remove key"),
                        ) {
                            scope.launch(Dispatchers.IO) {
                                sl.secrets.delete(SecretStore.GARMIN_API_KEY)
                                sl.secrets.delete(SecretStore.GARMIN_API_KEY_EXPIRES)
                                sl.importService.clearUnconfiguredGarminErrors()
                                notice = tr("Osobní API klíč byl odebrán.", "The personal API key was removed.")
                                tick++
                            }
                        }
                    }
                ) { Text(stringResource(R.string.ui_odebrat_klic), color = MaterialTheme.colorScheme.error) }
            }
            ButtonNote(stringResource(R.string.settings_garmin_key_change_note))
        } else {
            OutlinedTextField(
                value = apiKey,
                onValueChange = { apiKey = it },
                label = { Text(stringResource(R.string.ui_osobni_klic_gcdc)) },
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    enabled = !syncing && apiKey.isNotBlank(),
                    onClick = {
                        val trimmed = apiKey.trim().removePrefix("ApiKey ").trim()
                        scope.launch {
                            syncing = true
                            notice = withContext(Dispatchers.IO) {
                                if (trimmed.startsWith("W3") || (trimmed.startsWith("[") && trimmed.contains("oauth_token"))) {
                                    val parsed = sl.garminExt.parseTokens(trimmed)
                                    if (parsed != null) {
                                        sl.secrets.delete(SecretStore.GARMIN_API_KEY)
                                        sl.secrets.delete(SecretStore.GARMIN_API_KEY_EXPIRES)
                                        apiKey = ""
                                        editingGarminKey = false
                                        val res = runCatchingCancellable { sl.importService.runAll(System.currentTimeMillis()) }.getOrNull()
                                        tr("Přihlášení ke Garminu je uložené. ", "The Garmin sign-in is saved. ") + summarizeGarminSync(res)
                                    } else {
                                        sl.secrets.putString(SecretStore.GARMIN_API_KEY, trimmed)
                                        sl.secrets.delete(SecretStore.GARMIN_API_KEY_EXPIRES)
                                        apiKey = ""
                                        editingGarminKey = false
                                        val res = runCatchingCancellable { sl.importService.runAll(System.currentTimeMillis()) }.getOrNull()
                                        tr("Klíč uložen. ", "Key saved. ") + summarizeGarminSync(res)
                                    }
                                } else {
                                    sl.secrets.putString(SecretStore.GARMIN_API_KEY, trimmed)
                                    // Datum vypršení patřilo předchozímu klíči; u nového ho uživatel zadá znovu.
                                    sl.secrets.delete(SecretStore.GARMIN_API_KEY_EXPIRES)
                                    apiKey = ""
                                    editingGarminKey = false
                                    val res = runCatchingCancellable { sl.importService.runAll(System.currentTimeMillis()) }.getOrNull()
                                    tr("Klíč uložen. ", "Key saved. ") + summarizeGarminSync(res)
                                }
                            }
                            syncing = false
                            tick++
                        }
                    },
                    modifier = Modifier.weight(1f)
                ) { Text(if (syncing) tr("Ověřuji a stahuji…", "Checking and downloading…") else tr("Uložit a synchronizovat", "Save and sync"), maxLines = 1, softWrap = false) }
                if (hasGarminKey && editingGarminKey) {
                    OutlinedButton(
                        onClick = {
                            apiKey = ""
                            editingGarminKey = false
                        }
                    ) { Text(stringResource(R.string.ui_zrusit), maxLines = 1, softWrap = false) }
                }
            }
            ButtonNote(stringResource(R.string.settings_garmin_key_save_note))
        }
        TextButton(onClick = { showKeyHelp = !showKeyHelp }) { Text(stringResource(R.string.ui_kde_ziskat)) }
    }
    // Výsledek akce dole ve Snackbaru, ne v kartě mimo dohled (bod 38).
    SettingsNotice(notice) { notice = null }
}

/** Čas a chyba stahování každé oblasti; při chybě je karta rozbalená rovnou. */
@Composable
private fun GarminSyncStatusCard(states: List<AreaStateRow>) {
    val health = garminHealth(connected = true, states)
    SettingsExpandableCard(stringResource(R.string.settings_status_title), stringResource(R.string.settings_status_body), startOpen = health.needsAttention, artwork = CardArt.Checklist) {
        // Váha chodí hlavně odjinud, z Garminu se ukáže jen tehdy, když se ji nepovedlo stáhnout.
        val weightFailed = states.any { it.area == SyncArea.WEIGHT.name && !it.lastError.isNullOrBlank() }
        (garminAreas + listOfNotNull((SyncArea.WEIGHT to tr("Váha", "Weight")).takeIf { weightFailed })).forEach { (area, label) ->
            val st = states.firstOrNull { it.area == area.name }
            val error = st?.lastError?.takeIf { it.isNotBlank() }
            SettingsValueRow(
                label,
                st?.lastSuccessMs?.let { fmt.time(it) } ?: if (error != null) tr("Selhalo", "Failed") else tr("Zatím nestaženo", "Nothing downloaded yet"),
                valueColor = if (error != null) errorColor(error) else if (st?.lastSuccessMs != null) SettingsGood else SettingsMuted,
                error = error?.let { if (SourceHealth.onlyNetwork(it)) stringResource(R.string.settings_area_offline) else tr("Chyba: ${Labels.syncError(it)}", "Error: ${Labels.syncError(it)}") },
                errorColor = errorColor(error.orEmpty()),
            )
        }
    }
}

private fun errorColor(code: String) = if (SourceHealth.onlyNetwork(code)) SettingsWarn else SettingsBad

private fun garminRows(states: List<AreaStateRow>) = states.filter { row -> garminAreas.any { it.first.name == row.area } }

internal fun garminLastSuccess(states: List<AreaStateRow>): Long? = garminRows(states).mapNotNull { it.lastSuccessMs }.maxOrNull()

/** Stav účtu Garmin pro přehled i stránku; chyba kterékoli oblasti znamená, že něco chybí. */
internal fun garminHealth(connected: Boolean, states: List<AreaStateRow>): SourceHealth = SourceHealth.of(
    connected, signInExpired = false, errors = garminRows(states).mapNotNull { row -> row.lastError?.takeIf { it.isNotBlank() } }, garminLastSuccess(states),
)

/** Hodinky Garmin napřímo: Bluetooth (experimentální nebo už spárované) a USB kabel. */
@Composable
private fun GarminDeviceCards(sl: ServiceLocator, deviceFirst: Boolean) {
    val experimental by sl.settings.experimentalToolsEnabledFlow.collectAsStateWithLifecycle()
    val paired by io(Unit) { sl.garminDirect.address != null }
    val syncs by sl.garminDirect.companion.syncs.collectAsStateWithLifecycle()
    val cable by sl.garminUsb.running.collectAsStateWithLifecycle()
    val readHere by io(listOf(paired, syncs, cable)) { sl.garminDirect.address != null || sl.garminUsb.status().lastSyncMs != null }
    SettingsSection(stringResource(R.string.settings_garmin_device))
    if (BuildConfig.DEBUG || experimental || paired == true) GarminDirectCard(sl) else SettingsCard(artwork = CardArt.Experiment) { ExperimentalToolsSwitch(sl) }
    if (readHere == true) WatchToGarminCard(sl, syncs to cable)
    GarminUsbMtpCard(sl, deviceFirst)
}
