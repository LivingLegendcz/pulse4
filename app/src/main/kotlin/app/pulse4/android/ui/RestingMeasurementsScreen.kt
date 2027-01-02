package app.pulse4.android.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.pulse4.android.data.toDomain
import app.pulse4.android.di.ServiceLocator
import app.pulse4.domain.HealthSnapshot
import app.pulse4.domain.HealthSnapshots
import app.pulse4.domain.MetricObservation
import app.pulse4.domain.MetricType
import app.pulse4.domain.MorningHrvDay
import app.pulse4.domain.Quality
import app.pulse4.domain.SnapshotReading
import app.pulse4.domain.Tr
import app.pulse4.domain.tr
import app.pulse4.physio.BreathingDetails
import app.pulse4.physio.BreathingRecord
import app.pulse4.physio.HrRecovery
import app.pulse4.physio.HrRecoveryRecord
import app.pulse4.physio.MorningHrvRecord
import app.pulse4.ui.dates
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

private val CardBg = Color(0xFF131722)
private val CardBorder = Color(0xFF232A3B)
private val Muted = Color(0xFF94A3B8)
private val Accent = Color(0xFF38BDF8)

/** Nejvýš tolik uložených řádků každého druhu se načte; jeden snímek má nejvýš dva (z hodinek a z účtu). */
private const val MAX_ROWS = 1000

/** Kolik řádků seznamu se ukáže najednou. */
private const val LIST_STEP = 8

/** Podrobnosti metrik, které měření v klidu také měří: odtud se dá otevřít jejich seznam. */
internal val RESTING_MEASUREMENT_TYPES = setOf(
    MetricType.HRV, MetricType.HRV_MORNING, MetricType.HEART_RATE, MetricType.RESTING_HEART_RATE,
    MetricType.STRESS, MetricType.RESPIRATION, MetricType.SPO2, MetricType.HEALTH_SNAPSHOT,
    MetricType.HR_RECOVERY,
)

/** Druhy krátkých měření. Každý má svou kartu s grafem, protože jejich čísla spolu srovnávat nejde. */
private enum class MeasurementKind(val type: MetricType, val title: Tr) {
    HRV(MetricType.HRV_MORNING, Tr("HRV")),
    SNAPSHOT(MetricType.HEALTH_SNAPSHOT, Tr("Zdravotní snímky", "Health Snapshots")),
    BREATHING(MetricType.BREATHING_HRV, Tr("Dýchání", "Breathing")),
    RECOVERY(MetricType.HR_RECOVERY, Tr("Pokles tepu po zátěži", "Heart rate recovery")),
}

/** Jedno krátké měření, které uživatel spustil sám. HRV obou druhů se nemíchá: snímek do ranního průměru nevstupuje. */
private sealed class RestingMeasurement(val kind: MeasurementKind, val startMs: Long) {
    class Snapshot(val data: HealthSnapshot) : RestingMeasurement(MeasurementKind.SNAPSHOT, data.startMs)
    class MorningHrv(val data: MetricObservation) : RestingMeasurement(MeasurementKind.HRV, data.startUtcMs)
    class Recovery(val data: HrRecovery) : RestingMeasurement(MeasurementKind.RECOVERY, data.atMs)
    class Breathing(val data: BreathingDetails, startMs: Long) : RestingMeasurement(MeasurementKind.BREATHING, startMs)
}

/** Hodnoty zdravotního snímku, které jdou zobrazit v grafu. */
private enum class SnapshotValue(val label: Tr, val unit: Tr, val limit: Int? = null, val read: (HealthSnapshot) -> SnapshotReading?) {
    HEART_RATE(Tr("Tep", "Heart rate"), Tr("bpm"), read = { it.heartRate }),
    HRV(Tr("HRV"), Tr("ms (RMSSD)"), read = { s -> s.rmssdMs?.let { SnapshotReading(it) } }),
    BREATHING(Tr("Dech", "Breathing"), Tr("dechů za minutu", "breaths per minute"), read = { it.respiration }),
    STRESS(Tr("Stres", "Stress"), Tr("0 až 100", "0 to 100"), limit = 100, read = { it.stress }),
    SPO2(Tr("Kyslík v krvi", "Blood oxygen"), Tr("%"), limit = 100, read = { it.spo2 }),
}

/** Jak dlouhou historii grafy ukazují. */
private enum class ShownPeriod(val label: Tr, val days: Long?) {
    MONTH(Tr("Měsíc", "Month"), 30),
    QUARTER(Tr("3 měsíce", "3 months"), 91),
    YEAR(Tr("Rok", "Year"), 365),
    ALL(Tr("Vše", "All"), null),
    ;

