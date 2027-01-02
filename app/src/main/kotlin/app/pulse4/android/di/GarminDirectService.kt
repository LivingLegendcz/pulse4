package app.pulse4.android.di

import app.pulse4.domain.runCatchingCancellable
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.Context
import app.pulse4.android.ble.BleException
import app.pulse4.android.ble.BleGattClient
import app.pulse4.android.ble.BlePermissions
import app.pulse4.android.ble.GarminBleLink
import app.pulse4.android.ble.HrConnectionState
import app.pulse4.android.ble.WatchBeats
import app.pulse4.android.work.BleSessions
import app.pulse4.domain.MetricObservation
import app.pulse4.fit.FitHealthImporter
import app.pulse4.fit.FitHealthResult
import app.pulse4.garmin.ble.DirectoryEntry
import app.pulse4.garmin.ble.FileSyncOptions
import app.pulse4.garmin.ble.GarminChannelBusyException
import app.pulse4.garmin.ble.GarminDataSink
import app.pulse4.garmin.ble.GarminDirectMapper
import app.pulse4.garmin.ble.GarminDirectResult
import app.pulse4.garmin.ble.GarminDirectSync
import app.pulse4.garmin.ble.GarminGatt
import app.pulse4.garmin.ble.GarminProtocolException
import app.pulse4.garmin.ble.GattLink
import app.pulse4.garmin.ble.GfdiSessionConfig
import app.pulse4.garmin.ble.HostCapabilities
import app.pulse4.garmin.ble.LiveSnapshot
import app.pulse4.garmin.ble.LiveValueReader
import app.pulse4.garmin.ble.TrafficRecorder
import app.pulse4.garmin.ble.WatchBeat
import app.pulse4.garmin.ble.WatchBeatReader
import app.pulse4.garmin.ble.WatchBeatsUnavailableException
import app.pulse4.garmin.ble.WatchControl
import app.pulse4.garmin.ble.WatchUpload
import app.pulse4.garmin.ble.tools.SwitchedTrafficLog
import app.pulse4.domain.PLog
import app.pulse4.domain.tr
import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Už spárované Bluetooth zařízení v telefonu (pro čtení vedle Garmin Connect bez odpárování). */
data class BondedWatchCandidate(
    val address: String,
    val name: String,
    val looksLikeGarmin: Boolean,
)

/** Stav přímého Garmin spojení pro kartu v nastavení. */
data class GarminDirectStatus(
    val address: String?,
    val name: String?,
    val lastSyncMs: Long?,
    val lastResult: String?,
    val recordTraffic: Boolean,
    val coexistenceMode: Boolean,
    val listen: WatchListenStatus,
    val running: Boolean,
    val permissionGranted: Boolean,
    /** Čas posledního pokusu (i neúspěšného), aby šlo poznat, jestli je „poslední výsledek“ čerstvý. */
    val lastAttemptMs: Long? = null,
    /** Zkušební tichý režim čtení vedle Garmin Connect (bez služby a oznámení). */
    val quiet: Boolean = false,
    /** Poslední známý stav baterie hodinek. */
    val battery: WatchBattery? = null,
)

/** Baterie hodinek v procentech a kdy to řekly. */
data class WatchBattery(val percent: Int, val atMs: Long)

/** Údery srdce pro ranní měření HRV z hodinek Garmin. */
class GarminWatchBeats(private val garmin: () -> GarminDirectService) : WatchBeats {
    override fun supports(address: String) = garmin().isWatch(address)
    override suspend fun read(address: String, onState: (HrConnectionState) -> Unit, onBeat: (WatchBeat) -> Unit) =
        garmin().readBeats(address, onState, onBeat)
}

/**
 * Přímá synchronizace Garmin hodinek přes vlastní BLE (bez Garmin Connect a cloudu). Protokol a zpracování dat
 * jsou v JVM modulu `:garmin-ble` (testovaném simulátorem hodinek); tady je jen Android lepidlo: spojení,
 * evidence stažených souborů, ukládání a záznam provozu pro diagnostiku.
 *
 * Stav ověření na skutečných hodinkách vede `docs/garmin-ble.md`.
 */
class GarminDirectService(private val context: Context, private val sl: ServiceLocator) {
    private val mutex = Mutex()

    /** Výsledek uložení záznamu provozu z posledního běhu: null = záznam vypnutý, true/false = uložen / neuložen. */
    @Volatile private var lastLogSaved: Boolean? = null
    private val _running = MutableStateFlow(false)
    val running: StateFlow<Boolean> get() = _running

    private val dir: File get() = File(context.noBackupFilesDir, "garmin-ble").apply { mkdirs() }
    val logDir: File get() = File(dir, "logs").apply { mkdirs() }

    var address: String?
        get() = sl.settings.getRaw(K_ADDRESS)?.takeIf { it.isNotBlank() }
        private set(v) = sl.settings.put(K_ADDRESS, v ?: "")

    var deviceName: String?
        get() = sl.settings.getRaw(K_NAME)?.takeIf { it.isNotBlank() }
        private set(v) = sl.settings.put(K_NAME, v ?: "")

