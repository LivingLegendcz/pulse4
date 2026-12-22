package app.pulse4.android.ui.qr

import androidx.camera.core.Camera
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.FlashlightOff
import androidx.compose.material.icons.outlined.FlashlightOn
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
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
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.pulse4.android.R

/** Co čtečka právě ukazuje; plní ho [QrCameraSession] na hlavním vlákně. */
private class ScannerState(private val deliver: (String) -> Unit) : QrCameraSession.Events {
    var unavailable by mutableStateOf(false)
        private set
    var rejected by mutableStateOf(false)
        private set
    var camera by mutableStateOf<Camera?>(null)
        private set
    var torchOn by mutableStateOf(false)
        private set

    override fun onAccepted(text: String) = deliver(text)

    override fun onRejected() {
        rejected = true
    }

    override fun onCamera(camera: Camera?) {
        this.camera = camera
    }

    override fun onTorch(on: Boolean) {
        torchOn = on
    }

    override fun onUnavailable(unavailable: Boolean) {
        this.unavailable = unavailable
    }
}

/**
 * Celoobrazovková čtečka: náhled kamery, rámeček, světlo, zavření. Kamera běží jen po dobu zobrazení a jen při
 * obrazovce v popředí (viz [QrCameraSession]).
 */
@Composable
internal fun QrCameraDialog(
    accepts: (String) -> Boolean,
    rejectedHint: String,
    onResult: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val ctx = LocalContext.current
    val host = LocalLifecycleOwner.current.lifecycle
    val currentAccepts by rememberUpdatedState(accepts)
    val currentOnResult by rememberUpdatedState(onResult)
    val state = remember { ScannerState { currentOnResult(it) } }
    val previewView = remember {
        PreviewView(ctx).apply {
            // TextureView: náhled se v okně dialogu správně skládá s rámečkem a tlačítky nad ním.
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
            scaleType = PreviewView.ScaleType.FILL_CENTER
        }
    }

    DisposableEffect(host, previewView) {
        val session = QrCameraSession(ctx, previewView, host, accepts = { currentAccepts(it) }, events = state)
        session.start()
        onDispose { session.close() }
    }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            AndroidView(factory = { previewView }, modifier = Modifier.fillMaxSize())
            Box(
                Modifier
                    .align(Alignment.Center)
                    .size(VIEWFINDER_SIZE.dp)
                    .border(3.dp, ScannerAccent, RoundedCornerShape(20.dp)),
            )
            ScannerTopBar(state, onDismiss)
            val hint = when {
                state.unavailable -> stringResource(R.string.pairing_scan_no_camera)
                state.rejected -> rejectedHint
                else -> stringResource(R.string.pairing_scan_hint)
            }
            ScannerHint(hint)
        }
    }
}

/** Zavření čtečky a přepínač světla (jen když ho kamera má). */
@Composable
private fun BoxScope.ScannerTopBar(state: ScannerState, onDismiss: () -> Unit) {
    Row(
        Modifier.align(Alignment.TopCenter).fillMaxWidth().padding(8.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = onDismiss) {
            Icon(Icons.Outlined.Close, contentDescription = stringResource(R.string.pairing_scan_close), tint = Color.White)
        }
        val camera = state.camera
        if (camera != null && camera.cameraInfo.hasFlashUnit()) {
            val torchOn = state.torchOn
            IconButton(onClick = { camera.cameraControl.enableTorch(!torchOn) }) {
                Icon(
                    if (torchOn) Icons.Outlined.FlashlightOff else Icons.Outlined.FlashlightOn,
                    contentDescription = stringResource(if (torchOn) R.string.pairing_scan_torch_off else R.string.pairing_scan_torch_on),
                    tint = Color.White,
                )
            }
        }
    }
}

/** Nápověda dole: co dělat, případně že kamera vidí jiný kód; pod ní vždy, co se s obrazem děje. */
@Composable
private fun BoxScope.ScannerHint(hint: String) {
    Column(
        Modifier
            .align(Alignment.BottomCenter)
            .fillMaxWidth()
            .background(Color.Black.copy(alpha = OVERLAY_ALPHA))
            .padding(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(hint, color = Color.White, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
        Text(
            stringResource(R.string.pairing_scan_rationale),
            color = Color.White.copy(alpha = SCANNER_MUTED_ALPHA),
            style = MaterialTheme.typography.labelSmall,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(top = 4.dp),
        )
    }
}

internal const val SCANNER_MUTED_ALPHA = 0.75f
private const val VIEWFINDER_SIZE = 250
private const val OVERLAY_ALPHA = 0.6f
private val ScannerAccent = Color(0xFF2DD4BF)
