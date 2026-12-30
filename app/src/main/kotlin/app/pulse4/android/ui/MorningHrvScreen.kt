package app.pulse4.android.ui

import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Bluetooth
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.activity.compose.BackHandler
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import app.pulse4.android.R
import app.pulse4.android.ble.HeartRateDevicePicker
import app.pulse4.android.ble.HeartRateScanner
import app.pulse4.android.ble.HrDeviceSearch
import app.pulse4.android.ble.HrSearchState
import app.pulse4.android.ble.HrConnectionState
import app.pulse4.android.ble.MorningHrvResultKeeper
import app.pulse4.android.ble.MorningHrvViewModel
import app.pulse4.android.ble.PickedHrDevice
import app.pulse4.android.data.toDomain
import app.pulse4.android.di.ServiceLocator
import app.pulse4.domain.MetricObservation
import app.pulse4.domain.MetricType
import app.pulse4.domain.Quality
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.domain.tr
import app.pulse4.physio.MorningHrvConfig
import app.pulse4.physio.MorningHrvOutcome
import app.pulse4.physio.MorningHrvPhase
import app.pulse4.physio.MorningHrvRecord
import app.pulse4.physio.MorningHrvRejectReason
import app.pulse4.physio.MorningHrvSnapshot
import app.pulse4.physio.MorningHrvTrend
import app.pulse4.physio.MorningHrvWarning
import app.pulse4.physio.SensorContact
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale

private val CardBg = Color(0xFF131722)
private val CardBorder = Color(0xFF232A3B)
private val Muted = Color(0xFF94A3B8)
private val Accent = Color(0xFF38BDF8)
private val Good = Color(0xFF10B981)
private val Warn = Color(0xFFF59E0B)
private val Bad = Color(0xFFEF4444)

private const val HISTORY_DAYS = 60

/** Hodinky nemají vysílat tep celý den: stačí na dobu měření, běžná data chodí dál přes účet nebo z hodinek. */
internal val WATCH_BROADCAST_NOTE get() =
    tr(
        "Hodinky Garmin spárované s telefonem aplikace zkusí číst přímo. Ostatním zapněte vysílání tepu jen na dobu tohoto měření a potom ho vypněte. ",
        "The app tries to read a Garmin watch paired with the phone directly. On others, turn on heart rate broadcasting only for this measurement and turn it off afterwards. ",
    ) +
        tr("Noční HRV, spánek a ostatní data z hodinek chodí dál jako obvykle.", "Nightly HRV, sleep and other watch data keep coming as usual.")
internal val BROADCAST_OFF_NOTE get() = tr(
    "Aplikace se od zařízení odpojila. Vysílání tepu na hodinkách teď můžete vypnout.",
    "The app has disconnected from the device. You can turn off heart rate broadcasting on the watch now.",
)

/**
 * Ranní měření HRV přes standardní Bluetooth Heart Rate profil (hrudní pás, hodinky ve vysílání tepu).
 * Výběr zařízení jde přes CompanionDeviceManager, výpočet a stavový automat jsou v modulu `:physio`.
 */