    var recordTraffic: Boolean
        get() = sl.settings.getRaw(K_RECORD) == "1"
        set(v) {
            sl.settings.put(K_RECORD, if (v) "1" else "0")
            logChanges.incrementAndGet()
        }

    /** Přepnutí záznamu a smazání záznamů; běžící spojení podle nich svůj záznam zahodí (viz [SwitchedTrafficLog]). */
    private val logChanges = AtomicInteger()

    /**
     * Hodinky zůstávají v Garmin Connect. pulse4 pak o soubory nežádá (hodinky je dají jen jedné aplikaci), ale
     * poslouchá přenos pro Garmin Connect ([listener]) a sám si čte jen živé hodnoty.
     */
    var coexistenceMode: Boolean
        get() = sl.settings.getRaw(K_COEXISTENCE) == "1"
        set(v) = sl.settings.put(K_COEXISTENCE, if (v) "1" else "0")

    val listener by lazy { GarminWatchListener(context, sl, this) }

    /** Hledání hodinek podle signálu a zvonění. */
    val finder by lazy { WatchFinder({ readyAddress() }, find = ::find) }

    /** Nerušit na hodinkách podle režimu telefonu. */
    val phoneMode: PhoneModeToWatch by lazy {
        fun connected() = listening &&
            if (coexistenceMode) listener.phase.value == WatchListenPhase.CONNECTED else companion.phase.value == WatchLinkPhase.CONNECTED
        val returned = combine(listener.phase, companion.phase) { _, _ -> connected() }.distinctUntilChanged()
        PhoneModeToWatch(context, sl, "garminBle.phoneMode", ::connected, returned) { control { phoneMode.apply(it) } }
    }

    /** Trvalé spojení bez Garmin Connect. */
    val companion by lazy { WatchCompanion(context, sl, this) }

    /** Uživatel zapnul průběžné čtení vedle Garmin Connect, nebo bez něj trvalé spojení (viz [coexistenceMode]). */
    var listening: Boolean
        get() = address != null && sl.settings.getRaw(K_LISTENING) == "1"
        set(v) = sl.settings.put(K_LISTENING, if (v) "1" else "0")

    /** Stabilní 64bitové ID klienta pro vrstvu ML (umožní hodinkám po výpadku zavřít staré kanály). */
    private val clientId: Long
        get() = sl.settings.getRaw(K_CLIENT)?.toLongOrNull() ?: SecureRandom().nextLong().also { sl.settings.put(K_CLIENT, it.toString()) }

    /** Zástup za Garmin Connect má vlastní ID, aby mu krátká spojení pulse4 nezavřela kanál. */
    private val standInId get() = clientId xor 1L

    internal val ownClients: Set<Long> get() = setOf(clientId, clientId.inv(), standInId)

    fun status() = GarminDirectStatus(
        address = address,
        name = deviceName,
        lastSyncMs = lastSyncMs,
        lastResult = sl.settings.getRaw(K_LAST_RESULT),
        recordTraffic = recordTraffic,
        coexistenceMode = coexistenceMode,
        listen = listener.status(),
        running = _running.value,
        permissionGranted = BlePermissions.granted(context),
        lastAttemptMs = lastAttemptMs,
        quiet = BleSessions.quietMarker.isSet(context),
        battery = sl.settings.getRaw(K_BATTERY)?.split('@')?.takeIf { it.size == 2 }?.let { (percent, at) -> WatchBattery(percent.toIntOrNull() ?: return@let null, at.toLongOrNull() ?: 0L) },
    )

    internal val lastAttemptMs: Long? get() = sl.settings.getRaw(K_LAST_ATTEMPT)?.toLongOrNull()
    internal val lastSyncMs: Long? get() = sl.settings.getRaw(K_LAST_SYNC)?.toLongOrNull()

    /** Seznam už spárovaných BT zařízení v systému (nevyžaduje sken ani odpárování od Garmin Connect). */
    @SuppressLint("MissingPermission")
    fun bondedCandidates(): List<BondedWatchCandidate> {
        if (!BlePermissions.granted(context)) return emptyList()
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter ?: return emptyList()
        return runCatchingCancellable { adapter.bondedDevices.orEmpty() }.getOrDefault(emptySet())
            .map { d ->
                val name = runCatchingCancellable { d.name }.getOrNull().orEmpty().ifBlank { d.address }
                val lower = name.lowercase(java.util.Locale.ROOT)
                val isGarmin = GARMIN_NAME_HINTS.any { it in lower }
                BondedWatchCandidate(d.address, name, isGarmin)
            }
            .sortedWith(compareByDescending<BondedWatchCandidate> { it.looksLikeGarmin }.thenBy { it.name.lowercase(java.util.Locale.ROOT) })
    }

