package app.pulse4.android.ui

import android.animation.ValueAnimator
import android.content.Context
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.withInfiniteAnimationFrameNanos
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathMeasure
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.pulse4.android.BuildConfig
import app.pulse4.android.R
import kotlin.math.PI
import kotlin.math.sin

private const val DRAW_MS = 1_150f
private const val SETTLE_MS = 350f
private const val BEAT_MS = 700f

/** Delší mezera mezi snímky (zatížený start) animaci pozdrží, místo aby z ní kus přeskočila. */
private const val MAX_FRAME_MS = 34f

/**
 * Časová osa úvodní animace: křivka pulsu přiběhne zleva a posledním kmitem nakreslí čtyřku ([drawn]), její ocas se
 * stáhne do příčky ([settled]) a čtyřka jednou tepne ([beat]). Když se data ještě připravují, tepe dál.
 */
internal object PulseIntroTimeline {
    const val TOTAL_MS = DRAW_MS + SETTLE_MS + BEAT_MS

    fun drawn(elapsedMs: Float): Float = (elapsedMs / DRAW_MS).coerceIn(0f, 1f)

    fun settled(elapsedMs: Float): Float = ((elapsedMs - DRAW_MS) / SETTLE_MS).coerceIn(0f, 1f)

    /** Průběh jednoho tepu 0..1; mimo tep 0. */
    fun beat(elapsedMs: Float): Float =
        ((elapsedMs - DRAW_MS - SETTLE_MS).coerceAtLeast(0f) % (2 * BEAT_MS) / BEAT_MS).let { if (it < 1f) it else 0f }

    fun advance(elapsedMs: Float, frameMs: Float): Float = elapsedMs + frameMs.coerceIn(0f, MAX_FRAME_MS)
}

/**
 * Stav úvodní animace společný všem místům, kde kořen UI čeká. Celá se přehraje jen při prvním otevření po instalaci
 * nebo aktualizaci ([playToEnd]); při běžném startu ji připravená aplikace hned vystřídá, takže start nezdržuje.
 * Při vypnutých animacích v telefonu je rovnou vidět hotová čtyřka.
 */
internal class PulseIntroState(
    private val animated: Boolean,
    private val playToEnd: Boolean,
    private val onPlayed: () -> Unit,
) {
    var elapsedMs by mutableFloatStateOf(if (animated) 0f else PulseIntroTimeline.TOTAL_MS)
        private set
    val finished: Boolean by derivedStateOf { elapsedMs >= PulseIntroTimeline.TOTAL_MS }

    /** Má animace přednost před připravenou aplikací? */
    val holdsScreen: Boolean get() = playToEnd && !finished

    fun moveTo(ms: Float) {
        val wasFinished = finished
        elapsedMs = ms
        if (!wasFinished && finished) onPlayed()
    }

    fun skip() {
        if (!finished) moveTo(PulseIntroTimeline.TOTAL_MS)
    }

    suspend fun run() {
        if (!animated) return
        var last = withFrameNanos { it }
        val step: (Long) -> Unit = { now ->
            moveTo(PulseIntroTimeline.advance(elapsedMs, (now - last) / 1_000_000f))
            last = now
        }
        while (!finished) withFrameNanos(step)
        while (true) withInfiniteAnimationFrameNanos(step)
    }
}

/** Vlastní malý soubor: během startovní migrace se na `sl.settings` nesmí sahat (R4-3). */
@Composable
internal fun rememberPulseIntro(): PulseIntroState {
    val context = LocalContext.current.applicationContext
    return remember {
        val prefs = context.getSharedPreferences("pulse_intro", Context.MODE_PRIVATE)
        PulseIntroState(
            animated = ValueAnimator.areAnimatorsEnabled(),
            playToEnd = prefs.getInt("played_version", 0) != BuildConfig.VERSION_CODE,
            onPlayed = { prefs.edit().putInt("played_version", BuildConfig.VERSION_CODE).apply() },
        )
    }
}

