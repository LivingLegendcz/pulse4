package app.pulse4.android.ui

import android.content.Context
import android.os.VibrationEffect
import android.os.Vibrator
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import app.pulse4.android.R
import app.pulse4.android.ble.HrConnectionState
import app.pulse4.android.ble.HrRecoveryViewModel
import app.pulse4.android.ble.MorningHrvResultKeeper
import app.pulse4.android.data.toDomain
import app.pulse4.android.di.ServiceLocator
import app.pulse4.domain.MetricType
import app.pulse4.domain.Quality
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.domain.tr
import app.pulse4.physio.ActivityRecovery
import app.pulse4.physio.HrRecovery
import app.pulse4.physio.HrRecoveryOutcome
import app.pulse4.physio.HrRecoveryPhase
import app.pulse4.physio.HrRecoveryRecord
import app.pulse4.physio.HrRecoveryRejectReason
import app.pulse4.physio.HrRecoverySession
import app.pulse4.physio.HrRecoverySnapshot
import app.pulse4.physio.HrRecoveryTrend
import app.pulse4.physio.RecoverySource
import app.pulse4.ui.dates
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

private val Muted = Color(0xFF94A3B8)
private val Good = Color(0xFF10B981)
private val Warn = Color(0xFFF59E0B)
private val Gold = MetricPalette.HrRecovery

private const val MAX_ROWS = 1000
private const val LIST_STEP = 8

/** Vlastní uložená měření od nejstaršího. */
private fun measured(sl: ServiceLocator, rows: Int = MAX_ROWS): List<HrRecovery> =
    sl.db.observations().latestRows(MetricType.HR_RECOVERY.name, rows).mapNotNull { HrRecoveryRecord.parse(it.toDomain()) }.sortedBy { it.atMs }

private fun day(ms: Long, zone: ZoneId): String = dates("d. M. yyyy", "MMM d, yyyy").format(Instant.ofEpochMilli(ms).atZone(zone))
private fun moment(ms: Long, zone: ZoneId): String = dates("d. M. yyyy H:mm", "MMM d, yyyy, HH:mm").format(Instant.ofEpochMilli(ms).atZone(zone))

/**
 * Pokles tepu po zátěži: měření kdykoli bez spuštěné aktivity, vyhodnocení proti vlastní historii a vývoj v čase.
 * Do historie patří i zastavení v uložených aktivitách a hodnoty, které si po aktivitě změřily hodinky.
 */
@Suppress("FunctionNaming") // Composable funkce se píší s velkým písmenem
@Composable
fun HrRecoveryScreen(sl: ServiceLocator, onBack: () -> Unit, onOpenActivity: (String) -> Unit) {
    val vm: HrRecoveryViewModel = viewModel()
    val snapshot by vm.controller.snapshot.collectAsStateWithLifecycle()
    val connection by vm.controller.connection.collectAsStateWithLifecycle()
    val viaWatch by vm.source.direct.collectAsStateWithLifecycle()
    val resultState by vm.result.state.collectAsStateWithLifecycle()
    val zone = rememberSettingsZone(sl)
    val today by rememberToday(sl)
    val running = snapshot?.phase.let { it != null && it != HrRecoveryPhase.FINISHED }
    val leave = rememberLeaveAction(running, onCancelMeasurement = vm.controller::cancel, onBack = onBack)
    KeepScreenOn(running)
    PhaseVibration(snapshot?.phase, accepted = snapshot?.outcome is HrRecoveryOutcome.Accepted)
    val devices = rememberHrDeviceChoice(sl, vm.client::isBluetoothEnabled)

    val own by io(resultState) { measured(sl) }
    val fromActivities by remember(sl) { ActivityRecoveryLoader.watch(sl) }.collectAsStateWithLifecycle(emptyList())
    val history = remember(own, fromActivities) { (own.orEmpty() + fromActivities).sortedBy { it.atMs } }

    Column(
        Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).verticalScroll(rememberScrollState()).padding(14.dp),
    ) {
        MeasurementHeader(
            title = tr("Pokles tepu po zátěži", "Heart rate recovery"),
            subtitle = tr("Kdykoli, bez spouštění aktivity", "Any time, without starting an activity"),
            onBack = leave,
        )
        HrDevicePanel(devices, connection, enabled = !running, beatTimes = false)
        val snap = snapshot
        when {
            snap == null -> RecoverySetup(canStart = devices.device != null, onStart = { devices.start(vm::start) })
            running -> RecoveryLive(snap, connection, viaWatch, onStop = vm.controller::markStop, onCancel = vm.controller::cancel)
            else -> RecoveryResult(snap.outcome, history, resultState.status, vm::saveResultAgain, vm::deleteResult, vm.controller::reset)
        }
        RecoveryHistory(history, zone, onOpenActivity)
        val lowAgain = remember(history, today) { HrRecoveryTrend.repeatedlyLow(history, runCatchingCancellable { sl.settings.hrMaxReference(today)?.bpm }.getOrNull()) }
        RecoveryExplanation(lowAgain)
    }
}

