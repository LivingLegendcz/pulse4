package app.pulse4.android.ui

import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Remove
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import app.pulse4.android.ble.BreathingViewModel
import app.pulse4.android.ble.MorningHrvResultKeeper
import app.pulse4.android.data.toDomain
import app.pulse4.android.di.ServiceLocator
import app.pulse4.domain.MetricType
import app.pulse4.domain.tr
import app.pulse4.physio.BreathPace
import app.pulse4.physio.BreathingConfig
import app.pulse4.physio.BreathingDetails
import app.pulse4.physio.BreathingFailure
import app.pulse4.physio.BreathingOutcome
import app.pulse4.physio.BreathingPhase
import app.pulse4.physio.BreathingRecord
import app.pulse4.physio.BreathingResult
import app.pulse4.ui.CzechPlural
import app.pulse4.ui.dates
import java.time.Instant
import kotlin.math.roundToInt

private val Muted = Color(0xFF94A3B8)
private const val HISTORY_ROWS = 60
private const val HISTORY_SHOWN = 8
private const val FOLLOWS = 0.6
private const val JOINS = 0.3

internal fun paceText(rate: Double): String =
    if (rate % 1.0 == 0.0) CzechPlural.count(rate.roundToInt(), "dech", "dechy", "dechů", "breath", "breaths") else "${fmt.number(rate, 1)} " + tr("dechu", "breaths")

private fun perMinute(rate: Double) = paceText(rate) + tr(" za minutu", " a minute")

/** Slovy, jak moc tep poslouchá dech. Hranice jsou vlastní, ne z žádné normy, proto se neukazují jako číslo. */
internal fun followText(follow: Double): String = when {
    follow >= FOLLOWS -> tr("Srdce jde s dechem", "Your heart follows your breath")
    follow >= JOINS -> tr("Srdce se k dechu přidává", "Your heart is joining in")
    else -> tr("Srdce se zatím nepřidalo", "Your heart has not joined in yet")
}

@Suppress("FunctionNaming") // Composable funkce se píší s velkým písmenem
@Composable
internal fun BreathingScreen(sl: ServiceLocator, onBack: () -> Unit) {
    val vm: BreathingViewModel = viewModel()
    val snapshot by vm.controller.snapshot.collectAsStateWithLifecycle()
    val connection by vm.controller.connection.collectAsStateWithLifecycle()
    val saved by vm.result.state.collectAsStateWithLifecycle()
    val watchFailure by vm.source.directFailure.collectAsStateWithLifecycle()
    val choice = rememberHrDeviceChoice(sl, vm.client::isBluetoothEnabled)
    val zone = rememberSettingsZone(sl)
    val history by io(saved) {
        sl.db.observations().latestRows(MetricType.BREATHING_HRV.name, HISTORY_ROWS).map { it.toDomain() }
            .mapNotNull { row -> BreathingRecord.parse(row)?.let { BreathingEntryRow(it, dates("d. M. HH:mm", "d MMM HH:mm").format(Instant.ofEpochMilli(row.startUtcMs).atZone(zone))) } }
    }
    var setup by remember { mutableStateOf(BreathingSetup(sl.settings.breathingRate, sl.settings.breathingDurationMs, sl.settings.breathingVibration)) }
    fun change(next: BreathingSetup) {
        setup = next
        sl.settings.breathingRate = next.rate
        sl.settings.breathingDurationMs = next.durationMs
        sl.settings.breathingVibration = next.vibration
    }
    val running = snapshot.let { it != null && it.phase != BreathingPhase.FINISHED }
    val leave = rememberLeaveAction(running, onCancelMeasurement = vm.controller::cancel, onBack = onBack)
    KeepScreenOn(running)
    val done = (snapshot?.outcome as? BreathingOutcome.Done)?.result
    // Nalezené tempo se hned použije; skoro stejně dobré si člověk vybere u výsledku. Otočení displeje volbu nepřepíše.
    var applied by rememberSaveable { mutableStateOf<Long?>(null) }
    LaunchedEffect(done) {
        if (done != null && done.findsRate && applied != done.startMs) {
            applied = done.startMs
            change(setup.copy(rate = done.rate))
        }
    }

    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).verticalScroll(rememberScrollState()).padding(14.dp)) {
        MeasurementHeader(tr("Dýchání", "Breathing"), tr("Pomalý dech s odezvou srdce", "Slow breathing with your heart's response"), leave)
        val snap = snapshot
        when {
            snap != null && running -> BreathingLive(
                snap = snap, connection = connection, vibration = setup.vibration, clock = SystemClock::elapsedRealtime,
                onSkipRest = vm.controller::skipRest, onFinish = vm.controller::finishEarly, onCancel = vm.controller::cancel,
            )
            done != null -> BreathingResultCard(done, setup.rate, onRate = { change(setup.copy(rate = it)) }) {
                ResultSaveRow(saved.status, onSave = vm::saveResultAgain, onDelete = vm::deleteResult, onDone = vm.controller::reset)
            }
            else -> {
                (snap?.outcome as? BreathingOutcome.Failed)?.let { FailureCard(it.reason, watchFailure) }
                if (choice.device == null) HrDevicePanel(choice, connection, enabled = true)
                BreathingSetupCards(
                    setup, canStart = choice.device != null, onChange = ::change,
                    onStart = { choice.start { vm.start(it, BreathingConfig.train(setup.rate ?: BreathPace.DEFAULT_RATE, setup.durationMs)) } },
                    onFind = { choice.start { vm.start(it, BreathingConfig.find()) } },
                )
                if (choice.device != null) HrDevicePanel(choice, connection, enabled = true)
                BreathingHistory(history.orEmpty())
            }
        }
    }
}

