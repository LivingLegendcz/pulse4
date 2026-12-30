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
import app.pulse4.domain.MetricType
import app.pulse4.domain.SnapshotReading
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.domain.tr
import app.pulse4.ui.dates
import java.time.Instant
import java.time.ZoneId

private val CardBg = Color(0xFF131722)
private val CardBorder = Color(0xFF232A3B)
private val Muted = Color(0xFF94A3B8)
private val Accent = Color(0xFF38BDF8)

/** Nejvýš tolik uložených řádků se načte; jeden snímek má nejvýš dva (z hodinek a z účtu). */
private const val MAX_ROWS = 400

/** Podrobnosti metrik, které snímek také měří: odtud se dá otevřít seznam snímků. */
internal val SNAPSHOT_RELATED_TYPES = setOf(
    MetricType.HRV, MetricType.HRV_MORNING, MetricType.HEART_RATE, MetricType.RESTING_HEART_RATE,
    MetricType.STRESS, MetricType.RESPIRATION, MetricType.SPO2, MetricType.HEALTH_SNAPSHOT,
)

private fun load(sl: ServiceLocator, rows: Int = MAX_ROWS): List<HealthSnapshot> =
    HealthSnapshots.read(sl.db.observations().latestRows(MetricType.HEALTH_SNAPSHOT.name, rows).map { it.toDomain() })

@Composable
private fun rememberZone(sl: ServiceLocator): ZoneId {
    val id by sl.settings.zoneIdFlow.collectAsStateWithLifecycle()
    return remember(id) { runCatchingCancellable { ZoneId.of(id) }.getOrDefault(ZoneId.systemDefault()) }
}

private fun whenText(ms: Long, zone: ZoneId): String = dates("d. M. yyyy H:mm", "MMM d, yyyy, HH:mm").format(Instant.ofEpochMilli(ms).atZone(zone))

private fun range(r: SnapshotReading, digits: Int, unit: String): String {
    val min = r.min?.let { fmt.number(it, digits) }
    val max = r.max?.let { fmt.number(it, digits) }
    val spread = if (min != null && max != null && min != max) " ($min–$max)" else ""
    return fmt.number(r.average, digits) + unit + spread
}

/** Všechny zdravotní snímky od nejnovějšího. Mezi aktivity nepatří a do zátěže ani denních průměrů se nepočítají. */
@Suppress("FunctionNaming") // Composable funkce se píší s velkým písmenem
@Composable
fun HealthSnapshotsScreen(sl: ServiceLocator, onBack: () -> Unit) {
    val zone = rememberZone(sl)
    val revision by remember(sl) { sl.db.observations().observeRevisionSince("") }.collectAsStateWithLifecycle(initialValue = null)
    val loaded by io(revision) { load(sl) }
    LazyColumn(
        Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background),
        contentPadding = PaddingValues(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item(key = "header") { Header(onBack) }
        val snapshots = loaded ?: return@LazyColumn
        if (snapshots.isEmpty()) {
            item(key = "empty") {
                SnapshotCard {
                    Text(tr("Zatím tu žádný snímek není", "No snapshots yet"), fontWeight = FontWeight.Bold, color = Color.White)
                    Text(
                        tr(
                            "Na hodinkách spusťte měření „Zdravotní snímek“ a dvě minuty buďte v klidu. Objeví se tu po příštím načtení hodinek nebo účtu.",
                            "Start “Health Snapshot” on the watch and stay still for two minutes. It appears here after the watch or account is read next.",
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = Muted,
                    )
                }
            }
        }
        items(snapshots, key = { it.startMs }) { s -> SnapshotCard { Readings(s, zone) } }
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
    Text(tr("Zdravotní snímky", "Health Snapshots"), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.ExtraBold, color = Color.White)
    Text(
        tr(
            "Dvouminutová měření v klidu spuštěná na hodinkách. Nejsou mezi aktivitami a nepočítají se do tréninkové zátěže.",
            "Two-minute measurements at rest started on the watch. They are not listed as activities and do not count towards training load.",
        ),
        style = MaterialTheme.typography.bodySmall,
        color = Muted,
    )
}

@Suppress("FunctionNaming") // Composable funkce se píší s velkým písmenem
@Composable
private fun SnapshotCard(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) = Card(
    modifier = modifier.fillMaxWidth(),
    shape = RoundedCornerShape(16.dp),
    border = BorderStroke(1.dp, CardBorder),
    colors = CardDefaults.cardColors(containerColor = CardBg),
) { Column(Modifier.padding(horizontal = 14.dp, vertical = 12.dp), content = content) }

@Suppress("FunctionNaming") // Composable funkce se píší s velkým písmenem
@Composable
private fun Readings(s: HealthSnapshot, zone: ZoneId) {
    Text(whenText(s.startMs, zone), fontWeight = FontWeight.Bold, color = Color.White)
    Spacer(Modifier.height(4.dp))
    LabeledRow(tr("Tep", "Heart rate"), range(s.heartRate, 0, " bpm"))
    s.rmssdMs?.let { LabeledRow("HRV (RMSSD)", "${fmt.number(it, 0)} ms") }
    s.sdrrMs?.let { LabeledRow("HRV (SDRR)", "${fmt.number(it, 0)} ms") }
    s.respiration?.let { LabeledRow(tr("Dech", "Breathing"), range(it, 1, tr(" d/min", " br/min"))) }
    s.stress?.let { LabeledRow(tr("Stres", "Stress"), range(it, 0, "")) }
    s.spo2?.let { LabeledRow(tr("Kyslík v krvi", "Blood oxygen"), range(it, 0, " %")) }
}

/**
 * Vstup na seznam snímků. Ukáže se, jen když nějaký snímek je: s [sinceDate] (den ve tvaru ISO) jen snímek z tohoto
 * nebo pozdějšího dne, jinak poslední vůbec.
 */
@Suppress("FunctionNaming") // Composable funkce se píší s velkým písmenem
@Composable
internal fun HealthSnapshotEntry(sl: ServiceLocator, sinceDate: String?, revision: Any?, onClick: () -> Unit) {
    val zone = rememberZone(sl)
    val last by io(listOf(sinceDate, revision, zone)) {
        load(sl, rows = 2).firstOrNull()?.takeIf { sinceDate == null || Instant.ofEpochMilli(it.startMs).atZone(zone).toLocalDate().toString() >= sinceDate }
    }
    val s = last ?: return
    SnapshotCard(Modifier.clickable(onClick = onClick)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(PulseIcons.HeartRate, contentDescription = null, tint = MetricPalette.HealthSnapshot, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(tr("Zdravotní snímek", "Health Snapshot"), fontWeight = FontWeight.Bold, color = Color.White)
                Text(whenText(s.startMs, zone), style = MaterialTheme.typography.bodySmall, color = Muted)
            }
            Column(horizontalAlignment = Alignment.End) {
                Text("${fmt.number(s.heartRate.average, 0)} bpm", fontWeight = FontWeight.ExtraBold, color = Color.White, fontSize = 18.sp)
                s.rmssdMs?.let { Text("HRV ${fmt.number(it, 0)} ms", style = MaterialTheme.typography.bodySmall, color = Muted) }
            }
        }
    }
    Spacer(Modifier.height(12.dp))
}
