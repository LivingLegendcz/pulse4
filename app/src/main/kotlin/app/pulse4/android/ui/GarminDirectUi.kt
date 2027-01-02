package app.pulse4.android.ui

import app.pulse4.ui.SettingsPage
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import app.pulse4.android.ble.CompanionPairing
import app.pulse4.android.di.BondedWatchCandidate
import app.pulse4.android.di.GarminDirectStatus
import app.pulse4.android.di.GarminLiveTexts
import app.pulse4.android.di.ServiceLocator
import app.pulse4.android.di.WatchListenStatus
import app.pulse4.android.work.BleSessions
import app.pulse4.domain.tr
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
            "dech, SpO2, spánek, HRV a aktivity.\n\nFáze spánku jen u hodinek, které je samy počítají; ",
            "breathing, SpO2, sleep, HRV and activities.\n\nSleep stages only on watches that work them out themselves; ",
        ) +
        tr("u ostatních se uloží odhad délky spánku.", "on others an estimate of sleep length is saved.")
    val WARNING get() = tr(
        "Používáte Garmin Connect? Nechte hodinky, jak jsou, a zvolte čtení vedle něj.",
        "Do you use Garmin Connect? Leave the watch as it is and choose reading next to it.",
    )
    val COEXIST_DETAILS get() = tr(
        "Když si Garmin Connect bere data z hodinek, Pulse4 si uloží jejich kopii a do přenosu nezasahuje.\n\n",
        "When Garmin Connect takes data from the watch, Pulse4 saves a copy and does not interfere with the transfer.\n\n",
    ) +
        tr(
            "Nemusí to fungovat se všemi modely hodinek; stejná data jdou stáhnout i z účtu Garmin nebo kabelem USB-C.",
            "It may not work with every watch model; the same data can also be downloaded from your Garmin account or over a USB-C cable.",
        )
    val COEXIST_ON get() = tr("Hodinky zůstávají v Garmin Connect, Pulse4 si ukládá kopii dat", "The watch stays in Garmin Connect, Pulse4 saves a copy of the data")
    val COEXIST_IDLE get() = tr("Hodinky zůstávají v Garmin Connect, kopie dat se teď neukládá", "The watch stays in Garmin Connect, no copy of the data is being saved now")
    val CONNECT_NOTE get() = tr(
        "Přijdou, až si je z hodinek vezme Garmin Connect. Otevřete ho a stáhněte obrazovku prstem dolů, tím to spustíte hned.",
        "They arrive when Garmin Connect takes them from the watch. Open it and pull the screen down to start that right away.",
    )
    val LISTEN_OFF get() = tr(
        "Spánek, HRV, aktivity ani podrobný průběh dne teď z hodinek nechodí.\n\nZapněte čtení jedním ze způsobů níže. ",
        "Sleep, HRV, activities and the detailed course of the day are not coming from the watch now.\n\nTurn reading on in one of the ways below. ",
    ) +
        tr("Co si Garmin Connect vzal dřív, už se zpětně nedočte.", "What Garmin Connect took earlier cannot be read back.")

    // Pod každým tlačítkem: co se po klepnutí stane. Způsoby čtení popisuje stejně i Práce na pozadí (play_mode_quiet_body).
    val QUIET_START_NOTE get() = tr(
        "Zkušební. Bez stálého oznámení, telefon se jen jednou zeptá na souhlas.\n\nKdyž Pulse4 ukončí, čtení se má samo ",
        "Trial feature. No permanent notification, the phone asks for your consent just once.\n\nWhen the phone closes Pulse4, reading should ",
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
        "Načte tep, kroky, kalorie a Body Battery. Spánek a aktivity ne. ",
        "Reads heart rate, steps, calories and Body Battery. Not sleep or activities. ",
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

    val QUIET_TITLE get() = tr("Tichý režim (zkušební)", "Quiet mode (trial)")
    val QUIET_OFF get() = tr(
        "Teď spojení drží stálé oznámení. Tichý režim zkusí totéž bez něj.",
        "A permanent notification holds the connection now. Quiet mode tries the same without it.",
    )
    val QUIET_ON get() = tr(
        "Bez stálého oznámení. Pulse4 běží, dokud jsou hodinky připojené k telefonu.",
        "No permanent notification. Pulse4 runs as long as the watch is connected to the phone.",
    )
    val QUIET_CLOSING get() = tr(
        "V seznamu spuštěných aplikací můžete Pulse4 zavřít: čtení má pokračovat, nebo se za chvíli samo obnovit.",
        "You can close Pulse4 in the list of running apps: reading should continue or resume by itself shortly.",
    )
    val QUIET_ASKING get() = tr(
        "Telefon hledá hodinky a zeptá se na souhlas. Když se do půl minuty nezeptá, dejte hodinky k telefonu a zkuste to znovu.",
        "The phone is looking for the watch and will ask for your consent. If it does not ask within half a minute, bring the watch closer and try again.",
    )
    val QUIET_REFUSED get() = tr(
        "Bez souhlasu telefonu tichý režim nejde zapnout. Nic se nezměnilo.",
        "Quiet mode cannot be turned on without the phone's consent. Nothing has changed.",
    )

    /** Rozlišuje „nic ještě nepřišlo“ a „telefon přenos opravdu předává“. */
    fun lastHeard(s: WatchListenStatus, time: (Long) -> String): String? = when {
        s.lastHeardMs != null -> tr("Hodinky se naposledy ozvaly ${time(s.lastHeardMs)}.", "The watch last spoke ${time(s.lastHeardMs)}.")
        s.enabled -> tr("Hodinky zatím Garmin Connectu nic neposlaly.", "The watch has not sent anything to Garmin Connect yet.")
        else -> null
    }

    /** Kde hodinky zůstávají a co při tom vidět v liště. */
    fun modeSummary(quiet: Boolean): String =
        if (quiet) tr("Spolu s Garmin Connect, tiše", "Together with Garmin Connect, quietly")
        else tr("Spolu s Garmin Connect, s oznámením", "Together with Garmin Connect, with a notification")

    fun lastAttempt(ms: Long, result: String): String = tr("Poslední pokus ${activeFmt.time(ms)}: $result", "Last attempt ${activeFmt.time(ms)}: $result")

    fun lastSync(ms: Long): String = tr("Naposledy synchronizováno: ${activeFmt.time(ms)}", "Last synced: ${activeFmt.time(ms)}")

    fun listenFiles(s: WatchListenStatus, time: (Long) -> String): String? = when {
        s.lastFileMs != null -> tr(
            "Uloženo ${CzechPlural.files(s.files)}, naposledy ${time(s.lastFileMs)}.",
            "Saved ${CzechPlural.files(s.files)}, last ${time(s.lastFileMs)}.",
        ) + incomplete(s)
        s.incomplete > 0 -> tr("Zatím nic uloženého.", "Nothing saved yet.") + incomplete(s)
        else -> null
    }

    private fun incomplete(s: WatchListenStatus) = if (s.incomplete > 0) tr(" Nedošlo celých: ${s.incomplete}.", " Not received whole: ${s.incomplete}.") else ""
}

