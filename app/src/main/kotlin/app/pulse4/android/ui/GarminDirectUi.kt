package app.pulse4.android.ui

import app.pulse4.domain.runCatchingCancellable
import android.annotation.SuppressLint
import android.app.Activity
import android.bluetooth.BluetoothDevice
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.pulse4.android.ble.BlePermissions
import app.pulse4.android.ble.CompanionPairing
import app.pulse4.android.ble.NearbyBluetooth
import app.pulse4.android.di.BondedWatchCandidate
import app.pulse4.android.di.ServiceLocator
import app.pulse4.android.di.WatchListenPhase
import app.pulse4.android.di.WatchListenStatus
import app.pulse4.android.work.BleSessions
import app.pulse4.domain.tr
import app.pulse4.garmin.ble.GarminGatt
import app.pulse4.ui.CzechPlural
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Texty karet (čisté konstanty kvůli testům a lokalizaci). */
internal object GarminDirectTexts {
    val TITLE get() = tr("Garmin přímo z hodinek (experimentální)", "Garmin directly from the watch (experimental)")
    val INTRO get() = tr(
        "Pulse4 čte data přímo z hodinek přes Bluetooth, bez cloudu: tep, kroky, stres, Body Battery, ",
        "Pulse4 reads data directly from the watch over Bluetooth, without a cloud: heart rate, steps, stress, Body Battery, ",
    ) +
        tr(
            "dech, SpO2, spánek, HRV a aktivity. Fáze spánku jen u hodinek, které je samy počítají; ",
            "breathing, SpO2, sleep, HRV and activities. Sleep stages only on watches that work them out themselves; ",
        ) +
        tr("u ostatních se uloží odhad délky spánku.", "on others an estimate of sleep length is saved.")
    val WARNING get() = tr(
        "Používáte Garmin Connect? Nechte hodinky, jak jsou, a zvolte čtení vedle Garmin Connect: ",
        "Do you use Garmin Connect? Leave the watch as it is and choose reading next to Garmin Connect: ",
    ) +
        tr(
            "když si Garmin Connect bere data z hodinek, Pulse4 si uloží jejich kopii a do přenosu nezasahuje. ",
            "when Garmin Connect takes data from the watch, Pulse4 saves a copy and does not interfere with the transfer. ",
        ) +
        tr(
            "Nemusí to fungovat se všemi modely hodinek; stejná data jdou stáhnout i z účtu Garmin nebo kabelem USB-C.",
            "It may not work with every watch model; the same data can also be downloaded from your Garmin account or over a USB-C cable.",
        )
    val COEXIST_ON get() = tr("Hodinky zůstávají v Garmin Connect, Pulse4 si ukládá kopii dat", "The watch stays in Garmin Connect, Pulse4 saves a copy of the data")
    val COEXIST_IDLE get() = tr("Hodinky zůstávají v Garmin Connect, kopie dat se teď neukládá", "The watch stays in Garmin Connect, no copy of the data is being saved now")
    val LISTEN_HOW get() = tr(
        "Tep, kroky, kalorie a Body Battery si Pulse4 přečte, když ho otevřete nebo když hodinky ohlásí nová data, jinak asi po dvou hodinách. " +
            "Spánek, aktivity a podrobný průběh dne přijdou, ",
        "Pulse4 reads heart rate, steps, calories and Body Battery when you open it or when the watch announces new data, otherwise about every two hours. " +
            "Sleep, activities and the detailed course of the day arrive ",
    ) +
        tr(
            "až si je vezme Garmin Connect. Hned to vyvoláte tak, že ho otevřete a stáhnete obrazovku prstem dolů.",
            "when Garmin Connect takes them. To get them right away, open it and pull the screen down.",
        )
    val LISTEN_OFF get() = tr(
        "Spánek, HRV, aktivity ani podrobný průběh dne teď z hodinek nechodí. Zapněte čtení jedním ze způsobů níže. ",
        "Sleep, HRV, activities and the detailed course of the day are not coming from the watch now. Turn reading on in one of the ways below. ",
    ) +
        tr("Co si Garmin Connect vzal dřív, už se zpětně nedočte.", "What Garmin Connect took earlier cannot be read back.")

