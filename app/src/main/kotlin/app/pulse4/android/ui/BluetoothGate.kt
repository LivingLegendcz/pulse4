package app.pulse4.android.ui

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import app.pulse4.android.R
import app.pulse4.android.ble.BlePermissions
import app.pulse4.android.ble.NearbyBluetooth
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.domain.tr

internal object BluetoothGateTexts {
    val OFF get() = tr("Bluetooth zůstal vypnutý, bez něj to nejde.", "Bluetooth stayed off, it does not work without it.")
    val DENIED get() = tr("Bez oprávnění „Zařízení v okolí“ se k hodinkám ani pásu nelze připojit.", "Connecting to a watch or strap is not possible without the “Nearby devices” permission.")
}

/**
 * Připraví Bluetooth rovnou z místa, kde ho je potřeba, a pak teprve spustí akci: vyžádá oprávnění, při trvalém
 * zákazu dovede do nastavení aplikace a vypnutý Bluetooth nabídne zapnout. Co už je v pořádku, na to se neptá.
 */
internal class BluetoothGate(private val run: (Array<String>, () -> Unit) -> Unit) {
    fun ready(permissions: Array<String> = BlePermissions.runtime, action: () -> Unit) = run(permissions, action)
}

@SuppressLint("MissingPermission") // zapnutí Bluetooth se nabídne až po udělení oprávnění
@Composable
internal fun rememberBluetoothGate(onMessage: (String) -> Unit): BluetoothGate {
    val ctx = LocalContext.current
    val message by rememberUpdatedState(onMessage)
    var needed by remember { mutableStateOf(emptyArray<String>()) }
    var pending by remember { mutableStateOf<(() -> Unit)?>(null) }
    var blocked by remember { mutableStateOf(false) }

    fun granted() = needed.all { ctx.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
    fun finish(problem: String? = null) {
        val action = pending
        pending = null
        if (problem == null) action?.invoke() else message(problem)
    }
    val turnOn = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        finish(BluetoothGateTexts.OFF.takeUnless { NearbyBluetooth.isEnabled(ctx) })
    }
    fun radio() {
        if (NearbyBluetooth.isEnabled(ctx)) return finish()
        runCatchingCancellable { turnOn.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)) }.onFailure { finish(BluetoothGateTexts.OFF) }
    }
    val settings = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (granted()) radio() else finish(BluetoothGateTexts.DENIED)
    }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        when {
            granted() -> radio()
            // Android se znovu nezeptá: zbývá jen nastavení aplikace.
            needed.none { ctx.findActivity()?.shouldShowRequestPermissionRationale(it) == true } -> blocked = true
            else -> finish(BluetoothGateTexts.DENIED)
        }
    }
    if (blocked) AlertDialog(
        onDismissRequest = { blocked = false; finish(BluetoothGateTexts.DENIED) },
        title = { Text(tr("Povolte „Zařízení v okolí“", "Allow “Nearby devices”")) },
        text = { DialogText(stringResource(R.string.nearby_permission_settings)) },
        confirmButton = {
            Button(onClick = { blocked = false; settings.launch(appSettingsIntent(ctx)) }) { Text(stringResource(R.string.nearby_open_settings)) }
        },
        dismissButton = { TextButton(onClick = { blocked = false; finish(BluetoothGateTexts.DENIED) }) { Text(tr("Zrušit", "Cancel")) } },
    )
    return BluetoothGate { permissions, action ->
        needed = permissions
        pending = action
        if (granted()) radio() else ask.launch(permissions)
    }
}

/** Stránka aplikace v nastavení telefonu; [packageName] může být i cizí aplikace, které má uživatel něco odebrat. */
internal fun appSettingsIntent(ctx: Context, packageName: String = ctx.packageName) =
    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))
