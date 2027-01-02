package app.pulse4.android.ui

import android.app.Activity
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Bluetooth
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import app.pulse4.android.R
import app.pulse4.android.ble.BlePermissions
import app.pulse4.android.ble.HeartRateDevicePicker
import app.pulse4.android.ble.HeartRateScanner
import app.pulse4.android.ble.HrConnectionState
import app.pulse4.android.ble.HrDeviceSearch
import app.pulse4.android.ble.HrSearchState
import app.pulse4.android.ble.PickedHrDevice
import app.pulse4.android.di.ServiceLocator
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.domain.tr

private val Muted = Color(0xFF94A3B8)
private val Accent = Color(0xFF38BDF8)
private val Bad = Color(0xFFEF4444)

/**
 * Pás nebo hodinky vybrané pro měření tepu a vše, co výběr potřebuje: hledání, oprávnění, zapnutí Bluetooth a rady.
 * Jedna volba platí pro všechna měření.
 */
internal class HrDeviceChoice(
    val device: PickedHrDevice?,
    val anyDevice: Boolean,
    val message: String?,
    /** Výběr se zavřel bez zařízení: co zkusit. */
    val tips: List<String>,
    val onAnyDevice: (Boolean) -> Unit,
    val pick: () -> Unit,
    val forget: () -> Unit,
    /** Spustí měření s vybraným zařízením, až bude mít aplikace oprávnění a zapnutý Bluetooth. */
    val start: (action: (PickedHrDevice) -> Unit) -> Unit,
)

@Composable
internal fun rememberHrDeviceChoice(sl: ServiceLocator, bluetoothOn: () -> Boolean): HrDeviceChoice {
    val ctx = LocalContext.current
    var device by remember {
        mutableStateOf(sl.settings.hrDeviceAddress?.let { PickedHrDevice(it, sl.settings.hrDeviceName, null, sl.settings.hrDeviceAssociationId) })
    }
    var anyDevice by rememberSaveable { mutableStateOf(false) }
    var message by rememberSaveable { mutableStateOf<String?>(null) }
    var showPicker by rememberSaveable { mutableStateOf(false) }
    // Systémový dialog se zavřel bez výběru (typicky prázdný seznam): ukázat rady, co zkusit.
    var showTips by rememberSaveable { mutableStateOf(false) }
    fun keepDevice(picked: PickedHrDevice) {
        val old = device
        if (old != null && old.address != picked.address) HeartRateDevicePicker.forget(ctx, old.address, old.associationId)
        device = picked
        sl.settings.hrDeviceAddress = picked.address
        sl.settings.hrDeviceName = picked.name
        sl.settings.hrDeviceAssociationId = picked.associationId
        message = null
        showTips = false
    }
    val chooser = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { res ->
        val picked = if (res.resultCode == Activity.RESULT_OK) HeartRateDevicePicker.parseResult(res.data) else null
        if (picked != null) keepDevice(picked) else showTips = true
    }
    fun systemPicker() = HeartRateDevicePicker.request(
        context = ctx,
        anyDevice = anyDevice,
        executor = ContextCompat.getMainExecutor(ctx),
        onChooser = { sender -> chooser.launch(IntentSenderRequest.Builder(sender).build()) },
        onError = { message = it },
    )
    val gate = rememberBluetoothGate { message = it }
    // Android 12+: vlastní hledání (vidí i hodinky připojené přes Garmin Connect a radí, když nic nenajde).
    fun openPicker() {
        message = null
        val own = HeartRateScanner.isAvailable()
        gate.ready(if (own) HeartRateScanner.permissions else BlePermissions.runtime) { if (own) showPicker = true else systemPicker() }
    }
    if (showPicker) {
        HrDevicePickerDialog(
            anyDevice = anyDevice,
            onAnyDeviceChange = { anyDevice = it },
            onPicked = { showPicker = false; keepDevice(it) },
            onSystemPicker = { showPicker = false; systemPicker() },
            onDismiss = { showPicker = false },
        )
    }
    return HrDeviceChoice(
        device = device,
        anyDevice = anyDevice,
        message = message,
        tips = if (showTips && device == null) HrDeviceSearch.tips(HrSearchState(bluetoothOn(), true, anyDevice, 0, Build.VERSION.SDK_INT)) else emptyList(),
        onAnyDevice = { anyDevice = it },
        pick = ::openPicker,
        forget = {
            device?.let { HeartRateDevicePicker.forget(ctx, it.address, it.associationId) }
            device = null
            sl.settings.hrDeviceAddress = null
            sl.settings.hrDeviceName = null
            sl.settings.hrDeviceAssociationId = null
        },
        start = { action ->
            device?.let { d ->
                message = null
                gate.ready { action(d) }
            }
        },
    )
}