/** Telefon bývá po zátěži v kapse: krátké zavibrování při rozpoznaném konci zátěže, delší na konci měření. */
@Suppress("FunctionNaming") // Composable funkce se píší s velkým písmenem
@Composable
private fun PhaseVibration(phase: HrRecoveryPhase?, accepted: Boolean) {
    val context = LocalContext.current
    var last by rememberSaveable { mutableStateOf(phase) }
    LaunchedEffect(phase) {
        val ms = when {
            phase == last -> null
            phase == HrRecoveryPhase.RECOVERING -> 150L
            phase == HrRecoveryPhase.FINISHED && accepted -> 600L
            else -> null
        }
        last = phase
        if (ms != null) runCatchingCancellable {
            @Suppress("DEPRECATION") // VibratorManager je až od Androidu 12, tahle cesta funguje všude.
            (context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator)?.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE))
        }
    }
}

@Suppress("FunctionNaming") // Composable funkce se píší s velkým písmenem
@Composable
private fun RecoverySetup(canStart: Boolean, onStart: () -> Unit) = MeasurePanel(metricArtwork(MetricType.HR_RECOVERY)) {
    DayPoints(
        tr("Jak měřit", "How to measure"),
        listOf(
            tr("Začněte ještě před zátěží, ať je vidět, odkud tep klesá.", "Start before the effort, so the app sees where your heart rate falls from."),
            tr(
                "Zadýchejte se, třeba rychle do schodů. Tep má vystoupat aspoň na ${ActivityRecovery.MIN_START_BPM}.",
                "Get out of breath, for example by climbing stairs fast. Your heart rate should reach at least ${ActivityRecovery.MIN_START_BPM}.",
            ),
            tr("Pak dvě minuty stůjte v klidu. Konec zátěže se pozná sám.", "Then stand still for two minutes. The end of the effort is detected by itself."),
        ),
    )
    Spacer(Modifier.height(10.dp))
    Button(onClick = onStart, enabled = canStart, modifier = Modifier.fillMaxWidth()) { Text(tr("Začít měření", "Start measuring")) }
    ButtonNote(
        if (canStart) tr("Telefon může být v kapse, na konci zavibruje. Výsledek se uloží sám.", "The phone can stay in your pocket and vibrates at the end. The result is saved by itself.")
        else tr("Nejdřív nahoře vyberte hodinky nebo hrudní pás.", "First choose a watch or a chest strap above."),
    )
}

