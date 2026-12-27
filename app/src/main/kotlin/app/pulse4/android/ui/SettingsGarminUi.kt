package app.pulse4.android.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.material3.Text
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
private val garminAreas = listOf(
    SyncArea.SLEEP to "Spánek",
    SyncArea.HRV to "Variabilita tepu (HRV)",
    SyncArea.BODY_BATTERY to "Body Battery",
    SyncArea.HEART_RATE to "Tep",
    SyncArea.STEPS_STRESS to "Kroky a stres",
    SyncArea.ACTIVITIES to "Sportovní aktivity",
)

/** Účet Garmin Connect: přihlášení, stav a četnost stahování, osobní API klíč. */
@Composable
internal fun GarminSettings(sl: ServiceLocator) {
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

    SettingsPageColumn {
        if (connected) {
            GarminSyncStatusCard(states)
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
            ) { Text(if (syncing) "Stahuji…" else "Synchronizovat Garmin nyní") }
        }

        SettingsCard("Přihlášení Garmin Connect", if (garminLoggedIn == true) "Přihlášeno" else null) {
            Text(stringResource(R.string.ui_pro_prime_stahovani_metrik_aktivit_a),
                style = MaterialTheme.typography.bodySmall,
                color = Color(0xFF94A3B8)
            )
            if (garminLoggedIn == true && !editingGarminLogin) {
                Row(
                    Modifier.fillMaxWidth().padding(vertical = 4.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            email.ifBlank { "Garmin Connect účet" },
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            color = Color.White
                        )
                        Text(stringResource(R.string.ui_sifrovana_relace_ulozena_v_keystore),
                            style = MaterialTheme.typography.labelSmall,
                            color = Color(0xFF10B981)
                        )
                    }
                }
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
                            notice = "Odhlášeno z Garmin Connect."
                        }
                    }) { Text(logoutLabel, color = MaterialTheme.colorScheme.error) }
                }
            } else {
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
                        }.onFailure { notice = "Výběr účtu nelze otevřít." }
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
                                            "Zadejte ověřovací kód z e-mailu, SMS nebo ověřovací aplikace (TOTP) do pole výše a klikněte na Potvrdit kód."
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
                                notice = "Přihlášeno do Garmin Connect ($email). Probíhá synchronizace dat…"
                                val syncRes = withContext(Dispatchers.IO) {
                                    runCatchingCancellable { sl.importService.runAll(System.currentTimeMillis()) }.getOrNull()
                                }
                                notice = "Přihlášeno do Garmin Connect. " + summarizeGarminSync(syncRes)
                            } else {
                                notice = loginMsg
                            }
                            syncing = false
                            tick++
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                ) { Text(if (syncing) "Přihlašuji a synchronizuji…" else if (needMfa || mfa.isNotBlank()) "Potvrdit kód a přihlásit" else "Přihlásit") }
                if (garminLoggedIn == true && editingGarminLogin) {
                    TextButton(onClick = { editingGarminLogin = false }) {
                        Text(stringResource(R.string.ui_zrusit_upravu))
                    }
                }
            }
        }

        SyncIntervalCard(SyncProvider.GARMIN, sl)

        SettingsExpandableCard(
            "Osobní API klíč",
            stringResource(if (hasGarminKey) R.string.ui_ulozen else R.string.settings_api_key_optional),
            if (hasGarminKey) SettingsGood else SettingsMuted,
        ) {
            Text(stringResource(R.string.ui_oficialni_personal_api_klic_pro_cteni),
                style = MaterialTheme.typography.bodySmall,
                color = Color(0xFF94A3B8)
            )
            if (showKeyHelp) {
                HelpBox(
                    listOf(
                        "Přihlaste se na Garmin Developer Portal.",
                        "V sekci Personal API vygenerujte klíč (začíná GCDC_).",
                        "Vložte ho sem a klikněte na Uložit a synchronizovat.",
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
                    if (k.length > 10) "${k.take(6)}••••••••${k.takeLast(4)}" else "Bezpečně uložen v telefonu"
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
                                "Odebrat Garmin klíč?",
                                "Synchronizace z Garminu se zastaví, dokud nezadáte nový osobní API klíč. Už stažená data zůstanou.",
                                "Odebrat klíč",
                            ) {
                                scope.launch(Dispatchers.IO) {
                                    sl.secrets.delete(SecretStore.GARMIN_API_KEY)
                                    sl.secrets.delete(SecretStore.GARMIN_API_KEY_EXPIRES)
                                    sl.importService.clearUnconfiguredGarminErrors()
                                    notice = "Osobní API klíč byl odebrán."
                                    tick++
                                }
                            }
                        }
                    ) { Text(stringResource(R.string.ui_odebrat_klic), color = MaterialTheme.colorScheme.error) }
                }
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
                                            "Přihlášení ke Garminu je uložené. " + summarizeGarminSync(res)
                                        } else {
                                            sl.secrets.putString(SecretStore.GARMIN_API_KEY, trimmed)
                                            sl.secrets.delete(SecretStore.GARMIN_API_KEY_EXPIRES)
                                            apiKey = ""
                                            editingGarminKey = false
                                            val res = runCatchingCancellable { sl.importService.runAll(System.currentTimeMillis()) }.getOrNull()
                                            "Klíč uložen. " + summarizeGarminSync(res)
                                        }
                                    } else {
                                        sl.secrets.putString(SecretStore.GARMIN_API_KEY, trimmed)
                                        // Datum vypršení patřilo předchozímu klíči; u nového ho uživatel zadá znovu.
                                        sl.secrets.delete(SecretStore.GARMIN_API_KEY_EXPIRES)
                                        apiKey = ""
                                        editingGarminKey = false
                                        val res = runCatchingCancellable { sl.importService.runAll(System.currentTimeMillis()) }.getOrNull()
                                        "Klíč uložen. " + summarizeGarminSync(res)
                                    }
                                }
                                syncing = false
                                tick++
                            }
                        },
                        modifier = Modifier.weight(1f)
                    ) { Text(if (syncing) "Ověřuji a stahuji…" else "Uložit a synchronizovat", maxLines = 1, softWrap = false) }
                    if (hasGarminKey && editingGarminKey) {
                        OutlinedButton(
                            onClick = {
                                apiKey = ""
                                editingGarminKey = false
                            }
                        ) { Text(stringResource(R.string.ui_zrusit), maxLines = 1, softWrap = false) }
                    }
                }
            }
            TextButton(onClick = { showKeyHelp = !showKeyHelp }) { Text(stringResource(R.string.ui_kde_ziskat)) }
        }
        // Výsledek akce dole ve Snackbaru, ne v kartě mimo dohled (bod 38).
        SettingsNotice(notice) { notice = null }
    }
}

