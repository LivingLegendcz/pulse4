package app.pulse4.android.ui

import android.animation.ValueAnimator
import android.content.Context
import androidx.compose.animation.core.withInfiniteAnimationFrameNanos
import androidx.annotation.StringRes
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.lerp
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Paint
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
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.pulse4.android.BuildConfig
import app.pulse4.android.R
import app.pulse4.android.ui.theme.MineralBackgroundDark
import app.pulse4.android.ui.theme.SagePrimaryDark
import kotlin.math.PI
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.sin

private const val DRAW_MS = 1_200f
private const val SETTLE_MS = 650f
private const val BEAT_MS = 750f

/** Delší mezera mezi snímky (zatížený start) animaci pozdrží, místo aby z ní kus přeskočila. */
private const val MAX_FRAME_MS = 34f

/**
 * Časová osa úvodní animace: puls běží zleva, kreslí hřeben hor a vystoupá z něj čtyřkou ([drawn]), její příčka
 * pokračuje hřebenem doprava ([settled]), hory ustoupí do mlhy a čtyřka tepne ([calmed], [beat]). Když se data ještě
 * připravují, tepe dál.
 */
internal object PulseIntroTimeline {
    const val TOTAL_MS = DRAW_MS + SETTLE_MS + BEAT_MS

    fun drawn(elapsedMs: Float): Float = (elapsedMs / DRAW_MS).coerceIn(0f, 1f)

    fun settled(elapsedMs: Float): Float = ((elapsedMs - DRAW_MS) / SETTLE_MS).coerceIn(0f, 1f)

    fun calmed(elapsedMs: Float): Float = ((elapsedMs - DRAW_MS - SETTLE_MS) / (BEAT_MS * 0.7f)).coerceIn(0f, 1f)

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
    startAtMs: Float = 0f,
    private val onPlayed: () -> Unit,
) {
    var elapsedMs by mutableFloatStateOf(if (animated) startAtMs else PulseIntroTimeline.TOTAL_MS)
        private set

    /** Byla už animace vidět? Kryt nad hotovou aplikací jinak nemá co dokončovat. */
    var seen = false
        private set
    val finished: Boolean by derivedStateOf { elapsedMs >= PulseIntroTimeline.TOTAL_MS }

    /** Má animace přednost před připravenou aplikací? */
    val holdsScreen: Boolean get() = playToEnd && !finished

    /** Čeká se déle, než trvá animace? Teprve pak se pod čtyřku napíše proč, ať text před přechodem jen neproblikne. */
    val overdue: Boolean by derivedStateOf { elapsedMs >= PulseIntroTimeline.TOTAL_MS + if (animated) BEAT_MS else 0f }

    fun moveTo(ms: Float) {
        val wasFinished = finished
        elapsedMs = ms
        if (!wasFinished && finished) onPlayed()
    }

    fun skip() {
        if (!finished) moveTo(PulseIntroTimeline.TOTAL_MS)
    }

    suspend fun run() {
        seen = true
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

/** Čekání uvnitř aplikace: místo kolečka hotová krajina s klidně tepající čtyřkou. */
@Composable
internal fun PulseWaiting(@StringRes text: Int) {
    val still = remember {
        PulseIntroState(ValueAnimator.areAnimatorsEnabled(), playToEnd = false, startAtMs = PulseIntroTimeline.TOTAL_MS) {}
    }
    StartupSplash(still, text = text)
}

/** Kdy nejpozději kryt pustí na hlavní obrazovku, i když se přehled pořád načítá (Dnes pak čeká samo). */
private const val COVER_LIMIT_MS = 8_000L
private const val COVER_SETTLE_MS = 120L
private const val COVER_FADE_MS = 300

/**
 * Drží úvodní animaci nad aplikací, dokud není načtené Dnes, a pak ji nechá rozplynout do hotové obrazovky.
 * Obsah se skládá až pod krytem s načtenými daty, takže animaci netrhá a není vidět, jak se plní. [open] se zavolá, až
 * kryt zmizí. Čekání má strop ([COVER_LIMIT_MS]) a otevření z oznámení na jinou obrazovku na Dnes nečeká vůbec.
 */
@Composable
internal fun StartupCover(
    intro: PulseIntroState,
    waitFor: suspend () -> Unit,
    skipWait: Boolean,
    alreadyOpen: Boolean,
    open: () -> Unit,
    content: @Composable () -> Unit,
) {
    var ready by remember { mutableStateOf(skipWait || alreadyOpen) }
    var covered by remember { mutableStateOf(!alreadyOpen && (intro.seen || !skipWait)) }
    val fade = remember { Animatable(1f) }
    LaunchedEffect(Unit) {
        if (!ready) withTimeoutOrNull(COVER_LIMIT_MS) { waitFor() }
        ready = true
        if (covered) {
            // První snímek hlavní obrazovky je nejtěžší: ať proběhne ještě pod krytem.
            repeat(2) { withFrameNanos { } }
            delay(COVER_SETTLE_MS)
            fade.animateTo(0f, tween(COVER_FADE_MS))
            covered = false
        }
        open()
    }
    Box(Modifier.fillMaxSize()) {
        if (ready) content()
        if (covered) StartupSplash(intro, Modifier.graphicsLayer { alpha = fade.value })
    }
}

/** Úvodní obrazovka během startu: žádný přístup k DB, nastavení ani Keystoru (R4-3). Klepnutí animaci přeskočí. */
@Composable
internal fun StartupSplash(intro: PulseIntroState, modifier: Modifier = Modifier, @StringRes text: Int = R.string.ui_pripravuji_data) {
    LaunchedEffect(intro) { intro.run() }
    Column(
        modifier = modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).pulseOverMountains { intro.elapsedMs }
            .pointerInput(intro) { detectTapGestures { intro.skip() } },
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Spacer(Modifier.fillMaxHeight(FOUR_CENTER))
        Spacer(Modifier.height(104.dp))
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
            stringResource(text),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 24.dp).alpha(if (intro.overdue) 1f else 0f),
        )
    }
}