@Suppress("FunctionNaming") // Composable funkce se píší s velkým písmenem
@Composable
private fun RecoveryLive(snap: HrRecoverySnapshot, connection: HrConnectionState, viaWatch: Boolean, onStop: () -> Unit, onCancel: () -> Unit) = MeasurePanel(metricArtwork(MetricType.HR_RECOVERY)) {
    val left = HrRecoverySession.FULL_MS - snap.sinceStopMs
    DayHeadline(
        when (snap.phase) {
            HrRecoveryPhase.WAITING_FOR_SIGNAL -> if (connection is HrConnectionState.Connected) tr("Čekám na první tep…", "Waiting for the first heartbeat…") else connectionLabel(connection, true)
            HrRecoveryPhase.EFFORT -> tr("Teď se zadýchejte", "Now get out of breath")
            else -> tr("Stůjte v klidu", "Stand still")
        },
    )
    if (snap.phase == HrRecoveryPhase.RECOVERING) {
        DayDetail(tr("Zbývá ${formatMmSs(left)}", "${formatMmSs(left)} left"))
        LinearProgressIndicator(
            progress = { (snap.sinceStopMs.toFloat() / HrRecoverySession.FULL_MS).coerceIn(0f, 1f) },
            modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
            color = Gold,
            trackColor = Color(0xFF232A3B),
        )
    } else if (snap.phase == HrRecoveryPhase.EFFORT) {
        DayDetail(
            if (snap.resumed) tr("Tep zase vystoupal, takže zátěž pokračuje. Až skončíte, zůstaňte stát.", "Your heart rate went up again, so the effort goes on. When you finish, stand still.")
            else tr("Až skončíte, zůstaňte stát.", "When you finish, stand still."),
        )
    }
    FlowRow(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.SpaceBetween) {
        BigStat(tr("Tep", "Heart rate"), snap.bpm?.toString() ?: "–", "bpm")
        BigStat(tr("Nejvyšší", "Highest"), snap.peakBpm?.toString() ?: "–", "bpm")
        val fallen = snap.startBpm?.let { start -> snap.bpm?.let { start - it } }
        BigStat(tr("Pokles", "Fall"), fallen?.coerceAtLeast(0)?.toString() ?: "–", "bpm")
    }
    if (snap.phase == HrRecoveryPhase.RECOVERING) RecoveryCurveChart(snap.curve, emptyList(), Gold, tr("Průběh tepu po zátěži", "Heart rate after the effort"))
    if (snap.silent) {
        val waiting = snap.phase == HrRecoveryPhase.WAITING_FOR_SIGNAL
        WarningLine(
            stringResource(
                when {
                    viaWatch -> if (waiting) R.string.hrv_watch_no_beat_yet else R.string.hrv_watch_beat_stopped
                    else -> if (waiting) R.string.hrv_no_beat_yet else R.string.hrv_beat_stopped
                },
            ),
        )
    }
    Spacer(Modifier.height(10.dp))
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (snap.phase == HrRecoveryPhase.EFFORT) Button(onClick = onStop, enabled = snap.canMarkStop) { Text(tr("Už stojím", "I have stopped")) }
        OutlinedButton(onClick = onCancel) { Text(tr("Zrušit", "Cancel")) }
    }
    if (snap.phase == HrRecoveryPhase.EFFORT) {
        ButtonNote(tr("Klepnout nemusíte, konec zátěže se pozná podle klesajícího tepu.", "You do not have to tap, the end is detected from your falling heart rate."))
    }
}