    /** Od nejnovějšího; když je celá historie starší, zůstane aspoň poslední měření. */
    fun of(all: List<RestingMeasurement>, nowMs: Long): List<RestingMeasurement> =
        if (days == null) all else all.filter { it.startMs >= nowMs - days * 86_400_000L }.ifEmpty { all.take(1) }
}

/** Měření pásem nebo hodinkami; „ranní“ je jen to, které se počítá jako ranní hodnota ([MorningHrvDay]). */
private fun hrvTitle(o: MetricObservation): String = if (MorningHrvDay.isMorning(o)) tr("Ranní HRV", "Morning HRV") else tr("HRV v klidu", "Resting HRV")

/** Všechna měření od nejnovějšího. */
private fun load(sl: ServiceLocator, rows: Int = MAX_ROWS): List<RestingMeasurement> {
    fun latest(type: MetricType) = sl.db.observations().latestRows(type.name, rows).map { it.toDomain() }
    val snapshots = HealthSnapshots.read(latest(MetricType.HEALTH_SNAPSHOT)).map(RestingMeasurement::Snapshot)
    val breathing = latest(MetricType.BREATHING_HRV).mapNotNull { row -> BreathingRecord.parse(row)?.let { RestingMeasurement.Breathing(it, row.startUtcMs) } }
    val recoveries = latest(MetricType.HR_RECOVERY).mapNotNull(HrRecoveryRecord::parse).map(RestingMeasurement::Recovery)
    return (snapshots + breathing + recoveries + latest(MetricType.HRV_MORNING).map(RestingMeasurement::MorningHrv)).sortedByDescending { it.startMs }
}

private fun whenText(ms: Long, zone: ZoneId): String = dates("d. M. yyyy H:mm", "MMM d, yyyy, HH:mm").format(Instant.ofEpochMilli(ms).atZone(zone))

private fun range(r: SnapshotReading, digits: Int, unit: String): String {
    val min = r.min?.let { fmt.number(it, digits) }
    val max = r.max?.let { fmt.number(it, digits) }
    val spread = if (min != null && max != null && min != max) " ($min–$max)" else ""
    return fmt.number(r.average, digits) + unit + spread
}

/**
 * Krátká měření, která uživatel spouští sám: ranní HRV, dýchání, pokles tepu a zdravotní snímky z hodinek. Mezi
 * aktivity nepatří a do tréninkové zátěže se nepočítají.
 */
@Suppress("FunctionNaming") // Composable funkce se píší s velkým písmenem
@Composable
fun RestingMeasurementsScreen(sl: ServiceLocator, onBack: () -> Unit, onOpenMorningHrv: () -> Unit, onOpenBreathing: () -> Unit, onOpenHrRecovery: () -> Unit) {
    val zone = rememberSettingsZone(sl)
    val today by rememberToday(sl)
    val revision by remember(sl) { sl.db.observations().observeRevisionSince("") }.collectAsStateWithLifecycle(initialValue = null)
    val loaded by io(revision) { load(sl) }
    var period by rememberSaveable { mutableStateOf(ShownPeriod.QUARTER) }
    LazyColumn(
        Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background),
        contentPadding = PaddingValues(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item(key = "header") { Header(onBack) }
        item(key = "morning_hrv") { MorningHrvTodayEntry(sl, dateKey = today.toString(), revision = revision, onClick = onOpenMorningHrv) }
        item(key = "breathing") { BreathingEntry(onOpenBreathing) }
        item(key = "hr_recovery") { HrRecoveryEntry(sl, today, revision, onOpenHrRecovery) }
        val measurements = loaded ?: return@LazyColumn
        if (measurements.none { it.kind == MeasurementKind.SNAPSHOT }) item(key = "how_to") { SnapshotHowTo() }
        // Dokud se všechno vejde do nejkratšího období, není z čeho vybírat.
        if (ShownPeriod.MONTH.of(measurements, System.currentTimeMillis()).size < measurements.size) item(key = "period") {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ShownPeriod.entries.forEach { p -> FilterChip(selected = p == period, onClick = { period = p }, label = { Text(p.label()) }) }
            }
        }
        items(measurements.groupBy { it.kind }.toList(), key = { (kind, _) -> kind.name }) { (kind, all) -> KindCard(kind, all, period, zone, today) }
    }
}

