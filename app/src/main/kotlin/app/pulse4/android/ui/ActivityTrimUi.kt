@file:Suppress("FunctionNaming") // Composable funkce se píší s velkým písmenem

package app.pulse4.android.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RangeSlider
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.pulse4.analytics.ActivityTrim
import app.pulse4.analytics.Downsample
import app.pulse4.android.R
import app.pulse4.domain.Activity
import app.pulse4.domain.TrackPoint
import app.pulse4.domain.TrimWindow
import kotlinx.coroutines.launch

private val Curve = Color(0xFFFB7185)
private val CutAway = Color(0xCC0A101B)
private const val STEP_S = 10f

/** Menší rozdíl by se v souhrnu z Garminu nedal poznat. */
private const val SMALLEST_CUT_S = 5f
private const val MS_PER_S = 1000L
private const val CURVE_BUCKETS = 120

/** Výběr části, která z aktivity zůstane: křivka tepu (nebo rychlosti), posuvník se dvěma konci a doladění po 10 s. */
@Composable
internal fun ActivityTrimDialog(
    activity: Activity,
    track: List<TrackPoint>,
    inGarmin: Boolean,
    onDismiss: () -> Unit,
    onTrim: suspend (TrimWindow) -> Boolean,
) {
    val startMs = track.first().tMs
    val lengthS = (track.last().tMs - startMs) / MS_PER_S.toFloat()
    val shortest = ActivityTrim.MIN_KEPT_MS / MS_PER_S.toFloat()
    var from by rememberSaveable { mutableStateOf(0f) }
    var to by rememberSaveable { mutableStateOf(lengthS) }
    var saving by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    fun window() = TrimWindow(
        startMs + (from * MS_PER_S).toLong(),
        if (to >= lengthS) track.last().tMs else startMs + (to * MS_PER_S).toLong(),
    )
    val result = remember(from, to) { ActivityTrim.apply(activity, track, window())?.activity }
    val changed = from + (lengthS - to) >= SMALLEST_CUT_S
    fun set(newFrom: Float, newTo: Float) {
        if (newTo - newFrom < shortest) return
        from = newFrom.coerceAtLeast(0f)
        to = newTo.coerceAtMost(lengthS)
    }
    val trim: () -> Unit = {
        saving = true
        scope.launch {
            failed = !onTrim(window())
            saving = false
        }
    }
    EditDialog(stringResource(R.string.trim_title), stringResource(R.string.trim_do), changed && result != null && !saving, onDismiss, trim) {
        Text(stringResource(R.string.trim_keep))
        TrimCurve(track, from / lengthS, to / lengthS)
        val label = stringResource(R.string.trim_title)
        RangeSlider(
            value = from..to,
            onValueChange = { set(it.start, it.endInclusive) },
            valueRange = 0f..lengthS,
            modifier = Modifier.semantics { contentDescription = label },
        )
        FitColumns(Modifier.fillMaxWidth()) {
            Edge(stringResource(R.string.trim_start), from) { set(from + it, to) }
            Edge(stringResource(R.string.trim_end), to) { set(from, to + it) }
        }
        result?.let {
            val time = fmt.duration(it.totalTimeS)
            val distance = it.distanceM?.takeIf { m -> m > 0.0 }
            Text(
                if (distance != null) stringResource(R.string.trim_result, fmt.km(distance), time) else stringResource(R.string.trim_result_time, time),
                fontWeight = FontWeight.Bold, color = Color.White,
            )
        }
        Text(stringResource(R.string.trim_note), style = MaterialTheme.typography.bodySmall, color = EditDialogMuted)
        if (inGarmin) Text(stringResource(R.string.trim_garmin_note), style = MaterialTheme.typography.bodySmall, color = EditDialogMuted)
        if (failed) Text(stringResource(R.string.edit_failed), style = MaterialTheme.typography.bodySmall, color = Curve)
    }
}

/** Čas jednoho konce od začátku záznamu a jemný posun. */
@Composable
private fun Edge(title: String, atS: Float, move: (Float) -> Unit) {
    Column {
        Text(title, style = MaterialTheme.typography.labelMedium, color = EditDialogMuted)
        Text(fmt.duration(atS.toDouble()), fontWeight = FontWeight.Bold, color = Color.White)
        Row {
            val earlier = "$title: " + stringResource(R.string.trim_earlier)
            val later = "$title: " + stringResource(R.string.trim_later)
            TextButton(onClick = { move(-STEP_S) }, modifier = Modifier.semantics { contentDescription = earlier }) { Text("−10 s") }
            TextButton(onClick = { move(STEP_S) }, modifier = Modifier.semantics { contentDescription = later }) { Text("+10 s") }
        }
    }
}

@Composable
private fun TrimCurve(track: List<TrackPoint>, from: Float, to: Float) {
    val curve = remember(track) {
        val heart = track.map { it.tMs to it.heartRate?.toDouble() }
        val values = if (heart.count { it.second != null } > 1) heart else track.map { it.tMs to it.speedMps }
        Downsample.minMax(values, CURVE_BUCKETS)
    }
    if (curve.size < 2) return
    val low = curve.minOf { it.second }
    val span = (curve.maxOf { it.second } - low).takeIf { it > 0.0 } ?: 1.0
    val first = track.first().tMs
    val length = (track.last().tMs - first).toFloat()
    Canvas(Modifier.fillMaxWidth().height(72.dp)) {
        val path = Path()
        curve.forEachIndexed { i, (t, v) ->
            val x = (t - first) / length * size.width
            val y = size.height * (1f - ((v - low) / span).toFloat())
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        drawPath(path, Curve, style = Stroke(2.dp.toPx()))
        drawRect(CutAway, Offset.Zero, Size(from * size.width, size.height))
        drawRect(CutAway, Offset(to * size.width, 0f), Size((1f - to) * size.width, size.height))
    }
}