@Suppress("FunctionNaming") // Composable funkce se píší s velkým písmenem
@Composable
private fun RecoveryResult(
    outcome: HrRecoveryOutcome?, history: List<HrRecovery>, status: MorningHrvResultKeeper.Status, onSave: () -> Unit, onDelete: () -> Unit, onAgain: () -> Unit,
) = MeasurePanel(metricArtwork(MetricType.HR_RECOVERY)) {
    when (outcome) {
        is HrRecoveryOutcome.Accepted -> {
            val r = outcome.recovery
            Text(tr("Za první minutu klesl tep o", "In the first minute your heart rate fell by"), color = Muted, style = MaterialTheme.typography.bodyMedium)
            Row(verticalAlignment = Alignment.Bottom) {
                Text("${r.drop}", fontSize = 44.sp, fontWeight = FontWeight.ExtraBold, color = Color.White)
                Text(" bpm", color = Muted, modifier = Modifier.padding(bottom = 8.dp))
            }
            EvaluationText(HrRecoveryTrend.evaluate(r, history))
            LabeledRow(tr("Tep na konci zátěže", "Heart rate at the end of effort"), "${r.startBpm} bpm")
            r.drop120?.let { LabeledRow(tr("Pokles za dvě minuty", "Fall in two minutes"), "$it bpm") }
            val usual = remember(r, history) { HrRecoveryTrend.usualCurve(r, history) }
            RecoveryCurveChart(r.curve, usual, Gold, tr("Průběh tepu po zátěži", "Heart rate after the effort"))
            if (usual.any { it != null }) CurveLegend()
            if (r.quality != Quality.OK) WarningLine(tr("Tep chvílemi nechodil, výsledek berte jako přibližný.", "Heart rate was missing at times, so treat the result as approximate."))
            Spacer(Modifier.height(8.dp))
            ResultSaveRow(status, onSave = onSave, onDelete = onDelete, onDone = onAgain)
        }
        is HrRecoveryOutcome.Rejected -> {
            DayHeadline(tr("Tentokrát bez výsledku", "No result this time"))
            WarningLine(recoveryRejectText(outcome.reason))
            Spacer(Modifier.height(8.dp))
            Button(onClick = onAgain) { Text(tr("Zkusit znovu", "Try again")) }
        }
        null -> Button(onClick = onAgain) { Text(tr("Zpět", "Back")) }
    }
}

@Suppress("FunctionNaming") // Composable funkce se píší s velkým písmenem
@Composable
private fun CurveLegend() = FlowRow(Modifier.padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
    listOf(Gold to tr("Teď", "Now"), UsualCurve to tr("Obvykle (čárkovaně)", "Usually (dashed)")).forEach { (color, label) ->
        Row(verticalAlignment = Alignment.CenterVertically) {
            Spacer(Modifier.size(width = 14.dp, height = 3.dp).background(color))
            Text(label, Modifier.padding(start = 6.dp), style = MaterialTheme.typography.labelMedium, color = Muted)
        }
    }
}

@Suppress("FunctionNaming") // Composable funkce se píší s velkým písmenem
@Composable
private fun EvaluationText(e: HrRecoveryTrend.Evaluation) {
    val (text, color) = when (e.status) {
        HrRecoveryTrend.Status.FASTER -> tr("Rychleji než obvykle", "Faster than usual") to Good
        HrRecoveryTrend.Status.USUAL -> tr("Jako obvykle", "As usual") to Good
        HrRecoveryTrend.Status.SLOWER -> tr("Pomaleji než obvykle", "Slower than usual") to Warn
        HrRecoveryTrend.Status.COLLECTING -> tr("Zatím není s čím srovnat", "Nothing to compare with yet") to Muted
    }
    Text(text, color = color, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleMedium)
    val usual = e.usual
    if (usual != null) {
        DayNote(tr("Po podobné zátěži vám tep obvykle klesá o ${usual.first} až ${usual.last} bpm.", "After a similar effort it usually falls by ${usual.first} to ${usual.last} bpm."))
    } else {
        DayNote(
            tr(
                "Srovnání začne po ${HrRecoveryTrend.MIN_SIMILAR} starších měřeních po podobně náročné zátěži, teď jich je ${e.similar}.",
                "The comparison starts after ${HrRecoveryTrend.MIN_SIMILAR} earlier measurements with a similar effort, there are ${e.similar} now.",
            ),
        )
    }
}

