package app.pulse4.android.ui

import android.animation.ValueAnimator
import android.view.Surface
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.AndroidEmbeddedExternalSurface
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.pulse4.domain.PLog
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.domain.tr
import app.pulse4.figure.BodyMesh
import app.pulse4.figure.Demo
import app.pulse4.figure.Effect
import app.pulse4.figure.FigureScene
import app.pulse4.figure.Muscle
import java.util.concurrent.Executors
import kotlin.math.IEEErem
import kotlin.math.abs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal val FIGURE_BACKGROUND = Color(0xFF0B1220)
private val ControlOn = Color(0xFF2DD4BF)

/** Kam je figurína natočená a co se na ní hýbe. Čte ji i kreslicí vlákno. */
private class FigureView(yaw: Double, moving: Boolean) {
    var yaw by mutableDoubleStateOf(yaw)
    var playing by mutableStateOf(moving)
    var spinning by mutableStateOf(false)
    var dragged by mutableStateOf(false)
    var size by mutableStateOf(1 to 1)

    /** Tah přes celou šířku otočí figurínu zhruba jednou dokola. */
    val perPixel: Double get() = FULL_TURN / size.first
}

/**
 * Figurína, která předvádí [demo] a má zvýrazněné [effects]. Tahem do stran se otáčí dokola, tlačítkem se točí sama.
 * S [onMuscle] stojí a klepnutím se na ní vybírá sval.
 */
@Suppress("FunctionNaming")
@Composable
internal fun ExerciseFigure(demo: Demo, effects: Map<Muscle, Effect>, description: String, modifier: Modifier, onMuscle: ((Muscle?) -> Unit)? = null) {
    val scene by produceState<FigureScene?>(null, demo) { value = withContext(Dispatchers.Default) { FigureScene(demo) } }
    // Kdo má v telefonu vypnuté animace, tomu se figurína rozhýbe až na klepnutí.
    val view = remember(demo) { FigureView(demo.movement.yaw, onMuscle == null && ValueAnimator.areAnimatorsEnabled()) }
    var broken by remember { mutableStateOf(false) }
    // Sval vybraný jinde než klepnutím může být na odvrácené straně; figurína ho ukáže.
    val picked = effects.keys.singleOrNull().takeIf { onMuscle != null }
    LaunchedEffect(picked) {
        val away = (demo.movement.yaw + (if (picked?.behind == true) HALF_TURN else 0.0) - view.yaw).IEEErem(FULL_TURN)
        if (picked != null && abs(away) > SIDEWAYS) Animatable(view.yaw.toFloat()).animateTo((view.yaw + away).toFloat(), tween(TURN_MS)) { view.yaw = value.toDouble() }
    }
    Box(modifier.clip(RoundedCornerShape(20.dp)).background(FIGURE_BACKGROUND).semantics { contentDescription = description }) {
        scene?.takeIf { !broken }?.let { Surface3D(it, view, effects, onMuscle) { broken = true } }
        if (broken) Text(tr("Figurínu se v tomhle telefonu nepodařilo nakreslit.", "The figure could not be drawn on this phone."), Modifier.align(Alignment.Center).padding(24.dp), color = Color(0xFFCBD5E1))
        else Row(Modifier.align(Alignment.BottomEnd).padding(4.dp)) {
            if (onMuscle == null) Control(if (view.playing) Icons.Outlined.Pause else Icons.Outlined.PlayArrow, if (view.playing) tr("Zastavit pohyb", "Pause the movement") else tr("Přehrát pohyb", "Play the movement")) { view.playing = !view.playing }
            SpinButton(view.spinning) { view.spinning = !view.spinning }
        }
    }
}

@Suppress("FunctionNaming")
@Composable
private fun Control(icon: ImageVector, label: String, onClick: () -> Unit) = IconButton(onClick) { Icon(icon, label, tint = Color.White) }

@Suppress("FunctionNaming")
@Composable
private fun SpinButton(on: Boolean, onClick: () -> Unit) {
    val label = tr("Otáčet figurínu dokola", "Rotate the figure all the way round")
    val state = if (on) tr("Zapnuto", "On") else tr("Vypnuto", "Off")
    TextButton(onClick, Modifier.semantics { contentDescription = label; stateDescription = state }) { Text("360°", color = if (on) ControlOn else Color.White, fontWeight = FontWeight.Bold) }
}

@Suppress("FunctionNaming")
@Composable
private fun Surface3D(scene: FigureScene, view: FigureView, effects: Map<Muscle, Effect>, onMuscle: ((Muscle?) -> Unit)?, onBroken: () -> Unit) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val shown by rememberUpdatedState(effects)
    val scope = rememberCoroutineScope()
    val drag = rememberDraggableState { dx -> view.yaw += dx * view.perPixel }
    val touch = if (onMuscle == null) Modifier else Modifier.pointerInput(scene) {
        detectTapGestures { at ->
            val aspect = size.width.toDouble() / size.height
            val camera = scene.camera(view.yaw, aspect)
            val ray = camera.ray(at.x * 2.0 / size.width - 1, 1 - at.y * 2.0 / size.height, aspect)
            scope.launch { onMuscle(withContext(Dispatchers.Default) { BodyMesh.body.muscleAt(camera.eye, ray, scene.at(0.0).bones) }) }
        }
    }
    AndroidEmbeddedExternalSurface(
        Modifier.fillMaxSize().then(touch).draggable(drag, Orientation.Horizontal, onDragStarted = { view.dragged = true; view.spinning = false }, onDragStopped = { view.dragged = false }),
    ) {
        onSurface { surface, width, height ->
            view.size = width to height
            surface.onChanged { w, h -> view.size = w to h }
            runCatchingCancellable {
                Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { thread -> withContext(thread) { play(surface, scene, view, lifecycle) { shown } } }
            }.onFailure {
                // Plocha, která zmizela při odchodu ze stránky, není porucha.
                if (isActive) {
                    PLog.w("ExerciseFigure", it) { "The figure could not be drawn" }
                    onBroken()
                }
            }
        }
    }
}

/** Kreslí, dokud je figurína vidět. Nehýbe-li se nic, jen čeká, aby zbytečně nebrala baterii. */
private suspend fun play(surface: Surface, scene: FigureScene, view: FigureView, lifecycle: Lifecycle, effects: () -> Map<Muscle, Effect>) = FigureRenderer(surface).use { renderer ->
    var time = 0.0
    var last = System.nanoTime()
    var drawn: Any? = null
    while (currentCoroutineContext().isActive) {
        lifecycle.currentStateFlow.first { it.isAtLeast(Lifecycle.State.STARTED) }
        val now = System.nanoTime()
        // Po návratu do aplikace pohyb naváže, kde skončil.
        val step = ((now - last) / NANOS).coerceAtMost(LONGEST_STEP)
        last = now
        if (view.playing) time += step
        if (view.spinning) view.yaw += step * SPIN
        val what = listOf(time, view.yaw, view.size, effects())
        if (what != drawn) {
            val (width, height) = view.size
            if (!renderer.draw(scene, scene.at(time), effects(), view.yaw, width, height)) return@use
            drawn = what
        }
        delay(((if (view.dragged) FAST else CALM) - (System.nanoTime() - now) / 1_000_000).coerceAtLeast(1))
    }
}

private const val FULL_TURN = 360.0
private const val HALF_TURN = 180.0
private const val SIDEWAYS = 80.0
private const val TURN_MS = 600
private const val SPIN = 40.0
private const val NANOS = 1e9
private const val LONGEST_STEP = 0.1
private const val FAST = 16L
private const val CALM = 33L
