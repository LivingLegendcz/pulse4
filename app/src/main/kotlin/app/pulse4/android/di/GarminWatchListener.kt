package app.pulse4.android.di

import android.bluetooth.BluetoothManager
import android.content.Context
import android.os.SystemClock
import app.pulse4.android.ble.BleException
import app.pulse4.android.ble.BleGattClient
import app.pulse4.android.ble.bluetoothOn
import app.pulse4.android.work.BoundedWakeLock
import app.pulse4.android.work.FindPhone
import app.pulse4.domain.PLog
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.domain.tr
import app.pulse4.garmin.ble.FitFileTypes
import app.pulse4.garmin.ble.GarminGatt
import app.pulse4.garmin.ble.GarminWatchFiles
import app.pulse4.garmin.ble.HeardFiles
import app.pulse4.garmin.ble.LinkKeeper
import app.pulse4.garmin.ble.MlrHeader
import app.pulse4.garmin.ble.PhoneStandIn
import app.pulse4.garmin.ble.RadioOffException
import app.pulse4.garmin.ble.SharedLinkListener
import app.pulse4.garmin.ble.TrafficRecorder
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Co čtení vedle Garmin Connect právě dělá. */
enum class WatchListenPhase { OFF, RADIO_OFF, WAITING, NO_WATCH_DATA, CONNECTED }

/** Zařízení se spojí, ale službu hodinek Garmin nemá. */
private class NoWatchDataException : RuntimeException(tr("Hodinky nenabízejí službu, kterou pulse4 umí číst", "The watch does not offer a service that Pulse4 can read"))

/** Co už pulse4 vedle Garmin Connect zachytil (přežije restart aplikace). */
data class WatchListenStatus(
    val enabled: Boolean,
    /** Kdy naposledy telefon předal pulse4 zprávu hodinek pro Garmin Connect; `null` = ještě nikdy. */
    val lastHeardMs: Long?,
    val lastFileMs: Long?,
    val files: Int,
    val incomplete: Int,
)

/**
 * Čtení vedle Garmin Connect: pulse4 se připojí ke spojení, které telefon s hodinkami už má, a poslouchá, co
 * hodinky posílají. Tomu, co běží pro Garmin Connect, do hodinek nic nezapisuje; když připojený není, zastoupí ho při
 * hledání telefonu. Skládání souborů je v [SharedLinkListener], tady je Android lepidlo:
 * připojení, opakování po odpojení a uložení stejnou cestou jako soubory z USB.
 *
 * Hostitelem je `BleSessionService` (viz `BleSessions.startListening`).
 */
class GarminWatchListener(private val context: Context, private val sl: ServiceLocator, private val garmin: GarminDirectService) {
    private val _phase = MutableStateFlow(WatchListenPhase.OFF)
    val phase: StateFlow<WatchListenPhase> get() = _phase

    /** Roste s každou změnou [status]; karta podle něj obnoví údaje. */
    private val _changes = MutableStateFlow(0)
    val changes: StateFlow<Int> get() = _changes

    private val wakeLock = BoundedWakeLock("pulse4:garmin-listen")
    private val liveWakeLock = BoundedWakeLock("pulse4:garmin-live")

    /** Kdy (elapsedRealtime) hodinky naposledy něco poslaly pro Garmin Connect. */
    @Volatile private var lastHeardElapsed = 0L

    /** Páry charakteristik, na kterých hodinky mluví s jinou aplikací (vlastní kanály si pulse4 otevře jinde). */
    @Volatile var busySources: Set<UUID> = emptySet()
        private set

    /** Pár, na kterém pulse4 zastupuje Garmin Connect při hledání telefonu. */
    @Volatile private var standInPair: UUID? = null

    /** Páry, kterým se mají krátká vlastní spojení vyhnout. */
    val takenPairs: Set<UUID> get() = (busySources + listOfNotNull(standInPair)).ifEmpty { setOf(GarminGatt.RX_NOTIFY_V2) }

    /** Páry, na kterých naposledy mluvil Garmin Connect, třeba i v dřívějším spojení. */
    private var connectPairs: Set<UUID>
        get() = GarminGatt.V2_PAIRS.map { it.first }.filter { "%04x".format(shortId(it)) in sl.settings.getRaw(K_CONNECT_PAIRS).orEmpty() }.toSet()
        set(v) = sl.settings.put(K_CONNECT_PAIRS, v.joinToString(",") { "%04x".format(shortId(it)) })