private fun recoveryRejectText(r: HrRecoveryRejectReason): String = when (r) {
    HrRecoveryRejectReason.NO_SIGNAL -> tr(
        "Zařízení neposlalo žádný tep. Zkontrolujte, že dobře sedí, na hodinkách případně zapněte vysílání tepu.",
        "The device sent no heart rate. Check that it fits well, and turn on heart rate broadcasting on the watch if needed.",
    )
    HrRecoveryRejectReason.SIGNAL_LOST -> tr("Tep přestal chodit dřív, než uběhla minuta klidu.", "Heart rate stopped arriving before one minute of rest had passed.")
    HrRecoveryRejectReason.DISCONNECTED -> tr(
        "Spojení se nepodařilo nebo se přerušilo příliš brzy. Důvod je nahoře u zařízení.",
        "The connection failed or was lost too soon. The reason is shown at the device above.",
    )
    HrRecoveryRejectReason.CANCELLED -> tr("Měření jste zrušili.", "You cancelled the measurement.")
    HrRecoveryRejectReason.TOO_EASY -> tr(
        "Tep na konci zátěže nedosáhl ${ActivityRecovery.MIN_START_BPM}. Zkuste to po větší námaze.",
        "Heart rate did not reach ${ActivityRecovery.MIN_START_BPM} at the end of the effort. Try again after a harder one.",
    )
    HrRecoveryRejectReason.NO_DROP -> tr("Tep za minutu neklesl. Po zátěži zůstaňte v klidu stát.", "Heart rate did not fall within a minute. Stand still after the effort.")
    HrRecoveryRejectReason.NO_EFFORT -> tr("Dlouho nepřišel konec zátěže, proto měření skončilo.", "No end of effort came for a long time, so the measurement ended.")
}

private fun sourceTab(s: RecoverySource) = when (s) {
    RecoverySource.TEST -> tr("Vlastní měření", "My measurements")
    RecoverySource.STOP -> tr("Zastavení v aktivitě", "Stops in activities")
    RecoverySource.WATCH -> tr("Z hodinek po aktivitě", "From the watch")
}

@Suppress("FunctionNaming") // Composable funkce se píší s velkým písmenem
@Composable
private fun RecoveryHistory(history: List<HrRecovery>, zone: ZoneId, onOpenActivity: (String) -> Unit) = MeasurePanel(metricArtwork(MetricType.HR_RECOVERY)) {
    DayHeadline(tr("Vývoj", "Over time"))
    val sources = RecoverySource.entries.filter { s -> history.any { it.source == s } }
    if (sources.isEmpty()) {
        DayNote(
            tr(
                "Tady uvidíte svá měření i poklesy tepu z aktivit, ve kterých jste aspoň minutu stáli.",
                "Your measurements appear here, together with falls from activities where you stood still for at least a minute.",
            ),
        )
        return@MeasurePanel
    }
    var picked by rememberSaveable { mutableStateOf<RecoverySource?>(null) }
    val source = picked?.takeIf { it in sources } ?: sources.first()
    if (sources.size > 1) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            sources.forEach { s -> FilterChip(selected = s == source, onClick = { picked = s }, label = { Text(sourceTab(s)) }) }
        }
    }
    val items = history.filter { it.source == source }
    val minutes = source.afterS / 60
    DayNote(if (minutes == 1) tr("Pokles za první minutu", "Fall in the first minute") else tr("Pokles za dvě minuty po skončení aktivity", "Fall in two minutes after the activity"))
    TrendText(HrRecoveryTrend.trend(history, source, System.currentTimeMillis()))
    var selected by remember(source) { mutableStateOf<HrRecovery?>(null) }
    val year = items.filter { it.atMs >= items.last().atMs - HrRecoveryTrend.HISTORY_DAYS * 86_400_000L }
    RecoveryHistoryChart(
        year, selected, Gold, tr("Graf poklesů tepu, ${year.size} měření", "Chart of heart rate falls, ${year.size} measurements"), dateLabel = { day(it, zone) }, onSelect = { selected = it },
    )
    val r = selected
    if (r != null) {
        DaySection(moment(r.atMs, zone))
        DayDetail(tr("Tep klesl o ${r.drop} bpm, ze ${r.startBpm} na ${r.startBpm - r.drop}.", "Heart rate fell by ${r.drop} bpm, from ${r.startBpm} to ${r.startBpm - r.drop}."))
        EvaluationText(HrRecoveryTrend.evaluate(r, history))
        r.activityId?.let { id -> TextButton(onClick = { onOpenActivity(id) }, contentPadding = PaddingValues(0.dp)) { Text(tr("Otevřít aktivitu", "Open the activity"), color = DAY_CALM) } }
    } else if (year.size > 1) {
        DayNote(tr("Klepnutím do grafu zobrazíte jedno měření.", "Tap the chart to see one measurement."))
    }
    DaySection(tr("Poslední měření", "Latest measurements"))
    var shown by rememberSaveable(source) { mutableStateOf(LIST_STEP) }
    items.asReversed().take(shown).forEach { m ->
        val open = m.activityId?.let { id -> Modifier.clickable { onOpenActivity(id) }.heightIn(min = 40.dp) } ?: Modifier
        Column(Modifier.fillMaxWidth().then(open), verticalArrangement = Arrangement.Center) {
            LabeledRow(moment(m.atMs, zone), tr("−${m.drop} bpm ze ${m.startBpm}", "−${m.drop} bpm from ${m.startBpm}"))
        }
    }
    if (items.size > shown) TextButton(onClick = { shown += LIST_STEP * 2 }, contentPadding = PaddingValues(0.dp)) { Text(tr("Zobrazit starší", "Show older"), color = DAY_CALM) }
}

