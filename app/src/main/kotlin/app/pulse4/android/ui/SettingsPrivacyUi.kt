package app.pulse4.android.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.pulse4.android.R
import app.pulse4.android.di.ServiceLocator
import app.pulse4.android.ui.theme.JetBrainsMonoFamily
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.domain.tr
import app.pulse4.sharing.PrivacyZone
import app.pulse4.sync.Wire
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/** Skrytá místa: začátek a konec sdílených tras kolem domova se ořízne. */
@Composable
internal fun HiddenPlacesSettings(sl: ServiceLocator) {
    val scope = rememberCoroutineScope()
    var tick by remember { mutableStateOf(0) }
    val zones by io(tick) { sl.settings.privacyZones }
    var lat by remember { mutableStateOf("") }
    var lon by remember { mutableStateOf("") }
    var radius by remember { mutableStateOf("200") }
    UnsavedDraft(lat.isNotBlank() || lon.isNotBlank())
    var showManualZoneCoords by remember { mutableStateOf(false) }
    var msg by remember { mutableStateOf<String?>(null) }

    SettingsPageColumn {
        SettingsCard(stringResource(R.string.ui_geofencing_skryti_bydliste_pri_sdileni_tras)) {
            Text(stringResource(R.string.ui_stejne_jako_na_strave_nebo_garminu),
                style = MaterialTheme.typography.bodySmall,
                color = Color(0xFFCBD5E1)
            )
            if (zones.isNullOrEmpty()) {
                Text(stringResource(R.string.ui_momentalne_nemate_nastavene_zadne_skryte_misto),
                    style = MaterialTheme.typography.bodySmall,
                    color = Color(0xFF94A3B8)
                )
            } else {
                zones?.forEachIndexed { idx, z ->
                    Card(
                        shape = RoundedCornerShape(14.dp),
                        border = BorderStroke(1.dp, Color(0xFF10B981).copy(alpha = 0.35f)),
                        colors = CardDefaults.cardColors(containerColor = Color(0xFF0E1524)),
                        modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp)
                    ) {
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    tr("Skrytý okruh #${idx + 1} (${fmt.elevation(z.radiusM)})", "Hidden radius #${idx + 1} (${fmt.elevation(z.radiusM)})"),
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Bold,
                                    color = Color.White
                                )
                                Text(
                                    "GPS: ${fmt.number(z.lat, 4)}, ${fmt.number(z.lon, 4)}",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontFamily = JetBrainsMonoFamily,
                                    color = Color(0xFF94A3B8)
                                )
                            }
                            TextButton(onClick = {
                                scope.launch(Dispatchers.IO) {
                                    sl.settings.privacyZones = (zones ?: emptyList()) - z
                                    msg = tr("Skrytý okruh byl odebrán.", "The hidden radius was removed.")
                                    tick++
                                }
                            }) {
                                Text(stringResource(R.string.ui_odebrat), color = MaterialTheme.colorScheme.error, maxLines = 1, softWrap = false)
                            }
                        }
                    }
                }
            }

            Button(
                onClick = {
                    scope.launch(Dispatchers.IO) {
                        val latestAct = sl.db.activities().recentSummariesNow(50).firstOrNull { row ->
                            if (app.pulse4.android.di.ImportService.isMultisportLegId(row.id)) return@firstOrNull false
                            val fullJson = row.json ?: sl.db.activities().get(row.id)?.json
                            val act = fullJson?.let { js ->
                                runCatchingCancellable { Wire.json.decodeFromString(app.pulse4.domain.Activity.serializer(), js) }.getOrNull()
                            }
                            act == null || ("multisport-leg" !in act.tags && act.tags.none { it.startsWith("parent:") })
                        }
                        val pts = latestAct?.let { sl.db.activities().track(it.id) }?.let { tr ->
                            runCatchingCancellable {
                                Wire.json.decodeFromString(
                                    kotlinx.serialization.builtins.ListSerializer(app.pulse4.domain.TrackPoint.serializer()),
                                    tr.json
                                )
                            }.getOrNull()
                        }.orEmpty()
                        val firstGps = pts.firstOrNull { it.lat != null && it.lon != null }
                        if (firstGps?.lat != null && firstGps.lon != null) {
                            val r = radius.toDoubleOrNull()?.coerceAtLeast(50.0) ?: 200.0
                            sl.settings.privacyZones = (zones ?: emptyList()) + PrivacyZone(firstGps.lat!!, firstGps.lon!!, r)
                            runCatchingCancellable { sl.shareService.onPrivacyZonesChanged() }
                            msg = tr(
                                "Nastaven skrytý okruh (${r.toInt()} m) podle startu vaší poslední aktivity.",
                                "Hidden radius (${r.toInt()} m) set around the start of your last activity.",
                            )
                            tick++
                        } else {
                            msg = tr(
                                "Nebyla nalezena žádná aktivita s GPS trasou. Zadejte polohu ručně níže.",
                                "No activity with a GPS route was found. Enter the position manually below.",
                            )
                            showManualZoneCoords = true
                        }
                    }
                },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(stringResource(R.string.ui_nastavit_automaticky_podle_startu_posledni_aktivity))
            }
            ButtonNote(stringResource(R.string.note_hide_auto))

            TextButton(
                onClick = { showManualZoneCoords = !showManualZoneCoords },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(if (showManualZoneCoords) tr("Skrýt ruční zadání GPS ▲", "Hide manual GPS entry ▲") else tr("Zadat GPS souřadnice ručně ▼", "Enter GPS coordinates manually ▼"))
            }

            if (showManualZoneCoords) {
                FitColumns(Modifier.fillMaxWidth(), spacing = 6.dp, rowSpacing = 0.dp) {
                    OutlinedTextField(value = lat, onValueChange = { lat = it }, label = { Text(stringResource(R.string.ui_sirka_lat)) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(value = lon, onValueChange = { lon = it }, label = { Text(stringResource(R.string.ui_delka_lon)) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(value = radius, onValueChange = { radius = it.filter(Char::isDigit) }, label = { Text(stringResource(R.string.ui_okruh_m)) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                }
                Spacer(Modifier.height(8.dp))
                OutlinedButton(
                    onClick = {
                        val la = lat.replace(',', '.').toDoubleOrNull()
                        val lo = lon.replace(',', '.').toDoubleOrNull()
                        val r = radius.toDoubleOrNull()
                        if (la == null || lo == null || r == null || la !in -90.0..90.0 || lo !in -180.0..180.0 || r < 50) {
                            msg = tr("Zadejte platné GPS souřadnice a okruh alespoň 50 m.", "Enter valid GPS coordinates and a radius of at least 50 m.")
                        } else {
                            scope.launch(Dispatchers.IO) {
                                sl.settings.privacyZones = (zones ?: emptyList()) + PrivacyZone(la, lo, r)
                                runCatchingCancellable { sl.shareService.onPrivacyZonesChanged() }
                                lat = ""; lon = ""; tick++
                            }
                            msg = tr("Skrytý okruh soukromí přidán.", "Hidden privacy radius added.")
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                ) { Text(stringResource(R.string.ui_pridat_zadane_misto)) }
            }
        }
        // Výsledek akce dole ve Snackbaru, ne v kartě mimo dohled (bod 38).
        SettingsNotice(msg) { msg = null }
    }
}

/** Šifrovaná záloha s obnovou a smazání dat z telefonů blízkých i odtud. */
@Composable
internal fun BackupSettings(sl: ServiceLocator) = SettingsPageColumn {
    BackupCard(sl)
    DataErasureCard(sl)
}

/** Review G-01 / I-01: vlastní identita (převzetí, změna klíče, nová identita kontaktu). */
@Composable
internal fun IdentitySettings(sl: ServiceLocator) = SettingsPageColumn { IdentityCard(sl) }