internal data class BreathingSetup(val rate: Double?, val durationMs: Long, val vibration: Boolean)
internal class BreathingEntryRow(val details: BreathingDetails, val whenText: String)

@Suppress("FunctionNaming") // Composable funkce se píší s velkým písmenem
@Composable
internal fun BreathingSetupCards(s: BreathingSetup, canStart: Boolean, onChange: (BreathingSetup) -> Unit, onStart: () -> Unit, onFind: () -> Unit) {
    val rate = s.rate ?: BreathPace.DEFAULT_RATE
    MeasurePanel {
        PaceStepper(rate) { onChange(s.copy(rate = it)) }
        Spacer(Modifier.height(8.dp))
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally)) {
            BreathingConfig.DURATION_OPTIONS_MS.forEach { ms ->
                FilterChip(selected = s.durationMs == ms, onClick = { onChange(s.copy(durationMs = ms)) }, label = { Text("${ms / 60_000} min") })
            }
        }
        SettingsSwitch(
            tr("Vibrace", "Vibration"),
            tr("Dlouhá při nádechu, krátká při výdechu. Můžete mít zavřené oči.", "Long when breathing in, short when breathing out. You can keep your eyes closed."),
            checked = s.vibration,
        ) { onChange(s.copy(vibration = it)) }
        Spacer(Modifier.height(10.dp))
        Button(onClick = onStart, enabled = canStart, modifier = Modifier.fillMaxWidth()) { Text(tr("Začít dýchat", "Start breathing")) }
        ButtonNote(
            if (canStart) {
                tr("Nejdřív minutu dýcháte normálně, aby bylo s čím srovnat. Pak vás povede kruh.", "First you breathe normally for a minute to have something to compare with. Then a circle guides you.")
            } else {
                tr("Nejdřív vyberte pás nebo hodinky.", "Choose a strap or a watch first.")
            },
        )
    }
    MeasurePanel {
        Text(tr("Najít moje tempo", "Find my pace"), fontWeight = FontWeight.Bold, color = Color.White)
        DayDetail(
            tr(
                "Každému sedí trochu jiné tempo. Vyzkoušíte pět temp po dvou minutách a aplikace vybere to, při kterém srdce na dech odpovídá nejvíc.",
                "A slightly different pace suits everyone. You try five paces, two minutes each, and the app picks the one your heart responds to most.",
            ),
        )
        Spacer(Modifier.height(6.dp))
        OutlinedButton(onClick = onFind, enabled = canStart, modifier = Modifier.fillMaxWidth()) { Text(tr("Najít moje tempo", "Find my pace")) }
        ButtonNote(tr("Trvá asi 11 minut. Nalezené tempo se samo nastaví.", "Takes about 11 minutes. The pace found is set for you."))
    }
    SafetyCard()
}

