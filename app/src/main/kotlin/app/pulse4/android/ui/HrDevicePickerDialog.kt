package app.pulse4.android.ui

import android.os.Build
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.pulse4.android.R
import app.pulse4.android.ble.HeartRateScanner
import app.pulse4.android.ble.HrCandidate
import app.pulse4.android.ble.HrDeviceSearch
import app.pulse4.android.ble.HrSearchState
import app.pulse4.android.ble.PickedHrDevice
import app.pulse4.domain.tr
import kotlinx.coroutines.delay

/** Jak dlouho hledat, než obrazovka poradí, co zkusit (pás se po nasazení ohlásí do pár sekund). */
private const val SEARCH_MS = 15_000L

/**
 * Výběr pásu nebo hodinek vlastním hledáním (Android 12+). Ukáže i zařízení připojená a spárovaná s telefonem
 * a po [SEARCH_MS] bez výsledku vypíše rady. [onSystemPicker] otevře původní systémový dialog jako zálohu.
 */
@Composable
fun HrDevicePickerDialog(
    anyDevice: Boolean,
    onAnyDeviceChange: (Boolean) -> Unit,
    onPicked: (PickedHrDevice) -> Unit,
    onSystemPicker: () -> Unit,
    onDismiss: () -> Unit,
) {
    val ctx = LocalContext.current
    val scanner = remember { HeartRateScanner(ctx) }
    val candidates by scanner.candidates.collectAsStateWithLifecycle()
    var round by remember { mutableIntStateOf(0) }
    var finished by remember { mutableStateOf(false) }
    var bluetoothOn by remember { mutableStateOf(true) }
    LaunchedEffect(anyDevice, round) {
        finished = false
        bluetoothOn = scanner.isBluetoothOn()
        val started = scanner.start(anyDevice)
        if (started) delay(SEARCH_MS)
        scanner.stop()
        finished = true
    }
    DisposableEffect(scanner) { onDispose { scanner.stop() } }

    val gate = rememberBluetoothGate { bluetoothOn = scanner.isBluetoothOn() }
    val tips = HrDeviceSearch.tips(HrSearchState(bluetoothOn, finished, anyDevice, candidates.size, Build.VERSION.SDK_INT))
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(tr("Vyberte pás nebo hodinky", "Choose a strap or watch")) },
        text = {
            Column(Modifier.heightIn(max = 440.dp).verticalScroll(rememberScrollState())) {
                if (!finished) LinearProgressIndicator(Modifier.fillMaxWidth().padding(bottom = 8.dp))
                FilterChip(selected = anyDevice, onClick = { onAnyDeviceChange(!anyDevice) }, label = { Text(tr("Hledat všechna BLE zařízení", "Search all BLE devices")) })
                ButtonNote(stringResource(R.string.note_hrv_all_devices))
                candidates.forEach { c -> CandidateRow(c) { onPicked(PickedHrDevice(c.address, c.name, scanner.deviceFor(c.address), null)) } }
                if (candidates.isEmpty() && !finished) Text(tr("Hledám…", "Searching…"), color = Color(0xFF94A3B8), modifier = Modifier.padding(top = 8.dp))
                if (tips.isNotEmpty()) {
                    Text(tr("Nic se nenašlo. Zkuste:", "Nothing found. Try:"), fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 10.dp))
                    tips.forEach { Text("• $it", style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 4.dp)) }
                }
            }
        },
        confirmButton = { TextButton(onClick = { gate.ready(HeartRateScanner.permissions) { round++ } }, enabled = finished) {
                Text(if (bluetoothOn) tr("Hledat znovu", "Search again") else tr("Zapnout Bluetooth", "Turn on Bluetooth"))
            } },
        dismissButton = {
            Row {
                TextButton(onClick = onSystemPicker) { Text(tr("Systémový výběr", "System picker")) }
                TextButton(onClick = onDismiss) { Text(tr("Zavřít", "Close")) }
            }
        },
    )
}

@Composable
private fun CandidateRow(c: HrCandidate, onClick: () -> Unit) {
    Column(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 8.dp)) {
        Text(c.name ?: c.address, fontWeight = FontWeight.SemiBold)
        Text(HrDeviceSearch.sourceLabel(c.source), style = MaterialTheme.typography.bodySmall, color = Color(0xFF94A3B8))
    }
    HorizontalDivider()
}