@Composable
fun MorningHrvScreen(sl: ServiceLocator, onBack: () -> Unit) {
    val ctx = LocalContext.current
    val vm: MorningHrvViewModel = viewModel()
    val client = vm.client
    val controller = vm.controller

    val snapshot by controller.snapshot.collectAsStateWithLifecycle()
    val connection by controller.connection.collectAsStateWithLifecycle()
    val viaWatch by vm.source.direct.collectAsStateWithLifecycle()
    val watchFailure by vm.source.directFailure.collectAsStateWithLifecycle()
    val zoneIdStr by sl.settings.zoneIdFlow.collectAsStateWithLifecycle()
    val zone = remember(zoneIdStr) { runCatchingCancellable { ZoneId.of(zoneIdStr) }.getOrDefault(ZoneId.systemDefault()) }

    var device by remember {
        mutableStateOf(
            sl.settings.hrDeviceAddress?.let { PickedHrDevice(it, sl.settings.hrDeviceName, null, sl.settings.hrDeviceAssociationId) },
        )
    }
    var durationMs by remember { mutableLongStateOf(sl.settings.morningHrvDurationMs) }
    var anyDevice by rememberSaveable { mutableStateOf(false) }
    var message by rememberSaveable { mutableStateOf<String?>(null) }
    // Uložení výsledku drží ViewModel: přijaté měření se uloží samo a stav přežije otočení (H2-V02).
    val resultState by vm.result.state.collectAsStateWithLifecycle()
    val today by rememberToday(sl)

    val running = snapshot?.phase.let { it != null && it != MorningHrvPhase.FINISHED }
    val leave = rememberLeaveAction(running, onCancelMeasurement = controller::cancel, onBack = onBack)
    // Displej během měření nezhasíná (jinak by systém mohl omezit aplikaci a spojení).
    val view = LocalView.current
    DisposableEffect(running) {
        view.keepScreenOn = running
        onDispose { view.keepScreenOn = false }
    }

    var showPicker by rememberSaveable { mutableStateOf(false) }
    // Systémový dialog se zavřel bez výběru (typicky prázdný seznam): ukázat rady, co zkusit.
    var showTips by rememberSaveable { mutableStateOf(false) }
    fun keepDevice(picked: PickedHrDevice) {
        val old = device
        if (old != null && old.address != picked.address) HeartRateDevicePicker.forget(ctx, old.address, old.associationId)
        device = picked
        sl.settings.hrDeviceAddress = picked.address
        sl.settings.hrDeviceName = picked.name
        sl.settings.hrDeviceAssociationId = picked.associationId
        message = null
        showTips = false
    }
    val chooser = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { res ->
        val picked = if (res.resultCode == Activity.RESULT_OK) HeartRateDevicePicker.parseResult(res.data) else null
        if (picked != null) keepDevice(picked) else showTips = true
    }
    fun systemPicker() = HeartRateDevicePicker.request(
        context = ctx,
        anyDevice = anyDevice,
        executor = ContextCompat.getMainExecutor(ctx),
        onChooser = { sender -> chooser.launch(IntentSenderRequest.Builder(sender).build()) },
        onError = { message = it },
    )
    val enableBluetooth = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (client.isBluetoothEnabled()) showPicker = true else message = tr(
            "Bluetooth je vypnutý. Zapněte ho a zkuste to znovu.",
            "Bluetooth is off. Turn it on and try again.",
        )
    }
    // Android 12+: vlastní hledání (vidí i hodinky připojené přes Garmin Connect a radí, když nic nenajde).
    fun openPicker() {
        message = null
        when {
            !HeartRateScanner.isAvailable() -> systemPicker()
            client.isBluetoothEnabled() -> showPicker = true
            else -> runCatchingCancellable { enableBluetooth.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)) }
                .onFailure { message = tr("Bluetooth je vypnutý. Zapněte ho a zkuste to znovu.", "Bluetooth is off. Turn it on and try again.") }
        }
    }
    val scanPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
        if (granted.values.all { it }) openPicker() else message = tr(
            "Bez oprávnění „Zařízení v okolí“ nejde pás ani hodinky najít.",
            "A strap or watch cannot be found without the “Nearby devices” permission.",
        )
    }

    fun startMeasurement() {
        val d = device ?: return
        if (!client.isBluetoothEnabled()) {
            message = tr("Bluetooth je vypnutý. Zapněte ho a zkuste to znovu.", "Bluetooth is off. Turn it on and try again.")
            return
        }
        message = null
        vm.start(d, MorningHrvConfig(measureMs = durationMs))
    }

    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startMeasurement() else message = tr(
            "Bez oprávnění „Zařízení v okolí“ se nelze k pásu připojit.",
            "Connecting to the strap is not possible without the “Nearby devices” permission.",
        )
    }

    val history by io(listOf(zoneIdStr, today, resultState)) {
        sl.db.observations()
            .forTypeInRange(MetricType.HRV_MORNING.name, today.minusDays(HISTORY_DAYS.toLong()).toString(), today.toString())
            .map { it.toDomain() }
    }

    Column(
        Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .verticalScroll(rememberScrollState())
            .padding(14.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = leave) {
                Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = tr("Zpět", "Back"), tint = Accent, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(4.dp))
                Text(tr("Zpět", "Back"), fontWeight = FontWeight.Bold, color = Accent)
            }
            Spacer(Modifier.width(4.dp))
            Column {
                Text(tr("Ranní měření HRV", "Morning HRV measurement"), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.ExtraBold, color = Color.White)
                Text(tr(
                    "Bluetooth pás nebo hodinky ve vysílání tepu",
                    "Bluetooth strap or a watch broadcasting heart rate",
                ), style = MaterialTheme.typography.labelSmall, color = Muted)
            }
        }

        DeviceCard(
            device = device,
            connection = connection,
            enabled = !running,
            anyDevice = anyDevice,
            onAnyDeviceChange = { anyDevice = it },
            onPick = {
                if (HeartRateScanner.isAvailable() && !HeartRateScanner.canScan(ctx)) scanPermission.launch(HeartRateScanner.permissions) else openPicker()
            },
            onForget = {
                device?.let { HeartRateDevicePicker.forget(ctx, it.address, it.associationId) }
                device = null
                sl.settings.hrDeviceAddress = null
                sl.settings.hrDeviceName = null
                sl.settings.hrDeviceAssociationId = null
            },
        )

        message?.let { Text(it, color = Bad, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 8.dp)) }
        if (showTips && device == null) {
            val tips = HrDeviceSearch.tips(HrSearchState(client.isBluetoothEnabled(), true, anyDevice, 0, Build.VERSION.SDK_INT))
            PanelCard {
                Text(tr("Zařízení se nenašlo? Zkuste:", "Device not found? Try:"), fontWeight = FontWeight.Bold, color = Color.White)
                tips.forEach { Text("• $it", style = MaterialTheme.typography.bodySmall, color = Muted, modifier = Modifier.padding(top = 4.dp)) }
            }
        }
        if (showPicker) {
            HrDevicePickerDialog(
                anyDevice = anyDevice,
                onAnyDeviceChange = { anyDevice = it },
                onPicked = { showPicker = false; keepDevice(it) },
                onSystemPicker = { showPicker = false; systemPicker() },
                onDismiss = { showPicker = false },
            )
        }

        val snap = snapshot
        when {
            snap == null -> SetupCard(
                durationMs = durationMs,
                canStart = device != null,
                onDuration = {
                    durationMs = it
                    sl.settings.morningHrvDurationMs = it
                },
                onStart = {
                    if (HeartRateDevicePicker.hasConnectPermission(ctx)) {
                        startMeasurement()
                    } else {
                        HeartRateDevicePicker.connectPermission()?.let { permission.launch(it) }
                    }
                },
            )
            snap.phase != MorningHrvPhase.FINISHED -> LiveCard(
                snap = snap,
                connection = connection,
                viaWatch = viaWatch,
                onReconnect = ::startMeasurement,
                onFinish = { controller.finishEarly() },
                onCancel = { controller.cancel() },
            )
            else -> ResultCard(
                outcome = snap.outcome,
                viaWatch = viaWatch,
                watchFailure = watchFailure,
                history = history.orEmpty(),
                zone = zone,
                saveStatus = resultState.status,
                onSave = { vm.saveResultAgain() },
                onDelete = { vm.deleteResult() },
                onAgain = { controller.reset() },
            )
        }

        HistoryCard(history.orEmpty(), zone, today)
    }
}

