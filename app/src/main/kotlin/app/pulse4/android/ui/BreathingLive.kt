package app.pulse4.android.ui

import android.content.Context
import android.os.VibrationEffect
import android.os.Vibrator
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.LongState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.pulse4.android.ble.HrConnectionState
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.domain.tr
import app.pulse4.physio.BreathPace
import app.pulse4.physio.BreathingPhase
import app.pulse4.physio.BreathingSnapshot

private val Muted = Color(0xFF94A3B8)
private val Glow get() = MetricPalette.Breathing
private val Pulse = Color(0xFFFDA4AF)
private const val CHART_MS = 40_000L
private const val MIN_CHART_BPM = 10.0

/** Běžící cvičení. [clock] jsou hodiny měření, podle nich se kruh hýbe plynule i mezi zprávami z hodinek. */
@Suppress("FunctionNaming") // Composable funkce se píší s velkým písmenem
@Composable
internal fun BreathingLive(
    snap: BreathingSnapshot,
    connection: HrConnectionState,
    vibration: Boolean,
    clock: () -> Long,
    onSkipRest: () -> Unit,
    onFinish: () -> Unit,
    onCancel: () -> Unit,
) = MeasurePanel(null) {
    val now = remember { mutableLongStateOf(clock()) }
    val time by rememberUpdatedState(clock)
    LaunchedEffect(Unit) { while (true) withFrameMillis { now.longValue = time() } }
    val breathing = snap.phase == BreathingPhase.BREATHING
    PhaseTitle(snap, connection)
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        BreathCircle(snap, now, vibration, Modifier.widthIn(max = 280.dp).fillMaxWidth(0.82f).aspectRatio(1f))
    }
    FitColumns(Modifier.fillMaxWidth()) {
        BigStat(tr("Tep", "Heart rate"), snap.bpm?.toString() ?: "–", "bpm")
        if (breathing) BigStat(tr("Vlna tepu", "Heart wave"), snap.live?.let { fmt.number(it.swingBpm, 0) } ?: "–", "bpm")
        if (breathing) BigStat("HRV", snap.rmssdMs?.let { fmt.number(it, 0) } ?: "–", "ms")
    }
    if (snap.curve.size > 2) HeartCurve(snap, now, Modifier.fillMaxWidth().height(96.dp).padding(top = 8.dp))
    if (breathing) LiveVerdict(snap)
    when {
        snap.silent && breathing -> WarningLine(
            tr("Údery teď nechodí. Dýchejte dál, výsledek se spočítá z toho, co přišlo.", "No beats are arriving now. Keep breathing, the result is calculated from what has arrived."),
        )
        snap.silent -> WarningLine(
            tr("Tep zatím nechodí. Zkontrolujte, že pás nebo hodinky dobře sedí.", "No heart rate yet. Check that the strap or watch fits well."),
        )
        snap.noRrWarning -> WarningLine(
            tr("Zařízení zatím posílá jen tep, bez časů mezi údery. Když nepřijdou, cvičení skončí.", "The device sends only heart rate so far, without the times between beats. If they do not arrive, the exercise ends."),
        )
    }
    Spacer(Modifier.height(10.dp))
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (snap.phase == BreathingPhase.REST) Button(onClick = onSkipRest) { Text(tr("Přeskočit klid", "Skip the rest")) }
        if (breathing) Button(onClick = onFinish) { Text(tr("Ukončit a vyhodnotit", "Stop and evaluate")) }
        OutlinedButton(onClick = onCancel) { Text(tr("Zrušit", "Cancel")) }
    }
    if (snap.phase == BreathingPhase.REST) ButtonNote(tr("Bez klidu nepůjde srovnat HRV před cvičením a při něm.", "Without the rest, HRV before and during the exercise cannot be compared."))
}

