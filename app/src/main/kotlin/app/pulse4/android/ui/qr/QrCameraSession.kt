package app.pulse4.android.ui.qr

import android.content.Context
import android.util.Size
import androidx.camera.core.Camera
import androidx.camera.core.CameraInfoUnavailableException
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.TorchState
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import app.pulse4.ui.QrFrameDecoder
import app.pulse4.ui.QrScanSession
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors

/**
 * Stav, ve kterém smí běžet kamera čtečky, podle stavu obrazovky. CameraX drží kameru otevřenou od `STARTED`, a
 * pozastavená obrazovka (jiné okno přes ni, přepínač aplikací, rozdělená obrazovka bez fokusu) je pořád `STARTED`:
 * kamera by snímala dál. Čtečka proto běží jen v popředí (`RESUMED`); všechno nižší kameru zavře.
 */
internal fun cameraLifecycleState(host: Lifecycle.State): Lifecycle.State = when (host) {
    Lifecycle.State.RESUMED -> Lifecycle.State.RESUMED
    Lifecycle.State.DESTROYED -> Lifecycle.State.DESTROYED
    else -> Lifecycle.State.CREATED
}

/** Životní cyklus pro CameraX odvozený od obrazovky přes [cameraLifecycleState]; [close] ho ukončí natrvalo. */
internal class ForegroundOnlyLifecycleOwner(private val host: Lifecycle) : LifecycleOwner {
    private val registry = LifecycleRegistry(this)
    private val follower = LifecycleEventObserver { _, _ -> follow() }
    private var closed = false

    override val lifecycle: Lifecycle get() = registry

    init {
        registry.currentState = Lifecycle.State.CREATED
        host.addObserver(follower)
    }

    private fun follow() {
        if (closed) return
        val next = cameraLifecycleState(host.currentState)
        if (next == Lifecycle.State.DESTROYED) close() else registry.currentState = next
    }

    fun close() {
        if (closed) return
        closed = true
        host.removeObserver(follower)
        registry.currentState = Lifecycle.State.DESTROYED
    }
}

/**
 * Jedno otevření čtečky: náhled do [previewView] a čtení QR kódu ze snímků, obojí jen při obrazovce [host] v popředí.
 * Snímek se po přečtení hned zavře, nic se z něj neuchovává ani neodesílá. Všechny metody i [Events] patří hlavnímu
 * vláknu; [close] kameru uvolní hned (nečeká na životní cyklus obrazovky).
 */
internal class QrCameraSession(
    private val context: Context,
    private val previewView: PreviewView,
    host: Lifecycle,
    accepts: (String) -> Boolean,
    private val events: Events,
) {
    /** Co se ve čtečce stalo. */
    interface Events {
        /** Kód, který volající čeká; čtení tím končí. */
        fun onAccepted(text: String)

        /** Kamera vidí jiný QR kód, než volající čeká. */
        fun onRejected()

        /** Kamera je připojená (světlo, pokud ho má), nebo `null` po zavření. */
        fun onCamera(camera: Camera?)

        fun onTorch(on: Boolean)

        /** Kamera v telefonu není, nejde otevřít (zakázaná správcem, obsazená jinou aplikací), nebo už zase jde. */
        fun onUnavailable(unavailable: Boolean)
    }

    private val owner = ForegroundOnlyLifecycleOwner(host)
    private val scan = QrScanSession(accepts)
    private val mainExecutor = ContextCompat.getMainExecutor(context)
    private val analysisExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "pulse4-qr-scan").apply { isDaemon = true } }
    private val providerFuture = ProcessCameraProvider.getInstance(context)
    private val preview = Preview.Builder().build()
    private val analysis = ImageAnalysis.Builder()
        .setResolutionSelector(analysisResolution())
        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
        .build()
    private var provider: ProcessCameraProvider? = null
    private var closed = false

    fun start() {
        providerFuture.addListener({ if (!closed) bind() }, mainExecutor)
    }

    fun close() {
        if (closed) return
        closed = true
        analysis.clearAnalyzer()
        provider?.unbind(preview, analysis)
        owner.close()
        analysisExecutor.shutdown()
        events.onCamera(null)
    }

    private fun bind() {
        val ready = readyProvider()
        val selector = ready?.let(::pickCamera)
        if (ready == null || selector == null) {
            events.onUnavailable(true)
            return
        }
        provider = ready
        preview.setSurfaceProvider(previewView.surfaceProvider)
        // Dekodér patří jedinému vláknu analýzy.
        val decoder = QrFrameDecoder()
        analysis.setAnalyzer(analysisExecutor) { image -> image.use { read(decoder, it) } }
        try {
            val camera = ready.bindToLifecycle(owner, selector, preview, analysis)
            events.onCamera(camera)
            camera.cameraInfo.torchState.observe(owner) { events.onTorch(it == TorchState.ON) }
            camera.cameraInfo.cameraState.observe(owner) { events.onUnavailable(it.error != null) }
        } catch (_: IllegalStateException) {
            events.onUnavailable(true)
        } catch (_: IllegalArgumentException) {
            events.onUnavailable(true)
        }
    }

    private fun readyProvider(): ProcessCameraProvider? = try {
        providerFuture.get()
    } catch (_: ExecutionException) {
        null
    } catch (_: InterruptedException) {
        null
    }

    private fun read(decoder: QrFrameDecoder, image: ImageProxy) {
        val luma = image.planes.firstOrNull() ?: return
        val text = decoder.decode(luma.buffer, image.width, image.height, luma.rowStride, luma.pixelStride) ?: return
        mainExecutor.execute { onDecoded(text) }
    }

    private fun onDecoded(text: String) {
        if (closed) return
        when (val step = scan.onDecoded(text)) {
            is QrScanSession.Step.Accepted -> {
                analysis.clearAnalyzer()
                events.onAccepted(step.text)
            }
            is QrScanSession.Step.Rejected -> events.onRejected()
            QrScanSession.Step.Nothing -> Unit
        }
    }

    private companion object {
        const val ANALYSIS_WIDTH = 1280
        const val ANALYSIS_HEIGHT = 720

        /** Zadní kamera, jinak přední (tablety); `null`, když telefon kameru nemá nebo ji nelze použít. */
        fun pickCamera(provider: ProcessCameraProvider): CameraSelector? =
            listOf(CameraSelector.DEFAULT_BACK_CAMERA, CameraSelector.DEFAULT_FRONT_CAMERA).firstOrNull { selector ->
                try {
                    provider.hasCamera(selector)
                } catch (_: CameraInfoUnavailableException) {
                    false
                }
            }

        /** Kolem 720p: QR na displeji druhého telefonu se přečte spolehlivě a analýza nevytěžuje procesor. */
        fun analysisResolution(): ResolutionSelector =
            ResolutionSelector.Builder()
                .setResolutionStrategy(
                    ResolutionStrategy(Size(ANALYSIS_WIDTH, ANALYSIS_HEIGHT), ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER),
                )
                .build()
    }
}