@Suppress("FunctionNaming") // Composable funkce se píší s velkým písmenem
@Composable
private fun PaceStepper(rate: Double, onRate: (Double) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        FilledTonalIconButton(onClick = { onRate(rate - BreathPace.STEP) }, enabled = rate > BreathPace.MIN_RATE) {
            Icon(Icons.Outlined.Remove, contentDescription = tr("Pomalejší tempo", "Slower pace"))
        }
        Column(Modifier.weight(1f).padding(horizontal = 8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(paceText(rate), fontSize = 26.sp, fontWeight = FontWeight.ExtraBold, color = Color.White, textAlign = TextAlign.Center)
            Text(tr("za minutu", "a minute"), style = MaterialTheme.typography.labelMedium, color = Muted)
        }
        FilledTonalIconButton(onClick = { onRate(rate + BreathPace.STEP) }, enabled = rate < BreathPace.MAX_RATE) {
            Icon(Icons.Outlined.Add, contentDescription = tr("Rychlejší tempo", "Faster pace"))
        }
    }
}

@Suppress("FunctionNaming") // Composable funkce se píší s velkým písmenem
@Composable
private fun SafetyCard() = MeasurePanel {
    var open by rememberSaveable { mutableStateOf(false) }
    Text(tr("Dýchejte lehce, ne zhluboka", "Breathe lightly, not deeply"), fontWeight = FontWeight.Bold, color = Color.White)
    DayNote(tr("Když se vám zamotá hlava, přestaňte a dýchejte normálně.", "If you feel dizzy, stop and breathe normally."))
    if (open) {
        DaySection(tr("Komu se cvičení nehodí", "Who it is not for"))
        DayDetail(
            tr(
                "S kardiostimulátorem nebo poruchou rytmu výsledek neplatí. S nemocí srdce, plic nebo ledvin a v těhotenství se napřed zeptejte lékaře.",
                "With a pacemaker or an irregular rhythm the result is not valid. With a heart, lung or kidney condition or in pregnancy, ask your doctor first.",
            ),
        )
        DaySection(tr("Co měření neumí", "What it cannot do"))
        DayDetail(
            tr(
                "Nejlepší tempo se může časem měnit. Ve studii ho mělo po týdnu jiné 14 z 21 lidí, proto ho občas najděte znovu.",
                "The best pace can change over time. In one study 14 of 21 people had a different one a week later, so look for it again now and then.",
            ),
        )
        DayDetail(tr("Je to cvičení, ne lékařské vyšetření.", "This is an exercise, not a medical test."))
    }
    TextButton(onClick = { open = !open }, contentPadding = PaddingValues(0.dp)) {
        Text(if (open) tr("Skrýt", "Hide") else tr("Komu se nehodí a co měření neumí", "Who it is not for and its limits"), color = DAY_CALM, fontWeight = FontWeight.SemiBold)
    }
}

@Suppress("FunctionNaming") // Composable funkce se píší s velkým písmenem
@Composable
private fun FailureCard(reason: BreathingFailure, watchFailure: String?) {
    // Kdo cvičení sám zrušil, vysvětlení nepotřebuje.
    if (reason == BreathingFailure.CANCELLED) return
    MeasurePanel {
        Text(tr("Výsledek tentokrát není", "No result this time"), fontWeight = FontWeight.Bold, color = Color.White)
        WarningLine(failureText(reason))
        watchFailure?.let { DayNote(tr("Přímé čtení z hodinek: $it", "Direct reading from the watch: $it")) }
    }
}