@Suppress("FunctionNaming") // Composable funkce se píší s velkým písmenem
@Composable
private fun PhaseTitle(snap: BreathingSnapshot, connection: HrConnectionState) {
    val left = formatMmSs(snap.phaseTotalMs - snap.phaseElapsedMs)
    val stage = BreathPace.at(snap.stages, snap.phaseElapsedMs).stage
    val title = when (snap.phase) {
        BreathingPhase.WAITING -> if (connection is HrConnectionState.Connected) tr("Čekám na první tep…", "Waiting for the first heartbeat…") else connectionLabel(connection, true)
        BreathingPhase.REST -> tr("Dýchejte normálně", "Breathe normally")
        else -> if (snap.stages.size > 1) tr("Tempo ${stage + 1} z ${snap.stages.size}", "Pace ${stage + 1} of ${snap.stages.size}") + " · " + paceText(snap.stages[stage].rate) else paceText(snap.stages[stage].rate) + tr(" za minutu", " a minute")
    }
    Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = Color.White)
    if (snap.phaseTotalMs <= 0) return
    Text(tr("Zbývá $left", "$left left"), style = MaterialTheme.typography.bodySmall, color = Muted)
    LinearProgressIndicator(
        progress = { (snap.phaseElapsedMs.toFloat() / snap.phaseTotalMs).coerceIn(0f, 1f) },
        modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
        color = if (snap.phase == BreathingPhase.REST) Muted else Glow,
    )
}

/** Kruh, který se s nádechem zvětšuje. Text uvnitř říká, co dělat, a kolik vteřin to ještě trvá. */
@Suppress("FunctionNaming") // Composable funkce se píší s velkým písmenem
@Composable
private fun BreathCircle(snap: BreathingSnapshot, now: LongState, vibration: Boolean, modifier: Modifier) {
    val breathing = snap.phase == BreathingPhase.BREATHING
    val current by rememberUpdatedState(snap)
    val moment = { BreathPace.at(current.stages, now.longValue - current.phaseStartMs) }
    val inhaling by remember(breathing) { derivedStateOf { breathing && moment().inhaling } }
    val seconds by remember(breathing) { derivedStateOf { if (breathing) (moment().sideLeftMs / 1000 + 1).toInt() else 0 } }
    val context = LocalContext.current
    LaunchedEffect(breathing, inhaling, vibration) { if (breathing && vibration) vibrate(context, if (inhaling) INHALE_MS else EXHALE_MS) }
    Box(modifier, contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize()) { drawBreath(if (breathing) moment().level.toFloat() else 0f, breathing) }
        if (breathing) {
            val side = if (inhaling) tr("Nádech", "Breathe in") else tr("Výdech", "Breathe out")
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(side, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, fontSize = 22.sp, fontWeight = FontWeight.Bold, color = Color.White, textAlign = TextAlign.Center)
                Text(seconds.toString(), Modifier.clearAndSetSemantics {}, fontSize = 34.sp, fontWeight = FontWeight.ExtraBold, color = Color.White)
            }
        } else {
            Text(
                if (snap.phase == BreathingPhase.REST) formatMmSs(snap.phaseTotalMs - snap.phaseElapsedMs) else "…",
                fontSize = 30.sp, fontWeight = FontWeight.ExtraBold, color = Color.White,
            )
        }
    }
}

private fun DrawScope.drawBreath(level: Float, active: Boolean) {
    val full = size.minDimension / 2
    val r = full * (0.42f + 0.5f * level)
    val tone = if (active) Glow else Muted
    drawCircle(tone.copy(alpha = 0.18f), full * 0.94f, style = Stroke(1.5.dp.toPx()))
    drawCircle(tone.copy(alpha = 0.10f), (r * 1.14f).coerceAtMost(full))
    drawCircle(Brush.radialGradient(listOf(tone.copy(alpha = 0.25f), tone.copy(alpha = 0.75f)), radius = r), r)
    drawCircle(tone, r, style = Stroke(2.5.dp.toPx()))
}

