package app.pulse4.android.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.pulse4.physio.HrRecovery
import app.pulse4.physio.HrRecoveryRecord
import kotlin.math.abs

private val Grid = Color(0xFF232A3B)
private val Surface = Color(0xFF131722)
private val Label = TextStyle(color = Color(0xFF94A3B8), fontSize = 11.sp)
internal val UsualCurve = Color(0xFF94A3B8)
private const val STEP_BPM = 20

/** Místo na popisky: vlevo hodnoty, dole čas. */
private class Plot(scope: DrawScope, measurer: TextMeasurer, widest: String) {
    val left = measurer.measure(widest, Label).size.width + with(scope) { 8.dp.toPx() }
    val bottom = scope.size.height - measurer.measure(widest, Label).size.height - with(scope) { 4.dp.toPx() }
    val top = measurer.measure(widest, Label).size.height / 2f
    val right = scope.size.width - with(scope) { 8.dp.toPx() }
    fun x(part: Float) = left + part * (right - left)
    fun y(value: Int, low: Int, high: Int) = bottom - (value - low).toFloat() / (high - low) * (bottom - top)
}

private fun DrawScope.valueLines(plot: Plot, measurer: TextMeasurer, low: Int, high: Int) {
    for (v in low..high step maxOf(STEP_BPM, (high - low) / 4 / 10 * 10)) {
        val y = plot.y(v, low, high)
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
    val low = values.min() / STEP_BPM * STEP_BPM
    val high = (values.max() + STEP_BPM - 1) / STEP_BPM * STEP_BPM
    val measurer = rememberTextMeasurer()
    val span = (HrRecoveryRecord.CURVE_TO_S - HrRecoveryRecord.CURVE_FROM_S).toFloat()
    Canvas(Modifier.fillMaxWidth().height(160.dp).padding(top = 8.dp).semantics { contentDescription = description }) {
        val plot = Plot(this, measurer, "000")
        fun x(s: Int) = plot.x((s - HrRecoveryRecord.CURVE_FROM_S) / span)
        valueLines(plot, measurer, low, maxOf(high, low + STEP_BPM))
        for (s in listOf(0, 60, 120)) {
            drawLine(Grid, Offset(x(s), plot.top), Offset(x(s), plot.bottom), 1.dp.toPx())
            timeLabel(plot, measurer, if (s == 0) "0" else "${s / 60} min", x(s))
        }
        fun line(points: List<Int?>, c: Color, stroke: Stroke) {
            val path = Path()
            var open = false
            points.forEachIndexed { i, v ->
                if (v == null) return@forEachIndexed
                val at = Offset(x(HrRecoveryRecord.CURVE_FROM_S + i * HrRecoveryRecord.CURVE_STEP_S), plot.y(v, low, maxOf(high, low + STEP_BPM)))
                if (open) path.lineTo(at.x, at.y) else path.moveTo(at.x, at.y)
                open = true
            }
            drawPath(path, c, style = stroke)
        }
        line(usual, UsualCurve, Stroke(2.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(5.dp.toPx(), 5.dp.toPx()))))
        line(curve, color, Stroke(2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
    }
}

/** Každé měření je jeden bod, [selected] je zvýrazněný; klepnutí vybere nejbližší. */
@Suppress("FunctionNaming") // Composable funkce se píší s velkým písmenem
@Composable
internal fun RecoveryHistoryChart(
    items: List<HrRecovery>, selected: HrRecovery?, color: Color, description: String, dateLabel: (Long) -> String, onSelect: (HrRecovery) -> Unit,
) {
    if (items.size < 2) return
    val measurer = rememberTextMeasurer()
    val from = items.minOf { it.atMs }
    val span = (items.maxOf { it.atMs } - from).coerceAtLeast(1).toFloat()
    val high = (items.maxOf { it.drop } + STEP_BPM - 1) / STEP_BPM * STEP_BPM
    Canvas(
        Modifier.fillMaxWidth().height(170.dp).padding(top = 8.dp).semantics { contentDescription = description }.pointerInput(items) {
            detectTapGestures { tap ->
                val inset = 24.dp.toPx()
                val at = from + ((tap.x - inset) / (size.width - inset)).coerceIn(0f, 1f) * span
                onSelect(items.minBy { abs(it.atMs - at) })
            }
        },
    ) {
        val plot = Plot(this, measurer, "00")
        valueLines(plot, measurer, 0, high)
        val dot = 4.dp.toPx()
        fun place(r: HrRecovery) = Offset((plot.left + dot) + (r.atMs - from) / span * (plot.right - plot.left - dot), plot.y(r.drop, 0, high))
        timeLabel(plot, measurer, dateLabel(from), plot.left)
        timeLabel(plot, measurer, dateLabel(items.maxOf { it.atMs }), plot.right)
        selected?.let { drawLine(UsualCurve, Offset(place(it).x, plot.top), Offset(place(it).x, plot.bottom), 1.dp.toPx()) }
        items.forEach { r ->
            val chosen = r == selected
            drawCircle(Surface, (if (chosen) 9 else 6).dp.toPx(), place(r))
            drawCircle(if (chosen) Color.White else color, if (chosen) 7.dp.toPx() else dot, place(r))
            if (chosen) drawCircle(color, dot, place(r))
        }
    }
}
