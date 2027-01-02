package app.pulse4.android.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.pulse4.domain.MetricObservation
import app.pulse4.domain.MorningHrvDay
import app.pulse4.domain.Quality
import app.pulse4.domain.tr
import app.pulse4.physio.HrRecoveryRecord
import app.pulse4.physio.MorningHrvTrend
import app.pulse4.ui.ValueAxis
import app.pulse4.ui.dates
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

private val Grid = Color(0xFF232A3B)
private val Surface = Color(0xFF131722)
private val Label = TextStyle(color = Color(0xFF94A3B8), fontSize = 11.sp)
/** Průměr leží přes body, proto je světlejší odstín téže barvy. */
private val HrvAverage = Color(0xFF5EEAD4)
internal val UsualCurve = Color(0xFF94A3B8)
private const val DAY_MS = 86_400_000L

/** Nad tolik bodů se v grafu kreslí drobnější tečky, aby se neslily. */
private const val MANY_POINTS = 40

/** Místo na popisky: vlevo hodnoty, dole čas. Počítá se stejně při kreslení i při klepnutí. */
private class Plot(density: Density, width: Float, height: Float, measurer: TextMeasurer, widest: String) {
    private val label = measurer.measure(widest, Label).size
    val left = label.width + with(density) { 8.dp.toPx() }
    val bottom = height - label.height - with(density) { 4.dp.toPx() }
    val top = label.height / 2f
    val right = width - with(density) { 8.dp.toPx() }
    fun x(part: Float) = left + part * (right - left)
    fun y(part: Float) = bottom - part * (bottom - top)
}

private fun DrawScope.valueLines(plot: Plot, measurer: TextMeasurer, axis: ValueAxis) {
    for (v in axis.lines) {
        val y = plot.y(axis.part(v.toDouble()))
        drawLine(Grid, Offset(plot.left, y), Offset(plot.right, y), 1.dp.toPx())
        val text = measurer.measure("$v", Label)
        drawText(text, topLeft = Offset(0f, y - text.size.height / 2f))
    }
}

private fun DrawScope.timeLabel(plot: Plot, measurer: TextMeasurer, text: String, x: Float) {
    val t = measurer.measure(text, Label)
    drawText(t, topLeft = Offset((x - t.size.width / 2f).coerceIn(plot.left, size.width - t.size.width), size.height - t.size.height))
}

