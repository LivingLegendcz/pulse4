package app.pulse4.android.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import app.pulse4.domain.MetricType
import app.pulse4.android.R
import app.pulse4.android.data.Settings
import app.pulse4.android.di.ServiceLocator
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.physio.HrMax
import app.pulse4.physio.HrMaxReference
import app.pulse4.physio.HrMaxSource
import app.pulse4.ui.BirthDatePolicy
import java.time.LocalDate
import java.time.ZoneId

/**
 * Osobní maximální tep (F-06, H1-15) v tepech za minutu. Zůstává jen v nastavení tohoto zařízení: nesdílí se a
 * slouží jen k náhradním zónám u aktivit, ke kterým hodinky ani Garmin Connect zóny nedodaly, a k barvám tepu na mapě.
 */
internal const val KEY_HR_MAX = "profile.hrMaxBpm"

/** Hodnota zadaná uživatelem; hodnota mimo povolený rozsah (starší nebo poškozený zápis) se nepoužije. */
internal fun Settings.hrMaxUserBpm(): Int? = getRaw(KEY_HR_MAX)?.trim()?.toIntOrNull()?.takeIf { it in HrMax.MIN_BPM..HrMax.MAX_BPM }

/** Uloží zadanou hodnotu, `null` ji smaže (pak platí odhad podle věku, je-li známé datum narození). */
internal fun Settings.setHrMaxUserBpm(bpm: Int?) = put(KEY_HR_MAX, bpm?.coerceIn(HrMax.MIN_BPM, HrMax.MAX_BPM)?.toString().orEmpty())

/**
 * Maximální tep platný pro den [onDate]: zadaná hodnota, jinak odhad podle věku k tomu dni (u starší aktivity podle
 * tehdejšího věku), jinak `null` a zóny se neodhadují.
 */
internal fun Settings.hrMaxReference(onDate: LocalDate): HrMaxReference? {
    val birthDate = BirthDatePolicy.fromStored(getRaw(KEY_BIRTH_DATE))
    val age = birthDate?.takeIf { !it.isAfter(onDate) }?.let { BirthDatePolicy.ageYears(it, onDate) }
    return HrMax.reference(hrMaxUserBpm(), age)
}

/** Karta v Nastavení → Obecné: zadání maximálního tepu s kontrolou rozsahu a popisem, odkud hodnota je. */
@Composable
internal fun HrMaxSettingCard(sl: ServiceLocator) {
    var revision by remember { mutableIntStateOf(0) }
    val zone = remember(sl) { runCatchingCancellable { ZoneId.of(sl.settings.zoneId) }.getOrDefault(ZoneId.systemDefault()) }
    val today by rememberCurrentDate(zone)
    val reference by io(revision to today) { sl.settings.hrMaxReference(today) }
    val stored by io(revision) { sl.settings.hrMaxUserBpm() }
    var text by rememberSaveable(stored) { mutableStateOf(stored?.toString().orEmpty()) }
    var problem by remember { mutableStateOf<Int?>(null) }
    UnsavedDraft(text != stored?.toString().orEmpty())

    SettingsCard(stringResource(R.string.misc_hrmax_title), artwork = metricArtwork(MetricType.HEART_RATE)) {
        CardLead(hrMaxStatusText(reference))
        Text(stringResource(R.string.misc_hrmax_explanation), style = MaterialTheme.typography.bodySmall, color = SettingsMuted)
        OutlinedTextField(
            value = text,
            onValueChange = { value ->
                text = value.filter(Char::isDigit).take(MAX_DIGITS)
                problem = null
            },
            label = { Text(stringResource(R.string.misc_hrmax_field_label)) },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            singleLine = true,
            isError = problem != null,
            supportingText = problem?.let { id -> { Text(stringResource(id, HrMax.MIN_BPM, HrMax.MAX_BPM)) } },
            modifier = Modifier.fillMaxWidth(),
        )
        HrMaxActions(
            canReset = stored != null,
            onSave = {
                when (val input = HrMax.parse(text)) {
                    is HrMax.Input.Valid -> sl.settings.setHrMaxUserBpm(input.bpm).also { revision++ }
                    HrMax.Input.Cleared -> sl.settings.setHrMaxUserBpm(null).also { revision++ }
                    HrMax.Input.NotANumber, HrMax.Input.OutOfRange -> problem = R.string.misc_hrmax_out_of_range
                }
            },
            onReset = {
                sl.settings.setHrMaxUserBpm(null)
                text = ""
                revision++
            },
        )
    }
}

@Composable
private fun HrMaxActions(canReset: Boolean, onSave: () -> Unit, onReset: () -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick = onSave, modifier = Modifier.weight(1f)) { Text(stringResource(R.string.misc_hrmax_save)) }
        if (canReset) {
            OutlinedButton(onClick = onReset, modifier = Modifier.weight(1f)) { Text(stringResource(R.string.misc_hrmax_use_estimate)) }
        }
    }
    if (canReset) ButtonNote(stringResource(R.string.note_hrmax_estimate))
}

@Composable
private fun hrMaxStatusText(reference: HrMaxReference?): String = when (reference?.source) {
    HrMaxSource.USER -> stringResource(R.string.misc_hrmax_status_user, reference.bpm)
    HrMaxSource.AGE_ESTIMATE -> stringResource(R.string.misc_hrmax_status_estimate, reference.bpm)
    null -> stringResource(R.string.misc_hrmax_status_none)
}

private const val MAX_DIGITS = 3