    fun remember(address: String, name: String?) {
        this.address = address
        deviceName = name
        coexistenceMode = false
        sl.settings.put(K_FIRST_PAIRING, "1")
        // První synchronizace jen za posledních 14 dní, ať se nestahuje celá paměť hodinek.
        sl.settings.put(K_NOT_BEFORE, (System.currentTimeMillis() - FIRST_SYNC_WINDOW_MS).toString())
        app.pulse4.android.work.GarminBleSyncWorker.schedule(context, enabled = true)
    }

    /** Vybere hodinky, které už jsou spárované v Androidu, a zapne čtení vedle Garmin Connect. */
    fun rememberBonded(address: String, name: String?) {
        this.address = address
        deviceName = name
        coexistenceMode = true
        listening = true
        sl.settings.put(K_FIRST_PAIRING, "0")
        sl.settings.put(K_NOT_BEFORE, (System.currentTimeMillis() - FIRST_SYNC_WINDOW_MS).toString())
        app.pulse4.android.work.GarminBleSyncWorker.schedule(context, enabled = true)
    }

    fun forget() {
        address = null
        deviceName = null
        coexistenceMode = false
        listening = false
        listener.clearStatus()
        sl.settings.put(K_LAST_RESULT, "")
        sl.settings.put(K_BATTERY, "")
        phoneMode.forget()
        app.pulse4.android.work.GarminBleSyncWorker.schedule(context, enabled = false)
    }