/** Jeden druh měření: graf, pod ním podrobnosti vybraného (jinak posledního) měření a na klepnutí celý seznam. */
@Suppress("FunctionNaming") // Composable funkce se píší s velkým písmenem
@Composable
private fun KindCard(kind: MeasurementKind, all: List<RestingMeasurement>, period: ShownPeriod, zone: ZoneId, today: LocalDate) = MeasurementCard(metricArtwork(kind.type)) {
    val shown = remember(all, period) { period.of(all, System.currentTimeMillis()) }
    var picked by rememberSaveable { mutableStateOf<Long?>(null) }
    val selected = shown.find { it.startMs == picked } ?: shown.first()
    val select = { ms: Long -> picked = ms }
    DayHeadline(kind.title())
    if (shown.size > 1) {
        when (kind) {
            MeasurementKind.HRV -> {
                DayNote("RMSSD, ms")
                HrvChart(observations(shown), observations(all), selected.startMs, zone, today, select)
            }
            MeasurementKind.SNAPSHOT -> SnapshotChart(shown.filterIsInstance<RestingMeasurement.Snapshot>().map { it.data }, selected.startMs, zone, select)
            MeasurementKind.BREATHING -> BreathingChart(shown.filterIsInstance<RestingMeasurement.Breathing>(), selected.startMs, zone, select)
            MeasurementKind.RECOVERY -> {
                DayNote(tr("Pokles za první minutu, bpm", "Fall in the first minute, bpm"))
                RecoveryHistoryChart(shown.filterIsInstance<RestingMeasurement.Recovery>().map { it.data }, selected.startMs, zone, select)
            }
        }
        DayNote(tr("Klepnutím do grafu vyberete měření.", "Tap the chart to choose a measurement."))
    } else {
        DayNote(
            if (all.size > 1) tr("V tomto období není víc měření. Zvolte delší.", "There are no more measurements in this period. Choose a longer one.")
            else tr("Graf se ukáže od druhého měření.", "The chart appears from the second measurement."),
        )
    }
    when (selected) {
        is RestingMeasurement.Snapshot -> SnapshotReadings(selected.data, zone)
        is RestingMeasurement.MorningHrv -> MorningHrvReadings(selected.data, zone)
        is RestingMeasurement.Breathing -> {
            DaySection(if (selected.data.findsRate) "${whenText(selected.startMs, zone)} · ${breathingTitle(selected.data)}" else whenText(selected.startMs, zone))
            BreathingReadings(selected.data)
        }
        is RestingMeasurement.Recovery -> RecoveryReadings(selected.data, zone)
    }
    if (shown.size > 1) MeasurementRows(shown, selected, zone, select)
}

private fun observations(list: List<RestingMeasurement>) = list.filterIsInstance<RestingMeasurement.MorningHrv>().map { it.data }

/** Všechna měření zobrazeného období jako řádky; klepnutí měření vybere stejně jako bod v grafu. */
@Suppress("FunctionNaming") // Composable funkce se píší s velkým písmenem
@Composable
private fun MeasurementRows(shown: List<RestingMeasurement>, selected: RestingMeasurement, zone: ZoneId, onSelect: (Long) -> Unit) {
    var rows by rememberSaveable { mutableStateOf(0) }
    shown.take(rows).forEach { m ->
        Column(
            Modifier.fillMaxWidth().selectable(selected = m === selected, role = Role.Button) { onSelect(m.startMs) }.heightIn(min = 48.dp),
            verticalArrangement = Arrangement.Center,
        ) { LabeledRow((if (m === selected) "● " else "") + whenText(m.startMs, zone), shortValue(m)) }
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        if (rows < shown.size) {
            ListLink(if (rows == 0) tr("Seznam měření (${shown.size})", "List of measurements (${shown.size})") else tr("Zobrazit starší", "Show older")) { rows += LIST_STEP }
        }
        if (rows > 0) ListLink(tr("Skrýt seznam", "Hide the list")) { rows = 0 }
    }
}

@Suppress("FunctionNaming") // Composable funkce se píší s velkým písmenem
@Composable
private fun ListLink(text: String, onClick: () -> Unit) =
    TextButton(onClick = onClick, contentPadding = PaddingValues(0.dp)) { Text(text, color = Accent, fontWeight = FontWeight.SemiBold) }

private fun shortValue(m: RestingMeasurement): String = when (m) {
    is RestingMeasurement.Snapshot -> "${fmt.number(m.data.heartRate.average, 0)} bpm"
    is RestingMeasurement.MorningHrv -> "${fmt.number(m.data.value, 0)} ms"
    is RestingMeasurement.Breathing -> "${fmt.number(m.data.swingBpm, 0)} bpm"
    is RestingMeasurement.Recovery -> "${m.data.drop} bpm"
}