    // Pod každým tlačítkem: co se po klepnutí stane. Způsoby čtení popisuje stejně i Práce na pozadí (play_mode_quiet_body).
    val QUIET_START_NOTE get() = tr(
        "Zkušební. Bez stálého oznámení, telefon se jen jednou zeptá na souhlas. Když Pulse4 ukončí, čtení se má samo ",
        "Trial feature. No permanent notification, the phone asks for your consent just once. When the phone closes Pulse4, reading should ",
    ) +
        tr(
            "obnovit, část dat ale může chybět. Baterii zatěžuje podobně jako s oznámením.",
            "resume by itself, but some data may be missing. Battery use is similar to the option with a notification.",
        )
    val NOTICE_START_NOTE get() = tr(
        "Po celou dobu zůstává v liště oznámení. Je to spolehlivější, telefon takové čtení hned tak neukončí.",
        "A notification stays in the bar the whole time. It is more reliable, the phone does not end such reading so easily.",
    )
    val STOP_NOTE get() = tr(
        "Spánek, HRV, aktivity a podrobný průběh dne pak z hodinek přestanou chodit.",
        "Sleep, HRV, activities and the detailed course of the day will then stop coming from the watch.",
    )
    val LIVE_NOTE get() = tr(
        "Jednou načte, co hodinky ukazují teď: tep, kroky, kalorie a Body Battery. Spánek a aktivity ne. ",
        "Reads once what the watch shows now: heart rate, steps, calories and Body Battery. Not sleep or activities. ",
    )
    val BONDED_NOTE get() = tr(
        "Vyberete hodinky, které už má Garmin Connect. Zůstanou v něm a Pulse4 začne hned číst, se stálým oznámením.",
        "You choose a watch that Garmin Connect already has. It stays there and Pulse4 starts reading right away, with a permanent notification.",
    )
    val PAIR_NOTE get() = tr(
        "Pro hodinky bez Garmin Connect. Telefon je vyhledá, párování potvrdíte na hodinkách a Pulse4 z nich hned stáhne data.",
        "For a watch without Garmin Connect. The phone finds it, you confirm pairing on the watch and Pulse4 downloads data from it right away.",
    )
    val USB_READ_NOTE get() = tr(
        "Uloží jen záznamy, které Pulse4 ještě nemá. V hodinkách nic nesmaže.",
        "Saves only records Pulse4 does not have yet. Deletes nothing on the watch.",
    )
    val USB_REFRESH_NOTE get() = tr(
        "Znovu zjistí, jestli telefon vidí hodinky na kabelu. Data nenačítá.",
        "Checks again whether the phone sees the watch on the cable. Does not load data.",
    )

    fun usbRange(all: Boolean): String =
        if (all) tr(
            "Projde všechno, co v hodinkách ještě je. Může to trvat déle.",
            "Goes through everything still on the watch. It may take longer.",
        ) else tr(
            "Načte jen záznamy za posledních 30 dní. Na běžné doplnění to stačí.",
            "Loads only records from the last 30 days. That is enough for a regular top-up.",
        )

    val SYNC_NOTE get() = tr(
        "Hned stáhne z hodinek nová data: spánek, HRV, aktivity a průběh dne.",
        "Downloads new data from the watch right away: sleep, HRV, activities and the course of the day.",
    )
    val FORGET_NOTE get() = tr(
        "Odebere hodinky jen z Pulse4 a čtení skončí. Už uložená data zůstanou, v telefonu ani v Garmin Connect se nic nezmění.",
        "Removes the watch from Pulse4 only and reading ends. Saved data stays, nothing changes on the phone or in Garmin Connect.",
    )

