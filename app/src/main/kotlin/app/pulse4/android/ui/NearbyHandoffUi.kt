package app.pulse4.android.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.pulse4.android.R
import app.pulse4.android.ble.CompanionPairing
import app.pulse4.android.ble.NearbyBluetooth
import app.pulse4.android.ble.NearbyRadioError
import app.pulse4.android.di.NearbyHandoff
import app.pulse4.android.di.NearbyPeerResult
import app.pulse4.android.di.NearbyPhase
import app.pulse4.android.di.NearbyState
import app.pulse4.android.di.ServiceLocator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Karta s předáním přes Bluetooth. Na telefonu, který to neumí, se neukáže. */
@Composable
internal fun NearbyHandoffCard(sl: ServiceLocator, modifier: Modifier = Modifier) {
    val handoff = remember(sl) { sl.nearbyHandoff } ?: return
    var open by rememberSaveable { mutableStateOf(false) }
    Card(
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(1.dp, Color(0xFF38BDF8).copy(alpha = 0.35f)),
        colors = CardDefaults.cardColors(containerColor = Color(0xFF111827)),
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.nearby_title), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, color = Color.White)
            Text(stringResource(R.string.nearby_card_body), style = MaterialTheme.typography.bodySmall, color = Color(0xFFCBD5E1))
            OutlinedButton(
                onClick = { open = true },
                colors = ButtonDefaults.outlinedButtonColors(contentColor = Color(0xFF38BDF8)),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(stringResource(R.string.nearby_card_button))
            }
        }
    }
    if (open) NearbyHandoffDialog(sl, handoff, onClose = { open = false })
}

/** Co brání začít; `null` = lze spustit. */
internal enum class NearbyBlocker { NO_CONTACTS, PERMISSION, PERMISSION_DENIED, BLUETOOTH_OFF }

internal fun nearbyBlocker(contacts: Int, granted: Boolean, denied: Boolean, bluetoothOn: Boolean): NearbyBlocker? = when {
    contacts == 0 -> NearbyBlocker.NO_CONTACTS
    !granted -> if (denied) NearbyBlocker.PERMISSION_DENIED else NearbyBlocker.PERMISSION
    !bluetoothOn -> NearbyBlocker.BLUETOOTH_OFF
    else -> null
}

@Composable
private fun NearbyHandoffDialog(sl: ServiceLocator, handoff: NearbyHandoff, onClose: () -> Unit) {
    val ctx = LocalContext.current
    val state by handoff.state.collectAsStateWithLifecycle()
    var refresh by remember { mutableStateOf(0) }
    var denied by rememberSaveable { mutableStateOf(false) }
    val names by produceState<Map<String, String>?>(null, sl) {
        value = withContext(Dispatchers.IO) { sl.db.contacts().allNow().associate { it.identity to it.displayName } }
    }

    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        denied = result.values.any { !it }
        refresh++
        if (!denied && NearbyBluetooth.isEnabled(ctx)) handoff.start()
    }
    val enableBluetooth = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        refresh++
        if (it.resultCode == Activity.RESULT_OK) handoff.start()
    }

    val blocker = remember(names, refresh, denied, state.error) {
        names?.let { nearbyBlocker(it.size, NearbyBluetooth.granted(ctx), denied, NearbyBluetooth.isEnabled(ctx)) }
    }
    val close = {
        handoff.reset()
        onClose()
    }

    // Předání běží jen při viditelné obrazovce. Otočení telefonu ho nepřeruší, odchod z aplikace ano.
    LifecycleStartEffect(handoff) {
        refresh++
        onStopOrDispose { if (ctx.findHostActivity()?.isChangingConfigurations != true) handoff.stop() }
    }
    KeepScreenOnWhile(state.running)

    AlertDialog(
        onDismissRequest = close,
        // Klepnutí vedle nesmí přenos omylem přerušit.
        properties = DialogProperties(dismissOnClickOutside = false),
        title = { Text(stringResource(R.string.nearby_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (blocker != null && !state.running) {
                    BlockerText(blocker)
                } else {
                    HandoffProgress(state, names.orEmpty())
                    if (state.running && !NearbyBluetoothSearch.automatic) ManualChoice(ctx, handoff)
                }
            }
        },
        confirmButton = {
            when {
                state.running -> Button(onClick = { handoff.stop() }) { Text(stringResource(R.string.nearby_stop)) }
                blocker == NearbyBlocker.PERMISSION ->
                    Button(onClick = { permission.launch(NearbyBluetooth.permissions) }) { Text(stringResource(R.string.nearby_allow)) }
                blocker == NearbyBlocker.PERMISSION_DENIED ->
                    Button(onClick = { ctx.startActivity(appSettingsIntent(ctx)); denied = false }) { Text(stringResource(R.string.nearby_open_settings)) }
                blocker == NearbyBlocker.BLUETOOTH_OFF ->
                    Button(onClick = { enableBluetooth.launch(enableBluetoothIntent()) }) { Text(stringResource(R.string.nearby_turn_on)) }
                blocker == NearbyBlocker.NO_CONTACTS || names == null -> Unit
                else -> Button(onClick = { handoff.start() }) {
                    Text(stringResource(if (state.phase == NearbyPhase.FINISHED) R.string.nearby_again else R.string.nearby_card_button))
                }
            }
        },
        dismissButton = {
            if (!state.running) TextButton(onClick = close) { Text(stringResource(R.string.nearby_close)) }
        },
    )
}

