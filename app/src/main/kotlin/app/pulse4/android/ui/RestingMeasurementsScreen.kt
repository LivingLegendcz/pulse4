package app.pulse4.android.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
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
import app.pulse4.domain.tr
import app.pulse4.physio.BreathingDetails
import app.pulse4.physio.BreathingRecord
import app.pulse4.physio.HrRecovery
import app.pulse4.physio.HrRecoveryRecord
import app.pulse4.physio.MorningHrvRecord
import app.pulse4.ui.dates
import java.time.Instant
import java.time.ZoneId

private val CardBg = Color(0xFF131722)
private val CardBorder = Color(0xFF232A3B)
private val Muted = Color(0xFF94A3B8)
private val Accent = Color(0xFF38BDF8)

/** Nejvýš tolik uložených řádků každého druhu se načte; jeden snímek má nejvýš dva (z hodinek a z účtu). */
private const val MAX_ROWS = 400

/** Podrobnosti metrik, které měření v klidu také měří: odtud se dá otevřít jejich seznam. */
internal val RESTING_MEASUREMENT_TYPES = setOf(
    MetricType.HRV, MetricType.HRV_MORNING, MetricType.HEART_RATE, MetricType.RESTING_HEART_RATE,
    MetricType.STRESS, MetricType.RESPIRATION, MetricType.SPO2, MetricType.HEALTH_SNAPSHOT,
    MetricType.HR_RECOVERY,
)

/** Jedno krátké měření, které uživatel spustil sám. HRV obou druhů se nemíchá: snímek do ranního průměru nevstupuje. */
private sealed interface RestingMeasurement {
    val startMs: Long

    data class Snapshot(val data: HealthSnapshot) : RestingMeasurement {
        override val startMs get() = data.startMs
    }

    data class MorningHrv(val data: MetricObservation) : RestingMeasurement {
        override val startMs get() = data.startUtcMs
    }

    data class Recovery(val data: HrRecovery) : RestingMeasurement {
        override val startMs get() = data.atMs
    }

    data class Breathing(val data: BreathingDetails, override val startMs: Long) : RestingMeasurement
}

private fun RestingMeasurement.artwork(): Artwork = metricArtwork(
    when (this) {
        is RestingMeasurement.Snapshot -> MetricType.HEALTH_SNAPSHOT
        is RestingMeasurement.MorningHrv -> MetricType.HRV_MORNING
        is RestingMeasurement.Recovery -> MetricType.HR_RECOVERY
        is RestingMeasurement.Breathing -> MetricType.BREATHING_HRV
    },
)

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
        if (measurements.none { it is RestingMeasurement.Snapshot }) item(key = "how_to") { SnapshotHowTo() }
        items(measurements, key = { "${it::class.simpleName}-${it.startMs}" }) { m ->
            MeasurementCard(m.artwork()) {
                when (m) {
                    is RestingMeasurement.Snapshot -> SnapshotReadings(m.data, zone)
                    is RestingMeasurement.MorningHrv -> MorningHrvReadings(m.data, zone)
                    is RestingMeasurement.Breathing -> {
                        MeasurementTitle(breathingTitle(m.data), m.startMs, zone)
                        BreathingReadings(m.data)
                    }
                    is RestingMeasurement.Recovery -> RecoveryReadings(m.data, zone)
                }
            }
        }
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
private fun MeasurementTitle(title: String, startMs: Long, zone: ZoneId) {
    Text(title, fontWeight = FontWeight.Bold, color = Color.White)
    Text(whenText(startMs, zone), style = MaterialTheme.typography.bodySmall, color = Muted)
    Spacer(Modifier.height(4.dp))
}

@Suppress("FunctionNaming") // Composable funkce se píší s velkým písmenem
@Composable
private fun SnapshotReadings(s: HealthSnapshot, zone: ZoneId) {
    MeasurementTitle(tr("Zdravotní snímek", "Health Snapshot"), s.startMs, zone)
    LabeledRow(tr("Tep", "Heart rate"), range(s.heartRate, 0, " bpm"))
    s.rmssdMs?.let { LabeledRow("HRV (RMSSD)", "${fmt.number(it, 0)} ms") }
    s.sdrrMs?.let { LabeledRow("HRV (SDRR)", "${fmt.number(it, 0)} ms") }
    s.respiration?.let { LabeledRow(tr("Dech", "Breathing"), range(it, 1, tr(" d/min", " br/min"))) }
    s.stress?.let { LabeledRow(tr("Stres", "Stress"), range(it, 0, "")) }
    s.spo2?.let { LabeledRow(tr("Kyslík v krvi", "Blood oxygen"), range(it, 0, " %")) }
}

@Suppress("FunctionNaming") // Composable funkce se píší s velkým písmenem
@Composable
private fun MorningHrvReadings(o: MetricObservation, zone: ZoneId) {
    MeasurementTitle(hrvTitle(o), o.startUtcMs, zone)
    LabeledRow("HRV (RMSSD)", "${fmt.number(o.value, 0)} ms")
    MorningHrvRecord.parseOrigin(o.origin)?.meanHrBpm?.let { LabeledRow(tr("Tep", "Heart rate"), "${fmt.number(it, 0)} bpm") }
    if (o.quality != Quality.OK) LabeledRow(tr("Kvalita", "Quality"), qualityLabel(o.quality))
}

@Suppress("FunctionNaming") // Composable funkce se píší s velkým písmenem
@Composable
private fun RecoveryReadings(r: HrRecovery, zone: ZoneId) {
    MeasurementTitle(tr("Pokles tepu po zátěži", "Heart rate recovery"), r.atMs, zone)
    LabeledRow(tr("Za první minutu", "In the first minute"), "${r.drop} bpm")
    LabeledRow(tr("Tep na konci zátěže", "Heart rate at the end of effort"), "${r.startBpm} bpm")
}

/** Vstup na krátká měření (Dnes, Metriky a podrobnosti souvisejících hodnot) s posledním měřením, pokud nějaké je. */
@Suppress("FunctionNaming") // Composable funkce se píší s velkým písmenem
@Composable
internal fun RestingMeasurementsEntry(sl: ServiceLocator, revision: Any?, onClick: () -> Unit) {
    val zone = rememberSettingsZone(sl)
    val last by io(revision) { load(sl, rows = 2).firstOrNull() }
    val (name, value) = when (val m = last) {
        is RestingMeasurement.Snapshot -> tr("Zdravotní snímek", "Health Snapshot") to "${fmt.number(m.data.heartRate.average, 0)} bpm"
        is RestingMeasurement.MorningHrv -> hrvTitle(m.data) to "${fmt.number(m.data.value, 0)} ms"
        is RestingMeasurement.Breathing -> tr("Dýchání", "Breathing") to "${fmt.number(m.data.swingBpm, 0)} bpm"
        is RestingMeasurement.Recovery -> tr("Pokles tepu", "HR recovery") to "${m.data.drop} bpm"
        null -> null to null
    }
    MeasurementCard(last?.artwork() ?: metricArtwork(MetricType.HEALTH_SNAPSHOT), Modifier.clickable(onClick = onClick)) {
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
