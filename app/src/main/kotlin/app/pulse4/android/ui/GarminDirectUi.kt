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
import app.pulse4.garmin.ble.GarminGatt
import app.pulse4.ui.CzechPlural
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Texty karet (čisté konstanty kvůli testům a lokalizaci). */
internal object GarminDirectTexts {
    const val TITLE = "Garmin přímo z hodinek (experimentální)"
    const val INTRO = "Pulse4 čte data přímo z hodinek přes Bluetooth, bez cloudu: tep, kroky, stres, Body Battery, " +
        "dech, SpO2, spánek, HRV a aktivity. Fáze spánku jen u hodinek, které je samy počítají; " +
        "u ostatních se uloží odhad délky spánku."
    const val WARNING = "Používáte Garmin Connect? Nechte hodinky, jak jsou, a zvolte čtení vedle Garmin Connect: " +
        "když si Garmin Connect bere data z hodinek, Pulse4 si uloží jejich kopii a do přenosu nezasahuje. " +
        "Nemusí to fungovat se všemi modely hodinek; stejná data jdou stáhnout i z účtu Garmin nebo kabelem USB-C."
    const val COEXIST_ON = "Hodinky zůstávají v Garmin Connect, Pulse4 si ukládá kopii dat"
    const val COEXIST_IDLE = "Hodinky zůstávají v Garmin Connect, kopie dat se teď neukládá"
    const val LISTEN_HOW = "Tep, kroky, kalorie a Body Battery si Pulse4 čte samo asi po půl hodině. Spánek, aktivity a podrobný průběh dne přijdou, " +
        "až si je vezme Garmin Connect. Hned to vyvoláte tak, že ho otevřete a stáhnete obrazovku prstem dolů."
    const val LISTEN_OFF = "Spánek, HRV, aktivity ani podrobný průběh dne teď z hodinek nechodí. Zapněte čtení jedním ze způsobů níže. " +
        "Co si Garmin Connect vzal dřív, už se zpětně nedočte."

    // Pod každým tlačítkem: co se po klepnutí stane. Způsoby čtení popisuje stejně i Práce na pozadí (play_mode_quiet_body).
    const val QUIET_START_NOTE = "Bez stálého oznámení, telefon se jen jednou zeptá na souhlas. Čte, dokud jsou hodinky připojené k telefonu. " +
        "Když telefon Pulse4 ukončí, čtení se má samo obnovit, část dat ale může chybět. Baterii zatěžuje podobně jako čtení s oznámením. Zkušební."
    const val NOTICE_START_NOTE = "Po celou dobu zůstává v liště oznámení. Je to spolehlivější, telefon takové čtení hned tak neukončí."
    const val STOP_NOTE = "Spánek, HRV, aktivity a podrobný průběh dne pak z hodinek přestanou chodit."
    const val LIVE_NOTE = "Jednou načte, co hodinky ukazují teď: tep, kroky, kalorie a Body Battery. Spánek a aktivity ne. "
    const val BONDED_NOTE = "Vyberete hodinky, které už má Garmin Connect. Zůstanou v něm a Pulse4 začne hned číst, se stálým oznámením."
    const val PAIR_NOTE = "Pro hodinky bez Garmin Connect. Telefon je vyhledá, párování potvrdíte na hodinkách a Pulse4 z nich hned stáhne data."
    const val USB_READ_NOTE = "Uloží jen záznamy, které Pulse4 ještě nemá. V hodinkách nic nesmaže."
    const val USB_REFRESH_NOTE = "Znovu zjistí, jestli telefon vidí hodinky na kabelu. Data nenačítá."

    fun usbRange(all: Boolean): String =
        if (all) "Projde všechno, co v hodinkách ještě je. Může to trvat déle." else "Načte jen záznamy za posledních 30 dní. Na běžné doplnění to stačí."

    const val SYNC_NOTE = "Hned stáhne z hodinek nová data: spánek, HRV, aktivity a průběh dne."
    const val FORGET_NOTE = "Odebere hodinky jen z Pulse4 a čtení skončí. Už uložená data zůstanou, v telefonu ani v Garmin Connect se nic nezmění."

    fun readNote(coexistence: Boolean, listening: Boolean): String =
        if (!coexistence) SYNC_NOTE else LIVE_NOTE + if (listening) "Samo se to děje asi po půl hodině." else "Samo se to děje asi po dvou hodinách."

    /** Vysvětlení pod stavem: při vypnutém čtení nesmí slibovat, že data přijdou sama. */
    fun listenHow(on: Boolean): String = if (on) LISTEN_HOW else LISTEN_OFF

