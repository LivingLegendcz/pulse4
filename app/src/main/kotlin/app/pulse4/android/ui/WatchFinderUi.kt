package app.pulse4.android.ui

import android.content.Intent
import android.provider.Settings
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.PhoneAndroid
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import app.pulse4.android.di.GarminDirectStatus
import app.pulse4.android.di.ServiceLocator
import app.pulse4.android.di.WatchFindState
import app.pulse4.domain.tr
import app.pulse4.ui.SignalReading
import app.pulse4.ui.SignalTrend
import app.pulse4.ui.SignalZone

internal object WatchFinderTexts {
    val NOTE get() = tr(
        "Čím menší kruh, tím jste blíž. Směr z Bluetooth poznat nejde a zdi signál oslabují.",
        "The smaller the circle, the closer you are. Bluetooth cannot tell the direction, and walls weaken the signal.",
    )

    val PHONE_BESIDE get() = tr(
        "Spusťte hledání telefonu na hodinkách. Když není připojený Garmin Connect, telefon rozezvoní Pulse4.",
        "Start the phone search on the watch. When Garmin Connect is not connected, Pulse4 rings the phone.",
    )
    val PHONE_ALONE get() = tr("Spusťte hledání telefonu na hodinkách a Pulse4 telefon rozezvoní.", "Start the phone search on the watch and Pulse4 rings the phone.")

    fun headline(s: WatchFindState): String = when (s.signal?.zone) {
        SignalZone.AT_HAND -> tr("Jsou u vás", "Right by you")
        SignalZone.NEAR -> tr("Jste blízko", "You are near")
        SignalZone.AROUND -> tr("Někde poblíž", "Somewhere around")
        SignalZone.FAR -> tr("Ještě daleko", "Still far")
        null -> if (s.searching) tr("Hledám hodinky…", "Looking for the watch…") else tr("Hodinky nejsou v dosahu", "The watch is out of range")
    }

    fun hint(s: WatchFindState, lastHeard: String?): String = when (s.signal?.trend) {
        SignalTrend.CLOSER -> tr("Přibližujete se", "Getting closer")
        SignalTrend.AWAY -> tr("Vzdalujete se", "Getting farther")
        SignalTrend.STEADY -> if (s.signal.zone == SignalZone.AT_HAND) tr("Rozhlédněte se kolem sebe", "Look around you") else tr("Pomalu se projděte", "Walk around slowly")
        null -> if (s.searching) tr("Chvíli to může trvat.", "It may take a moment.") else {
            tr("Zkouším to dál. Projděte místa, kde mohou být.", "Still trying. Walk through the places where it may be.") +
                lastHeard?.let { tr(" Naposledy se ozvaly $it.", " It last spoke $it.") }.orEmpty()
        }
    }
}

/** Hledání hodinek přes celou obrazovku. Měří a zvoní, jen dokud je vidět. */
@Composable
internal fun WatchFinderDialog(sl: ServiceLocator, watch: GarminDirectStatus, onDismiss: () -> Unit) {
    val finder = sl.garminDirect.finder
    val state by finder.state.collectAsStateWithLifecycle()
    val owner = LocalLifecycleOwner.current
    val haptic = LocalHapticFeedback.current
    LaunchedEffect(owner) { owner.repeatOnLifecycle(Lifecycle.State.RESUMED) { finder.run() } }
    KeepScreenOnWhile(true)
    var felt by remember { mutableStateOf<SignalZone?>(null) }
    LaunchedEffect(state.signal?.zone) {
        val zone = state.signal?.zone ?: return@LaunchedEffect
        if (felt?.let { zone < it } == true) haptic.performHapticFeedback(HapticFeedbackType.LongPress)
        felt = zone
    }
    val lastHeard = remember(watch) { listOfNotNull(watch.listen.lastHeardMs, watch.lastSyncMs).maxOrNull()?.let(activeFmt::time) }
    FullScreenDialog(tr("Najít hodinky", "Find the watch"), nested = false, onBack = onDismiss) {
        val ctx = LocalContext.current
        var canRing by remember { mutableStateOf(true) }
        LifecycleResumeEffect(Unit) {
            canRing = NotificationManagerCompat.from(ctx).areNotificationsEnabled()
            onPauseOrDispose {}
        }
        WatchFinderContent(state, lastHeard, finder::ring) {
            if (watch.listen.enabled) FindPhoneNote(watch.coexistenceMode, canRing) {
                ctx.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, ctx.packageName))
            }
        }
    }
}

