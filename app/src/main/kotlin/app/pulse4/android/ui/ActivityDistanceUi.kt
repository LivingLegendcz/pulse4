@file:Suppress("FunctionNaming") // Composable funkce se píší s velkým písmenem

package app.pulse4.android.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import app.pulse4.analytics.DistanceEstimate
import app.pulse4.android.R
import app.pulse4.android.data.ActivitySummaryRow
import app.pulse4.android.di.ActivityEditing
import app.pulse4.android.di.DistanceChange
import app.pulse4.android.di.ServiceLocator
import app.pulse4.domain.Activity
import app.pulse4.domain.ActivityKind
import app.pulse4.domain.DistanceFrom
import app.pulse4.domain.MetricType
import app.pulse4.domain.Sport
import app.pulse4.domain.TrackPoint
import app.pulse4.domain.durationS
import java.time.Instant
import java.time.ZoneId
import kotlin.math.roundToInt

private const val KMH = 3.6
private const val MIN_KMH = 1f
private const val MAX_KMH = 40f
private const val MAX_DIGITS = 5
private const val MAX_METERS = 1_000_000.0

/** Nejvíc tolika posledních aktivit od každého sportu stačí; víc už odhad nemění, jen ho zdržuje. */
private const val HISTORY = 40

/** Délky okruhů, které se nabídnou u daného druhu. */
private fun circuits(sport: Sport, kind: ActivityKind?): List<Pair<Int, Int>> = when {
    kind?.key == "skating" -> listOf(150 to R.string.distance_rink, 400 to R.string.distance_oval)
    sport == Sport.SWIMMING -> listOf(25 to R.string.distance_pool, 50 to R.string.distance_pool)
    sport == Sport.CYCLING -> listOf(250 to R.string.distance_track)
    else -> listOf(200 to R.string.distance_hall, 400 to R.string.distance_stadium)
}

internal object DistanceLoader {
    fun options(sl: ServiceLocator, a: Activity, sport: Sport, kind: ActivityKind?, track: List<TrackPoint>): DistanceEstimate.Options {
        val day = Instant.ofEpochMilli(a.startUtcMs).atZone(ZoneId.of(a.zoneId)).toLocalDate()
        val resting = sl.db.observations().latest(MetricType.RESTING_HEART_RATE.name)?.value?.roundToInt()
        val known = sl.db.activities().allSummariesNow().filter { (it.distanceM ?: 0.0) > 0.0 }
        fun of(s: Sport, same: (ActivitySummaryRow) -> Boolean = { true }) = known.filter { it.sport == s.name && same(it) }.take(HISTORY)
        val rows = of(sport) { kind == null || it.kind()?.key == kind.key } + of(Sport.RUNNING) + of(Sport.WALKING)
        val history = rows.distinctBy { it.id }.mapNotNull { row -> sl.db.activities().get(row.id)?.let { ActivityEditing.activity(it.json) } }
        return DistanceEstimate.options(a, sport, kind, track, history, DistanceEstimate.Person(resting, sl.settings.hrMaxReference(day)?.bpm))
    }

    private fun key(sport: Sport, kind: ActivityKind?) = "distance.circuit.${kind?.key ?: sport.name}"
    fun circuit(sl: ServiceLocator, sport: Sport, kind: ActivityKind?): String = sl.settings.getRaw(key(sport, kind)).orEmpty()
    fun keepCircuit(sl: ServiceLocator, sport: Sport, kind: ActivityKind?, meters: String) = sl.settings.put(key(sport, kind), meters)
}

/** Řádek v úpravě aktivity: co je spočítané a tlačítko, které vzdálenost spočítá nebo odebere. */
@Composable
internal fun DistanceField(a: Activity, chosen: DistanceChange?, onCount: () -> Unit, onRemove: () -> Unit) {
    val from = if (chosen != null) chosen.from else a.distanceFrom
    val meters = if (chosen != null) chosen.meters else a.distanceM
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(stringResource(R.string.edit_distance), style = MaterialTheme.typography.labelMedium, color = EditDialogMuted)
        if (from != null) {
            Text("${fmt.km(meters, estimated = true)} · ${stringResource(from.label)}", fontWeight = FontWeight.Bold, color = Color.White)
        }
        WithNote(stringResource(R.string.distance_open_note)) {
            OutlinedButton(onCount, Modifier.fillMaxWidth()) { Text(stringResource(if (from == null) R.string.distance_open else R.string.distance_again)) }
        }
        if (from != null) TextButton(onRemove) { Text(stringResource(R.string.distance_remove)) }
    }
}

internal val DistanceFrom.label: Int get() = when (this) {
    DistanceFrom.LAPS -> R.string.distance_from_laps
    DistanceFrom.STEPS -> R.string.distance_from_steps
    DistanceFrom.PULSE -> R.string.distance_from_pulse
    DistanceFrom.SPEED -> R.string.distance_from_speed
}