    const val QUIET_TITLE = "Tichý režim (zkušební)"
    const val QUIET_OFF = "Teď spojení drží stálé oznámení. Tichý režim zkusí totéž bez něj."
    const val QUIET_ON = "Bez stálého oznámení. Pulse4 běží, dokud jsou hodinky připojené k telefonu. " +
        "V seznamu spuštěných aplikací ho můžete zavřít: čtení má pokračovat, nebo se za chvíli samo obnovit."
    const val QUIET_ASKING = "Telefon hledá hodinky a zeptá se na souhlas. Když se do půl minuty nezeptá, dejte hodinky k telefonu a zkuste to znovu."
    const val QUIET_NEEDS_RADIO = "Nejdřív v telefonu zapněte Bluetooth."
    const val QUIET_REFUSED = "Bez souhlasu telefonu tichý režim nejde zapnout. Nic se nezměnilo."

    /** Co se děje, jednou větou. Rozlišuje „nic ještě nepřišlo“ a „telefon přenos opravdu předává“. */
    fun listenState(phase: WatchListenPhase, s: WatchListenStatus, time: (Long) -> String): String = when {
        phase == WatchListenPhase.OFF -> "Čtení vedle Garmin Connect je vypnuté."
        phase == WatchListenPhase.NO_WATCH_DATA -> "Vybrané zařízení se spojilo, ale data hodinek Garmin nenabízí. Zkouší se to dál. Když to potrvá, vyberte jiné hodinky."
        phase == WatchListenPhase.RADIO_OFF -> "V telefonu je vypnutý Bluetooth. Po zapnutí se čtení rozběhne samo."
        phase == WatchListenPhase.WAITING -> "Čekám, až se hodinky připojí k telefonu."
        s.lastHeardMs == null -> "Připojeno. Hodinky zatím Garmin Connectu nic neposlaly."
        else -> "Připojeno. Hodinky se naposledy ozvaly ${time(s.lastHeardMs)}."
    }

    fun listenFiles(s: WatchListenStatus, time: (Long) -> String): String? = when {
        s.lastFileMs != null -> "Uloženo z hodinek: ${CzechPlural.files(s.files)}, naposledy ${time(s.lastFileMs)}." + incomplete(s)
        s.incomplete > 0 -> "Zatím nic uloženého." + incomplete(s)
        else -> null
    }

    private fun incomplete(s: WatchListenStatus) = if (s.incomplete > 0) " Nedošlo celých: ${s.incomplete}." else ""
    const val DIAGNOSTICS_HINT = "Pokud synchronizace nefunguje: Nastavení → Diagnostika → zapnout záznam Bluetooth provozu, synchronizovat a poslat balíček."
}

private const val GARMIN_CONNECT = "com.garmin.android.apps.connectmobile"