    fun readNote(coexistence: Boolean, listening: Boolean): String =
        if (!coexistence) SYNC_NOTE else LIVE_NOTE + if (listening) {
            tr("Samo se to děje po otevření Pulse4 a když hodinky ohlásí nová data.", "It happens by itself when you open Pulse4 and when the watch announces new data.")
        } else {
            tr("Samo se to děje po otevření Pulse4, jinak asi po dvou hodinách.", "It happens by itself when you open Pulse4, otherwise about every two hours.")
        }

    /** Vysvětlení pod stavem: při vypnutém čtení nesmí slibovat, že data přijdou sama. */
    fun listenHow(on: Boolean): String = if (on) LISTEN_HOW else LISTEN_OFF

    val QUIET_TITLE get() = tr("Tichý režim (zkušební)", "Quiet mode (trial)")
    val QUIET_OFF get() = tr(
        "Teď spojení drží stálé oznámení. Tichý režim zkusí totéž bez něj.",
        "A permanent notification holds the connection now. Quiet mode tries the same without it.",
    )
    val QUIET_ON get() = tr(
        "Bez stálého oznámení. Pulse4 běží, dokud jsou hodinky připojené k telefonu. ",
        "No permanent notification. Pulse4 runs as long as the watch is connected to the phone. ",
    ) +
        tr(
            "V seznamu spuštěných aplikací ho můžete zavřít: čtení má pokračovat, nebo se za chvíli samo obnovit.",
            "You can close it in the list of running apps: reading should continue or resume by itself shortly.",
        )
    val QUIET_ASKING get() = tr(
        "Telefon hledá hodinky a zeptá se na souhlas. Když se do půl minuty nezeptá, dejte hodinky k telefonu a zkuste to znovu.",
        "The phone is looking for the watch and will ask for your consent. If it does not ask within half a minute, bring the watch closer and try again.",
    )
    val QUIET_NEEDS_RADIO get() = tr("Nejdřív v telefonu zapněte Bluetooth.", "Turn on Bluetooth on the phone first.")
    val QUIET_REFUSED get() = tr(
        "Bez souhlasu telefonu tichý režim nejde zapnout. Nic se nezměnilo.",
        "Quiet mode cannot be turned on without the phone's consent. Nothing has changed.",
    )

    /** Co se děje, jednou větou. Rozlišuje „nic ještě nepřišlo“ a „telefon přenos opravdu předává“. */
    fun listenState(phase: WatchListenPhase, s: WatchListenStatus, time: (Long) -> String): String = when {
        phase == WatchListenPhase.OFF -> tr("Čtení vedle Garmin Connect je vypnuté.", "Reading next to Garmin Connect is off.")
        phase == WatchListenPhase.NO_WATCH_DATA -> tr(
            "Vybrané zařízení se spojilo, ale data hodinek Garmin nenabízí. Zkouší se to dál. Když to potrvá, vyberte jiné hodinky.",
            "The chosen device connected but does not offer Garmin watch data. Still trying. If this goes on, choose another watch.",
        )
        phase == WatchListenPhase.RADIO_OFF -> tr(
            "V telefonu je vypnutý Bluetooth. Po zapnutí se čtení rozběhne samo.",
            "Bluetooth is off on the phone. Reading starts by itself once you turn it on.",
        )
        phase == WatchListenPhase.WAITING -> tr("Čekám, až se hodinky připojí k telefonu.", "Waiting for the watch to connect to the phone.")
        s.lastHeardMs == null -> tr("Připojeno. Hodinky zatím Garmin Connectu nic neposlaly.", "Connected. The watch has not sent anything to Garmin Connect yet.")
        else -> tr("Připojeno. Hodinky se naposledy ozvaly ${time(s.lastHeardMs)}.", "Connected. The watch last spoke ${time(s.lastHeardMs)}.")
    }