    /** Je proč přečíst živé hodnoty. Žádost přežije i dobu, kdy jsou hodinky mimo dosah: čte se hned po jejich návratu. */
    private val readAsked = Channel<Unit>(Channel.CONFLATED)
    private val appOpened = AtomicBoolean()

    /** Uživatel otevřel aplikaci: chce vidět, co je v hodinkách teď. */
    fun onAppOpened() {
        appOpened.set(true)
        readAsked.trySend(Unit)
    }

    /** Pojistka, když hodinky dlouho nic neohlásily a aplikaci nikdo neotevřel. */
    fun readIfLongAgo() {
        if (_phase.value == WatchListenPhase.CONNECTED && liveReadDue(System.currentTimeMillis(), lastLiveMs(), LIVE_EVERY_MS)) readAsked.trySend(Unit)
    }

    /** Kdy se toto čtení naposledy pokusilo o živé hodnoty. */
    @Volatile private var lastTryMs: Long? = null

    /**
     * Od čeho se počítá další čtení živých hodnot: poslední úspěch nebo vlastní pokus. Marný pokus plánované úlohy
     * v době, kdy byly hodinky mimo dosah, čtení po jejich návratu neodkládá.
     */
    private fun lastLiveMs(): Long? = listOfNotNull(garmin.lastSyncMs, lastTryMs).maxOrNull()

    fun status() = WatchListenStatus(
        enabled = garmin.listening,
        lastHeardMs = long(K_HEARD),
        lastFileMs = long(K_FILE),
        files = long(K_FILES)?.toInt() ?: 0,
        incomplete = long(K_INCOMPLETE)?.toInt() ?: 0,
    )

    fun clearStatus() = listOf(K_HEARD, K_FILE, K_FILES, K_INCOMPLETE).forEach { sl.settings.put(it, "") }

    private fun long(key: String): Long? = sl.settings.getRaw(key)?.toLongOrNull()

    private fun add(key: String, count: Int) {
        if (count > 0) sl.settings.put(key, ((long(key) ?: 0L) + count).toString())
    }

    /** Běží, dokud je čtení vedle Garmin Connect zapnuté; hodinky mimo dosah a vypnutý Bluetooth jen čekají. */
    @OptIn(ExperimentalCoroutinesApi::class)
    suspend fun run() = withContext(Dispatchers.IO.limitedParallelism(1)) {
        try {
            _phase.value = WatchListenPhase.WAITING
            // Vedle čtení: přepočet starších souborů nesmí zdržet spojení, první soubor by začal bez pulse4.
            launch(Dispatchers.IO) { runCatchingCancellable { garmin.rebuildDayCountersOnce() }.onFailure { PLog.w(TAG, it) { "day counters not rebuilt" } } }
            val radio = launch {
                bluetoothOn(context).collect { on ->
                    if (!on) _phase.value = WatchListenPhase.RADIO_OFF else _phase.compareAndSet(WatchListenPhase.RADIO_OFF, WatchListenPhase.WAITING)
                }
            }
            LinkKeeper(bluetoothOn(context), { wakeLock.hold(context, it) }, SystemClock::elapsedRealtime).keep(
                wanted = { garmin.listening && allowed() },
                onEnd = { error ->
                    _phase.value = when (error) {
                        is RadioOffException -> WatchListenPhase.RADIO_OFF
                        is NoWatchDataException -> WatchListenPhase.NO_WATCH_DATA
                        else -> WatchListenPhase.WAITING
                    }
                    PLog.i(TAG) { "watch link ended: ${error?.message ?: "closed"}" }
                },
                attempt = ::listenOnce,
            )
            radio.cancel()
        } finally {
            _phase.value = WatchListenPhase.OFF
            wakeLock.release()
        }
    }

    /** Čeká aplikace na souhlas zákonného zástupce? Pak se nic neukládá. */
    internal fun allowed(): Boolean = !runCatchingCancellable { sl.shareService.isAppGatedForGuardian() }.getOrDefault(true)

