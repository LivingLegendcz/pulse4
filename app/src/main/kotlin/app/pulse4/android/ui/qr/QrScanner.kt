package app.pulse4.android.ui.qr

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import android.util.Size
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.Camera
import androidx.camera.core.CameraInfoUnavailableException
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.core.TorchState
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.FlashlightOff
import androidx.compose.material.icons.outlined.FlashlightOn
import androidx.compose.material.icons.outlined.QrCodeScanner
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Observer
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.pulse4.android.R
import app.pulse4.ui.QrFrameDecoder
import app.pulse4.ui.QrScanSession
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors

/*
 * Jediná čtečka QR kódů aplikace (párování kontaktů, konfigurace uzlu Reticulum), stejná pro dospělé i nezletilé.
 * Obraz z kamery bere CameraX a kód z něj čte ZXing přímo v telefonu: snímky se neukládají ani neodesílají,
 * nepoužívají se Google Play služby, ML Kit ani síť. Kamera patří k životnímu cyklu obrazovky (při odchodu
 * aplikace do pozadí se zavře) a uvolní se, jakmile se čtečka zavře.
 */

/** Proč kamera není k dispozici: uživatel přístup odmítl, nebo ho v systému vypnul natrvalo. */
private enum class CameraDenial { DENIED, BLOCKED }