@Composable
private fun PanelCard(content: @Composable ColumnScope.() -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(1.dp, CardBorder),
        colors = CardDefaults.cardColors(containerColor = CardBg),
    ) { Column(Modifier.padding(14.dp), content = content) }
}

@Composable
private fun DeviceCard(
    device: PickedHrDevice?,
    connection: HrConnectionState,
    enabled: Boolean,
    anyDevice: Boolean,
    onAnyDeviceChange: (Boolean) -> Unit,
    onPick: () -> Unit,
    onForget: () -> Unit,
) = PanelCard {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(Icons.Outlined.Bluetooth, contentDescription = null, tint = Accent, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(8.dp))
        Column(Modifier.weight(1f)) {
            Text(device?.name ?: device?.address ?: tr("Žádné zařízení", "No device"), fontWeight = FontWeight.Bold, color = Color.White)
            Text(connectionLabel(connection, device != null), style = MaterialTheme.typography.bodySmall, color = Muted)
        }
    }
    Spacer(Modifier.height(10.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = onPick, enabled = enabled) { Text(if (device == null) tr("Vybrat zařízení", "Choose device") else tr("Změnit", "Change")) }
        if (device != null) OutlinedButton(onClick = onForget, enabled = enabled) { Text(tr("Zapomenout", "Forget")) }
    }
    if (device != null) ButtonNote(stringResource(R.string.note_hrv_forget))
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 4.dp)) {
        FilterChip(
            selected = anyDevice,
            onClick = { onAnyDeviceChange(!anyDevice) },
            enabled = enabled,
            label = { Text(tr("Hledat všechna BLE zařízení", "Search all BLE devices")) },
        )
    }
    ButtonNote(stringResource(R.string.note_hrv_all_devices))
    Text(
        tr(
            "Nejpřesnější je hrudní pás. Hodinky Garmin spárované s telefonem aplikace zkusí číst přímo. U ostatních zapněte vysílání tepu; ",
            "A chest strap is the most accurate. The app tries to read a Garmin watch paired with the phone directly. On others, turn on heart rate broadcasting; ",
        ) +
            tr(
                "některé modely posílají jen tep bez RR intervalů a HRV z nich spočítat nejde. ",
                "some models send only heart rate without RR intervals, and HRV cannot be calculated from them. ",
            ) +
            tr("Hodinky už spárované s telefonem najdete v seznamu jako připojené k telefonu.", "A watch already paired with the phone is listed as connected to the phone."),
        modifier = Modifier.padding(top = 8.dp),
        style = MaterialTheme.typography.bodySmall,
        color = Muted,
    )
}