@SuppressLint("MissingPermission") // jméno zařízení se čte jen po udělení BLUETOOTH_CONNECT (BlePermissions.granted)
private fun BluetoothDevice.labelOrNull(ctx: android.content.Context): String? = if (BlePermissions.granted(ctx)) runCatchingCancellable { name }.getOrNull() else null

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
            notice = "Připojuji se k hodinkám…"
            // Pod službou v popředí (connectedDevice): synchronizace doběhne i po odchodu z obrazovky (revize I-04).
            notice = BleSessions.runWatchSync(ctx)
            refresh++
        }
    }

    fun openBondedPicker() {
        scope.launch {
            val list = withContext(Dispatchers.IO) { sl.garminDirect.bondedCandidates() }
            if (list.isEmpty()) {
                notice = "V systému nejsou žádná spárovaná Bluetooth zařízení (nebo chybí oprávnění)."
            } else {
                bondedDialog = list
            }
        }
    }

    val chooser = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { res ->
        val associated = if (res.resultCode == Activity.RESULT_OK) CompanionPairing.parseResult(res.data) else null
        if (associated == null) {
            notice = "Párování zrušeno."
        } else {
            val label = associated.name ?: associated.device?.labelOrNull(ctx)
            scope.launch {
                withContext(Dispatchers.IO) { sl.garminDirect.remember(associated.address, label) }
                notice = "Hodinky spárovány samostatně. Na hodinkách potvrďte párovací kód, pokud se zobrazí."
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
            notice = "Bez oprávnění „Zařízení v okolí“ se k hodinkám nelze připojit."
        }
        refresh++
    }

    bondedDialog?.let { candidates ->
        AlertDialog(
            onDismissRequest = { bondedDialog = null },
            title = { Text("Vybrat už spárované hodinky") },
            text = {
                Column(
                    Modifier
                        .heightIn(max = 320.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        "Vyberte hodinky, které máte v Garmin Connect. Zůstanou v něm; Pulse4 si jen uloží kopii dat, která si vezme.",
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
                                        notice = "Vybráno: ${c.name} (spolu s Garmin Connect)."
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
            confirmButton = { TextButton(onClick = { bondedDialog = null }) { Text("Zavřít") } },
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
                    }) { Text("Číst vedle Garmin Connect") }
                }
                WithNote(GarminDirectTexts.PAIR_NOTE) {
                    OutlinedButton(onClick = {
                        if (BlePermissions.granted(ctx)) startPairing() else { pendingAction = "pair"; permission.launch(BlePermissions.runtime) }
                    }) { Text("Spárovat samostatně (bez Garmin Connect)") }
                }
            }
        } else {
            Text("Hodinky: ${s.name ?: s.address}", style = MaterialTheme.typography.bodySmall, color = Color.White)
            SwitchRow(
                "Spolu s Garmin Connect",
                if (!s.coexistenceMode) "Jen Pulse4, bez Garmin Connect" else if (s.listen.enabled) GarminDirectTexts.COEXIST_ON else GarminDirectTexts.COEXIST_IDLE,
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
                    Button(onClick = { askForQuiet(s.address) }, enabled = s.permissionGranted) { Text("Zapnout tiše") }
                }
                WithNote(if (on) GarminDirectTexts.STOP_NOTE else GarminDirectTexts.NOTICE_START_NOTE) {
                    Button(onClick = { scope.launch { setListening(!on) } }, enabled = s.permissionGranted) {
                        Text(if (on) "Vypnout čtení" else if (canQuiet) "Zapnout s oznámením" else "Zapnout čtení")
                    }
                }
                ctx.packageManager.getLaunchIntentForPackage(GARMIN_CONNECT)?.takeIf { on }?.let { open ->
                    OutlinedButton(onClick = { ctx.startActivity(open) }) { Text("Otevřít Garmin Connect") }
                }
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
            s.lastSyncMs?.let { Text("Naposledy synchronizováno: ${activeFmt.time(it)}", style = MaterialTheme.typography.bodySmall, color = Color(0xFF94A3B8)) }
            s.lastResult?.takeIf { it.isNotBlank() }?.let { r ->
                val text = s.lastAttemptMs?.let { "Poslední pokus ${activeFmt.time(it)}: $r" } ?: r
                Text(text, style = MaterialTheme.typography.bodySmall, color = Color(0xFF94A3B8)) }
            if (!s.permissionGranted) {
                OutlinedButton(onClick = { permission.launch(BlePermissions.runtime) }) { Text("Povolit „Zařízení v okolí“") }
            }
            WithNote(GarminDirectTexts.readNote(s.coexistenceMode, s.listen.enabled)) {
                Button(onClick = { syncNow() }, enabled = !running && s.permissionGranted) {
                    Text(if (running) "Čtu…" else if (s.coexistenceMode) "Přečíst hodnoty teď" else "Synchronizovat")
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
                        notice = "Hodinky odebrány z Pulse4. Data zůstávají."
                        refresh++
                    }
                }, enabled = !running) { Text("Zapomenout") }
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

    SourceCard(title = "Garmin přes USB-C kabel", active = s.connectedName != null) {
        Text(
            "Připojte hodinky Garmin jejich USB kabelem přímo k telefonu. " +
                "Pulse4 načte nové záznamy (aktivity, spánek, HRV, tep, stres, Body Battery, kroky) " +
                "bez odpárování Garmin Connect a bez internetu.",
            style = MaterialTheme.typography.bodySmall,
            color = Color(0xFFCBD5E1),
        )
        Text(
            if (s.connectedName != null) {
                "Připojeno: ${s.connectedName}" + if (s.hasPermission) " (USB povoleno)" else " (čeká na povolení USB)"
            } else {
                "Hodinky nejsou připojené přes USB-C."
            },
            style = MaterialTheme.typography.bodySmall,
            color = if (s.connectedName != null) Color(0xFF10B981) else Color(0xFF94A3B8),
        )
        s.lastSyncMs?.let {
            Text("Naposledy načteno: ${activeFmt.time(it)}", style = MaterialTheme.typography.bodySmall, color = Color(0xFF94A3B8))
        }
        s.lastResult?.takeIf { it.isNotBlank() }?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, color = Color(0xFF94A3B8))
        }
        WithNote(GarminDirectTexts.usbRange(allHistory)) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(selected = !allHistory, onClick = { allHistory = false }, label = { Text("Posledních 30 dní") })
                FilterChip(selected = allHistory, onClick = { allHistory = true }, label = { Text("Celá paměť") })
            }
        }
        WithNote(GarminDirectTexts.USB_READ_NOTE) {
            Button(
                onClick = {
                    scope.launch {
                        notice = "Načítám záznamy z hodinek přes USB-C…"
                        notice = sl.garminUsb.sync(lastDaysOnly = if (allHistory) null else 30)
                        refresh++
                    }
                },
                enabled = !running && s.connectedName != null,
            ) { Text(if (running) "Načítám…" else "Načíst z hodinek") }
        }
        WithNote(GarminDirectTexts.USB_REFRESH_NOTE) {
            OutlinedButton(onClick = { refresh++ }, enabled = !running) { Text("Obnovit") }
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