internal const val GARMIN_CONNECT = "com.garmin.android.apps.connectmobile"

/** Otevře Garmin Connect, který tím hodinky nejspíš hned synchronizuje. Bez nainstalované aplikace nic neukáže. */
@Composable
internal fun OpenGarminConnect() {
    val ctx = LocalContext.current
    ctx.packageManager.getLaunchIntentForPackage(GARMIN_CONNECT)?.let { open ->
        OutlinedButton(onClick = { ctx.startActivity(open) }, modifier = Modifier.fillMaxWidth()) { Text(tr("Otevřít Garmin Connect", "Open Garmin Connect")) }
    }
}

/** Karta v Nastavení → Zdroje dat: koexistenční výběr už spárovaných hodinek, samostatné párování a synchronizace. */
@Composable
internal fun GarminDirectCard(sl: ServiceLocator) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var refresh by remember { mutableIntStateOf(0) }
    var notice by remember { mutableStateOf<String?>(null) }
    var quietNotice by remember { mutableStateOf<String?>(null) }
    var bonded by remember { mutableStateOf<List<BondedWatchCandidate>?>(null) }
    val running by sl.garminDirect.running.collectAsState()
    val phase by sl.garminDirect.listener.phase.collectAsState()
    val link by sl.garminDirect.companion.phase.collectAsState()
    val heard by sl.garminDirect.listener.changes.collectAsState()
    val synced by sl.garminDirect.companion.syncs.collectAsState()
    val status by io(listOf(refresh, running, phase, heard, synced)) { sl.garminDirect.status() }

    /** Zapne nebo vypne průběžné čtení vedle Garmin Connect, bez něj stálé spojení (služba s viditelným oznámením). */
    suspend fun setListening(on: Boolean) {
        withContext(Dispatchers.IO) { sl.garminDirect.listening = on }
        if (on) BleSessions.startListening(ctx) else BleSessions.stopListening(ctx)
        refresh++
    }

    fun leaveQuiet(address: String) {
        scope.launch {
            withContext(Dispatchers.IO) { BleSessions.setQuiet(ctx, address, on = false) }
            CompanionPairing.disassociate(ctx, address)
            refresh++
        }
    }

    val turnOnQuietly = rememberQuietSetup(sl, onMessage = { quietNotice = it }) { refresh++ }

    fun syncNow() {
        scope.launch {
            notice = tr("Připojuji se k hodinkám…", "Connecting to the watch…")
            // Pod službou v popředí (connectedDevice): synchronizace doběhne i po odchodu z obrazovky (revize I-04).
            notice = BleSessions.runWatchSync(ctx)
            refresh++
        }
    }

    val gate = rememberBluetoothGate { notice = it }
    val startPairing = rememberOwnPairing(sl, onMessage = { notice = it }) { refresh++; syncNow() }
    bonded?.let { candidates ->
        BondedWatchDialog(candidates, onDismiss = { bonded = null }, onSearch = { bonded = null; startPairing() }) { c ->
            bonded = null
            scope.launch {
                withContext(Dispatchers.IO) { sl.garminDirect.rememberBonded(c.address, c.name) }
                notice = tr("Vybráno: ${c.name} (spolu s Garmin Connect).", "Chosen: ${c.name} (together with Garmin Connect).")
                setListening(true)
                syncNow()
            }
        }
    }

    val s = status ?: return
    // Výsledek synchronizace už ukazuje „poslední výsledek“; stejný text dvakrát neopakovat.
    val news = notice?.takeIf { it != s.lastResult }
    if (s.address == null) {
        SettingsCard(GarminDirectTexts.TITLE) {
            CardLead(GarminDirectTexts.WARNING)
            MoreInfo(GarminDirectTexts.COEXIST_DETAILS + "\n\n" + GarminDirectTexts.INTRO)
            WithNote(GarminDirectTexts.BONDED_NOTE) {
                Button(onClick = {
                    gate.ready { scope.launch { bonded = withContext(Dispatchers.IO) { sl.garminDirect.bondedCandidates() } } }
                }, modifier = Modifier.fillMaxWidth()) { Text(tr("Číst vedle Garmin Connect", "Read next to Garmin Connect")) }
            }
            WithNote(GarminDirectTexts.PAIR_NOTE) {
                OutlinedButton(onClick = { gate.ready(action = startPairing) }, modifier = Modifier.fillMaxWidth()) { Text(tr("Spárovat samostatně (bez Garmin Connect)", "Pair on its own (without Garmin Connect)")) }
            }
            news?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = Color.White) }
        }
        return
    }
    val on = s.listen.enabled
    val canQuiet = CompanionPairing.canObservePresence(ctx)
    // Povedené čtení stačí jako čas; proč se nepovedlo, musí být vidět bez rozbalování.
    val readFailed = s.lastAttemptMs != null && s.lastAttemptMs > (s.lastSyncMs ?: 0L)
    val fix: () -> Unit = {
        gate.ready {
            if (on) BleSessions.startListening(ctx)
            refresh++
        }
    }
    var finding by remember { mutableStateOf(false) }
    var settingUp by remember { mutableStateOf(false) }
    if (finding) WatchFinderDialog(
        sl.garminDirect.finder, listOfNotNull(s.listen.lastHeardMs, s.lastSyncMs).maxOrNull(), below = { if (on) FindPhoneNote(s.coexistenceMode) },
    ) { finding = false; refresh++ }
    if (settingUp) WatchSettingsDialog(sl) { settingUp = false; refresh++ }
    WatchStatusCard(s, WatchState.of(s, phase, link), onFix = fix, onFind = { gate.ready { finding = true } }, onSettings = { gate.ready { settingUp = true } }) {
        Column {
            Button(onClick = { gate.ready { syncNow() } }, enabled = !running, modifier = Modifier.fillMaxWidth()) {
                Text(if (running) tr("Čtu…", "Reading…") else if (s.coexistenceMode) tr("Přečíst hodnoty teď", "Read values now") else tr("Synchronizovat", "Sync"))
            }
            ButtonNote(GarminDirectTexts.readNote(s.coexistenceMode, on))
        }
        news?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = Color.White) }
        if (readFailed) s.lastResult?.takeIf { it.isNotBlank() }?.let {
            Text(GarminDirectTexts.lastAttempt(s.lastAttemptMs, it), style = MaterialTheme.typography.bodySmall, color = SettingsWarn)
            PlaceButton(tr("Najít příčinu v Diagnostice", "Find the cause in Diagnostics")) { openSettings(SettingsPage.DIAGNOSTICS) }
        }
    }
    LastReadingCard(s, readFailed)
    if (s.coexistenceMode && on) {
        SettingsExpandableCard(tr("Chybí spánek nebo aktivita?", "Is sleep or an activity missing?"), tr("Jak je z hodinek dostat hned", "How to get them from the watch right away"), artwork = metricArtwork(app.pulse4.domain.MetricType.SLEEP_SCORE)) {
            CardLead(GarminDirectTexts.CONNECT_NOTE)
            OpenGarminConnect()
        }
    }

    // Zapnuté čtení vedle Garmin Connect není potřeba měnit; vypnuté čtení a volby bez něj zůstávají na očích.
    val modeTitle = tr("Způsob čtení (experimentální)", "How the watch is read (experimental)")
    val modeOptions: @Composable ColumnScope.() -> Unit = {
        SettingsSwitch(
            tr("Spolu s Garmin Connect", "Together with Garmin Connect"),
            if (!s.coexistenceMode) tr("Jen Pulse4, bez Garmin Connect", "Pulse4 only, without Garmin Connect") else if (on) GarminDirectTexts.COEXIST_ON else GarminDirectTexts.COEXIST_IDLE,
            s.coexistenceMode, enabled = !running,
        ) { together ->
            scope.launch {
                withContext(Dispatchers.IO + NonCancellable) { BleSessions.switchMode(ctx, coexistence = together) }
                refresh++
            }
        }
        if (on && canQuiet) {
            SettingsSwitch(GarminDirectTexts.QUIET_TITLE, if (s.quiet) GarminDirectTexts.QUIET_ON else GarminDirectTexts.QUIET_OFF, s.quiet) { quiet ->
                if (quiet) turnOnQuietly() else leaveQuiet(s.address)
            }
        }
        if (s.coexistenceMode) {
            if (!on) CardLead(GarminDirectTexts.LISTEN_OFF, SettingsWarn)
            if (!on && canQuiet) WithNote(GarminDirectTexts.QUIET_START_NOTE) {
                Button(onClick = turnOnQuietly, modifier = Modifier.fillMaxWidth()) { Text(tr("Zapnout tiše", "Turn on quietly")) }
            }
            if (on) WithNote(GarminDirectTexts.STOP_NOTE) {
                OutlinedButton(onClick = { scope.launch { setListening(false) } }, modifier = Modifier.fillMaxWidth()) { Text(tr("Vypnout čtení", "Turn off reading")) }
            } else WithNote(GarminDirectTexts.NOTICE_START_NOTE) {
                Button(onClick = { gate.ready { scope.launch { setListening(true) } } }, modifier = Modifier.fillMaxWidth()) {
                    Text(if (canQuiet) tr("Zapnout s oznámením", "Turn on with a notification") else tr("Zapnout čtení", "Turn on reading"))
                }
            }
        } else {
            WatchCompanionSection(sl, enabled = on, canTurnOn = !running) { wanted ->
                if (wanted) gate.ready { scope.launch { setListening(true) } } else scope.launch { setListening(false) }
            }
        }
        quietNotice?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = Color.White) }
    }

    if (s.coexistenceMode && on) SettingsExpandableCard(modeTitle, GarminDirectTexts.modeSummary(s.quiet), content = modeOptions, artwork = CardArt.Bluetooth)
    else SettingsCard(modeTitle, content = modeOptions, artwork = CardArt.Bluetooth)

    SettingsExpandableCard(tr("O čtení z hodinek", "About reading the watch"), tr("Co se čte a jak hodinky odebrat", "What is read and how to remove the watch"), artwork = CardArt.Explanation) {
        Text(GarminDirectTexts.INTRO, style = MaterialTheme.typography.bodySmall, color = SettingsSoft)
        if (s.quiet) Text(GarminDirectTexts.QUIET_CLOSING, style = MaterialTheme.typography.bodySmall, color = SettingsSoft)
        WithNote(GarminDirectTexts.FORGET_NOTE) {
            OutlinedButton(onClick = {
                scope.launch {
                    if (on) BleSessions.stopListening(ctx)
                    withContext(Dispatchers.IO) { sl.garminDirect.forget() }
                    BleSessions.quietMarker.set(ctx, on = false)
                    CompanionPairing.disassociate(ctx, s.address)
                    notice = tr("Hodinky odebrány z Pulse4. Data zůstávají.", "The watch was removed from Pulse4. The data stays.")
                    refresh++
                }
            }, enabled = !running, modifier = Modifier.fillMaxWidth()) { Text(tr("Zapomenout hodinky", "Forget the watch")) }
        }
    }
}