/**
 * Tlačítko „Naskenovat QR kód kamerou“ s vyžádáním oprávnění, krátkým vysvětlením a náhradou při odmítnutí
 * (kód jde vždy vložit i jako text; pole pro vložení má volající pod tlačítkem).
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
    var scanning by rememberSaveable { mutableStateOf(false) }
    var askAgain by remember { mutableStateOf(false) }
    var denial by remember { mutableStateOf<CameraDenial?>(null) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            denial = null
            scanning = true
        } else {
            // Po odmítnutí systém dál nabízí dialog jen tehdy, když doporučuje vysvětlení; jinak je kamera vypnutá natrvalo.
            denial = if (ctx.shouldExplainCamera()) CameraDenial.DENIED else CameraDenial.BLOCKED
        }
    }

    Column(modifier) {
        Button(
            enabled = enabled,
            onClick = {
                when {
                    ctx.hasCameraPermission() -> {
                        denial = null
                        scanning = true
                    }
                    ctx.shouldExplainCamera() -> askAgain = true
                    else -> launcher.launch(Manifest.permission.CAMERA)
                }
            },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Icon(Icons.Outlined.QrCodeScanner, contentDescription = null, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(6.dp))
            Text(stringResource(R.string.ui_naskenovat_qr_kod_kamerou), fontWeight = FontWeight.Bold)
        }
        Text(
            stringResource(R.string.pairing_scan_rationale),
            style = MaterialTheme.typography.labelSmall,
            color = LocalContentColor.current.copy(alpha = MUTED_ALPHA),
            modifier = Modifier.padding(top = 2.dp),
        )
        denial?.let { d ->
            Text(
                stringResource(if (d == CameraDenial.BLOCKED) R.string.pairing_scan_permission_blocked else R.string.pairing_scan_permission_denied),
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(top = 4.dp),
            )
            if (d == CameraDenial.BLOCKED) {
                TextButton(onClick = { ctx.openAppSettings() }) {
                    Text(stringResource(R.string.pairing_scan_open_settings))
                }
            }
        }
    }

    if (askAgain) {
        AlertDialog(
            onDismissRequest = { askAgain = false },
            title = { Text(stringResource(R.string.pairing_scan_permission_title)) },
            text = { Text(stringResource(R.string.pairing_scan_permission_body)) },
            confirmButton = {
                TextButton(onClick = {
                    askAgain = false
                    launcher.launch(Manifest.permission.CAMERA)
                }) { Text(stringResource(R.string.pairing_scan_permission_allow)) }
            },
            dismissButton = {
                TextButton(onClick = {
                    askAgain = false
                    denial = CameraDenial.DENIED
                }) { Text(stringResource(R.string.ui_zavrit_2)) }
            },
        )
    }

    if (scanning) {
        QrCameraDialog(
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

/** Celoobrazovková čtečka: náhled kamery, rámeček, světlo, zavření. Kamera běží jen po dobu zobrazení. */
@Composable
private fun QrCameraDialog(
    accepts: (String) -> Boolean,
    rejectedHint: String,
    onResult: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val ctx = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val currentAccepts by rememberUpdatedState(accepts)
    val currentOnResult by rememberUpdatedState(onResult)
    var failed by remember { mutableStateOf(false) }
    var rejected by remember { mutableStateOf(false) }
    var camera by remember { mutableStateOf<Camera?>(null) }
    var torchOn by remember { mutableStateOf(false) }
    val previewView = remember {
        PreviewView(ctx).apply {
            // TextureView: náhled se v okně dialogu správně skládá s rámečkem a tlačítky nad ním.
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
            scaleType = PreviewView.ScaleType.FILL_CENTER
        }
    }

    DisposableEffect(lifecycleOwner, previewView) {
        val session = QrScanSession { currentAccepts(it) }
        val mainExecutor = ContextCompat.getMainExecutor(ctx)
        val analysisExecutor = Executors.newSingleThreadExecutor()
        val providerFuture = ProcessCameraProvider.getInstance(ctx)
        val preview = Preview.Builder().build()
        val analysis = ImageAnalysis.Builder()
            .setResolutionSelector(analysisResolution())
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .build()
        val torchObserver = Observer<Int> { torchOn = it == TorchState.ON }
        var provider: ProcessCameraProvider? = null
        var bound: Camera? = null
        var disposed = false

        fun onDecoded(text: String) {
            if (disposed) return
            when (val step = session.onDecoded(text)) {
                is QrScanSession.Step.Accepted -> {
                    analysis.clearAnalyzer()
                    currentOnResult(step.text)
                }
                is QrScanSession.Step.Rejected -> rejected = true
                QrScanSession.Step.Nothing -> Unit
            }
        }

        providerFuture.addListener({
            if (disposed) return@addListener
            val p = try {
                providerFuture.get()
            } catch (_: ExecutionException) {
                null
            } catch (_: InterruptedException) {
                null
            }
            val selector = p?.let(::pickCamera)
            if (p == null || selector == null) {
                failed = true
                return@addListener
            }
            provider = p
            preview.setSurfaceProvider(previewView.surfaceProvider)
            // Dekodér patří jedinému vláknu analýzy; snímek se po přečtení hned zavře, nic se z něj neuchovává.
            val decoder = QrFrameDecoder()
            analysis.setAnalyzer(analysisExecutor) { image ->
                image.use {
                    val luma = it.planes[0]
                    val text = decoder.decode(luma.buffer, it.width, it.height, luma.rowStride, luma.pixelStride)
                    if (text != null) mainExecutor.execute { onDecoded(text) }
                }
            }
            try {
                val c = p.bindToLifecycle(lifecycleOwner, selector, preview, analysis)
                bound = c
                camera = c
                c.cameraInfo.torchState.observe(lifecycleOwner, torchObserver)
            } catch (_: IllegalStateException) {
                failed = true
            } catch (_: IllegalArgumentException) {
                failed = true
            }
        }, mainExecutor)

        onDispose {
            disposed = true
            analysis.clearAnalyzer()
            bound?.cameraInfo?.torchState?.removeObserver(torchObserver)
            provider?.unbind(preview, analysis)
            analysisExecutor.shutdown()
            camera = null
        }
    }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            if (!failed) AndroidView(factory = { previewView }, modifier = Modifier.fillMaxSize())
            Box(
                Modifier
                    .align(Alignment.Center)
                    .size(VIEWFINDER_SIZE.dp)
                    .border(3.dp, ScannerAccent, RoundedCornerShape(20.dp)),
            )
            Row(
                Modifier.align(Alignment.TopCenter).fillMaxWidth().padding(8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = onDismiss) {
                    Icon(Icons.Outlined.Close, contentDescription = stringResource(R.string.pairing_scan_close), tint = Color.White)
                }
                val c = camera
                if (c != null && c.cameraInfo.hasFlashUnit()) {
                    IconButton(onClick = { c.cameraControl.enableTorch(!torchOn) }) {
                        Icon(
                            if (torchOn) Icons.Outlined.FlashlightOff else Icons.Outlined.FlashlightOn,
                            contentDescription = stringResource(if (torchOn) R.string.pairing_scan_torch_off else R.string.pairing_scan_torch_on),
                            tint = Color.White,
                        )
                    }
                }
            }
            Column(
                Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .background(Color.Black.copy(alpha = OVERLAY_ALPHA))
                    .padding(16.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                val main = when {
                    failed -> stringResource(R.string.pairing_scan_no_camera)
                    rejected -> rejectedHint
                    else -> stringResource(R.string.pairing_scan_hint)
                }
                Text(main, color = Color.White, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
                Text(
                    stringResource(R.string.pairing_scan_rationale),
                    color = Color.White.copy(alpha = MUTED_ALPHA),
                    style = MaterialTheme.typography.labelSmall,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
        }
    }
}

/** Zadní kamera, jinak přední (tablety); `null`, když telefon kameru nemá nebo ji nelze použít. */
private fun pickCamera(provider: ProcessCameraProvider): CameraSelector? =
    listOf(CameraSelector.DEFAULT_BACK_CAMERA, CameraSelector.DEFAULT_FRONT_CAMERA).firstOrNull { selector ->
        try {
            provider.hasCamera(selector)
        } catch (_: CameraInfoUnavailableException) {
            false
        }
    }

/** Kolem 720p: QR na displeji druhého telefonu se přečte spolehlivě a analýza nevytěžuje procesor. */
private fun analysisResolution(): ResolutionSelector =
    ResolutionSelector.Builder()
        .setResolutionStrategy(
            ResolutionStrategy(Size(ANALYSIS_WIDTH, ANALYSIS_HEIGHT), ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER),
        )
        .build()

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

private const val ANALYSIS_WIDTH = 1280
private const val ANALYSIS_HEIGHT = 720
private const val VIEWFINDER_SIZE = 250
private const val MUTED_ALPHA = 0.75f
private const val OVERLAY_ALPHA = 0.6f
private val ScannerAccent = Color(0xFF2DD4BF)