/** Úvodní obrazovka během startu: žádný přístup k DB, nastavení ani Keystoru (R4-3). Klepnutí animaci přeskočí. */
@Composable
internal fun StartupSplash(intro: PulseIntroState) {
    LaunchedEffect(intro) { intro.run() }
    Column(
        modifier = Modifier.fillMaxSize().pointerInput(intro) { detectTapGestures { intro.skip() } },
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Spacer(Modifier.fillMaxWidth().height(220.dp).pulseToFour { intro.elapsedMs })
        Text(
            stringResource(R.string.ui_pulse4),
            fontSize = 32.sp,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onBackground,
            modifier = Modifier.graphicsLayer { alpha = PulseIntroTimeline.settled(intro.elapsedMs) },
        )
        Spacer(Modifier.height(12.dp))
        Text(
            stringResource(R.string.ui_pripravuji_data),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 24.dp).alpha(if (intro.finished && !intro.holdsScreen) 1f else 0f),
        )
    }
}

private val IntroCyan = Color(0xFF38BDF8)
private val IntroEmerald = Color(0xFF10B981)
private val IntroAmber = Color(0xFFF59E0B)
private val IntroRose = Color(0xFFF43F5E)

/**
 * Čtyřka je sama kmitem EKG: základna křivky je její příčka, šikmý tah kmit nahoru a dřík kmit dolů. Barvy jsou
 * z ikony aplikace. Čas se čte až při kreslení, takže animace nic neskládá znovu.
 */
private fun Modifier.pulseToFour(elapsedMs: () -> Float): Modifier = drawWithCache {
    val four = 140.dp.toPx()
    val baseY = size.height / 2 + four * 0.16f
    val left = size.width / 2 - four * 0.38f
    val stem = size.width / 2 + four * 0.14f
    val right = size.width / 2 + four * 0.38f
    val lead = Path().apply {
        moveTo(0f, baseY)
        // Dva menší tepy cestou, každý: vlnka, kmit nahoru, kmit dolů, návrat na základnu.
        for ((at, high) in listOf(0.24f to 0.26f, 0.64f to 0.4f)) {
            val x = left * at
            val w = left * 0.045f
            lineTo(x - 2.6f * w, baseY)
            lineTo(x - 1.8f * w, baseY - four * 0.06f)
            lineTo(x - w, baseY)
            lineTo(x, baseY - four * high)
            lineTo(x + w, baseY + four * high * 0.45f)
            lineTo(x + 1.8f * w, baseY)
        }
        lineTo(left, baseY)
    }
    val measure = PathMeasure()
    measure.setPath(lead, false)
    val leadLength = measure.length
    lead.lineTo(stem, baseY - four * 0.66f)
    lead.lineTo(stem, baseY + four * 0.34f)
    measure.setPath(lead, false)
    val brush = Brush.horizontalGradient(
        0f to IntroCyan, 0.45f to IntroEmerald, 0.8f to IntroAmber, 1f to IntroRose,
        startX = size.width / 2 - four * 0.5f, endX = right,
    )
    val line = Path()
    onDrawBehind {
        val ms = elapsedMs()
        val drawn = PulseIntroTimeline.drawn(ms)
        val settled = FastOutSlowInEasing.transform(PulseIntroTimeline.settled(ms))
        val beat = PulseIntroTimeline.beat(ms)
        val swell = sin(beat * PI).toFloat()
        val center = Offset(size.width / 2, baseY - four * 0.16f)
        if (beat > 0f) {
            drawCircle(IntroEmerald.copy(alpha = 0.35f * (1f - beat)), four * (0.7f + 0.5f * beat), center, style = Stroke(2.dp.toPx()))
        }
        line.rewind()
        measure.getSegment(leadLength * settled, measure.length * drawn, line, true)
        if (settled > 0f) {
            line.moveTo(left, baseY)
            line.lineTo(left + (right - left) * settled, baseY)
        }
        scale(1f + 0.07f * swell, center) { drawPulseLine(line, brush, glow = 0.16f + 0.16f * swell) }
        if (drawn > 0f && settled < 1f) drawPulseHead(measure.getPosition(measure.length * drawn), 1f - settled)
    }
}

private fun DrawScope.drawPulseLine(line: Path, brush: Brush, glow: Float) {
    for ((width, alpha) in listOf(26.dp to glow * 0.5f, 16.dp to glow, 7.dp to 1f)) {
        drawPath(line, brush, alpha, Stroke(width.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
    }
}

private fun DrawScope.drawPulseHead(at: Offset, alpha: Float) {
    val halo = 22.dp.toPx()
    drawCircle(Brush.radialGradient(listOf(Color.White.copy(alpha = 0.55f), Color.Transparent), at, halo), halo, at, alpha)
    drawCircle(Color.White, 5.dp.toPx(), at, alpha)
}