    fun listenFiles(s: WatchListenStatus, time: (Long) -> String): String? = when {
        s.lastFileMs != null -> tr(
            "Uloženo z hodinek: ${CzechPlural.files(s.files)}, naposledy ${time(s.lastFileMs)}.",
            "Saved from the watch: ${CzechPlural.files(s.files)}, last ${time(s.lastFileMs)}.",
        ) + incomplete(s)
        s.incomplete > 0 -> tr("Zatím nic uloženého.", "Nothing saved yet.") + incomplete(s)
        else -> null
    }

    private fun incomplete(s: WatchListenStatus) = if (s.incomplete > 0) tr(" Nedošlo celých: ${s.incomplete}.", " Not received whole: ${s.incomplete}.") else ""
    val DIAGNOSTICS_HINT get() = tr(
        "Pokud synchronizace nefunguje: Nastavení → Diagnostika → zapnout záznam Bluetooth provozu, synchronizovat a poslat balíček.",
        "If the sync does not work: Settings → Diagnostics → turn on the Bluetooth traffic log, sync and send the package.",
    )
}

private const val GARMIN_CONNECT = "com.garmin.android.apps.connectmobile"

@SuppressLint("MissingPermission") // jméno zařízení se čte jen po udělení BLUETOOTH_CONNECT (BlePermissions.granted)
private fun BluetoothDevice.labelOrNull(ctx: android.content.Context): String? = if (BlePermissions.granted(ctx)) runCatchingCancellable { name }.getOrNull() else null

/** Otevře Garmin Connect, který tím hodinky nejspíš hned synchronizuje. Bez nainstalované aplikace nic neukáže. */
@Composable
internal fun OpenGarminConnect() {
    val ctx = LocalContext.current
    ctx.packageManager.getLaunchIntentForPackage(GARMIN_CONNECT)?.let { open ->
        OutlinedButton(onClick = { ctx.startActivity(open) }) { Text(tr("Otevřít Garmin Connect", "Open Garmin Connect")) }
    }
}

/** Zeptá se telefonu na souhlas s tichým režimem (přidružení už spárovaných hodinek); vrací spouštěč s jejich adresou. */
@Composable
internal fun rememberQuietConsent(onGranted: () -> Unit, onMessage: (String) -> Unit): (String) -> Unit {
    val ctx = LocalContext.current
    val consent = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { res ->
        if (res.resultCode == Activity.RESULT_OK) onGranted() else onMessage(GarminDirectTexts.QUIET_REFUSED)
    }
    return { address ->
        val radioOn = NearbyBluetooth.isEnabled(ctx)
        // Když telefon hodinky nenajde, systém se už neozve; bez téhle věty by tlačítko vypadalo rozbitě.
        onMessage(if (radioOn) GarminDirectTexts.QUIET_ASKING else GarminDirectTexts.QUIET_NEEDS_RADIO)
        if (radioOn) CompanionPairing.associate(
            ctx, CompanionPairing.requestBonded(address),
            onChooser = { consent.launch(IntentSenderRequest.Builder(it).build()) },
            onError = onMessage,
        )
    }
}

