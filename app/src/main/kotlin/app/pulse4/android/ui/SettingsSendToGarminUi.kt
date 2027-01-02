package app.pulse4.android.ui

import android.content.res.Resources
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import app.pulse4.android.R
import app.pulse4.android.di.ServiceLocator
import app.pulse4.android.di.WatchToGarmin
import app.pulse4.ui.Labels
import app.pulse4.ui.SettingsPage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Stav jednoho posílání do účtu Garmin. [canWrite] = je přihlášení ke Garmin Connect, [state] = poslední výsledek a jeho barva. */
private class GarminSending(val canWrite: Boolean, val on: Boolean, val state: Pair<String, Color>)

/** Volba, zda se data zapisují i do účtu Garmin, a jak dopadlo poslední odeslání. [onSwitch] vrací zprávu pro uživatele. */
@Composable
private fun SendToGarminCard(
    title: String,
    switch: String,
    body: String,
    note: String,
    artwork: Artwork,
    refreshKey: Any?,
    signIn: @Composable () -> Unit,
    load: () -> GarminSending,
    onSwitch: (Boolean) -> String?,
    onNotice: (String) -> Unit,
    more: @Composable () -> Unit = {},
) {
    val scope = rememberCoroutineScope()
    var tick by remember { mutableStateOf(0) }
    val loaded by io(tick to refreshKey) { load() }
    val view = loaded ?: return
    // Přepínač ukazuje volbu hned; po uložení ho vystřídá načtený stav.
    var switched by remember(loaded) { mutableStateOf<Boolean?>(null) }
    SettingsCard(title, artwork = artwork) {
        if (!view.canWrite) {
            signIn()
            return@SettingsCard
        }
        val on = switched ?: view.on
        SettingsSwitch(switch, body, checked = on) { wanted ->
            switched = wanted
            scope.launch {
                withContext(Dispatchers.IO) { onSwitch(wanted) }?.let(onNotice)
                tick++
            }
        }
        if (on) Text(view.state.first, style = MaterialTheme.typography.labelSmall, color = view.state.second) else ButtonNote(note)
        more()
    }
}

/** Vážení z Withings do účtu Garmin. */
@Composable
internal fun WeightToGarminCard(sl: ServiceLocator, refreshKey: Int, onNotice: (String) -> Unit) {
    val resources = LocalResources.current
    val sender = sl.weightToGarmin
    SendToGarminCard(
        stringResource(R.string.garmin_weight_title), stringResource(R.string.garmin_weight_switch), stringResource(R.string.garmin_weight_body),
        stringResource(R.string.garmin_weight_note), CardArt.Scale, refreshKey,
        signIn = {
            Text(stringResource(R.string.garmin_weight_sign_in), style = MaterialTheme.typography.bodySmall, color = SettingsMuted)
            PlaceButton(stringResource(R.string.garmin_weight_sign_in_button)) { openSettings(SettingsPage.GARMIN) }
        },
        load = {
            val s = sender.state()
            val error = s.error
            GarminSending(sl.importService.canWriteToGarmin, sender.enabled(), when {
                error != null -> resources.getString(R.string.garmin_weight_failed, Labels.syncError(error)) to SettingsWarn
                s.lastSentMs != null -> resources.getString(R.string.garmin_weight_last, activeFmt.time(s.lastSentMs)) to SettingsGood
                else -> resources.getString(R.string.garmin_weight_none) to SettingsMuted
            })
        },
        onSwitch = { wanted ->
            val now = System.currentTimeMillis()
            val sent = if (sender.setEnabled(wanted, now) && wanted) sender.run(now) else null
            when {
                sent == null || sender.state().error != null -> null
                sent > 0 -> resources.getString(R.string.garmin_weight_sent, sent)
                else -> resources.getString(R.string.garmin_weight_nothing)
            }
        },
        onNotice = onNotice,
    )
}

/** Soubory z hodinek Garmin do účtu Garmin, pro používání bez aplikace Garmin Connect. */
@Composable
internal fun WatchToGarminCard(sl: ServiceLocator, refreshKey: Any?) {
    val resources = LocalResources.current
    val sender = sl.watchToGarmin
    SendToGarminCard(
        stringResource(R.string.garmin_watch_title), stringResource(R.string.garmin_watch_switch), stringResource(R.string.garmin_watch_body),
        stringResource(R.string.garmin_watch_note), CardArt.Connection, refreshKey,
        signIn = { Text(stringResource(R.string.garmin_watch_sign_in), style = MaterialTheme.typography.bodySmall, color = SettingsMuted) },
        load = { sender.state().let { GarminSending(sl.importService.canWriteToGarmin, sender.enabled(), watchSending(it, resources)) } },
        onSwitch = { wanted ->
            val now = System.currentTimeMillis()
            // Odeslání uložených souborů může trvat minuty; karta jen řekne, kolik jich čeká.
            if (sender.setEnabled(wanted, now) && wanted) sender.kick(now)
            null
        },
        onNotice = {},
        more = { MoreInfo(stringResource(R.string.garmin_watch_details)) },
    )
}

private fun watchSending(s: WatchToGarmin.State, resources: Resources): Pair<String, Color> = when (val error = s.error) {
    null -> listOfNotNull(
        s.lastSentMs?.let { resources.getString(R.string.garmin_weight_last, activeFmt.time(it)) },
        s.waiting.size.takeIf { it > 0 }?.let { resources.getString(R.string.garmin_watch_waiting, it) },
        s.refused.takeIf { it > 0 }?.let { resources.getString(R.string.garmin_watch_refused, it) },
    ).joinToString("\n").ifEmpty { resources.getString(R.string.garmin_weight_none) } to if (s.lastSentMs != null) SettingsGood else SettingsMuted
    WatchToGarmin.NO_DEVICE -> resources.getString(R.string.garmin_watch_no_device) to SettingsWarn
    WatchToGarmin.NO_CONSENT -> resources.getString(R.string.garmin_watch_no_consent) to SettingsWarn
    else -> resources.getString(R.string.garmin_weight_failed, Labels.syncError(error)) to SettingsWarn
}
