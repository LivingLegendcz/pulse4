package app.pulse4.android.ui.qr

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.SystemClock
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.QrCodeScanner
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import app.pulse4.android.ui.DialogText
import app.pulse4.android.ui.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import app.pulse4.android.R
import app.pulse4.ui.CameraDenial
import app.pulse4.ui.CameraPermissionFlow

/*
 * Jediná čtečka QR kódů aplikace (párování kontaktů, konfigurace uzlu Reticulum), stejná pro dospělé i nezletilé.
 * Obraz z kamery bere CameraX a kód z něj čte ZXing přímo v telefonu: snímky se neukládají ani neodesílají,
 * nepoužívají se Google Play služby, ML Kit ani síť. Kamera běží jen při otevřené čtečce a obrazovce v popředí
 * (QrCameraSession); tento soubor má tlačítko a žádost o oprávnění, QrCameraDialog okno čtečky.
 */

/**
 * Tlačítko „Naskenovat QR kód kamerou“ s vyžádáním oprávnění, krátkým vysvětlením a náhradou při odmítnutí
 * (kód jde vždy vložit i jako text; pole pro vložení má volající pod tlačítkem). V zařízení bez kamery se místo
 * tlačítka ukáže jen odkaz na vložení textu a o oprávnění se nežádá.
 *
 * @param accepts který přečtený text je ten očekávaný (např. platný párovací kód); jiný kód čtečku nezavře
 * @param rejectedHint nápověda ve čtečce, když kamera vidí jiný QR kód, než volající čeká
 * @param onScanned přijatý text; čtečka se v tu chvíli zavře a kameru uvolní
 */
@Composable
fun QrScanButton(
    accepts: (String) -> Boolean,
    rejectedHint: String,
    onScanned: (String) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val ctx = LocalContext.current
    if (!remember(ctx) { ctx.hasAnyCamera() }) {
        Text(stringResource(R.string.pairing_scan_no_camera_hardware), style = MaterialTheme.typography.bodySmall, modifier = modifier)
        return
    }
    var scanning by rememberSaveable { mutableStateOf(false) }
    var denial by rememberSaveable { mutableStateOf<CameraDenial?>(null) }
    val requestCamera = rememberCameraRequest(
        onGranted = {
            denial = null
            scanning = true
        },
        onRefused = { denial = it },
    )
    // Po návratu z nastavení systému s povolenou kamerou zpráva o odmítnutí už neplatí.
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { if (denial != null && ctx.hasCameraPermission()) denial = null }

    Column(modifier) {
        Button(enabled = enabled, onClick = requestCamera, modifier = Modifier.fillMaxWidth()) {
            Icon(Icons.Outlined.QrCodeScanner, contentDescription = null, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(6.dp))
            Text(stringResource(R.string.ui_naskenovat_qr_kod_kamerou), fontWeight = FontWeight.Bold)
        }
        Text(
            stringResource(R.string.pairing_scan_rationale),
            style = MaterialTheme.typography.labelSmall,
            color = LocalContentColor.current.copy(alpha = SCANNER_MUTED_ALPHA),
            modifier = Modifier.padding(top = 2.dp),
        )
        denial?.let { CameraDenialNote(it) }
    }

    when {
        !scanning -> Unit
        // Stav obnovený po ukončení procesu, mezitím bez oprávnění: čtečka bez kamery by byla jen černé okno.
        !ctx.hasCameraPermission() -> LaunchedEffect(Unit) { scanning = false }
        else -> QrCameraDialog(
            accepts = accepts,
            rejectedHint = rejectedHint,
            onResult = { text ->
                scanning = false
                onScanned(text)
            },
            onDismiss = { scanning = false },
        )
    }
}

/**
 * Žádost o kameru po klepnutí na čtečku. S oprávněním rovnou volá [onGranted]; když systém doporučuje vysvětlení,
 * ukáže ho před dotazem; odmítnutí předá jako [CameraDenial] (zeptat se znovu, nebo jen nastavení systému).
 * Stav přežije otočení obrazovky i dotaz systému, během kterého se obrazovka může vytvořit znovu.
 */
@Composable
private fun rememberCameraRequest(onGranted: () -> Unit, onRefused: (CameraDenial) -> Unit): () -> Unit {
    val ctx = LocalContext.current
    var explaining by rememberSaveable { mutableStateOf(false) }
    var askedAtMs by rememberSaveable { mutableLongStateOf(0L) }
    var rationaleBefore by rememberSaveable { mutableStateOf(false) }
    var unclearBefore by rememberSaveable { mutableStateOf(false) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            unclearBefore = false
            onGranted()
        } else {
            val rationaleAfter = ctx.shouldExplainCamera()
            val answeredInMs = SystemClock.elapsedRealtime() - askedAtMs
            onRefused(CameraPermissionFlow.afterRefusal(rationaleBefore, rationaleAfter, answeredInMs, repeated = unclearBefore))
            unclearBefore = CameraPermissionFlow.unclear(rationaleBefore, rationaleAfter)
        }
    }
    val ask = {
        rationaleBefore = ctx.shouldExplainCamera()
        askedAtMs = SystemClock.elapsedRealtime()
        launcher.launch(Manifest.permission.CAMERA)
    }
    if (explaining) {
        CameraRationaleDialog(
            onAllow = {
                explaining = false
                ask()
            },
            onClose = {
                explaining = false
                onRefused(CameraDenial.DENIED)
            },
        )
    }
    return {
        when {
            ctx.hasCameraPermission() -> onGranted()
            ctx.shouldExplainCamera() -> explaining = true
            else -> ask()
        }
    }
}

/** Proč čtečka potřebuje kameru, před opakovaným dotazem systému. */
@Composable
private fun CameraRationaleDialog(onAllow: () -> Unit, onClose: () -> Unit) {
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(stringResource(R.string.pairing_scan_permission_title)) },
        text = { DialogText(stringResource(R.string.pairing_scan_permission_body)) },
        confirmButton = { TextButton(onClick = onAllow) { Text(stringResource(R.string.pairing_scan_permission_allow)) } },
        dismissButton = { TextButton(onClick = onClose) { Text(stringResource(R.string.ui_zavrit_2)) } },
    )
}

/** Co dělat bez kamery: vložit kód jako text; po trvalém odmítnutí i odkaz do nastavení aplikace. */
@Composable
private fun CameraDenialNote(denial: CameraDenial) {
    val ctx = LocalContext.current
    val blocked = denial == CameraDenial.BLOCKED
    Text(
        stringResource(if (blocked) R.string.pairing_scan_permission_blocked else R.string.pairing_scan_permission_denied),
        style = MaterialTheme.typography.bodySmall,
        modifier = Modifier.padding(top = 4.dp),
    )
    if (blocked) {
        TextButton(onClick = { ctx.openAppSettings() }) { Text(stringResource(R.string.pairing_scan_open_settings)) }
    }
}

private fun Context.hasAnyCamera(): Boolean = packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)

private fun Context.hasCameraPermission(): Boolean =
    ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

private fun Context.shouldExplainCamera(): Boolean =
    findActivity()?.let { ActivityCompat.shouldShowRequestPermissionRationale(it, Manifest.permission.CAMERA) } == true

private fun Context.openAppSettings() {
    val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    try {
        startActivity(intent)
    } catch (_: ActivityNotFoundException) {
        // Výrobce stránku nastavení aplikace nemá; kód lze dál vložit jako text.
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