/** Co se z hodinek naposledy načetlo: na první pohled jen kdy, hodnoty po rozbalení. Surová data jsou v Diagnostice. */
@Composable
private fun LastReadingCard(s: GarminDirectStatus, failed: Boolean) {
    val result = s.lastResult?.takeIf { it.isNotBlank() && !failed } ?: return
    SettingsExpandableCard(tr("Co se z hodinek načetlo", "What was read from the watch"), s.lastSyncMs?.let { tr("Naposledy ${activeFmt.time(it)}", "Last ${activeFmt.time(it)}") }.orEmpty(), artwork = CardArt.Comparison) {
        val values = GarminLiveTexts.values(result)
        values.forEach { (label, value) -> SettingsValueRow(label, value, Color.White) }
        if (values.isEmpty()) Text(result, style = MaterialTheme.typography.bodySmall, color = SettingsSoft)
    }
}

/** Čtení po kabelu; rozbalené rovnou, když je kabel zapojený nebo uživatel přišel kvůli němu ([open]). */
@Composable
internal fun GarminUsbMtpCard(sl: ServiceLocator, open: Boolean) {
    val scope = rememberCoroutineScope()
    var refresh by remember { mutableIntStateOf(0) }
    var notice by remember { mutableStateOf<String?>(null) }
    var allHistory by remember { mutableStateOf(false) }
    val running by sl.garminUsb.running.collectAsState()
    val usbEvents by app.pulse4.android.di.GarminUsbMtpService.usbEvents.collectAsState()
    val status by io(Triple(refresh, running, usbEvents)) { sl.garminUsb.status() }
    val s = status ?: return

    val connection = if (s.connectedName != null) {
        tr("Připojeno: ${s.connectedName}", "Connected: ${s.connectedName}") + if (s.hasPermission) tr(" (USB povoleno)", " (USB allowed)") else tr(" (čeká na povolení USB)", " (waiting for USB permission)")
    } else {
        tr("Hodinky nejsou připojené kabelem", "The watch is not connected by cable")
    }
    SettingsExpandableCard(
        tr("Garmin přes USB-C kabel", "Garmin over a USB-C cable"),
        connection,
        if (s.connectedName != null) SettingsGood else SettingsMuted,
        startOpen = open || s.connectedName != null,
        artwork = CardArt.Cable,
    ) {
        CardLead(
            tr(
                "Připojte hodinky jejich USB kabelem přímo k telefonu. Nové záznamy se načtou bez internetu a Garmin Connect zůstane, jak je.",
                "Connect the watch directly to the phone with its USB cable. New records load without the internet and Garmin Connect stays as it is.",
            ),
        )
        s.lastSyncMs?.let {
            Text(tr("Naposledy načteno: ${activeFmt.time(it)}", "Last loaded: ${activeFmt.time(it)}"), style = MaterialTheme.typography.bodySmall, color = SettingsMuted)
        }
        s.lastResult?.takeIf { it.isNotBlank() }?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, color = SettingsMuted)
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
                modifier = Modifier.fillMaxWidth(),
            ) { Text(if (running) tr("Načítám…", "Loading…") else tr("Načíst z hodinek", "Load from the watch")) }
        }
        WithNote(GarminDirectTexts.USB_REFRESH_NOTE) {
            OutlinedButton(onClick = { refresh++ }, enabled = !running, modifier = Modifier.fillMaxWidth()) { Text(tr("Obnovit", "Refresh")) }
        }
        notice?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = Color.White) }
    }
}
