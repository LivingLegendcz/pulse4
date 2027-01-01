package app.pulse4.android.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.bluetooth.BluetoothDevice
import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.pulse4.android.ble.BlePermissions
import app.pulse4.android.ble.CompanionPairing
import app.pulse4.android.di.BondedWatchCandidate
import app.pulse4.android.di.ServiceLocator
import app.pulse4.android.work.BleSessions
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.domain.tr
import app.pulse4.garmin.ble.GarminGatt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Jediné hodinky Garmin v telefonu není potřeba vybírat; jinak `null` a rozhodne uživatel. */
internal fun onlyGarmin(bonded: List<BondedWatchCandidate>): BondedWatchCandidate? = bonded.singleOrNull { it.looksLikeGarmin }

/**
 * Zapne tiché čtení hodinek celé najednou: oprávnění, Bluetooth, výběr hodinek i souhlas telefonu. Ptá se jen na to,
 * co ještě chybí. Nově nalezené hodinky se uloží až po souhlasu, takže po odmítnutí zůstane všechno, jak bylo.
 */
@Composable
internal fun rememberQuietSetup(sl: ServiceLocator, onMessage: (String) -> Unit, onChange: () -> Unit): () -> Unit {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    // Jméno a adresa jako dvě hodnoty: vybrané hodinky přežijí i to, že Android obrazovku pod svým dotazem zahodí.
    var newAddress by rememberSaveable { mutableStateOf<String?>(null) }
    var newName by rememberSaveable { mutableStateOf<String?>(null) }
    var offered by remember { mutableStateOf<List<BondedWatchCandidate>?>(null) }

    fun turnOn() {
        val added = newAddress?.let { BondedWatchCandidate(it, newName ?: it, looksLikeGarmin = true) }
        scope.launch {
            val on = withContext(Dispatchers.IO + NonCancellable) { BleSessions.startQuiet(ctx, added) }
            onMessage(if (on) tr("Zapnuto: Tiše s hodinkami.", "Quiet watch reading is on.") else GarminDirectTexts.QUIET_REFUSED)
            onChange()
        }
    }
    val consent = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { res ->
        if (res.resultCode == Activity.RESULT_OK) turnOn() else onMessage(GarminDirectTexts.QUIET_REFUSED)
    }
    fun ask(address: String, added: BondedWatchCandidate? = null) {
        newAddress = added?.address
        newName = added?.name
        // Když telefon hodinky nenajde, systém se už neozve; bez téhle věty by tlačítko vypadalo rozbitě.
        onMessage(GarminDirectTexts.QUIET_ASKING)
        CompanionPairing.associate(
            ctx, CompanionPairing.requestBonded(address),
            onChooser = { consent.launch(IntentSenderRequest.Builder(it).build()) },
            onError = onMessage,
        )
    }
    val search = rememberOwnPairing(sl, onMessage) {
        newAddress = null
        scope.launch {
            // První synchronizace hodinky spáruje; bez ní by tiché čtení nemělo na co navázat.
            BleSessions.runWatchSync(ctx)
            turnOn()
        }
    }
    val gate = rememberBluetoothGate(onMessage)
    offered?.let { bonded ->
        BondedWatchDialog(bonded, onDismiss = { offered = null }, onSearch = { offered = null; search() }) {
            offered = null
            ask(it.address, it)
        }
    }
    return {
        gate.ready {
            scope.launch {
                val (address, bonded) = withContext(Dispatchers.IO) { sl.garminDirect.address to sl.garminDirect.bondedCandidates() }
                val only = onlyGarmin(bonded)
                if (address != null) ask(address) else if (only != null) ask(only.address, only) else offered = bonded
            }
        }
    }
}

/** Vyhledání hodinek bez Garmin Connect v systémovém okně. Po výběru se hodinky uloží a zavolá se [onPaired]. */
@Composable
internal fun rememberOwnPairing(sl: ServiceLocator, onMessage: (String) -> Unit, onPaired: () -> Unit): () -> Unit {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val chooser = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { res ->
        val associated = if (res.resultCode == Activity.RESULT_OK) CompanionPairing.parseResult(res.data) else null
        if (associated == null) {
            onMessage(tr("Párování zrušeno.", "Pairing cancelled."))
        } else {
            val label = associated.name ?: associated.device?.labelOrNull(ctx)
            scope.launch {
                withContext(Dispatchers.IO) { sl.garminDirect.remember(associated.address, label) }
                onMessage(
                    tr(
                        "Hodinky spárovány samostatně. Na hodinkách potvrďte párovací kód, pokud se zobrazí.",
                        "The watch is paired on its own. Confirm the pairing code on the watch if it appears.",
                    ),
                )
                onPaired()
            }
        }
    }
    return {
        CompanionPairing.associate(
            ctx, CompanionPairing.request(GarminGatt.SERVICE_V2),
            onChooser = { chooser.launch(IntentSenderRequest.Builder(it).build()) },
            onError = onMessage,
        )
    }
}

@SuppressLint("MissingPermission") // jméno zařízení se čte jen po udělení BLUETOOTH_CONNECT (BlePermissions.granted)
private fun BluetoothDevice.labelOrNull(ctx: Context): String? = if (BlePermissions.granted(ctx)) runCatchingCancellable { name }.getOrNull() else null

/** Hodinky, které telefon už zná; když mezi nimi nejsou, nabídne vyhledání ([onSearch]). */
@Composable
internal fun BondedWatchDialog(candidates: List<BondedWatchCandidate>, onDismiss: () -> Unit, onSearch: () -> Unit, onPick: (BondedWatchCandidate) -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (candidates.isEmpty()) tr("Telefon ještě žádné hodinky nezná", "The phone does not know any watch yet") else tr("Které hodinky číst?", "Which watch to read?")) },
        text = {
            Column(Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    if (candidates.isEmpty()) tr(
                        "Dejte hodinky k telefonu a vyhledejte je. Pokud používáte Garmin Connect, přidejte je nejdřív v něm.",
                        "Put the watch near the phone and search for it. If you use Garmin Connect, add the watch there first.",
                    ) else tr(
                        "Vyberte hodinky, které máte v Garmin Connect. Zůstanou v něm; Pulse4 si jen uloží kopii dat, která si vezme.",
                        "Choose the watch you have in Garmin Connect. It stays there; Pulse4 only saves a copy of the data Garmin Connect takes.",
                    ),
                    style = MaterialTheme.typography.bodySmall,
                )
                if (candidates.isEmpty()) OpenGarminConnect()
                candidates.forEach { c ->
                    Row(
                        Modifier.fillMaxWidth().clickable { onPick(c) }.padding(vertical = 8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(c.name, fontWeight = if (c.looksLikeGarmin) FontWeight.Bold else FontWeight.Normal)
                            Text(c.address, style = MaterialTheme.typography.labelSmall, color = SettingsMuted)
                        }
                        if (c.looksLikeGarmin) Text("Garmin", style = MaterialTheme.typography.labelSmall, color = SettingsGood)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onSearch) { Text(if (candidates.isEmpty()) tr("Vyhledat hodinky", "Search for a watch") else tr("Vyhledat jiné", "Search for another")) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(tr("Zavřít", "Close")) } },
    )
}
