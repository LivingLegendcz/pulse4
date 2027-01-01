package app.pulse4.android.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.IntentCompat
import androidx.core.content.PackageManagerCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import app.pulse4.android.ui.theme.MutedText
import app.pulse4.android.R
import app.pulse4.android.ble.CompanionPairing
import app.pulse4.android.ble.NearbyBluetooth
import app.pulse4.android.data.NetworkMode
import app.pulse4.android.di.ServiceLocator
import app.pulse4.android.work.BleSessions
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.ui.BackgroundChangePolicy
import app.pulse4.ui.BackgroundMode
import app.pulse4.ui.SettingsPage
import app.pulse4.ui.SourceHealth
import app.pulse4.ui.SyncSchedule
import app.pulse4.ui.UnusedAppPolicy
import app.pulse4.ui.UnusedAppRestrictions
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val UNUSED_STATUS_TIMEOUT_S = 5L

private val CardBackground = Color(0xFF111827)
private val CardBorder = Color(0xFF1E293B)
private val MutedText = Color(0xFF94A3B8)

internal fun Context.notificationsGranted(): Boolean =
    Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
        checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

/** Stav uspávání nepoužívané aplikace (G-V03). Na Androidu 9 a 10 se ptá obchodu přes službu, proto mimo hlavní vlákno. */
internal suspend fun readUnusedAppRestrictions(context: Context): UnusedAppRestrictions = withContext(Dispatchers.IO) {
    runCatchingCancellable {
        val status = PackageManagerCompat.getUnusedAppRestrictionsStatus(context.applicationContext)
            .get(UNUSED_STATUS_TIMEOUT_S, TimeUnit.SECONDS)
        UnusedAppPolicy.fromStatus(status)
    }.getOrDefault(UnusedAppRestrictions.UNAVAILABLE)
}

internal fun unusedAppSettingsIntent(context: Context): Intent =
    IntentCompat.createManageUnusedAppRestrictionsIntent(context, context.packageName)

/**
 * Karta „Práce na pozadí“ v Nastavení: poctivý popis toho, co Android na pozadí dovolí (G-09), volba
 * režimu, chybějící schránka a stav uspávání nepoužívané aplikace (G-V03). Žádost o výjimku z optimalizace baterie
 * tu záměrně není: zásady Google Play ji této aplikaci nedovolují.
 */
@Composable
internal fun BackgroundWorkCard(sl: ServiceLocator, onOpen: (SettingsPage) -> Unit, onFeedback: (String) -> Unit) {
    var refresh by remember { mutableStateOf(0) }
    // Návrat ze systémového nastavení (oznámení, uspávání) musí stav přečíst znovu.
    LifecycleResumeEffect(Unit) {
        refresh++
        onPauseOrDispose { }
    }
    Card(
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(1.dp, CardBorder),
        colors = CardDefaults.cardColors(containerColor = CardBackground),
        modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            CardTitle(stringResource(R.string.play_bg_title))
            CardNote(stringResource(R.string.play_bg_body))
            WebDownloadSection(sl, onOpen)
            HorizontalDivider(color = CardBorder)
            BackgroundModeSection(sl, refresh, onRefresh = { refresh++ }, onFeedback = onFeedback)
            MissingMailboxSection(sl, refresh, onOpen)
            UnusedAppSection(refresh, onRefresh = { refresh++ })
        }
    }
}

@Composable
internal fun CardTitle(text: String) {
    Text(text, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, color = Color.White)
}

@Composable
private fun CardNote(text: String, color: Color = MutedText) {
    Text(text, style = MaterialTheme.typography.labelSmall, color = color)
}

/** Kdy se stahuje z webu výrobců: jen připojené účty, nastavený odstup a poslední stažení. Klepnutí otevře stránku zdroje. */
@Composable
private fun WebDownloadSection(sl: ServiceLocator, onOpen: (SettingsPage) -> Unit) {
    val sources = webSources(sl).filter { it.health != SourceHealth.OFF }
    if (sources.isEmpty()) return
    HorizontalDivider(color = CardBorder)
    CardTitle(stringResource(R.string.play_web_title))
    CardNote(stringResource(R.string.play_web_body))
    sources.forEach { source ->
        val texts = source.page.texts() ?: return@forEach
        val every = if (source.minutes == SyncSchedule.OFF) stringResource(R.string.play_web_off) else stringResource(R.string.play_web_every, SyncSchedule.label(source.minutes))
        PageRow(texts.icon, stringResource(texts.title), source.health.text(source.lastSuccessMs), source.health.color(), inset = 0.dp, note = every) { onOpen(source.page) }
    }
}

/** Hodinky pro volbu režimu. [blocked] = čtení je zapnuté, ale chybí mu oprávnění nebo Bluetooth. */
private class QuietWatch(val supported: Boolean, val quiet: Boolean, val listening: Boolean, val blocked: Boolean)

/**
 * Volba, co běží při zavřené aplikaci ([BackgroundMode]): nic stálého, nebo tiché čtení hodinek. Spojení s kontakty
 * se na pozadí nedrží v žádném režimu.
 */