/** Vývoj jedné zvolené hodnoty snímku; svislá čára je rozpětí během měření. */
@Suppress("FunctionNaming") // Composable funkce se píší s velkým písmenem
@Composable
private fun SnapshotChart(snapshots: List<HealthSnapshot>, selectedMs: Long, zone: ZoneId, onSelect: (Long) -> Unit) {
    val offered = remember(snapshots) { SnapshotValue.entries.filter { v -> snapshots.count { v.read(it) != null } > 1 } }
    var picked by rememberSaveable { mutableStateOf(SnapshotValue.HEART_RATE) }
    val value = picked.takeIf { it in offered } ?: SnapshotValue.HEART_RATE
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        offered.forEach { v -> FilterChip(selected = v == value, onClick = { picked = v }, label = { Text(v.label()) }) }
    }
    val points = remember(snapshots, value) {
        snapshots.mapNotNull { s -> value.read(s)?.let { MeasurePoint(s.startMs, it.average, it.min, it.max) } }
    }
    val color = MetricPalette.HealthSnapshot
    DayNote("${value.label()}, ${value.unit()}")
    MeasurementChart(points, selectedMs, color, tr("Graf: ${value.label()}, ${points.size} měření", "Chart: ${value.label()}, ${points.size} measurements"), zone, onSelect, limit = value.limit)
    if (points.any { it.low != null && it.high != null }) {
        ChartLegend(
            listOf(
                Triple(LegendMark.Point(PointLook()), color, tr("Průměr", "Average")),
                Triple(LegendMark.Range, color, tr("Od nejnižší po nejvyšší", "Lowest to highest")),
            ),
        )
    }
}

/** O kolik se tep s dechem vlnil. Hledání tempa střídá různá tempa, proto má jiný bod než běžné cvičení. */
@Suppress("FunctionNaming") // Composable funkce se píší s velkým písmenem
@Composable
private fun BreathingChart(list: List<RestingMeasurement.Breathing>, selectedMs: Long, zone: ZoneId, onSelect: (Long) -> Unit) {
    val color = MetricPalette.Breathing
    val points = remember(list) { list.map { MeasurePoint(it.startMs, it.data.swingBpm, look = PointLook(side = it.data.findsRate)) } }
    DayNote(tr("Vlna tepu s dechem, bpm", "Heart rate wave with breath, bpm"))
    MeasurementChart(points, selectedMs, color, tr("Graf dýchání, ${points.size} měření", "Breathing chart, ${points.size} measurements"), zone, onSelect, fromZero = true)
    if (points.any { it.look.side }) {
        ChartLegend(
            listOfNotNull(
                Triple(LegendMark.Point(PointLook()), color, tr("Cvičení", "Exercise")).takeIf { points.any { !it.look.side } },
                Triple(LegendMark.Point(PointLook(side = true)), color, tr("Hledání tempa", "Finding the pace")),
            ),
        )
    }
}

@Suppress("FunctionNaming") // Composable funkce se píší s velkým písmenem
@Composable
private fun Header(onBack: () -> Unit) = Column {
    TextButton(onClick = onBack) {
        Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = null, tint = Accent, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(4.dp))
        Text(tr("Zpět", "Back"), fontWeight = FontWeight.Bold, color = Accent)
    }
    Text(tr("Krátká měření", "Short measurements"), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.ExtraBold, color = Color.White)
    Text(
        tr(
            "Ranní HRV, dýchání, pokles tepu po zátěži a zdravotní snímky z hodinek. Nejsou mezi aktivitami a nepočítají se do tréninkové zátěže.",
            "Morning HRV, breathing, heart rate recovery and Health Snapshots from the watch. They are not listed as activities and do not count towards training load.",
        ),
        style = MaterialTheme.typography.bodySmall,
        color = Muted,
    )
}

@Suppress("FunctionNaming") // Composable funkce se píší s velkým písmenem
@Composable
private fun SnapshotHowTo() = MeasurementCard(metricArtwork(MetricType.HEALTH_SNAPSHOT)) {
    Text(tr("Zatím tu žádný zdravotní snímek není", "No Health Snapshots yet"), fontWeight = FontWeight.Bold, color = Color.White)
    Text(
        tr(
            "Na hodinkách spusťte měření „Zdravotní snímek“ a dvě minuty buďte v klidu. Objeví se tu po příštím načtení hodinek nebo účtu.",
            "Start “Health Snapshot” on the watch and stay still for two minutes. It appears here after the watch or account is read next.",
        ),
        style = MaterialTheme.typography.bodySmall,
        color = Muted,
    )
}