@Composable
internal fun WatchFinderContent(state: WatchFindState, lastHeard: String?, onRing: (Boolean) -> Unit, below: @Composable () -> Unit = {}) {
    val color by animateColorAsState(
        when (state.signal?.zone) {
            SignalZone.AT_HAND, SignalZone.NEAR -> SettingsGood
            SignalZone.AROUND -> SettingsAccent
            SignalZone.FAR -> SettingsWarn
            null -> SettingsMuted
        },
        label = "zone",
    )
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(vertical = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Radar(state.signal, color, sweeping = state.searching || state.signal != null)
        Column(Modifier.fillMaxWidth().semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }, horizontalAlignment = Alignment.CenterHorizontally) {
            Text(WatchFinderTexts.headline(state), style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.ExtraBold, color = color, textAlign = TextAlign.Center)
            Text(WatchFinderTexts.hint(state, lastHeard), style = MaterialTheme.typography.titleMedium, color = SettingsSoft, textAlign = TextAlign.Center)
        }
        state.problem?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = SettingsWarn, textAlign = TextAlign.Center) }
        if (state.ringing) OutlinedButton(onClick = { onRing(false) }, modifier = Modifier.fillMaxWidth()) { Text(tr("Hodinky zvoní, utišit", "The watch is ringing, silence it")) }
        else Button(onClick = { onRing(true) }, enabled = state.signal != null, modifier = Modifier.fillMaxWidth()) { Text(tr("Rozezvonit hodinky", "Ring the watch")) }
        Text(WatchFinderTexts.NOTE, style = MaterialTheme.typography.bodySmall, color = SettingsMuted, textAlign = TextAlign.Center)
        below()
    }
}

/** Opačný směr: hledání telefonu se spouští na hodinkách, tady je jen vysvětlené a případně povolené. */
@Composable
internal fun FindPhoneNote(besideConnect: Boolean, canRing: Boolean, onAllow: () -> Unit) = SettingsCard(tr("Najít telefon z hodinek", "Find the phone from the watch")) {
    CardLead(if (besideConnect) WatchFinderTexts.PHONE_BESIDE else WatchFinderTexts.PHONE_ALONE)
    if (canRing) return@SettingsCard
    CardLead(tr("Pulse4 ale teď zvonit nemůže, má vypnutá oznámení.", "But Pulse4 cannot ring now, its notifications are off."), SettingsWarn)
    OutlinedButton(onClick = onAllow, modifier = Modifier.fillMaxWidth()) { Text(tr("Povolit oznámení", "Allow notifications")) }
}

/**
 * Telefon uprostřed, hodinky jsou někde na barevném kruhu: čím blíž, tím menší kruh. Bod by tvrdil směr, který Bluetooth
 * nezná.
 */
@Composable
private fun Radar(signal: SignalReading?, color: Color, sweeping: Boolean) {
    val closeness by animateFloatAsState(signal?.closeness ?: 0f, tween(600), label = "closeness")
    val wave by rememberInfiniteTransition(label = "wave").animateFloat(0f, 1f, infiniteRepeatable(tween(2_200, easing = LinearEasing)), label = "wave")
    Box(Modifier.widthIn(max = 340.dp).fillMaxWidth().aspectRatio(1f), contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize()) {
            val full = size.minDimension / 2 - 8.dp.toPx()
            val core = 40.dp.toPx()
            for (i in 1..RINGS) drawCircle(Color(0xFF1E293B), core + (full - core) * i / RINGS, style = Stroke(1.5.dp.toPx()))
            if (sweeping) drawCircle(color.copy(alpha = 0.35f * (1 - wave)), core + (full - core) * wave, style = Stroke(2.dp.toPx()))
            if (signal != null) {
                val at = core + 8.dp.toPx() + (full - core - 8.dp.toPx()) * (1 - closeness)
                drawCircle(color.copy(alpha = 0.10f), at)
                drawCircle(color.copy(alpha = 0.25f), at, style = Stroke(16.dp.toPx()))
                drawCircle(color, at, style = Stroke(5.dp.toPx()))
            }
            drawCircle(Color(0xFF162033), core)
        }
        Icon(Icons.Outlined.PhoneAndroid, contentDescription = null, tint = Color.White, modifier = Modifier.size(36.dp))
    }
}

private const val RINGS = 4