/** Tep od konce zátěže do dvou minut; čárkovaně, jak klesá obvykle. Svislá čára je konec zátěže a první minuta. */
@Suppress("FunctionNaming") // Composable funkce se píší s velkým písmenem
@Composable
internal fun RecoveryCurveChart(curve: List<Int?>, usual: List<Int?>, color: Color, description: String) {
    val values = (curve + usual).filterNotNull()
    if (values.size < 2) return
    val axis = ValueAxis.of(values.map { it.toDouble() })
    val measurer = rememberTextMeasurer()
    val span = (HrRecoveryRecord.CURVE_TO_S - HrRecoveryRecord.CURVE_FROM_S).toFloat()
    Canvas(Modifier.fillMaxWidth().height(160.dp).padding(top = 8.dp).semantics { contentDescription = description }) {
        val plot = Plot(this, size.width, size.height, measurer, "000")
        fun x(s: Int) = plot.x((s - HrRecoveryRecord.CURVE_FROM_S) / span)
        valueLines(plot, measurer, axis)
        for (s in listOf(0, 60, 120)) {
            drawLine(Grid, Offset(x(s), plot.top), Offset(x(s), plot.bottom), 1.dp.toPx())
            timeLabel(plot, measurer, if (s == 0) "0" else "${s / 60} min", x(s))
        }
        fun line(points: List<Int?>, c: Color, stroke: Stroke) {
            val path = Path()
            var open = false
            points.forEachIndexed { i, v ->
                if (v == null) return@forEachIndexed
                val at = Offset(x(HrRecoveryRecord.CURVE_FROM_S + i * HrRecoveryRecord.CURVE_STEP_S), plot.y(axis.part(v.toDouble())))
                if (open) path.lineTo(at.x, at.y) else path.moveTo(at.x, at.y)
                open = true
            }
            drawPath(path, c, style = stroke)
        }
        line(usual, UsualCurve, Stroke(2.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(5.dp.toPx(), 5.dp.toPx()))))
        line(curve, color, Stroke(2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
    }
}

/** Jak bod v grafu vypadá: [side] je dutý (jiné podmínky měření), [rough] šedý (méně přesný); platit může obojí. */
internal data class PointLook(val side: Boolean = false, val rough: Boolean = false)

/** Jedno měření v grafu; [low] a [high] jsou krajní hodnoty během něj. */
internal data class MeasurePoint(val atMs: Long, val value: Double, val low: Double? = null, val high: Double? = null, val look: PointLook = PointLook())

/** Popisky krajů časové osy; měření z jednoho dne se liší jen hodinou. */
private fun edgeLabel(ms: Long, sameDay: Boolean, zone: ZoneId): String =
    (if (sameDay) dates("d. M. H:mm", "MMM d, HH:mm") else dates("d. M. yyyy", "MMM d, yyyy")).format(Instant.ofEpochMilli(ms).atZone(zone))

private fun localDay(ms: Long, zone: ZoneId) = Instant.ofEpochMilli(ms).atZone(zone).toLocalDate()

/**
 * Historie měření: každé je jeden bod, body se schválně nespojují. [lines] jsou vypočtené průměry, [band] osobní pásmo.
 * Klepnutí vybere nejbližší měření.
 */
@Suppress("FunctionNaming") // Composable funkce se píší s velkým písmenem
@Composable
internal fun MeasurementChart(
    points: List<MeasurePoint>, selectedMs: Long?, color: Color, description: String, zone: ZoneId, onSelect: (Long) -> Unit,
    fromZero: Boolean = false, limit: Int? = null, lineColor: Color = color, lines: List<List<Pair<Long, Double>>> = emptyList(), band: ClosedRange<Double>? = null,
) {
    if (points.size < 2) return
    val measurer = rememberTextMeasurer()
    val axis = remember(points, lines, band) {
        ValueAxis.of(points.flatMap { listOfNotNull(it.value, it.low, it.high) } + lines.flatten().map { it.second } + listOfNotNull(band?.start, band?.endInclusive), fromZero, limit)
    }
    val from = points.minOf { it.atMs }
    val to = points.maxOf { it.atMs }
    val sameDay = localDay(from, zone) == localDay(to, zone)
    fun Density.at(plot: Plot, ms: Long, value: Double): Offset {
        val inset = 6.dp.toPx()
        return Offset(plot.left + inset + (ms - from).toFloat() / (to - from).coerceAtLeast(1) * (plot.right - plot.left - 2 * inset), plot.y(axis.part(value)))
    }
    val pick by rememberUpdatedState(onSelect)
    Canvas(
        Modifier.fillMaxWidth().height(170.dp).padding(top = 8.dp).semantics { contentDescription = description }.pointerInput(points, axis) {
            detectTapGestures { tap ->
                val plot = Plot(this, size.width.toFloat(), size.height.toFloat(), measurer, "${axis.high}")
                pick(points.minBy { (at(plot, it.atMs, it.value) - tap).getDistanceSquared() }.atMs)
            }
        },
    ) {
        val plot = Plot(this, size.width, size.height, measurer, "${axis.high}")
        band?.let {
            val top = plot.y(axis.part(it.endInclusive))
            drawRect(color.copy(alpha = BAND_ALPHA), Offset(plot.left, top), Size(plot.right - plot.left, plot.y(axis.part(it.start)) - top))
        }
        valueLines(plot, measurer, axis)
        timeLabel(plot, measurer, edgeLabel(from, sameDay, zone), plot.left)
        timeLabel(plot, measurer, edgeLabel(to, sameDay, zone), plot.right)
        points.find { it.atMs == selectedMs }?.let { s -> at(plot, s.atMs, s.value).let { drawLine(UsualCurve, Offset(it.x, plot.top), Offset(it.x, plot.bottom), 1.dp.toPx()) } }
        val dot = (if (points.size > MANY_POINTS) 2.5f else 4f).dp.toPx()
        // Vybraný bod se kreslí poslední, aby ho sousední nezakryly.
        points.sortedBy { it.atMs == selectedMs }.forEach { p -> measurePoint(p, at(plot, p.atMs, p.value), p.low?.let { at(plot, p.atMs, it).y }, p.high?.let { at(plot, p.atMs, it).y }, dot, color, p.atMs == selectedMs) }
        lines.forEach { line ->
            val path = Path()
            line.forEachIndexed { i, (ms, value) -> at(plot, ms, value).let { if (i == 0) path.moveTo(it.x, it.y) else path.lineTo(it.x, it.y) } }
            drawPath(path, lineColor, style = Stroke(2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
    }
}

private const val BAND_ALPHA = 0.22f
private const val RANGE_ALPHA = 0.45f

private fun DrawScope.measurePoint(p: MeasurePoint, at: Offset, lowY: Float?, highY: Float?, dot: Float, color: Color, chosen: Boolean) {
    if (lowY != null && highY != null) drawLine(color.copy(alpha = RANGE_ALPHA), Offset(at.x, lowY), Offset(at.x, highY), dot, StrokeCap.Round)
    if (chosen) drawCircle(Color.White, dot + 5.dp.toPx(), at)
    drawCircle(Surface, dot + 2.dp.toPx(), at)
    pointMark(p.look, at, dot, color)
}

private fun DrawScope.pointMark(look: PointLook, at: Offset, dot: Float, color: Color) {
    val ink = if (look.rough) UsualCurve else color
    if (look.side) drawCircle(ink, dot - 1.dp.toPx(), at, style = Stroke(2.dp.toPx())) else drawCircle(ink, dot, at)
}

/** Značka v legendě vypadá stejně jako v grafu. */
internal sealed interface LegendMark {
    data class Point(val look: PointLook) : LegendMark
    data object Line : LegendMark
    data object Band : LegendMark
    data object Range : LegendMark
}

@Suppress("FunctionNaming") // Composable funkce se píší s velkým písmenem
@Composable
internal fun ChartLegend(entries: List<Triple<LegendMark, Color, String>>) = FlowRow(
    Modifier.padding(vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(16.dp), verticalArrangement = Arrangement.spacedBy(2.dp),
) {
    entries.forEach { (mark, color, label) ->
        Row(verticalAlignment = Alignment.CenterVertically) {
            Canvas(Modifier.size(14.dp)) {
                when (mark) {
                    is LegendMark.Point -> pointMark(mark.look, center, 4.dp.toPx(), color)
                    LegendMark.Line -> drawLine(color, Offset(0f, center.y), Offset(size.width, center.y), 2.dp.toPx())
                    LegendMark.Band -> drawRect(color.copy(alpha = BAND_ALPHA * 2))
                    LegendMark.Range -> drawLine(color.copy(alpha = RANGE_ALPHA), Offset(center.x, 2.dp.toPx()), Offset(center.x, size.height - 2.dp.toPx()), 4.dp.toPx(), StrokeCap.Round)
                }
            }
            Text(label, Modifier.padding(start = 6.dp), style = MaterialTheme.typography.labelMedium, color = UsualCurve)
        }
    }
}

/**
 * Vývoj HRV z vlastních měření. Porovnávat jdou jen ranní, proto průměr i pásmo vycházejí jen z nich ([MorningHrvTrend])
 * a měření z jiné denní doby je dutý bod. [all] je celá historie, ze které se počítá pásmo, [shown] jen zobrazené období.
 */
@Suppress("FunctionNaming") // Composable funkce se píší s velkým písmenem
@Composable
internal fun HrvChart(shown: List<MetricObservation>, all: List<MetricObservation>, selectedMs: Long?, zone: ZoneId, today: LocalDate, onSelect: (Long) -> Unit) {
    if (shown.size < 2) return
    val color = MetricPalette.HrvMorning
    val points = remember(shown) {
        shown.map { MeasurePoint(it.startUtcMs, it.value, look = PointLook(side = !MorningHrvDay.isMorning(it), rough = it.quality != Quality.OK)) }
    }
    val mornings = shown.any(MorningHrvDay::isMorning)
    val from = shown.minOf { it.startUtcMs }
    val lines = remember(all, from, zone) { weeklyAverageLines(all, zone).map { line -> line.filter { it.first >= from } }.filter { it.size > 1 } }
    val trend = remember(all, today, zone) { MorningHrvTrend.evaluate(MorningHrvTrend.dailyValues(all, zone), today) }
    val band = trend.normalLowMs?.let { low -> trend.normalHighMs?.let { low..it } }?.takeIf { mornings }
    MeasurementChart(points, selectedMs, color, tr("Graf HRV, ${points.size} měření", "HRV chart, ${points.size} measurements"), zone, onSelect, lineColor = HrvAverage, lines = lines, band = band)
    ChartLegend(
        listOfNotNull(
            Triple(LegendMark.Point(PointLook()), color, tr("Ráno", "Morning")).takeIf { mornings },
            Triple(LegendMark.Point(PointLook(side = true)), color, tr("Jindy než ráno", "Other time of day")).takeIf { points.any { it.look.side } },
            Triple(LegendMark.Point(PointLook(rough = true)), color, tr("Šedě méně přesné", "Gray: less accurate")).takeIf { points.any { it.look.rough } },
            Triple(LegendMark.Line, HrvAverage, tr("Ranní průměr za 7 dní", "7-day morning average")).takeIf { lines.isNotEmpty() },
            Triple(LegendMark.Band, color, tr("Obvyklé pásmo průměru", "Usual range of the average")).takeIf { band != null },
        ),
    )
    if (!shown.all(MorningHrvDay::isMorning)) {
        DayNote(tr("HRV se během dne mění. Srovnávejte hlavně ranní měření.", "HRV changes during the day. Compare mainly morning measurements."))
    }
}

/** Čáry sedmidenního průměru; přes víc než týden bez měření se nespojuje. */
private fun weeklyAverageLines(all: List<MetricObservation>, zone: ZoneId): List<List<Pair<Long, Double>>> {
    val samples = MorningHrvTrend.dailySamples(all, zone)
    val lines = mutableListOf<MutableList<Pair<Long, Double>>>()
    MorningHrvTrend.rollingAverages(samples.mapValues { it.value.value }).forEach { (day, average) ->
        val ms = samples.getValue(day).startUtcMs
        if (ms - (lines.lastOrNull()?.last()?.first ?: 0L) > 7 * DAY_MS) lines += mutableListOf<Pair<Long, Double>>()
        lines.last() += ms to average
    }
    return lines
}