/** Souhrn stahování z Garminu na jeden řádek; rozbalením čas a chyba každé oblasti. */
@Composable
private fun GarminSyncStatusCard(states: List<AreaStateRow>) {
    val health = garminHealth(connected = true, states)
    SettingsExpandableCard(stringResource(R.string.settings_status_title), health.text(garminLastSuccess(states)), health.color()) {
        garminAreas.forEach { (area, label) ->
            val st = states.firstOrNull { it.area == area.name }
            val error = st?.lastError?.takeIf { it.isNotBlank() }
            SettingsValueRow(
                label,
                st?.lastSuccessMs?.let { fmt.time(it) } ?: if (error != null) "Selhalo" else "Zatím nestaženo",
                valueColor = if (error != null) SettingsBad else if (st?.lastSuccessMs != null) SettingsGood else SettingsMuted,
                error = error?.let { "Chyba: ${Labels.syncError(it)}" },
            )
        }
    }
}

private fun garminRows(states: List<AreaStateRow>) = states.filter { row -> garminAreas.any { it.first.name == row.area } }

internal fun garminLastSuccess(states: List<AreaStateRow>): Long? = garminRows(states).mapNotNull { it.lastSuccessMs }.maxOrNull()

/** Stav účtu Garmin pro přehled i stránku; chyba kterékoli oblasti znamená, že něco chybí. */
internal fun garminHealth(connected: Boolean, states: List<AreaStateRow>): SourceHealth = SourceHealth.of(
    connected, signInExpired = false, failed = garminRows(states).any { !it.lastError.isNullOrBlank() }, garminLastSuccess(states),
)

/** Hodinky Garmin napřímo: Bluetooth (experimentální nebo už spárované) a USB kabel. */
@Composable
internal fun WatchSettings(sl: ServiceLocator) {
    val experimental by sl.settings.experimentalToolsEnabledFlow.collectAsStateWithLifecycle()
    val paired by io(Unit) { sl.garminDirect.address != null }
    SettingsPageColumn {
        if (BuildConfig.DEBUG || experimental || paired == true) GarminDirectCard(sl) else SettingsCard { ExperimentalToolsSwitch(sl) }
        GarminUsbMtpCard(sl)
    }
}