private fun connectionLabel(c: HrConnectionState, hasDevice: Boolean): String = when (c) {
    HrConnectionState.Idle -> if (hasDevice) tr("Připraveno", "Ready") else tr("Vyberte pás nebo hodinky se službou Heart Rate", "Choose a strap or watch with the Heart Rate service")
    HrConnectionState.WaitingForWatch -> tr("Čekám, až se dočtou data z hodinek…", "Waiting for the watch data to finish loading…")
    HrConnectionState.Connecting -> tr("Připojování…", "Connecting…")
    HrConnectionState.DiscoveringServices -> tr("Zjišťování služeb…", "Finding services…")
    is HrConnectionState.Connected -> tr("Připojeno", "Connected") + (c.batteryPercent?.let { tr(" · baterie $it %", " · battery $it %") } ?: "")
    is HrConnectionState.Disconnected -> c.reason ?: tr("Odpojeno", "Disconnected")
    is HrConnectionState.Failed -> c.reason
}

@Composable
private fun SetupCard(durationMs: Long, canStart: Boolean, onDuration: (Long) -> Unit, onStart: () -> Unit) = PanelCard {
    Text(tr("Postup", "Steps to follow"), fontWeight = FontWeight.Bold, color = Color.White)
    Text(
        tr(
            "Měřte hned po probuzení, vleže, před kávou a telefonem. Navlhčete pás, lehněte si a klidně dýchejte. ",
            "Measure right after waking, lying down, before coffee and your phone. Moisten the strap, lie down and breathe calmly. ",
        ) +
            tr(
                "Prvních 30 s je ustálení, pak běží samotné měření. Pro srovnatelné výsledky měřte každý den stejně. ",
                "The first 30 s are for settling, then the measurement itself runs. For comparable results measure the same way every day. ",
            ) +
            WATCH_BROADCAST_NOTE,
        style = MaterialTheme.typography.bodySmall,
        color = Muted,
        modifier = Modifier.padding(top = 4.dp),
    )
    Spacer(Modifier.height(10.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        MorningHrvConfig.DURATION_OPTIONS_MS.forEach { ms ->
            FilterChip(selected = durationMs == ms, onClick = { onDuration(ms) }, label = { Text("${ms / 60_000} min") })
        }
    }
    ButtonNote(stringResource(R.string.note_hrv_length))
    Spacer(Modifier.height(8.dp))
    Button(onClick = onStart, enabled = canStart, modifier = Modifier.fillMaxWidth()) { Text(tr("Začít měření", "Start measuring")) }
}

@Composable
private fun LiveCard(
    snap: MorningHrvSnapshot,
    connection: HrConnectionState,
    viaWatch: Boolean,
    onReconnect: () -> Unit,
    onFinish: () -> Unit,
    onCancel: () -> Unit,
) = PanelCard {
    val waitingLong = snap.silent && snap.phase == MorningHrvPhase.WAITING_FOR_SIGNAL
    val noBeatYet = waitingLong && !viaWatch
    val phaseLabel = when (snap.phase) {
        MorningHrvPhase.WAITING_FOR_SIGNAL -> if (connection is HrConnectionState.Connected) tr("Čekám na první tep…", "Waiting for the first heartbeat…") else connectionLabel(connection, true)
        MorningHrvPhase.SETTLING -> tr("Ustálení · ${formatMmSs(snap.phaseTotalMs - snap.phaseElapsedMs)}", "Settling · ${formatMmSs(snap.phaseTotalMs - snap.phaseElapsedMs)}")
        MorningHrvPhase.MEASURING -> tr(
            "Měření · zbývá ${formatMmSs(snap.phaseTotalMs - snap.phaseElapsedMs)}",
            "Measuring · ${formatMmSs(snap.phaseTotalMs - snap.phaseElapsedMs)} left",
        )
        else -> ""
    }
    Text(phaseLabel, fontWeight = FontWeight.Bold, color = Color.White)
    if (snap.phaseTotalMs > 0) {
        LinearProgressIndicator(
            progress = { (snap.phaseElapsedMs.toFloat() / snap.phaseTotalMs).coerceIn(0f, 1f) },
            modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
            color = if (snap.phase == MorningHrvPhase.SETTLING) Muted else Accent,
        )
    }
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        BigStat(tr("Tep", "Heart rate"), snap.liveBpm?.toString() ?: "–", "bpm")
        BigStat("RMSSD", snap.liveRmssdMs?.let { fmt0(it) } ?: "–", "ms")
        BigStat(tr("Údery", "Beats"), snap.beats.toString(), "")
    }
    snap.artifactRatio?.let { LabeledRow(stringResource(R.string.physio_hrv_artifacts_and_dropouts), fmtPct(it)) }
    if (snap.contact == SensorContact.NOT_DETECTED) {
        WarningLine(tr("Senzor nehlásí kontakt s kůží. Navlhčete elektrody a upravte pás.", "The sensor reports no skin contact. Moisten the electrodes and adjust the strap."))
    }
    if (viaWatch) Text(stringResource(R.string.hrv_via_watch), style = MaterialTheme.typography.bodySmall, color = Muted, modifier = Modifier.padding(top = 4.dp))
    if (snap.silent) {
        WarningLine(
            stringResource(
                when {
                    noBeatYet -> R.string.hrv_no_beat_yet
                    waitingLong -> R.string.hrv_watch_no_beat_yet
                    viaWatch -> R.string.hrv_watch_beat_stopped
                    else -> R.string.hrv_beat_stopped
                },
            ),
        )
    }
    if (snap.noRrWarning) {
        WarningLine(tr(
            "Zařízení zatím posílá jen tep, bez časů mezi údery (RR intervalů). Když za chvíli nepřijdou, měření skončí.",
            "The device sends only heart rate so far, without the times between beats (RR intervals). If they do not arrive soon, the measurement ends.",
        ))
    }
    Spacer(Modifier.height(8.dp))
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (noBeatYet) Button(onClick = onReconnect) { Text(stringResource(R.string.hrv_reconnect)) }
        if (snap.phase == MorningHrvPhase.MEASURING) Button(onClick = onFinish) { Text(tr("Ukončit a vyhodnotit", "Stop and evaluate")) }
        OutlinedButton(onClick = onCancel) { Text(tr("Zrušit", "Cancel")) }
    }
    if (snap.phase == MorningHrvPhase.MEASURING) ButtonNote(stringResource(R.string.note_hrv_finish))
    if (noBeatYet) ButtonNote(stringResource(R.string.note_hrv_reconnect))
}