/** Hledá telefon sám (Android 12+), nebo je potřeba systémový výběr? */
private object NearbyBluetoothSearch {
    val automatic: Boolean = NearbyBluetooth.permissions.isNotEmpty()
}

@Composable
private fun BlockerText(blocker: NearbyBlocker) {
    val text = when (blocker) {
        NearbyBlocker.NO_CONTACTS -> R.string.nearby_no_contacts
        NearbyBlocker.PERMISSION -> R.string.nearby_permission
        NearbyBlocker.PERMISSION_DENIED -> R.string.nearby_permission_settings
        NearbyBlocker.BLUETOOTH_OFF -> R.string.nearby_bluetooth_off
    }
    if (blocker != NearbyBlocker.NO_CONTACTS) Text(stringResource(R.string.nearby_intro))
    Text(stringResource(text))
}

@Composable
internal fun HandoffProgress(state: NearbyState, names: Map<String, String>) {
    val unknown = stringResource(R.string.nearby_unknown_contact)
    if (state.phase == NearbyPhase.IDLE || state.phase == NearbyPhase.SEARCHING && state.results.isEmpty()) {
        Text(stringResource(R.string.nearby_intro))
    }
    if (state.phase == NearbyPhase.IDLE) {
        Text(stringResource(R.string.nearby_what), style = MaterialTheme.typography.bodySmall)
        return
    }
    val status = when (state.phase) {
        NearbyPhase.PREPARING -> stringResource(R.string.nearby_preparing)
        NearbyPhase.SEARCHING -> stringResource(if (state.results.isEmpty()) R.string.nearby_searching else R.string.nearby_searching_more)
        NearbyPhase.VERIFYING -> stringResource(R.string.nearby_verifying)
        NearbyPhase.EXCHANGING -> stringResource(R.string.nearby_exchanging, names[state.current] ?: unknown)
        else -> stringResource(finishedText(state))
    }
    Text(status, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, fontWeight = FontWeight.Bold)
    if (state.running) LinearProgressIndicator(Modifier.fillMaxWidth())
    state.results.forEach { PeerResult(it, names[it.contactId] ?: unknown) }
    if (state.strangerSeen) Text(stringResource(R.string.nearby_stranger), style = MaterialTheme.typography.bodySmall)
    if (state.connectionTrouble) Text(stringResource(R.string.nearby_trouble), style = MaterialTheme.typography.bodySmall)
}

internal fun finishedText(state: NearbyState): Int = when (state.error) {
    NearbyRadioError.BLUETOOTH_OFF -> R.string.nearby_bluetooth_off
    NearbyRadioError.NOT_SUPPORTED -> R.string.nearby_not_supported
    NearbyRadioError.PERMISSION -> R.string.nearby_permission_settings
    NearbyRadioError.FAILED -> R.string.nearby_failed
    null -> if (state.results.isEmpty() && !state.strangerSeen && !state.connectionTrouble) R.string.nearby_nobody else R.string.nearby_finished
}

@Composable
private fun PeerResult(result: NearbyPeerResult, name: String) {
    val stats = result.stats
    Column {
        Text(name, fontWeight = FontWeight.Bold)
        val nothingNew = stats.completed && stats.sent == 0 && stats.received == 0 && stats.pending == 0
        Text(
            if (nothingNew) stringResource(R.string.nearby_result_up_to_date) else stringResource(R.string.nearby_result_counts, stats.delivered, stats.received),
            style = MaterialTheme.typography.bodySmall,
        )
        if (!stats.completed) Text(stringResource(R.string.nearby_result_interrupted), style = MaterialTheme.typography.bodySmall)
        if (stats.pending > 0) Text(stringResource(R.string.nearby_result_pending, stats.pending), style = MaterialTheme.typography.bodySmall)
    }
}

/** Android 10 a 11: hledání by chtělo oprávnění k poloze, proto telefon vybere uživatel v systémovém dialogu. */
@Composable
private fun ManualChoice(ctx: Context, handoff: NearbyHandoff) {
    var problem by remember { mutableStateOf<String?>(null) }
    val chooser = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { res ->
        if (res.resultCode == Activity.RESULT_OK) NearbyBluetooth.peerFromChooser(ctx, res.data)?.let(handoff::connectChosen)
    }
    Text(stringResource(R.string.nearby_choose_hint), style = MaterialTheme.typography.bodySmall)
    OutlinedButton(
        onClick = {
            problem = null
            CompanionPairing.associate(
                ctx, NearbyBluetooth.chooserRequest(),
                onChooser = { chooser.launch(IntentSenderRequest.Builder(it).build()) },
                onError = { problem = it },
            )
        },
    ) { Text(stringResource(R.string.nearby_choose)) }
    problem?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
}

@Composable
private fun KeepScreenOnWhile(active: Boolean) {
    val view = LocalView.current
    DisposableEffect(view, active) {
        view.keepScreenOn = active
        onDispose { view.keepScreenOn = false }
    }
}

@SuppressLint("MissingPermission") // tlačítko je vidět až po udělení oprávnění
private fun enableBluetoothIntent() = Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)

private fun appSettingsIntent(ctx: Context) =
    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", ctx.packageName, null))

private tailrec fun Context.findHostActivity(): Activity? = when (this) {
    is Activity -> this
    is android.content.ContextWrapper -> baseContext.findHostActivity()
    else -> null
}
