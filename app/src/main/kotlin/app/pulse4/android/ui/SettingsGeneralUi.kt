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
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.TextButton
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
import app.pulse4.android.BuildConfig
import app.pulse4.android.R
import app.pulse4.android.data.MapProvider
import app.pulse4.android.di.ServiceLocator
import app.pulse4.android.net.MapHttp
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.domain.tr
import app.pulse4.ui.Fmt
import app.pulse4.ui.UnitSystem
import java.time.ZoneId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/** Jednotky, vzhled Dnes a grafů, mapa pod trasou. */
@Composable
internal fun DisplaySettings(sl: ServiceLocator) {
    val scope = rememberCoroutineScope()
    val currentUnits by sl.settings.unitSystemFlow.collectAsStateWithLifecycle()
    val currentMapProvider by sl.settings.mapProviderFlow.collectAsStateWithLifecycle()
    val esriReady by io(currentMapProvider) { sl.secrets.getString(MapHttp.ESRI_KEY) != null }
    val currentShowChartPoints by sl.settings.showChartPointsFlow.collectAsStateWithLifecycle()
    val currentShowAllTodayWidgets by sl.settings.showAllTodayWidgetsFlow.collectAsStateWithLifecycle()
    var feedback by remember { mutableStateOf<String?>(null) }

    SettingsPageColumn {
        SettingsCard(stringResource(R.string.ui_soustava_jednotek_metricke_vs_imperialni)) {
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(UnitSystem.METRIC to R.string.ui_metricke_km_kg, UnitSystem.IMPERIAL to R.string.ui_imperialni_mi_lb).forEach { (units, label) ->
                    FilterChip(
                        selected = currentUnits == units,
                        onClick = {
                            scope.launch(Dispatchers.IO) {
                                sl.settings.unitSystem = units
                                activeFmt = Fmt(ZoneId.of(sl.settings.zoneId), units = units)
                            }
                        },
                        label = { Text(stringResource(label), maxLines = 1) },
                    )
                }
            }
        }
        SettingsCard(stringResource(R.string.ui_zobrazeni_dnes_a_grafu)) {
            SettingsSwitch(
                stringResource(R.string.ui_vsechny_biometricke_karty_na_dnes),
                stringResource(R.string.ui_zobrazi_na_domovske_obrazovce_vsechny_karty),
                currentShowAllTodayWidgets,
            ) { on -> scope.launch(Dispatchers.IO) { sl.settings.showAllTodayWidgets = on } }
            SettingsSwitch(
                stringResource(R.string.ui_body_mereni_v_grafech),
                stringResource(R.string.ui_vykresli_na_krivkach_grafu_male_puntiky),
                currentShowChartPoints,
            ) { on ->
                showChartPointsState = on
                scope.launch(Dispatchers.IO) { sl.settings.showChartPoints = on }
            }
        }
        WidgetSettingsCard(sl.settings)
        ChoiceOrderCard(sl.settings)
        SettingsCard(stringResource(R.string.ui_kartograficky_engine_aktivit)) {
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                MapProvider.entries.filter { it != MapProvider.ESRI_OWN_KEY || it == currentMapProvider || esriReady == true }.forEach { mp ->
                    FilterChip(
                        selected = currentMapProvider == mp,
                        onClick = { scope.launch(Dispatchers.IO) { sl.settings.mapProvider = mp } },
                        label = { Text(mp.shortLabel, maxLines = 1) },
                    )
                }
            }
            Text(currentMapProvider.title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Bold, color = Color.White)
            Text(currentMapProvider.subtitle, style = MaterialTheme.typography.bodySmall, color = SettingsSoft)
            Text(tr(
                "Zdroj mapy: ${currentMapProvider.attribution}",
                "Map source: ${currentMapProvider.attribution}",
            ), style = MaterialTheme.typography.labelSmall, color = SettingsMuted)
            if (currentMapProvider == MapProvider.CUSTOM_URL) CustomMapSourceEditor(sl) { feedback = it }
            Text(stringResource(R.string.ui_zvolte_mapovy_podklad_pro_vykreslovani_gps), style = MaterialTheme.typography.labelSmall, color = SettingsMuted)
        }
        OfflineMapSettings(sl)
        EsriKeyCard(sl) { feedback = it }
        // Výsledek akce dole ve Snackbaru, ne v kartě mimo dohled (bod 38).
        SettingsNotice(feedback) { feedback = null }
    }
}

