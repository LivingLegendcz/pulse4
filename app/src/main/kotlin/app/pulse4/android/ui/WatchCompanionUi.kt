package app.pulse4.android.ui

import app.pulse4.android.R
import androidx.compose.ui.res.stringResource
import android.os.Build
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.pulse4.android.di.ServiceLocator
import app.pulse4.android.di.WatchLinkPhase
import app.pulse4.android.work.PhoneNotificationService
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.domain.tr
import app.pulse4.garmin.ble.WatchNotification
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal object WatchCompanionTexts {
    val INTRO get() = tr(
        "Hodinky budou stále spojené s Pulse4 místo Garmin Connect: data přijdou sama, z hodinek najdete telefon ",
        "The watch will stay connected to Pulse4 instead of Garmin Connect: data arrives by itself, you can find your phone from the watch ",
    ) +
        tr("a můžete na ně posílat upozornění. Zkušební funkce.", "and send notifications to it. Trial feature.")
    val BEFORE get() = tr(
        "Než spojení zapnete: otevřete Garmin Connect a nechte ho stáhnout data z hodinek, ať je máte i v účtu. Pak mu vezměte oprávnění „Zařízení v okolí“ a vypněte a zapněte Bluetooth. ",
        "Before you turn the connection on: open Garmin Connect and let it download data from the watch, so that you have it in your account too. Then take away its “Nearby devices” permission and turn Bluetooth off and on. ",
    ) +
        tr(
            "Hodinky z Garmin Connect neodebírejte. Až budete chtít zpět, oprávnění mu vraťte a tady spojení vypněte.",
            "Do not remove the watch from Garmin Connect. When you want to go back, return the permission and turn the connection off here.",
        )
    val STOP_NOTE get() = tr(
        "Po vypnutí se data stahují jen po otevření Pulse4, asi po dvou hodinách a na tlačítko. Upozornění ani hledání telefonu z hodinek pak nefungují.",
        "After turning it off, data downloads only when you open Pulse4, about every two hours and with the button. Notifications and finding the phone from the watch then do not work.",
    )
    val NOT_WANTED get() = tr(
        "Hodinky zatím o upozornění z Pulse4 nestojí. Když to do minuty nezmizí, drží je ještě Garmin Connect: vezměte mu oprávnění „Zařízení v okolí“ a vypněte a zapněte Bluetooth.",
        "The watch is not asking for notifications from Pulse4 yet. If this does not go away within a minute, Garmin Connect is still holding it: take away its “Nearby devices” permission and turn Bluetooth off and on.",
    )
    val ACCESS get() = tr(
        "Pulse4 pošle na hodinky jen upozornění aplikací, které vyberete. Neukládá je a nikam jinam neposílá.",
        "Pulse4 sends to the watch only notifications from the apps you choose. It does not store them or send them anywhere else.",
    )
    val RESTRICTED get() = tr(
        "Když je přepínač šedý („omezené nastavení“), otevřete nastavení aplikace, nabídku se třemi tečkami a zvolte „Povolit omezená nastavení“.",
        "If the switch is grey (“restricted setting”), open the app settings, then the three-dot menu, and choose “Allow restricted settings”.",
    )
    val NO_APPS get() = tr("Zatím není vybraná žádná aplikace, na hodinky nic nechodí.", "No app is selected yet, nothing is sent to the watch.")
    val SAMPLE get() = tr("Zkušební upozornění. Zkuste ho na hodinkách otevřít a smazat.", "Test notification. Try opening and deleting it on the watch.")

    val BUSY get() = tr(
        "Hodinky jsou ještě spojené s jinou aplikací, nejspíš s Garmin Connect. Vezměte mu oprávnění „Zařízení v okolí“ a vypněte a zapněte Bluetooth.",
        "The watch is still connected to another app, probably Garmin Connect. Take away its “Nearby devices” permission and turn Bluetooth off and on.",
    )

    fun apps(count: Int) = if (count == 0) NO_APPS else tr("Vybrané aplikace: $count.", "Selected apps: ${count}.")
}

/** Část karty hodinek pro používání bez Garmin Connect: stálé spojení a upozornění z telefonu. */
@Composable
internal fun WatchCompanionSection(sl: ServiceLocator, enabled: Boolean, canTurnOn: Boolean, onSwitch: (Boolean) -> Unit) {
    val companion = sl.garminDirect.companion
    val phase by companion.phase.collectAsStateWithLifecycle()
    val connected = phase == WatchLinkPhase.CONNECTED
    if (!enabled) Note(WatchCompanionTexts.INTRO)
    if (!enabled) Note(WatchCompanionTexts.BEFORE)
    if (!enabled || phase == WatchLinkPhase.BUSY) ReleaseFromConnect()
    Button(onClick = { onSwitch(!enabled) }, enabled = canTurnOn) { Text(if (enabled) tr("Vypnout stálé spojení", "Turn off the permanent connection") else tr("Zapnout stálé spojení", "Turn on the permanent connection")) }
    if (enabled) Note(WatchCompanionTexts.STOP_NOTE)
    if (enabled) PhoneNotificationsSection(sl, connected)
}