private const val FOUR_CENTER = 0.42f

private val Ice = Color(0xFFE6F5F3)
private val PaleSage = Color(0xFF7DD3C8)
private val FarRidge = Color(0xFF28565A)

/** Hřeben, který kreslí puls: vlevo od čtyřky a vpravo od ní (podíl cesty, výška v násobcích čtyřky). */
private val RidgeBefore = listOf(
    0f to 0.12f, 0.12f to 0.24f, 0.22f to 0.12f, 0.44f to 0.5f, 0.55f to 0.24f, 0.62f to 0.3f, 0.84f to -0.05f, 0.92f to 0.02f, 1f to 0f,
)
private val RidgeAfter = listOf(
    0f to 0f, 0.06f to 0f, 0.12f to -0.05f, 0.34f to 0.36f, 0.44f to 0.2f, 0.52f to 0.26f, 0.72f to 0.02f, 0.9f to 0.2f, 1f to 0.13f,
)

/** Bližší hory v mlze pod hřebenem: barva, výška základny a body (x, zdvih) v podílech obrazovky. */
private val NearRidges = listOf(
    Triple(Color(0xFF122F3B), 0.70f, listOf(-0.05f to 0.02f, 0.2f to 0.075f, 0.42f to 0.015f, 0.7f to 0.08f, 0.84f to 0.045f, 1.05f to 0.09f)),
    Triple(Color(0xFF0D2530), 0.86f, listOf(-0.05f to 0.1f, 0.3f to 0.02f, 0.58f to 0.075f, 0.78f to 0.035f, 1.05f to 0.07f)),
)

private fun swell(ms: Float): Float = sin(PulseIntroTimeline.beat(ms) * PI).toFloat()

/**
 * Jedna linka nakreslí celou krajinu: její tepy jsou vrcholy hor a nejvyšší kmit je čtyřka (základna křivky je její
 * příčka, šikmý tah kmit nahoru, dřík kmit dolů). Hory se pod linkou odkrývají tak, jak puls běží. Stejný motiv má
 * ikona aplikace. Čas se čte až při kreslení, takže animace nic neskládá znovu.
 */