@Suppress("FunctionNaming") // Composable funkce se píší s velkým písmenem
@Composable
private fun MeasurementCard(artwork: Artwork, modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) = Card(
    modifier = modifier.fillMaxWidth(),
    shape = RoundedCornerShape(16.dp),
    border = BorderStroke(1.dp, CardBorder),
    colors = CardDefaults.cardColors(containerColor = CardBg),
) { Column(Modifier.cardArtwork(artwork).padding(horizontal = 14.dp, vertical = 12.dp), content = content) }

@Suppress("FunctionNaming") // Composable funkce se píší s velkým písmenem
@Composable
private fun SnapshotReadings(s: HealthSnapshot, zone: ZoneId) {
    DaySection(whenText(s.startMs, zone))
    LabeledRow(tr("Tep", "Heart rate"), range(s.heartRate, 0, " bpm"))
    s.rmssdMs?.let { LabeledRow("HRV (RMSSD)", "${fmt.number(it, 0)} ms") }
    s.sdrrMs?.let { LabeledRow("HRV (SDRR)", "${fmt.number(it, 0)} ms") }
    s.respiration?.let { LabeledRow(tr("Dech", "Breathing"), range(it, 1, tr(" d/min", " br/min"))) }
    s.stress?.let { LabeledRow(tr("Stres", "Stress"), range(it, 0, "")) }
    s.spo2?.let { LabeledRow(tr("Kyslík v krvi", "Blood oxygen"), range(it, 0, " %")) }
}

@Suppress("FunctionNaming") // Composable funkce se píší s velkým písmenem
@Composable
internal fun MorningHrvReadings(o: MetricObservation, zone: ZoneId) {
    DaySection("${whenText(o.startUtcMs, zone)} · ${if (MorningHrvDay.isMorning(o)) tr("ráno", "morning") else tr("mimo ráno", "not in the morning")}")
    LabeledRow("HRV (RMSSD)", "${fmt.number(o.value, 0)} ms")
    MorningHrvRecord.parseOrigin(o.origin)?.meanHrBpm?.let { LabeledRow(tr("Tep", "Heart rate"), "${fmt.number(it, 0)} bpm") }
    if (o.quality != Quality.OK) LabeledRow(tr("Kvalita", "Quality"), qualityLabel(o.quality))
}

@Suppress("FunctionNaming") // Composable funkce se píší s velkým písmenem
@Composable
private fun RecoveryReadings(r: HrRecovery, zone: ZoneId) {
    DaySection(whenText(r.atMs, zone))
    LabeledRow(tr("Za první minutu", "In the first minute"), "${r.drop} bpm")
    LabeledRow(tr("Tep na konci zátěže", "Heart rate at the end of effort"), "${r.startBpm} bpm")
}

/** Vstup na krátká měření (Dnes, Metriky a podrobnosti souvisejících hodnot) s posledním měřením, pokud nějaké je. */
@Suppress("FunctionNaming") // Composable funkce se píší s velkým písmenem
@Composable
internal fun RestingMeasurementsEntry(sl: ServiceLocator, revision: Any?, onClick: () -> Unit) {
    val zone = rememberSettingsZone(sl)
    val last by io(revision) { load(sl, rows = 2).firstOrNull() }
    val name = when (val m = last) {
        is RestingMeasurement.Snapshot -> tr("Zdravotní snímek", "Health Snapshot")
        is RestingMeasurement.MorningHrv -> hrvTitle(m.data)
        is RestingMeasurement.Breathing -> tr("Dýchání", "Breathing")
        is RestingMeasurement.Recovery -> tr("Pokles tepu", "HR recovery")
        null -> null
    }
    val value = last?.let(::shortValue)
    MeasurementCard(metricArtwork(last?.kind?.type ?: MetricType.HEALTH_SNAPSHOT), Modifier.clickable(onClick = onClick)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(PulseIcons.HeartRate, contentDescription = null, tint = MetricPalette.HealthSnapshot, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(tr("Krátká měření", "Short measurements"), fontWeight = FontWeight.Bold, color = Color.White)
                Text(
                    last?.let { "$name · ${whenText(it.startMs, zone)}" } ?: tr("Ranní HRV, dýchání, pokles tepu a zdravotní snímky", "Morning HRV, breathing, heart rate recovery and Health Snapshots"),
                    style = MaterialTheme.typography.bodySmall,
                    color = Muted,
                )
            }
            if (value != null) {
                Text(value, fontWeight = FontWeight.ExtraBold, color = Color.White, fontSize = 18.sp)
            } else {
                Text(tr("Otevřít", "Open"), fontWeight = FontWeight.Bold, color = Accent)
            }
        }
    }
}