private fun failureText(r: BreathingFailure) = when (r) {
    BreathingFailure.NO_SIGNAL -> tr(
        "Zařízení je připojené, ale neposlalo žádný tep. Pás navlhčete a nasaďte, na hodinkách zapněte vysílání tepu.",
        "The device is connected but sent no heart rate. Moisten the strap and put it on, or turn on heart rate broadcasting on the watch.",
    )
    BreathingFailure.NO_RR_INTERVALS -> tr(
        "Zařízení posílá jen tep bez časů mezi údery. Odezva na dech se z něj spočítat nedá, použijte hrudní pás.",
        "The device sends only heart rate without the times between beats. The response to breathing cannot be calculated from it, use a chest strap.",
    )
    BreathingFailure.SIGNAL_LOST -> tr("Tep přestal chodit dřív, než ho bylo dost. Zkontrolujte, že zařízení dobře sedí.", "Heart rate stopped arriving too soon. Check that the device fits well.")
    BreathingFailure.TOO_FEW_BEATS -> tr(
        "Dorazilo málo úderů. Dýchejte aspoň dvě minuty, ruku s hodinkami mějte položenou a řemínek utáhněte.",
        "Too few beats arrived. Breathe for at least two minutes, rest the arm with the watch and tighten its band.",
    )
    BreathingFailure.NOT_FOLLOWED -> tr(
        "Tep se nevlnil v tempu kruhu, takže nejde poctivě říct, které tempo je vaše. Zkuste to znovu v klidu a dýchejte s kruhem.",
        "Your heart rate did not move at the pace of the circle, so your best pace cannot be told honestly. Try again at rest and breathe with the circle.",
    )
    BreathingFailure.DISCONNECTED -> tr("Spojení se nepodařilo nebo se přerušilo příliš brzy.", "The connection failed or was lost too soon.")
    BreathingFailure.CANCELLED -> ""
}

@Suppress("FunctionNaming") // Composable funkce se píší s velkým písmenem
@Composable
internal fun BreathingResultCard(r: BreathingResult, rate: Double?, onRate: (Double) -> Unit, actions: @Composable () -> Unit) = MeasurePanel {
    if (r.findsRate) {
        Text(tr("Vaše tempo", "Your pace"), color = MetricPalette.Breathing, fontWeight = FontWeight.Bold)
        DayHeadline(perMinute(r.rate))
        DayDetail(
            if (r.close.isEmpty()) {
                tr("Při něm srdce odpovídalo na dech nejvíc. Je nastavené pro další cvičení.", "Your heart responded to your breath most at this pace. It is set for your next exercise.")
            } else {
                tr("Skoro stejně vyšlo i jiné tempo. Nechte si to, které je vám příjemnější.", "Another pace came out almost the same. Keep the one that feels better.")
            },
        )
        if (r.close.isNotEmpty()) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            (r.close + r.rate).sortedDescending().forEach { FilterChip(selected = rate == it, onClick = { onRate(it) }, label = { Text(paceText(it)) }) }
        }
        DaySection(tr("O kolik se tep s dechem zvedl a klesl", "How much your heart rate rose and fell with each breath"))
        PaceBars(r)
    } else {
        Text(perMinute(r.rate), color = MetricPalette.Breathing, fontWeight = FontWeight.Bold)
        DayHeadline(followText(r.follow))
        DayDetail(
            tr("S každým dechem se srdce zrychlilo a zpomalilo asi o ", "With each breath your heart sped up and slowed down by about ") +
                CzechPlural.count(r.swingBpm.roundToInt(), "tep", "tepy", "tepů", "beat", "beats") + tr(" za minutu.", " a minute."),
        )
    }
    val before = r.before
    if (before == null) {
        DayFacts(listOf("HRV (RMSSD)" to "${fmt.number(r.during.rmssdMs, 0)} ms", tr("Tep", "Heart rate") to "${fmt.number(r.during.meanBpm, 0)} bpm"))
    } else {
        DaySection(tr("V klidu před cvičením a při dýchání", "At rest before and while breathing"))
        LabeledRow("HRV (RMSSD)", "${fmt.number(before.rmssdMs, 0)} → ${fmt.number(r.during.rmssdMs, 0)} ms")
        LabeledRow(tr("Průměrný tep", "Average heart rate"), "${fmt.number(before.meanBpm, 0)} → ${fmt.number(r.during.meanBpm, 0)} bpm")
        DayNote(
            tr(
                "Při pomalém dechu je HRV vyšší u každého. Do ranního HRV se proto nepočítá.",
                "HRV is higher for everyone during slow breathing. That is why it does not count towards morning HRV.",
            ),
        )
    }
    if (r.during.artifactRatio > MANY_GAPS) {
        WarningLine(tr("Chybělo ${fmt.number(r.during.artifactRatio * 100, 0)} % úderů, čísla berte s rezervou.", "${fmt.number(r.during.artifactRatio * 100, 0)} % of beats were missing, treat the numbers with caution."))
    }
    Spacer(Modifier.height(10.dp))
    actions()
}