/** Karta v Nastavení → Zdroje dat: koexistenční výběr už spárovaných hodinek, samostatné párování a synchronizace. */
@Composable
internal fun GarminDirectCard(sl: ServiceLocator) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var refresh by remember { mutableIntStateOf(0) }
    var notice by remember { mutableStateOf<String?>(null) }
    var bondedDialog by remember { mutableStateOf<List<BondedWatchCandidate>?>(null) }
    var pendingAction by remember { mutableStateOf<String?>(null) }
    var showCaptures by remember { mutableStateOf(false) }
    val running by sl.garminDirect.running.collectAsState()
    val phase by sl.garminDirect.listener.phase.collectAsState()
    val heard by sl.garminDirect.listener.changes.collectAsState()
    val synced by sl.garminDirect.companion.syncs.collectAsState()
    val status by io(listOf(refresh, running, phase, heard, synced)) { sl.garminDirect.status() }

    /** Zapne nebo vypne průběžné čtení vedle Garmin Connect, bez něj stálé spojení (služba s viditelným oznámením). */
    suspend fun setListening(on: Boolean) {
        withContext(Dispatchers.IO) { sl.garminDirect.listening = on }
        if (on) BleSessions.startListening(ctx) else BleSessions.stopListening(ctx)
        refresh++
    }

    fun setQuiet(on: Boolean) {
        scope.launch {
            val quiet = withContext(Dispatchers.IO) { if (on) BleSessions.startQuiet(ctx) else BleSessions.setQuiet(ctx, sl.garminDirect.address, on = false) }
            notice = GarminDirectTexts.QUIET_REFUSED.takeIf { on && !quiet }
            refresh++
        }
    }

    val askForQuiet = rememberQuietConsent(onGranted = { setQuiet(true) }, onMessage = { notice = it })

    fun syncNow() {
        scope.launch {
            notice = tr("Připojuji se k hodinkám…", "Connecting to the watch…")
            // Pod službou v popředí (connectedDevice): synchronizace doběhne i po odchodu z obrazovky (revize I-04).
            notice = BleSessions.runWatchSync(ctx)
            refresh++
        }
    }

    fun openBondedPicker() {
        scope.launch {
            val list = withContext(Dispatchers.IO) { sl.garminDirect.bondedCandidates() }
            if (list.isEmpty()) {
                notice = tr(
                    "V systému nejsou žádná spárovaná Bluetooth zařízení (nebo chybí oprávnění).",
                    "There are no paired Bluetooth devices on this phone (or a permission is missing).",
                )
            } else {
                bondedDialog = list
            }
        }
    }

    val chooser = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { res ->
        val associated = if (res.resultCode == Activity.RESULT_OK) CompanionPairing.parseResult(res.data) else null
        if (associated == null) {
            notice = tr("Párování zrušeno.", "Pairing cancelled.")
        } else {
            val label = associated.name ?: associated.device?.labelOrNull(ctx)
            scope.launch {
                withContext(Dispatchers.IO) { sl.garminDirect.remember(associated.address, label) }
                notice = tr(
                    "Hodinky spárovány samostatně. Na hodinkách potvrďte párovací kód, pokud se zobrazí.",
                    "The watch is paired on its own. Confirm the pairing code on the watch if it appears.",
                )
                refresh++
                syncNow()
            }
        }
    }

    fun startPairing() = CompanionPairing.associate(
        ctx, CompanionPairing.request(GarminGatt.SERVICE_V2),
        onChooser = { chooser.launch(IntentSenderRequest.Builder(it).build()) },
        onError = { notice = it },
    )

    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
        val act = pendingAction
        pendingAction = null
        if (granted.values.all { it }) {
            when (act) {
                "bonded" -> openBondedPicker()
                "pair" -> startPairing()
                else -> Unit
            }
        } else {
            notice = tr("Bez oprávnění „Zařízení v okolí“ se k hodinkám nelze připojit.", "Connecting to the watch is not possible without the “Nearby devices” permission.")
        }
        refresh++
    }

    bondedDialog?.let { candidates ->
        AlertDialog(
            onDismissRequest = { bondedDialog = null },
            title = { Text(tr("Vybrat už spárované hodinky", "Choose an already paired watch")) },
            text = {
                Column(
                    Modifier
                        .heightIn(max = 320.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        tr(
                            "Vyberte hodinky, které máte v Garmin Connect. Zůstanou v něm; Pulse4 si jen uloží kopii dat, která si vezme.",
                            "Choose the watch you have in Garmin Connect. It stays there; Pulse4 only saves a copy of the data Garmin Connect takes.",
                        ),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    candidates.forEach { c ->
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clickable {
                                    bondedDialog = null
                                    scope.launch {
                                        withContext(Dispatchers.IO) { sl.garminDirect.rememberBonded(c.address, c.name) }
                                        notice = tr("Vybráno: ${c.name} (spolu s Garmin Connect).", "Chosen: ${c.name} (together with Garmin Connect).")
                                        setListening(true)
                                        syncNow()
                                    }
                                }
                                .padding(vertical = 8.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(c.name, fontWeight = if (c.looksLikeGarmin) FontWeight.Bold else FontWeight.Normal)
                                Text(c.address, style = MaterialTheme.typography.labelSmall, color = Color(0xFF94A3B8))
                            }
                            if (c.looksLikeGarmin) {
                                Text("Garmin", style = MaterialTheme.typography.labelSmall, color = Color(0xFF10B981))
                            }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { bondedDialog = null }) { Text(tr("Zavřít", "Close")) } },
        )
    }

    if (showCaptures) WatchCapturesDialog(sl) { showCaptures = false }

    val s = status ?: return
    SourceCard(title = GarminDirectTexts.TITLE, active = s.address != null) {
        Text(GarminDirectTexts.INTRO, style = MaterialTheme.typography.bodySmall, color = Color(0xFFCBD5E1))
        if (s.address == null) Text(GarminDirectTexts.WARNING, style = MaterialTheme.typography.bodySmall, color = Color(0xFFFBBF24))
        if (s.address == null) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                WithNote(GarminDirectTexts.BONDED_NOTE) {
                    Button(onClick = {
                        if (BlePermissions.granted(ctx)) openBondedPicker() else { pendingAction = "bonded"; permission.launch(BlePermissions.runtime) }
                    }) { Text(tr("Číst vedle Garmin Connect", "Read next to Garmin Connect")) }
                }
                WithNote(GarminDirectTexts.PAIR_NOTE) {
                    OutlinedButton(onClick = {
                        if (BlePermissions.granted(ctx)) startPairing() else { pendingAction = "pair"; permission.launch(BlePermissions.runtime) }
                    }) { Text(tr("Spárovat samostatně (bez Garmin Connect)", "Pair on its own (without Garmin Connect)")) }
                }
            }
        } else {
            Text(tr("Hodinky: ${s.name ?: s.address}", "Watch: ${s.name ?: s.address}"), style = MaterialTheme.typography.bodySmall, color = Color.White)
            SwitchRow(
                tr("Spolu s Garmin Connect", "Together with Garmin Connect"),
                if (!s.coexistenceMode) tr("Jen Pulse4, bez Garmin Connect", "Pulse4 only, without Garmin Connect") else if (s.listen.enabled) GarminDirectTexts.COEXIST_ON else GarminDirectTexts.COEXIST_IDLE,
                s.coexistenceMode, enabled = !running,
            ) { on ->
                scope.launch {
                    withContext(Dispatchers.IO + NonCancellable) { BleSessions.switchMode(ctx, coexistence = on) }
                    refresh++
                }
            }
            if (s.coexistenceMode) {
                Text(GarminDirectTexts.listenState(phase, s.listen, activeFmt::time), style = MaterialTheme.typography.bodySmall, color = Color.White)
                GarminDirectTexts.listenFiles(s.listen, activeFmt::time)?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = Color(0xFF10B981)) }
                val on = s.listen.enabled
                val canQuiet = CompanionPairing.canObservePresence(ctx)
                Text(GarminDirectTexts.listenHow(on), style = MaterialTheme.typography.labelSmall, color = Color(if (on) 0xFF94A3B8 else 0xFFFBBF24))
                if (!on && canQuiet) WithNote(GarminDirectTexts.QUIET_START_NOTE) {
                    Button(onClick = { askForQuiet(s.address) }, enabled = s.permissionGranted) { Text(tr("Zapnout tiše", "Turn on quietly")) }
                }
                WithNote(if (on) GarminDirectTexts.STOP_NOTE else GarminDirectTexts.NOTICE_START_NOTE) {
                    Button(onClick = { scope.launch { setListening(!on) } }, enabled = s.permissionGranted) {
                        Text(if (on) tr("Vypnout čtení", "Turn off reading") else if (canQuiet) tr("Zapnout s oznámením", "Turn on with a notification") else tr("Zapnout čtení", "Turn on reading"))
                    }
                }
                if (on) OpenGarminConnect()
                if (s.listen.lastFileMs != null) TextButton(onClick = { showCaptures = true }) { Text(WatchCapturesTexts.OPEN) }
            } else {
                WatchCompanionSection(sl, enabled = s.listen.enabled, canTurnOn = s.permissionGranted && !running) { on -> scope.launch { setListening(on) } }
            }
            if (s.listen.enabled && CompanionPairing.canObservePresence(ctx)) {
                SwitchRow(GarminDirectTexts.QUIET_TITLE, if (s.quiet) GarminDirectTexts.QUIET_ON else GarminDirectTexts.QUIET_OFF, s.quiet) { on ->
                    if (on) {
                        askForQuiet(s.address)
                    } else {
                        setQuiet(false)
                        CompanionPairing.disassociate(ctx, s.address)
                    }
                }
            }
            s.lastSyncMs?.let { Text(tr("Naposledy synchronizováno: ${activeFmt.time(it)}", "Last synced: ${activeFmt.time(it)}"), style = MaterialTheme.typography.bodySmall, color = Color(0xFF94A3B8)) }
            s.lastResult?.takeIf { it.isNotBlank() }?.let { r ->
                val text = s.lastAttemptMs?.let { tr("Poslední pokus ${activeFmt.time(it)}: $r", "Last attempt ${activeFmt.time(it)}: $r") } ?: r
                Text(text, style = MaterialTheme.typography.bodySmall, color = Color(0xFF94A3B8)) }
            if (!s.permissionGranted) {
                OutlinedButton(onClick = { permission.launch(BlePermissions.runtime) }) { Text(tr("Povolit „Zařízení v okolí“", "Allow “Nearby devices”")) }
            }
            WithNote(GarminDirectTexts.readNote(s.coexistenceMode, s.listen.enabled)) {
                Button(onClick = { syncNow() }, enabled = !running && s.permissionGranted) {
                    Text(if (running) tr("Čtu…", "Reading…") else if (s.coexistenceMode) tr("Přečíst hodnoty teď", "Read values now") else tr("Synchronizovat", "Sync"))
                }
            }
            WithNote(GarminDirectTexts.FORGET_NOTE) {
                OutlinedButton(onClick = {
                    scope.launch {
                        val addr = s.address
                        if (s.listen.enabled) BleSessions.stopListening(ctx)
                        withContext(Dispatchers.IO) { sl.garminDirect.forget() }
                        BleSessions.quietMarker.set(ctx, on = false)
                        CompanionPairing.disassociate(ctx, addr)
                        notice = tr("Hodinky odebrány z Pulse4. Data zůstávají.", "The watch was removed from Pulse4. The data stays.")
                        refresh++
                    }
                }, enabled = !running) { Text(tr("Zapomenout", "Forget")) }
            }
        }
        Text(GarminDirectTexts.DIAGNOSTICS_HINT, style = MaterialTheme.typography.bodySmall, color = Color(0xFF94A3B8))
        // Výsledek synchronizace už ukazuje „poslední výsledek“ výše; stejný text dvakrát neopakovat.
        notice?.takeIf { it != s.lastResult }?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = Color.White) }
    }
}