/** Karta se zařízením, chybou a radami. [beatTimes]: měření potřebuje časy mezi údery, samotný tep mu nestačí. */
@Suppress("FunctionNaming") // Composable funkce se píší s velkým písmenem
@Composable
internal fun HrDevicePanel(choice: HrDeviceChoice, connection: HrConnectionState, enabled: Boolean, beatTimes: Boolean = true) {
    val ctx = LocalContext.current
    DeviceCard(choice, connection, enabled, beatTimes)
    choice.message?.let { Text(it, color = Bad, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 8.dp)) }
    if (choice.tips.isEmpty()) return
    MeasurePanel(CardArt.Watch) {
        Text(tr("Zařízení se nenašlo? Zkuste:", "Device not found? Try:"), fontWeight = FontWeight.Bold, color = Color.White)
        choice.tips.forEach { Text("• $it", style = MaterialTheme.typography.bodySmall, color = Muted, modifier = Modifier.padding(top = 4.dp)) }
        if (!HeartRateScanner.isAvailable()) OutlinedButton(onClick = {
            runCatchingCancellable { ctx.startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)) }
        }) { Text(tr("Otevřít nastavení polohy", "Open location settings")) }
    }
}

@Suppress("FunctionNaming") // Composable funkce se píší s velkým písmenem
@Composable
private fun DeviceCard(choice: HrDeviceChoice, connection: HrConnectionState, enabled: Boolean, beatTimes: Boolean) = MeasurePanel(CardArt.Watch) {
    val device = choice.device
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(Icons.Outlined.Bluetooth, contentDescription = null, tint = Accent, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(8.dp))
        Column(Modifier.weight(1f)) {
            Text(device?.name ?: device?.address ?: tr("Žádné zařízení", "No device"), fontWeight = FontWeight.Bold, color = Color.White)
            Text(connectionLabel(connection, device != null), style = MaterialTheme.typography.bodySmall, color = Muted)
        }
    }
    Spacer(Modifier.height(10.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = choice.pick, enabled = enabled) { Text(if (device == null) tr("Vybrat zařízení", "Choose device") else tr("Změnit", "Change")) }
        if (device != null) OutlinedButton(onClick = choice.forget, enabled = enabled) { Text(tr("Zapomenout", "Forget")) }
    }
    if (device != null) ButtonNote(stringResource(R.string.note_hrv_forget))
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 4.dp)) {
        FilterChip(
            selected = choice.anyDevice,
            onClick = { choice.onAnyDevice(!choice.anyDevice) },
            enabled = enabled,
            label = { Text(tr("Hledat všechna BLE zařízení", "Search all BLE devices")) },
        )
    }
    ButtonNote(stringResource(R.string.note_hrv_all_devices))
    Text(
        tr(
            "Nejpřesnější je hrudní pás. Hodinky Garmin spárované s telefonem aplikace zkusí číst přímo. U ostatních zapněte vysílání tepu" + (if (beatTimes) "; " else ". "),
            "A chest strap is the most accurate. The app tries to read a Garmin watch paired with the phone directly. On others, turn on heart rate broadcasting" + (if (beatTimes) "; " else ". "),
        ) +
            (if (beatTimes) tr(
                "některé modely posílají jen tep bez RR intervalů a HRV z nich spočítat nejde. ",
                "some models send only heart rate without RR intervals, and HRV cannot be calculated from them. ",
            ) else "") +
            tr("Hodinky už spárované s telefonem najdete v seznamu jako připojené k telefonu.", "A watch already paired with the phone is listed as connected to the phone."),
        modifier = Modifier.padding(top = 8.dp),
        style = MaterialTheme.typography.bodySmall,
        color = Muted,
    )
}

internal fun connectionLabel(c: HrConnectionState, hasDevice: Boolean): String = when (c) {
    HrConnectionState.Idle -> if (hasDevice) tr("Připraveno", "Ready") else tr("Vyberte pás nebo hodinky se službou Heart Rate", "Choose a strap or watch with the Heart Rate service")
    HrConnectionState.WaitingForWatch -> tr("Čekám, až se dočtou data z hodinek…", "Waiting for the watch data to finish loading…")
    HrConnectionState.Connecting -> tr("Připojování…", "Connecting…")
    HrConnectionState.DiscoveringServices -> tr("Zjišťování služeb…", "Finding services…")
    is HrConnectionState.Connected -> tr("Připojeno", "Connected") + (c.batteryPercent?.let { tr(" · baterie $it %", " · battery $it %") } ?: "")
    is HrConnectionState.Disconnected -> c.reason ?: tr("Odpojeno", "Disconnected")
    is HrConnectionState.Failed -> c.reason
}