/** Výpočet vzdálenosti; nic neukládá, výsledek se vrací do úpravy aktivity. */
@Composable
internal fun DistanceDialog(
    sl: ServiceLocator, a: Activity, sport: Sport, kind: ActivityKind?, track: List<TrackPoint>, onDismiss: () -> Unit, onUse: (DistanceChange) -> Unit,
) {
    val loaded by io(Triple(a.id, sport, kind?.key)) { DistanceLoader.options(sl, a, sport, kind, track) to DistanceLoader.circuit(sl, sport, kind) }
    val title = stringResource(R.string.distance_title)
    val data = loaded
    if (data == null) {
        EditDialog(title, stringResource(R.string.distance_use), false, onDismiss, {}) { Text(stringResource(R.string.distance_counting)) }
        return
    }
    val (options, lastCircuit) = data
    val ways = options.guesses.map { it.from } + listOf(DistanceFrom.LAPS, DistanceFrom.SPEED)
    // Kola zapsaná hodinkami a už jednou zadaný okruh dají přesnější výsledek než jakýkoli odhad.
    var way by rememberSaveable { mutableStateOf(if (options.laps != null && lastCircuit.isNotEmpty()) DistanceFrom.LAPS else ways.first()) }
    var laps by rememberSaveable { mutableStateOf(options.laps?.toString().orEmpty()) }
    var circuit by rememberSaveable { mutableStateOf(lastCircuit) }
    var kmh by rememberSaveable { mutableStateOf((options.speedMps * KMH).toFloat().coerceIn(MIN_KMH, MAX_KMH)) }
    val guess = options.guesses.firstOrNull { it.from == way }
    val meters = when (way) {
        DistanceFrom.LAPS -> (laps.toIntOrNull() ?: 0) * (circuit.toIntOrNull() ?: 0).toDouble()
        DistanceFrom.SPEED -> kmh / KMH * a.durationS
        else -> guess?.distanceM ?: 0.0
    }
    val use = {
        if (way == DistanceFrom.LAPS) DistanceLoader.keepCircuit(sl, sport, kind, circuit)
        onUse(DistanceChange(meters, way))
    }
    EditDialog(title, stringResource(R.string.distance_use), meters > 0.0 && meters < MAX_METERS, onDismiss, use) {
        Chips(stringResource(R.string.distance_way), ways.map { it to stringResource(it.label) }, way) { picked ->
            // Ruční rychlost začíná tam, kde skončil odhad, aby ho šlo jen doladit.
            if (picked == DistanceFrom.SPEED && guess != null) kmh = (guess.distanceM / a.durationS * KMH).toFloat().coerceIn(MIN_KMH, MAX_KMH)
            way = picked
        }
        when (way) {
            DistanceFrom.LAPS -> Laps(laps, circuit, circuits(sport, kind), options.laps, { laps = it }, { circuit = it })
            DistanceFrom.SPEED -> Speed(kmh) { kmh = it }
            else -> if (guess != null) Text(reason(guess))
        }
        if (meters > 0.0) {
            Column {
                Text(fmt.km(meters, estimated = true), style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Black, color = Color.White)
                val average = stringResource(R.string.distance_average, fmt.speed(meters / a.durationS))
                val range = guess?.let { stringResource(R.string.distance_range, short(it.lowM), short(it.highM)) }
                Text(listOfNotNull(range, average).joinToString(" "), style = MaterialTheme.typography.bodySmall, color = EditDialogMuted)
            }
        }
        val learned = guess?.own?.let { if (it > 0) pluralStringResource(R.plurals.distance_own, it, it) else stringResource(R.string.distance_learn) }
        if (learned != null) Text(learned, style = MaterialTheme.typography.bodySmall, color = EditDialogMuted)
    }
}

private fun short(m: Double) = "${fmt.number(fmt.convertDistanceKm(m), 1)} ${fmt.distanceUnit()}"

@Composable
private fun reason(g: DistanceEstimate.Guess): String = g.steps?.let { stringResource(R.string.distance_why_steps, fmt.grouped(it.toLong()), fmt.stride(g.stepM)) }
    ?: stringResource(R.string.distance_why_pulse)

@Composable
private fun Laps(laps: String, circuit: String, usual: List<Pair<Int, Int>>, counted: Int?, onLaps: (String) -> Unit, onCircuit: (String) -> Unit) {
    fun digits(text: String) = text.filter(Char::isDigit).take(MAX_DIGITS)
    val number = KeyboardOptions(keyboardType = KeyboardType.Number)
    OutlinedTextField(laps, { onLaps(digits(it)) }, Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.distance_laps)) }, singleLine = true, keyboardOptions = number)
    if (counted != null) ButtonNote(stringResource(R.string.distance_laps_watch, counted))
    OutlinedTextField(circuit, { onCircuit(digits(it)) }, Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.distance_circuit)) }, singleLine = true, keyboardOptions = number)
    Chips(stringResource(R.string.distance_usual), usual.map { (m, name) -> m.toString() to stringResource(name, m) }, circuit, onCircuit)
}

@Composable
private fun Speed(kmh: Float, onChange: (Float) -> Unit) {
    val name = stringResource(R.string.distance_speed)
    val value = fmt.speed(kmh / KMH)
    Column {
        Text(name, style = MaterialTheme.typography.labelMedium, color = EditDialogMuted)
        Text(value, fontWeight = FontWeight.Bold, color = Color.White)
        Slider(kmh, onChange, Modifier.semantics { contentDescription = "$name $value" }, valueRange = MIN_KMH..MAX_KMH)
    }
}