@Suppress("FunctionNaming") // Composable funkce se píší s velkým písmenem
@Composable
private fun TrendText(t: HrRecoveryTrend.Trend?) {
    val weeks = HrRecoveryTrend.RECENT_DAYS / 7
    if (t == null) {
        DayNote(
            tr(
                "Na vývoj zatím není dost měření. Stačí ${HrRecoveryTrend.MIN_RECENT} za posledních $weeks týdnů a ${HrRecoveryTrend.MIN_SIMILAR} starší po podobné zátěži.",
                "Not enough measurements for a trend yet. It takes ${HrRecoveryTrend.MIN_RECENT} from the last $weeks weeks and ${HrRecoveryTrend.MIN_SIMILAR} older ones after a similar effort.",
            ),
        )
        return
    }
    val (text, color) = when (t.direction) {
        HrRecoveryTrend.Direction.RISING -> tr("Tep vám klesá rychleji než dřív", "Your heart rate falls faster than before") to Good
        HrRecoveryTrend.Direction.STEADY -> tr("Tep klesá zhruba stejně jako dřív", "Your heart rate falls about the same as before") to Good
        HrRecoveryTrend.Direction.FALLING -> tr("Tep vám klesá pomaleji než dřív", "Your heart rate falls slower than before") to Warn
    }
    Text(text, Modifier.padding(top = 4.dp), color = color, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleMedium)
    DayFacts(listOf(tr("posledních $weeks týdnů", "last $weeks weeks") to "${t.recent} bpm", tr("předtím", "before") to "${t.before} bpm"))
}