    private suspend fun listenOnce(linked: () -> Unit) = coroutineScope {
        val address = garmin.address ?: throw BleException(tr("Hodinky nejsou vybrané", "No watch is selected"))
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter?.takeIf { it.isEnabled } ?: throw BleException(tr("Bluetooth je vypnutý", "Bluetooth is off"))
        val recorder = garmin.trafficLog()
        val client = BleGattClient(context, adapter.getRemoteDevice(address))
        val listener = SharedLinkListener(garmin.ownClients, ::findPhone) { recorder.note(it) }
        val others = MutableStateFlow(0)
        val files = HeardFiles()
        val saving = launch {
            files.forEach { bytes ->
                store(bytes)
                readAsked.trySend(Unit)
            }
        }
        var savedMessages = 0L
        var savedIncomplete = 0
        fun checkpoint() {
            if (listener.messagesHeard == savedMessages && listener.filesIncomplete == savedIncomplete) return
            savedMessages = listener.messagesHeard
            add(K_INCOMPLETE, listener.filesIncomplete - savedIncomplete)
            savedIncomplete = listener.filesIncomplete
            sl.settings.put(K_HEARD, System.currentTimeMillis().toString())
            garmin.saveTrafficLog(recorder)
            _changes.value++
        }
        // Krok neběží, když telefon spí, a sám ho nebudí: čtení se pak jen opozdí do nejbližšího probuzení.
        val checkpoints = launch {
            while (true) {
                delay(CHECKPOINT_MS)
                checkpoint()
                readIfLongAgo()
            }
        }
        var live: Job? = null
        var standIn: Job? = null
        try {
            client.connect(CONNECT_WAIT_MS, requireBond = true, whenAvailable = true, onLinked = linked)
            client.discoverServices()
            client.requireBonded()
            val sources = GarminGatt.V2_PAIRS.map { it.first }.filter { client.listen(GarminGatt.SERVICE_V2, it) }
            if (sources.isEmpty()) throw NoWatchDataException()
            recorder.note("Čtení vedle Garmin Connect: ${sources.size} zdrojů, nic se nezapisuje")
            PLog.i(TAG) { "watch link open, listening on ${sources.size} characteristics" }
            _phase.value = WatchListenPhase.CONNECTED
            live = launch { for (ask in readAsked) readLive() }
            standIn = launch { standIn(others) }
            hear(client, listener, recorder, files, others)
        } finally {
            client.close()
            listener.onDisconnected().forEach { queue(files, it) }
            files.close()
            checkpoints.cancel()
            live?.cancel()
            standIn?.cancel()
            checkpoint()
            busySources = emptySet()
            // Celé zachycené soubory se uloží i při odpojení nebo vypnutí: ukládání doběhne a zbytek fronty se vybere tady.
            withContext(NonCancellable) {
                saving.join()
                files.forEach(::store)
            }
        }
    }

    /** Když Garmin Connect připojený není, převezme hledání telefonu z hodinek. Viz [PhoneStandIn]. */
    private suspend fun standIn(others: StateFlow<Int>) = PhoneStandIn(
        others,
        absent = {
            val pairs = connectPairs.ifEmpty { GarminGatt.V2_PAIRS.take(2).map { it.first }.toSet() }
            garmin.pairsFree(pairs).also { free -> PLog.i(TAG) { "another app on ${pairs.map { "%04x".format(shortId(it)) }}: ${!free}" } }
        },
        hold = {
            try {
                garmin.standIn(avoid = connectPairs, onLinked = { standInPair = it }, onFindPhone = ::findPhone, onNews = { readAsked.trySend(Unit) })
            } finally {
                standInPair = null
                PLog.i(TAG) { "stand-in for find phone ended" }
            }
        },
        onError = { PLog.i(TAG) { "stand-in for find phone: ${it.message}" } },
    ).run()

    private fun findPhone(seconds: Int?) {
        PLog.i(TAG) { "watch looks for the phone: $seconds" }
        wakeLock.hold(context, WAKE_MS)
        if (seconds == null) FindPhone.stop(context) else FindPhone.ring(context, seconds)
    }

    private suspend fun hear(client: BleGattClient, listener: SharedLinkListener, recorder: TrafficRecorder, files: HeardFiles, others: MutableStateFlow<Int>) {
        var source: UUID? = null
        var awakeUntil = 0L
        for ((uuid, packet) in client.notifications) {
            if (uuid != source) recorder.note("zdroj %04x".format(shortId(uuid)))
            source = uuid
            val before = listener.messagesHeard
            val news = listener.newsHeard
            val heard = listener.onPacket(shortId(uuid), packet)
            recorder.rx(if (listener.recordable(shortId(uuid), packet)) packet else packet.copyOf(MlrHeader.HEADER_SIZE))
            heard.forEach { queue(files, it) }
            others.value = listener.othersHeard
            if (listener.newsHeard != news) readAsked.trySend(Unit)
            if (listener.messagesHeard == before) continue
            if (uuid !in busySources) {
                busySources = busySources + uuid
                connectPairs = busySources
            }
            // Přenos běží: nenechat telefon usnout uprostřed souboru.
            val now = SystemClock.elapsedRealtime()
            lastHeardElapsed = now
            if (now > awakeUntil - WAKE_MS / 2) {
                wakeLock.hold(context, WAKE_MS)
                awakeUntil = now + WAKE_MS
            }
        }
    }