/** Jméno, časové pásmo a maximální tep. */
@Composable
internal fun ProfileSettings(sl: ServiceLocator) {
    val scope = rememberCoroutineScope()
    var tick by remember { mutableStateOf(0) }
    val profileData by io(tick) { sl.settings.displayName to sl.settings.zoneId }
    val followsPhoneZone by io(tick) { sl.settings.zoneMode == app.pulse4.android.data.ZoneMode.FOLLOW_PHONE }
    var displayName by remember(profileData) { mutableStateOf(profileData?.first ?: tr("Já", "Me")) }
    val nameChanged = profileData != null && displayName.trim() != profileData?.first
    UnsavedDraft(nameChanged)
    var zoneId by remember(profileData) { mutableStateOf(profileData?.second ?: ZoneId.systemDefault().id) }
    var feedback by remember { mutableStateOf<String?>(null) }

    var zoneMenuExpanded by remember { mutableStateOf(false) }
    var zoneSearch by remember { mutableStateOf("") }
    val pinnedZones = remember {
        listOf(
            "Europe/Prague" to tr("Praha / Střední Evropa (Europe/Prague)", "Prague / Central Europe (Europe/Prague)"),
            "Europe/Bratislava" to "Bratislava (Europe/Bratislava)",
            "Europe/Vienna" to tr("Vídeň (Europe/Vienna)", "Vienna (Europe/Vienna)"),
            "Europe/Berlin" to tr("Berlín (Europe/Berlin)", "Berlin (Europe/Berlin)"),
            "Europe/Warsaw" to tr("Varšava (Europe/Warsaw)", "Warsaw (Europe/Warsaw)"),
            "Europe/London" to tr("Londýn (Europe/London)", "London (Europe/London)"),
            "UTC" to tr("Světový čas (UTC)", "Universal time (UTC)"),
            "America/New_York" to "New York (America/New_York)",
            "America/Chicago" to "Chicago (America/Chicago)",
            "America/Los_Angeles" to "Los Angeles (America/Los_Angeles)",
            "Asia/Tokyo" to tr("Tokio (Asia/Tokyo)", "Tokyo (Asia/Tokyo)"),
            "Australia/Sydney" to "Sydney (Australia/Sydney)"
        )
    }
    val allZones = remember {
        val pinnedIds = pinnedZones.map { it.first }.toSet()
        pinnedZones + ZoneId.getAvailableZoneIds()
            .filter { it !in pinnedIds && !it.startsWith("SystemV") && !it.startsWith("Etc/") }
            .sorted()
            .map { it to it }
    }
    val filteredZones = remember(zoneSearch, allZones) {
        val q = zoneSearch.trim().lowercase()
        if (q.isEmpty()) allZones.take(35)
        else allZones.filter { it.first.lowercase().contains(q) || it.second.lowercase().contains(q) }.take(40)
    }

    SettingsPageColumn {
        SettingsCard(stringResource(R.string.settings_name_title)) {
            OutlinedTextField(
                value = displayName,
                onValueChange = { displayName = it },
                label = { Text(stringResource(R.string.ui_moje_jmeno_zobrazi_se_v_qr)) },
                modifier = Modifier.fillMaxWidth()
            )
            Button(
                onClick = {
                    scope.launch(Dispatchers.IO) {
                        // G-04: pásmo ukládá výběr níže; uložení jména ho nesmí zafixovat na hodnotu zobrazenou v poli.
                        sl.settings.displayName = displayName.trim().ifBlank { tr("Já", "Me") }
                        feedback = tr("Jméno „${sl.settings.displayName}“ je uložené.", "The name “${sl.settings.displayName}” is saved.")
                        tick++
                    }
                },
                enabled = nameChanged,
                modifier = Modifier.fillMaxWidth(),
            ) { Text(stringResource(R.string.settings_save_name)) }
        }
        SettingsCard(stringResource(R.string.settings_zone_title)) {
            // Roleta (Dropdown) pro výběr časového pásma
            Box(Modifier.fillMaxWidth()) {
                Card(
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(1.dp, if (zoneMenuExpanded) Color(0xFF38BDF8) else Color(0xFF334155)),
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF141D2E)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { zoneMenuExpanded = !zoneMenuExpanded }
                ) {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 14.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        val zoneLabel = allZones.firstOrNull { it.first == zoneId }?.second ?: zoneId
                        val currentLabel = if (followsPhoneZone == true) stringResource(R.string.zone_follows_phone, zoneLabel) else zoneLabel
                        Text(
                            currentLabel,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = Color.White,
                            modifier = Modifier.weight(1f)
                        )
                        Text(
                            if (zoneMenuExpanded) "▲" else "▼",
                            style = MaterialTheme.typography.bodyMedium,
                            color = Color(0xFF38BDF8),
                            modifier = Modifier.padding(start = 8.dp)
                        )
                    }
                }

                DropdownMenu(
                    expanded = zoneMenuExpanded,
                    onDismissRequest = { zoneMenuExpanded = false },
                    modifier = Modifier
                        .fillMaxWidth(0.88f)
                        .heightIn(max = 340.dp)
                        .background(Color(0xFF1E293B))
                ) {
                    Box(Modifier.padding(horizontal = 10.dp, vertical = 4.dp)) {
                        OutlinedTextField(
                            value = zoneSearch,
                            onValueChange = { zoneSearch = it },
                            label = { Text(stringResource(R.string.ui_hledat_mesto_nebo_zonu)) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                    filteredZones.forEach { (id, label) ->
                        DropdownMenuItem(
                            text = {
                                Text(
                                    label,
                                    fontWeight = if (id == zoneId) FontWeight.Bold else FontWeight.Normal,
                                    color = if (id == zoneId) Color(0xFF38BDF8) else Color.White
                                )
                            },
                            onClick = {
                                zoneId = id
                                zoneMenuExpanded = false
                                scope.launch(Dispatchers.IO) {
                                    val validZone = runCatchingCancellable { ZoneId.of(id) }.getOrNull()
                                    if (validZone != null) {
                                        sl.settings.fixZone(validZone.id)
                                        activeFmt = Fmt(validZone, units = sl.settings.unitSystem)
                                        feedback = tr("Časové pásmo změněno na: ${validZone.id}", "Time zone changed to: ${validZone.id}")
                                        tick++
                                    }
                                }
                            }
                        )
                    }
                }
            }
            if (followsPhoneZone == false) {
                TextButton(
                    onClick = {
                        val sysZone = ZoneId.systemDefault().id
                        zoneId = sysZone
                        scope.launch(Dispatchers.IO) {
                            sl.settings.zoneMode = app.pulse4.android.data.ZoneMode.FOLLOW_PHONE
                            activeFmt = Fmt(ZoneId.of(sysZone), units = sl.settings.unitSystem)
                            feedback = tr("Nastaveno pásmo podle telefonu: $sysZone", "Time zone set from the phone: $sysZone")
                            tick++
                        }
                    }
                ) {
                    Text(stringResource(R.string.ui_podle_telefonu), style = MaterialTheme.typography.labelSmall, maxLines = 1, softWrap = false)
                }
            }
        }
        HrMaxSettingCard(sl)
        // Výsledek akce dole ve Snackbaru, ne v kartě mimo dohled (bod 38).
        SettingsNotice(feedback) { feedback = null }
    }
}

/** Verze, právní poznámky, zpráva pro vývojáře, experimentální funkce a licence. */
@Composable
internal fun AboutSettings(sl: ServiceLocator) {
    val ctx = LocalContext.current
    var feedback by remember { mutableStateOf<String?>(null) }
    var showLicensesDialog by remember { mutableStateOf(false) }

    SettingsPageColumn {
        SettingsCard("Pulse4 ${BuildConfig.VERSION_NAME}") {
            Text(stringResource(R.string.ui_pulse4_sovereign_biometrics), style = MaterialTheme.typography.bodySmall, color = SettingsSoft)
            LabeledRow(tr("Číslo sestavení", "Build number"), "${BuildConfig.VERSION_CODE}")
            LabeledRow(tr("Verze Androidu", "Android version"), "${android.os.Build.VERSION.RELEASE} (API ${android.os.Build.VERSION.SDK_INT})")
            LabeledRow(tr("Typ verze", "Build type"), if (BuildConfig.DEBUG) tr("Vývojová", "Development") else "Google Play")
            TextButton(onClick = {
                val info = "Pulse4 v${BuildConfig.VERSION_NAME} (build ${BuildConfig.VERSION_CODE}) · SDK ${android.os.Build.VERSION.SDK_INT}"
                copyPlainText(ctx, info)
            }) { Text(stringResource(R.string.settings_copy_version)) }
            AboutLegalNotes()
            SupportReportRow(sl) { feedback = it }
        }
        SettingsCard { ExperimentalToolsSwitch(sl) }
        SettingsCard(stringResource(R.string.ui_open_source_licence_treti_strany)) {
            Text(stringResource(R.string.ui_pulse4_je_licencovan_pod_apache_license), style = MaterialTheme.typography.bodySmall, color = SettingsMuted)
            OutlinedButton(onClick = { showLicensesDialog = true }, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.ui_zobrazit_licence_a_upozorneni))
            }
        }
        // Výsledek akce dole ve Snackbaru, ne v kartě mimo dohled (bod 38).
        SettingsNotice(feedback) { feedback = null }
    }

    if (showLicensesDialog) LicensesDialog { showLicensesDialog = false }
}