@Composable
private fun PhoneNotificationsSection(sl: ServiceLocator, connected: Boolean) {
    val ctx = LocalContext.current
    val companion = sl.garminDirect.companion
    val wanted by companion.services.wanted.collectAsStateWithLifecycle()
    Text(tr("Upozornění z telefonu", "Phone notifications"), style = MaterialTheme.typography.bodySmall, color = Color.White)
    if (connected && !wanted) {
        Note(WatchCompanionTexts.NOT_WANTED)
        ReleaseFromConnect()
    }
    NotifiedApps({ companion.notifiedApps }, { companion.notifiedApps = it }, if (connected && wanted) ({ companion.notify(sample(ctx)) }) else null)
}

/**
 * Přístup k upozorněním telefonu a výběr aplikací, společné pro všechny hodinky.
 * [onSample] pošle zkušební upozornění; `null`, dokud ho hodinky nemohou dostat.
 */
@Composable
internal fun NotifiedApps(read: () -> Set<String>, write: (Set<String>) -> Unit, onSample: (() -> Unit)?) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var refresh by remember { mutableIntStateOf(0) }
    var picking by remember { mutableStateOf(false) }
    val apps by io(refresh) { read() }
    val granted = remember(refresh) { PhoneNotificationService.granted(ctx) }
    LifecycleResumeEffect(Unit) {
        refresh++ // návrat z nastavení telefonu
        onPauseOrDispose {}
    }
    if (granted) Note(WatchCompanionTexts.apps(apps.orEmpty().size)) else Note(WatchCompanionTexts.ACCESS + " " + WatchCompanionTexts.RESTRICTED)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick = {
            if (granted) picking = true else openNotificationAccess(ctx)
        }) { Text(if (granted) tr("Vybrat aplikace", "Choose apps") else tr("Povolit přístup k upozorněním", "Allow access to notifications")) }
        if (!granted) TextButton(onClick = { ctx.startActivity(appSettingsIntent(ctx)) }) { Text(stringResource(R.string.nearby_open_settings)) }
        if (granted && onSample != null) TextButton(onClick = onSample) { Text(tr("Poslat zkušební upozornění", "Send a test notification")) }
    }
    if (!picking) return
    AppPicker(apps.orEmpty(), onDismiss = { picking = false }) { chosen ->
        picking = false
        scope.launch {
            withContext(Dispatchers.IO) { write(chosen) }
            refresh++
        }
    }
}

/** Přístup k upozorněním rovnou u Pulse4 (Android 11+); starší telefon otevře seznam všech aplikací. */
private fun openNotificationAccess(ctx: Context) {
    val list = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
    val own = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) list else Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS)
        .putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME, ComponentName(ctx, PhoneNotificationService::class.java).flattenToString())
    runCatchingCancellable { ctx.startActivity(own) }.onFailure { runCatchingCancellable { ctx.startActivity(list) } }
}

/** Kroky, kterými hodinky pustí Garmin Connect: jeho oprávnění a Bluetooth telefonu, každé jedním klepnutím. */
@Composable
private fun ReleaseFromConnect() {
    val ctx = LocalContext.current
    fun open(intent: Intent) = runCatchingCancellable { ctx.startActivity(intent) }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (ctx.packageManager.getLaunchIntentForPackage(GARMIN_CONNECT) != null) {
            OutlinedButton(onClick = { open(appSettingsIntent(ctx, GARMIN_CONNECT)) }) { Text(tr("Oprávnění Garmin Connect", "Garmin Connect permissions")) }
        }
        OutlinedButton(onClick = { open(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) }) { Text(tr("Bluetooth v telefonu", "Phone Bluetooth")) }
    }
}

private fun sample(ctx: Context) = System.currentTimeMillis().let { WatchNotification(it and Int.MAX_VALUE.toLong(), ctx.packageName, "Pulse4", WatchCompanionTexts.SAMPLE, it, "Pulse4") }

@Composable
private fun Note(text: String) = Text(text, style = MaterialTheme.typography.labelSmall, color = Color(0xFF94A3B8))

private data class PhoneApp(val pkg: String, val name: String)

private fun launcherApps(ctx: Context): List<PhoneApp> {
    val pm = ctx.packageManager
    return pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
        .filter { it.activityInfo.packageName != ctx.packageName }
        .map { PhoneApp(it.activityInfo.packageName, it.loadLabel(pm).toString()) }
        .distinctBy { it.pkg }
        .sortedBy { it.name.lowercase() }
}

/** Vybrané aplikace jsou při otevření nahoře, ostatní podle abecedy. */
@Composable
private fun AppPicker(selected: Set<String>, onDismiss: () -> Unit, onSave: (Set<String>) -> Unit) {
    val ctx = LocalContext.current
    var chosen by remember { mutableStateOf(selected) }
    var query by remember { mutableStateOf("") }
    val all by io(Unit) { launcherApps(ctx).sortedByDescending { it.pkg in selected } }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(tr("Čí upozornění posílat na hodinky", "Whose notifications to send to the watch")) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth(), label = { Text(tr("Hledat aplikaci", "Search for an app")) }, singleLine = true)
                LazyColumn(Modifier.heightIn(max = 360.dp)) {
                    items(all.orEmpty().filter { query.trim().lowercase() in it.name.lowercase() }, key = { it.pkg }) { app ->
                        val toggle = { chosen = if (app.pkg in chosen) chosen - app.pkg else chosen + app.pkg }
                        Row(Modifier.fillMaxWidth().clickable(onClick = toggle), verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(checked = app.pkg in chosen, onCheckedChange = { toggle() })
                            Text(app.name, style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { onSave(chosen) }) { Text(tr("Uložit", "Save")) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(tr("Zrušit", "Cancel")) } },
    )
}