private fun Modifier.pulseOverMountains(elapsedMs: () -> Float): Modifier = drawWithCache {
    val four = 140.dp.toPx()
    val center = Offset(size.width / 2, size.height * FOUR_CENTER)
    val baseY = center.y + four * 0.16f
    val left = center.x - four * 0.36f
    val stem = center.x + four * 0.14f
    val right = center.x + four * 0.38f

    val before = Path().apply {
        moveTo(0f, baseY - four * RidgeBefore.first().second)
        for ((x, rise) in RidgeBefore) lineTo(left * x, baseY - four * rise)
    }
    val after = Path().apply {
        moveTo(left, baseY)
        for ((x, rise) in RidgeAfter) lineTo(right + (size.width - right) * x, baseY - four * rise)
    }
    val stroke = Path().apply {
        moveTo(left, baseY)
        lineTo(stem, baseY - four * 0.66f)
        lineTo(stem, baseY + four * 0.34f)
    }
    val beforeMeasure = PathMeasure().apply { setPath(before, false) }
    val afterMeasure = PathMeasure().apply { setPath(after, false) }
    val strokeMeasure = PathMeasure().apply { setPath(stroke, false) }
    val firstRun = beforeMeasure.length + strokeMeasure.length

    val mist = size.height * 0.24f
    val farMountains = Path().apply {
        addPath(before)
        for ((x, rise) in RidgeAfter) lineTo(right + (size.width - right) * x, baseY - four * rise)
        lineTo(size.width, size.height)
        lineTo(0f, size.height)
        close()
    } to Brush.verticalGradient(listOf(FarRidge, MineralBackgroundDark), baseY - four * 0.5f, baseY + mist)
    val mountains = listOf(farMountains) + NearRidges.map { (color, base, points) ->
        val top = size.height * (base - points.maxOf { it.second })
        nearRidge(points.map { (x, rise) -> Offset(x * size.width, (base - rise) * size.height) }, size.height) to
            Brush.verticalGradient(listOf(color, MineralBackgroundDark), top, top + mist)
    }
    val everything = Rect(Offset.Zero, size)
    val layer = Paint()
    val aurora = Brush.radialGradient(listOf(SagePrimaryDark.copy(alpha = 0.2f), Color.Transparent), center, size.minDimension * 0.75f)
    val ink = Brush.horizontalGradient(
        0f to SagePrimaryDark.copy(alpha = 0.6f), left / size.width to PaleSage, stem / size.width to Ice,
        right / size.width to Ice, 1f to SagePrimaryDark.copy(alpha = 0.6f),
    )
    val ridge = Path()
    val digit = Path()

    onDrawBehind {
        val ms = elapsedMs()
        val run = PulseIntroTimeline.drawn(ms) * firstRun
        val settled = PulseIntroTimeline.settled(ms)
        val onStroke = (run - beforeMeasure.length).coerceAtLeast(0f)
        val afterRun = afterMeasure.length * settled
        val head = if (onStroke > 0f) strokeMeasure.getPosition(onStroke) else beforeMeasure.getPosition(run)
        val secondHead = afterMeasure.getPosition(afterRun)

        drawCircle(aurora, size.minDimension * 0.75f, center, PulseIntroTimeline.drawn(ms) * (0.6f + 0.4f * swell(ms)))
        // Hory se odkrývají těsně za hrotem pulsu, s měkkým okrajem.
        val seen = if (settled > 0f) maxOf(stem, secondHead.x) else head.x
        if (settled < 1f) drawContext.canvas.saveLayer(everything, layer)
        for ((path, brush) in mountains) drawPath(path, brush)
        if (settled < 1f) {
            val edge = 90.dp.toPx()
            drawRect(Brush.horizontalGradient(listOf(Color.Black, Color.Transparent), seen - edge, seen), blendMode = BlendMode.DstIn)
            drawContext.canvas.restore()
        }

        ridge.rewind()
        beforeMeasure.getSegment(0f, run, ridge, true)
        if (settled > 0f) afterMeasure.getSegment(0f, afterRun, ridge, true)
        drawPulseLine(ridge, ink, 3.dp, 1f - 0.62f * PulseIntroTimeline.calmed(ms))
        digit.rewind()
        strokeMeasure.getSegment(0f, onStroke, digit, true)
        if (settled > 0f) {
            digit.moveTo(left, baseY)
            digit.lineTo(secondHead.x.coerceAtMost(right), baseY)
        }
        if (onStroke > 0f) scale(1f + 0.04f * swell(ms), center) { drawPulseLine(digit, ink, 5.dp, 1f) }

        if (run > 0f) drawPulseHead(head, 1f - (settled * 3f).coerceAtMost(1f))
        if (settled > 0f) drawPulseHead(secondHead, ((1f - settled) * 5f).coerceAtMost(1f))
    }
}

/** Rovné svahy se zaoblenými vrcholy a sedly, stejně jako na ikoně. */
private fun nearRidge(spots: List<Offset>, bottom: Float): Path = Path().apply {
    moveTo(spots.first().x, spots.first().y)
    for ((from, peak, to) in spots.windowed(3)) {
        val before = lerp(peak, from, 0.22f)
        val after = lerp(peak, to, 0.22f)
        lineTo(before.x, before.y)
        quadraticTo(peak.x, peak.y, after.x, after.y)
    }
    lineTo(spots.last().x, spots.last().y)
    lineTo(spots.last().x, bottom)
    lineTo(spots.first().x, bottom)
    close()
}

private fun DrawScope.drawPulseLine(line: Path, ink: Brush, width: Dp, alpha: Float) {
    for ((wide, share) in listOf(width * 3 to 0.07f, width to 1f)) {
        drawPath(line, ink, alpha * share, Stroke(wide.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
    }
}

private fun DrawScope.drawPulseHead(at: Offset, alpha: Float) {
    if (alpha <= 0f) return
    val halo = 16.dp.toPx()
    drawCircle(Brush.radialGradient(listOf(Ice.copy(alpha = 0.35f), Color.Transparent), at, halo), halo, at, alpha)
    drawCircle(Ice, 4.dp.toPx(), at, alpha)
}