@Composable
private fun BackgroundModeSection(sl: ServiceLocator, refresh: Int, onRefresh: () -> Unit, onFeedback: (String) -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val watch by io(refresh) {
        val s = sl.garminDirect.status()
        val on = s.listen.enabled
        QuietWatch(CompanionPairing.canObservePresence(ctx), s.quiet && on, on, blocked = on && !(s.permissionGranted && NearbyBluetooth.isEnabled(ctx)))
    }
    val savingDone = stringResource(R.string.play_mode_saving_done)

    fun stopReading() {
        scope.launch {
            withContext(Dispatchers.IO) { BleSessions.stopListening(ctx).join() }
            onFeedback(savingDone)
            onRefresh()
        }
    }
    val turnOnQuietly = rememberQuietSetup(sl, onMessage = onFeedback, onChange = onRefresh)
    val gate = rememberBluetoothGate(onFeedback)
    val w = watch
    val selected = w?.let { BackgroundMode.of(it.quiet) }
    CardTitle(stringResource(R.string.play_mode_title))
    Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        BackgroundMode.entries.forEach { mode ->
            val supported = mode != BackgroundMode.QUIET || w?.supported != false
            val body = if (supported) mode.body() else R.string.play_mode_quiet_unsupported
            val setup = if (mode == BackgroundMode.QUIET && supported && w?.quiet == false) " " + stringResource(R.string.play_mode_quiet_setup) else ""
            ModeRow(stringResource(mode.title()), stringResource(body) + setup, mode == selected, enabled = selected != null && supported) {
                if (mode != selected) if (mode == BackgroundMode.QUIET) turnOnQuietly() else stopReading()
            }
        }
    }
    val note = when {
        selected == BackgroundMode.QUIET -> R.string.play_mode_quiet_note
        w?.listening == true -> R.string.play_mode_watch_service_note
        else -> null
    }
    note?.let { CardNote(stringResource(it), color = Color.White) }
    if (w?.blocked == true) {
        CardNote(stringResource(R.string.play_mode_blocked), color = SettingsWarn)
        OutlinedButton(onClick = { gate.ready { BleSessions.startListening(ctx); onRefresh() } }, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.play_mode_unblock))
        }
    }
    if (w?.listening == true && !w.quiet) {
        OutlinedButton(onClick = ::stopReading, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.play_mode_stop_reading)) }
    }
}

internal fun mailboxMissing(sl: ServiceLocator): Boolean = BackgroundChangePolicy.mailboxMissing(
    hasContacts = sl.db.contacts().allNow().isNotEmpty(),
    manualNetwork = sl.settings.networkMode == NetworkMode.MANUAL,
    hasOwnMailbox = sl.bridge.hasOwnMailbox(),
)

/** Bez vlastní schránky se telefony na pozadí skoro nepotkají: říct to a dovést uživatele k nastavení. */
@Composable
private fun MissingMailboxSection(sl: ServiceLocator, refresh: Int, onOpen: (SettingsPage) -> Unit) {
    val missing by io(refresh) { mailboxMissing(sl) }
    var choosing by rememberSaveable { mutableStateOf(false) }
    if (choosing) MissingMailboxDialog(sl) { choosing = false }
    if (missing != true) return
    HorizontalDivider(color = CardBorder)
    CardTitle(stringResource(R.string.play_mailbox_title))
    CardNote(stringResource(R.string.play_mailbox_missing))
    OutlinedButton(onClick = { choosing = true }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.play_mailbox_open)) }
}

@Composable
internal fun ModeRow(title: String, body: String, selected: Boolean, enabled: Boolean = true, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().selectable(selected, enabled = enabled, role = Role.RadioButton, onClick = onClick)
            .alpha(if (enabled) 1f else 0.6f).padding(vertical = 6.dp),
    ) {
        RadioButton(selected = selected, onClick = null, enabled = enabled, modifier = Modifier.padding(top = 2.dp, end = 10.dp))
        Column(Modifier.weight(1f)) {
            CardTitle(title)
            CardNote(body)
        }
    }
}

private fun BackgroundMode.title(): Int = when (this) {
    BackgroundMode.SAVING -> R.string.play_mode_saving_title
    BackgroundMode.QUIET -> R.string.play_mode_quiet_title
}

private fun BackgroundMode.body(): Int = when (this) {
    BackgroundMode.SAVING -> R.string.play_mode_saving_body
    BackgroundMode.QUIET -> R.string.play_mode_quiet_body
}

/** Stav uspávání nepoužívané aplikace s tlačítkem do nastavení systému (G-V03). */
@Composable
private fun UnusedAppSection(refresh: Int, onRefresh: () -> Unit) {
    val ctx = LocalContext.current
    val restrictions by produceState<UnusedAppRestrictions?>(null, refresh) { value = readUnusedAppRestrictions(ctx) }
    val settingsLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { onRefresh() }
    when (restrictions) {
        UnusedAppRestrictions.ENABLED -> {
            HorizontalDivider(color = CardBorder)
            CardTitle(stringResource(R.string.play_unused_title))
            CardNote(stringResource(R.string.play_unused_enabled) + " " + stringResource(R.string.play_unused_hint))
            OutlinedButton(
                onClick = { runCatchingCancellable { settingsLauncher.launch(unusedAppSettingsIntent(ctx)) } },
                modifier = Modifier.fillMaxWidth(),
            ) { Text(stringResource(R.string.play_unused_open_settings)) }
        }
        UnusedAppRestrictions.DISABLED -> {
            HorizontalDivider(color = CardBorder)
            CardNote(stringResource(R.string.play_unused_disabled))
        }
        UnusedAppRestrictions.UNAVAILABLE, null -> Unit
    }
}
