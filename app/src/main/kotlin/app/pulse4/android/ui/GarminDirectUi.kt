package app.pulse4.android.ui

import app.pulse4.domain.runCatchingCancellable
import android.annotation.SuppressLint
import android.app.Activity
import android.bluetooth.BluetoothDevice
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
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
import app.pulse4.android.di.ServiceLocator
import app.pulse4.garmin.ble.GarminGatt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Texty karet (čisté konstanty kvůli testům a lokalizaci). */
internal object GarminDirectTexts {
    const val TITLE = "Garmin přímo z hodinek (experimentální)"
    const val INTRO = "Pulse4 čte data přímo z hodinek přes Bluetooth, bez Garmin Connect a bez cloudu: tep, kroky, stres, " +
        "dech, SpO2, spánek, HRV a aktivity (FIT soubory z hodinek)."
    const val WARNING = "Hodinky udrží jen jedno spojení s telefonem. Před spárováním je odeberte z aplikace Garmin Connect " +
        "(Zařízení → Odebrat) a v nastavení Bluetooth telefonu. Garmin Connect pak nedostává data a hodinky nedostanou " +
        "aktualizace firmwaru ani satelitní data pro rychlejší GPS. Protokol není oficiálně popsaný a pro váš model zatím " +
        "nebyl ověřen: pokud synchronizace selže, zapněte záznam provozu a pošlete ho vývojáři."
    const val RECORD = "Zaznamenávat provoz (diagnostika). Záznam obsahuje vaše zdravotní data a zůstává jen v telefonu, dokud ho sami neuložíte."
}

@SuppressLint("MissingPermission") // jméno zařízení se čte jen po udělení BLUETOOTH_CONNECT (BlePermissions.granted)
private fun BluetoothDevice.labelOrNull(ctx: android.content.Context): String? = if (BlePermissions.granted(ctx)) runCatchingCancellable { name }.getOrNull() else null

/** Karta v Nastavení → Zdroje dat: spárování, ruční synchronizace, záznam provozu a uložení posledního záznamu. */
@Composable
internal fun GarminDirectCard(sl: ServiceLocator) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var refresh by remember { mutableIntStateOf(0) }
    var notice by remember { mutableStateOf<String?>(null) }
    val running by sl.garminDirect.running.collectAsState()
    val status by io(refresh to running) { sl.garminDirect.status() }

    fun syncNow() {
        scope.launch {
            notice = "Připojuji se k hodinkám…"
            notice = sl.garminDirect.sync()
            refresh++
        }
    }

    val chooser = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { res ->
        val device = if (res.resultCode == Activity.RESULT_OK) CompanionPairing.deviceFrom(res.data) else null
        if (device == null) {
            notice = "Párování zrušeno."
        } else {
            scope.launch {
                withContext(Dispatchers.IO) { sl.garminDirect.remember(device.address, device.labelOrNull(ctx)) }
                notice = "Hodinky spárovány. Na hodinkách potvrďte párovací kód, pokud se zobrazí."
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
        if (granted.values.all { it }) startPairing() else notice = "Bez oprávnění „Zařízení v okolí“ se k hodinkám nelze připojit."
        refresh++
    }

    val saveLog = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri != null) scope.launch {
            notice = withContext(Dispatchers.IO) {
                val f = sl.garminDirect.latestLog() ?: return@withContext "Žádný záznam zatím není."
                ctx.contentResolver.openOutputStream(uri)?.use { out -> f.inputStream().use { it.copyTo(out) } }
                "Záznam uložen (${f.length() / 1024} kB)."
            }
        }
    }

    val s = status ?: return
    SourceCard(title = GarminDirectTexts.TITLE, active = s.address != null) {
        Text(GarminDirectTexts.INTRO, style = MaterialTheme.typography.bodySmall, color = Color(0xFFCBD5E1))
        Text(GarminDirectTexts.WARNING, style = MaterialTheme.typography.bodySmall, color = Color(0xFFFBBF24))
        if (s.address == null) {
            Button(onClick = {
                if (BlePermissions.granted(ctx)) startPairing() else permission.launch(BlePermissions.runtime)
            }) { Text("Spárovat hodinky") }
        } else {
            Text("Hodinky: ${s.name ?: s.address}", style = MaterialTheme.typography.bodySmall, color = Color.White)
            s.lastSyncMs?.let { Text("Naposledy synchronizováno: ${activeFmt.time(it)}", style = MaterialTheme.typography.bodySmall, color = Color(0xFF94A3B8)) }
            s.lastResult?.takeIf { it.isNotBlank() }?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = Color(0xFF94A3B8)) }
            if (!s.permissionGranted) {
                OutlinedButton(onClick = { permission.launch(BlePermissions.runtime) }) { Text("Povolit „Zařízení v okolí“") }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { syncNow() }, enabled = !running && s.permissionGranted) { Text(if (running) "Synchronizuji…" else "Synchronizovat") }
                OutlinedButton(onClick = {
                    scope.launch {
                        val addr = s.address
                        withContext(Dispatchers.IO) { sl.garminDirect.forget() }
                        CompanionPairing.disassociate(ctx, addr)
                        notice = "Hodinky zapomenuty. Data zůstávají v Pulse4."
                        refresh++
                    }
                }, enabled = !running) { Text("Zapomenout") }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(GarminDirectTexts.RECORD, style = MaterialTheme.typography.bodySmall, color = Color(0xFF94A3B8), modifier = Modifier.weight(1f))
            Switch(checked = s.recordTraffic, onCheckedChange = { on ->
                scope.launch {
                    withContext(Dispatchers.IO) { sl.garminDirect.recordTraffic = on }
                    refresh++
                }
            })
        }
        if (s.recordTraffic) {
            OutlinedButton(onClick = { saveLog.launch("pulse4-garmin.gfdilog") }) { Text("Uložit poslední záznam") }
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