@Suppress("FunctionNaming") // Composable funkce se píší s velkým písmenem
@Composable
private fun RecoveryExplanation(lowAgain: Boolean) = MeasurePanel(metricArtwork(MetricType.HR_RECOVERY)) {
    if (lowAgain) {
        WarningLine(
            tr(
                "Po velké námaze vám tep třikrát po sobě klesl nejvýš o ${HrRecoveryTrend.LOW_DROP} za minutu. Aplikace neurčuje diagnózu, ale zmiňte to lékaři.",
                "After hard effort your heart rate fell by ${HrRecoveryTrend.LOW_DROP} or less in a minute three times in a row. The app does not diagnose, but mention it to your doctor.",
            ),
        )
    }
    var open by rememberSaveable { mutableStateOf(false) }
    if (open) {
        listOf(
            tr("Co číslo říká", "What the number says") to tr(
                "O kolik tepů klesne srdce za první minutu po zátěži. Když po podobné námaze klesá rychleji než dřív, bývá to známka lepší kondice.",
                "How far your heart rate falls in the first minute after effort. When it falls faster than before after a similar effort, it is usually a sign of better fitness.",
            ),
            tr("Jedno měření nestačí", "One measurement is not enough") to tr(
                "I při stejné kondici se výsledky mohou lišit zhruba o 17 tepů. Proto sledujte hlavně vývoj.",
                "Even with the same fitness, results can differ by about 17 beats. So watch mainly the trend.",
            ),
            tr("Měřte pokaždé stejně", "Measure the same way") to tr(
                "Zvolte stejnou zátěž, třeba tytéž schody, a po ní vždy stůjte. Chůze nebo sezení pokles změní.",
                "Use the same effort, for example the same stairs, and always stand afterwards. Walking or sitting changes the fall.",
            ),
            tr("Zápěstí a hrudní pás", "Wrist and chest strap") to tr(
                "Hodinky na zápěstí mohou při pohybu a hned po něm měřit nepřesně. Hrudní pás je přesnější.",
                "A watch on the wrist can be inaccurate during movement and right after it. A chest strap is more accurate.",
            ),
            tr("Čísla z aktivit", "Numbers from activities") to tr(
                "Berou se z míst, kde jste aspoň minutu stáli, a z měření hodinek po uložení aktivity. S vlastním měřením se nesrovnávají.",
                "They come from places where you stood for at least a minute, and from the watch's own reading after an activity. They are not compared with your own measurements.",
            ),
            tr("Nízký pokles", "A low fall") to tr(
                "Studie zátěžových testů berou za nízký pokles do ${HrRecoveryTrend.LOW_DROP} tepů za minutu. Když se po velké námaze opakuje, zmiňte ho lékaři.",
                "Studies of exercise tests treat a fall of up to ${HrRecoveryTrend.LOW_DROP} beats in a minute as low. If it repeats after hard effort, mention it to your doctor.",
            ),
        ).forEach { (title, text) ->
            DaySection(title)
            DayDetail(text)
        }
    }
    TextButton(onClick = { open = !open }, contentPadding = PaddingValues(0.dp)) {
        Text(if (open) tr("Skrýt vysvětlení", "Hide the explanation") else tr("Jak číslům rozumět", "How to read the numbers"), color = DAY_CALM, fontWeight = FontWeight.SemiBold)
    }
}

/** Vstup na měření poklesu tepu s posledním výsledkem. */
@Suppress("FunctionNaming") // Composable funkce se píší s velkým písmenem
@Composable
internal fun HrRecoveryEntry(sl: ServiceLocator, today: LocalDate, revision: Any?, onClick: () -> Unit) {
    val zone = rememberSettingsZone(sl)
    val last by io(revision) { measured(sl, rows = 1).lastOrNull() }
    val subtitle = last?.let { if (Instant.ofEpochMilli(it.atMs).atZone(zone).toLocalDate() == today) tr("Dnes změřeno", "Measured today") else moment(it.atMs, zone) }
        ?: tr("Změřit po schodech nebo jiné námaze (asi 3 min)", "Measure after stairs or another effort (about 3 min)")
    MeasurementEntryCard(
        icon = { Icon(PulseIcons.HeartRate, contentDescription = null, tint = Gold, modifier = Modifier.size(20.dp)) },
        title = tr("Pokles tepu po zátěži", "Heart rate recovery"), subtitle = subtitle, value = last?.let { "${it.drop} bpm" }, onClick = onClick,
        artwork = metricArtwork(MetricType.HR_RECOVERY),
    )
}
