package app.pulse4.android.ui

import app.pulse4.domain.runCatchingCancellable
import android.annotation.SuppressLint
import android.app.Activity
import android.bluetooth.BluetoothDevice
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.pulse4.android.ble.BlePermissions
import app.pulse4.android.ble.CompanionPairing
import app.pulse4.android.di.BondedWatchCandidate
import app.pulse4.android.di.ServiceLocator
import app.pulse4.garmin.ble.GarminGatt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Texty karet (čisté konstanty kvůli testům a lokalizaci). */
internal object GarminDirectTexts {
    const val TITLE = "Garmin přímo z hodinek (experimentální)"
    const val INTRO = "Pulse4 čte data přímo z hodinek přes Bluetooth, bez cloudu: tep, kroky, stres, Body Battery, " +
        "dech, SpO2, spánek, HRV a aktivity. Fáze spánku jen u hodinek, které je samy počítají; " +
        "u ostatních se uloží odhad délky spánku."
    const val WARNING = "Používáte Garmin Connect? Pak data načtěte přes „Načíst Garmin“ (Garmin účet) nebo kabelem USB-C. " +
        "Přes Bluetooth hodinky pustí stahování dat jen jedné aplikaci a Garmin Connect ho drží, dokud je připojený. " +
        "Přímé čtení přes Bluetooth je pro hodinky bez Garmin Connect (samostatné párování po jejich odebrání z Garmin Connect)."
    const val COEXIST_ON = "Zkusí číst vedle Garmin Connect; když je Garmin Connect připojený, hodinky to obvykle odmítnou"
    const val DIAGNOSTICS_HINT = "Pokud synchronizace nefunguje: Nastavení → Diagnostika → zapnout záznam Bluetooth provozu, synchronizovat a poslat balíček."
}

@SuppressLint("MissingPermission") // jméno zařízení se čte jen po udělení BLUETOOTH_CONNECT (BlePermissions.granted)
private fun BluetoothDevice.labelOrNull(ctx: android.content.Context): String? = if (BlePermissions.granted(ctx)) runCatchingCancellable { name }.getOrNull() else null

