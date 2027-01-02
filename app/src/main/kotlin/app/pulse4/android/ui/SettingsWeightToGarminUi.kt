package app.pulse4.android.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import app.pulse4.android.R
import app.pulse4.android.di.ServiceLocator
import app.pulse4.android.di.WeightToGarmin
import app.pulse4.ui.Labels
import app.pulse4.ui.SettingsPage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private class WeightToGarminView(val canWrite: Boolean, val on: Boolean, val state: WeightToGarmin.State)

/** Volba, zda se vážení z Withings zapisují i do účtu Garmin, a jak dopadlo poslední odeslání. */
@Composable
internal fun WeightToGarminCard(sl: ServiceLocator, refreshKey: Int, onNotice: (String) -> Unit) {
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    var tick by remember { mutableStateOf(0) }
    val loaded by io(tick to refreshKey) { WeightToGarminView(sl.importService.canWriteToGarmin, sl.weightToGarmin.enabled(), sl.weightToGarmin.state()) }
    val view = loaded ?: return
    // Přepínač ukazuje volbu hned; po uložení ho vystřídá načtený stav.
    var switched by remember(loaded) { mutableStateOf<Boolean?>(null) }
    SettingsCard(stringResource(R.string.garmin_weight_title), artwork = CardArt.Scale) {
        if (!view.canWrite) {
            Text(stringResource(R.string.garmin_weight_sign_in), style = MaterialTheme.typography.bodySmall, color = SettingsMuted)
            PlaceButton(stringResource(R.string.garmin_weight_sign_in_button)) { openSettings(SettingsPage.GARMIN) }
            return@SettingsCard
        }
        val on = switched ?: view.on
        SettingsSwitch(stringResource(R.string.garmin_weight_switch), stringResource(R.string.garmin_weight_body), checked = on) { wanted ->
            switched = wanted
            scope.launch {
                val sent = withContext(Dispatchers.IO) {
                    val now = System.currentTimeMillis()
                    if (sl.weightToGarmin.setEnabled(wanted, now) && wanted) sl.weightToGarmin.run(now) else null
                }
                val failed = withContext(Dispatchers.IO) { sl.weightToGarmin.state().error != null }
                if (sent != null && !failed) {
                    onNotice(if (sent > 0) resources.getString(R.string.garmin_weight_sent, sent) else resources.getString(R.string.garmin_weight_nothing))
                }
                tick++
            }
        }
        if (!on) ButtonNote(stringResource(R.string.garmin_weight_note)) else WeightToGarminStatus(view.state)
    }
}

@Composable
private fun WeightToGarminStatus(state: WeightToGarmin.State) {
    val error = state.error
    val (text, color) = when {
        error != null -> stringResource(R.string.garmin_weight_failed, Labels.syncError(error)) to SettingsWarn
        state.lastSentMs != null -> stringResource(R.string.garmin_weight_last, activeFmt.time(state.lastSentMs)) to SettingsGood
        else -> stringResource(R.string.garmin_weight_none) to SettingsMuted
    }
    Text(text, style = MaterialTheme.typography.labelSmall, color = color)
}