    private fun queue(files: HeardFiles, file: ByteArray) {
        if (files.offer(file)) return
        PLog.w(TAG) { "heard file ${file.size} B dropped, too many are waiting" }
        add(K_INCOMPLETE, 1)
    }

    /**
     * Živé hodnoty se kvůli baterii čtou, jen když je proč: hodinky ohlásily nová data, Garmin Connect si dotáhl soubory
     * nebo uživatel otevřel aplikaci. [LIVE_EVERY_MS] je pojistka. Čeká se, až přenos utichne, aby pulse4 Connectu
     * nebral spojení, a nečte se častěji než po [LIVE_GAP_MS] (po otevření aplikace [OPEN_GAP_MS]).
     */
    private suspend fun readLive() {
        if (!liveReadDue(System.currentTimeMillis(), lastLiveMs(), if (appOpened.getAndSet(false)) OPEN_GAP_MS else LIVE_GAP_MS)) return
        lastTryMs = System.currentTimeMillis()
        liveWakeLock.hold(context, LIVE_WAKE_MS)
        try {
            withTimeoutOrNull(QUIET_LIMIT_MS) {
                while (SystemClock.elapsedRealtime() - lastHeardElapsed < QUIET_MS) delay(QUIET_STEP_MS)
            }
            runCatchingCancellable { garmin.sync(interactive = false) }.onFailure { PLog.w(TAG, it) { "live values not read" } }
            _changes.value++
        } finally {
            liveWakeLock.release()
        }
    }

    /** Uloží zachycený soubor stejně jako soubor z USB; obsah, který už přišel jinou cestou, se přeskočí. */
    private suspend fun store(bytes: ByteArray) = withContext(NonCancellable + Dispatchers.IO) {
        if (!allowed()) return@withContext
        val nowMs = System.currentTimeMillis()
        val ref = GarminWatchFiles.WatchFileRef("connect", "$nowMs.fit", bytes.size.toLong(), nowMs, FitFileTypes.Kind.OTHER)
        runCatchingCancellable {
            val report = GarminWatchFiles.importSelected(listOf(ref), { bytes }, garmin.ledger(), nowMs) { r, content ->
                GarminWatchFiles.ingestFit(
                    r, content, sl.settings.accountId, sl.settings.zoneId, garmin.deviceName ?: "Garmin", garmin.sink(GarminDirectStore.HEARD_MAX_AGE_MS, own = false) { nowMs },
                    watchZoneId = ZoneId.systemDefault().id,
                )
            }
            sl.settings.put(K_FILE, nowMs.toString())
            add(K_FILES, report.imported)
            PLog.i(TAG) { "heard file ${bytes.size} B: ${report.observations} měření, aktivity ${report.activities}, známý obsah ${report.sameContent}, chyby ${report.failed}" }
            _changes.value++
        }.onFailure { PLog.w(TAG, it) { "heard file not stored" } }
    }

    internal companion object {
        /** Čas posunutý dozadu (změna hodin telefonu) čtení nezablokuje. */
        fun liveReadDue(nowMs: Long, lastAttemptMs: Long?, gapMs: Long = LIVE_GAP_MS): Boolean =
            lastAttemptMs == null || nowMs - lastAttemptMs !in 0 until gapMs

        const val LIVE_GAP_MS = 10L * 60_000L
        const val OPEN_GAP_MS = 2L * 60_000L
        const val LIVE_EVERY_MS = 120L * 60_000L
        private const val QUIET_MS = 10_000L
        private const val QUIET_STEP_MS = 1_000L
        private const val QUIET_LIMIT_MS = 60_000L
        private const val LIVE_WAKE_MS = 120_000L
        private const val TAG = "GarminListen"
        private const val K_HEARD = "garminBle.listen.heardMs"
        private const val K_FILE = "garminBle.listen.fileMs"
        private const val K_FILES = "garminBle.listen.files"
        private const val K_INCOMPLETE = "garminBle.listen.incomplete"
        private const val K_CONNECT_PAIRS = "garminBle.connectPairs"
        private const val CONNECT_WAIT_MS = 30L * 60_000L
        private const val CHECKPOINT_MS = 15_000L
        private const val WAKE_MS = 20_000L

        /** Čtyři číslice, kterými se charakteristiky Garminu liší (0x2810 až 0x2814). */
        private fun shortId(uuid: UUID): Int = (uuid.mostSignificantBits ushr Int.SIZE_BITS).toInt() and 0xFFFF
    }
}