private const val MANY_GAPS = 0.05

/** Vyzkoušená tempa pod sebou; nejdelší pruh je nejsilnější odezva. */
@Suppress("FunctionNaming") // Composable funkce se píší s velkým písmenem
@Composable
private fun PaceBars(r: BreathingResult) {
    val top = r.stages.maxOfOrNull { it.response?.swingBpm ?: 0.0 }?.coerceAtLeast(1.0) ?: 1.0
    r.stages.sortedByDescending { it.rate }.forEach { s ->
        val best = s.rate == r.rate
        val value = s.response?.swingBpm?.takeIf { s.usable }
        Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
            LabeledRow(
                paceText(s.rate) + if (best) tr(" · nejlepší", " · best") else "",
                value?.let { "${fmt.number(it, 1)} bpm" } ?: tr("nejde vyhodnotit", "cannot be evaluated"),
            )
            Box(Modifier.fillMaxWidth().height(8.dp).background(Color(0xFF1E293B), RoundedCornerShape(4.dp))) {
                if (value != null) {
                    Box(
                        Modifier.fillMaxWidth((value / top).toFloat().coerceIn(0.02f, 1f)).height(8.dp)
                            .background(if (best) MetricPalette.Breathing else Color(0xFF475569), RoundedCornerShape(4.dp)),
                    )
                }
            }
        }
    }
}

internal fun breathingTitle(d: BreathingDetails) = if (d.findsRate) tr("Hledání dechového tempa", "Finding my breathing pace") else tr("Dýchání", "Breathing")

@Suppress("FunctionNaming") // Composable funkce se píší s velkým písmenem
@Composable
internal fun BreathingReadings(d: BreathingDetails) {
    LabeledRow(if (d.findsRate) tr("Nalezené tempo", "Pace found") else tr("Tempo", "Pace"), perMinute(d.rate))
    LabeledRow(tr("Vlna tepu s dechem", "Heart rate wave with breath"), "${fmt.number(d.swingBpm, 0)} bpm")
    d.rmssdMs?.let { now -> LabeledRow("HRV (RMSSD)", d.rmssdBeforeMs?.let { "${fmt.number(it, 0)} → ${fmt.number(now, 0)} ms" } ?: "${fmt.number(now, 0)} ms") }
    d.durationS?.let { LabeledRow(tr("Délka", "Duration"), formatMmSs(it * 1000)) }
}

@Suppress("FunctionNaming") // Composable funkce se píší s velkým písmenem
@Composable
internal fun BreathingHistory(rows: List<BreathingEntryRow>) {
    if (rows.isEmpty()) return
    MeasurePanel {
        Text(tr("Poslední cvičení", "Latest exercises"), fontWeight = FontWeight.Bold, color = Color.White)
        DayNote(tr("Tempo a o kolik se tep s dechem vlnil", "Pace and how much your heart rate moved with your breath"))
        rows.take(HISTORY_SHOWN).forEach { row ->
            val d = row.details
            LabeledRow(row.whenText + if (d.findsRate) tr(" · hledání", " · finding") else "", "${paceText(d.rate)} · ${fmt.number(d.swingBpm, 0)} bpm")
        }
    }
}

/** Vstup na dýchání v Měření v klidu. */
@Suppress("FunctionNaming") // Composable funkce se píší s velkým písmenem
@Composable
internal fun BreathingEntry(onClick: () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = Color(0xFF131722)),
    ) {
        Box {
            ArtworkImage(metricArtwork(MetricType.BREATHING_HRV), null, Modifier.matchParentSize(), alpha = 0.3f)
            Row(Modifier.padding(horizontal = 14.dp, vertical = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(PulseIcons.Respiration, contentDescription = null, tint = MetricPalette.Breathing, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(tr("Dýchání", "Breathing"), fontWeight = FontWeight.Bold, color = Color.White)
                    Text(
                        tr("Pomalý dech s živou odezvou srdce a hledání vašeho tempa", "Slow breathing with your heart's live response, and finding your pace"),
                        style = MaterialTheme.typography.bodySmall, color = Color(0xFFCBD5E1),
                    )
                }
                Text(tr("Dýchat", "Breathe"), fontWeight = FontWeight.Bold, color = Color.White)
            }
        }
    }
}
