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
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.pulse4.android.ui.theme.MutedText
import app.pulse4.android.R
import app.pulse4.android.ble.CompanionPairing
import app.pulse4.android.di.ServiceLocator
import app.pulse4.android.work.BleSessions
import app.pulse4.android.work.LiveDelivery
import app.pulse4.android.work.PulseSyncService
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.ui.BackgroundMode
import app.pulse4.ui.LiveDeliveryState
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

internal fun setLiveDelivery(context: Context, sl: ServiceLocator, on: Boolean) {
    sl.settings.liveDeliveryEnabled = on
    PulseSyncService.syncState(context)
}

/**
 * Karta „Práce na pozadí“ v Nastavení: poctivý popis toho, co Android na pozadí dovolí (G-09), volitelné živé
 * doručování (I-04 / G-08) a stav uspávání nepoužívané aplikace (G-V03). Žádost o výjimku z optimalizace baterie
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
            UnusedAppSection(refresh, onRefresh = { refresh++ })
        }
    }
}

@Composable
private fun CardTitle(text: String) {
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
        PageRow(texts.icon, stringResource(texts.title), every + "\n" + source.health.text(source.lastSuccessMs), source.health.color(), inset = 0.dp) { onOpen(source.page) }
    }
}

/** Hodinky pro volbu režimu: adresa, jen když tichý režim jde na tomto telefonu zapnout. */
private class QuietWatch(val address: String?, val supported: Boolean, val quiet: Boolean, val listening: Boolean)

/**
 * Volba, co běží při zavřené aplikaci ([BackgroundMode]). Tichý režim čte hodinky, živé doručování drží spojení
 * s kontakty; volba Úsporně vypne obojí. Přechod na živé doručování tiché čtení hodinek nechá běžet.
 */
@Composable
private fun BackgroundModeSection(sl: ServiceLocator, refresh: Int, onRefresh: () -> Unit, onFeedback: (String) -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val state by remember(sl) { LiveDelivery.stateFlow(sl) }.collectAsStateWithLifecycle(initialValue = null)
    val watch by io(refresh) {
        val s = sl.garminDirect.status()
        QuietWatch(s.address?.takeIf { s.permissionGranted }, CompanionPairing.canObservePresence(ctx), s.quiet && s.listen.enabled, s.listen.enabled)
    }
    val notificationsGranted = remember(refresh) { ctx.notificationsGranted() }
    val done = BackgroundMode.entries.associateWith { stringResource(it.done()) }

    fun switchTo(mode: BackgroundMode) {
        scope.launch(Dispatchers.IO) {
            val switched = mode != BackgroundMode.QUIET || BleSessions.startQuiet(ctx)
            if (switched) setLiveDelivery(ctx, sl, on = mode == BackgroundMode.LIVE)
            if (mode == BackgroundMode.SAVING && watch?.quiet == true) BleSessions.stopListening(ctx).join()
            onFeedback(if (switched) done.getValue(mode) else GarminDirectTexts.QUIET_REFUSED)
            onRefresh()
        }
    }
    val askForQuiet = rememberQuietConsent(onGranted = { switchTo(BackgroundMode.QUIET) }, onMessage = onFeedback)
    // Zapnout lze i bez oznámení; služba pak běží, jen ji Android v liště neukazuje (karta to říká).
    val notifLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        onRefresh()
        switchTo(BackgroundMode.LIVE)
    }
    val settingsLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { onRefresh() }

    val w = watch
    val selected = if (state == null || w == null) null else BackgroundMode.of(state != LiveDeliveryState.OFF, w.quiet)
    CardTitle(stringResource(R.string.play_mode_title))
    Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        BackgroundMode.entries.forEach { mode ->
            val body = when {
                mode != BackgroundMode.QUIET || w == null -> mode.body()
                !w.supported -> R.string.play_mode_quiet_unsupported
                w.address == null -> R.string.play_mode_quiet_no_watch
                else -> mode.body()
            }
            ModeRow(stringResource(mode.title()), stringResource(body), mode == selected, enabled = selected != null && body == mode.body()) {
                when {
                    mode == selected -> Unit
                    mode == BackgroundMode.LIVE && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !notificationsGranted ->
                        notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                    mode == BackgroundMode.QUIET && w?.quiet != true -> w?.address?.let(askForQuiet)
                    else -> switchTo(mode)
                }
            }
        }
    }
    val note = when {
        selected == BackgroundMode.QUIET -> R.string.play_mode_quiet_note
        selected == BackgroundMode.LIVE && w?.quiet == true -> R.string.play_mode_live_quiet_note
        selected != null && w?.listening == true && !w.quiet -> R.string.play_mode_watch_service_note
        else -> null
    }
    listOfNotNull(liveStateText(state), note).forEach { CardNote(stringResource(it), color = Color.White) }
    if (selected == BackgroundMode.LIVE && !notificationsGranted) {
        CardNote(stringResource(R.string.play_live_notifications_hidden), color = MaterialTheme.colorScheme.error)
        OutlinedButton(
            onClick = {
                runCatchingCancellable {
                    settingsLauncher.launch(
                        Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                            .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, ctx.packageName),
                    )
                }
            },
            modifier = Modifier.fillMaxWidth(),
        ) { Text(stringResource(R.string.play_live_allow_notifications)) }
    }
}

@Composable
private fun ModeRow(title: String, body: String, selected: Boolean, enabled: Boolean, onClick: () -> Unit) {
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
    BackgroundMode.LIVE -> R.string.play_live_switch_title
}

private fun BackgroundMode.body(): Int = when (this) {
    BackgroundMode.SAVING -> R.string.play_mode_saving_body
    BackgroundMode.QUIET -> R.string.play_mode_quiet_body
    BackgroundMode.LIVE -> R.string.play_live_switch_body
}

private fun BackgroundMode.done(): Int = when (this) {
    BackgroundMode.SAVING -> R.string.play_mode_saving_done
    BackgroundMode.QUIET -> R.string.play_mode_quiet_done
    BackgroundMode.LIVE -> R.string.play_live_feedback_on
}

/** Text ke stavu živého doručování; `null`, když je vypnuté nebo se stav teprve načítá. */
internal fun liveStateText(state: LiveDeliveryState?): Int? = when (state) {
    LiveDeliveryState.RUNNING -> R.string.play_live_state_running
    LiveDeliveryState.PAUSED_MANUAL_NETWORK -> R.string.play_live_state_manual
    LiveDeliveryState.WAITING_FOR_CONTACT -> R.string.play_live_state_no_contact
    LiveDeliveryState.OFF, null -> null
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
