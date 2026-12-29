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
import androidx.compose.ui.geometry.lerp
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathMeasure
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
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
import app.pulse4.android.ui.theme.MineralBackgroundDark
import app.pulse4.android.ui.theme.SagePrimaryDark
import kotlin.math.PI
import kotlin.math.sin

private const val DRAW_MS = 1_200f
private const val SETTLE_MS = 450f
private const val BEAT_MS = 750f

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
        modifier = Modifier.fillMaxSize().nordicMorning { intro.elapsedMs }
            .pointerInput(intro) { detectTapGestures { intro.skip() } },
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Spacer(Modifier.fillMaxWidth().height(220.dp).pulseToFour { intro.elapsedMs })
        Text(
            stringResource(R.string.ui_pulse4),
            fontSize = 26.sp,
            fontWeight = FontWeight.Medium,
            letterSpacing = 1.sp,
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

private val Ice = Color(0xFFE6F5F3)
private val PaleSage = Color(0xFF7DD3C8)

/** Hřebeny hor zdálky dopředu: barva, výška základny a body hřebene (x, zdvih) v podílech obrazovky. */
private val Ridges = listOf(
    Triple(Color(0xFF17363D), 0.82f, listOf(-0.05f to 0.03f, 0.14f to 0.09f, 0.27f to 0.05f, 0.45f to 0.12f, 0.6f to 0.06f, 0.79f to 0.105f, 1.05f to 0.03f)),
    Triple(Color(0xFF12303A), 0.90f, listOf(-0.05f to 0.05f, 0.24f to 0.095f, 0.47f to 0.03f, 0.66f to 0.075f, 0.8f to 0.045f, 1.05f to 0.09f)),
    Triple(Color(0xFF0E2530), 0.98f, listOf(-0.05f to 0.09f, 0.3f to 0.02f, 0.58f to 0.07f, 0.78f to 0.035f, 1.05f to 0.06f)),
)

/** Klidné pozadí ve stylu aplikace: slabá polární záře za čtyřkou, která s tepem zesílí, a hory v mlze dole. */
private fun Modifier.nordicMorning(elapsedMs: () -> Float): Modifier = drawWithCache {
    val middle = Offset(size.width / 2, size.height * 0.44f)
    val reach = minOf(size.width, size.height) * 0.75f
    val aurora = Brush.radialGradient(listOf(SagePrimaryDark.copy(alpha = 0.2f), Color.Transparent), middle, reach)
    val ridges = Ridges.map { (color, base, points) ->
        val top = size.height * (base - points.maxOf { it.second })
        val path = Path().apply {
            val spots = points.map { (x, rise) -> Offset(x * size.width, (base - rise) * size.height) }
            moveTo(spots.first().x, spots.first().y)
            // Rovné svahy se zaoblenými vrcholy a sedly, stejně jako na ikoně.
            for ((from, peak, to) in spots.windowed(3)) {
                val before = lerp(peak, from, 0.22f)
                val after = lerp(peak, to, 0.22f)
                lineTo(before.x, before.y)
                quadraticTo(peak.x, peak.y, after.x, after.y)
            }
            lineTo(spots.last().x, spots.last().y)
            lineTo(size.width, size.height)
            lineTo(0f, size.height)
            close()
        }
        path to Brush.verticalGradient(listOf(color, MineralBackgroundDark), top, top + size.height * 0.24f)
    }
    onDrawBehind {
        val ms = elapsedMs()
        val dawn = FastOutSlowInEasing.transform(PulseIntroTimeline.drawn(ms))
        drawCircle(aurora, reach, middle, dawn * (0.6f + 0.4f * swell(ms)))
        for ((path, brush) in ridges) drawPath(path, brush, dawn)
    }
}

private fun swell(ms: Float): Float = sin(PulseIntroTimeline.beat(ms) * PI).toFloat()

/**
 * Čtyřka je sama kmitem EKG: základna křivky je její příčka, šikmý tah kmit nahoru a dřík kmit dolů. Stejnou linku
 * má ikona aplikace. Čas se čte až při kreslení, takže animace nic neskládá znovu.
 */
private fun Modifier.pulseToFour(elapsedMs: () -> Float): Modifier = drawWithCache {
    val four = 140.dp.toPx()
    val center = Offset(size.width / 2, size.height / 2)
    val baseY = center.y + four * 0.16f
    val left = center.x - four * 0.36f
    val stem = center.x + four * 0.14f
    val right = center.x + four * 0.38f
    val lead = Path().apply {
        moveTo(0f, baseY)
        // Dva klidné tepy cestou, každý: oblá vlnka, úzký kmit nahoru a dolů, oblý návrat na základnu.
        for ((at, high) in listOf(0.22f to 0.2f, 0.66f to 0.3f)) {
            val x = left * at
            val w = left * 0.035f
            lineTo(x - 4f * w, baseY)
            quadraticTo(x - 2.8f * w, baseY - four * 0.09f, x - 1.6f * w, baseY)
            lineTo(x - w, baseY)
            lineTo(x, baseY - four * high)
            lineTo(x + w, baseY + four * high * 0.4f)
            lineTo(x + 1.7f * w, baseY)
            lineTo(x + 2.4f * w, baseY)
            quadraticTo(x + 4f * w, baseY - four * 0.13f, x + 5.6f * w, baseY)
        }
        lineTo(left, baseY)
    }
    val measure = PathMeasure()
    measure.setPath(lead, false)
    val leadLength = measure.length
    lead.lineTo(stem, baseY - four * 0.66f)
    lead.lineTo(stem, baseY + four * 0.34f)
    measure.setPath(lead, false)
    val brush = Brush.horizontalGradient(0f to SagePrimaryDark.copy(alpha = 0.5f), 0.45f to PaleSage, 1f to Ice, endX = right)
    val line = Path()
    onDrawBehind {
        val ms = elapsedMs()
        val drawn = PulseIntroTimeline.drawn(ms)
        val settled = FastOutSlowInEasing.transform(PulseIntroTimeline.settled(ms))
        line.rewind()
        measure.getSegment(leadLength * settled, measure.length * drawn, line, true)
        if (settled > 0f) {
            line.moveTo(left, baseY)
            line.lineTo(left + (right - left) * settled, baseY)
        }
        scale(1f + 0.04f * swell(ms), center) {
            for ((width, alpha) in listOf(16.dp to 0.07f, 5.dp to 1f)) {
                drawPath(line, brush, alpha, Stroke(width.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
            }
        }
        if (drawn > 0f && settled < 1f) {
            val at = measure.getPosition(measure.length * drawn)
            val halo = 16.dp.toPx()
            drawCircle(Brush.radialGradient(listOf(Ice.copy(alpha = 0.35f), Color.Transparent), at, halo), halo, at, 1f - settled)
            drawCircle(Ice, 4.dp.toPx(), at, 1f - settled)
        }
    }
}