@Composable
private fun ResultCard(
    outcome: MorningHrvOutcome?,
    viaWatch: Boolean,
    watchFailure: String?,
    history: List<MetricObservation>,
    zone: ZoneId,
    saveStatus: MorningHrvResultKeeper.Status,
    onSave: () -> Unit,
    onDelete: () -> Unit,
    onAgain: () -> Unit,
) = PanelCard {
    when (outcome) {
        is MorningHrvOutcome.Accepted -> {
            val m = outcome.metrics
            Text(tr("Výsledek", "Result"), fontWeight = FontWeight.Bold, color = Color.White)
            Text(if (viaWatch) stringResource(R.string.hrv_watch_result) else BROADCAST_OFF_NOTE, style = MaterialTheme.typography.bodySmall, color = Muted)
            Row(verticalAlignment = Alignment.Bottom, modifier = Modifier.padding(top = 6.dp)) {
                Text(fmt0(m.rmssdMs), fontSize = 44.sp, fontWeight = FontWeight.ExtraBold, color = Color.White)
                Text(" ms RMSSD", color = Muted, modifier = Modifier.padding(bottom = 8.dp))
            }
            val date = Instant.ofEpochMilli(outcome.startUtcMs).atZone(zone).toLocalDate()
            // Náhled trendu počítá s tímto měřením stejně, jako se bude počítat po uložení (včetně jeho kvality).
            val pending = MorningHrvRecord.observation(outcome, null, zone.id, date.toString())
            val daily = MorningHrvTrend.dailyValues(history.filter { it.id != pending.id } + pending, zone)
            TrendLine(MorningHrvTrend.evaluate(daily, date))
            LabeledRow("lnRMSSD", String.format(Locale.ROOT, "%.2f", m.lnRmssd))
            LabeledRow(tr("Průměrný tep", "Average heart rate"), "${fmt0(m.meanHrBpm)} bpm")
            LabeledRow("SDNN", "${fmt0(m.sdnnMs)} ms")
            LabeledRow("pNN50", fmtPct(m.pnn50))
            LabeledRow(tr("Platné údery", "Valid beats"), "${m.acceptedBeats} z ${m.totalBeats}")
            LabeledRow(stringResource(R.string.physio_hrv_artifacts_and_dropouts), fmtPct(m.artifactRatio))
            LabeledRow(tr("Délka", "Duration"), formatMmSs(outcome.endUtcMs - outcome.startUtcMs))
            outcome.warnings.forEach { WarningLine(warningText(it)) }
            when (outcome.quality) {
                Quality.OK -> Unit
                Quality.ESTIMATED -> WarningLine(stringResource(R.string.physio_hrv_saved_estimated))
                Quality.SUSPECT -> WarningLine(stringResource(R.string.physio_hrv_saved_suspect))
            }
            Spacer(Modifier.height(8.dp))
            ResultSaveRow(saveStatus, onSave = onSave, onDelete = onDelete, onDone = onAgain)
        }
        is MorningHrvOutcome.Rejected -> {
            Text(tr("Měření nelze vyhodnotit", "The measurement cannot be evaluated"), fontWeight = FontWeight.Bold, color = Color.White)
            // Bez jediného tepu vysílání nejspíš neběží: rada ho vypnout by šla proti radě ho zapnout.
            if (!viaWatch && outcome.reason != MorningHrvRejectReason.NO_SIGNAL) Text(BROADCAST_OFF_NOTE, style = MaterialTheme.typography.bodySmall, color = Muted)
            WarningLine(rejectText(outcome.reason))
            watchFailure?.let { Text(stringResource(R.string.hrv_watch_failed, it), style = MaterialTheme.typography.bodySmall, color = Muted, modifier = Modifier.padding(top = 6.dp)) }
            outcome.metrics?.let { LabeledRow(stringResource(R.string.physio_hrv_artifacts_and_dropouts), fmtPct(it.artifactRatio)) }
            Spacer(Modifier.height(8.dp))
            Button(onClick = onAgain) { Text(tr("Zkusit znovu", "Try again")) }
        }
        null -> Button(onClick = onAgain) { Text(tr("Zpět", "Back")) }
    }
}

