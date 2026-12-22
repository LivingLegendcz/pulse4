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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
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
import androidx.core.content.IntentCompat
import androidx.core.content.PackageManagerCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.pulse4.android.ui.theme.MutedText
import app.pulse4.android.R
import app.pulse4.android.di.ServiceLocator
import app.pulse4.android.work.LiveDelivery
import app.pulse4.android.work.PulseSyncService
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.ui.LiveDeliveryState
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
internal fun BackgroundWorkCard(sl: ServiceLocator, onFeedback: (String) -> Unit) {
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
            HorizontalDivider(color = CardBorder)
            LiveDeliverySection(sl, refresh, onRefresh = { refresh++ }, onFeedback = onFeedback)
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

/** Přepínač živého doručování, jeho skutečný stav a upozornění na skryté oznámení. */
@Composable
private fun LiveDeliverySection(sl: ServiceLocator, refresh: Int, onRefresh: () -> Unit, onFeedback: (String) -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val state by remember(sl) { LiveDelivery.stateFlow(sl) }.collectAsStateWithLifecycle(initialValue = null)
    val enabled = state != null && state != LiveDeliveryState.OFF
    val notificationsGranted = remember(refresh) { ctx.notificationsGranted() }
    val feedbackOn = stringResource(R.string.play_live_feedback_on)
    val feedbackOff = stringResource(R.string.play_live_feedback_off)

    fun switchLive(on: Boolean) {
        scope.launch(Dispatchers.IO) {
            setLiveDelivery(ctx, sl, on)
            onFeedback(if (on) feedbackOn else feedbackOff)
        }
    }
    // Zapnout lze i bez oznámení; služba pak běží, jen ji Android v liště neukazuje (karta to říká).
    val notifLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        onRefresh()
        switchLive(true)
    }
    val settingsLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { onRefresh() }

    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            CardTitle(stringResource(R.string.play_live_switch_title))
            CardNote(stringResource(R.string.play_live_switch_body))
        }
        Switch(
            checked = enabled,
            enabled = state != null,
            onCheckedChange = { checked ->
                if (checked && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !notificationsGranted) {
                    notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                } else {
                    switchLive(checked)
                }
            },
        )
    }
    liveStateText(state)?.let { CardNote(stringResource(it), color = Color.White) }
    if (enabled && !notificationsGranted) {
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