/** Karta v Nastavení → Zdroje dat: koexistenční výběr už spárovaných hodinek, samostatné párování a synchronizace. */
@Composable
internal fun GarminDirectCard(sl: ServiceLocator) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var refresh by remember { mutableIntStateOf(0) }
    var notice by remember { mutableStateOf<String?>(null) }
    var bondedDialog by remember { mutableStateOf<List<BondedWatchCandidate>?>(null) }
    var pendingAction by remember { mutableStateOf<String?>(null) }
    val running by sl.garminDirect.running.collectAsState()
    val status by io(refresh to running) { sl.garminDirect.status() }

    fun syncNow() {
        scope.launch {
            notice = "Připojuji se k hodinkám…"
            // Pod službou v popředí (connectedDevice): synchronizace doběhne i po odchodu z obrazovky (revize I-04).
            notice = app.pulse4.android.work.BleSessions.runWatchSync(ctx)
            refresh++
        }
    }

    fun openBondedPicker() {
        scope.launch {
            val list = withContext(Dispatchers.IO) { sl.garminDirect.bondedCandidates() }
            if (list.isEmpty()) {
                notice = "V systému nejsou žádná spárovaná Bluetooth zařízení (nebo chybí oprávnění)."
            } else {
                bondedDialog = list
            }
        }
    }

    val chooser = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { res ->
        val associated = if (res.resultCode == Activity.RESULT_OK) CompanionPairing.parseResult(res.data) else null
        if (associated == null) {
            notice = "Párování zrušeno."
        } else {
            val label = associated.name ?: associated.device?.labelOrNull(ctx)
            scope.launch {
                withContext(Dispatchers.IO) { sl.garminDirect.remember(associated.address, label) }
                notice = "Hodinky spárovány samostatně. Na hodinkách potvrďte párovací kód, pokud se zobrazí."
                refresh++
                syncNow()
            }
        }
    }

    fun startPairing() = CompanionPairing.associate(
        ctx, CompanionPairing.request(GarminGatt.SERVICE_V2),
        onChooser = { chooser.launch(IntentSenderRequest.Builder(it).build()) },
        onError = { notice = it },
    )

    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
        val act = pendingAction
        pendingAction = null
        if (granted.values.all { it }) {
            when (act) {
                "bonded" -> openBondedPicker()
                "pair" -> startPairing()
                else -> Unit
            }
        } else {
            notice = "Bez oprávnění „Zařízení v okolí“ se k hodinkám nelze připojit."
        }
        refresh++
    }

    bondedDialog?.let { candidates ->
        AlertDialog(
            onDismissRequest = { bondedDialog = null },
            title = { Text("Vybrat už spárované hodinky") },
            text = {
                Column(
                    Modifier
                        .heightIn(max = 320.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        "Vyberte hodinky spárované s Garmin Connect. Dokud je Garmin Connect připojený, hodinky stahování " +
                            "obvykle odmítnou; pak použijte „Načíst Garmin“ nebo kabel USB-C.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    candidates.forEach { c ->
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clickable {
                                    bondedDialog = null
                                    scope.launch {
                                        withContext(Dispatchers.IO) { sl.garminDirect.rememberBonded(c.address, c.name) }
                                        notice = "Vybráno: ${c.name} (spolu s Garmin Connect)."
                                        refresh++
                                        syncNow()
                                    }
                                }
                                .padding(vertical = 8.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(c.name, fontWeight = if (c.looksLikeGarmin) FontWeight.Bold else FontWeight.Normal)
                                Text(c.address, style = MaterialTheme.typography.labelSmall, color = Color(0xFF94A3B8))
                            }
                            if (c.looksLikeGarmin) {
                                Text("Garmin", style = MaterialTheme.typography.labelSmall, color = Color(0xFF10B981))
                            }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { bondedDialog = null }) { Text("Zavřít") } },
        )
    }

    val s = status ?: return
    SourceCard(title = GarminDirectTexts.TITLE, active = s.address != null) {
        Text(GarminDirectTexts.INTRO, style = MaterialTheme.typography.bodySmall, color = Color(0xFFCBD5E1))
        Text(GarminDirectTexts.WARNING, style = MaterialTheme.typography.bodySmall, color = Color(0xFFFBBF24))
        if (s.address == null) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = {
                    if (BlePermissions.granted(ctx)) startPairing() else { pendingAction = "pair"; permission.launch(BlePermissions.runtime) }
                }) { Text("Spárovat samostatně (bez Garmin Connect)") }
                OutlinedButton(onClick = {
                    if (BlePermissions.granted(ctx)) openBondedPicker() else { pendingAction = "bonded"; permission.launch(BlePermissions.runtime) }
                }) { Text("Zkusit vedle Garmin Connect (často nejde)") }
            }
        } else {
            Text("Hodinky: ${s.name ?: s.address}", style = MaterialTheme.typography.bodySmall, color = Color.White)
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(Modifier.weight(1f).padding(end = 8.dp)) {
                    Text("Spolu s Garmin Connect", style = MaterialTheme.typography.bodySmall, color = Color(0xFFCBD5E1))
                    Text(
                        if (s.coexistenceMode) GarminDirectTexts.COEXIST_ON else "Jen Pulse4, bez Garmin Connect",
                        style = MaterialTheme.typography.labelSmall,
                        color = Color(0xFF94A3B8),
                    )
                }
                Switch(
                    checked = s.coexistenceMode,
                    enabled = !running,
                    onCheckedChange = { on ->
                        scope.launch {
                            withContext(Dispatchers.IO) { sl.garminDirect.coexistenceMode = on }
                            refresh++
                        }
                    },
                )
            }
            s.lastSyncMs?.let { Text("Naposledy synchronizováno: ${activeFmt.time(it)}", style = MaterialTheme.typography.bodySmall, color = Color(0xFF94A3B8)) }
            s.lastResult?.takeIf { it.isNotBlank() }?.let { r ->
                val text = s.lastAttemptMs?.let { "Poslední pokus ${activeFmt.time(it)}: $r" } ?: r
                Text(text, style = MaterialTheme.typography.bodySmall, color = Color(0xFF94A3B8)) }
            if (!s.permissionGranted) {
                OutlinedButton(onClick = { permission.launch(BlePermissions.runtime) }) { Text("Povolit „Zařízení v okolí“") }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { syncNow() }, enabled = !running && s.permissionGranted) { Text(if (running) "Synchronizuji…" else "Synchronizovat") }
                OutlinedButton(onClick = {
                    scope.launch {
                        val addr = s.address
                        withContext(Dispatchers.IO) { sl.garminDirect.forget() }
                        if (!s.coexistenceMode) CompanionPairing.disassociate(ctx, addr)
                        notice = "Hodinky odebrány z Pulse4. Data zůstávají."
                        refresh++
                    }
                }, enabled = !running) { Text("Zapomenout") }
            }
        }
        Text(GarminDirectTexts.DIAGNOSTICS_HINT, style = MaterialTheme.typography.bodySmall, color = Color(0xFF94A3B8))
        // Výsledek synchronizace už ukazuje „poslední výsledek“ výše; stejný text dvakrát neopakovat.
        notice?.takeIf { it != s.lastResult }?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = Color.White) }
    }
}