/**
 * Stav se týká 7denního průměru, ne dnešní hodnoty; doporučení ubrat se ukáže jen podle
 * [MorningHrvTrend.Evaluation.adviseEasierDay].
 */
@Composable
private fun TrendLine(trend: MorningHrvTrend.Evaluation) {
    val (text, color) = when (trend.status) {
        MorningHrvTrend.Status.WITHIN -> stringResource(R.string.physio_hrv_trend_within) to Good
        MorningHrvTrend.Status.ABOVE -> stringResource(R.string.physio_hrv_trend_above) to Accent
        MorningHrvTrend.Status.BELOW -> stringResource(R.string.physio_hrv_trend_below) to Warn
        MorningHrvTrend.Status.NOT_ENOUGH_DATA ->
            if (trend.historyCount < MorningHrvTrend.MIN_HISTORY) {
                stringResource(R.string.physio_hrv_trend_need_history, MorningHrvTrend.MIN_HISTORY, trend.historyCount) to Muted
            } else {
                stringResource(R.string.physio_hrv_trend_need_recent, MorningHrvTrend.MIN_RECENT, trend.recentCount) to Muted
            }
    }
    Text(text, color = color, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodyMedium)
    trend.baseline7Ms?.let { LabeledRow(tr("Průměr 7 dní", "7-day average"), "${fmt0(it)} ms") }
    val low = trend.normalLowMs
    val high = trend.normalHighMs
    if (low != null && high != null) {
        LabeledRow(stringResource(R.string.physio_hrv_band_label, MorningHrvTrend.BASELINE_DAYS), "${fmt0(low)}–${fmt0(high)} ms")
    }
    if (trend.status == MorningHrvTrend.Status.BELOW) {
        WarningLine(stringResource(R.string.physio_hrv_advice_week))
    } else if (trend.twoLowDays) {
        WarningLine(stringResource(R.string.physio_hrv_advice_two_days))
    }
}

@Composable
private fun HistoryCard(history: List<MetricObservation>, zone: ZoneId, today: LocalDate) {
    if (history.isEmpty()) return
    PanelCard {
        Text(tr("Poslední ranní měření", "Latest morning measurements"), fontWeight = FontWeight.Bold, color = Color.White)
        TrendLine(MorningHrvTrend.evaluate(MorningHrvTrend.dailyValues(history, zone), today))
        Spacer(Modifier.height(6.dp))
        history.sortedByDescending { it.startUtcMs }.take(14).forEach { o ->
            val d = MorningHrvRecord.parseOrigin(o.origin)
            val day = Instant.ofEpochMilli(o.startUtcMs).atZone(zone)
            val label = app.pulse4.ui.dates("d. M. HH:mm", "d MMM HH:mm").format(day) +
                (if (o.quality != Quality.OK) " · ${qualityLabel(o.quality)}" else "")
            val value = "${fmt0(o.value)} ms" + (d?.meanHrBpm?.let { " · ${fmt0(it)} bpm" } ?: "")
            LabeledRow(label, value)
        }
    }
}

@Composable
private fun BigStat(label: String, value: String, unit: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(label, style = MaterialTheme.typography.labelSmall, color = Muted)
        Text(value, fontSize = 28.sp, fontWeight = FontWeight.ExtraBold, color = Color.White)
        if (unit.isNotEmpty()) Text(unit, style = MaterialTheme.typography.labelSmall, color = Muted)
    }
}