/** Tep za posledních 40 s a za ním tempo kruhu: je vidět, jak se srdce s dechem zvedá a klesá. */
@Suppress("FunctionNaming") // Composable funkce se píší s velkým písmenem
@Composable
private fun HeartCurve(snap: BreathingSnapshot, now: LongState, modifier: Modifier) {
    val low = snap.curve.minOf { it.second }
    val high = snap.curve.maxOf { it.second }
    val description = tr("Tep za posledních 40 sekund, od ${fmt.number(low, 0)} do ${fmt.number(high, 0)}", "Heart rate over the last 40 seconds, from ${fmt.number(low, 0)} to ${fmt.number(high, 0)}")
    Column(modifier.semantics { contentDescription = description }) {
        Canvas(Modifier.fillMaxWidth().weight(1f)) {
            val end = now.longValue
            val start = end - CHART_MS
            fun x(t: Double) = ((t - start) / CHART_MS * size.width).toFloat()
            if (snap.phase == BreathingPhase.BREATHING) drawPath(guidePath(snap, start, end, ::x), Glow.copy(alpha = 0.16f))
            val middle = (low + high) / 2
            val span = maxOf(high - low, MIN_CHART_BPM) * 1.15
            fun y(bpm: Double) = (size.height * (0.5 - (bpm - middle) / span)).toFloat()
            val line = Path()
            var last = Double.NEGATIVE_INFINITY
            snap.curve.forEach { (t, bpm) ->
                // Kde údery chybí, křivka se přeruší; spojnice by tvrdila něco, co se neměřilo.
                if (t - last > GAP_MS) line.moveTo(x(t), y(bpm)) else line.lineTo(x(t), y(bpm))
                last = t
            }
            drawPath(line, Pulse, style = Stroke(2.5.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
            snap.curve.lastOrNull()?.let { (t, bpm) -> drawCircle(Pulse, 4.dp.toPx(), Offset(x(t), y(bpm))) }
        }
    }
}

private fun DrawScope.guidePath(snap: BreathingSnapshot, start: Long, end: Long, x: (Double) -> Float): Path = Path().apply {
    val from = maxOf(start, snap.phaseStartMs)
    moveTo(x(from.toDouble()), size.height)
    for (i in 0..GUIDE_POINTS) {
        val t = from + (end - from) * i / GUIDE_POINTS
        lineTo(x(t.toDouble()), size.height * (0.95f - 0.9f * BreathPace.at(snap.stages, t - snap.phaseStartMs).level.toFloat()))
    }
    lineTo(x(end.toDouble()), size.height)
    close()
}

@Suppress("FunctionNaming") // Composable funkce se píší s velkým písmenem
@Composable
private fun LiveVerdict(snap: BreathingSnapshot) {
    val live = snap.live
    Text(
        if (live == null) tr("Ještě pár dechů a uvidíte, jak srdce odpovídá", "A few more breaths and you will see your heart's response") else followText(live.follow),
        Modifier.padding(top = 6.dp), fontWeight = FontWeight.Bold, color = if (live == null) Muted else Color.White,
    )
    if (live == null) DayNote(tr("Vlna tepu říká, o kolik se tep s každým dechem zvedne a klesne.", "The heart wave says how much your heart rate rises and falls with each breath."))
    val now = snap.rmssdMs
    val before = snap.before?.rmssdMs
    if (now != null && before != null) {
        DayNote(tr("HRV v klidu před cvičením ${fmt.number(before, 0)} ms, teď ${fmt.number(now, 0)} ms", "HRV at rest before the exercise ${fmt.number(before, 0)} ms, now ${fmt.number(now, 0)} ms"))
    }
}

private const val GUIDE_POINTS = 120
private const val GAP_MS = 2_200.0
private const val INHALE_MS = 220L
private const val EXHALE_MS = 70L

private fun vibrate(context: Context, ms: Long) {
    runCatchingCancellable { context.getSystemService(Vibrator::class.java)?.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE)) }
}