@Composable
internal fun GarminUsbMtpCard(sl: ServiceLocator) {
    val scope = rememberCoroutineScope()
    var refresh by remember { mutableIntStateOf(0) }
    var notice by remember { mutableStateOf<String?>(null) }
    var allHistory by remember { mutableStateOf(false) }
    val running by sl.garminUsb.running.collectAsState()
    val usbEvents by app.pulse4.android.di.GarminUsbMtpService.usbEvents.collectAsState()
    val status by io(Triple(refresh, running, usbEvents)) { sl.garminUsb.status() }
    val s = status ?: return

    SourceCard(title = "Garmin přes USB-C kabel", active = s.connectedName != null) {
        Text(
            "Připojte hodinky (Fenix 7, Forerunner 955, Venu 2S…) USB-C kabelem přímo k telefonu. " +
                "Pulse4 načte nové záznamy (aktivity, spánek, HRV, tep, stres, Body Battery, kroky) " +
                "bez odpárování Garmin Connect a bez internetu.",
            style = MaterialTheme.typography.bodySmall,
            color = Color(0xFFCBD5E1),
        )
        Text(
            if (s.connectedName != null) {
                "Připojeno: ${s.connectedName}" + if (s.hasPermission) " (USB povoleno)" else " (čeká na povolení USB)"
            } else {
                "Hodinky nejsou připojené přes USB-C."
            },
            style = MaterialTheme.typography.bodySmall,
            color = if (s.connectedName != null) Color(0xFF10B981) else Color(0xFF94A3B8),
        )
        s.lastSyncMs?.let {
            Text("Naposledy načteno: ${activeFmt.time(it)}", style = MaterialTheme.typography.bodySmall, color = Color(0xFF94A3B8))
        }
        s.lastResult?.takeIf { it.isNotBlank() }?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, color = Color(0xFF94A3B8))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(selected = !allHistory, onClick = { allHistory = false }, label = { Text("Posledních 30 dní") })
            FilterChip(selected = allHistory, onClick = { allHistory = true }, label = { Text("Celá paměť") })
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = {
                    scope.launch {
                        notice = "Načítám záznamy z hodinek přes USB-C…"
                        notice = sl.garminUsb.sync(lastDaysOnly = if (allHistory) null else 30)
                        refresh++
                    }
                },
                enabled = !running && s.connectedName != null,
            ) { Text(if (running) "Načítám…" else "Načíst z hodinek") }
            OutlinedButton(onClick = { refresh++ }, enabled = !running) { Text("Obnovit") }
        }
        notice?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = Color.White) }
    }
}

@Composable
private fun SourceCard(title: String, active: Boolean, content: @Composable () -> Unit) {
    val accent = if (active) Color(0xFF10B981) else Color(0xFF38BDF8)
    Card(
        shape = RoundedCornerShape(22.dp),
        border = BorderStroke(1.dp, accent.copy(alpha = 0.38f)),
        colors = CardDefaults.cardColors(containerColor = Color(0xFF0A101B)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.ExtraBold, color = Color.White)
            content()
        }
    }
}