    /**
     * Synchronizace; souběžné volání (UI + worker) počká na běžící běh a pak skončí bez nového spojení.
     *
     * Ruční synchronizace z obrazovky se volá přes `BleSessions.runWatchSync`: běží v rozsahu aplikace pod službou
     * v popředí, takže ji odchod z Nastavení nezruší (první stažení trvá minuty). Výsledek se uloží jako poslední
     * výsledek, i když na něj už nikdo nečeká.
     *
     * [interactive] = started by the user on screen. Audit 2026-12 (8): only then may a missing bond start pairing;
     * the background worker needs an existing bond and never pairs unattended.
     */
    suspend fun sync(nowMs: Long = System.currentTimeMillis(), interactive: Boolean = true): String = withContext(Dispatchers.IO) {
        val addr = address ?: return@withContext tr("Hodinky nejsou spárované.", "The watch is not paired.")
        if (!BlePermissions.granted(context)) return@withContext tr("Chybí oprávnění „Zařízení v okolí“.", "The “Nearby devices” permission is missing.")
        // Stejná brána jako ostatní synchronizace: nezletilý čekající na souhlas zákonného zástupce nic nestahuje.
        if (runCatchingCancellable { sl.shareService.isAppGatedForGuardian() }.getOrDefault(true)) return@withContext GUARDIAN_GATED
        // Dvě spojení se stejným ID by si v hodinkách navzájem zavřela kanály: trvalé stahuje samo.
        if (!coexistenceMode && listening) return@withContext companion.syncNow()
        if (mutex.isLocked) return@withContext mutex.withLock { tr("Synchronizace už proběhla.", "A sync is already running.") }
        mutex.withLock {
            _running.value = true
            lastLogSaved = null
            sl.settings.put(K_LAST_ATTEMPT, nowMs.toString())
            val msg = try {
                if (coexistenceMode) GarminLiveTexts.describe(readLive(addr, nowMs).also { if (interactive) readBatteryAlongside(addr, nowMs + 2) }) else describe(runSync(addr, nowMs, interactive))
            } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                // Skutečné zrušení (uživatel odešel, worker byl zastaven) se propaguje; všechno ostatní se uživateli řekne.
                GarminSyncFailures.message(e, tr("Synchronizace", "Sync")) ?: throw e
            } finally {
                _running.value = false
            }
            sl.settings.put(K_LAST_RESULT, msg)
            PLog.i(TAG) { "sync (${if (interactive) "ručně" else "na pozadí"}, koexistence=$coexistenceMode, záznam=$recordTraffic, uložen=$lastLogSaved): $msg" }
            msg
        }
    }

    /** Běží-li průběžné čtení vedle Garmin Connect, druhé spojení se neotevírá: o čas i dosah hodinek se stará ono. */
    private val listenerServes get() = coexistenceMode && listening && listener.phase.value != WatchListenPhase.OFF

    /** Plánovaná úloha na pozadí. */
    suspend fun syncScheduled() {
        if (listenerServes) listener.readIfLongAgo() else sync(interactive = false)
    }

    /** Otevření aplikace: hned doplní, co je v hodinkách nového. Volat i opakovaně, odstup se hlídá tady. */
    suspend fun syncOnOpen(nowMs: Long = System.currentTimeMillis()) {
        if (address == null || !BlePermissions.granted(context)) return
        if (coexistenceMode && listening) return listener.onAppOpened()
        if (GarminWatchListener.liveReadDue(nowMs, lastAttemptMs)) sync(nowMs, interactive = false)
    }

    /**
     * Živé hodnoty vedle Garmin Connect. Když hodinky všechno odmítnou a řeknou, na kterém páru to mají volné, zkusí se
     * to tam ještě jednou (jen živé hodnoty; soubory drží Garmin Connect a pulse4 se o ně nehlásí).
     */
    private suspend fun readLive(addr: String, nowMs: Long): LiveSnapshot {
        val (used, values) = readLive(addr, nowMs, busy = listener.takenPairs)
        val free = values.tryOn.takeIf { values.isEmpty && it != used } ?: return values
        // Vlastní čas = vlastní záznam provozu; první odmítnutý pokus zůstane pro ladění.
        return readLive(addr, nowMs + 1, busy = allPairs - free).second
    }

    /** Jeden pokus vlastními kanály; uloží se stejně jako hodnoty ze souborů. Vrací i použitý pár. */
    private suspend fun readLive(addr: String, nowMs: Long, busy: Set<UUID>): Pair<UUID, LiveSnapshot> = withWatch(addr, nowMs) { client, recorder ->
        client.requireBonded()
        val link = GarminBleLink.open(client, this, busy)
        recorder.note("GATT pár: ${link.pairLabel}, živé hodnoty vedle Garmin Connect")
        val values = LiveValueReader(link, clientId, recorder).read()
        val items = GarminDirectMapper.map(values.toHealth(), sl.settings.accountId, sl.settings.zoneId, deviceName, java.time.ZoneId.systemDefault().id)
        GarminDirectStore.store(sl.db, items)
        if (!values.isEmpty) sl.settings.put(K_LAST_SYNC, nowMs.toString())
        link.rxUuid to values
    }

    /** Hodinky Garmin spárované s telefonem (i když si je uživatel v pulse4 nevybral). Pásy Garmin mají standardní profil tepu. */
    fun isWatch(address: String): Boolean = BlePermissions.granted(context) && (
        address.equals(this.address, ignoreCase = true) ||
            bondedCandidates().any { it.looksLikeGarmin && it.address.equals(address, ignoreCase = true) && !it.name.startsWith("hrm", ignoreCase = true) }
        )

    /**
     * Čte časy mezi údery z hodinek vlastními kanály, i vedle Garmin Connect, dokud ho volající nezruší. Zámek drží po
     * celou dobu: druhé spojení se stejným ID klienta by kanály zavřelo. Trvalé spojení bez Garmin Connect zámek nemá,
     * vedle něj proto měření vystupuje pod jiným ID.
     */
    suspend fun readBeats(addr: String, onState: (HrConnectionState) -> Unit, onBeat: (WatchBeat) -> Unit): Unit = withContext(Dispatchers.IO) {
        val id = if (!coexistenceMode && listening) clientId.inv() else clientId
        suspend fun attempt(nowMs: Long, busy: Set<UUID>): Unit = withWatch(addr, nowMs) { client, recorder ->
            onState(HrConnectionState.Connecting)
            val link = GarminBleLink.open(client, this, busy) {
                connect(BEATS_CONNECT_MS, requireBond = true)
                onState(HrConnectionState.DiscoveringServices)
            }
            recorder.note("GATT pár: ${link.pairLabel}, údery srdce pro ranní měření")
            WatchBeatReader(link, id, recorder).read(onReady = { onState(HrConnectionState.Connected(deviceName)) }, onBeat = onBeat)
        }
        // Po otevření aplikace se právě čtou živé hodnoty: počkat na ně, ale ne na dlouhé stahování souborů.
        var locked = false
        withTimeoutOrNull(BEATS_LOCK_WAIT_MS) {
            while (!mutex.tryLock()) delay(BEATS_LOCK_STEP_MS)
            locked = true
        }
        if (!locked) throw BleException(tr("Hodinky právě stahují data, zkuste to za chvíli.", "The watch is syncing right now, try again in a while."))
        try {
            val nowMs = System.currentTimeMillis()
            try {
                attempt(nowMs, busy = listener.takenPairs)
            } catch (e: WatchBeatsUnavailableException) {
                attempt(nowMs + 1, busy = allPairs - (e.tryOn ?: throw e))
            }
        } finally {
            mutex.unlock()
        }
    }

    /** Jde teď zkusit poslat soubor rovnou do hodinek? */
    val canUpload: Boolean get() = address != null && BlePermissions.granted(context)

    /**
     * Zapíše soubory do hodinek: přes trvalé spojení, když běží, jinak vlastním krátkým spojením. To vedle Garmin
     * Connect používá pár, na kterém Garmin Connect nemluví; obsazený pár hodinky odmítnou a řeknou, který je volný.
     * [files] se zavolá, až když je spojení navázané.
     */
    suspend fun upload(files: suspend () -> List<WatchUpload>): Unit = withContext(Dispatchers.IO) {
        val addr = readyAddress()
        if (permanent) return@withContext companion.upload(files)
        mutex.withLock { briefly(addr, HostCapabilities.SYNC_AND_TIME) { _, sync -> sync.upload(files) } }
    }

    /** Vybrané hodinky, se kterými smí aplikace teď mluvit na přání uživatele. */
    internal suspend fun readyAddress(): String {
        val addr = address ?: throw BleException(tr("Hodinky nejsou vybrané", "No watch is selected"))
        if (!BlePermissions.granted(context)) throw BleException(tr("Chybí oprávnění „Zařízení v okolí“", "The “Nearby devices” permission is missing"))
        if (runCatchingCancellable { sl.shareService.isAppGatedForGuardian() }.getOrDefault(true)) throw BleException(GUARDIAN_GATED)
        return addr
    }

    private val permanent get() = !coexistenceMode && listening

    /** Krátké vlastní spojení; obsazený pár hodinky odmítnou a řeknou, který je volný, tam se to zkusí jednou znovu. */
    private suspend fun <T> briefly(
        addr: String, can: HostCapabilities, nowMs: Long = System.currentTimeMillis(), work: suspend CoroutineScope.(BleGattClient, GarminDirectSync) -> T,
    ): T {
        suspend fun attempt(atMs: Long, busy: Set<UUID>): T = withWatch(addr, atMs) { client, recorder ->
            client.requireBonded()
            work(client, fileSync(GarminBleLink.open(client, this, busy), recorder, can) { atMs })
        }
        return try {
            attempt(nowMs, if (coexistenceMode) listener.takenPairs else emptySet())
        } catch (e: GarminChannelBusyException) {
            attempt(nowMs + 1, allPairs - (e.tryOn ?: throw e))
        }
    }

    /** Nemá na žádném z [pairs] relaci jiná aplikace? Pár, který hodinky nenabízejí, se přeskočí. */
    internal suspend fun pairsFree(pairs: Set<UUID>): Boolean = withContext(Dispatchers.IO) {
        val addr = readyAddress()
        mutex.withLock {
            pairs.all { pair ->
                withWatch(addr, System.currentTimeMillis(), save = false) { client, recorder ->
                    client.requireBonded()
                    val link = GarminBleLink.open(client, this, allPairs - pair)
                    link.rxUuid != pair || fileSync(link, recorder, HostCapabilities.STAND_IN, standInId, System::currentTimeMillis).isFree()
                }
            }
        }
    }

    /** Drží relaci kvůli hledání telefonu, na páru, který Garmin Connect nepoužívá ([avoid]). Viz `PhoneStandIn`. */
    internal suspend fun standIn(avoid: Set<UUID>, onLinked: (UUID) -> Unit, onFindPhone: (Int?) -> Unit, onNews: () -> Unit): Unit = withContext(Dispatchers.IO) {
        withWatch(readyAddress(), System.currentTimeMillis()) { client, recorder ->
            client.requireBonded()
            val link = GarminBleLink.open(client, this, avoid.ifEmpty { setOf(GarminGatt.RX_NOTIFY_V2) })
            if (link.rxUuid in avoid) throw BleException("no pair free for the stand-in")
            fileSync(link, recorder, HostCapabilities.STAND_IN, standInId, System::currentTimeMillis).standIn({ onLinked(link.rxUuid) }, onFindPhone, onNews)
        }
    }

    /** Ovládání hodinek, dokud [work] běží: přes stálé spojení, nebo krátkým vlastním i vedle Garmin Connect. */
    suspend fun control(work: suspend (WatchControl) -> Unit): Unit = withContext(Dispatchers.IO) {
        val addr = readyAddress()
        suspend fun served(control: WatchControl) {
            readBattery(control)
            work(control)
        }
        if (permanent) return@withContext served(companion.linked().second)
        mutex.withLock { briefly(addr, HostCapabilities.CONTROL) { _, sync -> sync.control(::served) } }
    }

    /**
     * Hledání hodinek: měří sílu signálu, dokud ho volající nezruší nebo se spojení neztratí (pak skončí [BleException]).
     * Měření funguje i tehdy, když hodinky vlastní relaci odmítnou a rozezvonit je nejde.
     *
     * @param ring obsluha zvonění; `null` místo [WatchRinger] znamená, že hodinky rozezvonit nejde
     */
    suspend fun find(onSignal: (Int) -> Unit, ring: suspend (Ringer?) -> Unit): Unit = withContext(Dispatchers.IO) {
        val addr = readyAddress()
        if (permanent) {
            val (client, control) = companion.linked()
            launch { measureSignal(client, onSignal) }
            return@withContext ring(WatchRinger(control, client))
        }
        mutex.withLock {
            briefly(addr, HostCapabilities.CONTROL) { client, sync ->
                launch { measureSignal(client, onSignal) }
                try {
                    sync.control { control ->
                        readBattery(control)
                        ring(WatchRinger(control, client))
                    }
                } catch (e: GarminProtocolException) {
                    if (e is GarminChannelBusyException && e.tryOn != null || !client.isConnected) throw e
                    PLog.i(TAG) { "find: no session, signal only: ${e.message}" }
                    ring(WatchRinger(null, client).takeIf { it.standard })
                }
            }
        }
    }

    /** Baterie je jen doplněk: když ji hodinky neřeknou, nic dalšího tím nekončí. */
    internal suspend fun readBattery(control: WatchControl) {
        runCatchingCancellable { control.battery() }
            .onSuccess { percent -> percent?.let { sl.settings.put(K_BATTERY, "$it@${System.currentTimeMillis()}") } }
            .onFailure { PLog.i(TAG) { "battery not read: ${it.message}" } }
    }

    private suspend fun readBatteryAlongside(addr: String, nowMs: Long) {
        runCatchingCancellable { briefly(addr, HostCapabilities.CONTROL, nowMs) { _, sync -> sync.control(::readBattery) } }
            .onFailure { PLog.i(TAG) { "battery not read: ${it.message}" } }
    }

    private val allPairs get() = GarminGatt.V2_PAIRS.map { it.first }.toSet()

    /** Jedno spojení s hodinkami včetně záznamu provozu, který se uloží i po chybě. */
    private suspend fun <T> withWatch(addr: String, nowMs: Long, save: Boolean = true, block: suspend CoroutineScope.(BleGattClient, TrafficRecorder) -> T): T = coroutineScope {
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter ?: throw BleException(tr("Telefon nemá Bluetooth", "The phone has no Bluetooth"))
        if (!adapter.isEnabled) throw BleException(tr("Bluetooth je vypnutý", "Bluetooth is off"))
        // Záznam provozu jen v paměti (s limitem) a na disk až zapečetěný klíčem z Keystore jako ostatní data.
        val log = trafficLog()
        val client = BleGattClient(context, adapter.getRemoteDevice(addr))
        try {
            block(client, log)
        } finally {
            client.close()
            // Záznam se uloží i po chybě (např. odmítnutá registrace): právě ten je pro ladění nejcennější.
            if (save) lastLogSaved = saveTrafficLog(log)
        }
    }

    internal fun trafficLog() = SwitchedTrafficLog({ recordTraffic }, logChanges::get)

    /** @return uložilo se? `null` = záznam je vypnutý. Opakované uložení téhož záznamu předchozí obsah nahradí. */
    internal fun saveTrafficLog(log: SwitchedTrafficLog): Boolean? = synchronized(logChanges) {
        val text = log.text() ?: return null
        runCatchingCancellable { File(logDir, "garmin-${log.startedMs}$LOG_SUFFIX").writeBytes(sl.sealedFiles.seal(text.toByteArray())) }
            .onFailure { e -> PLog.w(TAG, e) { "traffic log not saved" } }
            .onSuccess { pruneLogs() }
            .isSuccess
    }

    internal fun ledger() = GarminSyncLedger.forDir(dir)

    private suspend fun runSync(addr: String, nowMs: Long, interactive: Boolean): GarminDirectResult {
        relabelOldImportsOnce()
        rebuildDayCountersOnce()
        return withWatch(addr, nowMs) { client, recorder ->
            // Data se vyměňují jen po dokončeném párování (šifrovaný bond); jinak synchronizace skončí chybou.
            if (interactive) client.awaitBond() else client.requireBonded()
            val link = GarminBleLink.open(client, this)
            fileSync(link, recorder, HostCapabilities.SYNC_AND_TIME) { nowMs }.run(syncOptions()).also { remember(it, nowMs) }
        }
    }

    internal fun fileSync(link: GattLink, recorder: TrafficRecorder, capabilities: HostCapabilities, client: Long = clientId, nowMs: () -> Long): GarminDirectSync {
        recorder.note("GATT pár: ${(link as? GarminBleLink)?.pairLabel}")
        val config = GfdiSessionConfig(clientId = client, firstPairing = sl.settings.getRaw(K_FIRST_PAIRING) == "1", hostCapabilities = capabilities)
        return GarminDirectSync(
            link, config, ledger(), sink(nowMs = nowMs), sl.settings.accountId, recorder,
            dataZoneId = sl.settings.zoneId, partials = partialDownloads(),
        )
    }

    internal fun syncOptions() = FileSyncOptions(notBeforeMs = sl.settings.getRaw(K_NOT_BEFORE)?.toLongOrNull())

    private fun remember(result: GarminDirectResult, nowMs: Long) {
        sl.settings.put(K_FIRST_PAIRING, "0")
        sl.settings.put(K_LAST_SYNC, nowMs.toString())
        sl.watchToGarmin.onWatchRead(nowMs)
        if (deviceName == null) deviceName = result.device.deviceName.ifBlank { result.device.deviceModel }
        with(result.device) {
            sl.settings.put(K_DEVICE_INFO, "$deviceName / $deviceModel, produkt $productNumber, FW $softwareVersionLabel, protokol $protocolVersion, max. paket $maxPacketSize")
        }
    }

    /** Výsledek stažení přes trvalé spojení ([WatchCompanion]) uloží stejně jako výsledek jednorázové synchronizace. */
    internal fun finishSync(result: Result<GarminDirectResult>, nowMs: Long): String {
        result.onSuccess { remember(it, nowMs) }
        val text = result.fold(::describe) { GarminSyncFailures.message(it as Exception, tr("Synchronizace", "Sync")) ?: throw it }
        sl.settings.put(K_LAST_ATTEMPT, nowMs.toString())
        sl.settings.put(K_LAST_RESULT, text)
        return text
    }

    /** @param own soubor stáhlo Pulse4 samo; soubor zachycený vedle Garmin Connect do účtu dopraví Garmin Connect. */
    internal fun sink(maxAgeMs: Long = GarminDirectStore.MAX_AGE_MS, own: Boolean = true, nowMs: () -> Long) = object : GarminDataSink {
        override suspend fun rawFile(entry: DirectoryEntry, bytes: ByteArray) {
            saveRawFit(bytes)
            if (own) sl.watchToGarmin.offer(bytes, nowMs())
        }

        override suspend fun activityFit(entry: DirectoryEntry, bytes: ByteArray) {
            sl.importService.importFit(bytes, nowMs(), sourceProvider = app.pulse4.domain.Provider.GARMIN_DIRECT)
        }

        override suspend fun observations(items: List<MetricObservation>) = GarminDirectStore.store(sl.db, items, maxAgeMs)
    }

    private fun describe(r: GarminDirectResult): String = buildString {
        append("${r.device.deviceName.ifBlank { r.device.deviceModel }}: ")
        if (r.files.downloaded == 0 && r.files.failed.isEmpty()) append(tr("nic nového", "nothing new")) else append(tr(
            "${app.pulse4.ui.CzechPlural.files(r.files.downloaded)}, ${r.observations} měření, ${app.pulse4.ui.CzechPlural.activities(r.activities)}",
            "${app.pulse4.ui.CzechPlural.files(r.files.downloaded)}, ${r.observations} measurements, ${app.pulse4.ui.CzechPlural.activities(r.activities)}",
        ))
        if (r.files.failed.isNotEmpty()) append(", ${app.pulse4.ui.CzechPlural.filesFailed(r.files.failed.size)}")
        if (r.unparsedFiles.isNotEmpty()) append(", ${app.pulse4.ui.CzechPlural.filesUnrecognized(r.unparsedFiles.size)}")
        GarminDirectStore.sleepNote(context, r.sleepFilesWithoutStages, r.sleepFilesUnreadable)?.let { append(". ").append(it) }
    }

    /** Uloží surový FIT šifrovaně s omezenou retencí (používá BLE i USB-C MTP import). */
    /**
     * D-05: aktivity stažené z hodinek před opravou byly uložené jako ruční import. Jednou se podle uložených
     * kopií souborů (jméno = hash) přeznačí na zdroj „přímo z hodinek“, aby je sdílení „jen Garmin“ nevynechávalo.
     */
    fun relabelOldImportsOnce() {
        if (sl.settings.getRaw(RELABEL_FLAG) == "1") return
        val hashes = File(dir, "fit").list().orEmpty().map { it.removeSuffix(".fit.enc") }
        sl.importService.relabelWatchImports(hashes)
        sl.settings.put(RELABEL_FLAG, "1")
    }

    /**
     * Jednou po aktualizaci najde zdravotní snímky v uložených kopiích souborů. Dřívější verze je ukládala mezi aktivity
     * jako dvouminutové „Ostatní“, proto se tyto záznamy smažou.
     */
    private fun collectSnapshotsOnce() = ImportService.runOnceWithFlag(sl.settings::getRaw, sl.settings::put, SNAPSHOTS_FLAG) {
        val files = (sealedFits() + sl.importService.shortFileActivities()).distinctBy { it.name }
        for (f in files) {
            val health = runCatchingCancellable { (FitHealthImporter.parse(openFit(f)) as? FitHealthResult.Ok)?.health }.getOrNull()
            if (health == null || health.snapshots.isEmpty()) continue
            GarminDirectStore.store(sl.db, GarminDirectMapper.map(health, sl.settings.accountId, sl.settings.zoneId, deviceName ?: "Garmin"))
            sl.importService.removeFileActivity(f.name.removeSuffix(".fit.enc"))
        }
    }

    /** Jednou po aktualizaci přepočítá denní čítače z uložených souborů, viz [GarminDirectStore.rebuildDayCounters]. */
    fun rebuildDayCountersOnce() {
        collectSnapshotsOnce()
        ImportService.runOnceWithFlag(sl.settings::getRaw, sl.settings::put, DAY_COUNTERS_FLAG) {
            val files = sealedFits().mapNotNull { f ->
                runCatchingCancellable { (FitHealthImporter.parse(openFit(f)) as? FitHealthResult.Ok)?.health }.getOrNull()
            }
            GarminDirectStore.rebuildDayCounters(
                sl.db, files, sl.settings.accountId, sl.settings.zoneId, deviceName ?: "Garmin", ZoneId.systemDefault().id,
            )
        }
    }

    fun saveRawFit(bytes: ByteArray) {
        val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        val fitDir = File(dir, "fit").apply { mkdirs() }
        File(fitDir, "$hash.fit.enc").writeBytes(sl.sealedFiles.seal(bytes))
        pruneFits(fitDir)
    }

    private fun pruneLogs() {
        logDir.listFiles().orEmpty().sortedByDescending { it.lastModified() }.drop(MAX_LOGS).forEach { it.delete() }
    }

    private fun pruneFits(fitDir: File) {
        val sorted = fitDir.listFiles().orEmpty().filter { it.name.endsWith(".fit.enc") }.sortedByDescending { it.lastModified() }
        val unsent = sl.watchToGarmin.unsentFiles()
        var totalBytes = 0L
        sorted.forEachIndexed { idx, file ->
            totalBytes += file.length()
            if (file.name.removeSuffix(".fit.enc") in unsent) return@forEachIndexed
            if (idx >= MAX_STORED_FITS || totalBytes > MAX_STORED_FIT_BYTES) file.delete()
        }
    }

    /** Pro diagnostiku: zapečetěné záznamy provozu, šifrované surové FIT (nejnovější první) a evidence stažených souborů. */
    fun trafficLogs(): List<File> {
        sealLegacyLogs()
        return logDir.listFiles().orEmpty().filter { it.name.endsWith(LOG_SUFFIX) }.sortedByDescending { it.lastModified() }
    }

    /** Rozšifruje záznam provozu (jen pro export, na výslovnou žádost uživatele). */
    fun openLog(file: File): ByteArray = sl.sealedFiles.open(file.readBytes())

    /** Záznamy z dřívější verze byly v čistém textu: zapečetit a originál smazat. */
    private fun sealLegacyLogs() {
        logDir.listFiles().orEmpty().filter { it.name.endsWith(".gfdilog") }.forEach { f ->
            runCatchingCancellable {
                File(logDir, f.name + ".enc").writeBytes(sl.sealedFiles.seal(f.readBytes()))
                f.delete()
            }
        }
    }
    fun sealedFits(): List<File> = File(dir, "fit").listFiles().orEmpty().filter { it.name.endsWith(".fit.enc") }.sortedByDescending { it.lastModified() }
    /** Rozšifruje surový FIT z [sealedFits] (prohlížeč a balíček diagnostiky). */
    fun openFit(file: File): ByteArray = sl.sealedFiles.open(file.readBytes())

    fun ledgerFile(): File = File(dir, GarminSyncLedger.FILE_NAME)

    /** Rozpracovaná stažení (zapečetěná); po přerušení synchronizace se pokračuje od posledního ověřeného místa. */
    private fun partialDownloads() = GarminPartialDownloads(File(dir, GarminPartialDownloads.DIR_NAME), sl.sealedFiles::seal, sl.sealedFiles::open)
    fun lastDeviceInfo(): String? = sl.settings.getRaw(K_DEVICE_INFO)?.takeIf { it.isNotBlank() }

    /** Smaže záznamy provozu (data z hodinek ani evidence stažených se nemažou). */
    fun clearTrafficLogs() = synchronized(logChanges) {
        logChanges.incrementAndGet()
        logDir.listFiles().orEmpty().forEach { it.delete() }
    }

    companion object {
        private const val TAG = "GarminDirect"
        private const val K_ADDRESS = "garminBle.address"
        private const val K_NAME = "garminBle.name"
        private const val K_RECORD = "garminBle.recordTraffic"
        private const val K_LAST_ATTEMPT = "garminBle.lastAttemptMs"
        private const val K_COEXISTENCE = "garminBle.coexistence"
        private const val K_LISTENING = "garminBle.listening"
        private const val K_BATTERY = "garminBle.battery"
        private const val K_CLIENT = "garminBle.clientId"
        private val GARMIN_NAME_HINTS = listOf(
            "garmin", "fenix", "fēnix", "forerunner", "venu", "epix", "instinct", "edge", "marq", "vivo", "tactix", "enduro", "descent", "hrm",
        )
        private const val BEATS_CONNECT_MS = 12_000L
        private const val BEATS_LOCK_WAIT_MS = 60_000L
        private const val BEATS_LOCK_STEP_MS = 200L
        private const val K_LAST_SYNC = "garminBle.lastSyncMs"
        private const val K_LAST_RESULT = "garminBle.lastResult"
        private const val K_FIRST_PAIRING = "garminBle.firstPairing"
        /** Příznak [relabelOldImportsOnce]; záloha ho eviduje mezi opravami obsahu ([ContentMigration]). */
        internal const val RELABEL_FLAG = "migration.garmin_direct_provider_v1"
        internal const val SNAPSHOTS_FLAG = "migration.garmin_health_snapshots_v1"
        internal const val DAY_COUNTERS_FLAG = "migration.garmin_direct_day_counters_v2"
        private const val K_NOT_BEFORE = "garminBle.notBeforeMs"
        private const val K_DEVICE_INFO = "garminBle.deviceInfo"
        private const val FIRST_SYNC_WINDOW_MS = 14L * 24 * 3600_000
        private const val MAX_LOGS = 30
        private const val MAX_STORED_FITS = 60
        private const val MAX_STORED_FIT_BYTES = 32L * 1024 * 1024
        private const val LOG_SUFFIX = ".gfdilog.enc"
        val GUARDIAN_GATED get() = tr("Synchronizace čeká na souhlas zákonného zástupce.", "The sync is waiting for the legal guardian's consent.")
    }
}
