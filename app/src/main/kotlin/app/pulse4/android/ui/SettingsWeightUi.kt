package app.pulse4.android.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.pulse4.android.R
import app.pulse4.android.data.toRow
import app.pulse4.android.di.ServiceLocator
import app.pulse4.domain.tr
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Váha bez ohledu na značku: ruční zápis, poslední hodnoty, filtr cizích vážení a váha dítěte. */
@Composable
internal fun WeightSettings(sl: ServiceLocator) {
    val scope = rememberCoroutineScope()
    val noticeState = remember { mutableStateOf<String?>(null) }
    var notice by noticeState
    val tickState = remember { mutableStateOf(0) }
    var tick by tickState
    var manualWeightKg by remember { mutableStateOf("") }
    var showFilter by remember { mutableStateOf(false) }
    var minKgInput by remember { mutableStateOf("") }
    var maxKgInput by remember { mutableStateOf("") }
    var choosingProfile by remember { mutableStateOf(false) }
    val contacts by remember(sl) { sl.db.contacts().all() }.collectAsStateWithLifecycle(emptyList())
    val config by io(tick) {
        WeightSettingsSnapshot(
            filterEnabled = sl.settings.weightFilterEnabled,
            minKg = sl.settings.weightFilterMinKg,
            maxKg = sl.settings.weightFilterMaxKg,
            childRecipientIdentity = sl.settings.childRecipientIdentity,
            acceptFromParent = sl.settings.acceptWeightFromParent,
            childWithingsUserId = sl.withings.childUserId(),
        )
    }
    fun changed(typed: String, saved: Double?) = typed.isNotEmpty() && saved != null && typed.replace(',', '.').toDoubleOrNull() != saved
    UnsavedDraft(manualWeightKg.isNotBlank() || (showFilter && (changed(minKgInput, config?.minKg) || changed(maxKgInput, config?.maxKg))))
    val wState by sl.withings.state.collectAsStateWithLifecycle()
    val session by io(tick) { sl.withings.loadWebSession() }
    // Single source of truth for the child label (follows the R4-6 binding, never an adult profile).
    val shownChild by io(tick) { sl.withings.displayedChild() }
    val latestBody by io(tick) { sl.withings.latestBodyComposition(730) }

    if (choosingProfile) {
        WithingsWebLoginDialog(
            sl = sl,
            mode = WithingsDialogMode.SelectProfilesOnly,
            onDismiss = { choosingProfile = false },
            onSuccess = {
                choosingProfile = false
                tick++
            },
        )
    }

    SettingsPageColumn {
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
                                notice = tr("Váha ${fmt.weight(kg)} uložena.", "Weight ${fmt.weight(kg)} saved.")
                            }
                        } else notice = tr("Zadejte platnou váhu v kg (např. 75.4).", "Enter a valid weight in kg (e.g. 75.4).")
                    },
                    modifier = Modifier.weight(1f)
                ) { Text(stringResource(R.string.ui_zapsat), maxLines = 1, softWrap = false) }
            }
        }

        BodyValuesCard(latestBody.orEmpty())

        // Ochranný filtr – aby se do vašeho grafu nepletlo vážení dítěte
        val filterOn = config?.filterEnabled ?: true
        val curMin = config?.minKg ?: 45.0
        val curMax = config?.maxKg ?: 130.0
        SettingsCard(tr("Filtr cizích vážení", "Filter for other people's weigh-ins")) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f).clickable { showFilter = !showFilter }) {
                    Text(tr("Jen ${curMin.toInt()}–${curMax.toInt()} kg", "Only ${curMin.toInt()}–${curMax.toInt()} kg"), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                    Text(
                        if (showFilter) tr("Skrýt ▲", "Hide ▲") else tr("Upravit ▼", "Edit ▼"),
                        style = MaterialTheme.typography.labelSmall,
                        color = Color(0xFF38BDF8)
                    )
                }
                Switch(
                    checked = filterOn,
                    onCheckedChange = { on -> scope.launch(Dispatchers.IO) { sl.settings.weightFilterEnabled = on; tick++ } }
                )
            }
            ButtonNote(stringResource(if (filterOn) R.string.ui_vazeni_mimo_rozsah_dite_na_vaze else R.string.note_weight_filter_off))
            if (showFilter) {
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
                                    notice = tr("Filtr ${mn.toInt()}–${mx.toInt()} kg uložen.", "Filter ${mn.toInt()}–${mx.toInt()} kg saved.")
                                    tick++
                                }
                            } else notice = tr("Neplatný rozsah.", "Invalid range.")
                        },
                        modifier = Modifier.weight(0.8f)
                    ) { Text(stringResource(R.string.ui_ok), maxLines = 1, softWrap = false) }
                }
            }
        }

        ChildWeightCard(
            sl = sl,
            connected = wState is app.pulse4.android.di.WithingsUiState.Connected || session?.isConnected() == true,
            config = config,
            childName = shownChild?.displayName,
            contacts = contacts,
            noticeState = noticeState,
            tickState = tickState,
            onChooseProfile = {
                choosingProfile = true
            },
        )
        // Výsledek akce dole ve Snackbaru, ne v kartě mimo dohled (bod 38).
        SettingsNotice(notice) { notice = null }
    }
}

internal data class WeightSettingsSnapshot(
    val filterEnabled: Boolean,
    val minKg: Double,
    val maxKg: Double,
    val childRecipientIdentity: String,
    val acceptFromParent: Boolean,
    val childWithingsUserId: String?,
)