@Composable
private fun WarningLine(text: String) {
    Row(verticalAlignment = Alignment.Top, modifier = Modifier.padding(top = 6.dp)) {
        Icon(Icons.Outlined.WarningAmber, contentDescription = null, tint = Warn, modifier = Modifier.size(16.dp))
        Spacer(Modifier.width(6.dp))
        Text(text, style = MaterialTheme.typography.bodySmall, color = Color(0xFFFCD34D))
    }
}

internal fun qualityLabel(q: Quality) = when (q) {
    Quality.OK -> tr("v pořádku", "fine")
    Quality.ESTIMATED -> tr("orientační", "approximate")
    Quality.SUSPECT -> tr("podezřelé", "suspicious")
}

private fun warningText(w: MorningHrvWarning) = when (w) {
    MorningHrvWarning.SHORTENED -> tr("Měření bylo kratší než nastavená délka.", "The measurement was shorter than the set duration.")
    MorningHrvWarning.CONTACT_LOST -> tr("Senzor během měření ztrácel kontakt s kůží.", "The sensor kept losing skin contact during the measurement.")
    MorningHrvWarning.ELEVATED_ARTIFACTS -> tr(
        "Vyšší podíl rušení nebo výpadků (nad 5 %); výsledek berte s rezervou.",
        "A higher share of noise or dropouts (above 5 %); treat the result with caution.",
    )
}

private fun rejectText(r: MorningHrvRejectReason) = when (r) {
    MorningHrvRejectReason.NO_RR_INTERVALS ->
        tr(
            "Zařízení posílá jen tep, bez časů mezi údery (RR intervalů). HRV z něj spočítat nejde, proto měření skončilo hned. Použijte hrudní pás.",
            "The device sends only heart rate, without the times between beats (RR intervals). HRV cannot be calculated from it, so the measurement ended right away. Use a chest strap.",
        )
    MorningHrvRejectReason.NO_SIGNAL -> tr(
        "Zařízení je připojené, ale neposlalo žádný tep, proto se aplikace odpojila. Na hodinkách zapněte vysílání tepu, pás navlhčete a nasaďte, a zkuste to znovu.",
        "The device is connected but sent no heart rate, so the app disconnected. Turn on heart rate broadcasting on the watch, or moisten the strap and put it on, and try again.",
    )
    MorningHrvRejectReason.SIGNAL_LOST -> tr(
        "Tep přestal chodit dřív, než ho bylo dost na výsledek. Nechte vysílání tepu na hodinkách zapnuté po celé měření a zkontrolujte, že zařízení dobře sedí.",
        "Heart rate stopped arriving before there was enough for a result. Keep heart rate broadcasting on for the whole measurement and check that the device fits well.",
    )
    MorningHrvRejectReason.TOO_FEW_BEATS -> tr(
        "Příliš málo platných úderů. Měřte aspoň 1 minutu a nehýbejte se.",
        "Too few valid beats. Measure for at least 1 minute and keep still.",
    )
    MorningHrvRejectReason.TOO_MANY_ARTIFACTS -> tr(
        "Příliš mnoho rušení nebo výpadků (nad 20 %). Navlhčete pás, ležte v klidu a zkuste to znovu.",
        "Too much noise or too many dropouts (above 20 %). Moisten the strap, lie still and try again.",
    )
    MorningHrvRejectReason.DISCONNECTED -> tr(
        "Spojení se nepodařilo navázat nebo se přerušilo příliš brzy (důvod je u zařízení výše).",
        "The connection could not be made or was lost too soon (the reason is shown at the device above).",
    )
    MorningHrvRejectReason.CANCELLED -> tr("Měření bylo zrušeno.", "The measurement was cancelled.")
}

private fun fmt0(v: Double) = String.format(Locale.ROOT, "%.0f", v)
private fun fmtPct(v: Double) = String.format(Locale.ROOT, "%.1f %%", v * 100)
private fun formatMmSs(ms: Long): String {
    val s = (ms.coerceAtLeast(0) + 999) / 1000
    return String.format(Locale.ROOT, "%d:%02d", s / 60, s % 60)
}