/** A5-26: Open-source licence a právní upozornění třetích stran. */
@Composable
private fun LicensesDialog(onClose: () -> Unit) {
    AlertDialog(
        onDismissRequest = onClose,
        containerColor = Color(0xFF0A101B),
        titleContentColor = Color.White,
        textContentColor = Color(0xFFCBD5E1),
        title = { Text(stringResource(R.string.ui_licence_a_treti_strany), fontWeight = FontWeight.ExtraBold) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(stringResource(R.string.ui_pulse4_apache_license_2_0),
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.Bold,
                    color = Color.White
                )
                Text(stringResource(R.string.ui_kotlin_kotlinx_coroutines_kotlinx_serialization_androidx),
                    style = MaterialTheme.typography.bodySmall
                )
                Text(stringResource(R.string.ui_bouncycastle_bcprov_mit_license_bouncy_castle),
                    style = MaterialTheme.typography.bodySmall
                )
                Text(stringResource(R.string.ui_sqlcipher_for_android_zetetic_bsd_style),
                    style = MaterialTheme.typography.bodySmall
                )
                Text(stringResource(R.string.ui_maplibre_native_android_bsd_2_clause),
                    style = MaterialTheme.typography.bodySmall
                )
                Text(stringResource(R.string.ui_garmin_fit_sdk_com_garmin_fit),
                    style = MaterialTheme.typography.bodySmall,
                    color = Color(0xFFFDE68A)
                )
                Text(stringResource(R.string.ui_mapove_dlazdice_openstreetmap_contributors_cyclosm_opentopomap),
                    style = MaterialTheme.typography.bodySmall,
                    color = Color(0xFF94A3B8)
                )
                Text(stringResource(R.string.ui_protokol_reticulum_lxmf_kompatibilni_cista_implementace),
                    style = MaterialTheme.typography.bodySmall,
                    color = Color(0xFF94A3B8)
                )
            }
        },
        confirmButton = {
            Button(onClick = onClose) {
                Text(stringResource(R.string.ui_zavrit_2))
            }
        }
    )
}