@Composable
internal fun GarminUsbMtpCard(sl: ServiceLocator) {
    val scope = rememberCoroutineScope()
    var refresh by remember { mutableIntStateOf(0) }
    var notice by remember { mutableStateOf<String?>(null) }
    var allHistory by remember { mutableStateOf(false) }
    val running by sl.garminUsb.running.collectAsState()
    val usbEvents by app.pulse4.android.di.GarminUsbMtpService.usbEvents.collectAsState()
    val status by io(Triple(refresh, running, usbEvents)) { sl.garminUsb.status() }
    val s = status ?: return

    SourceCard(title = tr("Garmin přes USB-C kabel", "Garmin over a USB-C cable"), active = s.connectedName != null) {
        Text(
            tr("Připojte hodinky Garmin jejich USB kabelem přímo k telefonu. ", "Connect your Garmin watch directly to the phone with its USB cable. ") +
                tr(
                    "Pulse4 načte nové záznamy (aktivity, spánek, HRV, tep, stres, Body Battery, kroky) ",
                    "Pulse4 loads new records (activities, sleep, HRV, heart rate, stress, Body Battery, steps) ",
                ) +
                tr("bez odpárování Garmin Connect a bez internetu.", "without unpairing Garmin Connect and without the internet."),
            style = MaterialTheme.typography.bodySmall,
            color = Color(0xFFCBD5E1),
        )
        Text(
            if (s.connectedName != null) {
                tr("Připojeno: ${s.connectedName}", "Connected: ${s.connectedName}") + if (s.hasPermission) tr(" (USB povoleno)", " (USB allowed)") else tr(" (čeká na povolení USB)", " (waiting for USB permission)")
            } else {
                tr("Hodinky nejsou připojené přes USB-C.", "The watch is not connected over USB-C.")
            },
            style = MaterialTheme.typography.bodySmall,
            color = if (s.connectedName != null) Color(0xFF10B981) else Color(0xFF94A3B8),
        )
        s.lastSyncMs?.let {
            Text(tr("Naposledy načteno: ${activeFmt.time(it)}", "Last loaded: ${activeFmt.time(it)}"), style = MaterialTheme.typography.bodySmall, color = Color(0xFF94A3B8))
        }
        s.lastResult?.takeIf { it.isNotBlank() }?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, color = Color(0xFF94A3B8))
        }
        WithNote(GarminDirectTexts.usbRange(allHistory)) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(selected = !allHistory, onClick = { allHistory = false }, label = { Text(tr("Posledních 30 dní", "Last 30 days")) })
                FilterChip(selected = allHistory, onClick = { allHistory = true }, label = { Text(tr("Celá paměť", "Whole memory")) })
            }
        }
        WithNote(GarminDirectTexts.USB_READ_NOTE) {
            Button(
                onClick = {
                    scope.launch {
                        notice = tr("Načítám záznamy z hodinek přes USB-C…", "Loading records from the watch over USB-C…")
                        notice = sl.garminUsb.sync(lastDaysOnly = if (allHistory) null else 30)
                        refresh++
                    }
                },
                enabled = !running && s.connectedName != null,
            ) { Text(if (running) tr("Načítám…", "Loading…") else tr("Načíst z hodinek", "Load from the watch")) }
        }
        WithNote(GarminDirectTexts.USB_REFRESH_NOTE) {
            OutlinedButton(onClick = { refresh++ }, enabled = !running) { Text(tr("Obnovit", "Refresh")) }
        }
        notice?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = Color.White) }
    }
}

@Composable
private fun SwitchRow(title: String, body: String, checked: Boolean, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(Modifier.weight(1f).padding(end = 8.dp)) {
            Text(title, style = MaterialTheme.typography.bodySmall, color = Color(0xFFCBD5E1))
            Text(body, style = MaterialTheme.typography.labelSmall, color = Color(0xFF94A3B8))
        }
        Switch(checked = checked, enabled = enabled, onCheckedChange = onChange)
    }
}

@Composable
private fun SourceCard(title: String, active: Boolean, content: @Composable () -> Unit) {
    val accent = if (active) Color(0xFF10B981) else Color(0xFF38BDF8)
    Card(
        shape = RoundedCornerShape(22.dp),
        border = BorderStroke(1.dp, accent.copy(alpha = 0.38f)),
        colors = CardDefaults.cardColors(containerColor = Color(0xFF0A101B)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.ExtraBold, color = Color.White)
            content()
        }
    }
}