/** Kompaktní vstup na ranní měření (karta na Dnes a v detailu HRV). Ukazuje dnešní hodnotu, pokud už je změřená. */
@Composable
fun MorningHrvTodayEntry(sl: ServiceLocator, dateKey: String, revision: Any?, onClick: () -> Unit) {
    val today by io(listOf(dateKey, revision)) {
        sl.db.observations().forTypeInRange(MetricType.HRV_MORNING.name, dateKey, dateKey)
            .map { it.toDomain() }
            .filter { !it.deleted }
            .let { list ->
                val best = list.minOfOrNull { it.quality.ordinal } ?: return@let null
                list.filter { it.quality.ordinal == best }.maxByOrNull { it.startUtcMs }
            }
    }
    val t = today
    Card(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick),
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(1.dp, CardBorder),
        colors = CardDefaults.cardColors(containerColor = CardBg),
    ) {
        Row(Modifier.padding(horizontal = 14.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Outlined.Bluetooth, contentDescription = null, tint = Accent, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(tr("Ranní HRV", "Morning HRV"), fontWeight = FontWeight.Bold, color = Color.White)
                Text(
                    if (t != null) tr("Dnes změřeno", "Measured today") + (if (t.quality != Quality.OK) " · ${qualityLabel(t.quality)}" else "")
                    else tr("Změřit vleže přes Bluetooth pás (2–5 min)", "Measure lying down with a Bluetooth strap (2–5 min)"),
                    style = MaterialTheme.typography.bodySmall,
                    color = Muted,
                )
            }
            if (t != null) {
                Text("${fmt0(t.value)} ms", fontWeight = FontWeight.ExtraBold, color = Color.White, fontSize = 20.sp)
            } else {
                Text(tr("Změřit", "Measure"), fontWeight = FontWeight.Bold, color = Accent)
            }
        }
    }
}

/**
 * Tlačítka pod přijatým výsledkem (H2-V02): výsledek je po vyhodnocení už uložený, takže „Smazat“ místo „Uložit“;
 * po smazání nebo chybě zápisu jde uložit znovu.
 */
@Suppress("FunctionNaming") // Composable funkce se píší s velkým písmenem
@Composable
private fun ResultSaveRow(status: MorningHrvResultKeeper.Status, onSave: () -> Unit, onDelete: () -> Unit, onDone: () -> Unit) {
    when (status) {
        MorningHrvResultKeeper.Status.SAVED -> Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Outlined.CheckCircle, contentDescription = null, tint = Good, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(4.dp))
            Text(stringResource(R.string.ui2_hrv_saved_auto), color = Good, fontWeight = FontWeight.Bold)
        }
        MorningHrvResultKeeper.Status.DELETED -> Text(stringResource(R.string.ui2_hrv_deleted), color = Muted)
        MorningHrvResultKeeper.Status.FAILED -> Text(stringResource(R.string.ui2_hrv_save_failed), color = Bad)
        MorningHrvResultKeeper.Status.SAVING, MorningHrvResultKeeper.Status.NONE ->
            Text(stringResource(R.string.ui2_hrv_saving), color = Muted)
    }
    Spacer(Modifier.height(6.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        when (status) {
            MorningHrvResultKeeper.Status.SAVED -> OutlinedButton(onClick = onDelete) { Text(stringResource(R.string.ui2_hrv_delete)) }
            MorningHrvResultKeeper.Status.DELETED -> OutlinedButton(onClick = onSave) { Text(stringResource(R.string.ui2_hrv_save_again)) }
            MorningHrvResultKeeper.Status.FAILED -> Button(onClick = onSave) { Text(stringResource(R.string.ui2_hrv_save_again)) }
            MorningHrvResultKeeper.Status.SAVING, MorningHrvResultKeeper.Status.NONE -> Unit
        }
        Button(onClick = onDone, enabled = status != MorningHrvResultKeeper.Status.SAVING) { Text(stringResource(R.string.ui2_hrv_done)) }
    }
    if (status == MorningHrvResultKeeper.Status.SAVED) ButtonNote(stringResource(R.string.note_hrv_delete))
}

/**
 * Zpět (gesto i tlačítko) za běhu měření se nejdřív zeptá: odchod z obrazovky měření zruší (H2-V02). Vrací akci
 * pro tlačítko „Zpět“.
 *
 * Otázka patří k běžícímu měření. Když měření pod ní doběhne (výsledek se pak uloží sám) nebo se obrazovka obnoví
 * bez měření, zavře se sama: její „nic se neuloží“ by už nebyla pravda.
 */
@Composable
private fun rememberLeaveAction(running: Boolean, onCancelMeasurement: () -> Unit, onBack: () -> Unit): () -> Unit {
    var confirmLeave by rememberSaveable { mutableStateOf(false) }
    BackHandler(enabled = running) { confirmLeave = true }
    LaunchedEffect(running) { if (!running) confirmLeave = false }
    if (confirmLeave && running) {
        AlertDialog(
            onDismissRequest = { confirmLeave = false },
            title = { Text(stringResource(R.string.ui2_hrv_leave_title)) },
            text = { DialogText(stringResource(R.string.ui2_hrv_leave_text)) },
            confirmButton = { Button(onClick = { confirmLeave = false }) { Text(stringResource(R.string.ui2_hrv_leave_keep)) } },
            dismissButton = {
                TextButton(
                    onClick = {
                        confirmLeave = false
                        onCancelMeasurement()
                        onBack()
                    },
                ) { Text(stringResource(R.string.ui2_hrv_leave_cancel)) }
            },
        )
    }
    return { if (running) confirmLeave = true else onBack() }
}
